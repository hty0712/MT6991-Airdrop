package com.airdrop.android.ble

import com.airdrop.android.daemon.DiagLog
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.TimeUnit
import com.airdrop.android.daemon.AppleIdentity
import kotlin.random.Random

object BleWakeAdvertiser {
    private const val TAG = "AirDrop"

    private const val MARK = "ble-wake"

    private const val APPLE_COMPANY_ID = 0x004C

    private const val AIRDROP_TLV = 0x05
    private const val AIRDROP_TLV_LEN = 0x12

    private const val VERSION_3 = 0x40
    private const val VERSION_3_MARKER = 0x03

    /**
     * iOS 12 and older only understand advert version 1: eight zero bytes, a version byte of 1, then the
     * contact hashes. The version 3 layout (0x40 tag ... 0x03) is ignored by them, so advertise both.
     */
    private const val VERSION_1_MARKER = 0x01

    private const val MAX_HOLD_MS = 10 * 60_000L

    private const val SWEEP_MS = 5_000L

    /**
     * macOS tracks an AirDrop device through the random tag in the Type 5 advertisement and drops it
     * ("Lost BLE device", stopping its AirDrop server and any pending transfer) about 36 s after the last
     * new advertisement. iOS rolls this tag per advertisement; Android can only change it by restarting the
     * advertisement, so refresh it well inside that window.
     */
    private const val ROTATE_MS = 10_000L

    /**
     * A restarted advertisement gets a new address/tag, which Apple devices treat as a new nearby device.
     * Keep the old one on the air this long after the new one is confirmed, so the old device expiring never
     * leaves macOS with no device (it would stop its AirDrop server and drop transfers).
     */
    private const val ROTATE_OVERLAP_MS = 3_000L

    private const val MAX_RETRIES = 3
    private const val RETRY_MS = 2_000L

    private const val START_ANSWER_MS = 6_000L

    private const val SLOW_RETRY_MS = 8_000L

    /**
     * Apple's sharingd wakes for a fresh rising edge: a beacon that was already on the air before its
     * scan began is ignored. Like NekoDrop's Windows beacon, stop advertising for a silent gap and start
     * again when a search opens, and repeat that if nothing answers.
     */
    private const val REPULSE_GAP_MS = 2_500L
    private const val REPULSE_COOLDOWN_MS = 15_000L
    private const val WAKE_ANSWER_WAIT_MS = 8_000L
    private const val WAKE_RETRIES = 2

    private var app: Context? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null
    private var legacyAdvertiser: BluetoothLeAdvertiser? = null
    private var legacyCallback: AdvertiseCallback? = null
    @Volatile private var running = false
    private var startedAt = 0L
    private var retries = 0
    private var grantTried = false
    private var repulsing = false
    private var repulseWhy = "rising edge"
    private var lastRepulseAt = 0L
    private var wakeTried = 0

    private val holdsIn = HashMap<String, Long>()

    private val holds = LinkedHashSet<String>()

    fun attach(ctx: Context) {
        app = ctx.applicationContext
    }

    fun payload(): ByteArray {
        val p = ByteArray(20)
        p[0] = AIRDROP_TLV.toByte()
        p[1] = AIRDROP_TLV_LEN.toByte()
        p[2] = VERSION_3.toByte()
        Random.nextBytes(p, 3, 6)
        p[6] = 0; p[7] = 0; p[8] = 0
        // The version 3 marker sits after the three-byte tag and four zero bytes, followed by the four
        // two-byte contact hashes (zero when no identity is imported).
        p[10] = VERSION_3_MARKER.toByte()
        fillHashes(p)
        return p
    }

    /** The version 1 layout that iOS 12 and older Apple devices understand. */
    fun legacyPayload(): ByteArray {
        val p = ByteArray(20)
        p[0] = AIRDROP_TLV.toByte()
        p[1] = AIRDROP_TLV_LEN.toByte()
        // Eight zero bytes (bytes 2..9), then the version byte (byte 10).
        p[10] = VERSION_1_MARKER.toByte()
        fillHashes(p)
        return p
    }

