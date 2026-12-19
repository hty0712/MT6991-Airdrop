package com.airdrop.android.xposed

import android.app.Application
import android.os.SystemClock
import com.airdrop.android.daemon.NativeReceive
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import com.airdrop.android.daemon.CardSends
import com.airdrop.android.daemon.Cmd
import com.airdrop.android.daemon.DaemonClient
import com.airdrop.android.daemon.Event
import com.airdrop.android.daemon.ISLAND_STAMP_KEY
import com.airdrop.android.daemon.Incoming
import com.airdrop.android.daemon.Outgoing
import com.airdrop.android.daemon.SendState
import com.airdrop.android.daemon.SendNames
import com.airdrop.android.daemon.Watchdog
import com.airdrop.android.daemon.Ipc
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

object Island {
    private const val ACTIVITY = "com.oplus.oshare.ui.ReceiveDialogActivity"

    /** Hooks that log every field the system card is given, names included; only for working on the card. */
    private const val CARD_PROBES = false

    private const val S_ASK = 0
    private const val S_PROGRESS = 1
    private const val S_DONE = 2
    private const val S_CANCELLED = 4
    private const val S_FAILED = 5

    private lateinit var module: Module
    private lateinit var app: Application
    private val live = ConcurrentHashMap<Long, Incoming>()
    @Volatile private var current: Long = -1
    @Volatile private var lastPercent = -1
    private lateinit var client: DaemonClient

    @Volatile private var sendCard: SendCard? = null
    private class SendTrack(val task: String, var lastPct: Int = -1)
    private val sendTracks = ConcurrentHashMap<String, SendTrack>()
    private val peerNames = ConcurrentHashMap<String, String>()
    private val cards = CardSends()
    internal fun beginSend(mac: String) = cards.begin(mac)
    internal fun cancelledSend(mac: String) = cards.blocked(mac)

    @Synchronized private fun onSendEvent(o: Outgoing, fromApp: Boolean) {
        if (o.active && !cards.progress(o.mac, fromApp)) return
        if (!o.active) cards.finish(o.mac)
        val c = sendCard ?: return
        val track = sendTracks[o.mac]
        when {
            o.active -> {
                if (track == null) {
                    val t = SendTrack("airdrop-send-${o.mac}-${System.currentTimeMillis()}")
                    sendTracks[o.mac] = t
                    c.begin(app, t.task, peerNames[o.mac] ?: o.mac, 1)
                    module.log(android.util.Log.INFO, Module.TAG, "send card up for ${com.airdrop.android.daemon.Redact.mac(o.mac)}", null)
                } else if (o.state == SendState.Sending && o.total > 0) {
                    val pct = (o.sent * 100 / o.total).toInt().coerceIn(0, 100)
                    if (pct != track.lastPct) { track.lastPct = pct; c.progress(app, track.task, pct) }
                }
            }
            track != null -> {
                sendTracks.remove(o.mac)
                when (o.state) {
                    SendState.Delivered -> { c.progress(app, track.task, 100); c.finished(app, track.task) }
                    SendState.Declined -> c.declined(app, track.task)
                    SendState.Cancelled -> c.cancelled(app, track.task)
                    else -> c.failed(app, track.task)
                }
            }
        }
    }

    private val streamBoxes = ConcurrentHashMap<String, File>()

    private fun helperAvailable(): Boolean = runCatching {
        File(module.moduleApplicationInfo.nativeLibraryDir, "libairid.so").let { it.isFile && it.canExecute() }
    }.getOrDefault(false)

    internal fun streamFile(mac: String, paths: List<String>, urls: List<String>, size: Long, fromApp: Boolean): Boolean {
        if (!helperAvailable()) return false
        if (!com.airdrop.android.daemon.streamSingle(mac, size, paths.size, urls.size) || bridgeToken() == null) return false
        // Resolve in the share app's namespace. The helper need not traverse our private cache.
        val source = runCatching { android.system.Os.readlink(paths.single()) }.getOrNull()
            ?.takeIf { com.airdrop.android.daemon.daemonReadsInPlace(it) }
        if (fromApp) streamBoxes[mac] = requireNotNull(File(storagePath(paths.single())).parentFile)
        relay(org.json.JSONObject().put("ev", "stream_send").put("mac", mac)
            .put("path", source).put("size", size)
            .put("paths", org.json.JSONArray(paths)).put("from_app", fromApp).toString())
        return true
    }

    fun dispatchSend(
        mac: String, paths: List<String>, urls: List<String>, totalBytes: Long = -1L,
        asked: Long = System.currentTimeMillis(),
        onUnreachable: () -> Unit,
    ) {
        // Cancellation can arrive while files are being staged.
        if ((cancelledAt[mac] ?: 0L) >= asked) return
        if (streamFile(mac, paths, urls, totalBytes, fromApp = true)) return
        client.send(Cmd.send(mac, paths, urls), ttlMs = 10_000L) {
            onUnreachable()
        }
    }

    /** Copies still running for a send from the app, so a cancel stops them instead of waiting them out. */
    private val preparing = ConcurrentHashMap<String, com.airdrop.android.daemon.SendPreparation>()

    private val cancelledAt = ConcurrentHashMap<String, Long>()

    // A closing share sheet must not stop discovery while a send is waiting for the phone.
    private val keepingAwake = ConcurrentHashMap<String, Runnable>()
    private val sendNeedsDiscovery get() = keepingAwake.isNotEmpty()

    private fun stopDiscoveryIfIdle() {
        if (!appWantsDiscovery && !SharePanel.isScanning) client.send(Cmd.discover(false), ttlMs = 0)
    }

    internal fun askAppToWake(mac: String) {
        relay(org.json.JSONObject().put("ev", "send_wake").put("mac", mac).toString())
    }

    // Archive creation can outlast the iPhone's listening window. Keep BLE fresh without
    // repeatedly disabling discovery for the other senders that share the daemon.
    private fun keepAwakeWhileAsking(mac: String) {
        val start = SystemClock.elapsedRealtime()
        val pulse = object : Runnable {
            override fun run() {
                if (keepingAwake[mac] !== this) return
                val elapsed = SystemClock.elapsedRealtime() - start
                if (elapsed >= Watchdog.ASK_ANSWER_MS) {
                    if (keepingAwake.remove(mac, this)) stopDiscoveryIfIdle()
                    return
                }
                if (!nativeReceiving()) {
                    askAppToWake(mac)
                    if (elapsed >= KEEP_AWAKE_EVERY_MS) {
                        com.airdrop.android.ble.BleWakeAdvertiser.refresh("keeping the receiver awake")
                    }
                    client.send(Cmd.discover(true), ttlMs = 0)
                }
                nativeHandler.postDelayed(this, KEEP_AWAKE_EVERY_MS)
            }
        }
        if (keepingAwake.putIfAbsent(mac, pulse) == null) nativeHandler.post(pulse)
    }

