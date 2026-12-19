package com.airdrop.android.daemon

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.airdrop.android.KeepAliveService
import com.airdrop.android.Notifier
import com.airdrop.android.R
import com.airdrop.android.Received
import com.airdrop.android.ble.BleWakeAdvertiser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

const val ISLAND_STAMP_KEY = "airdrop_island_stamp"

const val SHARE_STATE_KEY = "oshare_state"

object Hub {
    private lateinit var ctx: Context
    private val client = DaemonClient(::onConnected, ::onEvent, detectStall = true)

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected
    private val _coexRequestFailed = MutableStateFlow(false)
    val coexRequestFailed: StateFlow<Boolean> = _coexRequestFailed

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers

    @Volatile private var daemonPeers: List<Peer> = emptyList()
    private val stagedOutgoing = ConcurrentHashMap<String, File>()
    private var lastFastMarkerUpdate = 0L
    private val _outgoing = MutableStateFlow<Map<String, Outgoing>>(emptyMap())
    val outgoing: StateFlow<Map<String, Outgoing>> = _outgoing

    private val _sent = MutableStateFlow<Map<String, SentItem>>(emptyMap())
    val sent: StateFlow<Map<String, SentItem>> = _sent

    data class SentItem(val names: List<String>, val uri: String?, val url: String?, val at: Long, val mime: String? = null)

    private val _incoming = MutableStateFlow<List<Incoming>>(emptyList())
    val incoming: StateFlow<List<Incoming>> = _incoming

    private val _inbox = MutableStateFlow<List<InboxFile>>(emptyList())
    val inbox: StateFlow<List<InboxFile>> = _inbox

    private val _rootOk = MutableStateFlow<Boolean?>(null)
    val rootOk: StateFlow<Boolean?> = _rootOk

    private val _lsposed = MutableStateFlow<RadioInstaller.Lsposed?>(null)
    val lsposed: StateFlow<RadioInstaller.Lsposed?> = _lsposed

    private val lsposedBusy = java.util.concurrent.atomic.AtomicBoolean()
    private val rootBusy = java.util.concurrent.atomic.AtomicBoolean()

    /** These are polled from the UI; a slow root shell must not pile up one blocked thread per poll. */
    private fun once(busy: java.util.concurrent.atomic.AtomicBoolean, name: String, work: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        Thread({ try { work() } finally { busy.set(false) } }, name).start()
    }

    fun refreshLsposed() = once(lsposedBusy, "airdrop-lsposed") { refreshLsposedNow() }

    @Volatile private var lsposedGrantTried = false

    /**
     * Reads the module's LSPosed state and, when LSPosed is there but the module is off or not scoped to the
     * share app, turns it on and scopes it (once per app run), then restarts the share app to load it.
     */
    private fun refreshLsposedNow() {
        if (_rootOk.value != true) return
        var info = RadioInstaller.lsposed(ctx)
        if (info.dbFound && !(info.known && info.enabled && info.scoped) && !lsposedGrantTried) {
            lsposedGrantTried = true
            DiagLog.i(TAG, "LSPosed: module known=${info.known} enabled=${info.enabled} scoped=${info.scoped}; granting")
            if (RadioInstaller.grantLsposed(ctx)) {
                info = RadioInstaller.lsposed(ctx)
                if (info.known && info.enabled && info.scoped) { markModuleLoaded(); RadioInstaller.restartShareApp() }
            }
        }
        _lsposed.value = info
        if (info.known && info.enabled && info.scoped) reloadModuleAfterUpdate()
    }

    /**
     * The share app keeps running the module code it loaded when it started: after an update of this app it
     * goes on with the old version until it is restarted. Restart it once per installed version, but not
     * while a transfer is under way.
     */
    private fun reloadModuleAfterUpdate() {
        val version = com.airdrop.android.BuildConfig.VERSION_CODE
        if (moduleLoadedPrefs().getInt("module_loaded_for", -1) == version) return
        if (_outgoing.value.values.any { it.active } || _incoming.value.any { it.state == ReceiveState.Receiving }) return
        DiagLog.i(TAG, "restarting the share app so it loads the module of this version ($version)")
        markModuleLoaded()
        RadioInstaller.restartShareApp()
    }

    private fun moduleLoadedPrefs() = ctx.getSharedPreferences("airdrop_module", android.content.Context.MODE_PRIVATE)

    /** The share app was (re)started by this version: it runs this version's module. */
    private fun markModuleLoaded() {
        moduleLoadedPrefs().edit().putInt("module_loaded_for", com.airdrop.android.BuildConfig.VERSION_CODE).apply()
    }

    private val _moduleVersion = MutableStateFlow<String?>(null)
    val moduleVersion: StateFlow<String?> = _moduleVersion

    fun refreshRoot() = once(rootBusy, "airdrop-root") {
        val ok = RadioInstaller.hasRoot()
        setRoot(ok)
        _moduleVersion.value = if (ok) RadioInstaller.installedVersion() else null
    }

    /**
     * Records the result of a root check. Root granted while the app runs (KernelSU and Magisk both allow
     * that without restarting the app) used to go unnoticed by everything that had tried root once at start:
     * the token for the share module, the battery exemptions and the LSPosed setup. They are redone here
     * the first time root works, so no reopen is needed.
     */
    private fun setRoot(ok: Boolean) {
        val was = _rootOk.value
        _rootOk.value = ok
        if (ok && was != true && rootSetupDone.compareAndSet(false, true)) {
            if (was == false) DiagLog.i(TAG, "root was granted while the app was running; finishing setup")
            Thread({ rootSetup() }, "airdrop-root-setup").start()
        }
    }

    private val rootSetupDone = java.util.concurrent.atomic.AtomicBoolean()

    /** The name of the device itself, as Bluetooth and the hotspot show it. */
    fun systemName(): String =
        runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL

    private val _airDropName = MutableStateFlow("")
    /** The name chosen for AirDrop, or "" to use [systemName]. */
    val airDropName: StateFlow<String> = _airDropName

    /** The name others see in their AirDrop list. */
    fun shownName(): String = _airDropName.value.ifBlank { systemName() }

    fun setAirDropName(name: String) {
        val n = RadioInstaller.cleanName(name)
        if (n == _airDropName.value) return
        _airDropName.value = n
        prefs.edit().putString(NAME_KEY, n).apply()
        DiagLog.i(TAG, if (n.isEmpty()) "AirDrop name follows the device name" else "AirDrop name changed")
        val round = nameRound.incrementAndGet()
        // One rename at a time, and only the latest: an older one finishing late must not restart the daemon.
        nameWorker.execute {
            if (round != nameRound.get()) return@execute
            if (!RadioInstaller.setAirDropName(shownName())) { DiagLog.w(TAG, "could not store the AirDrop name"); return@execute }
            if (!_airdrop.value || !_connected.value) return@execute
            // The daemon may read its name only when a session starts: start a new one, and restart the
            // daemon if even that leaves the old name.
            lastToggleAt = android.os.SystemClock.elapsedRealtime()
            RadioInstaller.cycleShareState()
            Thread.sleep(NAME_SETTLE_MS)
            refreshStatus()
            Thread.sleep(1_000)
            if (round != nameRound.get()) return@execute
            val now = _status.value.name
            if (now.isNotEmpty() && now != RadioInstaller.cleanName(shownName())) {
                DiagLog.i(TAG, "the daemon kept its old name; restarting it")
                RadioInstaller.restartDaemon()
            }
        }
    }

