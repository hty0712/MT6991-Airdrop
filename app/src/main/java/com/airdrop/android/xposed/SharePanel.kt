package com.airdrop.android.xposed

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import com.airdrop.android.ble.BleWakeAdvertiser
import com.airdrop.android.daemon.Cmd
import com.airdrop.android.daemon.DaemonClient
import com.airdrop.android.daemon.Event
import com.airdrop.android.daemon.SendPreparation
import com.airdrop.android.daemon.SendNames
import com.airdrop.android.daemon.SendState
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.Executors

object SharePanel {
    private const val PREFIX = "airdrop:"
    private lateinit var app: Application
    private lateinit var module: Module
    private lateinit var client: DaemonClient
    private lateinit var loader: ClassLoader
    private lateinit var wrapper: Class<*>
    private lateinit var extended: Class<*>
    private lateinit var state: Class<*>
    private lateinit var manager: Class<*>
    private val main = Handler(Looper.getMainLooper())
    private val files = Executors.newSingleThreadExecutor()
    private val peers = LinkedHashMap<String, Any>()
    private val phases = HashMap<String, String>()
    private val lastSig = HashMap<String, String>()

    private fun own(name: String, fallback: String, vararg args: Any): String = runCatching {
        val id = app.resources.getIdentifier(name, "string", app.packageName)
        if (id == 0) fallback else if (args.isEmpty()) app.getString(id) else app.getString(id, *args)
    }.getOrDefault(fallback)
    private val outgoing = HashMap<String, File>()
    private val preparing = HashMap<String, SendPreparation>() // main thread only
    private val adapters = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    @Volatile private var ready = false
    @Volatile private var scanning = false
    val isScanning get() = scanning

    // main thread only
    private var daemonList: List<com.airdrop.android.daemon.Peer> = emptyList()
    private var identityPeers: List<Pair<String, String>> = emptyList()
    private var absent: Set<String> = emptySet()
    /** Devices only the app's Apple ID search sees: sends to them go through the app, not the daemon. */
    private val identityKeys = HashSet<String>()
    /** Sends going through the app's Apple ID, decided when each started (main thread only). */
    private val identitySends = HashSet<String>()

    /** From the app: the Contacts Only devices its identity found, and the devices that no longer answer. */
    fun setIdentity(peers: List<Pair<String, String>>, gone: Set<String>) {
        if (!ready) return
        main.post {
            identityPeers = peers
            absent = gone.mapTo(HashSet()) { it.lowercase() }
            rebuild()
        }
    }

    /** The panel's AirDrop devices: the daemon's and the identity's, less those that have gone. */
    private fun rebuild() {
        val shown = LinkedHashMap<String, String>()
        for (p in daemonList) if (p.mac.lowercase() !in absent) shown[PREFIX + p.mac] = p.name
        val daemonKeys = daemonList.mapTo(HashSet()) { (PREFIX + it.mac).lowercase() }
        identityKeys.clear()
        for ((mac, name) in identityPeers) {
            val key = PREFIX + mac
            if (key.lowercase() in daemonKeys || mac.lowercase() in absent) continue
            shown[key] = name
            identityKeys += key
        }
        synchronized(peers) {
            for ((key, name) in shown) {
                val d = peers.getOrPut(key) { extended.getDeclaredConstructor().apply { isAccessible = true }.newInstance().also {
                    call(it, "w", key); call(it, "P", key); call(it, "O", 0); call(it, "I", deviceState("IDLE"))
                } }
                call(d, "F", name); call(d, "D", System.currentTimeMillis())
            }
            peers.keys.removeAll { it !in shown && it !in outgoing }
        }
        refresh()
    }

    private class Names(val wrapper: Class<*>, val extended: Class<*>, val manager: Class<*>, val service: Class<*>)