    private fun fillHashes(p: ByteArray) {
        val hashes = AppleIdentity.bleHashes ?: contactHashes
        if (hashes != null && hashes.length == 16) {
            // With an imported identity: a Contacts Only device wakes only for hashes it knows.
            for (i in 0 until 8) p[11 + i] = hashes.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * The imported identity's contact hashes, handed over by the app. The share app's process advertises for
     * its own panel, and has no identity of its own; without these a Contacts Only iPhone never wakes for it.
     */
    @Volatile var contactHashes: String? = null
        private set

    fun setContactHashes(hashes: String?) {
        val clean = hashes?.takeIf { it.matches(Regex("[a-fA-F0-9]{16}")) }
        if (clean == contactHashes) return
        contactHashes = clean
        onThread {
            val ctx = app
            if (running && holds.isNotEmpty() && ctx != null) {
                DiagLog.i(TAG, "$MARK contact hashes ${if (clean == null) "cleared" else "set"}; restarting the advertisement")
                end("contact hashes changed")
                begin(ctx, holds.first(), "new contact hashes")
            }
        }
    }

    /** The payload's inputs changed outside [setContactHashes] (the Apple ID's hashes loaded): advertise anew. */
    fun refresh(why: String) {
        onThread {
            val ctx = app
            if (running && holds.isNotEmpty() && ctx != null) {
                DiagLog.i(TAG, "$MARK $why; restarting the advertisement")
                end(why)
                begin(ctx, holds.first(), why)
            }
        }
    }

    fun hex(b: ByteArray): String = b.joinToString(" ") { "%02x".format(it) }

    fun start(reason: String, holdMs: Long = 0) {
        val ctx = app
        if (ctx == null) {
            DiagLog.w(TAG, "$MARK start($reason) ignored: no context (attach() not called)")
            return
        }
        onThread {
            holds.add(reason)
            if (holdMs > 0) holdsIn[reason] = SystemClock.elapsedRealtime() + holdMs
            val looking = isLooking(reason)
            if (looking) wakeTried = 0
            if (repulsing) {
                DiagLog.i(TAG, "$MARK hold+ $reason (holds=${holds.size}) waiting for the next advertisement")
                return@onThread
            }
            if (running) {
                DiagLog.i(TAG, "$MARK hold+ $reason (holds=${holds.size}) already advertising for ${(SystemClock.elapsedRealtime() - startedAt) / 1000}s")
                if (looking) {
                    if (!repulse(ctx, "a search started")) {
                        armSweep()
                        armWakeRetry()
                    }
                } else {
                    armSweep()
                }
                return@onThread
            }
            begin(ctx, reason, "first hold")
        }
    }

    fun stop(reason: String) {
        onThread {
            if (!holds.remove(reason)) return@onThread
            holdsIn.remove(reason)
            DiagLog.i(TAG, "$MARK hold- $reason (holds=${holds.size})")
            if (!lookingHeld()) handler?.removeCallbacks(wakeRetry)
            if (holds.isEmpty()) end("last hold released")
        }
    }

    fun stopAll(reason: String) {
        onThread {
            if (holds.isEmpty() && !running) return@onThread
            DiagLog.i(TAG, "$MARK stop-all $reason (holds=${holds.toList()})")
            holds.clear(); holdsIn.clear()
            end(reason)
        }
    }

    val isAdvertising: Boolean get() = running

    private var starting = false

    private var startIssuedAt = 0L

    private fun begin(ctx: Context, reason: String, why: String, quiet: Boolean = false) {
        if (repulsing) return
        if (callback != null && !running && SystemClock.elapsedRealtime() - startIssuedAt > START_ANSWER_MS) {
            DiagLog.w(TAG, "$MARK previous start was never answered; abandoning it")
            val adv = advertiser; val cb = callback
            callback = null; advertiser = null
            stopAdvertisement(adv, cb)
        }
        if (starting || callback != null) {
            DiagLog.i(TAG, "$MARK begin($reason) skipped: a start is already in flight")
            return
        }
        starting = true
        try {
            beginInner(ctx, reason, why, quiet)
        } finally {
            starting = false
        }
    }

    private fun isLooking(reason: String) = reason == "discover" || reason == "panel"

    private fun lookingHeld() = holds.any { isLooking(it) }

    private val repulseRestart: Runnable = Runnable {
        repulsing = false
        val ctx = app
        if (ctx != null && holds.isNotEmpty()) {
            begin(ctx, holds.first(), repulseWhy, quiet = true)
        } else {
            scheduleIdle()
        }
    }

    /**
     * Stops both advertisements for a silent gap, then starts them again. A running beacon that never
     * changes is not noticed by an Apple device whose AirDrop scan has just begun; the fresh start is.
     * Never interrupts a send (the receiver may be waiting for /Ask or /Upload).
     */
    private fun repulse(ctx: Context, why: String, ignoreCooldown: Boolean = false): Boolean {
        if (repulsing || holds.isEmpty()) return false
        if (holds.any { it.startsWith("send:") }) return false
        val now = SystemClock.elapsedRealtime()
        if (!ignoreCooldown && lastRepulseAt > 0 && now - lastRepulseAt < REPULSE_COOLDOWN_MS) return false
        val h = handler ?: return false
        repulsing = true
        repulseWhy = why
        lastRepulseAt = now
        h.removeCallbacks(rotate)
        h.removeCallbacks(wakeRetry)
        val adv = advertiser
        val cb = callback
        val secs = if (running && startedAt > 0) (now - startedAt) / 1000 else 0
        advertiser = null; callback = null
        running = false; startedAt = 0L
        DiagLog.i(TAG, "$MARK pausing advertising for ${REPULSE_GAP_MS}ms after ${secs}s ($why)")
        stopAdvertisement(adv, cb)
        stopLegacy()
        h.postDelayed(repulseRestart, REPULSE_GAP_MS)
        return true
    }

    private val wakeRetry: Runnable = Runnable {
        val ctx = app ?: return@Runnable
        if (!lookingHeld() || holds.isEmpty() || repulsing) return@Runnable
        if (wakeTried >= WAKE_RETRIES) return@Runnable
        wakeTried++
        DiagLog.i(TAG, "$MARK no device answered the wake advertisement; re-pulsing ($wakeTried/$WAKE_RETRIES)")
        if (!repulse(ctx, "no answer from nearby devices", ignoreCooldown = true)) {
            DiagLog.i(TAG, "$MARK re-pulse skipped (a send is using the advertisement)")
        }
    }

    private fun armWakeRetry() {
        val h = handler ?: return
        h.removeCallbacks(wakeRetry)
        if (lookingHeld() && holds.isNotEmpty() && wakeTried < WAKE_RETRIES) {
            h.postDelayed(wakeRetry, WAKE_ANSWER_WAIT_MS)
        }
    }

    private fun advertiseData(bytes: ByteArray): AdvertiseData = AdvertiseData.Builder()
        .setIncludeDeviceName(false)
        .setIncludeTxPowerLevel(false)
        .addManufacturerData(APPLE_COMPANY_ID, bytes)
        .build()

    private fun advertiseSettings(connectable: Boolean = true): AdvertiseSettings = AdvertiseSettings.Builder()
        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
        .setConnectable(connectable)
        .setTimeout(0)
        .build()

    /**
     * A second advertisement in the version 1 layout, beside the version 3 one. It has no rotating tag,
     * so it only needs starting once per advertising session. When the controller refuses a second
     * advertiser the version 3 one keeps working as before.
     */
    private fun startLegacy(adv: BluetoothLeAdvertiser) {
        if (legacyCallback != null) return
        val bytes = legacyPayload()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onThread {
                    if (legacyCallback !== this) {
                        runCatching { adv.stopAdvertising(this) }
                        return@onThread
                    }
                    DiagLog.i(TAG, "$MARK advertising legacy AirDrop wake (version 1, iOS 12): payload=${hex(bytes)}")
                }
            }

            override fun onStartFailure(errorCode: Int) {
                onThread {
                    if (legacyCallback !== this) return@onThread
                    legacyCallback = null; legacyAdvertiser = null
                    DiagLog.w(TAG, "$MARK legacy AirDrop wake start failed: ${failureName(errorCode)}")
                }
            }
        }
        legacyCallback = cb
        legacyAdvertiser = adv
        try {
            // Apple's own AirDrop advertisements are non-connectable; iOS 12 is picky about it.
            adv.startAdvertising(advertiseSettings(connectable = false), advertiseData(bytes), cb)
        } catch (t: Throwable) {
            legacyCallback = null; legacyAdvertiser = null
            DiagLog.w(TAG, "$MARK legacy AirDrop wake start threw: $t")
        }
    }