    private val nameRound = java.util.concurrent.atomic.AtomicInteger()
    private val nameWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "airdrop-name").apply { isDaemon = true } }

    private fun rootSetup() {
        // First, before the stack starts again and adds to its logs.
        runCatching { RadioInstaller.snapshotReboot() }.onSuccess { if (it.startsWith("saved")) DiagLog.i(TAG, "new boot: reboot record $it") }
        // In this order: the foreground-service type depends on the Bluetooth permission, and a start
        // refused in the background is allowed once the app is exempt.
        runCatching { BleWakeAdvertiser.ensurePermissions(ctx) }
        // There may be a receive-time BLE hold to restore after the permission was granted above.
        runCatching { syncRadio() }
        runCatching { RadioInstaller.protectApp(ctx.packageName) }
        // The share app hosts the module that raises the receive card; keep the system from restricting it.
        runCatching { RadioInstaller.protectApp(Ipc.SHARE_PKG) }
        syncKeepAlive()
        runCatching { RadioInstaller.provisionToken(ctx, Ipc.appToken(ctx)) }
        // Follows the device name when no AirDrop name is set, so a renamed device is picked up here.
        runCatching { RadioInstaller.setAirDropName(shownName()) }
        _moduleVersion.value = RadioInstaller.installedVersion()
        lsposedGrantTried = false
        refreshLsposed()
        RadioInstaller.clearLegacyChannelOverrides()
        resetLegacyPolicy()
        checkHealthNow()
    }

    fun uninstallService(onDone: (String?) -> Unit) {
        Thread({
            AppleIdentity.stopSearch()
            AppleIdentity.syncProxy(false)
            val err = RadioInstaller.uninstall(ctx)
            if (err == null) {
                _airdrop.value = false
                _discovering.value = false
                setDaemonPeers(emptyList())
                _status.value = Event.Status()
                syncKeepAlive()
                checkHealthNow()
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post { onDone(err) }
        }, "airdrop-uninstall").start()
    }

    private val _status = MutableStateFlow(Event.Status())

    val status: StateFlow<Event.Status> = _status

    /** Whether the AirDrop radio runs: while receiving is allowed, or while a send needs it. */
    private val _airdrop = MutableStateFlow(false)
    val airdrop: StateFlow<Boolean> = _airdrop

    private val _receiveMode = MutableStateFlow(ReceiveMode.Off)
    val receiveMode: StateFlow<ReceiveMode> = _receiveMode

    /** Wall-clock end of Everyone for 10 minutes; 0 when the mode is not Everyone. */
    private val _everyoneUntil = MutableStateFlow(0L)
    val everyoneUntil: StateFlow<Long> = _everyoneUntil

    /** The radio is up only for a send (receiving off), see [ReceivePolicy.SEND_RADIO_LINGER_MS]. */
    @Volatile private var sendRadio = false
    @Volatile private var busyMarkedAt = 0L
    private val _idleFast = MutableStateFlow(false)
    /** Keep AirDrop on the shared 5 GHz channel while idle: faster receiving, slower Wi-Fi. */
    val idleFast: StateFlow<Boolean> = _idleFast
    @Volatile private var sendRadioUsedAt = 0L

    private fun identityImported() = AppleIdentity.state.value.imported

    /** Whether requests may reach this device now. */
    fun receivingNow(): Boolean = ReceivePolicy.receiving(_receiveMode.value, identityImported())

    /** The receive setting, as on an iPhone. Everyone falls back to Contacts Only after ten minutes. */
    fun setReceiveMode(mode: ReceiveMode) {
        if (!::ctx.isInitialized) return
        val until = if (mode == ReceiveMode.Everyone) System.currentTimeMillis() + ReceivePolicy.EVERYONE_MS else 0L
        storeReceiveMode(mode, until)
        DiagLog.i(TAG, "receiving: $mode" + if (mode == ReceiveMode.ContactsOnly && !identityImported()) " (no Apple ID identity: nothing can arrive)" else "")
        syncRadio()
        checkHealthNow() // restarts the receive filter in the new mode
    }

    private fun storeReceiveMode(mode: ReceiveMode, until: Long) {
        _receiveMode.value = mode
        _everyoneUntil.value = until
        prefs.edit().putString(MODE_KEY, mode.name).putLong(EVERYONE_UNTIL_KEY, until).apply()
        AppleIdentity.setContactsOnly(mode != ReceiveMode.Everyone)
    }

    /** Turns the radio on or off to match the receive mode and any send in progress. */
    @Synchronized private fun syncRadio() {
        val receiving = ReceivePolicy.receiving(_receiveMode.value, identityImported())
        val want = ReceivePolicy.radioOn(_receiveMode.value, identityImported(), sendRadio)
        if (want != _airdrop.value) setAirDrop(want)
        // Keep advertising the AirDrop wake while able to receive: nearby Apple devices track this phone
        // through its BLE advertisement, and stop their AirDrop server once it goes quiet.
        if (want && receiving) wakeReceiver(WAKE_RECEIVE) else sleepReceiver(WAKE_RECEIVE)
    }

    /** A send needs the radio; with receiving off it is brought up just for that, and requests are declined. */
    private fun useSendRadio() {
        sendRadioUsedAt = android.os.SystemClock.elapsedRealtime()
        markBusy()
        if (_airdrop.value || !::ctx.isInitialized || !prefs.getBoolean("radio_installed", false)) return
        sendRadio = true
        DiagLog.i(TAG, "radio up for sending (receiving is ${_receiveMode.value})")
        syncRadio()
    }

    /** Lets a send-only radio go once nothing has used it for a while. Called from the watch thread. */
    private fun releaseSendRadio() {
        if (!sendRadio) return
        val now = android.os.SystemClock.elapsedRealtime()
        val panelOpen = panelSearching && now - lastPeersAt < 10 * 60_000L // a lost "closed" must not hold the radio
        val busy = _discovering.value || panelOpen || sendWatches.isNotEmpty() || _outgoing.value.values.any { it.active }
        if (busy) { sendRadioUsedAt = now; return }
        if (now - sendRadioUsedAt < ReceivePolicy.SEND_RADIO_LINGER_MS) return
        sendRadio = false
        DiagLog.i(TAG, "send finished; radio off again (receiving is ${_receiveMode.value})")
        syncRadio()
    }

    private fun restoreReceiveMode() {
        val stored = ReceivePolicy.parse(prefs.getString(MODE_KEY, null))
        val mode = stored ?: when {
            // Upgrade from the single switch: on meant "everyone", unless the identity filter was set to contacts.
            !prefs.getBoolean(AIRDROP_KEY, false) -> ReceiveMode.Off
            AppleIdentity.state.value.contactsOnly && identityImported() -> ReceiveMode.ContactsOnly
            else -> ReceiveMode.Everyone
        }
        var until = if (stored == null && mode == ReceiveMode.Everyone) System.currentTimeMillis() + ReceivePolicy.EVERYONE_MS
            else prefs.getLong(EVERYONE_UNTIL_KEY, 0L)
        val now = System.currentTimeMillis()
        val effective = ReceivePolicy.effective(mode, until, now)
        if (effective != mode) until = 0L
        storeReceiveMode(effective, until)
        syncRadio()
        policyScope.launch {
            _everyoneUntil.collectLatest { end ->
                if (end <= 0L) return@collectLatest
                delay((end - System.currentTimeMillis()).coerceAtLeast(0L))
                if (_receiveMode.value == ReceiveMode.Everyone && _everyoneUntil.value == end) {
                    DiagLog.i(TAG, "Everyone for 10 minutes is over; back to Contacts Only")
                    setReceiveMode(ReceiveMode.ContactsOnly)
                }
            }
        }
    }

    /** What the radios are doing now, for the settings screen: Wi-Fi frequency (MHz, 0 = none), AirDrop channel. */
    data class Radios(val wifiMhz: Int = 0, val airdropChannel: Int = 0, val known: Boolean = false, val secondaryMhz: Int = 0)

    private val _radios = MutableStateFlow(Radios())
    val radios: StateFlow<Radios> = _radios
    private val radiosBusy = java.util.concurrent.atomic.AtomicBoolean()

    fun refreshRadios() = once(radiosBusy, "airdrop-radios") {
        if (_rootOk.value != true) return@once
        _radios.value = RadioInstaller.radioChannels()
    }

    // An older module may still be loaded in OnePlus Share until it restarts after an APK upgrade.
    private fun resetLegacyPolicy() {
        askModule(Intent().putExtra("cmd", "policy").putExtra("yield", false).putExtra("pause_pinned", false))
    }

    private val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun startPolicyEngine() {
        policyScope.launch {
            combine(_status, _airdrop, _connected, _outgoing, _incoming) { st, on, up, out, inc ->
                on && up && st.coexAvailable && !st.coexWanted &&
                    out.values.none { it.active } && inc.none { it.state == ReceiveState.Receiving }
            }.distinctUntilChanged().collect { needOn ->
                if (needOn) enableCoexistence()
            }
        }
        policyScope.launch {
            combine(_incoming, _outgoing) { inc, out ->
                inc.any { it.state == ReceiveState.Receiving } || out.values.any { it.active }
            }.distinctUntilChanged().collectLatest { busy ->
                if (busy) keepTransferAwake()
            }
        }
        policyScope.launch { _airdrop.collect { syncKeepAlive() } }
        startPanelMirror()
    }

    // Android applies low-latency Wi-Fi only while connected, screen on and
    // foreground. Let it manage station power saving without changing wlan0.
    private suspend fun keepTransferAwake() {
        val cpu = runCatching {
            ctx.getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "AirDrop:transfer")
                .apply { acquire(WAKE_LOCK_MAX_MS) }
        }.onFailure { DiagLog.w(TAG, "wake lock: $it") }.getOrNull()
        val wifi = runCatching {
            ctx.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AirDrop:transfer")
                .apply { acquire() }
        }.onFailure { DiagLog.w(TAG, "Wi-Fi lock: $it") }.getOrNull()
        try {
            delay(WAKE_LOCK_MAX_MS)
        } finally {
            // collectLatest cancels this block as soon as the last transfer ends.
            runCatching { if (wifi?.isHeld == true) wifi.release() }
            runCatching { if (cpu?.isHeld == true) cpu.release() }
        }
    }

    private const val WAKE_LOCK_MAX_MS = 2 * 60 * 60_000L

    /** Runs the foreground service exactly while AirDrop is on and there is a radio to look after. */
    fun syncKeepAlive() {
        if (!::ctx.isInitialized) return
        KeepAliveService.sync(ctx, _airdrop.value && prefs.getBoolean("radio_installed", false))
    }

    private const val NAME_KEY = "airdrop_name"
    private const val SEEN_NAMES_KEY = "seen_names"
    private const val NAME_SETTLE_MS = 6_000L
    private const val WIFI_OFF_BY_US = "wifi_off_by_us"

    fun init(app: Context) {
        if (::ctx.isInitialized) return
        ctx = app.applicationContext
        DiagLog.init(ctx)
        _airDropName.value = prefs.getString(NAME_KEY, null).orEmpty()
        // The radio watchdog owns channel selection, including after an upgrade from a pinned session.
        prefs.edit().remove("airdrop_channel").remove("wifi_policy").remove("station_awake")
            .remove("manual_upload_limit").remove("upload_rate").remove("wide_send")
            .remove("fast_send").remove("pause_wifi_on_149").apply()
        if (prefs.getBoolean(WIFI_OFF_BY_US, false)) {
            // An older build turned Wi-Fi off for a transfer and never got to turn it back on.
            prefs.edit().putBoolean(WIFI_OFF_BY_US, false).apply()
            Thread({ RadioInstaller.restoreWifi() }, "airdrop-wifi-restore").start()
        }
        startPolicyEngine()
        if (!prefs.contains(AIRDROP_KEY)) {
            val already = runCatching { Settings.System.getInt(ctx.contentResolver, SHARE_STATE_KEY, -1) }.getOrDefault(-1) == 1
            prefs.edit().putBoolean(AIRDROP_KEY, already).apply()
        }
        _airdrop.value = prefs.getBoolean(AIRDROP_KEY, false)
        if (RadioInstaller.isMt6991()) {
            fastSendMarker().delete()
            // Also disarm 1.0.29 on tablets that upgrade the APK first.
            File(ctx.filesDir, "fast-send-awake").delete()
        }
        _idleFast.value = prefs.getBoolean(IDLE_FAST_KEY, false)
        applyIdleFast(_idleFast.value)
        busyMarker().delete()
        // Before restoreReceiveMode(): syncing the radio starts the receive-time BLE hold.
        BleWakeAdvertiser.attach(ctx)
        AppleIdentity.init(ctx)
        restoreReceiveMode()
        Notifier.init(ctx)
        // Everything that needs root runs from setRoot, once root is first seen to work.
        refreshRoot()
        policyScope.launch { AppleIdentity.targets.collect { publishPeers() } }
        policyScope.launch { AppleIdentity.state.collect { pushModuleState(); syncRadio() } }
        client.start()
        cleanStaleStaging()
        Thread {
            while (true) {
                try { Thread.sleep(WATCH_POLL_MS) } catch (_: InterruptedException) { return@Thread }
                runCatching { checkWatches() }.onFailure { DiagLog.w(TAG, "watchdog failed: $it") }
                runCatching { releaseSendRadio() }
                runCatching { updateBusyMarker() }
            }
        }.apply { isDaemon = true; name = "airdrop-watchdog" }.start()
        Thread {
            while (true) {
                try { Thread.sleep(SESSION_GUARD_MS) } catch (_: InterruptedException) { return@Thread }
                runCatching { guardSession() }.onFailure { DiagLog.w(TAG, "session guard failed: $it") }
                // The prober may have ended (interface down, process killed); a stable device list sends no
                // event that would start it again.
                runCatching { if (showingDevices()) publishPeers() }
            }
        }.apply { isDaemon = true; name = "airdrop-session-guard" }.start()
        // Always running, whether AirDrop is on or off: the radio may be installed after this process started,
        // and a broken service should be found and fixed before the user turns AirDrop on, not after.
        Thread {
            try { Thread.sleep(HEALTH_FIRST_MS) } catch (_: InterruptedException) { return@Thread }
            while (true) {
                runCatching { healthPass() }.onFailure { DiagLog.w(TAG, "health check failed: $it") }
                // Without root, look again soon: the user is likely granting it in the root manager right now.
                val gap = when {
                    _health.value == Health.NoRoot -> HEALTH_POLL_NO_ROOT_MS
                    _health.value == Health.Starting -> HEALTH_POLL_STARTING_MS
                    _airdrop.value -> HEALTH_POLL_ON_MS
                    else -> HEALTH_POLL_OFF_MS
                }
                try { healthKick.tryAcquire(gap, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { return@Thread }
                healthKick.drainPermits()
            }
        }.apply { isDaemon = true; name = "airdrop-health" }.start()
    }

    /** Whether everything a receive needs is in place, checked whether AirDrop is on or off. */
    enum class Health { Checking, Ready, Starting, NoRoot, NotInstalled, Outdated, RadioDown, ShareNotResponding }

    private val _health = MutableStateFlow(Health.Checking)
    val health: StateFlow<Health> = _health

    private val healthKick = java.util.concurrent.Semaphore(0)

    /** Runs a health pass now instead of at the next interval; called when the app comes to the foreground. */
    fun checkHealthNow() {
        if (::ctx.isInitialized) healthKick.release()
    }

    @Volatile private var startedAt = 0L
    @Volatile private var startAttempts = 0
    @Volatile private var lastSupervised = android.os.SystemClock.elapsedRealtime()

    private val nativeReceive = NativeReceive()
    private fun nativeReceiving() = nativeReceive.active(android.os.SystemClock.elapsedRealtime())

    private fun healthPass() {
        if (nativeReceiving()) return
        val root = _rootOk.value.takeIf { it == true } ?: RadioInstaller.hasRoot().also { setRoot(it) }
        if (!root) { _health.value = Health.NoRoot; return }
        runCatching { AppleIdentity.syncProxy(_airdrop.value) }.onFailure { DiagLog.w(TAG, "identity filter unavailable") }

        if (!prefs.getBoolean("radio_installed", false)) {
            // Installed by an older build, or app data was cleared: the radio is there, the flag is not.
            if (RadioInstaller.installedVersion() != null) markRadioInstalled()
            else { _health.value = Health.NotInstalled; return }
        }

        val now = android.os.SystemClock.elapsedRealtime()
        if (!_connected.value) {
            // The watchdog rebuilds the stack by itself, and a toggle asks it for a full rebuild. Starting
            // the service on top of that runs two bring-ups at once, which fail each other and turn a few
            // seconds into minutes. Only a stack with no watchdog at all is started from here.
            // A toggle starts the stack itself (and stamps startedAt), so only a stack that has neither a daemon
            // nor a watchdog START_GAP_MS later is started again; waiting out a fixed 90 s after every toggle
            // made a failed start look like a slow one.
            val settling = now - lastSeenAt < DOWN_GRACE_MS
            if (settling || RadioInstaller.installing || RadioInstaller.stackAlive()) {
                _health.value = if (startAttempts > 2) Health.RadioDown else Health.Starting
                return
            }
            if (now - startedAt > START_GAP_MS) {
                startedAt = now
                lastSupervised = now
                startAttempts++
                DiagLog.i(TAG, "the AirDrop service is not running; starting it (attempt $startAttempts)")
                _health.value = if (startAttempts > 2) Health.RadioDown else Health.Starting
                RadioInstaller.start(enableAirDrop = _airdrop.value)
                Thread({ Thread.sleep(START_SETTLE_MS); checkHealthNow() }, "airdrop-health-kick").start()
                return
            }
            _health.value = if (startAttempts > 2) Health.RadioDown else Health.Starting
            return
        }
        startAttempts = 0
        if (_airdrop.value && now - lastSupervised > SUPERVISE_GAP_MS) {
            // The daemon can outlive its watchdog; then nothing rebuilds the radio when it next drops.
            lastSupervised = now
            RadioInstaller.ensureSupervised()
        }

        val ok = if (radioOutdated()) Health.Outdated else Health.Ready
        if (moduleAnswers()) { _health.value = ok; return }
        // Killed, or frozen so deep the broadcast did not reach it: launch it as root and ask again.
        DiagLog.w(TAG, "the share app did not answer; waking it")
        RadioInstaller.wakeShareApp()
        if (moduleAnswers(SHARE_WAKE_WAIT_MS)) { _health.value = ok; return }
        _health.value = Health.ShareNotResponding
    }

    private val shareRestartBusy = java.util.concurrent.atomic.AtomicBoolean()
    private val _restartingShare = MutableStateFlow(false)
    val restartingShare: StateFlow<Boolean> = _restartingShare

    /** Force-stops OnePlus Share and starts it again, so a freshly enabled or stuck module is loaded anew. */
    fun restartShareApp() = once(shareRestartBusy, "airdrop-share-restart") {
        _restartingShare.value = true
        try {
            DiagLog.i(TAG, "restarting the share app on request")
            markModuleLoaded()
            RadioInstaller.restartShareApp()
            moduleAnswers(SHARE_WAKE_WAIT_MS)
            refreshLsposedNow()
        } finally {
            _restartingShare.value = false
            checkHealthNow()
        }
    }

    @Volatile private var lastSessionRefresh = 0L
    @Volatile private var lastPeersAt = 0L
    @Volatile private var panelSearching = false
    @Volatile private var lastOutgoingAt = 0L
    private const val SEARCH_QUIET_MS = 60_000L

    /** Restarts the AirDrop session when it has gone stale, or as idle insurance; see [SessionGuard]. */
    private fun guardSession() {
        if (nativeReceiving()) return
        if (!_airdrop.value || !_connected.value || !_status.value.on) return
        // Reading through the root shell can take seconds. Check for newly started transfers afterwards.
        val snap = SessionGuard.parse(RadioInstaller.daemonLogTail())
        if (!_airdrop.value || !_connected.value || !_status.value.on || RadioInstaller.installing) return
        val now = android.os.SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        // Our own search for iPhones (the share panel) and our own sends also bring iPhone data in, with no
        // lookup from the iPhone to answer; that is not a stale session.
        val searching = _discovering.value || (panelSearching && now - lastPeersAt < 10 * 60_000L) || now - lastPeersAt < SEARCH_QUIET_MS || now - lastOutgoingAt < SEARCH_QUIET_MS
        val busy = searching || sendWatches.isNotEmpty() || _incoming.value.any { it.state == ReceiveState.Asking || it.state == ReceiveState.Receiving } ||
            _outgoing.value.values.any { it.active }
        val up = snap.sessionUpAt ?: return
        val (flowing, sinceData) = snap.flow(wall)
        val action = SessionGuard.decide(
            busy = busy,
            sessionAgeMs = wall - up,
            sinceRefreshMs = now - lastSessionRefresh,
            dataSinceMs = flowing,
            sinceSeenMs = snap.lastSeenAt?.let { wall - it },
            sinceDataMs = sinceData,
        )
        if (action == SessionGuard.Action.None || nativeReceiving()) return
        lastSessionRefresh = now
        lastToggleAt = now // the brief 0 is ours; the switch must not follow it
        DiagLog.i(TAG, if (action == SessionGuard.Action.RefreshStale)
            "sustained delivered traffic without a recent lookup response; requesting a session refresh"
        else "refreshing the idle AirDrop session")
        RadioInstaller.cycleShareState()
    }

    /** Whether the running service is older than the one this app carries. */
    private fun radioOutdated(): Boolean {
        val bundled = RadioInstaller.bundledVersion(ctx) ?: return false
        // The installed package's version, as the status list shows it. The daemon's own status reports a
        // different number (its binary's), which never equals the package version.
        val running = RadioInstaller.installedVersion() ?: _status.value.version
        _moduleVersion.value = running
        return running.isNotBlank() && running != bundled
    }

    /** Pings the module and waits for its answer, which arrives as a relay. */
    private fun moduleAnswers(waitMs: Long = PING_WAIT_MS): Boolean {
        pingModule()
        val sent = pingSentAt
        val until = android.os.SystemClock.elapsedRealtime() + waitMs
        while (android.os.SystemClock.elapsedRealtime() < until) {
            if (moduleSeenAt >= sent) return true
            Thread.sleep(100)
        }
        return moduleSeenAt >= sent
    }

    private const val SESSION_GUARD_MS = 5_000L
    private const val HEALTH_FIRST_MS = 1_500L
    private const val HEALTH_POLL_ON_MS = 30_000L
    private const val HEALTH_POLL_OFF_MS = 90_000L
    private const val HEALTH_POLL_NO_ROOT_MS = 3_000L
    private const val HEALTH_POLL_STARTING_MS = 3_000L
    private const val START_GAP_MS = 15_000L
    private const val START_SETTLE_MS = 6_000L
    private const val PING_WAIT_MS = 2_500L
    private const val SHARE_WAKE_WAIT_MS = 6_000L
    private const val DOWN_GRACE_MS = 10_000L

    private class SendWatch(
        @Volatile var lastEventAt: Long, @Volatile var acked: Boolean = false,
        val preparation: SendPreparation = SendPreparation(),
        val identity: AppleIdentity.Target? = null,
    ) {
        /** Whether this round's own "asking" (or progress, late) has arrived: until then, events may be the last round's. */
        @Volatile var roundSeen = false
        @Volatile var helper = identity != null
    }
    private val sendWatches = ConcurrentHashMap<String, SendWatch>()

    private class RecvWatch(@Volatile var lastActivityAt: Long, @Volatile var retried: Boolean = false)
    private val recvWatches = ConcurrentHashMap<Long, RecvWatch>()
    private val askedAt = ConcurrentHashMap<Long, Long>()

    private const val WATCH_POLL_MS = 2_000L
    private const val IDLE_FAST_KEY = "idle_5ghz"
    private const val LATE_EVENT_MS = 3_000L
    private const val INCOMING_ASK_MS = 5 * 60_000L

    @Synchronized private fun checkWatches() {
        val now = android.os.SystemClock.elapsedRealtime()
        for ((mac, w) in sendWatches) {
            val cur = _outgoing.value[mac]
            if (cur == null || !cur.active) { sendWatches.remove(mac)?.preparation?.cancel(); continue }
            if (w.preparation.dispatchedAt == null) {
                if (now - w.lastEventAt > 90_000L) failSend(mac, ctx.getString(R.string.err_stalled))
                continue
            }
            when (Watchdog.sendTimeout(cur.state, w.acked, now - w.lastEventAt)) {
                Watchdog.SendTimeout.NoResponse -> failSend(mac, ctx.getString(R.string.err_send_noresponse))
                Watchdog.SendTimeout.NoAnswer -> failSend(mac, ctx.getString(R.string.err_no_answer))
                Watchdog.SendTimeout.Stalled -> failSend(mac, ctx.getString(R.string.err_stalled))
                null -> Unit
            }
        }
        for ((id, w) in recvWatches) {
            val item = _incoming.value.firstOrNull { it.id == id }
            if (item == null || item.state != ReceiveState.Receiving) { recvWatches.remove(id); continue }
            val idle = now - w.lastActivityAt
            when (Watchdog.recvAction(item.received, w.retried, idle)) {
                Watchdog.RecvAction.AnswerAgain -> {
                    DiagLog.w(TAG, "accepted $id but no data after ${idle / 1000}s; answering again")
                    w.retried = true
                    sendAnswer(id, true, retry = true)
                }
                Watchdog.RecvAction.Fail -> {
                    DiagLog.w(TAG, "receive $id stalled")
                    recvWatches.remove(id)
                    _incoming.update { l -> l.map { if (it.id == id) it.copy(state = ReceiveState.Failed, reason = ctx.getString(R.string.err_recv_not_started)) else it } }
                    Notifier.cancelAsk(id)
                }
                null -> Unit
            }
        }
        for ((id, at) in askedAt) {
            if (now - at < INCOMING_ASK_MS) continue
            askedAt.remove(id)
            val item = _incoming.value.firstOrNull { it.id == id }
            if (item != null && item.state == ReceiveState.Asking) {
                _incoming.update { l -> l.filterNot { it.id == id } }
                Notifier.cancelAsk(id)
            }
        }
    }

    @Synchronized private fun failSend(mac: String, why: String) {
        DiagLog.w(TAG, "send to ${Redact.mac(mac)} failed: $why")
        cancelledAt[mac] = android.os.SystemClock.elapsedRealtime()
        cancelWork(mac)
        BleWakeAdvertiser.stop(wakeFor(mac))
        stagedOutgoing.remove(mac)?.deleteRecursively()
        _outgoing.update { it + (mac to Outgoing(mac, SendState.Failed, error = why)) }
        stats.send(mac, Outgoing(mac, SendState.Failed, error = why), "watchdog")
        updateFastSendMarker()
    }

    private fun cleanStaleStaging() = runCatching {
        val cutoff = System.currentTimeMillis() - 6 * 3_600_000L
        File(ctx.cacheDir, "outgoing").listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
    }

    @Volatile private var lastSeenAt = android.os.SystemClock.elapsedRealtime()

    private const val SUPERVISE_GAP_MS = 3 * 60_000L
    private const val TAG = "AirDrop"
    private const val AIRDROP_KEY = "airdrop_on"
    private const val MODE_KEY = "receive_mode"
    private const val EVERYONE_UNTIL_KEY = "everyone_until"

    fun markRadioInstalled() {
        if (prefs.getBoolean("radio_installed", false)) return
        prefs.edit().putBoolean("radio_installed", true).apply()
        syncKeepAlive()
    }

    private val prefs get() = ctx.getSharedPreferences("airdrop", Context.MODE_PRIVATE)

    /** The radio itself; callers outside Hub choose a [ReceiveMode] instead. */
    private fun setAirDrop(on: Boolean) {
        lastToggleAt = android.os.SystemClock.elapsedRealtime()
        _airdrop.value = on
        prefs.edit().putBoolean(AIRDROP_KEY, on).apply()
        if (!on) stopDiscovery()
        Thread({
            if (on) {
                // A forced restart always takes the slow (heavy) rebuild, about 30 s. A healthy stack comes up
                // by itself in a few seconds once the share mode is on, so only force one after a failure.
                if (_status.value.failed) RadioInstaller.requestRestart()
                startedAt = android.os.SystemClock.elapsedRealtime()
                RadioInstaller.start(enableAirDrop = true)
            } else RadioInstaller.setAirDropMode(false)
            refreshStatus()
            checkHealthNow()
        }, "airdrop-airdrop").start()
    }

    private fun islandModuleSeen(): Boolean =
        runCatching { Settings.Global.getString(ctx.contentResolver, ISLAND_STAMP_KEY) }
            .getOrNull()?.toLongOrNull() != null

    private fun islandSeen() = _status.value.moduleActive || islandModuleSeen()

    /**
     * Commands to the module are foreground broadcasts. The share app sits in the background almost all the
     * time; Android 14+ holds ordinary broadcasts to a cached process back for up to two minutes, while a
     * foreground one is delivered at once and thaws the process to do it.
     */
    private fun askModule(i: Intent) {
        ctx.sendBroadcast(
            i.setAction(Ipc.ACTION_REQUEST).setPackage(Ipc.SHARE_PKG)
                .putExtra("token", Ipc.appToken(ctx))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        )
    }

    /** Wakes the module: thaws the share app if it is frozen and makes it re-check its daemon connection. */
    private fun pingModule() {
        pingSentAt = android.os.SystemClock.elapsedRealtime()
        askModule(Intent().putExtra("cmd", "ping"))
    }

    @Volatile private var pingSentAt = 0L

    /**
     * When the module inside the share app last proved it is running. Commands to it are broadcasts to a
     * receiver that only exists while that process lives; if it is gone they vanish without an error.
     */
    @Volatile private var moduleSeenAt = 0L

    private fun moduleAlive(withinMs: Long = MODULE_ALIVE_MS) = moduleSeenAt != 0L && android.os.SystemClock.elapsedRealtime() - moduleSeenAt < withinMs

    private const val MODULE_ALIVE_MS = 60_000L

    private const val DISCOVER_GAP_MS = 20_000L

    private fun setDaemonPeers(list: List<Peer>) {
        daemonPeers = list
        if (list.isNotEmpty()) rememberNames(list.map { it.name })
        publishPeers()
    }

    /**
     * The service's devices, plus those only the imported identity can see (Contacts Only), less the ones the
     * presence knocks say are gone (see [Presence]): the daemon keeps a device listed long after it has left.
     */
    @Synchronized private fun publishPeers() {
        val known = daemonPeers.mapTo(HashSet()) { it.mac.lowercase() }
        val all = daemonPeers + AppleIdentity.targets.value.filter { it.mac.lowercase() !in known }.map { Peer(it.mac, it.name, "") }
        presence.retain(all.map { it.mac })
        val hidden = presence.absent()
        _peers.value = all.filter { it.mac.lowercase() !in hidden || _outgoing.value[it.mac]?.active == true }
        syncPresence(all.map { it.mac })
        pushModuleState()
    }

    // ---- presence: hides devices that have gone

    private val presence = Presence()

    fun presenceSummary(): String = presence.describe()

    /** Whether some screen is showing devices right now: ours, or the system share panel. */
    private fun showingDevices(): Boolean =
        _airdrop.value && (_discovering.value || (panelSearching && android.os.SystemClock.elapsedRealtime() - lastPeersAt < 10 * 60_000L))

    private fun syncPresence(listed: List<String>) {
        if (!::ctx.isInitialized) return
        if (!showingDevices() || listed.isEmpty()) AppleIdentity.stopPresence()
        else AppleIdentity.watchPresence(listed, ::onKnock)
    }

    /** Devices that must stay on screen whatever the knocks say: being sent to, or sent to a moment ago. */
    private fun protectedMacs(): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        val out = HashSet<String>()
        _outgoing.value.values.forEach { if (it.active) out += it.mac.lowercase() }
        sendEndedAt.forEach { (mac, at) -> if (now - at < SEND_GRACE_MS) out += mac.lowercase() }
        return out
    }

    private val sendEndedAt = ConcurrentHashMap<String, Long>()
    private const val SEND_GRACE_MS = 30_000L

    private fun onKnock(mac: String, knock: Presence.Knock) {
        val now = android.os.SystemClock.elapsedRealtime()
        val before = presence.absent()
        if (!presence.record(mac, knock, now, protectedMacs())) return
        val after = presence.absent()
        fun nameOf(m: String) = Redact.name(daemonPeers.firstOrNull { it.mac.equals(m, true) }?.name
            ?: AppleIdentity.targets.value.firstOrNull { it.mac.equals(m, true) }?.name.orEmpty())
        (after - before).forEach { DiagLog.i(TAG, "hiding ${nameOf(it)} (${Redact.mac(it)}): it no longer answers (${presence.describe()})") }
        (before - after).forEach { DiagLog.i(TAG, "showing ${nameOf(it)} (${Redact.mac(it)}) again: it answered") }
        publishPeers()
    }

    // ---- the share app's panel: identity devices, contact hashes and hidden devices

    @Volatile private var lastModuleState = ""

    /** Tells the module what it cannot know itself: the identity's devices and hashes, and who has gone. */
    fun refreshModuleState() = pushModuleState(force = true)

    private fun pushModuleState(force: Boolean = false) {
        if (!::ctx.isInitialized) return
        val known = daemonPeers.mapTo(HashSet()) { it.mac.lowercase() }
        val extra = org.json.JSONArray()
        AppleIdentity.targets.value.filter { it.mac.lowercase() !in known }.forEach {
            extra.put(JSONObject().put("mac", it.mac).put("name", it.name))
        }
        val hashes = AppleIdentity.bleHashes.orEmpty()
        val absent = ArrayList(presence.absent().filter { it !in protectedMacs() }.sorted())
        val signature = "$hashes|$extra|$absent"
        if (!force && signature == lastModuleState) return
        lastModuleState = signature
        askModule(
            Intent().putExtra("cmd", "identity").putExtra("hashes", hashes)
                .putExtra("peers", extra.toString()).putStringArrayListExtra("absent", absent),
        )
    }

    private fun identityTarget(mac: String) =
        if (daemonPeers.any { it.mac.equals(mac, ignoreCase = true) }) null
        else AppleIdentity.targets.value.firstOrNull { it.mac.equals(mac, ignoreCase = true) }

    /** Screens that want discovery now. A closing share sheet must not stop the main screen's discovery. */
    private val discoverHolds = DiscoveryHolds()

    /** AirDrop is off: discovery stops for every screen that held it. */
    private fun stopDiscovery() {
        discoverHolds.clear().forEach { sleepReceiver(it) }
        discover(false)
    }

    fun discover(on: Boolean, wake: String = WAKE_DISCOVER) {
        if (on && wake != WAKE_DISCOVER) useSendRadio() else if (on) markBusy()
        if (on) discoverHolds.hold(wake) else if (!discoverHolds.release(wake)) { sleepReceiver(wake); return }
        // The system share panel keeps its own Apple ID search while it is open.
        if (on) AppleIdentity.search() else if (!panelSearching) AppleIdentity.stopSearch()
        if (on) wakeReceiver(wake) else sleepReceiver(wake)
        val now = android.os.SystemClock.elapsedRealtime()
        if (on == lastDiscoverOn && now - lastDiscoverAt < DISCOVER_GAP_MS) return
        lastDiscoverAt = now
        lastDiscoverOn = on
        _discovering.value = on
        if (!on) setDaemonPeers(emptyList()) else publishPeers()
        askDiscover(on)
    }

    /** Only the module may ask the daemon to discover; the daemon refuses ("a client may not ask Discover") the app. */
    private fun askDiscover(on: Boolean) {
        askModule(Intent().putExtra("cmd", "discover").putExtra("on", on))
    }

    fun rescan() {
        lastDiscoverAt = 0
        lastDiscoverOn = false
        discover(true)
    }

    private const val WAKE_DISCOVER = "discover"
    private const val WAKE_RECEIVE = "receive"

    private fun wakeFor(mac: String) = "send:$mac"

    private fun fastSendMarker() = File(ctx.filesDir, "fast-send")

    // The watchdog keeps AirDrop on 2.4 GHz while idle next to 5 GHz Wi-Fi (channel.sh) and moves it to the
    // shared 5 GHz channel while this marker is fresh: a search, a send or a receive.
    private fun busyMarker() = File(ctx.filesDir, "airdrop-busy")

    private fun markBusy() {
        if (!::ctx.isInitialized || !RadioInstaller.isMt6991()) return
        runCatching { busyMarker().writeText("busy\n") }.onSuccess { busyMarkedAt = android.os.SystemClock.elapsedRealtime() }
    }

    /** Called from the watch thread every couple of seconds. */
    private fun updateBusyMarker() {
        if (!::ctx.isInitialized || !RadioInstaller.isMt6991()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val panelOpen = panelSearching && now - lastPeersAt < 10 * 60_000L
        val busy = _discovering.value || panelOpen || sendWatches.isNotEmpty() || _outgoing.value.values.any { it.active } ||
            _incoming.value.any { it.state == ReceiveState.Asking || it.state == ReceiveState.Receiving }
        if (!busy) {
            if (busyMarkedAt != 0L) { busyMarker().delete(); busyMarkedAt = 0L }
        } else if (now - busyMarkedAt >= 5_000L) markBusy()
    }

    fun setIdleFast(on: Boolean) {
        _idleFast.value = on
        prefs.edit().putBoolean(IDLE_FAST_KEY, on).apply()
        applyIdleFast(on)
        DiagLog.i(TAG, if (on) "AirDrop stays on 5 GHz while idle" else "AirDrop waits on 2.4 GHz while idle")
    }

    private fun applyIdleFast(on: Boolean) {
        val f = File(ctx.filesDir, "idle-5ghz")
        runCatching { if (on) f.writeText("1\n") else f.delete() }
    }

    @Synchronized private fun updateFastSendMarker() {
        if (!RadioInstaller.isMt6991()) return
        val sending = _outgoing.value.values.any { it.state == SendState.Sending }
        if (!sending) {
            fastSendMarker().delete()
            lastFastMarkerUpdate = 0L
        } else if (lastFastMarkerUpdate == 0L || android.os.SystemClock.elapsedRealtime() - lastFastMarkerUpdate >= 5_000L) {
            val marker = fastSendMarker()
            runCatching { marker.writeText("sending\n") }
                .onFailure { DiagLog.w(TAG, "could not update send-rate marker", it) }
            lastFastMarkerUpdate = android.os.SystemClock.elapsedRealtime()
        }
    }

    private val wakeRefreshing = ConcurrentHashMap.newKeySet<String>()

    /**
     * A large send waits about 20 s (2 GB) while the daemon builds its archive, and the iPhone stops listening
     * long before it connects. Restart this process's BLE wake with fresh bytes every few seconds until the
     * send moves on; the share module does the same for its own advertisement and renews discovery.
     */
    private fun refreshWakeWhileAsking(mac: String) {
        if (!wakeRefreshing.add(mac)) return
        Thread({
            try {
                val t0 = android.os.SystemClock.elapsedRealtime()
                while (android.os.SystemClock.elapsedRealtime() - t0 < Watchdog.ASK_ANSWER_MS) {
                    try { Thread.sleep(4_000L) } catch (_: InterruptedException) { break }
                    val o = _outgoing.value[mac]
                    if (o == null || o.state != SendState.Asking || o.sent > 0) break
                    BleWakeAdvertiser.refresh("keeping the receiver awake")
                }
            } finally { wakeRefreshing.remove(mac) }
        }, "airdrop-wake-refresh").apply { isDaemon = true }.start()
    }

    fun wakeReceiver(reason: String, holdMs: Long = 0) {
        BleWakeAdvertiser.start(reason, holdMs)
    }

    fun sleepReceiver(reason: String) {
        BleWakeAdvertiser.stop(reason)
    }

    private const val WAKE_ASKED_MS = 60_000L
    private const val SEND_WAKE_MS = 180_000L

    @Volatile private var lastDiscoverAt = 0L
    @Volatile private var lastDiscoverOn = false

    fun answer(id: Long, accept: Boolean) {
        sendAnswer(id, accept)
        askedAt.remove(id)
        if (accept) recvWatches[id] = RecvWatch(android.os.SystemClock.elapsedRealtime())
        _incoming.update { l ->
            l.map {
                if (it.id != id) it
                else if (accept) it.copy(state = ReceiveState.Receiving) else it.copy(state = ReceiveState.Declined)
            }
        }
        Notifier.cancelAsk(id)
    }

    private fun sendAnswer(id: Long, accept: Boolean, retry: Boolean = false) {
        // Only the share app's process may answer: the daemon refuses an Answer from this app
        // ("a client may not ask Answer"). The command reaches the module as a foreground broadcast, which
        // is delivered at once and thaws the share app if it was frozen.
        // Always ask through the module: the daemon refuses an Answer sent by this app's uid. If the module
        // did not answer the ping, wake the share app so the broadcast reaches it.
        askModule(Intent().putExtra("cmd", "answer").putExtra("id", id).putExtra("accept", accept))
        if (!islandSeen() || retry) RadioInstaller.wakeShareApp()
    }

    fun refreshStatus() = client.send(Cmd.status())

    private val cancelledAt = ConcurrentHashMap<String, Long>()

    private fun cancelWork(mac: String) {
        val watch = sendWatches.remove(mac)
        watch?.preparation?.cancel()
        if (watch?.helper == true) AppleIdentity.cancel(mac)
        else askModule(Intent().putExtra("cmd", "cancel").putExtra("mac", mac))
    }

    @Synchronized fun cancel(mac: String) {
        cancelWork(mac)
        BleWakeAdvertiser.stop(wakeFor(mac))
        cancelledAt[mac] = android.os.SystemClock.elapsedRealtime()
        if (_outgoing.value[mac]?.active == true) stats.send(mac, Outgoing(mac, SendState.Cancelled), "user")
        _outgoing.update { m -> if (m[mac]?.active == true) m + (mac to Outgoing(mac, SendState.Cancelled)) else m }
        stagedOutgoing.remove(mac)?.deleteRecursively()
        updateFastSendMarker()
    }

    fun refreshInbox() {
        client.send(Cmd.inbox())
        publishInbox()
        // Forget moved files that are gone (deleted or moved on by the user); one root shell for all.
        once(movedCheckBusy, "airdrop-moved-check") {
            val moved = SaveDirs.moved(ctx)
            if (moved.isEmpty()) return@once
            // Null when root did not answer (revoked, slow, timed out): then nothing is known to be gone.
            val exists = RadioInstaller.filesExist(moved.map { "/data/media/0/${it.dir}/${it.name}" }) ?: return@once
            val gone = moved.filterIndexed { i, _ -> exists.getOrNull(i) == false }
            if (gone.isNotEmpty()) {
                SaveDirs.forget(ctx, gone)
                publishInbox()
            }
        }
    }

    private val receivedIds = object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 64
    }

    private fun firstReceived(id: Long): Boolean = synchronized(receivedIds) { receivedIds.put(id, true) == null }

    /**
     * Device names seen before, kept (up to 100) so a diagnostic report also hides the names of devices that
     * are no longer around but still appear in older log lines.
     */
    @Synchronized private fun rememberNames(names: Collection<String>) {
        val fresh = names.map { it.trim() }.filter { it.length >= 2 }
        if (fresh.isEmpty()) return
        val known = seenNames()
        if (known.containsAll(fresh)) return
        val all = (fresh + known).distinct().take(100)
        prefs.edit().putString(SEEN_NAMES_KEY, org.json.JSONArray(all).toString()).apply()
    }

    fun seenNames(): List<String> = runCatching {
        val a = org.json.JSONArray(prefs.getString(SEEN_NAMES_KEY, "[]"))
        List(a.length()) { a.getString(it) }
    }.getOrDefault(emptyList())

    @Volatile private var daemonInbox: List<InboxFile> = emptyList()
    private val movedCheckBusy = java.util.concurrent.atomic.AtomicBoolean()

    /** Download/Owly as the daemon lists it, plus the files moved to the folders the user chose. */
    private fun publishInbox() {
        val moved = SaveDirs.moved(ctx).map { InboxFile(it.name, it.size, it.modified, it.dir) }
        _inbox.value = (daemonInbox + moved).sortedByDescending { if (it.modified < 10_000_000_000L) it.modified * 1000 else it.modified }
    }

    /**
     * Moves what was just received into the folders the user chose (photos and videos to one, the rest to
     * the other) and has the media library index it there. Returns the paths as they are now.
     */
    private fun moveReceived(paths: List<String>): List<String> {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val plan = paths.map { p -> p to SaveDirs.dirFor(ctx, p.substringAfterLast('/')) }
        val moving = plan.filter { it.second != SaveDirs.STAGING }
        if (moving.isEmpty()) return paths
        val result = RadioInstaller.moveReceived(moving)
        val done = moving.indices.mapNotNull { i -> result.getOrNull(i)?.let { moving[i].first to it } }
        val newPaths = done.map { it.second }
        val sizes = RadioInstaller.fileSizes(newPaths.map { it.replaceFirst("/storage/emulated/0/", "/data/media/0/") })
        val now = System.currentTimeMillis()
        SaveDirs.record(ctx, done.mapIndexed { i, (old, np) ->
            val rel = SaveDirs.relative(np).orEmpty()
            SaveDirs.Moved(
                rel.substringAfterLast('/'), rel.substringBeforeLast('/'), sizes.getOrNull(i)?.coerceAtLeast(0) ?: 0, now,
                from = old.substringAfterLast('/'),
            )
        })
        val oldPaths = moving.filterIndexed { i, _ -> result.getOrNull(i) != null }
            .map { "/storage/emulated/0/" + (SaveDirs.relative(it.first) ?: it.first) }
        // Opening a moved photo goes through MediaStore: wait (briefly) until it knows the new path.
        val scan = (newPaths + oldPaths).toTypedArray()
        val scanned = java.util.concurrent.CountDownLatch(scan.size)
        runCatching {
            android.media.MediaScannerConnection.scanFile(ctx, scan, null) { _, _ -> scanned.countDown() }
            if (!scanned.await(3, java.util.concurrent.TimeUnit.SECONDS)) DiagLog.w(TAG, "media scan still running after 3 s")
        }.onFailure { DiagLog.w(TAG, "media scan failed: $it") }
        val failed = result.count { it == null }
        DiagLog.i(TAG, "moved ${newPaths.size} received file(s) to the chosen folders in ${android.os.SystemClock.elapsedRealtime() - t0} ms" +
            if (failed > 0) "; $failed stayed in ${SaveDirs.STAGING}" else "")
        val byOld = moving.mapIndexedNotNull { i, m -> result.getOrNull(i)?.let { m.first to it } }.toMap()
        return paths.map { byOld[it] ?: it }
    }

    private fun enableCoexistence() {
        _coexRequestFailed.value = false
        client.send(Cmd.setCoex(true)) { _coexRequestFailed.value = true }
        client.send(Cmd.status(), ttlMs = 0)
    }

    fun openShareSettings() = client.send(Cmd.openShareSettings())

    fun dismiss(id: Long) = _incoming.update { l -> l.filterNot { it.id == id } }

    /**
     * [onPrepared] runs on the main thread once the shared files have been read (or reading failed): a share
     * sheet must stay open until then, since its read grant on the files may end with it.
     */
    @Synchronized fun send(mac: String, uris: List<Uri>, text: String?, onPrepared: (() -> Unit)? = null) {
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        val prepared = { if (ready.compareAndSet(false, true) && onPrepared != null) mainHandler.post(onPrepared) }
        if (_outgoing.value[mac]?.active == true) { prepared(); return }
        useSendRadio()
        cancelledAt.remove(mac)
        val t = text?.trim().orEmpty()
        if (uris.isEmpty() && t.isEmpty()) { prepared(); return }
        _sent.update {
            it + (mac to SentItem(
                names = uris.map { u -> u.lastPathSegment?.substringAfterLast('/').orEmpty() }.filter { n -> n.isNotEmpty() },
                uri = uris.lastOrNull()?.toString(),
                url = t.takeIf(::isWebUrl),
                at = System.currentTimeMillis(),
            ))
        }
        _outgoing.update { it + (mac to Outgoing(mac, SendState.Asking)) }
        wakeReceiver(wakeFor(mac))
        val watch = SendWatch(android.os.SystemClock.elapsedRealtime(), identity = identityTarget(mac))
        sendWatches[mac] = watch
        dispatchSend(mac, uris, t, watch, prepared)
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun dispatchSend(mac: String, uris: List<Uri>, t: String, watch: SendWatch, prepared: () -> Unit = {}) {
        Thread({
            val box = File(ctx.cacheDir, "outgoing/${UUID.randomUUID()}")
            try {
                val mime = uris.lastOrNull()?.let { runCatching { ctx.contentResolver.getType(it) }.getOrNull() }
                val started = android.os.SystemClock.elapsedRealtime()
                // Gallery files are sent from where they are (root reads them), not copied first: a large video
                // otherwise waits for a full copy before the receiver is even asked.
                // One provider query per item for name, size and path; a big batch of photos otherwise asked three times each.
                val infos = uris.map { shareInfo(it, watch.preparation.signal) }
                val direct = directSources(uris, infos)
                var singleLength: Long? = null
                val directFiles = ArrayList<Pair<String, String>>() // name to root path, for the daemon
                val files = ArrayList<File>()
                var copied = 0
                // An Apple ID send names items by file name, and the receiver drops a second item of the same name.
                val usedNames = SendNames(firstSuffix = 2)
                uris.forEachIndexed { index, uri ->
                    watch.preparation.checkActive()
                    val name = infos[index].name.orEmpty().substringAfterLast('/').substringAfterLast('\\').let { safeName(it) }
                        .let { if (watch.identity != null) usedNames.claim(it) else it }
                    val dir = File(box, index.toString()).apply { mkdirs() }
                    val file = File(dir, name)
                    fun link(source: String, size: Long): Boolean {
                        if (watch.identity == null) {
                            if (!daemonReadsInPlace(source)) return false
                            directFiles += name to source
                        } else {
                            if (runCatching { android.system.Os.symlink(source, file.path) }.isFailure) return false
                            files += file
                        }
                        if (uris.size == 1) singleLength = size
                        return true
                    }
                    val source = direct[index]
                    if (source != null && link(source, infos[index].size)) return@forEachIndexed
                    val linked = watch.preparation.stage(ctx.contentResolver, uri, infos[index].size, file, ::link) {
                        watch.lastEventAt = android.os.SystemClock.elapsedRealtime()
                    }
                    if (linked) return@forEachIndexed
                    if (uris.size == 1) singleLength = file.length()
                    copied++
                    files += file
                }
                DiagLog.i(TAG, "send to ${Redact.mac(mac)}: ${uris.size} item(s) ready in ${android.os.SystemClock.elapsedRealtime() - started} ms " +
                    "(${uris.size - copied} sent in place, $copied copied)" +
                    if (watch.identity != null) " with the Apple ID" else "")
                if (watch.identity != null) {
                    prepared()
                    try {
                        val items = files.map { it.path }.toMutableList()
                        if (t.isNotEmpty()) {
                            if (items.isEmpty() && isWebUrl(t)) items.add(t)
                            else items.add(File(box.apply { mkdirs() }, usedNames.claim("text.txt")).apply { writeText(t) }.path)
                        }
                        synchronized(this@Hub) {
                            if (sendWatches[mac] !== watch) return@Thread
                            watch.preparation.dispatch(android.os.SystemClock.elapsedRealtime()) {
                                watch.lastEventAt = watch.preparation.dispatchedAt!!
                                watch.acked = true
                                _sent.update { m -> m[mac]?.let { m + (mac to it.copy(mime = mime)) } ?: m }
                            }
                        }
                        watch.preparation.checkActive()
                        refreshWakeWhileAsking(mac)
                        AppleIdentity.send(watch.identity, items, { watch.preparation.cancelled }) { state, sent, total, error ->
                            identityProgress(mac, watch, state, sent, total, error)
                        }
                    } finally {
                        box.deleteRecursively()
                    }
                    return@Thread
                }
                val staged = files.map { FileProvider.getUriForFile(ctx, "${ctx.packageName}.sharefiles", it) }
                val total = singleLength ?: infos.fold(0L) { acc, info -> if (acc < 0 || info.size < 0) -1L else acc + info.size }
                prepared()
                val i = Intent().putExtra("cmd", "send").putExtra("mac", mac).putExtra("text", t).putExtra("total_bytes", total)
                if (directFiles.isNotEmpty()) {
                    i.putStringArrayListExtra("direct_names", ArrayList(directFiles.map { it.first }))
                    i.putStringArrayListExtra("direct_paths", ArrayList(directFiles.map { it.second }))
                }
                if (staged.isNotEmpty()) {
                    staged.forEach { ctx.grantUriPermission(Ipc.SHARE_PKG, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    val clip = ClipData.newRawUri("files", staged.first())
                    staged.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                    i.clipData = clip
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                synchronized(this@Hub) {
                    if (sendWatches[mac] !== watch) {
                        box.deleteRecursively()
                        return@Thread
                    }
                    val published = watch.preparation.dispatch(android.os.SystemClock.elapsedRealtime()) {
                        watch.lastEventAt = watch.preparation.dispatchedAt!!
                        _sent.update { items -> items[mac]?.let { items + (mac to it.copy(mime = mime)) } ?: items }
                        stagedOutgoing.put(mac, box)?.deleteRecursively()
                        askModule(i)
                    }
                    if (!published) box.deleteRecursively()
                }
            } catch (e: Exception) {
                box.deleteRecursively()
                synchronized(this@Hub) {
                    if (sendWatches[mac] === watch) {
                        DiagLog.w(TAG, "could not prepare outgoing files", e)
                        sendWatches.remove(mac)?.preparation?.cancel()
                        stagedOutgoing.remove(mac, box)
                        _outgoing.update { it + (mac to Outgoing(mac, SendState.Failed, error = ctx.getString(R.string.err_read_file))) }
                        sleepReceiver(wakeFor(mac))
                    }
                }
            } finally {
                prepared()
            }
        }, "airdrop-prepare-send").start()
    }


    /** One report from an identity send, for a send started here or from the share panel. */
    private fun identityProgress(mac: String, watch: SendWatch, state: SendState, sent: Long, total: Long, error: String) {
        synchronized(this@Hub) {
            if (sendWatches[mac] !== watch) return
            val now = android.os.SystemClock.elapsedRealtime()
            lastOutgoingAt = now
            watch.lastEventAt = now
            val speed = if (state == SendState.Sending) meter("out:$mac").update(now, sent) else 0L
            val before = _outgoing.value[mac]
            // The helper reports 0/0 for the final states; keep the last byte counts for the record.
            val result = if (state == SendState.Sending || before == null) Outgoing(mac, state, sent, total, error, speed)
                else Outgoing(mac, state, if (sent > 0) sent else before.sent, if (total > 0) total else before.total, error, speed)
            _outgoing.update { it + (mac to result) }
            stats.send(mac, result, "identity")
            if (state == SendState.Failed) DiagLog.w(TAG, "Apple ID send to ${Redact.mac(mac)} failed: ${error.ifBlank { "no reason given" }}")
            if (!result.active) {
                meters.remove("out:$mac")
                sendWatches.remove(mac)
                stagedOutgoing.remove(mac)?.deleteRecursively()
                sleepReceiver(wakeFor(mac))
                sendEndedAt[mac] = now
                if (result.state == SendState.Delivered || result.state == SendState.Declined) presence.vouch(mac)
            }
            updateFastSendMarker()
        }
    }

    // ---- identity sends started from the share panel

    /** Macs whose send the share panel started; their progress is mirrored to the module's card. */
    private val panelMacs = ConcurrentHashMap<String, Outgoing>()

    private fun panelIdentitySend(mac: String, paths: List<String>, urls: List<String>, publicPeer: Boolean, fromApp: Boolean, source: String?, size: Long) {
        val target = if (publicPeer) {
            if (paths.size != 1 || urls.isNotEmpty()) return
            // Only the selected MAC is eligible in public mode. No Apple ID or name matching.
            AppleIdentity.Target(mac, "", mac, "8770", "0", publicPeer = true)
        } else AppleIdentity.targets.value.firstOrNull { it.mac.equals(mac, ignoreCase = true) }
        DiagLog.i(TAG, "the share panel sends ${paths.size} file(s) and ${urls.size} link(s) to ${Redact.mac(mac)} (public=$publicPeer)")
        val watch: SendWatch
        synchronized(this) {
            val existing = sendWatches[mac]
            if (fromApp) {
                if (existing == null || existing.helper || existing.preparation.dispatchedAt == null) return
            } else if (_outgoing.value[mac]?.active == true) return
            cancelledAt.remove(mac)
            panelMacs[mac] = Outgoing(mac, SendState.Asking)
            if (target == null) {
                DiagLog.w(TAG, "share panel send to ${Redact.mac(mac)}: the Apple ID search does not list this device now")
                val failed = Outgoing(mac, SendState.Failed, error = ctx.getString(R.string.id_err_not_listening))
                _outgoing.update { it + (mac to failed) }
                // The same failure twice in a row is an equal value, which the flow does not emit again:
                // tell the panel directly or it stays at "preparing".
                panelMacs.remove(mac)
                mirrorToPanel(mac, failed)
                return
            }
            watch = existing ?: SendWatch(android.os.SystemClock.elapsedRealtime(), identity = target)
            watch.helper = true
            watch.acked = true
            watch.lastEventAt = android.os.SystemClock.elapsedRealtime()
            sendWatches[mac] = watch
            if (existing == null) watch.preparation.dispatch(watch.lastEventAt) {}
            _outgoing.update { it + (mac to Outgoing(mac, SendState.Asking)) }
        }
        val to = target ?: return
        mirrorToPanel(mac, Outgoing(mac, SendState.Asking))
        wakeReceiver(wakeFor(mac))
        refreshWakeWhileAsking(mac)
        Thread({
            try {
                // An already running older share module only supplied the staged path.
                if (publicPeer && (size <= 0 || !AppleIdentity.helperAvailable())) return@Thread sendViaDaemon(mac, watch, paths)
                val items = if (publicPeer) panelArguments(paths.single(), source, size) else paths + urls
                AppleIdentity.send(to, items, { watch.preparation.cancelled }) { state, sent, total, error ->
                    if (publicPeer && state == SendState.Failed && error == "panel_open_failed") {
                        sendViaDaemon(mac, watch, paths)
                    } else identityProgress(mac, watch, state, sent, total, error)
                }
            } catch (e: Exception) {
                identityProgress(mac, watch, SendState.Failed, 0, 0, ctx.getString(R.string.err_send_noresponse))
            }
        }, "airdrop-panel-identity-send").start()
    }

    // Only before the helper has contacted the receiver. Keep the original outbox alive.
    @Synchronized private fun sendViaDaemon(mac: String, watch: SendWatch, paths: List<String>) {
        if (sendWatches[mac] !== watch || !watch.helper || watch.preparation.cancelled) return
        watch.helper = false
        watch.lastEventAt = android.os.SystemClock.elapsedRealtime()
        watch.acked = false
        client.send(Cmd.send(mac, paths, emptyList()), ttlMs = 0) {
            identityProgress(mac, watch, SendState.Failed, 0, 0, ctx.getString(R.string.err_send_noresponse))
        }
    }

    private fun startPanelMirror() {
        policyScope.launch {
            _outgoing.collect { all ->
                for ((mac, last) in panelMacs) {
                    val now = all[mac] ?: continue
                    if (now == last) continue
                    panelMacs[mac] = now
                    if (!now.active) panelMacs.remove(mac)
                    mirrorToPanel(mac, now)
                }
            }
        }
    }

    private fun mirrorToPanel(mac: String, now: Outgoing) {
        val state = when (now.state) {
            SendState.Asking -> "asking"; SendState.Sending -> "sending"; SendState.Delivered -> "delivered"
            SendState.Declined -> "declined"; SendState.Cancelled -> "cancelled"; SendState.Failed -> "failed"
        }
        val json = JSONObject().put("ev", "transfer").put("mac", mac).put("state", state)
            .put("sent", now.sent).put("total", now.total).put("error", now.error)
        askModule(Intent().putExtra("cmd", "event").putExtra("json", json.toString()))
    }

    /**
     * For each shared item, the path root can read it at, when it is a file in shared storage whose size root
     * sees as the provider reports it; null to copy it instead. One root shell for the whole batch.
     */
    private class ShareInfo(val name: String?, val size: Long, val data: String?)

    /** Name, size and file path of a shared item, in one query; asked again without the path if refused. */
    private fun shareInfo(uri: Uri, signal: android.os.CancellationSignal): ShareInfo {
        fun ask(cols: Array<String>): ShareInfo? = ctx.contentResolver.query(uri, cols, null, null, null, signal)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun col(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
            ShareInfo(
                col(android.provider.OpenableColumns.DISPLAY_NAME)?.let { c.getString(it) },
                col(android.provider.OpenableColumns.SIZE)?.let { c.getLong(it) } ?: -1L,
                col("_data")?.let { c.getString(it) },
            )
        }
        val cols = arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE)
        val full = try { ask(cols + "_data") } catch (e: android.os.OperationCanceledException) { throw e } catch (_: Exception) { null }
        return full ?: try { ask(cols) } catch (e: android.os.OperationCanceledException) { throw e } catch (_: Exception) { null }
            ?: ShareInfo(null, -1L, null)
    }

    private fun directSources(uris: List<Uri>, infos: List<ShareInfo>): List<String?> {
        val candidates = uris.mapIndexed { i, uri ->
            if (uri.scheme != "content") null
            else infos[i].let { info -> mediaRootPath(info.data)?.takeIf { info.size > 0 }?.let { it to info.size } }
        }
        val wanted = candidates.filterNotNull()
        if (wanted.isEmpty()) return List(uris.size) { null }
        val sizes = runCatching { RadioInstaller.fileSizes(wanted.map { it.first }) }.getOrDefault(emptyList())
        var next = 0
        return candidates.map { c ->
            if (c == null) null else {
                val seen = sizes.getOrNull(next++) ?: -1L
                c.first.takeIf { seen == c.second }
            }
        }
    }

    @Synchronized fun forget(mac: String) {
        sendWatches.remove(mac)?.preparation?.cancel()
        BleWakeAdvertiser.stop(wakeFor(mac))
        _outgoing.update { it - mac }
    }

    fun onRelay(json: String) {
        moduleSeenAt = android.os.SystemClock.elapsedRealtime()
        runCatching {
            val o = JSONObject(json)
            if (o.optString("ev") == "native_receive") {
                val at = o.optLong("at", -1)
                if (at in 0L..android.os.SystemClock.elapsedRealtime()) {
                    nativeReceive.signal(at, o.optBoolean("finished"))
                }
                return
            }
            if (o.optString("ev") == "pong") return
            if (o.optString("ev") == "search") {
                panelSearching = o.optBoolean("on")
                if (panelSearching) useSendRadio()
                lastPeersAt = android.os.SystemClock.elapsedRealtime()
                DiagLog.i(TAG, "the share panel ${if (panelSearching) "opened" else "closed"}")
                // The panel shows Contacts Only devices too: search for them with the identity while it is open,
                // and hand the module the hashes its own BLE wake needs.
                if (panelSearching) AppleIdentity.search() else if (!_discovering.value) AppleIdentity.stopSearch()
                publishPeers()
                pushModuleState(force = true)
                return
            }
            val streaming = o.optString("ev") == "stream_send"
            if (streaming || o.optString("ev") == "identity_send") {
                val paths = o.optJSONArray("paths")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
                val urls = o.optJSONArray("urls")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
                panelIdentitySend(o.optString("mac"), paths, urls, streaming, streaming && o.optBoolean("from_app"),
                    o.optString("path"), o.optLong("size", -1L))
                return
            }
            if (o.optString("ev") == "send_wake") {
                // Keep BLE advertising while the receiver is still being asked.
                val mac = o.optString("mac")
                if (mac.isNotEmpty()) wakeReceiver(wakeFor(mac), SEND_WAKE_MS)
                return
            }
            if (o.optString("ev") == "identity_cancel") {
                cancel(o.optString("mac"))
                return
            }
            onEvent(parseEvent(o), relayed = true)
        }.onFailure { DiagLog.w(TAG, "bad relayed event (${json.length} chars): $it") }
    }

    @Volatile private var linkGeneration = 0

    private fun onConnected(up: Boolean) {
        val generation = ++linkGeneration // only the reader thread calls this
        if (up) {
            _connected.value = true
            lastSeenAt = android.os.SystemClock.elapsedRealtime()
            markRadioInstalled()
            resetLegacyPolicy()
            checkHealthNow()
            if (_discovering.value) { AppleIdentity.search(); askDiscover(true) }
        } else policyScope.launch {
            // A dropped connection is retried at once; only report the radio gone if that did not work.
            delay(DISCONNECT_GRACE_MS)
            if (linkGeneration != generation) return@launch
            _connected.value = false
            // Nothing below is known any more; showing the last answer would claim a radio that may be gone.
            _status.value = Event.Status()
            setDaemonPeers(emptyList())
            modeOddSince = 0L
        }
    }

    private const val DISCONNECT_GRACE_MS = 1_500L

    /** Asks again for nearby devices while a screen is showing them; a single request can go stale. */
    /** Back in the foreground: discovery restarts, or starts if [wanted] and something else stopped it meanwhile. */
    fun refreshDiscovery(wanted: Boolean = false) {
        if (_discovering.value) {
            AppleIdentity.search()
            wakeReceiver(WAKE_DISCOVER)
            askDiscover(true)
        } else if (wanted) discover(true)
    }

    private val stats = TransferStats { DiagLog.i(TAG, it) }

    private val meters = ConcurrentHashMap<String, SpeedMeter>()
    private fun meter(key: String) = meters.getOrPut(key) { SpeedMeter() }

    /** When the module last relayed send progress for a peer; its figure is what actually left the radio. */
    private val relayedProgressAt = ConcurrentHashMap<String, Long>()

    /** Receives that have ended. Events reach us twice (socket and module) and a late copy must not revive one. */
    private val ended = object : java.util.LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 64
    }
    @Synchronized private fun end(id: Long) { synchronized(ended) { ended[id] = true }; meters.remove("in:$id") }
    private fun hasEnded(id: Long) = synchronized(ended) { ended.containsKey(id) }

    @Volatile private var lastToggleAt = 0L
    private var modeOddSince = 0L
    private val modeFixes = ArrayDeque<Long>()

    /**
     * Keeps the switch and the system's share mode telling the same story. The share app drops "everyone"
     * back to "contacts only" by itself, which silently takes AirDrop off the air while the switch stays on.
     */
    private fun keepMode(st: Event.Status) {
        if (nativeReceiving()) {
            modeOddSince = 0L
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        while (modeFixes.isNotEmpty() && now - modeFixes.first() > ShareMode.FIX_WINDOW_MS) modeFixes.removeFirst()
        val odd = if (modeOddSince == 0L) null else now - modeOddSince
        when (ShareMode.decide(_airdrop.value, st.share, odd, now - lastToggleAt, modeFixes.size)) {
            ShareMode.Action.Agree -> modeOddSince = 0L
            ShareMode.Action.Wait -> if (modeOddSince == 0L) modeOddSince = now
            ShareMode.Action.FollowOn -> {
                modeOddSince = 0L
                DiagLog.i(TAG, "the system share mode is 'everyone'; following it for 10 minutes")
                _airdrop.value = true
                prefs.edit().putBoolean(AIRDROP_KEY, true).apply()
                storeReceiveMode(ReceiveMode.Everyone, System.currentTimeMillis() + ReceivePolicy.EVERYONE_MS)
            }
            ShareMode.Action.FollowOff -> {
                modeOddSince = 0L
                DiagLog.i(TAG, "sharing was turned off in the system; receiving off")
                _airdrop.value = false
                sendRadio = false
                prefs.edit().putBoolean(AIRDROP_KEY, false).apply()
                storeReceiveMode(ReceiveMode.Off, 0L)
                stopDiscovery()
            }
            ShareMode.Action.Restore -> {
                modeOddSince = 0L
                modeFixes.addLast(now)
                DiagLog.i(TAG, "share mode fell back to ${st.share} while AirDrop is on; restoring 'everyone'")
                Thread({ if (!nativeReceiving()) RadioInstaller.setAirDropMode(true) }, "airdrop-mode").start()
            }
            ShareMode.Action.GiveUp -> {
                modeOddSince = 0L
                DiagLog.w(TAG, "share mode keeps leaving 'everyone' (now ${st.share}); not forcing it again for a while")
            }
        }
    }

    private fun onEvent(e: Event, relayed: Boolean = false) {
        when (e) {
            is Event.Peers -> lastPeersAt = android.os.SystemClock.elapsedRealtime()
            is Event.Transfer -> lastOutgoingAt = android.os.SystemClock.elapsedRealtime()
            else -> Unit
        }
        lastSeenAt = android.os.SystemClock.elapsedRealtime()
        when (e) {
            is Event.Peers -> {
                // Names and models change often; only a device arriving or leaving is worth a line.
                if (e.peers.map { it.mac }.toSet() != daemonPeers.map { it.mac }.toSet()) {
                    DiagLog.i(TAG, "device list: ${e.peers.size} near: " + e.peers.joinToString { "${Redact.name(it.name)}/${Redact.mac(it.mac)}/${it.model}" })
                }
                setDaemonPeers(e.peers)
            }
            is Event.Transfer -> synchronized(this) {
                if (sendWatches[e.out.mac]?.helper == true) return
                val now = android.os.SystemClock.elapsedRealtime()
                // A send started from the system share sheet has no watch here. Once the last round is
                // well over, its "asking" is a new round, not a late copy of the old one.
                val freshRound = !sendWatches.containsKey(e.out.mac) && e.out.state == SendState.Asking &&
                    now - (cancelledAt[e.out.mac] ?: 0L) >= 4_000L && now - (sendEndedAt[e.out.mac] ?: 0L) >= 4_000L
                if (freshRound) cancelledAt.remove(e.out.mac)
                if (cancelledAt.containsKey(e.out.mac) && !sendWatches.containsKey(e.out.mac)) return
                if (sendWatches[e.out.mac]?.preparation?.dispatchedAt == null && sendWatches.containsKey(e.out.mac)) return
                sendWatches[e.out.mac]?.let { w ->
                    // Sent again right after a cancel: the cancelled round's last events can still be on their
                    // way. Before this round's "asking", a cancel or progress seen soon after dispatch is theirs.
                    if (!w.roundSeen) {
                        val since = now - (w.preparation.dispatchedAt ?: now)
                        val stale = since < LATE_EVENT_MS && (e.out.state == SendState.Cancelled || e.out.state == SendState.Sending)
                        if (stale) {
                            DiagLog.i(TAG, "ignoring a late ${e.out.state} for ${Redact.mac(e.out.mac)} from the previous send")
                            return
                        }
                        w.roundSeen = true
                    }
                }
                val before = _outgoing.value[e.out.mac]
                if (before?.state == SendState.Sending && e.out.state == SendState.Asking) return
                if (!freshRound && before != null && !before.active && e.out.state == SendState.Asking) return
                // The daemon's final state reaches us twice (its socket and the module's relay).
                if (!e.out.active && before != null && !before.active && before.state == e.out.state) return
                if (e.out.active && now - (cancelledAt[e.out.mac] ?: 0L) < 4_000L) return
                var out = e.out
                if (out.state == SendState.Sending) {
                    // The same progress arrives from the socket and from the module with different byte
                    // counts; taking both makes the bar jump back and forth.
                    if (relayed) relayedProgressAt[out.mac] = now
                    else if (now - (relayedProgressAt[out.mac] ?: 0L) < 3_000L) return
                    if (before?.state == SendState.Sending && before.total == out.total && out.sent <= before.sent) return
                    out = out.copy(speed = meter("out:${out.mac}").update(now, out.sent))
                } else {
                    meters.remove("out:${out.mac}")
                    relayedProgressAt.remove(out.mac)
                }
                sendWatches[out.mac]?.let { w ->
                    if (!w.acked || before?.state != out.state || out.sent > before.sent) w.lastEventAt = now
                    w.acked = true
                }
                _outgoing.update { it + (out.mac to out) }
                stats.send(out.mac, out, if (relayed) "module" else "daemon")
                updateFastSendMarker()
                if (out.state == SendState.Asking && out.sent == 0L) refreshWakeWhileAsking(out.mac)
                if (!e.out.active) {
                    sendEndedAt[e.out.mac] = now
                    if (e.out.state == SendState.Delivered || e.out.state == SendState.Declined) presence.vouch(e.out.mac)
                    sendWatches.remove(e.out.mac)?.preparation?.cancel()
                    BleWakeAdvertiser.stop(wakeFor(e.out.mac))
                    stagedOutgoing.remove(e.out.mac)?.deleteRecursively()
                }
            }
            is Event.IncomingAsk -> {
                rememberNames(listOf(e.incoming.from))
                if (hasEnded(e.incoming.id)) return
                if (!receivingNow()) {
                    // The radio is up only for a send of ours.
                    end(e.incoming.id) // the relayed copy of this request is ignored
                    DiagLog.i(TAG, "declined a request: receiving is ${_receiveMode.value}")
                    sendAnswer(e.incoming.id, false)
                    return
                }
                // The second copy of a request must not put an accepted transfer back to "asking".
                if (_incoming.value.any { it.id == e.incoming.id && it.state != ReceiveState.Asking }) return
                // Heard here first: the share app may be frozen with the same request sitting unread in its
                // socket. Wake it now so the system card comes up together with this notification.
                if (!relayed && askedAt[e.incoming.id] == null) pingModule()
                askedAt.putIfAbsent(e.incoming.id, android.os.SystemClock.elapsedRealtime())
                _incoming.update { listOf(e.incoming) + it.filterNot { i -> i.id == e.incoming.id } }
                Notifier.ask(e.incoming)
            }
            is Event.Receiving -> synchronized(this) {
                if (hasEnded(e.id)) return
                val previous = _incoming.value.firstOrNull { it.id == e.id }
                if (previous?.state == ReceiveState.Receiving &&
                    !Watchdog.acceptProgress(previous.received, previous.total, e.received, e.total)) return
                val now = android.os.SystemClock.elapsedRealtime()
                val speed = meter("in:${e.id}").update(now, e.received)
                // Accepted on the system card, or before this process existed: there is no entry yet.
                val watch = recvWatches.getOrPut(e.id) { RecvWatch(now) }
                if (previous == null || e.received > previous.received) watch.lastActivityAt = now
                askedAt.remove(e.id)
                _incoming.update { l ->
                    if (l.none { it.id == e.id }) {
                        listOf(Incoming(e.id, ctx.getString(R.string.apple_device), total = e.total, state = ReceiveState.Receiving, received = e.received, speed = speed)) + l
                    } else l.map {
                        if (it.id == e.id) it.copy(state = ReceiveState.Receiving, received = e.received, total = e.total.takeIf { t -> t > 0 } ?: it.total, speed = speed)
                        else it
                    }
                }
                _incoming.value.firstOrNull { it.id == e.id }?.let { stats.receive(it); Notifier.progress(it) }
            }
            is Event.Received -> {
                end(e.id)
                recvWatches.remove(e.id); askedAt.remove(e.id)
                _incoming.update { l -> l.filterNot { it.id == e.id } }
                Notifier.cancelAsk(e.id)
                stats.received(e.id, "${e.paths.size} file(s) " + e.paths.joinToString { Redact.file(it.substringAfterLast('/')) })
                val done = { paths: List<String> ->
                    refreshInbox()
                    autoOpen(e.id) {
                        if (paths.size == 1) Received.openReceived(ctx, paths[0], background = true)
                        else Received.openFolder(ctx, background = true, dir = SaveDirs.locate(ctx, paths.firstOrNull().orEmpty()).substringBeforeLast('/'))
                    }
                }
                // The daemon's own event and the module's relayed copy both arrive here; move and open once.
                if (!firstReceived(e.id)) return
                if (SaveDirs.moving(ctx)) Thread({ done(moveReceived(e.paths)) }, "airdrop-move").start() else done(e.paths)
            }
            is Event.ShowFile -> {
                DiagLog.i(TAG, "the module asked for ${if (e.path.isBlank()) "the folder" else "the file"} to be shown")
                if (e.path.isBlank()) Received.openFolder(ctx) else Received.openReceived(ctx, e.path)
            }
            is Event.UrlsReceived -> {
                end(e.id)
                recvWatches.remove(e.id); askedAt.remove(e.id)
                _incoming.update { l -> l.filterNot { it.id == e.id } }
                Notifier.cancelAsk(e.id)
                autoOpen(e.id) {
                    // Links come from a nearby device: only web links are ever opened, never other schemes.
                    val url = e.urls.firstOrNull(::isWebUrl)
                    if (url == null) {
                        DiagLog.w(TAG, "received link is not a web address; not opening it")
                        return@autoOpen
                    }
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (runCatching { ctx.startActivity(i) }.isFailure) RadioInstaller.viewAsRoot(url, "text/html")
                }
            }
            is Event.Withdrawn -> {
                stats.received(e.id, "withdrawn by the sender")
                end(e.id)
                recvWatches.remove(e.id); askedAt.remove(e.id)
                _incoming.update { l -> l.filterNot { it.id == e.id } }
                Notifier.cancelAsk(e.id)
            }
            is Event.Failed -> {
                stats.received(e.id, "FAILED: ${e.reason}")
                end(e.id)
                recvWatches.remove(e.id); askedAt.remove(e.id)
                _incoming.update { l ->
                    l.map { if (it.id == e.id) it.copy(state = ReceiveState.Failed, reason = e.reason) else it }
                }
                Notifier.cancelAsk(e.id)
            }
            is Event.Status -> {
                val wasOn = _status.value.on
                _status.value = e
                // A radio started for a send: the discovery asked for before the session existed is lost.
                if (e.on && !wasOn && _discovering.value) askDiscover(true)
                if (e.coexWanted) _coexRequestFailed.value = false
                keepMode(e)
            }
            is Event.Inbox -> {
                daemonInbox = e.files
                publishInbox()
            }
            is Event.Wake -> {
                DiagLog.i(TAG, "the module asked for a receiver to be woken; advertising the AirDrop BLE wake")
                wakeReceiver("wake", WAKE_ASKED_MS)
            }
            Event.Unknown -> Unit
        }
    }

    private val opened = object : java.util.LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 64
    }

    private fun autoOpen(id: Long, open: () -> Unit) {
        if (!autoOpenReceived || synchronized(opened) { opened.put(id, true) } != null) return
        Thread({ runCatching(open).onFailure { DiagLog.w(TAG, "could not open what was received", it) } }, "airdrop-open").start()
    }

    var autoOpenReceived: Boolean
        get() = prefs.getBoolean("auto_open", true)
        set(v) = prefs.edit().putBoolean("auto_open", v).apply()
}