    private fun stopKeepingAwake(mac: String) {
        val pulse = keepingAwake.remove(mac) ?: return
        nativeHandler.removeCallbacks(pulse)
        stopDiscoveryIfIdle()
    }

    private const val KEEP_AWAKE_EVERY_MS = 4_000L

    @Synchronized fun cancelSendCard(mac: String) {
        cards.cancel(mac)
        cancelledAt[mac] = System.currentTimeMillis()
        stopKeepingAwake(mac)
        val t = sendTracks.remove(mac) ?: return
        runCatching { sendCard?.cancelled(app, t.task) }
    }

    @Synchronized private fun cancelSends(task: String?): Boolean {
        val targets = sendTracks.filterValues { task == null || it.task == task }
        for (mac in targets.keys) {
            val owner = cards.cancel(mac)
            cancelSendCard(mac)
            if (owner == CardSends.Owner.App) {
                relayToApp(org.json.JSONObject().put("ev", "identity_cancel").put("mac", mac).toString())
            } else {
                client.send(Cmd.cancel(mac), ttlMs = 0)
            }
            SharePanel.onEvent(Event.Transfer(Outgoing(mac, SendState.Cancelled)))
        }
        return targets.isNotEmpty()
    }

    fun install(m: Module, application: Application, loader: ClassLoader) {
        module = m; app = application
        WireProgress.init(application)
        stamp()
        val bridge = openBridge(loader)
        try {
            setupCards(loader, bridge)
        } catch (t: Throwable) {
            m.log(android.util.Log.ERROR, Module.TAG, "card setup failed", t)
        }
        client = DaemonClient(onConnected = ::onDaemonConnection, onEvent = { onEvent(it, false) }, onRaw = ::relay)
        client.start()
        if (bridge != null) runCatching { observeNativeReceive(loader, bridge) }
            .onFailure { module.log(android.util.Log.WARN, Module.TAG, "Native receive observer unavailable", it) }
        cleanStaleSendDirs()
        try { SharePanel.install(m, app, loader, client, bridge) } catch (t: Throwable) { m.log(android.util.Log.ERROR, Module.TAG, "share panel setup failed", t) }
        runCatching { bridge?.close() }
        try { listenForApp() } catch (t: Throwable) { m.log(android.util.Log.ERROR, Module.TAG, "app bridge failed", t) }
        try { holdShareStateAtSource() } catch (t: Throwable) { m.log(android.util.Log.ERROR, Module.TAG, "share-state hook failed", t) }
        try { keepSessionAlive() } catch (t: Throwable) { m.log(android.util.Log.ERROR, Module.TAG, "session keeper failed", t) }
    }

    @Volatile private var wantDiscover = false
    /** Whether the app's screens want the daemon discovering; the share panel must not stop it under them. */
    val appWantsDiscovery get() = wantDiscover || sendNeedsDiscovery
    private val native = NativeReceive()
    internal fun nativeReceiving() = native.active(SystemClock.elapsedRealtime())