    private fun stopLegacy() {
        val adv = legacyAdvertiser
        val cb = legacyCallback
        legacyAdvertiser = null; legacyCallback = null
        stopAdvertisement(adv, cb)
    }

    private fun beginInner(ctx: Context, reason: String, why: String, quiet: Boolean = false) {
        if (!permissions(ctx)) {
            DiagLog.w(TAG, "$MARK cannot advertise ($why for $reason): BLUETOOTH_ADVERTISE/BLUETOOTH_CONNECT not granted")
            holds.clear(); holdsIn.clear()
            scheduleIdle()
            return
        }

        val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = manager?.adapter
        if (adapter == null) {
            DiagLog.w(TAG, "$MARK cannot advertise ($why for $reason): no BluetoothAdapter on SDK ${Build.VERSION.SDK_INT}")
            fail(adapterOff = true)
            return
        }
        if (!adapter.isEnabled) {
            DiagLog.w(TAG, "$MARK cannot advertise ($why for $reason): adapter ${adapter.state} is not on")
            fail(adapterOff = true)
            return
        }
        val adv = adapter.bluetoothLeAdvertiser
        if (adv == null) {
            DiagLog.w(TAG, "$MARK cannot advertise ($why for $reason): BluetoothAdapter.bluetoothLeAdvertiser is null (adapter ${adapter.state})")
            fail(adapterOff = false)
            return
        }

        val bytes = payload()
        val data = advertiseData(bytes)
        val settings = advertiseSettings()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onThread {
                    if (callback !== this) {
                        // A start that was stopped or replaced before it answered: take it down, change nothing.
                        DiagLog.i(TAG, "$MARK late start answer for a replaced advertisement; stopping it")
                        runCatching { adv.stopAdvertising(this) }
                        return@onThread
                    }
                    running = true; startedAt = SystemClock.elapsedRealtime(); retries = 0
                    if (!quiet) {
                        DiagLog.i(
                            TAG,
                            "$MARK advertising AirDrop wake ($why for $reason): mode=${settingsInEffect.mode} " +
                                "tx=${settingsInEffect.txPowerLevel} connectable=${settingsInEffect.isConnectable} " +
                                "company=${"0x%04x".format(APPLE_COMPANY_ID)} payload=${hex(bytes)}",
                        )
                    }
                    armSweep()
                    startLegacy(adv)
                    handler?.removeCallbacks(rotate)
                    handler?.postDelayed(rotate, ROTATE_MS)
                    armWakeRetry()
                }
            }

