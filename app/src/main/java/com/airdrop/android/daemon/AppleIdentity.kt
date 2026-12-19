package com.airdrop.android.daemon

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.airdrop.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * An Apple ID identity imported from a Mac. The helper (libairid.so, see /sender) uses it to
 * find and send to devices that are set to Contacts Only, and to answer as a contact while receiving.
 */
object AppleIdentity {
    private const val TAG = "AirDrop"
    private const val IFACE = "awdl0"
    /** Sets N to an nsenter prefix for the global mount namespace, or leaves it empty where that fails. */
    private const val GLOBAL_NS = "N=; nsenter -t 1 -m -- true 2>/dev/null && N='nsenter -t 1 -m --';"
    private const val PROXY_PORT = 8780
    private const val ROUND_SECONDS = 15
    private const val SEARCH_HOLD_MS = 10 * 60_000L

    data class State(
        val imported: Boolean = false,
        /** Seconds since the epoch. */
        val notAfter: Long = 0,
        val contacts: Int = 0,
        val contactsOnly: Boolean = false,
        /** What the receive filter last reported, empty when it is not running. */
        val proxy: String = "",
    )

    /** A device that answered the identity search. */
    data class Target(val mac: String, val name: String, val address: String, val port: String, val flags: String, val publicPeer: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val _targets = MutableStateFlow<List<Target>>(emptyList())
    val targets: StateFlow<List<Target>> = _targets

    @Volatile var bleHashes: String? = null
        private set

    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("identity", Context.MODE_PRIVATE)

    private val bin get() = app.applicationInfo.nativeLibraryDir + "/libairid.so"

    /** Whether the bundled identity/stream helper is present in this APK. */
    fun helperAvailable(): Boolean = ::app.isInitialized && runCatching {
        File(bin).let { it.isFile && it.canExecute() }
    }.getOrDefault(false)

    private val dir get() = File(app.filesDir, "identity")
    private val contactsFile get() = File(app.filesDir, "contacts.sha256")
    private val proxyLog get() = File(app.filesDir, "airid-proxy.log")
    private val proxyPid get() = File(app.filesDir, "airid-proxy.pid")

    fun init(context: Context) {
        app = context.applicationContext
        reload(readHashes = false)
        if (_state.value.imported) Thread({
            val hashes = readBleHashes()
            if (_state.value.imported && hashes != null) {
                bleHashes = hashes
                // Whatever went out before this used no hashes; Contacts Only devices ignore it.
                com.airdrop.android.ble.BleWakeAdvertiser.refresh("contact hashes loaded")
                Hub.refreshModuleState()
            }
        }, "airdrop-identity-load").start()
    }

    private fun readBleHashes() = runCatching {
        run(listOf(bin, "hashes", dir.path)).firstNotNullOfOrNull { it.after("BLE") }
    }.getOrNull()?.takeIf { it.matches(Regex("[a-fA-F0-9]{16}")) }

    private fun reload(readHashes: Boolean = true) {
        val imported = File(dir, "key.pk8.der").exists()
        val before = bleHashes
        bleHashes = if (imported && readHashes) readBleHashes() else null
        // Imported or cleared: an advertisement already on the air carries the old hashes.
        if (bleHashes != before) {
            com.airdrop.android.ble.BleWakeAdvertiser.refresh("contact hashes changed")
            Hub.refreshModuleState()
        }
        _state.value = State(
            imported = imported,
            notAfter = prefs.getLong("not_after", 0),
            contacts = prefs.getInt("contacts", 0),
            contactsOnly = prefs.getBoolean("contacts_only", false),
            proxy = proxyState(),
        )
        if (!imported) _targets.value = emptyList()
    }

    // ---- import

    /** Blocking. Returns null on success, else a message to show. */
    @Synchronized fun import(cert: Uri, key: Uri, record: Uri, password: String): String? {
        val tmp = File(app.cacheDir, "identity-import").apply { deleteRecursively(); mkdirs() }
        return try {
            val files = listOf("certificate.pem" to cert, "key.pem" to key, "validation_record.cms" to record)
                .map { (name, uri) -> File(tmp, name).also { copy(uri, it) } }
            val out = run(listOf(bin, "import") + files.map { it.path } + dir.path, stdin = password)
            val ok = out.firstNotNullOfOrNull { it.after("OK") }
            if (ok != null) {
                prefs.edit().putLong("not_after", ok.toLongOrNull() ?: 0).apply()
                stopProxy()
                reload()
                null
            } else message(out.firstNotNullOfOrNull { it.after("ERR") })
        } catch (e: Exception) {
            DiagLog.w(TAG, "identity import failed: $e")
            app.getString(R.string.id_err_read)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * Country codes tried for numbers saved without one: the defaults plus this device's own country. A local
     * number matches the sender only when completed with the right code, and every code here is tried.
     */
    private fun callingCodes(): String {
        val defaults = listOf("852", "61", "86", "853", "886")
        val iso = runCatching {
            val tm = app.getSystemService(android.telephony.TelephonyManager::class.java)
            listOf(tm?.simCountryIso, tm?.networkCountryIso, java.util.Locale.getDefault().country)
                .firstOrNull { !it.isNullOrBlank() }
        }.getOrNull()?.uppercase()
        val own = iso?.let { CALLING_CODES[it] }
        return (listOfNotNull(own) + defaults).distinct().joinToString(",")
    }

    private val CALLING_CODES = mapOf(
        "HK" to "852", "MO" to "853", "TW" to "886", "CN" to "86", "AU" to "61", "NZ" to "64", "SG" to "65",
        "MY" to "60", "JP" to "81", "KR" to "82", "TH" to "66", "PH" to "63", "ID" to "62", "VN" to "84",
        "IN" to "91", "US" to "1", "CA" to "1", "GB" to "44", "IE" to "353", "DE" to "49", "FR" to "33",
        "IT" to "39", "ES" to "34", "NL" to "31", "BE" to "32", "CH" to "41", "AT" to "43", "SE" to "46",
        "NO" to "47", "DK" to "45", "FI" to "358", "PL" to "48", "PT" to "351", "RU" to "7", "TR" to "90",
        "AE" to "971", "SA" to "966", "IL" to "972", "BR" to "55", "MX" to "52", "AR" to "54", "ZA" to "27",
    )

    /** Blocking. Reads a vCard export for the Contacts Only receive filter. */
    @Synchronized fun importContacts(vcard: Uri): String? {
        val tmp = File(app.cacheDir, "contacts.vcf")
        val pending = File(app.filesDir, "contacts.pending")
        return try {
            copy(vcard, tmp)
            val out = run(listOf(bin, "contacts", tmp.path, pending.path, callingCodes()))
            val cards = out.firstNotNullOfOrNull { it.after("OK") }?.toIntOrNull()
            if (cards != null && pending.renameTo(contactsFile)) {
                prefs.edit().putInt("contacts", cards).apply()
                stopProxy()
                reload()
                null
            } else message(out.firstNotNullOfOrNull { it.after("ERR") })
        } catch (e: Exception) {
            DiagLog.w(TAG, "contacts import failed: $e")
            app.getString(R.string.id_err_read)
        } finally {
            pending.delete()
            tmp.delete()
        }
    }

    fun setContactsOnly(on: Boolean) {
        prefs.edit().putBoolean("contacts_only", on).apply()
        _state.value = _state.value.copy(contactsOnly = on, proxy = "WAITING")
    }

    /** Blocking. */
    @Synchronized fun clear() {
        sending.keys.toList().forEach { cancel(it) }
        stopSearch()
        stopProxy()
        dir.deleteRecursively()
        contactsFile.delete()
        prefs.edit().clear().apply()
        reload()
    }

    private fun message(code: String?): String = app.getString(
        when (code) {
            "need_password" -> R.string.id_err_need_password
            "wrong_password" -> R.string.id_err_wrong_password
            "key_format" -> R.string.id_err_key_format
            "bad_certificate" -> R.string.id_err_certificate
            "key_mismatch" -> R.string.id_err_mismatch
            "expired" -> R.string.id_err_expired
            "bad_record" -> R.string.id_err_record
            "bad_vcard" -> R.string.id_err_vcard
            else -> R.string.id_err_read
        },
    )

    private fun copy(from: Uri, to: File) {
        val input = app.contentResolver.openInputStream(from) ?: error("cannot open $from")
        input.use { source -> to.outputStream().use { source.copyTo(it) } }
    }

    // ---- receive filter

    /** Blocking. Starts, restarts or stops the proxy so that it matches the settings. */
    @Synchronized fun syncProxy(airdropOn: Boolean) {
        if (!::app.isInitialized) return
        val s = _state.value
        if (!airdropOn || !s.imported) {
            if (proxyPid.exists()) stopProxy()
        } else {
            val mode = if (s.contactsOnly) "contacts" else "everyone"
            // Bump when the proxy or its redirect changes so an update restarts it.
            val signature = "rules-2|$bin|$mode|${contactsFile.lastModified()}"
            if (prefs.getString("proxy", null) != signature || !proxyAlive()) {
                stopProxy()
                startProxy(mode)
                prefs.edit().putString("proxy", signature).apply()
            }
        }
        _state.value = _state.value.copy(proxy = proxyState())
    }

    private fun startProxy(mode: String) {
        proxyLog.writeText("") // created by us, so that we can read what root writes into it
        proxyPid.writeText("")
        // The shell outlives the proxy so that the redirect goes away however the proxy ends.
        val script = "echo \$\$ > ${quote(proxyPid.path)}; " +
            "${quote(bin)} proxy ${quote(dir.path)} $IFACE $PROXY_PORT $mode ${quote(contactsFile.path)}; " +
            deleteRules()
        su("setsid sh -c ${quote(script)} </dev/null >>${quote(proxyLog.path)} 2>&1 &")
    }

    /** AirDrop senders dial 8770 (old iOS/macOS) or 8771 (the daemon's port); catch both. */
    private val RULES = listOf(8770, 8771).map { "-i $IFACE -p tcp --dport $it -j TPROXY --on-port $PROXY_PORT" }

    private fun deleteRules(): String = RULES.joinToString("; ") {
        "for i in 1 2 3 4 5; do ip6tables -w -t mangle -D PREROUTING $it 2>/dev/null || break; done"
    }

    private fun proxyAlive(): Boolean {
        val pid = runCatching { proxyPid.readText().trim().toInt() }.getOrNull() ?: return false
        return su("tr '\\0' ' ' < /proc/$pid/cmdline | grep -q libairid && echo yes").trim() == "yes"
    }

    private fun stopProxy() {
        val pid = runCatching { proxyPid.readText().trim().toInt() }.getOrNull()
        val kill = pid?.let { "tr '\\0' ' ' < /proc/$it/cmdline | grep -q libairid && kill -9 -- -$it; " }.orEmpty()
        su("${kill}${deleteRules()}")
        proxyPid.delete()
        proxyLog.delete()
        prefs.edit().remove("proxy").apply()
    }

    private fun proxyState(): String =
        runCatching { proxyLog.readLines().lastOrNull { it.startsWith("STATE\t") || it.startsWith("ERR\t") }?.substringAfter('\t') }
            .getOrNull().orEmpty()

    fun refreshProxyState() {
        val status = proxyState()
        if (status == "ACTIVE" && !proxyAlive()) {
            _state.value = _state.value.copy(proxy = "FAILED")
            Hub.checkHealthNow()
        } else if (_state.value.imported) _state.value = _state.value.copy(proxy = status)
    }

    // ---- search and send

    @Volatile private var searchUntil = 0L
    private var searcher: Thread? = null
    @Volatile private var searchPid: Int? = null
    private val seen = ConcurrentHashMap<String, Pair<Target, Int>>()

    @Synchronized fun search() {
        if (!::app.isInitialized || !_state.value.imported) return
        searchUntil = SystemClock.elapsedRealtime() + SEARCH_HOLD_MS
        if (searcher?.isAlive == true) return
        searcher = Thread({
            var round = 0
            while (SystemClock.elapsedRealtime() < searchUntil && File(dir, "key.pk8.der").exists()) {
                round++
                val started = SystemClock.elapsedRealtime()
                runCatching { findRound(round) }.onFailure { DiagLog.w(TAG, "identity search failed: $it") }
                // A device may miss one round; drop it after two.
                val now = SystemClock.elapsedRealtime()
                // Keep one that was just sent to, so that the result stays on screen.
                seen.entries.removeAll { it.value.second < round - 1 && now - (lastSend[it.key] ?: -SENT_HOLD_MS) >= SENT_HOLD_MS }
                publish()
                // A round that ends at once means the interface is not up yet: do not spin.
                val pause = if (SystemClock.elapsedRealtime() - started < 3_000) 5_000L else 1_000L
                try { Thread.sleep(pause) } catch (_: InterruptedException) { break }
            }
        }, "airdrop-identity-search").apply { isDaemon = true; start() }
    }

    @Synchronized fun stopSearch() {
        searchUntil = 0
        searcher?.interrupt()
        searcher = null
        searchPid?.let { pid -> Thread { su("tr '\\0' ' ' < /proc/$pid/cmdline | grep -q libairid && kill -9 $pid") }.start() }
        seen.clear()
        publish()
    }

    private fun findRound(round: Int) {
        val cmd = "echo PID \$\$; exec ${quote(bin)} find ${quote(dir.path)} $IFACE $ROUND_SECONDS ${quote(deviceName())}"
        // What each address answered, once per round: "does not list us" is the line that explains a
        // Contacts Only device that never shows up (the other side does not have our Apple ID in its contacts).
        val said = HashSet<String>()
        var found = 0
        stream(cmd, ROUND_SECONDS + 20L) { line ->
            if (line.startsWith("PID ")) searchPid = line.substring(4).toIntOrNull()
            val f = line.split('\t')
            if (f.size >= 5 && f[0] == "PEER" && SystemClock.elapsedRealtime() < searchUntil) {
                val target = Target(macOf(f[1]), f[4].ifBlank { app.getString(R.string.apple_device) }, f[1], f[2], f[3])
                if (seen[target.mac] == null) DiagLog.i(TAG, "identity search: ${Redact.name(target.name)} (${Redact.mac(target.mac)}) lists us")
                seen[target.mac] = target to round
                found++
                publish()
            } else if ((f[0] == "LOG" || f[0] == "ERR") && f.size >= 2 && said.add(f[1].substringBefore(": ") + f[1].substringAfter(": ").take(40))) {
                DiagLog.i(TAG, "identity search: ${f[1]}")
            }
        }
        if (round == 1 || round % 10 == 0) DiagLog.i(TAG, "identity search round $round: $found device(s) list us, ${seen.size} shown")
        searchPid = null
    }

    private fun publish() {
        _targets.value = seen.values.map { it.first }.sortedBy { it.name }
    }

    /** The MAC inside an EUI-64 link-local address, as the daemon names its peers. */
    internal fun macOf(address: String): String = runCatching {
        val b = java.net.InetAddress.getByName(address.substringBefore('%')).address
        require(b.size == 16 && b[11] == 0xff.toByte() && b[12] == 0xfe.toByte())
        listOf(b[8].toInt() xor 2, b[9].toInt(), b[10].toInt(), b[13].toInt(), b[14].toInt(), b[15].toInt())
            .joinToString(":") { "%02x".format(it and 0xff) }
    }.getOrDefault(address)

    private val sending = ConcurrentHashMap<String, Int>()
    private val lastSend = ConcurrentHashMap<String, Long>()
    private const val SENT_HOLD_MS = 60_000L

    /**
     * Blocking. Sends [items] (file paths, or web links) and reports until it ends.
     * [report] gets the state, the bytes sent, the total and an error text.
     */
    fun send(target: Target, items: List<String>, cancelled: () -> Boolean, report: (SendState, Long, Long, String) -> Unit) {
        val mode = if (target.publicPeer) "send-public" else "send"
        DiagLog.i(TAG, "$mode to ${Redact.name(target.name)} (${Redact.mac(target.mac)}): ${items.size} item(s)")
        // Files staged by the share panel sit in another app's data, which this app's mount namespace
        // cannot see: run the helper in the global namespace, as the daemon is. No fork, so the PID holds.
        val cmd = "echo PID \$\$; $GLOBAL_NS exec \$N ${quote(bin)} $mode ${quote(dir.path)} $IFACE ${quote(target.address)} " +
            "${quote(target.port)} ${quote(target.flags)} ${quote(deviceName())} ${quote(target.name)} " + items.joinToString(" ") { quote(it) }
        lastSend[target.mac] = SystemClock.elapsedRealtime()
        var ended = false
        var failure = ""
        var ownPid: Int? = null
        stream(cmd, 6 * 3600L) { line ->
            val f = line.split('\t')
            when {
                line.startsWith("PID ") -> line.substring(4).toIntOrNull()?.let {
                    ownPid = it
                    synchronized(sending) {
                        if (cancelled()) stopSender(it) else sending[target.mac] = it
                    }
                }
                f[0] == "ACCEPTED" -> report(SendState.Sending, 0, 0, "")
                f[0] == "PROGRESS" && f.size >= 3 -> report(SendState.Sending, f[1].toLongOrNull() ?: 0, f[2].toLongOrNull() ?: 0, "")
                f[0] == "RESULT" && f.size >= 2 -> {
                    ended = true
                    when {
                        f[1] == "delivered" -> report(SendState.Delivered, 0, 0, "")
                        f[1] == "declined" -> report(SendState.Declined, 0, 0, "")
                        else -> report(SendState.Failed, 0, 0, f[1].removePrefix("failed: "))
                    }
                }
                f[0] == "ERR" -> failure = f.getOrElse(1) { "" }.also { DiagLog.w(TAG, "identity send: error $it") }
                f[0] == "LOG" -> DiagLog.i(TAG, "identity send: ${f.getOrElse(1) { "" }}")
                else -> Unit
            }
        }
        ownPid?.let { sending.remove(target.mac, it) }
        lastSend[target.mac] = SystemClock.elapsedRealtime()
        if (!ended) report(
            SendState.Failed, 0, 0,
            if (failure == "not_listening") app.getString(R.string.id_err_not_listening)
            else failure.ifBlank { app.getString(R.string.err_send_noresponse) },
        )
    }

    fun cancel(mac: String) {
        val pid = synchronized(sending) { sending.remove(mac) } ?: return
        stopSender(pid)
    }

    private fun stopSender(pid: Int) {
        Thread { su("tr '\\0' ' ' < /proc/$pid/cmdline | grep -q libairid && kill -9 $pid") }.start()
    }

    // ---- presence

    private val presenceList get() = File(app.filesDir, "presence.macs")
    @Volatile private var presenceThread: Thread? = null
    @Volatile private var presencePid: Int? = null
    @Volatile private var presenceStartedAt = 0L
    @Volatile private var onKnock: ((String, Presence.Knock) -> Unit)? = null

    /**
     * Knocks on the AirDrop port of every device in [macs] every two seconds (as root, through the helper;
     * no identity needed) and reports each answer to [knock]. Calling it again only updates the list.
     */
    fun watchPresence(macs: Collection<String>, knock: (String, Presence.Knock) -> Unit) {
        if (!::app.isInitialized) return
        onKnock = knock
        runCatching { presenceList.writeText(macs.joinToString("\n") { it.lowercase() } + "\n") }
        if (presenceThread?.isAlive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now - presenceStartedAt < 10_000L) return // the interface is not up yet; do not spin
        presenceStartedAt = now
        presenceThread = Thread({
            val cmd = "echo PID \$\$; exec ${quote(bin)} presence $IFACE ${quote(presenceList.path)}"
            stream(cmd, 6 * 3600L) { line ->
                val f = line.split('\t')
                when {
                    line.startsWith("PID ") -> presencePid = line.substring(4).toIntOrNull()
                    f[0] == "KNOCK" && f.size >= 3 -> Presence.parse(f[2])?.let { k -> onKnock?.invoke(f[1], k) }
                    f[0] == "ERR" -> DiagLog.w(TAG, "presence watch: ${f.getOrElse(1) { "" }}")
                }
            }
            presencePid = null
        }, "airdrop-presence").apply { isDaemon = true; start() }
    }

    fun stopPresence() {
        if (!::app.isInitialized) return
        onKnock = null
        presenceList.delete() // the helper ends by itself within a round once its list is gone
        presencePid?.let { pid -> Thread { su("tr '\\0' ' ' < /proc/$pid/cmdline | grep -q libairid && kill -9 $pid") }.start() }
        presencePid = null
        // Reopening within the start guard must start it again, not be taken for a start in progress.
        presenceStartedAt = 0L
    }

    // ---- processes

    private fun deviceName(): String = Hub.shownName()

    internal fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun String.after(tag: String): String? = if (startsWith("$tag\t")) substring(tag.length + 1) else null

    /** Runs the helper as the app itself. */
    private fun run(command: List<String>, stdin: String = ""): List<String> {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        runCatching { p.outputStream.use { it.write("$stdin\n".toByteArray()) } }
        val reader = java.util.concurrent.FutureTask { p.inputStream.bufferedReader().readLines() }
        Thread(reader, "airdrop-identity-output").apply { isDaemon = true; start() }
        if (!p.waitFor(30, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return emptyList()
        }
        return reader.get(2, TimeUnit.SECONDS)
    }

    private fun su(cmd: String): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            ""
        } else p.inputStream.bufferedReader().readText()
    }.getOrElse { DiagLog.w(TAG, "su failed: $it"); "" }

    private fun stream(cmd: String, timeoutSec: Long, line: (String) -> Unit) {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine(line) } }
            .apply { isDaemon = true; start() }
        try {
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) p.destroyForcibly()
            reader.join(2_000)
        } catch (e: InterruptedException) {
            p.destroy()
        }
    }
}
