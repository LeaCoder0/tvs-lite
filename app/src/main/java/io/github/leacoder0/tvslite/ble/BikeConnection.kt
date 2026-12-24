package io.github.leacoder0.tvslite.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import io.github.leacoder0.tvslite.ble.LinkSupervisor.Action
import io.github.leacoder0.tvslite.calls.CallAlertMachine
import io.github.leacoder0.tvslite.nav.NavCadence
import io.github.leacoder0.tvslite.nav.NavState
import java.time.LocalDateTime
import java.util.UUID

/**
 * BLE GATT client for the Apache cluster (report §1, §3, §7). Executes [LinkSupervisor] decisions.
 *
 * All state lives on one HandlerThread; GATT callbacks are re-posted onto it, so no locking is needed.
 * Known bike: `connectGatt(autoConnect = true, LE)` on the remembered MAC, no scanning; the
 * controller connects whenever the bike appears and a pending connection never times out. No
 * known bike (first pairing, after Forget): scan, RSSI window, direct connect.
 * Session: discoverServices -> requestMtu(512) -> enable CCCD on 0x5354 -> rider name `5B 52` x3
 * (400 ms apart) -> status `5B 4A` now and every 2 s (stock sendInitialDataPacket, report §3).
 * Call alerts (opt-in): [CallAlertMachine] decides the `5B 43` / `5B 4A` writes; they go through
 * the same serial op queue, only while the session is live.
 * Navigation (opt-in): [NavCadence] decides the `5A 4E` / `5B 4F` / `5B 4C` writes, same queue and
 * live gate; a queued navigation frame not yet written is replaced by a newer one of the same id.
 * MissingPermission is suppressed because every entry point checks permissions via hasPermissions().
 */