    private fun resolve(l: ClassLoader, bridge: DexKitBridge?): Names? {
        val intent = Intent::class.java
        var service: Class<*>? = null; var wrapper: Class<*>? = null
        for (n in 1..24) {
            val c = runCatching { l.loadClass("com.oplus.oshare.OShareClient\$$n") }.getOrNull() ?: continue
            val send = c.declaredMethods.firstOrNull { it.name == "sendData" && it.parameterCount == 2 && it.parameterTypes[0] == intent } ?: continue
            val x = send.parameterTypes[1]
            if (c.declaredMethods.any { it.name == "cancelTask" && it.parameterCount == 1 && it.parameterTypes[0] == x }) { service = c; wrapper = x; break }
        }
        if (service == null || wrapper == null) return null
        fun isExt(c: Class<*>) = c.superclass == wrapper && runCatching { c.getDeclaredConstructor() }.isSuccess
        var extended: Class<*>? = null
        if (bridge != null) runCatching {
            extended = bridge.findClass(FindClass.create().matcher(ClassMatcher.create().superClass(wrapper.name)))
                .mapNotNull { runCatching { l.loadClass(it.name) }.getOrNull() }.firstOrNull { isExt(it) }
        }
        fun isManager(c: Class<*>): Boolean {
            val ms = generateSequence(c) { it.superclass }.flatMap { it.declaredMethods.asSequence() }.toList()
            return ms.any { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == c } &&
                ms.any { it.name == "m" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java && it.returnType == wrapper } &&
                ms.any { it.name == "n" && it.parameterCount == 0 && java.util.List::class.java.isAssignableFrom(it.returnType) } &&
                ms.any { it.name == "r" && it.parameterCount == 0 }
        }
        var manager: Class<*>? = null
        if (bridge != null) runCatching {
            manager = bridge.findClass(
                FindClass.create().matcher(
                    ClassMatcher.create().addMethod(
                        MethodMatcher.create().returnType(wrapper.name).paramTypes(String::class.java.name),
                    ),
                ),
            ).mapNotNull { runCatching { l.loadClass(it.name) }.getOrNull() }.firstOrNull { isManager(it) }
        }
        for (name in listOf("v9.d", "w9.d")) if (extended == null) extended = runCatching { l.loadClass(name) }.getOrNull()?.takeIf { isExt(it) }
        for (name in listOf("v9.a", "w9.a")) if (manager == null) manager = runCatching { l.loadClass(name) }.getOrNull()?.takeIf { isManager(it) }
        return Names(wrapper, extended ?: return null, manager ?: return null, service)
    }

