package io.github.leacoder0.tvslite.ble

import android.content.Context
import android.content.SharedPreferences
import io.github.leacoder0.tvslite.nav.NavState
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BikeState(
    val connection: ConnectionStatus = ConnectionStatus.Idle,
    val deviceName: String? = null,
    val mac: String? = null,
    /** XOR mask in use; [maskVerified] = confirmed by RX checksums (or remembered for this MAC). */
    val mask: Int? = null,
    val maskVerified: Boolean = false,
    val main: Telemetry.Main? = null,
    val status: Telemetry.Status? = null,
    val range: Telemetry.Range? = null,
    val lap: Telemetry.Lap? = null,
    val ems: Telemetry.Ems? = null,
    val tpmsFront: Telemetry.Tpms? = null,
    val tpmsRear: Telemetry.Tpms? = null,
    /** Last 0x5F frame whose position byte was 0xFF (unknown). */
    val tpmsUnknown: Telemetry.Tpms? = null,
    /** Last gear the app considers valid; 0x11 frames with an ignored gear byte keep this. */
    val gear: Int? = null,
    /** Epoch millis of the last RX frame. */
    val lastFrameAt: Long? = null,
    /** The remembered bike: persisted only after its frames verified. */
    val verifiedMac: String? = null,
    /** Epoch millis when the current session (notifications enabled) started; null = none. */
    val sessionStartedAt: Long? = null,
) {
    /** Live values only; identity, mask and session stay. */
    fun withoutTelemetry(): BikeState = copy(
        main = null, status = null, range = null, lap = null, ems = null,
        tpmsFront = null, tpmsRear = null, tpmsUnknown = null, gear = null, lastFrameAt = null,
    )

    /** A new connection: nothing from the previous session may be shown as live. */
    fun forNewSession(now: Long): BikeState = withoutTelemetry().copy(sessionStartedAt = now)
}

data class RawFrame(
    val timestamp: Long,
    val direction: Direction,
    /** Bytes as seen on the air. */
    val rawHex: String,
    /** XOR-decoded plaintext (null if not decodable). For [Direction.NOTE], null. */
    val decodedHex: String?,
    /** [BikeState.sessionStartedAt] when the frame was seen (drives the connection raw capture). */
    val sessionStartedAt: Long? = null,
    /** Byte [1] of an RX/TX frame (parsed once here); null for notes. */
    val frameId: Int? = null,
) {
    companion object {
        /**
         * The one place a frame becomes a log entry (raw log ring, export and the raw_frame capture
         * all read it). Text frames (`5B 43` caller, `5B 52` rider name) are redacted to their header.
         */
        fun capture(timestamp: Long, direction: Direction, wire: ByteArray, plain: ByteArray?, sessionStartedAt: Long?) =
            RawFrame(
                timestamp, direction, ApacheCodec.logHex(wire), plain?.let(ApacheCodec::logHex), sessionStartedAt,
                ApacheCodec.frameId(wire),
            )
    }
}

object BikeRepository {
    private const val LOG_CAPACITY = 2000
    private const val PREFS = "bike_repo"
    private const val KEY_LAST_MAC = "last_mac"
    private const val KEY_RIDER = "rider_name"
    /** The user's intent: false after Disconnect, true after Connect. Gates every automatic start. */
    private const val KEY_AUTO_CONNECT = "auto_connect"

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private var connection: BikeConnection? = null

    private val _state = MutableStateFlow(BikeState())
    val state: StateFlow<BikeState> = _state.asStateFlow()

    private val ring = ArrayDeque<RawFrame>(LOG_CAPACITY)
    private val _rawLog = MutableStateFlow<List<RawFrame>>(emptyList())
    val rawLog: StateFlow<List<RawFrame>> = _rawLog.asStateFlow()

    /** Every RX/TX frame as it happens (no replay). Emission never blocks the BLE thread. */
    private val _frames = MutableSharedFlow<RawFrame>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val frames: SharedFlow<RawFrame> = _frames.asSharedFlow()

    @Synchronized
    fun init(context: Context) {
        if (connection != null) return
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        connection = BikeConnection(appContext, listener)
        val mac = prefs.getString(KEY_LAST_MAC, null)
        _state.update { it.copy(mac = mac, verifiedMac = mac) }
    }

    private fun conn(): BikeConnection = checkNotNull(connection) { "BikeRepository.init() not called" }