            override fun onStartFailure(errorCode: Int) {
                onThread {
                    when (errorCode) {
                        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> {
                            if (callback !== this) return@onThread
                            running = true; startedAt = SystemClock.elapsedRealtime(); retries = 0
                            DiagLog.w(TAG, "$MARK start answered ALREADY_STARTED; advertisement is up, keeping ${holds.size} hold(s)")
                            startLegacy(adv)
                            armSweep()
                            handler?.removeCallbacks(rotate)
                            handler?.postDelayed(rotate, ROTATE_MS)
                            armWakeRetry()
                        }
                        else -> {
                            running = false
                            if (callback === this) { callback = null; advertiser = null }
                            DiagLog.w(TAG, "$MARK start failed: ${failureName(errorCode)} (for $reason)")
                            fail(adapterOff = false)
                        }
                    }
                }
            }
        }
        callback = cb
        advertiser = adv
        startIssuedAt = SystemClock.elapsedRealtime()
        try {
            adv.startAdvertising(settings, data, cb)
        } catch (t: Throwable) {
            callback = null; advertiser = null
            DiagLog.w(TAG, "$MARK startAdvertising threw for $reason: $t")
            fail(adapterOff = false)
        }
    }

    private fun fail(adapterOff: Boolean) {
        stopLegacy()
        handler?.removeCallbacks(rotate)
        if (holds.isEmpty()) { scheduleIdle(); return }
        if (callback != null && !running) {
            val adv = advertiser; val cb = callback
            callback = null; advertiser = null
            stopAdvertisement(adv, cb)
        }
        val wait = if (retries >= MAX_RETRIES) SLOW_RETRY_MS else RETRY_MS * (retries + 1)
        if (retries < MAX_RETRIES) retries++
        DiagLog.i(TAG, "$MARK retrying in ${wait}ms (attempt $retries/$MAX_RETRIES, adapterOff=$adapterOff)")
        handler?.postDelayed({
            if (holds.isEmpty() || running) return@postDelayed
            val ctx = app ?: return@postDelayed
            begin(ctx, holds.first(), "retry $retries")
        }, wait)
    }

    private fun end(why: String) {
        val held = holds.isEmpty()
        val adv = advertiser
        val cb = callback
        handler?.removeCallbacks(rotate)
        handler?.removeCallbacks(repulseRestart)
        handler?.removeCallbacks(wakeRetry)
        repulsing = false
        advertiser = null; callback = null
        if (running || adv != null) {
            val secs = if (startedAt > 0) (SystemClock.elapsedRealtime() - startedAt) / 1000 else 0
            DiagLog.i(TAG, "$MARK advertising stopped after ${secs}s ($why, holdsEmpty=$held)")
        }
        running = false; startedAt = 0L; retries = 0
        stopLegacy()
        stopAdvertisement(adv, cb)
        scheduleIdle()
    }

    private fun stopAdvertisement(adv: BluetoothLeAdvertiser?, cb: AdvertiseCallback?) {
        if (adv != null && cb != null && app?.let { granted(it, Manifest.permission.BLUETOOTH_ADVERTISE) } == true) {
            try {
                adv.stopAdvertising(cb)
            } catch (e: SecurityException) {
                DiagLog.w(TAG, "$MARK Bluetooth permission was revoked while stopping: $e")
            } catch (t: Throwable) {
                DiagLog.w(TAG, "$MARK stopAdvertising threw: $t")
            }
        }
    }

    private fun failureName(code: Int): String = when (code) {
        AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "ADVERTISE_FAILED_DATA_TOO_LARGE"
        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "ADVERTISE_FAILED_TOO_MANY_ADVERTISERS"
        AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "ADVERTISE_FAILED_ALREADY_STARTED"
        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "ADVERTISE_FAILED_INTERNAL_ERROR"
        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "ADVERTISE_FAILED_FEATURE_UNSUPPORTED"
        else -> "unknown error code $code"
    }

    /** Grant our own BLE permissions up front (root, falling back to the runtime dialog in MainActivity). */
    fun ensurePermissions(ctx: Context): Boolean = permissions(ctx)

    private fun permissions(ctx: Context): Boolean {
        if (granted(ctx, Manifest.permission.BLUETOOTH_ADVERTISE) && granted(ctx, Manifest.permission.BLUETOOTH_CONNECT)) return true
        if (!grantTried) {
            grantTried = true
            val pkg = ctx.packageName
            val out = su("pm grant $pkg ${Manifest.permission.BLUETOOTH_ADVERTISE}; pm grant $pkg ${Manifest.permission.BLUETOOTH_CONNECT}; echo done", 25)
            DiagLog.i(TAG, "$MARK granted own BLE permissions via su ($pkg): ${out.replace('\n', ' ')}")
        }
        val ok = granted(ctx, Manifest.permission.BLUETOOTH_ADVERTISE) && granted(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        if (!ok) DiagLog.w(TAG, "$MARK permissions still not granted: advertise=${granted(ctx, Manifest.permission.BLUETOOTH_ADVERTISE)} connect=${granted(ctx, Manifest.permission.BLUETOOTH_CONNECT)}")
        return ok
    }

    private fun su(cmd: String, timeoutSec: Long): String = try {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        val sb = StringBuffer() // appended on the reader thread, read here
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') } } }
            .apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) p.destroyForcibly() else reader.join(500)
        sb.toString().trim()
    } catch (t: Throwable) {
        "[su failed: $t]"
    }

    private fun granted(ctx: Context, permission: String): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) true
        else ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun onThread(block: () -> Unit) {
        val task = Runnable { runCatching(block).onFailure { DiagLog.w(TAG, "$MARK advertising task failed: $it") } }
        handler().post(task)
    }

    @Synchronized private fun handler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("airdrop-ble-wake").apply { isDaemon = true; start() }
        thread = t
        return Handler(t.looper).also { handler = it }
    }

    private fun armSweep() {
        val h = handler ?: return
        h.removeCallbacks(sweep)
        if (running || holds.isNotEmpty()) h.postDelayed(sweep, SWEEP_MS)
    }

    /**
     * Refreshes the random tag by starting another advertisement beside the running one, then letting the
     * old one expire. Stopping first (even for a moment) made macOS report the old device gone, stop its
     * AirDrop server and drop whatever transfer was in flight.
     */
    private val rotate: Runnable = Runnable {
        val ctx = app ?: return@Runnable
        if (!running || holds.isEmpty()) return@Runnable
        val oldAdv = advertiser ?: return@Runnable
        val oldCb = callback ?: return@Runnable
        val adv = runCatching {
            (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.bluetoothLeAdvertiser
        }.getOrNull() ?: return@Runnable
        val bytes = payload()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                onThread {
                    if (callback !== oldCb) {
                        // Stopped or replaced while this start was on its way.
                        runCatching { adv.stopAdvertising(this) }
                        return@onThread
                    }
                    advertiser = adv; callback = this; startedAt = SystemClock.elapsedRealtime(); retries = 0
                    startLegacy(adv)
                    handler?.removeCallbacks(rotate)
                    handler?.postDelayed(rotate, ROTATE_MS)
                    // Let the old device overlap briefly: the new one is known before the old one expires.
                    handler?.postDelayed(Runnable { runCatching { oldAdv.stopAdvertising(oldCb) } }, ROTATE_OVERLAP_MS)
                }
            }

            override fun onStartFailure(errorCode: Int) {
                onThread {
                    if (callback !== oldCb) return@onThread
                    // No room for a second advertisement: fall back to stop then start.
                    advertiser = null; callback = null; running = false
                    stopAdvertisement(oldAdv, oldCb)
                    begin(ctx, holds.first(), "refreshing the advertising tag", quiet = true)
                }
            }
        }
        try {
            adv.startAdvertising(advertiseSettings(), advertiseData(bytes), cb)
        } catch (t: Throwable) {
            DiagLog.w(TAG, "$MARK rotate start threw: $t")
            advertiser = null; callback = null; running = false
            stopAdvertisement(oldAdv, oldCb)
            begin(ctx, holds.first(), "refreshing the advertising tag", quiet = true)
            return@Runnable
        }
        // A start that never answers falls back to stop then start.
        handler?.postDelayed({
            if (callback === oldCb) {
                DiagLog.w(TAG, "$MARK refreshed start was never answered; restarting the advertisement")
                advertiser = null; callback = null; running = false
                stopAdvertisement(oldAdv, oldCb)
                begin(ctx, holds.first(), "refreshing the advertising tag", quiet = true)
            }
        }, START_ANSWER_MS)
    }

    private val sweep: Runnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        holds.filter { holdsIn[it]?.let { d -> d > 0 && d <= now } == true }.forEach {
            DiagLog.i(TAG, "$MARK hold $it expired")
            holds.remove(it); holdsIn.remove(it)
        }
        val ctx = app
        if (holds.isEmpty()) {
            end("no holds left")
        } else if (!running && ctx != null) {
            // Rotate and the wake repulse briefly clear `running` while the replacement start is on its
            // way; that is not a reason to ask for another start.
            if (repulsing || callback != null) armSweep() else begin(ctx, holds.first(), "sweep")
        } else {
            armSweep()
        }
    }

    private fun scheduleIdle() {
        if (holds.isNotEmpty() || running) { armSweep(); return }
        // The thread stays: retiring it raced with tasks handed to it at that moment (they ran on a dying
        // thread, or their sweep went unscheduled). An idle looper costs nothing.
        handler?.removeCallbacks(sweep)
    }
}