    // Match OShare's own lifecycle messages, never the phone's payload or identity.
    // Multiple versions obfuscate these method names differently.
    private fun observeNativeReceive(loader: ClassLoader, bridge: DexKitBridge) {
        val hooks = linkedMapOf<Method, Boolean>()
        for ((marker, finished) in listOf(
            "onMsgReceive onP2pConnected" to false,
            "Receive task is negotiation!" to false,
            "Receive task has been finished!" to true,
        )) {
            val hits = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create().usingStrings(marker)))
            for (hit in hits) {
                val method = runCatching { hit.getMethodInstance(loader) }.getOrNull() ?: continue
                // A shared handler containing both strings must not end the handoff early.
                hooks[method] = finished && hooks[method] != false
            }
        }
        var installed = 0
        for ((method, finished) in hooks) runCatching {
            module.hook(method).intercept(XposedInterface.Hooker { chain ->
                runCatching { nativeSignal(finished) }
                chain.proceed()
            })
            if (!finished) installed++
        }
        module.log(android.util.Log.INFO, Module.TAG, "OnePlus receive observers: $installed", null)
    }

    private val nativeHandler by lazy { android.os.Handler(worker.looper) }
    private val resumeDiscovery = object : Runnable {
        override fun run() {
            if (nativeReceiving()) {
                nativeHandler.postDelayed(this, 500)
                return
            }
            SharePanel.resumeAfterReceive()
            if (appWantsDiscovery) client.send(Cmd.discover(true))
        }
    }

    private fun nativeSignal(finished: Boolean) {
        val at = SystemClock.elapsedRealtime()
        val wasActive = native.active(at)
        if (finished && !wasActive) return
        native.signal(at, finished)
        nativeHandler.post {
            if (!wasActive && !finished) {
                if (appWantsDiscovery) client.send(Cmd.discover(false))
                SharePanel.pauseForReceive()
                module.log(android.util.Log.INFO, Module.TAG, "Yielding to native OnePlus receive", null)
            }
            relay(org.json.JSONObject().put("ev", "native_receive").put("at", at).put("finished", finished).toString())
            nativeHandler.removeCallbacks(resumeDiscovery)
            nativeHandler.postDelayed(resumeDiscovery, native.remaining(SystemClock.elapsedRealtime()))
        }
    }

    private fun onDaemonConnection(up: Boolean) {
        SharePanel.onConnection(up)
        if (!up) {
            keepingAwake.keys.toList().forEach(::stopKeepingAwake)
            coexActive = false
            sessionOn = null // the daemon restarts when the channel changes; wait for its new status
            return
        }
        if (appWantsDiscovery && !nativeReceiving()) {
            module.log(android.util.Log.INFO, Module.TAG, "daemon is back; asking for discovery again", null)
            client.send(Cmd.discover(true))
        }
        client.send(Cmd.status())
    }

    /**
     * Where the share app stages files for the daemon. The daemon only takes files under `/data/media/0`
     * (see the outbox patch), so stage in the app's external cache: its `/storage/emulated/0/Android/data/...`
     * path is the same tree as `/data/media/0/Android/data/...`, which both the daemon and the helper accept.
     */
    internal fun shareSendBox(ctx: Context): File = File(ctx.externalCacheDir ?: ctx.cacheDir, "owly-send")

    /**
     * The path the daemon/helper must be given for a file created through `/storage/emulated/0`: they check
     * the canonical `/data/media/0/...` tree, and `/storage/emulated/0` is a FUSE mount (not a link), so the
     * path must be spelled that way.
     */
    internal fun mediaDataPath(path: String): String =
        if (path.startsWith("/storage/emulated/0/")) "/data/media/0/" + path.removePrefix("/storage/emulated/0/") else path

    /** The inverse of [mediaDataPath], for paths this process deletes itself. */
    internal fun storagePath(path: String): String =
        if (path.startsWith("/data/media/0/")) "/storage/emulated/0/" + path.removePrefix("/data/media/0/") else path

    private fun cleanStaleSendDirs() = runCatching {
        val cutoff = System.currentTimeMillis() - 6 * 3_600_000L
        listOf(File(app.cacheDir, "owly-send"), shareSendBox(app)).forEach { dir ->
            dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
        }
    }

    @Volatile private var sessionOn: Boolean? = null
    @Volatile private var coexActive = false
    private val mt6991 = com.airdrop.android.daemon.RadioInstaller.isMt6991()
    private var lastNudge = 0L
    private var lastWriteLog = 0L
    private var lastEvent: String? = null
    private var lastEventAt = 0L

    @Volatile private var lastReceived: String? = null

    @Volatile private var lastReceivedAt = 0L

    @Volatile private var lastCardOpenAt = 0L

    @Volatile private var lastShareSeen = -1

    @Volatile private var keepUntil = 0L

    private fun inFlight() = System.currentTimeMillis() < keepUntil

    private fun keepSession(ms: Long) {
        keepUntil = maxOf(keepUntil, System.currentTimeMillis() + ms)
    }

    private fun holdShareStateAtSource() {
        val sys = android.provider.Settings.System::class.java
        val crClass = android.content.ContentResolver::class.java
        val int = Int::class.javaPrimitiveType
        val specs = listOfNotNull(
            runCatching { sys.getDeclaredMethod("putInt", crClass, String::class.java, int) }.getOrNull(),
            runCatching { sys.getDeclaredMethod("putIntForUser", crClass, String::class.java, int, int) }.getOrNull(),
            runCatching { sys.getDeclaredMethod("putString", crClass, String::class.java, String::class.java) }.getOrNull(),
            runCatching { sys.getDeclaredMethod("putStringForUser", crClass, String::class.java, String::class.java, int) }.getOrNull(),
        )
        for (m in specs) {
            module.hook(m).intercept(XposedInterface.Hooker { chain ->
                if (nativeReceiving() || chain.getArg(1) != SHARE_STATE_KEY) return@Hooker chain.proceed()
                val v = chain.getArg(2)
                val shown = v?.toString()
                noteWriter(shown)
                if ((shown == "2" || v == null) && inFlight()) {
                    module.log(
                        android.util.Log.INFO, Module.TAG,
                        "mode -> ${shown ?: "cleared"} during a transfer, holding 1 (${writer()})", null,
                    )
                    writeShareState(chain.getArg(0) as android.content.ContentResolver, 1)
                    true
                } else {
                    chain.proceed()
                }
            })
            module.log(android.util.Log.INFO, Module.TAG, "hooked ${m.name} for $SHARE_STATE_KEY", null)
        }
    }

    private fun noteWriter(shown: String?) {
        val now = System.currentTimeMillis()
        if (shown == "1" || now - lastWriteLog < 5_000) return
        lastWriteLog = now
        module.log(
            android.util.Log.INFO, Module.TAG,
            "receive mode -> ${shown ?: "cleared"} by ${writer()}", null,
        )
    }

    private fun writer(): String = Throwable().stackTrace
        .filter { !it.className.startsWith("com.airdrop.android") && !it.className.startsWith("java.") && !it.className.startsWith("android.") }
        .take(3)
        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
        .ifEmpty { "unknown" }

    private fun writeShareState(cr: android.content.ContentResolver, v: Int) {
        runCatching { android.provider.Settings.System.putInt(cr, SHARE_STATE_KEY, v) }
    }

    private val shareState get() = runCatching {
        android.provider.Settings.System.getInt(app.contentResolver, SHARE_STATE_KEY, -1)
    }.getOrDefault(-1)

    private fun keepSessionAlive() {
        val cr = app.contentResolver
        val looper = worker.looper
        val observer = object : android.database.ContentObserver(android.os.Handler(looper)) {
            override fun onChange(selfChange: Boolean) {
                checkSession()
            }
        }
        cr.registerContentObserver(android.provider.Settings.System.getUriFor(SHARE_STATE_KEY), false, observer)
        val timer = android.os.Handler(looper)
        timer.post(object : Runnable {
            override fun run() {
                checkSession()
                timer.postDelayed(this, 5_000)
            }
        })
        client.send(Cmd.status())
    }

    private fun checkSession() {
        if (nativeReceiving()) return
        lastShareSeen = shareState
        when (lastShareSeen) {
            2 -> if (inFlight()) {
                module.log(android.util.Log.INFO, Module.TAG, "mode dropped to contacts mid-transfer, holding 1", null)
                putShareState(1)
            }
            1 -> if (!mt6991 && sessionOn == false && System.currentTimeMillis() - lastNudge > NUDGE_GAP_MS) {
                lastNudge = System.currentTimeMillis()
                module.log(android.util.Log.INFO, Module.TAG, "no session, riding the 0 -> 1 edge", null)
                nudgeSession()
            }
        }
    }

    private fun nudgeSession() {
        putShareState(0)
        android.os.Handler(worker.looper).postDelayed({
            var tries = 0
            while (tries < 4) {
                if (nativeReceiving()) return@postDelayed
                putShareState(1)
                if (shareState == 1) return@postDelayed
                tries++
                module.log(android.util.Log.WARN, Module.TAG, "the share mode came back as ${shareState} after the nudge; retry $tries", null)
                runCatching { Thread.sleep(1_000) }
            }
            module.log(android.util.Log.ERROR, Module.TAG, "could not put the share mode back to 1; AirDrop stays off until the user turns it on", null)
        }, 1_000)
    }

    private fun putShareState(v: Int) {
        runCatching {
            android.provider.Settings.System.putInt(app.contentResolver, SHARE_STATE_KEY, v)
        }.onFailure { module.log(android.util.Log.WARN, Module.TAG, "cannot write $SHARE_STATE_KEY=$v", it) }
    }

    private val appPkg get() = module.moduleApplicationInfo.packageName

    private const val APP_NS_FALLBACK = "com.airdrop.android"

    @Volatile private var appNs: String? = null

    /** Resolved once: asking the package manager for every relayed event costs a binder call each time. */
    private fun appNamespace(): String = appNs
        ?: runCatching { app.packageManager.getLaunchIntentForPackage(appPkg)?.component?.className }
            .getOrNull()
            ?.substringBeforeLast('.')
            ?.takeIf { it.isNotBlank() }
            ?.also { appNs = it }
        ?: APP_NS_FALLBACK

    @Volatile private var token: String? = null
    @Volatile private var tokenReadAt = 0L

    /** The bridge token, re-read from disk at most every few seconds instead of once per event. */
    private fun bridgeToken(): String? {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = token
        if (cached != null && now - tokenReadAt < TOKEN_TTL_MS) return cached
        return Ipc.moduleToken(app).also { token = it; tokenReadAt = now }
    }

    private const val TOKEN_TTL_MS = 10_000L

    private val worker by lazy { android.os.HandlerThread("airdrop-bridge").apply { start() } }

    private fun listenForApp() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val sender = if (android.os.Build.VERSION.SDK_INT >= 34) sentFromUid else -1
                module.log(
                    android.util.Log.INFO,
                    Module.TAG,
                    "app command cmd=${i.getStringExtra("cmd")} from uid $sender (app uid ${appUid()})",
                    null,
                )
                if (!fromApp(sender, i)) return
                when (i.getStringExtra("cmd")) {
                    // Lets the app tell a running module from a share app that is not running at all.
                    "ping" -> {
                        // The ping is also how the app thaws this process after the system froze it. A frozen
                        // reader may have missed lines, or lost its connection; ask again so a dead socket
                        // shows up now (the write fails and the client reconnects) instead of in 50 s.
                        client.send(Cmd.status(), ttlMs = 0)
                        relay("{\"ev\":\"pong\",\"daemon\":${client.isConnected}}")
                    }
                    "discover" -> {
                        val on = i.getBooleanExtra("on", false)
                        module.log(android.util.Log.INFO, Module.TAG, "app asked to discover=$on", null)
                        wantDiscover = on
                        // The open share panel still needs the daemon's discovery.
                        if (!on && !com.airdrop.android.daemon.mayStopDaemonDiscovery(SharePanel.isScanning || sendNeedsDiscovery)) Unit
                        else if (!on || !nativeReceiving()) client.send(Cmd.discover(on), ttlMs = 15_000L)
                    }
                    "cancel" -> i.getStringExtra("mac")?.let {
                        cancelledAt[it] = System.currentTimeMillis()
                        stopKeepingAwake(it)
                        preparing.remove(it)?.cancel()
                        client.send(Cmd.cancel(it))
                    }
                    "send" -> handleSend(i)
                    "answer" -> {
                        val id = i.getLongExtra("id", -1)
                        val yes = i.getBooleanExtra("accept", false)
                        module.log(android.util.Log.INFO, Module.TAG, "answering the daemon for id=$id accept=$yes", null)
                        client.send(Cmd.answer(id, yes), ttlMs = 15_000L) {
                            module.log(android.util.Log.WARN, Module.TAG, "answer for id=$id never reached the daemon", null)
                        }
                    }
                    "open" -> relayShow(i.getStringExtra("name"), i.getBooleanExtra("folder", false))
                    // What only the app knows: the Apple ID's contact hashes for our BLE wake, the Contacts
                    // Only devices its search found, and the listed devices that no longer answer.
                    "identity" -> {
                        com.airdrop.android.ble.BleWakeAdvertiser.setContactHashes(i.getStringExtra("hashes"))
                        val peers = runCatching { org.json.JSONArray(i.getStringExtra("peers") ?: "[]") }.getOrNull()
                        val list = if (peers == null) emptyList() else (0 until peers.length()).mapNotNull { n ->
                            peers.optJSONObject(n)?.let { o -> o.optString("mac").takeIf { it.isNotBlank() }?.let { it to o.optString("name") } }
                        }
                        SharePanel.setIdentity(list, i.getStringArrayListExtra("absent")?.toSet().orEmpty())
                    }
                    // Progress of a send the app runs for the panel (an Apple ID send), shown like the daemon's.
                    "event" -> i.getStringExtra("json")?.let { json ->
                        runCatching { onEvent(com.airdrop.android.daemon.parseEvent(org.json.JSONObject(json)), true) }
                            .onFailure { module.log(android.util.Log.WARN, Module.TAG, "bad event from the app", it) }
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            app, r, android.content.IntentFilter(Ipc.ACTION_REQUEST),
            null, android.os.Handler(worker.looper), ContextCompat.RECEIVER_EXPORTED,
        )

        module.log(android.util.Log.INFO, Module.TAG, "bridge ready ($BUILD)", null)
    }

    private const val BUILD = "fix31-stable"

    private const val SHARE_STATE_KEY = "oshare_state"

    private const val NUDGE_GAP_MS = 60_000L

    private const val ASK_HOLD_MS = 3 * 60_000L

    private const val TRANSFER_HOLD_MS = 60_000L

    private const val VIEW_WINDOW_MS = 10 * 60_000L

    private fun appUid(): Int = try {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageUid(appPkg, 0)
    } catch (_: Exception) {
        -2
    }

    private fun tokenOk(given: String?): Boolean {
        // Commands are rare and must see a freshly provisioned token at once: read it, and refresh the cache.
        val mine = Ipc.moduleToken(app).also { token = it; tokenReadAt = android.os.SystemClock.elapsedRealtime() } ?: return false
        return given != null && java.security.MessageDigest.isEqual(given.toByteArray(), mine.toByteArray())
    }

    private fun fromApp(sentFromUid: Int, i: Intent): Boolean {
        // The token is always required. A sender Android positively identifies as some other app is refused outright.
        val expected = appUid()
        if (sentFromUid >= 0 && expected >= 0 && sentFromUid != expected) {
            module.log(android.util.Log.WARN, Module.TAG, "ignoring a command from uid $sentFromUid", null)
            return false
        }
        return tokenOk(i.getStringExtra("token"))
    }

    private val stager = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "airdrop-stage").apply { isDaemon = true }
    }

    private fun failSend(mac: String, why: String) = relay(
        org.json.JSONObject().put("ev", "transfer").put("mac", mac).put("state", "failed").put("error", why).toString(),
    )

    private fun handleSend(i: Intent) {
        val mac = i.getStringExtra("mac") ?: return
        beginSend(mac)
        val clip = i.clipData
        val uris = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        val text = i.getStringExtra("text").orEmpty()
        val asked = System.currentTimeMillis()
        val cancelled = { (cancelledAt[mac] ?: 0L) >= asked }
        relay(org.json.JSONObject().put("ev", "transfer").put("mac", mac).put("state", "asking").toString())
        stager.execute {
            val box = File(shareSendBox(app), java.util.UUID.randomUUID().toString()).apply { mkdirs() }
            val paths = ArrayList<String>()
            val copy = com.airdrop.android.daemon.SendPreparation()
            preparing[mac] = copy
            if (cancelled()) copy.cancel()
            val used = SendNames()
            try {
                // Files the app found in shared storage: root reads them in place, so only a link is made.
                val directNames = i.getStringArrayListExtra("direct_names").orEmpty()
                val directPaths = i.getStringArrayListExtra("direct_paths").orEmpty()
                for ((name, target) in directNames.zip(directPaths)) {
                    if (!com.airdrop.android.daemon.daemonReadsInPlace(target)) error("refusing a direct path outside shared storage")
                    val link = File(box, used.claim(name))
                    android.system.Os.symlink(target, link.path)
                    paths += mediaDataPath(link.path)
                }
                for (uri in uris) {
                    // Copied, not linked: the daemon resolves links and refuses anything in the app's own cache.
                    if (cancelled()) error("cancelled")
                    val f = File(box, used.claim(nameOf(uri)))
                    val input = app.contentResolver.openInputStream(uri) ?: error("Cannot open shared file")
                    copy.copy(input, f)
                    paths += mediaDataPath(f.path)
                }
            } catch (t: Throwable) {
                box.deleteRecursively()
                if (cancelled()) {
                    module.log(android.util.Log.INFO, Module.TAG, "send cancelled while its files were being read", null)
                } else {
                    module.log(android.util.Log.WARN, Module.TAG, "can't read the shared files", t)
                    failSend(mac, "Could not read the shared file")
                }
                return@execute
            } finally {
                preparing.remove(mac, copy)
            }
            if (cancelled()) {
                box.deleteRecursively()
                return@execute
            }
            val urls = ArrayList<String>()
            if (text.isNotEmpty()) {
                if (com.airdrop.android.daemon.isWebUrl(text)) urls += text
                else paths += mediaDataPath(File(box, used.claim("text.txt")).apply { writeText(text) }.path)
            }
            if (paths.isEmpty() && urls.isEmpty()) {
                box.deleteRecursively()
                failSend(mac, "Nothing to send")
                return@execute
            }
            dispatchSend(mac, paths, urls, totalBytes = i.getLongExtra("total_bytes", -1L), asked = asked) {
                module.log(android.util.Log.WARN, Module.TAG, "send to ${com.airdrop.android.daemon.Redact.mac(mac)} never reached the daemon", null)
                failSend(mac, "The AirDrop service is not responding")
            }
        }
    }

    private fun nameOf(u: android.net.Uri): String {
        app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.let { n -> return n.replace('/', '_') }
        }
        return u.lastPathSegment?.substringAfterLast('/') ?: "shared-file"
    }

    private val RELAYED = setOf(
        "native_receive",
        "peers", "transfer", "incoming", "receiving", "received", "urls", "withdrawn", "failed", "show", "wake", "send_wake", "pong", "search",
        "identity_send", "identity_cancel", "stream_send",
    )

    /** Sends one event line to the app, the way daemon events reach it. */
    fun relayToApp(json: String) = relay(json)

    private val lastRelayAt = ConcurrentHashMap<String, Long>()
    @Volatile private var lastRelayLog = 0L
    @Volatile private var lastOutgoingLog = 0L

    @Volatile private var lastQuietLine = ""

    /** Tells the app the share panel started or stopped searching for iPhones. */
    fun relaySearch(on: Boolean) = relay("{\"ev\":\"search\",\"on\":$on}")

    private fun relay(line: String) {
        try {
            val j = org.json.JSONObject(line) // parsed once; this runs for every line the daemon sends
            val ev = j.optString("ev")
            if (ev == "transfer" || ev == "receiving") {
                val key = ev + ":" + j.optString("mac", j.optString("id"))
                val st = j.optString("state")
                val total = j.optLong("total")
                val done = total > 0 && j.optLong(if (ev == "transfer") "sent" else "received") >= total
                val progress = (ev == "receiving") || st == "sending"
                val now = System.currentTimeMillis()
                if (progress && !done && now - (lastRelayAt[key] ?: 0L) < 250L) return
                lastRelayAt[key] = now
                if (!progress || now - lastRelayLog > 2_000L) {
                    lastRelayLog = now
                    module.log(android.util.Log.INFO, Module.TAG, "daemon -> module: ${com.airdrop.android.daemon.Redact.json(line)}", null)
                }
            } else if (ev in RELAYED) {
                module.log(android.util.Log.INFO, Module.TAG, "daemon -> module: ${com.airdrop.android.daemon.Redact.json(line)}", null)
            } else if (line != lastQuietLine) {
                // Status answers repeat every few seconds; one unchanged line in the log is enough.
                lastQuietLine = line
                module.log(android.util.Log.INFO, Module.TAG, "daemon -> module: ${com.airdrop.android.daemon.Redact.json(line)}", null)
            }
            if (ev !in RELAYED) return
            var line = line
            if (ev == "transfer") {
                val st = j.optString("state")
                val mac = j.optString("mac")
                val total = j.optLong("total")
                val fixed = WireProgress.sent(mac, st == "asking" || st == "sending", st == "sending", j.optLong("sent"), total)
                line = j.put("sent", fixed).toString()
            }
            val i = Intent(Ipc.ACTION_EVENT)
                .setPackage(appPkg)
                .setClassName(appPkg, "${appNamespace()}.RelayReceiver")
                .putExtra(Ipc.EXTRA_JSON, line)
                .putExtra(Ipc.EXTRA_TOKEN, bridgeToken() ?: return)
                // Foreground queue: an ordinary broadcast waits behind every other app's and, on Android 14+,
                // is held back for minutes when the receiver is cached.
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            app.sendBroadcast(i)
        } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "could not relay ${com.airdrop.android.daemon.Redact.json(line)}", t)
        }
    }

    @Volatile private var card: LiveCard? = null

    private fun openBridge(loader: ClassLoader): DexKitBridge? = try {
        System.load(File(module.moduleApplicationInfo.nativeLibraryDir, "libdexkit.so").path)
        DexKitBridge.create(loader, true)
    } catch (t: Throwable) {
        module.log(android.util.Log.WARN, Module.TAG, "DexKit unavailable, using known names", t); null
    }

    private fun setupCards(loader: ClassLoader, bridge: DexKitBridge?) {
        try { hookShareStateCorrection(loader, bridge) } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "share-state correction hook failed", t)
        }
        try {
            card = try { LiveCard.find(loader, bridge) } catch (t: Throwable) {
                module.log(android.util.Log.WARN, Module.TAG, "live card lookup failed", t); null
            }
            sendCard = try { SendCard.find(loader, bridge) } catch (t: Throwable) {
                module.log(android.util.Log.WARN, Module.TAG, "send card lookup failed", t); null
            }
            module.log(android.util.Log.INFO, Module.TAG, if (sendCard != null) "using the send card" else "send card not found", null)
            if (card == null && sendCard != null) hookCardButtons(loader)
            if (card != null) {
                hookCardButtons(loader)
                if (CARD_PROBES) {
                    CardProbe.install(module, app, loader)
                    CardDataProbe.install(module, loader)
                }
                module.log(android.util.Log.INFO, Module.TAG, "using the live-activity card", null)
            } else {
                module.log(android.util.Log.WARN, Module.TAG, "live card not found, falling back to the full-screen dialog", null)
                if (bridge != null) {
                    hookByString(bridge, loader, "oshare_receive_ack_ok", accept = true)
                    hookByString(bridge, loader, "oshare_receive_reject", accept = false)
                    hookByString(bridge, loader, "oshare_receive_cancel", accept = false)
                }
            }
        } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "card setup incomplete", t)
        }
    }

    private fun hookCardButtons(loader: ClassLoader) {
        val call = loader.loadClass(LiveCard.PROVIDER).getDeclaredMethod(
            "call", String::class.java, String::class.java, android.os.Bundle::class.java,
        )
        module.hook(call).intercept(XposedInterface.Hooker { chain ->
            if (nativeReceiving()) return@Hooker chain.proceed()
            val method = runCatching { chain.getArg(0) as? String }.getOrNull()
            val arg = runCatching { chain.getArg(1) as? String }.getOrNull()
            val extras = runCatching { chain.getArg(2) as? android.os.Bundle }.getOrNull()
            val event = extras?.getString("event")
            val id = current
            val waiting = id >= 0 && live.containsKey(id)

            module.log(
                android.util.Log.INFO, Module.TAG,
                "card call method=$method arg=${com.airdrop.android.daemon.Redact.text(arg.toString())} event=$event " +
                    "waiting=$waiting live=${live.keys} extras=${extras?.keySet()?.sorted()}",
                null,
            )

            if (method.equals("pull", ignoreCase = true)) {
                return@Hooker chain.proceed()
            }

            noteCardEvent(event, extras)
            if (event == "cancelTask") {
                val task = extras.getString("taskId") ?: extras.getString("task_id")
                    ?: arg?.takeIf { it.startsWith("airdrop-send-") }
                if (cancelSends(task)) return@Hooker consumedBundle()
            }
            when {
                event == "accept" && waiting -> {
                    client.send(Cmd.answer(id, true))
                    lastPercent = 0
                    try { card?.percent(app, 0) } catch (t: Throwable) {
                        module.log(android.util.Log.WARN, Module.TAG, "progress card", t)
                    }
                    android.os.Bundle()
                }
                event == "accept" -> {
                    if (openAfterReceive()) {
                        runCatching { card?.done(app) }
                        consumedBundle()
                    } else chain.proceed()
                }
                event == "decline" || event == "cancel" -> {
                    if (waiting) {
                        client.send(Cmd.answer(id, false)); live.remove(id); current = -1
                    }
                    chain.proceed()
                }
                else -> {
                    openAfterReceive()
                    chain.proceed()
                }
            }
        })
    }

    private fun consumedBundle() = android.os.Bundle().apply {
        putBoolean("consumed", true)
        putInt("call_result", 0)
    }

    private fun findStateCorrection(loader: ClassLoader, bridge: DexKitBridge?): Method? {
        val int = Int::class.javaPrimitiveType
        fun ok(m: Method) = java.lang.reflect.Modifier.isStatic(m.modifiers) && m.returnType == int &&
            m.parameterTypes.contentEquals(arrayOf(android.content.Context::class.java, int))
        if (bridge != null) runCatching {
            bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create().usingStrings("correctionOShareState: sync global state to")))
                .forEach { hit ->
                    val cls = loader.loadClass(hit.className)
                    cls.declaredMethods.firstOrNull { it.name == hit.methodName && ok(it) }?.let { return it }
                }
        }
        for ((c, n) in listOf("m1" to "f", "r1" to "g")) {
            runCatching {
                loader.loadClass("com.oplus.oshare.utils.$c").declaredMethods.firstOrNull { it.name == n && ok(it) }?.let { return it }
            }
        }
        return null
    }

    private fun hookShareStateCorrection(loader: ClassLoader, bridge: DexKitBridge?) {
        val m = findStateCorrection(loader, bridge) ?: error("state correction method not found")
        module.hook(m).intercept(XposedInterface.Hooker { chain ->
            val asked = chain.getArg(1) as Int
            val corrected = chain.proceed() as Int
            if (!nativeReceiving() && coexActive && asked == 1 && corrected != 1) {
                runCatching {
                    val ctx = chain.getArg(0) as android.content.Context
                    android.provider.Settings.System.putInt(ctx.contentResolver, "oshare_state", 1)
                }
                module.log(
                    android.util.Log.INFO, Module.TAG,
                    "honored Everyone while Wi-Fi coexistence is active",
                    null,
                )
                return@Hooker 1
            }
            corrected
        })
        module.log(android.util.Log.INFO, Module.TAG, "share-state correction is hooked", null)
    }

    private fun noteCardEvent(event: String?, extras: android.os.Bundle?) {
        val now = System.currentTimeMillis()
        if (event == null) {
            if (extras != null && now - lastEventAt > 2_000) {
                lastEventAt = now
                module.log(android.util.Log.INFO, Module.TAG, "card tapped, keys=${extras.keySet()}", null)
            }
            return
        }
        if (event == lastEvent && now - lastEventAt < 2_000) return
        lastEvent = event
        lastEventAt = now
        module.log(android.util.Log.INFO, Module.TAG, "card event=$event id=$current", null)
    }

    private fun openAfterReceive(): Boolean {
        val name = lastReceived ?: return false
        val now = System.currentTimeMillis()
        if (now - lastReceivedAt > VIEW_WINDOW_MS) return false
        if (live.isNotEmpty() || current >= 0) return false
        if (now - lastCardOpenAt < 2_000) return false
        lastCardOpenAt = now
        module.log(android.util.Log.INFO, Module.TAG, "card tapped after a receive", null)
        relayShow(name, false)
        return true
    }

    private fun offerOpen(c: LiveCard) {
        val name = lastReceived
        val details = if (name.isNullOrBlank()) "已接收" else "已接收 $name"
        val json = org.json.JSONObject()
            .put("panel_title", "接收完成").put("capsule_title", "已接收").put("detailsText", details)
            .put("accept_text", "開啟").put("reject_text", "關閉").put("isB0Show", true)
            .put("isShowProcess", false).put("showConfirm", true).put("showCancel", true)
            .put("showD1", true).put("isShowLottie", false).put("isE4Show", false)
            .put("accept", "開啟").put("reject", "關閉").put("cancel_text", "開啟").toString()
        val pushed = runCatching { c.pushData(json) }.getOrElse {
            module.log(android.util.Log.WARN, Module.TAG, "cannot offer the card's Open button", it)
            return
        }
        module.log(android.util.Log.INFO, Module.TAG, "offered the card's Open button ($pushed push(es))", null)
    }

    private const val RECEIVED_DIR = "primary:Download/AirDrop"
    private const val STORAGE = "com.android.externalstorage.documents"

    /**
     * The app knows where received files were moved to (Download/AirDrop or the folders the user chose), so
     * it is asked to show them; the module opens Download/AirDrop itself only if the app cannot be reached.
     */
    private fun relayShow(name: String?, folder: Boolean) {
        val path = if (folder || name.isNullOrBlank()) "" else "Download/Owly/$name"
        module.log(android.util.Log.INFO, Module.TAG, if (path.isEmpty()) "asking the app to show the folder" else "asking the app to show ${com.airdrop.android.daemon.Redact.file(name.orEmpty())}", null)
        if (runCatching { relay(org.json.JSONObject().put("ev", "show").put("path", path).toString()) }.isSuccess) return
        val dir = android.provider.DocumentsContract.buildDocumentUri(STORAGE, RECEIVED_DIR)
        if (!showFolder(dir)) {
            module.log(android.util.Log.ERROR, Module.TAG, "cannot show the received folder either", null)
        }
    }

    private fun showFolder(uri: android.net.Uri): Boolean = runCatching {
        app.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setComponent(
                    android.content.ComponentName(
                        "com.android.documentsui", "com.android.documentsui.files.FilesActivity",
                    ),
                )
                .setDataAndType(uri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
                .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, uri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrElse {
        module.log(android.util.Log.WARN, Module.TAG, "cannot open Download/AirDrop either", it)
        false
    }

    private fun hookByString(bridge: DexKitBridge, loader: ClassLoader, key: String, accept: Boolean) {
        val found = bridge.findMethod(
            FindMethod.create().matcher(MethodMatcher.create().usingStrings(key))
        ).filter { it.className.startsWith(ACTIVITY) }
        if (found.isEmpty()) {
            module.log(android.util.Log.WARN, Module.TAG, "no handler found for $key", null)
            return
        }
        for (md in found) {
            val method: Method = md.getMethodInstance(loader) ?: continue
            module.hook(method).intercept(XposedInterface.Hooker { chain ->
                val id = current
                if (!nativeReceiving() && id >= 0 && live.containsKey(id)) {
                    client.send(Cmd.answer(id, accept))
                    if (!accept) { live.remove(id); current = -1 }
                    try { chain.proceed() } catch (t: Throwable) { null }
                } else chain.proceed()
            })
            module.log(android.util.Log.INFO, Module.TAG, "hooked ${md.className}.${md.methodName} for $key", null)
        }
    }

    private fun onEvent(raw: Event, fromApp: Boolean) {
        if (raw is Event.Transfer && raw.out.active && cancelledSend(raw.out.mac)) return
        // Progress the app reports (its own streamed and Apple ID sends) counts bytes the socket took, which is
        // already what went out. Only the daemon's count runs ahead of the radio (it reads into a spool) and is
        // held back to the radio's byte counter. Clamping the app's count too showed 28% at 66%.
        val e = if (raw is Event.Transfer && !fromApp) {
            val o = raw.out
            Event.Transfer(o.copy(sent = WireProgress.sent(o.mac, o.active, o.state == SendState.Sending, o.sent, o.total)))
        } else raw
        SharePanel.onEvent(e)
        try {
            when (e) {
                is Event.IncomingAsk -> {
                    keepSession(ASK_HOLD_MS)
                    val inc = e.incoming
                    live[inc.id] = inc
                    current = inc.id
                    lastPercent = -1
                    val c = card
                    if (c != null) askCard(c, inc) else show(askIntent(inc))
                    module.log(android.util.Log.INFO, Module.TAG, "incoming from ${com.airdrop.android.daemon.Redact.name(inc.from)}; live card raised", null)
                }
                is Event.Receiving -> {
                    if (e.received > 0) keepSession(TRANSFER_HOLD_MS)
                    val i = live[e.id] ?: return
                    val total = e.total.takeIf { it > 0 } ?: i.total
                    val pct = if (total > 0) (e.received * 100 / total).toInt().coerceIn(0, 100) else 0
                    if (pct != lastPercent) {
                        lastPercent = pct
                        val c = card
                        if (c != null) c.percent(app, pct) else show(stateIntent(S_PROGRESS).putExtra("key_receive_percent", pct))
                    }
                }
                is Event.Received -> {
                    keepUntil = 0
                    lastReceived = e.paths.lastOrNull()?.substringAfterLast('/')
                    lastReceivedAt = System.currentTimeMillis()
                    val i = live.remove(e.id) ?: return
                    if (current == e.id) current = -1
                    val c = card
                    if (c != null) {
                        lastPercent = 100
                        runCatching { c.percent(app, 100) }
                        val finishedAt = lastReceivedAt
                        val h = android.os.Handler(worker.looper)
                        h.postDelayed({ if (lastReceivedAt == finishedAt) runCatching { c.done(app) } }, 700)
                    } else show(stateIntent(S_DONE).putExtra("key_mime_type", mimeOf(e.paths.firstOrNull() ?: (i.singleName ?: ""))))
                }
                is Event.UrlsReceived -> {
                    keepUntil = 0
                    if (current == e.id) current = -1
                    live.remove(e.id) ?: return
                    val c = card
                    if (c != null) c.done(app) else show(stateIntent(S_DONE).putExtra("key_mime_type", "http/*"))
                }
                is Event.Withdrawn -> { keepUntil = 0; if (current == e.id) current = -1; if (live.remove(e.id) != null) { val c = card; if (c != null) c.senderCancelled(app) else show(stateIntent(S_CANCELLED)) } }
                is Event.Failed -> { keepUntil = 0; if (current == e.id) current = -1; if (live.remove(e.id) != null) { val c = card; if (c != null) c.failed(app) else show(stateIntent(S_FAILED)) } }
                is Event.Transfer -> {
                    keepSession(TRANSFER_HOLD_MS)
                    if (!e.out.active) streamBoxes.remove(e.out.mac)?.let { box -> stager.execute { box.deleteRecursively() } }
                    if (e.out.state == SendState.Asking) keepAwakeWhileAsking(e.out.mac)
                    else stopKeepingAwake(e.out.mac)
                    runCatching { onSendEvent(e.out, fromApp) }.onFailure { module.log(android.util.Log.WARN, Module.TAG, "send card update failed", it) }
                    val nowLog = System.currentTimeMillis()
                    if (e.out.state != SendState.Sending || nowLog - lastOutgoingLog > 2_000L) {
                        lastOutgoingLog = nowLog
                        module.log(android.util.Log.INFO, Module.TAG, "outgoing ${e.out.state} ${e.out.sent}/${e.out.total} to ${com.airdrop.android.daemon.Redact.mac(e.out.mac)}${e.out.error.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""}", null)
                    }
                }
                is Event.Peers -> {
                    e.peers.forEach { peerNames[it.mac] = it.name }
                    module.log(
                    android.util.Log.INFO,
                    Module.TAG,
                    "discovery returned ${e.peers.size}: " + e.peers.joinToString { "${com.airdrop.android.daemon.Redact.name(it.name)}/${com.airdrop.android.daemon.Redact.mac(it.mac)}" },
                    null,
                )
                }
                is Event.Status -> {
                    // A socket can reconnect before the new channel has a live AWDL session.
                    val ready = e.on && sessionOn != true
                    sessionOn = e.on
                    if (ready && (appWantsDiscovery || SharePanel.isScanning) && !nativeReceiving()) {
                        client.send(Cmd.discover(true), ttlMs = 0)
                    }
                    coexActive = e.coexWanted && e.coexActive
                }
                else -> Unit
            }
        } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "event failed", t)
        }
    }

    private fun askCard(c: LiveCard, i: Incoming) {
        val names = i.fileNames + i.urls
        val ext = { n: String -> n.substringAfterLast('.', "").lowercase() }
        val images = names.count { ext(it) in setOf("jpg", "jpeg", "png", "heic", "heif", "gif", "webp") }
        val videos = names.count { ext(it) in setOf("mov", "mp4", "m4v", "mkv") }
        val kind = when { images > 0 && images == names.size -> "image"; videos > 0 && videos == names.size -> "video"; else -> "" }
        try {
            c.ask(i.from, i.model, i.count, kind, images, videos) {
                if (live.remove(i.id) != null) { client.send(Cmd.answer(i.id, false)); if (current == i.id) current = -1 }
            }
            c.show(app)
            module.log(android.util.Log.INFO, Module.TAG, "raised the live card for ${com.airdrop.android.daemon.Redact.name(i.from)}", null)
        } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "live card unavailable, using the dialog", t)
            show(askIntent(i))
        }
    }

    private fun askIntent(i: Incoming) = stateIntent(S_ASK)
        .putExtra("key_sender_name", i.from)
        .putExtra("key_sender_sub_name", i.model)
        .putExtra("key_sender_is_ios", true)
        .putExtra("key_data_name", i.singleName ?: itemsLabel(i.count))
        .putExtra("key_data_num", i.count)
        .putExtra("key_data_size", android.text.format.Formatter.formatFileSize(app, i.total))
        .putExtra("key_mime_type", mimeOf(i.fileNames.firstOrNull() ?: if (i.urls.isNotEmpty()) "x.url" else ""))

    private fun stateIntent(state: Int) = Intent()
        .setClassName(app.packageName, ACTIVITY)
        .putExtra("key_receive_state", state)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun itemsLabel(n: Int): String {
        val l = app.resources.configuration.locales[0]
        return when {
            l.language != "zh" -> "$n items"
            l.country in setOf("CN", "SG") || l.script == "Hans" -> "$n 个项目"
            else -> "$n 個項目"
        }
    }

    private fun show(i: Intent) = app.startActivity(i)

    private fun mimeOf(name: String): String {
        if (name.endsWith(".url")) return "http/*"
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    private fun stamp() {
        try {
            Settings.Global.putString(app.contentResolver, ISLAND_STAMP_KEY, System.currentTimeMillis().toString())
        } catch (t: Throwable) {
            module.log(android.util.Log.WARN, Module.TAG, "could not stamp module state", t)
        }
    }
}