    val riderName: String get() = prefs.getString(KEY_RIDER, "") ?: ""
    val lastMac: String? get() = prefs.getString(KEY_LAST_MAC, null)
    /** False only after the user's Disconnect (until the next Connect). */
    val autoConnectEnabled: Boolean get() = prefs.getBoolean(KEY_AUTO_CONNECT, true)

    /**
     * The user's Connect: intent on, foreground service, then a link to the verified bike
     * (autoConnect, no scan), else [preferredMac] (the cloud's macId), else a first-pairing scan.
     * The verified MAC wins so automatic and manual starts never target different devices.
     * While waiting for the bike it is an immediate retry.
     */
    fun connect(preferredMac: String?) {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, true).apply()
        val mac = lastMac ?: normalizeMac(preferredMac)
        BikeService.start(appContext)
        conn().start(mac, riderName, manual = true)
    }

    /**
     * Automatic start (CDM presence, app launch) for the remembered bike only. No-op if the user
     * disconnected, no bike is verified yet, or [mac] is another device. Never disturbs a link.
     */
    fun autoConnect(mac: String? = null): Boolean {
        val known = lastMac ?: return false
        if (!autoConnectEnabled) return false
        if (mac != null && !mac.equals(known, ignoreCase = true)) return false
        BikeService.start(appContext)
        conn().start(known, riderName, manual = false)
        return true
    }

    /**
     * Canonical "AA:BB:CC:DD:EE:FF", or null. The cloud's `macId` format is unconfirmed [I], so
     * separators are dropped and anything that isn't 12 hex digits is ignored (name match still applies).
     */
    fun normalizeMac(raw: String?): String? {
        val hex = raw?.filter { it.isLetterOrDigit() }?.uppercase() ?: return null
        if (hex.length != 12 || hex.any { it !in "0123456789ABCDEF" }) return null
        return hex.chunked(2).joinToString(":")
    }

    /**
     * Drops the remembered bike so the next connect pairs afresh (strongest nearby TVS device), and
     * removes its companion association (which also stops presence observing).
     */
    fun forgetBike() {
        val mac = lastMac
        disconnect()
        prefs.edit().remove(KEY_LAST_MAC).apply()
        mac?.let { CompanionPairing.forget(appContext, it) }
        _state.update { it.copy(mac = null, verifiedMac = null, deviceName = null, mask = null, maskVerified = false) }
    }

    /** The user's Disconnect: intent off, so nothing reconnects or auto-starts until [connect]. */
    fun disconnect() {
        prefs.edit().putBoolean(KEY_AUTO_CONNECT, false).apply()
        conn().stop()
        BikeService.stop(appContext)
    }

    fun setRiderName(name: String) {
        prefs.edit().putString(KEY_RIDER, name).apply()
        conn().setRiderName(name)
    }

    /**
     * Call alerts (CallAlertMonitor, opt-in). [text] is the caller name or number: it goes only to the
     * bike, as `5B 43` frames while the bike is live; it is never logged or stored.
     */
    fun sendCaller(text: String) { conn().sendCaller(text) }

    /** The call was answered or ended: stop the caller frames (one status frame follows). */
    fun stopCaller() { conn().stopCaller() }

    /** New missed calls for `5B 4A` [10]; 0 while call alerts are off. */
    fun setMissedCalls(count: Int) { conn().setMissedCalls(count) }

    /**
     * Navigation on cluster (NavBridge, opt-in): the latest tracked state. Instruction text goes only
     * to the bike (`5B 4F`, redacted in the raw log); it is never logged or stored.
     */
    fun setNavState(state: NavState) { conn().setNavState(state) }

    /** Location services off: the no-GPS branch of `5A 4E` (prefix 6, alert 1). */
    fun setNavNoGps(noGps: Boolean) { conn().setNavNoGps(noGps) }

    /** The feature was turned off: clear the cluster (end sequence) and stop sending. */
    fun stopNavigation() { conn().stopNavigation() }

    /** `5B 4A` [3] from the next 2 s status tick (BikeSettings: limit when on, 120 when off). */
    fun setOverspeedByte(kmh: Int) { conn().setOverspeedByte(kmh) }

    /** One stored-setting write while live; see [BikeConnection.writeStored]. Never retried. */
    fun writeStored(plain: ByteArray, onResult: (WriteOutcome) -> Unit) { conn().writeStored(plain, onResult) }

    fun clearLog() {
        synchronized(ring) {
            ring.clear()
            _rawLog.value = emptyList()
        }
    }

    /** Writes the current log to cacheDir/logs and returns the file. */
    fun exportLog(context: Context): File {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(Instant.now())
        val file = File(dir, "tvs-lite-$stamp.txt")
        val s = state.value
        file.bufferedWriter().use { w ->
            w.appendLine("# TVS Lite raw frame log")
            w.appendLine("# device=${s.deviceName} mac=${s.mac} mask=${s.mask?.let { "%02X".format(it) }} verified=${s.maskVerified}")
            w.appendLine("# time\tdir\twire\tdecoded")
            rawLog.value.forEach { f ->
                w.appendLine("${formatTime(f.timestamp)}\t${f.direction}\t${f.rawHex}\t${f.decodedHex ?: "-"}")
            }
        }
        return file
    }

    private val timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    fun formatTime(epochMs: Long): String = timeFmt.format(Instant.ofEpochMilli(epochMs))

    private val listener = object : BikeConnection.Listener {
        override fun onStatus(status: ConnectionStatus) {
            _state.update { it.copy(connection = status) }
        }

        override fun onDevice(name: String?, mac: String) {
            _state.update { it.copy(deviceName = name ?: it.deviceName, mac = mac) }
        }

        /**
         * A device is remembered as "the bike" only once its frames validate, not merely because it
         * answered a scan: an unverified device must never become the strict-match target.
         */
        override fun onMask(mask: Int, verified: Boolean) {
            val mac = if (verified) _state.value.mac else null
            mac?.let { prefs.edit().putString(KEY_LAST_MAC, it).apply() }
            _state.update { it.copy(mask = mask, maskVerified = verified, verifiedMac = mac ?: it.verifiedMac) }
        }

        override fun onFrame(direction: Direction, wire: ByteArray, plain: ByteArray?) {
            val now = System.currentTimeMillis()
            log(RawFrame.capture(now, direction, wire, plain, _state.value.sessionStartedAt))
            if (direction == Direction.RX) _state.update { it.copy(lastFrameAt = now) }
        }

        /**
         * Also (re)starts [BikeService]: after a park the pending link can come up with no service
         * running. Allowed from the background through the companion association.
         */
        override fun onSessionStart() {
            _state.update { it.forNewSession(System.currentTimeMillis()) }
            BikeService.start(appContext)
        }

        /**
         * Parked: stop the service; the intent and the pending autoConnect link stay. Only with a
         * companion association for the bike: without one nothing may restart the service from the
         * background (and there is none before the first pairing), so it keeps running.
         */
        override fun onParked(): Boolean {
            val mac = lastMac ?: return false
            if (!CompanionPairing.isAssociated(appContext, mac)) return false
            BikeService.stop(appContext)
            return true
        }

        override fun onTelemetryLost() {
            _state.update { it.withoutTelemetry() }
        }

        override fun onNote(text: String) {
            log(RawFrame(System.currentTimeMillis(), Direction.NOTE, text, null, _state.value.sessionStartedAt))
        }

        private fun log(entry: RawFrame) {
            synchronized(ring) {
                if (ring.size >= LOG_CAPACITY) ring.removeFirst()
                ring.addLast(entry)
                _rawLog.value = ring.toList()
            }
            _frames.tryEmit(entry)
        }

        override fun onTelemetry(telemetry: Telemetry) {
            _state.update { s ->
                when (telemetry) {
                    is Telemetry.Main -> s.copy(main = telemetry)
                    is Telemetry.Status -> s.copy(status = telemetry, gear = telemetry.gear ?: s.gear)
                    is Telemetry.Range -> s.copy(range = telemetry)
                    is Telemetry.Lap -> s.copy(lap = telemetry)
                    is Telemetry.Ems -> s.copy(ems = telemetry)
                    is Telemetry.Tpms -> when (telemetry.position) {
                        TyrePosition.FRONT -> s.copy(tpmsFront = telemetry)
                        TyrePosition.REAR -> s.copy(tpmsRear = telemetry)
                        null -> s.copy(tpmsUnknown = telemetry)
                    }
                    is Telemetry.Unknown, Telemetry.NotReady -> s
                }
            }
        }
    }
}
