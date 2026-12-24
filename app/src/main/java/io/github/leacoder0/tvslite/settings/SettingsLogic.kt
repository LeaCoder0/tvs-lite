package io.github.leacoder0.tvslite.settings

import io.github.leacoder0.tvslite.ble.ApacheCodec
import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import io.github.leacoder0.tvslite.ble.Direction
import io.github.leacoder0.tvslite.ble.toHex
import kotlin.math.roundToInt

/**
 * Bike settings, pure Kotlin (JVM-tested): overspeed byte and clamping, the two experimental
 * `5B 73` timers, the Apply gate and the post-write evidence window.
 * Source: static analysis of TVS Connect 8.14.2. [O] = read in stock code, [I] = ours.
 */
object Overspeed {
    /** `5B 4A` [3] is a signed byte cast in stock (values > 255 wrap), so the wire value is 1..255. */
    const val WIRE_MIN = 1
    const val WIRE_MAX = 255

    /**
     * Stock U449 is a free 3-digit km/h field with no validation [O]. Our picker [I]: 20..200 km/h
     * in 5 km/h steps (covers town limits to above the bike's top speed; below 20 would nag at walking pace).
     */
    const val UI_MIN = 20
    const val UI_MAX = 200
    const val UI_STEP = 5

    /** Alert default OFF like stock [O]; the limit default 80 is the sibling Apache SeekBar start [O, not U449]. */
    const val DEFAULT_ENABLED = false
    const val DEFAULT_LIMIT = 80

    fun clampWire(kmh: Int): Int = kmh.coerceIn(WIRE_MIN, WIRE_MAX)

    /** Picker value: clamped to [UI_MIN]..[UI_MAX], snapped to the nearest [UI_STEP]. */
    fun snapUi(kmh: Int): Int {
        val c = kmh.coerceIn(UI_MIN, UI_MAX)
        return (UI_MIN + ((c - UI_MIN).toDouble() / UI_STEP).roundToInt() * UI_STEP).coerceAtMost(UI_MAX)
    }

    /** `5B 4A` [3]: the limit when the alert is on, else the stock 120 (BlePacketsProvider.sendApacheMobileData). [O] */
    fun statusByte(enabled: Boolean, limitKmh: Int): Int =
        if (enabled) clampWire(limitKmh) else ApacheCodec.OVERSPEED_OFF_KMH
}

/**
 * The two `5B 73` timers. Range / step / default are the stock Jupiter-family sliders
 * (FragmentVehicleSettingsBindingImpl.executeBindings, VehicleSettingsFragment.setDefaultValuesToSlider;
 * report §2.2) [O]. Stock offers neither for U449 (report §1.2), hence experimental.
 * Wire value = roundToInt(slider) * 1000 ms [O], so an ISS half step is sent rounded half up.
 */
enum class BikeTimer(
    val key: String,
    val label: String,
    val calibrationId: Int,
    val min: Float,
    val max: Float,
    val step: Float,
    val stockDefault: Float,
) {
    FOLLOW_ME("follow_me", "Follow-me headlamp", ApacheCodec.CAL_ID_FOLLOW_ME, 10f, 30f, 10f, 10f),
    ISS("iss", "Idle start-stop", ApacheCodec.CAL_ID_ISS, 3f, 10f, 0.5f, 3f);

    /** Material Slider `steps`: the positions between the ends. */
    val sliderSteps: Int get() = ((max - min) / step).roundToInt() - 1

    /** Clamp to the stock range and snap to the stock step. */
    fun snap(value: Float): Float {
        val c = value.coerceIn(min, max)
        return (min + ((c - min) / step).roundToInt() * step).coerceIn(min, max)
    }

    /** Whole seconds actually sent: stock `MathKt.roundToInt(slider)`. */
    fun wireSeconds(value: Float): Int = snap(value).roundToInt()

    fun write(value: Float): TimerWrite {
        val s = wireSeconds(value)
        return TimerWrite(this, s, ApacheCodec.buildCalibrationWrite(calibrationId, s * 1000))
    }

    companion object {
        fun byKey(key: String): BikeTimer? = entries.firstOrNull { it.key == key }
    }
}