    fun install(m: Module, a: Application, l: ClassLoader, c: DaemonClient, bridge: DexKitBridge?) {
        val version = a.packageManager.getPackageInfo(a.packageName, 0).longVersionCode
        val names = resolve(l, bridge)
        if (names == null) {
            m.log(Log.WARN, Module.TAG, "share panel: this share-app build ($version) is not recognised; panel bridge off", null)
            return
        }
        module = m; app = a; client = c; loader = l
        wrapper = names.wrapper; extended = names.extended; manager = names.manager
        m.log(Log.INFO, Module.TAG, "share panel build $version: device=${wrapper.name} ext=${extended.name} manager=${manager.name}", null)
        state = l.loadClass("com.oplus.oshare.OplusOshareState")
        val adapter = l.loadClass("com.oplus.oshare.ui.DeviceAdapter")
        val activity = l.loadClass("com.oplus.oshare.ui.ShareActivity")
        val service = names.service
        BleWakeAdvertiser.attach(a)
        fun method(type: Class<*>, name: String, vararg args: Class<*>) = type.getDeclaredMethod(name, *args).apply { isAccessible = true }
        val list = method(manager, "n"); val get = method(manager, "m", String::class.java)
        val label = method(adapter, "q", state, wrapper)
        val resume = method(activity, "onResume"); val destroy = method(activity, "onDestroy")
        val sendMethod = method(service, "sendData", Intent::class.java, wrapper)
        val cancel = method(service, "cancelTask", wrapper)
        listOf("a", "n").forEach { method(wrapper, it) }
        listOf("w", "P", "F").forEach { method(wrapper, it, String::class.java) }
        method(wrapper, "O", Int::class.javaPrimitiveType!!); method(wrapper, "I", Any::class.java)
        method(wrapper, "D", Long::class.javaPrimitiveType!!); method(wrapper, "H", Int::class.javaPrimitiveType!!)
        method(manager, "h"); method(manager, "r"); extended.getDeclaredConstructor()
        for (ctor in adapter.declaredConstructors) m.hook(ctor).intercept(XposedInterface.Hooker { chain ->
            val result = chain.proceed(); synchronized(adapters) { adapters.add(chain.thisObject) }; result
        })
        m.hook(list).intercept(XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            if (Island.nativeReceiving()) return@Hooker result
            val original = result as? List<*> ?: emptyList<Any>()
            ArrayList(original.filterNotNull().filterNot { key(it).startsWith(PREFIX) }).apply { synchronized(peers) { addAll(peers.values) } }
        })
        m.hook(get).intercept(XposedInterface.Hooker { chain -> synchronized(peers) { peers[chain.getArg(0) as? String] } ?: chain.proceed() })
        m.hook(label).intercept(XposedInterface.Hooker { chain ->
            val device = chain.getArg(1); val key = key(device)
            if (!key.startsWith(PREFIX)) chain.proceed() else synchronized(phases) { phases[key] } ?: "AirDrop"
        })
        m.hook(resume).intercept(XposedInterface.Hooker { chain -> val result = chain.proceed(); main.post { startScan() }; result })
        m.hook(destroy).intercept(XposedInterface.Hooker { chain ->
            if (!(chain.thisObject as Activity).isChangingConfigurations) main.post { stopScan() }; chain.proceed()
        })
        m.hook(sendMethod).intercept(XposedInterface.Hooker { chain ->
            val key = key(chain.getArg(1))
            if (!key.startsWith(PREFIX)) chain.proceed() else { val intent = Intent(chain.getArg(0) as Intent); main.post { SharePanel.send(key, intent) }; null }
        })
        m.hook(cancel).intercept(XposedInterface.Hooker { chain ->
            val key = key(chain.getArg(0))
            if (!key.startsWith(PREFIX)) chain.proceed() else { main.post { SharePanel.cancel(key) }; null }
        })
        ready = true
        m.log(Log.INFO, Module.TAG, "OnePlus Share 17.2.36 panel bridge installed", null)
    }

    private val methods = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>()

    /** Looked up once per (class, name, arity): this runs for every list refresh and progress step. */
    private fun call(obj: Any, name: String, vararg args: Any?): Any? {
        val type = if (obj is Class<*>) obj else obj.javaClass
        val method = methods.getOrPut("${type.name}#$name/${args.size}") {
            generateSequence(type) { it.superclass }.flatMap { it.declaredMethods.asSequence() }
                .first { it.name == name && it.parameterCount == args.size }
                .apply { isAccessible = true }
        }
        return method.invoke(if (obj is Class<*>) null else obj, *args)
    }
    private fun key(device: Any?) = if (device == null) "" else runCatching { call(device, "a") as? String }.getOrNull().orEmpty()
    private fun deviceState(name: String): Any = requireNotNull(state.enumConstants).first { (it as Enum<*>).name == name }
    private val renewScan = object : Runnable {
        override fun run() {
            if (!scanning || Island.nativeReceiving()) return
            BleWakeAdvertiser.start("panel", 300_000)
            main.postDelayed(this, 240_000)
        }
    }
    fun pauseForReceive() {
        main.post {
            if (ready && scanning && Island.nativeReceiving()) {
                main.removeCallbacks(renewScan)
                client.send(Cmd.discover(false))
                if (outgoing.isEmpty()) BleWakeAdvertiser.stop("panel")
                refresh()
            }
        }
    }

    fun resumeAfterReceive() {
        main.post {
            if (ready && scanning && !Island.nativeReceiving()) {
                startScan()
                refresh()
            }
        }
    }

    private fun startScan() {
        scanning = true
        if (Island.nativeReceiving()) return
        main.removeCallbacks(renewScan)
        renewScan.run()
        client.send(Cmd.discover(true))
        runCatching { Island.relaySearch(true) }
    }
    private fun stopScan() {
        scanning = false
        main.removeCallbacks(renewScan)
        // The app's own screen may still be discovering on the same daemon.
        if (com.airdrop.android.daemon.mayStopDaemonDiscovery(Island.appWantsDiscovery)) client.send(Cmd.discover(false))
        runCatching { Island.relaySearch(false) }
        if (outgoing.isEmpty()) BleWakeAdvertiser.stop("panel")
    }
    fun onConnection(connected: Boolean) {
        if (!ready) return
        if (!connected) {
            main.post { failAll("The AirDrop service restarted") }
            return
        }
        main.post { if (scanning && !Island.nativeReceiving()) client.send(Cmd.discover(true)) }
    }

    private fun failAll(why: String) {
        // An Apple ID send runs in the app, not the daemon: a daemon restart does not end it.
        for (key in outgoing.keys.toList()) {
            if (key in identitySends) continue
            outgoing.remove(key)?.let { f -> files.execute { f.deleteRecursively() } }
            preparing.remove(key)?.cancel()
            show(key, "TRANSIT_FAILED", why, 0)
            main.postDelayed({ if (!outgoing.containsKey(key)) show(key, "IDLE", null, 0) }, 3000)
        }
        if (!scanning) BleWakeAdvertiser.stop("panel")
    }
    private var refreshPending = false
    private fun refresh() {
        if (refreshPending) return
        refreshPending = true
        main.post(::refreshAdapters)
    }

    private fun refreshAdapters() {
        refreshPending = false
        runCatching {
            val instance = call(manager, "h")!!; call(instance, "r")
            synchronized(adapters) { adapters.toList() }.forEach { call(it, "notifyDataSetChanged") }
        }.onFailure { module.log(Log.WARN, Module.TAG, "panel refresh failed", it) }
    }
    fun onEvent(event: Event) {
        if (!ready) return
        main.post {
            try {
                when (event) {
                    is Event.Peers -> {
                        daemonList = event.peers
                        rebuild()
                    }
                    is Event.Transfer -> {
                        if (event.out.state != SendState.Cancelled && Island.cancelledSend(event.out.mac)) return@post
                        val key = PREFIX + event.out.mac
                        if (preparing.containsKey(key)) return@post
                        val name = when (event.out.state) {
                            SendState.Asking -> "TRANSIT_WAIT"; SendState.Sending -> "TRANSITING"
                            SendState.Delivered -> "TRANSIT_SUCCESS"; SendState.Declined -> "TRANSIT_REJECT"
                            SendState.Cancelled -> "CANCEL"; SendState.Failed -> "TRANSIT_FAILED"
                        }
                        val pct = (event.out.fraction * 100).toInt()
                        val who = synchronized(peers) { peers[key] }?.let { runCatching { call(it, "j") as? String }.getOrNull() }.orEmpty()
                        val phase = when (event.out.state) {
                            SendState.Asking -> if (who.isBlank()) own("main_oshare_state_waiting_send", "Waiting for recipient") else own("wait_receive_confirm", "Waiting for recipient", who)
                            SendState.Sending -> own("has_sent_percent", "Sent $pct%", "$pct%")
                            SendState.Delivered -> own("main_oshare_state_succes", "Sent")
                            SendState.Declined -> own("main_oshare_state_reject", "Declined")
                            SendState.Cancelled -> own("main_oshare_state_cancel", "Cancelled")
                            // Say why: "Failed" alone gives the user nothing to act on.
                            SendState.Failed -> event.out.error.takeIf { it.isNotBlank() } ?: own("base_oshare_state_transit_failed", "Failed")
                        }
                        if (event.out.state == SendState.Failed) {
                            module.log(Log.WARN, Module.TAG, "panel send to ${com.airdrop.android.daemon.Redact.mac(event.out.mac)} failed: ${event.out.error.ifBlank { "no reason given" }}", null)
                        }
                        val sig = "${event.out.state}:$pct"
                        if (lastSig[key] != sig) { lastSig[key] = sig; show(key, name, phase, pct) }
                        if (!event.out.active) {
                            identitySends.remove(key)
                            preparing.remove(key)?.cancel()
                            outgoing.remove(key)?.let { f -> files.execute { f.deleteRecursively() } }
                            if (!scanning && outgoing.isEmpty()) BleWakeAdvertiser.stop("panel")
                            main.postDelayed({ if (!outgoing.containsKey(key)) { lastSig.remove(key); show(key, "IDLE", null, 0) } }, 3000)
                        }
                    }
                    else -> Unit
                }
            } catch (t: Throwable) { module.log(Log.WARN, Module.TAG, "panel event failed", t) }
        }
    }
    private fun show(key: String, newState: String, phase: String?, progress: Int) {
        val d = synchronized(peers) { peers[key] } ?: return
        runCatching { call(d, "I", deviceState(newState)); call(d, "H", progress) }
            .onFailure { module.log(Log.WARN, Module.TAG, "panel state failed", it) }
        synchronized(phases) { if (phase == null) phases.remove(key) else phases[key] = phase }; refresh()
    }
    private fun cancel(key: String) {
        if (!preparing.containsKey(key)) {
            if (key in identitySends) Island.relayToApp(org.json.JSONObject().put("ev", "identity_cancel").put("mac", key.removePrefix(PREFIX)).toString())
            else client.send(Cmd.cancel(key.removePrefix(PREFIX)), ttlMs = 0)
        }
        if (outgoing.containsKey(key)) {
            identitySends.remove(key)
            outgoing.remove(key)?.let { f -> files.execute { f.deleteRecursively() } }
            preparing.remove(key)?.cancel()
            Island.cancelSendCard(key.removePrefix(PREFIX))
            if (!scanning && outgoing.isEmpty()) BleWakeAdvertiser.stop("panel")
            lastSig.remove(key)
            show(key, "CANCEL", own("main_oshare_state_cancel", "Cancelled"), 0)
            main.postDelayed({ if (!outgoing.containsKey(key)) show(key, "IDLE", null, 0) }, 2000)
        }
    }

    private fun send(key: String, intent: Intent) {
        if (outgoing.containsKey(key)) return cancel(key)
        Island.beginSend(key.removePrefix(PREFIX))
        val task = SendPreparation()
        preparing[key] = task
        // Read here, on the main thread that rebuilds it; the worker below must not touch the set.
        val viaIdentity = key in identityKeys
        if (viaIdentity) identitySends += key else identitySends -= key
        module.log(Log.INFO, Module.TAG, "panel send to ${com.airdrop.android.daemon.Redact.mac(key.removePrefix(PREFIX))} via ${if (viaIdentity) "the Apple ID (app)" else "the daemon"}", null)
        val box = File(Island.shareSendBox(app), UUID.randomUUID().toString())
        outgoing[key] = box; BleWakeAdvertiser.start("panel", 300_000); show(key, "TRANSIT_WAIT", "Preparing", 0)
        files.execute {
            try {
                task.checkActive()
                val uris = LinkedHashSet<Uri>()
                @Suppress("DEPRECATION")
                if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                intent.clipData?.let { clip: ClipData -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) } }
                if (intent.action == "com.oplus.oshare.action.DEVICE_LIST") {
                    intent.setExtrasClassLoader(loader)
                    @Suppress("DEPRECATION") val items = intent.getSerializableExtra("data_list")
                    if (items is Iterable<*>) items.filterNotNull().forEach { item ->
                        item.javaClass.methods.firstOrNull { it.parameterCount == 0 && it.returnType == Uri::class.java }?.invoke(item)?.let { uris.add(it as Uri) }
                    }
                }
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                val paths = arrayListOf<String>(); val urls = arrayListOf<String>()
                // For the faster-sends decision; -1 when any size is unknown.
                var totalBytes = 0L
                if (uris.isEmpty() && com.airdrop.android.daemon.isWebUrl(text)) urls.add(text)
                else {
                    check(box.mkdirs())
                    // Names given out in this send. Not File.exists(): a link to a file this process may not
                    // read looks absent, and the second file of the same name would then collide with it.
                    val used = SendNames()
                    uris.forEachIndexed { index, uri ->
                        task.checkActive()
                        val info = fileInfo(uri, task.signal)
                        val name = info.name.orEmpty().substringAfterLast('/').substringAfterLast('\\').ifBlank { "file-$index" }
                        val size = info.size
                        totalBytes = if (totalBytes < 0 || size < 0) -1L else totalBytes + size
                        val file = File(box, used.claim(name))
                        // A gallery file is linked, not copied: the daemon reads it in place as root.
                        val direct = directSource(uri, info)
                        if (direct != null && runCatching { android.system.Os.symlink(direct, file.path); true }.getOrDefault(false)) {
                            paths.add(Island.mediaDataPath(file.path))
                            return@forEachIndexed
                        }
                        val linked = task.stage(app.contentResolver, uri, size, file, link = { source, length ->
                            val ok = runCatching { android.system.Os.symlink(source, file.path) }.isSuccess
                            if (ok && uris.size == 1) totalBytes = length
                            ok
                        })
                        paths.add(Island.mediaDataPath(file.path))
                        if (!linked && uris.size == 1) totalBytes = file.length()
                    }
                    if (uris.isEmpty() && text.isNotBlank()) paths.add(Island.mediaDataPath(File(box, used.claim("text.txt")).apply { writeText(text) }.path))
                }
                check(paths.isNotEmpty() || urls.isNotEmpty()) { "Nothing shared" }
                val command = Cmd.send(key.removePrefix(PREFIX), paths, urls)
                task.checkActive()
                main.post {
                    if (preparing[key] !== task || outgoing[key] != box) return@post
                    preparing.remove(key)
                    if (viaIdentity) {
                        // A Contacts Only device: the app sends with the Apple ID and reports back as events.
                        Island.relayToApp(
                            org.json.JSONObject().put("ev", "identity_send").put("mac", key.removePrefix(PREFIX))
                                .put("paths", org.json.JSONArray(paths)).put("urls", org.json.JSONArray(urls)).toString(),
                        )
                        return@post
                    }
                    if (Island.streamFile(key.removePrefix(PREFIX), paths, urls, totalBytes, fromApp = false)) {
                        identitySends += key // the app owns progress and cancellation
                        return@post
                    }
                    // Enqueue only while this request still owns the slot, in the same order as cancellation.
                    Island.askAppToWake(key.removePrefix(PREFIX))
                    client.send(command, ttlMs = 10_000L) {
                        main.post { failed(key, box, "The AirDrop service is not responding") }
                    }
                }
            } catch (t: Throwable) {
                if (task.cancelled) return@execute
                module.log(Log.WARN, Module.TAG, "panel send preparation failed", t)
                main.post { failed(key, box, "Cannot read shared file") }
            }
        }
    }

    /**
     * Where root can read [uri] in place, if it is a shared-storage file this process can see whole; null to
     * copy it. The size check catches a pending or half-written MediaStore entry.
     */
    private class FileInfo(val name: String?, val size: Long, val data: String?)

    /**
     * Name, size and file path of [uri] in one query (a large batch of photos otherwise asks the provider
     * three times per file). A provider that refuses the path column is asked again without it.
     */
    private fun fileInfo(uri: Uri, signal: android.os.CancellationSignal): FileInfo {
        fun ask(cols: Array<String>): FileInfo? = app.contentResolver.query(uri, cols, null, null, null, signal)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun col(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
            FileInfo(
                col(OpenableColumns.DISPLAY_NAME)?.let { c.getString(it) },
                col(OpenableColumns.SIZE)?.let { c.getLong(it) } ?: -1L,
                col("_data")?.let { c.getString(it) },
            )
        }
        val full = try {
            ask(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, "_data"))
        } catch (e: android.os.OperationCanceledException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return full ?: runCatching { ask(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)) }
            .onFailure { if (it is android.os.OperationCanceledException) throw it }.getOrNull() ?: FileInfo(null, -1L, null)
    }

    private fun directSource(uri: Uri, info: FileInfo): String? = runCatching {
        if (uri.scheme != "content") return@runCatching null
        val data = info.data ?: return@runCatching null
        val size = info.size.takeIf { it > 0 } ?: return@runCatching null
        val root = com.airdrop.android.daemon.mediaRootPath(data)?.takeIf { com.airdrop.android.daemon.daemonReadsInPlace(it) }
            ?: return@runCatching null
        val seen = File(data)
        root.takeIf { seen.isFile && seen.length() == size }
    }.getOrNull()

    private fun failed(key: String, box: File, reason: String) {
        if (outgoing[key] != box) return
        module.log(Log.WARN, Module.TAG, "panel send to ${com.airdrop.android.daemon.Redact.mac(key.removePrefix(PREFIX))} failed: $reason", null)
        identitySends.remove(key)
        preparing.remove(key)?.cancel()
        outgoing.remove(key)
        files.execute { box.deleteRecursively() }
        if (!scanning && outgoing.isEmpty()) BleWakeAdvertiser.stop("panel")
        show(key, "TRANSIT_FAILED", reason, 0)
    }
}