@SuppressLint("MissingPermission")
class BikeConnection(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onStatus(status: ConnectionStatus)
        fun onDevice(name: String?, mac: String)
        fun onMask(mask: Int, verified: Boolean)
        /** [plain] is the XOR-decoded frame (null if not yet decodable). */
        fun onFrame(direction: Direction, wire: ByteArray, plain: ByteArray?)
        fun onTelemetry(telemetry: Telemetry)
        /** A new session started (notifications enabled): drop the previous telemetry. */
        fun onSessionStart()
        /** Live telemetry stopped within a session: drop the snapshot. */
        fun onTelemetryLost()
        /** A link / watchdog step worth keeping next to the frames (raw log). */
        fun onNote(text: String)
        /**
         * The bike has been away [LinkSupervisor.PARK_AFTER_MS]: the foreground service can stop.
         * Returns false if it must keep running (no companion association to restart it).
         */
        fun onParked(): Boolean
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("5456534D-5647-5341-5342-454E544F5251")
        val NOTIFY_UUID: UUID = UUID.fromString("00005354-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID: UUID = UUID.fromString("00005352-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val MTU = 512
        private const val STATUS_PERIOD_MS = 2_000L
        /** Stock sendInitialDataPacket: rider name repeated with 400 ms delays (report §3). */
        private const val RIDER_NAME_REPEATS = 3
        private const val RIDER_NAME_GAP_MS = 400L
        private const val WATCHDOG_TICK_MS = 1_000L
        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val FIRST_PAIR_WINDOW_MS = 3_000L
        private const val OP_TIMEOUT_MS = 5_000L
        private const val BACKOFF_MIN_MS = 1_000L
        private const val BACKOFF_MAX_MS = 30_000L
        /** Frames examined before giving up on checksum-based mask detection. */
        private const val MASK_PROBE_FRAMES = 12
        private const val PREFS = "bike_ble"
        private fun maskKey(mac: String) = "mask_$mac"
    }

    private val ctx = context.applicationContext
    private val prefs: SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val btManager = ctx.getSystemService(BluetoothManager::class.java)
    private val thread = HandlerThread("bike-ble").apply { start() }
    private val handler = Handler(thread.looper)
    private val supervisor = LinkSupervisor { SystemClock.elapsedRealtime() }

    /** Strict-match target: the remembered bike, or the device whose frames just verified. */
    private var preferredMac: String? = null
    private var riderName: String = ""
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var ready = false
    private var backoffMs = BACKOFF_MIN_MS
    /** Shown instead of the phase status while set (Bluetooth off, scan failures, permissions). */
    private var problem: String? = null
    private var lastStatus: ConnectionStatus? = null

    private var mask: Int = ApacheCodec.MASK_U449
    private var maskVerified = false
    private var probing = false
    private val maskProbe = ArrayList<ByteArray>()

    private sealed class Op {
        data object Mtu : Op()
        data object EnableNotify : Op()
        /** [onResult]: set only for stored-setting writes; called exactly once (see [WriteOutcome]). */
        class Write(
            val plain: ByteArray,
            val onResult: ((WriteOutcome) -> Unit)? = null,
            /** Periodic frames: a queued, unsent write with the same key is replaced (no backlog). */
            val coalesceKey: Int? = null,
        ) : Op()
    }

    private val ops = ArrayDeque<Op>()
    private var opInFlight: Op? = null
    private val opTimeout = Runnable {
        (opInFlight as? Op.Write)?.onResult?.invoke(WriteOutcome.Timeout)
        finishOp()
    }
    /** Token for the initial-sequence posts, so a resend replaces a pending one. */
    private val initialSequence = Any()
    private val statusTick = object : Runnable {
        override fun run() {
            if (!ready) return
            enqueue(Op.Write(ApacheCodec.buildMobileStatus(currentMobileStatus())))
            handler.postDelayed(this, STATUS_PERIOD_MS)
        }
    }
    private val watchdog = object : Runnable {
        override fun run() {
            if (!ready) return
            execute(supervisor.tick())
            if (ready) handler.postDelayed(this, WATCHDOG_TICK_MS)
        }
    }
    private val reopen = Runnable { if (supervisor.intent) openLink() }
    /**
     * One-shot, armed when the phase becomes AWAITING_BIKE (see [publish]) or a start arrives while
     * already waiting (see [start]), and cancelled when the phase leaves it; not touched by
     * [teardown], so reconnect retries don't restart the wait. Handler time stops in deep sleep, so
     * it counts awake time, which is when the service costs anything.
     */
    private val parkTimer = Runnable { execute(supervisor.onParkTimer()) }

    private fun armParkTimer() {
        handler.removeCallbacks(parkTimer)
        handler.postDelayed(parkTimer, LinkSupervisor.PARK_AFTER_MS)
    }

    /** The phase seen by the last [publish], to arm [parkTimer] on the transition only. */
    private var publishedPhase = LinkSupervisor.Phase.STOPPED

    /** New missed calls for `5B 4A` [10]; stays 0 unless call alerts are on. */
    private var missedCalls = 0
    /** `5B 4A` [3]: the overspeed limit when the alert is on, else the stock 120 (BikeSettings). */
    private var overspeedByte = ApacheCodec.OVERSPEED_OFF_KMH
    /** `now` is SystemClock.uptimeMillis(), the clock Handler.postDelayed uses. */
    private val callAlerts = CallAlertMachine(
        now = { SystemClock.uptimeMillis() },
        scheduler = { delayMs, task ->
            val r = Runnable { task() }
            handler.postDelayed(r, delayMs)
            CallAlertMachine.Cancellable { handler.removeCallbacks(r) }
        },
        out = object : CallAlertMachine.Output {
            override fun sendCaller(text: String) {
                if (ready) enqueue(Op.Write(ApacheCodec.buildCallerName(text)))
            }

            override fun sendStatus() {
                if (ready) enqueue(Op.Write(ApacheCodec.buildMobileStatus(currentMobileStatus())))
            }
        },
    )
    /** Location services off (NavBridge): the `5A 4E` no-GPS branch. */
    private var navNoGps = false
    /**
     * Writes are coalesced by key = start + id, so `5A 4E`, `5B 4F` and `5B 4C` each keep at most
     * one queued frame.
     */
    private val nav = NavCadence(
        scheduler = { delayMs, task ->
            val r = Runnable { task() }
            handler.postDelayed(r, delayMs)
            NavCadence.Cancellable { handler.removeCallbacks(r) }
        },
        noGps = { navNoGps },
        out = { plain ->
            val key = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
            if (ready) enqueue(Op.Write(plain, coalesceKey = key))
        },
    )
    private val scanTimeout = Runnable {
        if (scanning) {
            stopScan()
            retryLater("Bike not found")
        }
    }

    /**
     * [manual] = the user's Connect tap (an immediate retry while waiting for the bike); automatic
     * starts (presence, app launch) never disturb an open link.
     */
    fun start(preferredMac: String?, riderName: String, manual: Boolean) = handler.post {
        val mac = preferredMac?.uppercase()
        this.riderName = riderName
        val changed = mac != this.preferredMac
        this.preferredMac = mac
        if (changed && supervisor.phase != LinkSupervisor.Phase.STOPPED) {
            execute(supervisor.onLinkLost("bike changed"))
            return@post
        }
        val waiting = supervisor.phase == LinkSupervisor.Phase.AWAITING_BIKE
        execute(supervisor.start(manual))
        if (waiting) armParkTimer()
        publish()
    }

    fun stop() = handler.post {
        execute(supervisor.stop())
        problem = null
        publish()
    }

    fun setRiderName(name: String) = handler.post {
        riderName = name
        if (ready && name.isNotBlank()) enqueue(Op.Write(ApacheCodec.buildRiderName(name)))
    }

    /** The phone rings; [text] = caller name or number (never logged). */
    fun sendCaller(text: String) = handler.post {
        if (!callAlerts.ringing) listener.onNote("call alert: ringing")
        callAlerts.onRinging(text)
    }

    fun stopCaller() = handler.post {
        if (callAlerts.ringing) listener.onNote("call alert: ended")
        callAlerts.onCallEnded()
    }

    fun setMissedCalls(count: Int) = handler.post { missedCalls = count }

    /** Latest navigation state (NavBridge); the text inside is never logged. */
    fun setNavState(state: NavState) = handler.post {
        if (nav.current == null && state.phase != io.github.leacoder0.tvslite.nav.NavPhase.ENDED) listener.onNote("navigation: active")
        if (state.phase == io.github.leacoder0.tvslite.nav.NavPhase.ENDED && nav.current != null) listener.onNote("navigation: ended")
        nav.onState(state)
    }

    fun setNavNoGps(noGps: Boolean) = handler.post { navNoGps = noGps }

    /** Navigation on cluster turned off: run the end sequence (if anything was shown) and stop. */
    fun stopNavigation() = handler.post { nav.stop() }

    /** Carried by the next 2 s `5B 4A` tick; nothing is written now (stock behaviour, report §3.1). */
    fun setOverspeedByte(kmh: Int) = handler.post { overspeedByte = kmh }

    /**
     * One stored-setting write (`5B 73`), through the serial op queue, only while the session is
     * live. Never queued for later and never resent: a link loss drops it ([WriteOutcome.Dropped]).
     * [onResult] runs once, on the BLE thread.
     */
    fun writeStored(plain: ByteArray, onResult: (WriteOutcome) -> Unit) = handler.post {
        if (!ready || supervisor.phase != LinkSupervisor.Phase.LIVE) {
            onResult(WriteOutcome.Refused("not connected with live data"))
            return@post
        }
        listener.onNote("stored setting write queued: ${ApacheCodec.logHex(plain)} (plain)")
        enqueue(Op.Write(plain.copyOf(), onResult))
    }

    private fun execute(actions: List<Action>) {
        for (a in actions) when (a) {
            Action.OpenLink -> openLink()
            Action.CloseLink -> teardown()
            is Action.Reconnect -> {
                listener.onNote("reconnect: ${a.reason}")
                teardown()
                if (a.backoff) scheduleReopen() else openLink()
            }
            Action.NewSession -> listener.onSessionStart()
            is Action.SendInitial -> {
                listener.onNote("initial sequence: ${a.reason}")
                sendInitialSequence()
            }
            Action.ClearTelemetry -> {
                listener.onNote("telemetry stopped")
                listener.onTelemetryLost()
            }
            Action.Park -> {
                val away = "bike away ${LinkSupervisor.PARK_AFTER_MS / 1000} s"
                if (listener.onParked()) listener.onNote("$away: parked, link stays pending")
                else listener.onNote("$away: not parked, no companion association")
            }
        }
        publish()
    }

    /**
     * In AWAITING_BIKE a known bike shows AwaitingBike (pending autoConnect or its retry backoff);
     * first pairing shows Connecting (direct connect). Caller and navigation frames are enabled only
     * while Connected with live data (idempotent).
     */
    private fun publish() {
        val p = problem
        val status = when {
            supervisor.phase == LinkSupervisor.Phase.STOPPED ->
                if (p != null) ConnectionStatus.Disconnected(p) else ConnectionStatus.Idle
            p != null && supervisor.phase == LinkSupervisor.Phase.AWAITING_BIKE -> ConnectionStatus.Disconnected(p)
            scanning -> ConnectionStatus.Scanning
            else -> when (supervisor.phase) {
                LinkSupervisor.Phase.AWAITING_BIKE ->
                    if (preferredMac != null) ConnectionStatus.AwaitingBike else ConnectionStatus.Connecting
                LinkSupervisor.Phase.LINKING -> ConnectionStatus.Connecting
                LinkSupervisor.Phase.WAITING_FOR_DATA -> ConnectionStatus.WaitingForData
                LinkSupervisor.Phase.LIVE -> ConnectionStatus.Connected
                LinkSupervisor.Phase.STOPPED -> ConnectionStatus.Idle
            }
        }
        if (status != lastStatus) {
            lastStatus = status
            listener.onStatus(status)
        }
        val phase = supervisor.phase
        if (phase != publishedPhase) {
            publishedPhase = phase
            if (phase == LinkSupervisor.Phase.AWAITING_BIKE) armParkTimer() else handler.removeCallbacks(parkTimer)
        }
        callAlerts.onLive(ready && supervisor.phase == LinkSupervisor.Phase.LIVE)
        nav.onLive(ready && supervisor.phase == LinkSupervisor.Phase.LIVE)
    }

    private fun missingPermissions(): List<String> =
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun hasPermissions(): Boolean {
        val missing = missingPermissions()
        if (missing.isEmpty()) return true
        problem = "Missing permission: " + missing.joinToString { it.substringAfterLast('.') }
        execute(supervisor.halt())
        return false
    }

    /**
     * Known bike: a pending autoConnect connection. Otherwise: a first-pairing scan. With Bluetooth
     * off it only sets [problem]; [adapterReceiver] reopens on STATE_ON.
     */
    private fun openLink() {
        handler.removeCallbacks(reopen)
        if (!supervisor.intent || gatt != null || scanning || !hasPermissions()) return
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            problem = "Bluetooth is off"
            publish()
            return
        }
        problem = null
        val mac = preferredMac
        if (mac == null) {
            startScan()
            return
        }
        val dev = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            problem = "Invalid MAC $mac"
            execute(supervisor.halt())
            return
        }
        connect(dev, null, autoConnect = true)
        publish()
    }

    private fun scheduleReopen() {
        handler.removeCallbacks(reopen)
        handler.postDelayed(reopen, backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
    }

    /** A first-pairing scan failed: show why and try again after the backoff. */
    private fun retryLater(reason: String) {
        teardown()
        problem = reason
        publish()
        if (supervisor.intent) scheduleReopen()
    }

    /**
     * Bluetooth off tears the link down and reports it lost; it is reopened on STATE_ON. Registered
     * in `init` after this is initialised; RECEIVER_EXPORTED is safe because ACTION_STATE_CHANGED is
     * a protected system broadcast that only the system sends.
     */
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            handler.post {
                when (state) {
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        if (gatt != null || scanning) listener.onNote("bluetooth off")
                        val wasLinked = gatt != null
                        teardown()
                        if (supervisor.intent && supervisor.phase != LinkSupervisor.Phase.STOPPED) {
                            if (wasLinked) supervisor.onLinkLost("bluetooth off")
                            problem = "Bluetooth is off"
                        }
                        publish()
                    }
                    BluetoothAdapter.STATE_ON -> if (supervisor.intent && supervisor.phase != LinkSupervisor.Phase.STOPPED) {
                        problem = null
                        openLink()
                    }
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            ctx, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    /** Report §1: no ScanFilter (the cluster may not advertise the service UUID). */
    private fun startScan() {
        val adapter = btManager?.adapter ?: return retryLater("Bluetooth unavailable")
        val scanner = adapter.bluetoothLeScanner ?: return retryLater("BLE scanner unavailable")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(emptyList(), settings, scanCallback)
        } catch (e: SecurityException) {
            problem = "Scan denied: ${e.message}"
            execute(supervisor.halt())
            return
        }
        scanning = true
        publish()
        handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
    }

    /** IllegalStateException from stopScan means the adapter was turned off and is ignored. */
    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        handler.removeCallbacks(pickCandidate)
        candidates.clear()
        if (!scanning) return
        scanning = false
        try {
            btManager?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
        } catch (_: IllegalStateException) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { onScanHit(result) }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                retryLater("Scan failed ($errorCode)")
            }
        }
    }

    /**
     * Only used when no bike is known: the stock name rule. A known bike is never scanned for
     * (autoConnect on its MAC), so another TVS device nearby can't be picked
     * by the name rule.
     * Rule from BleEngine.onPeripheralScan$lambda$9: not blank, contains "TVS", not "HUD" (ignore case). [O]
     */
    private fun matches(name: String?): Boolean =
        !name.isNullOrBlank() && name.contains("TVS", true) && !name.contains("HUD", true)

    /** First pairing: name-matched candidates seen in the window; the strongest signal wins. */
    private val candidates = mutableMapOf<String, Pair<ScanResult, String?>>()

    private val pickCandidate = Runnable {
        if (!scanning) return@Runnable
        val best = candidates.values.maxByOrNull { it.first.rssi } ?: return@Runnable
        candidates.clear()
        stopScan()
        connect(best.first.device, best.second, autoConnect = false)
        publish()
    }

    private fun onScanHit(result: ScanResult) {
        if (!scanning || preferredMac != null) return
        val dev = result.device
        val name = result.scanRecord?.deviceName ?: runCatching { dev.name }.getOrNull()
        if (!matches(name)) return
        if (candidates.isEmpty()) handler.postDelayed(pickCandidate, FIRST_PAIR_WINDOW_MS)
        candidates[dev.address] = result to name
    }

    private fun connect(dev: BluetoothDevice, name: String?, autoConnect: Boolean) {
        device = dev
        listener.onDevice(name, dev.address)
        val saved = prefs.getInt(maskKey(dev.address), -1)
        if (saved in ApacheCodec.KNOWN_MASKS) {
            mask = saved; maskVerified = true
        } else {
            mask = ApacheCodec.MASK_U449; maskVerified = false
        }
        probing = !maskVerified
        maskProbe.clear()
        listener.onMask(mask, maskVerified)
        gatt = try {
            dev.connectGatt(ctx, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            problem = "Connect denied: ${e.message}"
            execute(supervisor.halt())
            return
        }
        if (gatt == null) retryLater("connectGatt returned null")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        /** Status 0x08 = supervision timeout: the bike's key was switched off or it left range. */
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) return@post
                when {
                    newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS -> {
                        listener.onNote("link up")
                        execute(supervisor.onLinkUp())
                        if (!g.discoverServices()) linkLost("discoverServices failed")
                    }
                    else -> linkLost("link lost (status $status)")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g != gatt) return@post
                val svc = g.getService(SERVICE_UUID)
                val w = svc?.getCharacteristic(WRITE_UUID)
                val n = svc?.getCharacteristic(NOTIFY_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || w == null || n == null) {
                    linkLost("TVS service not found (status $status)")
                    return@post
                }
                writeChar = w
                enqueue(Op.Mtu)
                enqueue(Op.EnableNotify)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            handler.post { if (g == gatt && opInFlight == Op.Mtu) finishOp() }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt || opInFlight != Op.EnableNotify) return@post
                finishOp()
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    linkLost("CCCD write failed ($status)")
                    return@post
                }
                onReady()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                val op = opInFlight
                if (g == gatt && op is Op.Write) {
                    op.onResult?.invoke(WriteOutcome.Completed(status))
                    finishOp()
                }
            }
        }

        /** API 33+: value is passed in; the framework does not call the deprecated overload. */
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            handler.post { if (g == gatt && c.uuid == NOTIFY_UUID) onNotify(copy) }
        }

        /** Pre-API-33 overload. */
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION") val copy = c.value?.copyOf() ?: return
            handler.post { if (g == gatt && c.uuid == NOTIFY_UUID) onNotify(copy) }
        }
    }

    /** A remembered mask was verified for this MAC earlier, so reconnects stay on it ([preferredMac]). */
    private fun onReady() {
        ready = true
        backoffMs = BACKOFF_MIN_MS
        if (maskVerified) device?.address?.let { preferredMac = it.uppercase() }
        execute(supervisor.onSessionReady())
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_TICK_MS)
    }

    /** Report §3: rider name x3 at 400 ms, then mobile status now and every 2 s. Replaces a pending run. */
    private fun sendInitialSequence() {
        handler.removeCallbacksAndMessages(initialSequence)
        handler.removeCallbacks(statusTick)
        var at = 0L
        if (riderName.isNotBlank()) {
            repeat(RIDER_NAME_REPEATS) {
                handler.postDelayed({ if (ready) enqueue(Op.Write(ApacheCodec.buildRiderName(riderName))) }, initialSequence, at)
                at += RIDER_NAME_GAP_MS
            }
        }
        handler.postDelayed({ if (ready) statusTick.run() }, initialSequence, at)
    }

    private fun linkLost(reason: String) {
        listener.onNote(reason)
        teardown()
        execute(supervisor.onLinkLost(reason))
    }

    /** All-zero frames validate under no mask; they are kept out of the probe so it can't give up early. */
    private fun onNotify(wire: ByteArray) {
        val telemetry = ApacheCodec.decodeWire(wire, mask)
        if (probing && wire.size == ApacheCodec.FRAME_LEN && telemetry != Telemetry.NotReady) probeMask(wire)
        listener.onFrame(Direction.RX, wire, ApacheCodec.xor(wire, mask))
        execute(supervisor.onFrame(LinkSupervisor.classify(telemetry)))
        if (telemetry != Telemetry.NotReady) listener.onTelemetry(telemetry)
    }

    /**
     * Auto-detect 0xEB vs 0xEA by checksum, persist per MAC. If no mask validates after
     * [MASK_PROBE_FRAMES] frames (the stock app never checks RX checksums, report §8 Q5), keep 0xEB
     * unverified and stop probing for this session; nothing is persisted. Once verified, [preferredMac]
     * is set so reconnects go to this MAC only.
     */
    private fun probeMask(wire: ByteArray) {
        maskProbe += wire
        val found = ApacheCodec.detectMask(maskProbe)
        val mac = device?.address
        if (found != null && maskProbe.size >= 2) {
            mask = found; maskVerified = true; probing = false
            maskProbe.clear()
            if (mac != null) {
                prefs.edit().putInt(maskKey(mac), found).apply()
                preferredMac = mac.uppercase()
            }
            listener.onMask(mask, true)
        } else if (maskProbe.size >= MASK_PROBE_FRAMES) {
            maskProbe.clear()
            probing = false
            listener.onMask(mask, false)
        }
    }

    private fun enqueue(op: Op) {
        val key = (op as? Op.Write)?.coalesceKey
        val queued = if (key == null) -1 else ops.indexOfFirst { (it as? Op.Write)?.coalesceKey == key }
        if (queued >= 0) {
            ops.removeAt(queued)
            ops.add(queued, op)
        } else {
            ops.addLast(op)
        }
        pump()
    }

    private fun finishOp() {
        handler.removeCallbacks(opTimeout)
        opInFlight = null
        pump()
    }

    /** A failed EnableNotify loses the link; a failed MTU request or single write is not fatal. */
    private fun pump() {
        if (opInFlight != null) return
        val g = gatt ?: return dropOps()
        val op = ops.removeFirstOrNull() ?: return
        opInFlight = op
        val started = try {
            when (op) {
                Op.Mtu -> g.requestMtu(MTU)
                Op.EnableNotify -> enableNotify(g)
                is Op.Write -> write(g, op.plain)
            }
        } catch (_: SecurityException) {
            false
        }
        if (!started) {
            opInFlight = null
            (op as? Op.Write)?.onResult?.invoke(WriteOutcome.NotStarted)
            if (op == Op.EnableNotify) return linkLost("could not enable notifications")
            pump()
            return
        }
        handler.postDelayed(opTimeout, OP_TIMEOUT_MS)
    }

    /** Empties the queue; a pending stored-setting write learns it was never sent. */
    private fun dropOps() {
        ops.forEach { (it as? Op.Write)?.onResult?.invoke(WriteOutcome.Dropped) }
        ops.clear()
    }

    /** NOTIFY preferred, INDICATE fallback. [O] BluetoothPeripheral.setNotify */
    private fun enableNotify(g: BluetoothGatt): Boolean {
        val ch = g.getService(SERVICE_UUID)?.getCharacteristic(NOTIFY_UUID) ?: return false
        val cccd = ch.getDescriptor(CCCD_UUID) ?: return false
        if (!g.setCharacteristicNotification(ch, true)) return false
        val value = when {
            ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else -> return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    /** Writes with response (WRITE_TYPE_DEFAULT). [O] */
    private fun write(g: BluetoothGatt, plain: ByteArray): Boolean {
        val ch = writeChar ?: return false
        val wire = ApacheCodec.xor(plain, mask)
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, wire, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = type
            @Suppress("DEPRECATION")
            ch.value = wire
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
        if (ok) listener.onFrame(Direction.TX, wire, plain)
        return ok
    }

    /**
     * SignalStrength.level (0..4) needs no permission. Network type stays 0 (encoding unknown).
     * Missed calls come from CallAlertMonitor when call alerts are on, else 0.
     */
    private fun currentMobileStatus(): ApacheCodec.MobileStatus {
        val battery = ctx.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0
        val signal = runCatching { ctx.getSystemService(TelephonyManager::class.java)?.signalStrength?.level }
            .getOrNull() ?: 0
        return ApacheCodec.MobileStatus.at(
            LocalDateTime.now(), signal = signal, batteryPercent = battery, overspeedLimitKmh = overspeedByte,
            missedCalls = missedCalls,
        )
    }

    /** Closes the link (or pending connection) and the scan; the supervisor decides what follows. */
    private fun teardown() {
        stopScan()
        handler.removeCallbacksAndMessages(initialSequence)
        handler.removeCallbacks(statusTick)
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(opTimeout)
        handler.removeCallbacks(reopen)
        ready = false
        (opInFlight as? Op.Write)?.onResult?.invoke(WriteOutcome.Dropped)
        opInFlight = null
        dropOps()
        writeChar = null
        gatt?.let { g ->
            try {
                g.disconnect()
                g.close()
            } catch (_: SecurityException) {
            }
        }
        gatt = null
    }
}

/** How a stored-setting write ended. Only [Completed] with status 0 means the bike acknowledged it. */
sealed class WriteOutcome {
    /** onCharacteristicWrite arrived; [gattStatus] 0 = GATT_SUCCESS (write-with-response ack). */
    data class Completed(val gattStatus: Int) : WriteOutcome()
    /** Not sent: the link was not live when the write reached the BLE thread. */
    data class Refused(val reason: String) : WriteOutcome()
    /** writeCharacteristic refused to start. */
    data object NotStarted : WriteOutcome()
    /** Started, but no onCharacteristicWrite within the op timeout (it may or may not have arrived). */
    data object Timeout : WriteOutcome()
    /** The link closed before (or while) it was sent. */
    data object Dropped : WriteOutcome()

    val acknowledged: Boolean get() = this is Completed && gattStatus == 0

    fun describe(): String = when (this) {
        is Completed -> if (gattStatus == 0) "sent, GATT ack" else "sent, GATT status $gattStatus"
        is Refused -> "not sent: $reason"
        NotStarted -> "not sent: writeCharacteristic refused"
        Timeout -> "sent, no GATT response in 5 s"
        Dropped -> "not sent: link closed"
    }
}

/** NOTE = a link / watchdog step recorded between the frames (text, not hex). */
enum class Direction { RX, TX, NOTE }

sealed class ConnectionStatus {
    /** Not connecting: the user disconnected (or never connected). */
    data object Idle : ConnectionStatus()
    /** First pairing: scanning for the strongest TVS device. */
    data object Scanning : ConnectionStatus()
    /** Known bike, pending autoConnect connection: bike off or out of range; reconnects by itself. */
    data object AwaitingBike : ConnectionStatus()
    data object Connecting : ConnectionStatus()
    /** Session open, no telemetry yet (or all-zero frames: the cluster isn't ready). */
    data object WaitingForData : ConnectionStatus()
    /** Live telemetry. */
    data object Connected : ConnectionStatus()
    data class Disconnected(val reason: String) : ConnectionStatus()
}