/** One planned `5B 73` write: [plain] is the stock frame before the XOR. */
class TimerWrite(val timer: BikeTimer, val seconds: Int, val plain: ByteArray) {
    val valueMs: Int get() = seconds * 1000
    val hex: String get() = plain.toHex()
}

/** Telemetry newer than this counts as live (same rule as RideRecorder.STALE_AFTER_MS). */
const val LIVE_STALE_MS = 5_000L

/** Connected with live data: the only state in which a stored write may be sent. */
fun isLive(s: BikeState, nowMs: Long): Boolean =
    s.connection == ConnectionStatus.Connected && s.lastFrameAt?.let { nowMs - it in 0..LIVE_STALE_MS } == true

/**
 * Apply gate for the timer writes (shared by both timers). A confirmed tap sends exactly one frame,
 * only while live, and then nothing more for [cooldownMs]. Nothing is ever queued, retried or
 * resent: a refused tap is just refused. [now] is a monotonic clock.
 */
class TimerApplyGate(
    private val now: () -> Long,
    private val send: (TimerWrite) -> Unit,
    val cooldownMs: Long = COOLDOWN_MS,
) {
    companion object {
        const val COOLDOWN_MS = 3_000L
    }

    sealed class Decision {
        data class Sent(val write: TimerWrite) : Decision()
        data object NotLive : Decision()
        data class CoolingDown(val remainingMs: Long) : Decision()
    }

    private var lastSentAt: Long? = null

    fun cooldownRemainingMs(): Long =
        lastSentAt?.let { (cooldownMs - (now() - it)).coerceAtLeast(0) } ?: 0L

    fun canApply(live: Boolean): Boolean = live && cooldownRemainingMs() == 0L

    @Synchronized
    fun apply(timer: BikeTimer, value: Float, live: Boolean): Decision {
        if (!live) return Decision.NotLive
        val left = cooldownRemainingMs()
        if (left > 0) return Decision.CoolingDown(left)
        val w = timer.write(value)
        lastSentAt = now()
        send(w)
        return Decision.Sent(w)
    }
}

/**
 * The 15 s after each timer write: every frame in it is kept in raw_frame (even with raw capture
 * off), and RX frame ids outside [ApacheCodec.KNOWN_RX_IDS] are flagged on that write's history row.
 * Windows may overlap (writes 3 s apart); a frame counts for each window it falls in. Single-threaded
 * (callers synchronise).
 */
class EvidenceTracker(val windowMs: Long = WINDOW_MS, val graceMs: Long = GRACE_MS) {
    companion object {
        const val WINDOW_MS = 15_000L
        /** Frames are delivered a little after their timestamp; a window closes this much later. */
        const val GRACE_MS = 2_000L

        fun formatIds(ids: Collection<Int>): String = ids.sorted().joinToString(", ") { "0x%02X".format(it) }
    }

    private class Window(val historyId: Long, val startMs: Long) {
        val unknown = sortedSetOf<Int>()
        var frames = 0
    }

    /** [unknownIds] is the full set so far for [historyId]; emitted only when it grew. */
    data class Flag(val historyId: Long, val unknownIds: Set<Int>)
    data class Closed(val historyId: Long, val frames: Int, val unknownIds: Set<Int>)
    data class Observation(val capture: Boolean, val flags: List<Flag>)

    private val open = ArrayList<Window>()

    val active: Boolean get() = open.isNotEmpty()

    fun start(historyId: Long, startMs: Long) {
        open += Window(historyId, startMs)
    }

    fun onFrame(tMs: Long, direction: Direction, frameId: Int?): Observation {
        var capture = false
        val flags = ArrayList<Flag>()
        for (w in open) {
            if (tMs - w.startMs !in 0 until windowMs) continue
            capture = true
            w.frames++
            if (direction == Direction.RX && frameId != null && frameId !in ApacheCodec.KNOWN_RX_IDS && w.unknown.add(frameId)) {
                flags += Flag(w.historyId, w.unknown.toSet())
            }
        }
        return Observation(capture, flags)
    }

    /** Closes windows that ended at least [graceMs] before [nowMs]. */
    fun expire(nowMs: Long): List<Closed> {
        val done = open.filter { nowMs - it.startMs >= windowMs + graceMs }
        open.removeAll(done.toSet())
        return done.map { Closed(it.historyId, it.frames, it.unknown.toSet()) }
    }
}
