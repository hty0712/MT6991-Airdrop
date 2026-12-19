package com.airdrop.android.daemon

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

object RadioInstaller {
    private const val TAG = "AirDrop"

    private const val DIR = "/data/adb/o13"
    private const val START_LOG = "/data/local/tmp/airdrop-start.log"

    private const val LEGACY_MODULE = "/data/adb/modules/owly"


    private const val PREFS = "airdrop"
    private const val KEY_OURS = "radio_installed_by_app"
    private const val KEY_SHARE_ORIG = "share_state_original"

    /** The only models the bundled MT6991 radio stack may be installed on. */
    private val MT6991_MODELS = setOf("OPD2508", "PKT110", "PLB110", "PLC110")

    fun isMt6991(model: String = android.os.Build.MODEL): Boolean =
        model.uppercase(java.util.Locale.ROOT) in MT6991_MODELS

    internal fun assetForModel(model: String): String? = if (isMt6991(model)) "radio-mt6991.zip" else null

    fun hasRoot(): Boolean = su("id", 20).contains("uid=0")

    data class Lsposed(val dbFound: Boolean, val known: Boolean, val enabled: Boolean, val scoped: Boolean)

    fun lsposed(ctx: Context): Lsposed {
        val out = su(
            "CLASSPATH=${ctx.applicationInfo.sourceDir} app_process /system/bin " +
                "com.airdrop.android.daemon.LsposedSetup query ${ctx.packageName} ${Ipc.SHARE_PKG} ${ctx.applicationInfo.sourceDir} 2>&1",
            30,
        )
        if (out.contains("nodb")) return Lsposed(false, false, false, false)
        val line = out.lines().lastOrNull { it.startsWith("known=") } ?: return Lsposed(true, false, false, false)
        return Lsposed(
            true,
            line.contains("known=true"),
            line.contains("enabled=true"),
            line.contains("scoped=true"),
        )
    }

    /**
     * Enables the module in LSPosed and scopes it to the share app. LSPosed keeps its settings in memory, so
     * the module's package is then marked changed, which makes LSPosed read them again; failing that, a
     * reboot applies them. Returns whether the database now says enabled and scoped.
     */
    fun grantLsposed(ctx: Context): Boolean {
        val apk = ctx.applicationInfo.sourceDir
        val out = su(
            "CLASSPATH=$apk app_process /system/bin " +
                "com.airdrop.android.daemon.LsposedSetup grant ${ctx.packageName} ${Ipc.SHARE_PKG} $apk 2>&1",
            30,
        )
        DiagLog.i(TAG, "LSPosed grant: ${out.trim().lines().lastOrNull().orEmpty()}")
        if (!out.contains("granted")) return false
        runCatching {
            val c = android.content.ComponentName(ctx, com.airdrop.android.BootReceiver::class.java)
            val pm = ctx.packageManager
            val keep = android.content.pm.PackageManager.DONT_KILL_APP
            pm.setComponentEnabledSetting(c, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, keep)
            pm.setComponentEnabledSetting(c, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, keep)
        }.onFailure { DiagLog.w(TAG, "could not nudge LSPosed: $it") }
        return true
    }

    /** The last part of the daemon log, enough for a few minutes of STATS lines. */
    fun daemonLogTail(): String = su("tail -c 60000 /data/adb/owly/daemon.log 2>/dev/null", 10)

    /** Restarts the AirDrop session the way turning AirDrop off and on does: share mode 1 -> 0 -> 1. */
    fun cycleShareState() {
        suDetached("settings put system oshare_state 0; sleep 1; settings put system oshare_state 1")
    }

    /** True while an install or reinstall is running; nothing else may start the stack then. */
    @Volatile var installing = false
        private set

    /**
     * Whether any part of the stack is running: the daemon or its watchdog. Either one means a start is
     * under way or the stack is being looked after, and the service script would kill a running daemon.
     */
    fun stackAlive(): Boolean = su(
        "pidof owly >/dev/null && echo ALIVE; kill -0 \"\$(cat $WATCH_PID 2>/dev/null)\" 2>/dev/null && echo ALIVE",
        10,
    ).contains("ALIVE")

    private fun restoreShareState(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SHARE_ORIG, 0).coerceAtLeast(0)

    @Synchronized
    fun uninstall(ctx: Context): String? {
        if (!hasRoot()) return "no root"
        val script = File(ctx.cacheDir, "airdrop-uninstall.sh")
        return try {
            ctx.assets.open("radio-remove.sh").use { input -> script.outputStream().use { input.copyTo(it) } }
            // Probe namespace access first; never repeat a partially executed removal on failure.
            val out = su(
                "if nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then " +
                    "nsenter --mount=/proc/1/ns/mnt -- sh '${script.path}' 2>&1; else sh '${script.path}' 2>&1; fi", 60,
            )
            if (out.lines().any { it.trim() == "SKY_REMOVED" }) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_OURS, false).remove(KEY_SHARE_ORIG)
                    .putBoolean("radio_installed", false).putBoolean("airdrop_on", false).apply()
                null
            } else out.trim().lines().lastOrNull().orEmpty().ifBlank { "unknown" }
        } finally {
            script.delete()
        }
    }

    @Synchronized
    fun install(ctx: Context): Failure? {
        installing = true
        try { return installLocked(ctx) } finally { installing = false }
    }

    private fun installLocked(ctx: Context): Failure? {
        val asset = assetForModel(android.os.Build.MODEL) ?: return Failure.UnsupportedDevice
        if (!hasRoot()) return Failure.NoRoot
        if (su("[ -d $LEGACY_MODULE ] && echo PRESENT", 20).contains("PRESENT")) return Failure.ExistingModule
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SHARE_ORIG)) {
            val now = runCatching { android.provider.Settings.System.getInt(ctx.contentResolver, "oshare_state", 0) }.getOrDefault(0)
            prefs.edit().putInt(KEY_SHARE_ORIG, now.coerceAtLeast(0)).apply()
        }
        val zip = File(ctx.cacheDir, "radio.zip")
        val boot = File(ctx.cacheDir, "airdrop-radio.sh")
        val script = File(ctx.cacheDir, "airdrop-install.sh")
        return try {
            ctx.assets.open(asset).use { input -> zip.outputStream().use { input.copyTo(it) } }
            ctx.assets.open("radio-install.sh").use { input -> script.outputStream().use { input.copyTo(it) } }
            boot.writeText("#!/system/bin/sh\n[ -f $DIR/service.sh ] && cd $DIR && exec sh $DIR/service.sh\n")
            val country = java.util.Locale.getDefault().country.uppercase(java.util.Locale.ROOT)
                .takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "00"
            val owned = if (ours(ctx)) 1 else 0
            val out = su("sh '${script.path}' '${zip.path}' '${boot.path}' '$country' ${restoreShareState(ctx)} $owned 2>&1", 180)
            if (!out.lines().any { it.trim() == "SKY_OK" }) {
                Failure.Unpack(out.trim().takeLast(500))
            } else {
                prefs.edit().putBoolean(KEY_OURS, true).apply()
                // Keep AirDrop off during an update if the user switched it off.
                start(enableAirDrop = owned == 0 || Hub.airdrop.value)
                null
            }
        } catch (e: Exception) {
            Failure.Unpack(e.message ?: "Cannot prepare radio installation")
        } finally {
            script.delete()
            boot.delete()
            zip.delete()
        }
    }

    fun ours(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_OURS, false)

    /**
     * Asks the radio watchdog for a full rebuild on its next pass. Used when the user turns AirDrop back on:
     * that is what people do when the device has stopped showing up, and a stack that only looks healthy
     * would otherwise be left as it is.
     */
    fun requestRestart() {
        suDetached("[ -d /data/adb/owly ] && touch /data/adb/owly/restart-request")
    }

    fun setAirDropMode(on: Boolean) {
        suDetached("settings put system oshare_state ${if (on) 1 else 0}")
    }

    fun provisionToken(ctx: Context, token: String) {
        if (!token.matches(Regex("[0-9a-f]{16,}"))) return
        val script = File(ctx.cacheDir, "bridge-token.sh")
        try {
            script.writeText(
                listOf(
                    "T=\$1",
                    "P=${Ipc.SHARE_PKG}",
                    "[ -d /data/user/0/\$P ] || exit 0",
                    "D=/data/user/0/\$P/files",
                    "[ \"\$(cat \$D/${Ipc.TOKEN_FILE} 2>/dev/null)\" = \"\$T\" ] && exit 0",
                    "mkdir -p \$D; U=\$(stat -c %u /data/user/0/\$P)",
                    "printf '%s' \"\$T\" > \$D/${Ipc.TOKEN_FILE}",
                    "chown \$U:\$U \$D \$D/${Ipc.TOKEN_FILE}; chmod 700 \$D; chmod 600 \$D/${Ipc.TOKEN_FILE}",
                    "restorecon -R \$D 2>/dev/null; echo provisioned",
                ).joinToString("\n", postfix = "\n"),
            )
            val out = su("nsenter --mount=/proc/1/ns/mnt -- sh ${script.path} $token 2>&1 || sh ${script.path} $token", 20)
            DiagLog.i(TAG, "bridge token: ${out.lines().lastOrNull { it.isNotBlank() }?.trim() ?: "unchanged"}")
        } finally {
            script.delete()
        }
    }

    fun restoreWifi() = suDetached("svc wifi enable")

    private const val WATCH_PID = "/data/adb/owly/stack/watch.pid"

    /** Runs the service script unless both the daemon and its watchdog are alive; the script itself is idempotent. */
    private const val START_STACK =
        "[ -f $DIR/service.sh ] || exit 0; " +
            "ps -A | grep -q ' owly\$' && kill -0 \"\$(cat $WATCH_PID 2>/dev/null)\" 2>/dev/null || " +
            "(cd $DIR && setsid sh $DIR/service.sh </dev/null >$START_LOG 2>&1 &)"

    @Synchronized
    fun start(enableAirDrop: Boolean = false) {
        val on = if (enableAirDrop) "[ \"\$(settings get system oshare_state)\" = 1 ] || settings put system oshare_state 1; " else ""
        suDetached(on + START_STACK)
    }

    /** Restarts the watchdog if it died while the daemon kept running; nothing else looks after the radio then. */
    @Synchronized
    fun ensureSupervised() = suDetached(START_STACK)

    /**
     * Asks the system not to restrict this app in the background: without it the foreground service cannot be
     * started from a broadcast, and doze defers the events the share app relays.
     */
    fun protectApp(pkg: String) {
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+"))) return
        suDetached(
            "cmd deviceidle whitelist +$pkg; cmd appops set $pkg RUN_IN_BACKGROUND allow; " +
                "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow; am set-standby-bucket $pkg active",
        )
    }

    /**
     * Launches the share app's process if it is not running, without showing anything: a content-provider
     * lookup from root starts the process, which loads the module. Returns whether it is running afterwards.
     */
    fun wakeShareApp(): Boolean = su(
        "content query --uri content://${Ipc.SHARE_PKG}.androidx-startup/airdrop >/dev/null 2>&1; pidof ${Ipc.SHARE_PKG}",
        15,
    ).trim().lines().firstOrNull()?.trim()?.isNotEmpty() == true

    /** Restarts the share app so a module enabled after it started gets loaded. */
    fun restartShareApp(): Boolean {
        su("am force-stop ${Ipc.SHARE_PKG}", 15)
        return wakeShareApp()
    }

    @Volatile private var bundled: String? = null

    /** The radio version inside this APK; a newer APK does not update the installed radio by itself. */
    fun bundledVersion(ctx: Context): String? = bundled ?: runCatching {
        val asset = assetForModel(android.os.Build.MODEL) ?: return null
        java.util.zip.ZipInputStream(ctx.assets.open(asset)).use { zip ->
            generateSequence { zip.nextEntry }.firstOrNull { it.name == "module.prop" } ?: return null
            zip.bufferedReader().lineSequence().firstOrNull { it.startsWith("version=") }?.removePrefix("version=")?.trim()
        }
    }.getOrNull()?.also { bundled = it }

    fun installedVersion(): String? =
        su("grep ^version= $DIR/module.prop 2>/dev/null", 20).trim().removePrefix("version=").ifEmpty { null }

    /**
     * Saves the full diagnostic report ([Diagnostics.build]) to Download. Personal details are replaced by
     * stable tokens before anything is written; see [Redact].
     */
    fun saveReport(ctx: Context): String? {
        val name = "AirDrop-report-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())}.txt"
        val report = Diagnostics.build(ctx)
        val resolver = ctx.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(report.toByteArray()) }
            values.clear()
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            return "Download/$name"
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            return null
        }
    }

    /** Whether a fresh client gets a status answer from the daemon within five seconds. */
    fun daemonResponsive(): Boolean = responsive()

    /** Runs [cmd] as root for the report; empty when root does not answer. */
    internal fun rootOutput(cmd: String, timeoutSec: Long = 20): String = su(cmd, timeoutSec)

    private const val REBOOTS = "/data/adb/owly/reboots"

    /**
     * Once per boot, the first time root works: saves why the device last restarted and what the radio was
     * doing just before. With root that comes and goes (a root that has to be taken again after every boot,
     * and whose own attempts can crash the device), the moment of the crash is never seen live; this record
     * is taken before the stack starts again, so the logs still end where the last boot with the stack
     * running ended. pstore holds the last kernel messages of the boot before this one (a panic's call
     * trace names the driver); a crash of a root attempt overwrites it, which its trace shows too.
     */
    fun snapshotReboot(): String = su(
        """
        R=$REBOOTS; S=/data/adb/owly
        bid=${'$'}(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
        [ -n "${'$'}bid" ] || exit 0
        [ "${'$'}bid" = "${'$'}(cat ${'$'}R/boot-id 2>/dev/null)" ] && { echo same; exit 0; }
        mkdir -p ${'$'}R; echo "${'$'}bid" > ${'$'}R/boot-id
        out=${'$'}R/${'$'}(date +%Y%m%d-%H%M%S).txt
        {
          echo "recorded: ${'$'}(date '+%Y-%m-%d %H:%M:%S %z'), up ${'$'}(cut -d' ' -f1 /proc/uptime) s"
          for p in sys.boot.reason sys.boot.reason.last ro.boot.bootreason persist.sys.boot.reason; do echo "${'$'}p=${'$'}(getprop ${'$'}p)"; done
          echo "--- previous boot: watchdog log (modified ${'$'}(date -r ${'$'}S/stack/watch.log '+%m-%d %H:%M:%S' 2>/dev/null))"
          tail -n 25 ${'$'}S/stack/watch.log 2>/dev/null
          echo "--- previous boot: radio modules unloaded ${'$'}(cut -d' ' -f2 ${'$'}S/stack/reloads 2>/dev/null || echo 0) time(s) (radio log modified ${'$'}(date -r ${'$'}S/stack/radio.log '+%m-%d %H:%M:%S' 2>/dev/null))"
          tail -n 15 ${'$'}S/stack/radio.log 2>/dev/null
          echo "--- previous boot: daemon log (modified ${'$'}(date -r ${'$'}S/daemon.log '+%m-%d %H:%M:%S' 2>/dev/null))"
          tail -c 200000 ${'$'}S/daemon.log 2>/dev/null | grep -a STATS | tail -n 1
          tail -c 200000 ${'$'}S/daemon.log 2>/dev/null | grep -a -v STATS | tail -n 25
          ls -l /sys/fs/pstore 2>/dev/null
          for f in /sys/fs/pstore/console-ramoops* /sys/fs/pstore/dmesg-ramoops* /proc/last_kmsg; do
            [ -r "${'$'}f" ] || continue
            echo "--- ${'$'}f: matches"
            grep -a -i -E 'panic|oops|BUG:|Unable to handle|Call trace|watchdog|owly|wonder|awdl|coex|reboot' "${'$'}f" | tail -n 80
            echo "--- ${'$'}f: end"
            tail -c 6000 "${'$'}f"
          done
        } > "${'$'}out" 2>&1
        ls -t ${'$'}R/*.txt 2>/dev/null | tail -n +9 | while read f; do rm -f "${'$'}f"; done
        echo "saved ${'$'}out"
        """.trimIndent(),
        20,
    ).trim()

    /** The saved reboot records, newest first, for the report. */
    fun rebootRecords(): String = su(
        "echo \"boot now: up \$(cut -d' ' -f1 /proc/uptime) s, reason=\$(getprop sys.boot.reason)\"; " +
            "for f in \$(ls -t $REBOOTS/*.txt 2>/dev/null | head -n 3); do echo \"===== \$f\"; cat \"\$f\"; done",
        20,
    ).ifBlank { "(none saved)" }

    private fun responsive(): Boolean {
        val reply = java.util.concurrent.CountDownLatch(1)
        val probe = DaemonClient({}, { if (it is Event.Status) reply.countDown() })
        return try {
            probe.start()
            reply.await(5, TimeUnit.SECONDS)
        } finally {
            probe.stop()
        }
    }

    /**
     * The service's recent logs for the in-app viewer, in one root shell: "@@ name" starts each block.
     * Bounded tails only; the full report (share/save) is [log].
     */
    fun quickLogs(): Map<String, List<String>> {
        val out = su(
            "S=/data/adb/owly; " +
                "echo '@@ state'; echo \"oshare_state \$(settings get system oshare_state)\"; " +
                "echo \"daemon \$(pidof owly || echo NOT RUNNING) \$(for p in \$(pidof owly); do readlink /proc/\$p/exe; done)\"; " +
                "w=\$(cat \$S/stack/watch.pid 2>/dev/null); if [ -n \"\$w\" ] && kill -0 \"\$w\" 2>/dev/null; then echo \"watchdog \$w\"; else echo 'watchdog NOT RUNNING'; fi; " +
                "echo \"wlan0 \$(iw dev wlan0 info 2>/dev/null | grep -E 'channel' | head -1)\"; " +
                "echo \"wonder0 \$(iw dev wonder0 info 2>/dev/null | grep -E 'channel' | head -1)\"; " +
                "echo '@@ watchdog'; tail -n 60 \$S/stack/watch.log 2>/dev/null; " +
                "echo '@@ rate'; tail -n 30 \$S/stack/speed-watch.log 2>/dev/null; " +
                "echo '@@ radio'; tail -n 30 \$S/stack/radio.log 2>/dev/null; " +
                "echo '@@ daemon'; t=\$(tail -c 120000 \$S/daemon.log 2>/dev/null); " +
                "printf '%s\\n' \"\$t\" | grep -a STATS | tail -n 1; printf '%s\\n' \"\$t\" | grep -a -v STATS | tail -n 60",
            20,
        )
        val blocks = LinkedHashMap<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in out.lines()) {
            if (line.startsWith("@@ ")) current = blocks.getOrPut(line.removePrefix("@@ ").trim()) { ArrayList() }
            else if (line.isNotBlank()) current?.add(line.trimEnd())
        }
        return blocks
    }

    /**
     * Empties the service logs. The daemon log keeps its last session lines: the watchdog reads them to know
     * a session is up, and an empty log would look like a lost session and restart the stack.
     */
    fun clearLogs() {
        DiagLog.clear()
        su(
            "S=/data/adb/owly; for f in \$S/stack/watch.log \$S/stack/speed-watch.log \$S/stack/radio.log \$S/stack/stack.log \$S/stderr.log; do " +
                "[ -f \"\$f\" ] && : > \"\$f\"; done; " +
                "D=\$S/daemon.log; [ -f \$D ] && grep -a -e 'session up as' -e 'session down' \$D | tail -n 4 > \$D.tmp && cat \$D.tmp > \$D; rm -f \$D.tmp",
            20,
        )
    }

    fun log(): String = su(
        "echo '== su'; id; echo; " +
            "echo '== process'; ps -A | grep -E ' owly\$'; echo; " +
            "echo '== socket'; grep -a owly-android /proc/net/unix | head -3; echo; " +
            "for p in \$(pidof owly); do echo \"== owly \$p\"; grep -E '^(State|VmRSS)' /proc/\$p/status; " +
            "cat /proc/\$p/cgroup; echo \"oom_score_adj \$(cat /proc/\$p/oom_score_adj)\"; done; echo; " +
            "echo '== share mode'; settings get system oshare_state; echo; " +
            "echo '== watchdog process'; w=\$(cat /data/adb/owly/stack/watch.pid 2>/dev/null); " +
            "if [ -n \"\$w\" ] && kill -0 \"\$w\" 2>/dev/null; then echo \"running \$w\"; cat /proc/\$w/cgroup; " +
            "else echo \"NOT RUNNING (pid file: \${w:-none})\"; fi; " +
            "echo \"wifi \$(iw dev wlan0 link 2>/dev/null | grep -E 'freq|signal' | tr '\n' ' ')\"; " +
            "echo \"wifi info \$(iw dev wlan0 info 2>/dev/null | grep channel)\"; echo \"coex-on \$([ -f /data/adb/owly/coex-on ] && echo yes || echo no)\"; echo; " +
            "echo '== daemon (last stats and events)'; " +
            "tail -c 200000 /data/adb/owly/daemon.log 2>/dev/null | grep -a STATS | tail -n 3; " +
            "tail -c 200000 /data/adb/owly/daemon.log 2>/dev/null | grep -a -v STATS | tail -n 60; echo; " +
            "echo '== watchdog'; tail -n 40 /data/adb/owly/stack/watch.log; echo; " +
            "echo '== rate'; tail -n 8 /data/adb/owly/stack/speed-watch.log; echo; " +
            "echo '== files'; ls -la $DIR 2>&1 | head -12; echo; " +
            "for f in $START_LOG /data/adb/owly/stderr.log /data/adb/owly/stack/stack.log; do " +
            "echo \"== \$f\"; tail -n 30 \$f 2>/dev/null; echo; done",
        30,
    ).ifBlank { "(no output — su did not answer; is root granted to AirDrop in KernelSU?)" }

    sealed interface Failure {
        data object NoRoot : Failure
        data object UnsupportedDevice : Failure
        data object ExistingModule : Failure
        data class Unpack(val detail: String) : Failure
    }

    fun viewAsRoot(uri: String, mime: String): Boolean {
        val quoted = uri.replace("'", "'\\''")
        // The type may come from another app's provider: only a plain type/subtype goes into the shell.
        val type = mime.takeIf { it.matches(Regex("[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_*-]+")) } ?: "*/*"
        val out = su("am start -a android.intent.action.VIEW -d '$quoted' -t '$type'", 20)
        DiagLog.i(TAG, "opening as root ($mime) -> ${if (out.contains("Starting:")) "started" else out.trim().lines().firstOrNull().orEmpty().take(60)}")
        return out.contains("Starting:")
    }

    fun showFolderAsRoot(dir: String = SaveDirs.DEFAULT): Boolean {
        val doc = android.net.Uri.encode("primary:$dir")
        val out = su(
            "am start -n com.android.documentsui/com.android.documentsui.files.FilesActivity " +
                "-a android.intent.action.VIEW -t vnd.android.document/directory " +
                "-d 'content://com.android.externalstorage.documents/document/${doc.replace("'", "")}'",
            20,
        )
        DiagLog.i(TAG, "showing the folder as root -> ${out.trim().lines().firstOrNull().orEmpty()}")
        return out.contains("Starting:")
    }

    /**
     * Moves received files out of Download/Owly, each into the folder paired with it (relative to internal
     * storage), in one root shell. A folder that does not exist is created with the owner, group and mode
     * of Download, as the storage service expects; a name already taken gets " (2)", " (3)"... Returns the
     * new path (under /storage/emulated/0) for each file moved, null where a file stayed.
     */
    fun moveReceived(moves: List<Pair<String, String>>): List<String?> {
        if (moves.isEmpty()) return emptyList()
        fun q(v: String) = "'" + v.replace("'", "'\\''") + "'"
        val src = "/data/media/0/" + SaveDirs.STAGING + "/"
        val lines = mutableListOf(
            "R=/data/media/0; REF=\$R/Download",
            "own=\$(stat -c %u:%g \$REF); mode=\$(stat -c %a \$REF)",
            "mkd() { [ -d \"\$1\" ] && return 0; mkd \"\${1%/*}\" || return 1; mkdir \"\$1\" || return 1; chown \$own \"\$1\"; chmod \$mode \"\$1\"; restorecon \"\$1\" 2>/dev/null; return 0; }",
            "mv1() {",
            "  f=\$1; d=\$R/\$2; [ -f \"\$f\" ] || { echo 'MV -'; return; }",
            "  mkd \"\$d\" || { echo 'MV -'; return; }",
            "  n=\${f##*/}; base=\${n%.*}; ext=\${n##*.}; [ \"\$base\" = \"\$n\" ] && ext='' || ext=.\$ext",
            "  t=\$d/\$n; i=2; while [ -e \"\$t\" ]; do t=\"\$d/\$base (\$i)\$ext\"; i=\$((i + 1)); done",
            "  mv \"\$f\" \"\$t\" && echo \"MV \$t\" || echo 'MV -'",
            "}",
        )
        for ((path, dir) in moves) {
            val rel = SaveDirs.relative(path)
            val name = rel?.substringAfterLast('/')
            val ok = rel != null && name != null && rel == SaveDirs.STAGING + "/" + name && SaveDirs.clean(dir) == dir &&
                name.isNotEmpty() && name != "." && name != ".."
            lines += if (ok) "mv1 ${q(src + name)} ${q(dir)}" else "echo 'MV -'"
        }
        // Not trimmed at the end: a file name may end in spaces.
        val out = su(lines.joinToString("\n"), 30).lines().map { it.trimStart().removeSuffix("\r") }.filter { it.startsWith("MV ") }
        return moves.indices.map { i ->
            out.getOrNull(i)?.removePrefix("MV ")?.takeIf { it.startsWith("/data/media/0/") }
                ?.replaceFirst("/data/media/0/", "/storage/emulated/0/")
        }
    }

    /** [name] as it can be stored for the daemon: no quotes, backslashes or control characters, 63 at most. */
    fun cleanName(name: String): String = name.replace(Regex("[\\u0000-\\u001f'\"\\\\]"), "").trim().take(63)

    /**
     * Sets the name AirDrop shows to others. The daemon reads it from global owly_d_name (the radio package
     * points it there), so the device's own name, used by Bluetooth and the hotspot, stays as it is.
     */
    fun setAirDropName(name: String): Boolean {
        val n = cleanName(name)
        if (n.isEmpty()) return false
        val out = su("settings put global owly_d_name '$n' && settings get global owly_d_name", 15)
        return out.lines().any { it.trim() == n }
    }

    /** Read both station links and prefer the actual radio channel over the daemon profile. */
    fun radioChannels(): Hub.Radios {
        val out = su(
            "MODDIR=$DIR; if [ -r $DIR/bin/channel.sh ]; then . $DIR/bin/channel.sh; " +
                "echo W \$(wifi_freq); else echo W \$(iw dev wlan0 link 2>/dev/null | awk '/freq:/ { print int(\$2); exit }'); fi; " +
                "echo S \$(iw dev wlan1 link 2>/dev/null | awk '/freq:/ { print int(\$2); exit }'); " +
                "echo C \$(iw dev wonder0 info 2>/dev/null | awk '\$1 == \"channel\" {print \$2; exit}'); " +
                "for p in \$(pidof owly); do echo \"E \$(readlink /proc/\$p/exe)\"; done",
            10,
        )
        return parseRadios(out)
    }

    internal fun parseRadios(out: String): Hub.Radios {
        val lines = out.lines()
        fun number(prefix: String) = lines.firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)?.trim()?.toIntOrNull() ?: 0
        val exe = lines.firstOrNull { it.startsWith("E ") }?.removePrefix("E ")?.trim().orEmpty()
        val profile = when {
            exe.isEmpty() -> 0
            exe.contains("/profiles/") -> exe.substringAfter("/profiles/").substringBefore('/').toIntOrNull() ?: 0
            exe.endsWith("/owly") -> 149
            else -> 0
        }
        val channel = if (profile == 0) 0 else number("C ").takeIf { it > 0 } ?: profile
        return Hub.Radios(number("W "), channel, lines.any { it.startsWith("W") }, number("S "))
    }

    /** Stops the daemon; its watchdog starts it again, which rereads its name. */
    fun restartDaemon() = suDetached("pkill -x owly")

    fun fileSize(path: String): Long =
        su("stat -c %s '${path.replace("'", "'\\''")}'", 10).trim().toLongOrNull() ?: -1L

    /** Sizes of [paths] as root sees them, in one shell; -1 for a file root cannot read. */
    fun fileSizes(paths: List<String>): List<Long> {
        if (paths.isEmpty()) return emptyList()
        val list = paths.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val out = su("for f in $list; do if [ -f \"\$f\" ] && [ -r \"\$f\" ]; then echo \"SZ \$(stat -L -c %s \"\$f\")\"; else echo 'SZ -1'; fi; done", 15)
            .lines().map { it.trim() }.filter { it.startsWith("SZ ") }.map { it.removePrefix("SZ ") }
        return paths.indices.map { out.getOrNull(it)?.toLongOrNull() ?: -1L }
    }

    /**
     * Whether each of [paths] exists, as root sees it; null when root did not answer for all of them, so a
     * failed or timed-out shell is never mistaken for files that are gone.
     */
    fun filesExist(paths: List<String>): List<Boolean>? {
        if (paths.isEmpty()) return emptyList()
        val list = paths.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
        val out = su("for f in $list; do if [ -e \"\$f\" ]; then echo 'EX 1'; else echo 'EX 0'; fi; done; echo EX_END", 15)
        val lines = out.lines().map { it.trim() }
        if ("EX_END" !in lines) return null
        val flags = lines.filter { it == "EX 1" || it == "EX 0" }
        if (flags.size != paths.size) return null
        return flags.map { it == "EX 1" }
    }

    fun catTo(path: String, out: java.io.OutputStream): Boolean = try {
        val p = ProcessBuilder("su", "-c", "cat '${path.replace("'", "'\\''")}'").redirectErrorStream(false).start()
        p.outputStream.close()
        p.inputStream.use { it.copyTo(out) }
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); false } else p.exitValue() == 0
    } catch (t: Throwable) {
        DiagLog.w(TAG, "cat ${Redact.file(path.substringAfterLast('/'))} failed: ${t.javaClass.simpleName}"); false
    }

    private fun su(cmd: String, timeoutSec: Long): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        val sb = StringBuffer()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') } } }
            .apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            sb.append("\n[timed out after ${timeoutSec}s]")
        }
        reader.join(1000)
        sb.toString()
    } catch (t: Throwable) {
        "[su failed: $t]"
    }

    /** Older watchdogs read these flags even when the app has switched to automatic selection. */
    fun clearLegacyChannelOverrides() {
        suDetached("cd /data/adb/owly && rm -f policy-yield policy-5ghz channel-pin")
    }

    private fun suDetached(cmd: String) {
        try {
            val p = ProcessBuilder("su", "-c", cmd)
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                .start()
            p.outputStream.close()
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroyForcibly()
        } catch (_: Throwable) { }
    }
}
