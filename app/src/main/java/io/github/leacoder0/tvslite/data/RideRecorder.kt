package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import kotlin.math.max
import kotlin.math.roundToLong

/** One `ride` row. Durations are kept in ms here and stored as whole seconds. [endReason] null = open. */
data class RideAggregate(
    val id: Long = 0,
    val startMs: Long,
    /** Last time the bike was active (rpm > 0 or speed > 0). */
    val endMs: Long,
    val startOdoKm: Double? = null,
    val endOdoKm: Double? = null,
    val distanceKm: Double = 0.0,
    val movingMs: Long = 0,
    val maxSpeed: Int = 0,
    val avgMovingSpeed: Double = 0.0,
    val maxRpm: Int = 0,
    /** 0x10[6] fuel reading (not a %): median of the ride's first 10 s ([FuelTrack]). */
    val fuelStartPct: Int? = null,
    /** 0x10[6] fuel reading: median of the ride's last 10 s. */
    val fuelEndPct: Int? = null,
    val maxLeanRaw: Int? = null,
    val urbanMs: Long = 0,
    val sportMs: Long = 0,
    val rainMs: Long = 0,
    val otherMs: Long = 0,
    val endReason: String? = null,
    /** Summed 0x18 injection-counter increases ([FuelCounter]); null = not computed (pre-v4 ride, backfilled). */
    val fuelCounts: Long? = null,
    /** Odometer distance over the same readings as [fuelCounts]; null = fewer than two readings. */
    val fuelKm: Double? = null,
) {
    val durationMs: Long get() = endMs - startMs
    val isOpen: Boolean get() = endReason == null
}

data class SampleRow(
    val rideId: Long,
    val tMs: Long,
    val speed: Int?,
    val rpm: Int?,
    val gear: Int?,
    val throttle: Int?,
    val fuelPct: Int?,
    val odoKm: Double?,
    val rideMode: Int?,
    val leanRaw: Int?,
    val emsVolts: Double?,
    val ignition: Boolean?,
    /** The ride's injection counts so far ([RideAggregate.fuelCounts] at [tMs]); null = no counter data. */
    val fuelTotal: Long? = null,
)

/** [rideId] null: a connection-start frame captured outside any ride. */
data class FrameRow(val rideId: Long?, val tMs: Long, val dir: String, val hex: String)

/** Where the recorder writes. Implementations may buffer everything except [open] until [flush]. */
interface RideSink {
    /** Inserts the ride immediately and returns its id. */
    fun open(ride: RideAggregate): Long
    /** Latest aggregate for an open (or just closed) ride; persisted by the next [flush]. */
    fun update(ride: RideAggregate)
    fun sample(row: SampleRow)
    fun frame(row: FrameRow)
    fun flush()
    /** The ride's start fuel reading is final (first 10 s seen, or the ride ended): a refuel check may run. */
    fun fuelStartSettled(rideId: Long) {}
}

/**
 * Ride detection and aggregation, driven by [BikeState] snapshots and an injected clock (`now`).
 * Pure Kotlin, single-threaded: call every method from one thread / serial dispatcher.
 *
 * - Start: fresh telemetry with rpm > 0 or speed > 0. A parked bike (key on, engine off) streams
 *   rpm 0 / speed 0 and never starts a ride.
 * - End: [END_AFTER_MS] connected without activity ("idle"), or disconnected for more than
 *   [END_AFTER_MS] ("disconnected"). A reconnect restarts the idle timer, so a reconnect within
 *   the window continues the same ride. The ride's end time is its last active moment.
 * - Distance: odometer delta; integrated speed only when the odometer is missing.
 * - Fuel: [FuelTrack] over the fresh 0x18 counter and 0x10 odometer / fuel readings (the same
 *   rules the backfill applies to stored raw frames).
 *
 * Call [onState] on every state change and at least once a second (the timeouts need ticks
 * while disconnected).
 */
class RideRecorder(private val sink: RideSink, var keepRawFrames: Boolean = true) {
    companion object {
        const val END_AFTER_MS = 120_000L
        const val SAMPLE_EVERY_MS = 1_000L
        const val FLUSH_EVERY_MS = 5_000L
        /** Telemetry older than this is treated as absent. */
        const val STALE_AFTER_MS = 5_000L
        /** Longer gaps between updates are not integrated into time / distance. */
        const val MAX_STEP_MS = 5_000L

        const val END_IDLE = "idle"
        const val END_DISCONNECTED = "disconnected"
        const val END_STOPPED = "stopped"
        const val END_RECOVERED = "recovered"

        const val MODE_URBAN = 1
        const val MODE_SPORT = 2
        const val MODE_RAIN = 3

        fun odometerDistance(startKm: Double?, endKm: Double?): Double? =
            if (startKm != null && endKm != null && endKm >= startKm) ((endKm - startKm) * 10).roundToLong() / 10.0 else null
    }

    var ride: RideAggregate? = null
        private set
    val activeRideId: Long? get() = ride?.id

    /** Time of the previous update with fresh telemetry; only fresh-to-fresh steps are integrated. */
    private var lastFreshAt: Long? = null
    private var lastActiveAt = 0L
    private var quietSince = 0L
    private var disconnectedAt: Long? = null
    private var lastSampleAt: Long? = null
    private var lastFlushAt = 0L
    private var integratedKm = 0.0
    /** Null for a resumed pre-v4 ride: its fuel stays NULL and the next startup backfill computes it. */
    private var fuel: FuelTrack? = null
    private var settledReported = false

    /** Continues an open ride found in the DB (process restarted within the end window). */
    fun resume(open: RideAggregate, now: Long) {
        require(open.isOpen && open.id != 0L)
        ride = open
        lastActiveAt = open.endMs
        quietSince = now
        disconnectedAt = null
        lastSampleAt = null
        lastFreshAt = null
        lastFlushAt = now
        integratedKm = open.distanceKm
        fuel = open.fuelCounts?.let { FuelTrack.resumed(it, open.fuelKm, open.endOdoKm, open.fuelStartPct) }
        settledReported = true
    }

    /**
     * A reconnect restarts [quietSince]: nothing is known about the gap, so it is not evidence of
     * idling. With no ride, connection-start raw frames are still buffered (onFrame), so they must be
     * flushed on the same cadence; returning before the flush lost them.
     */
    fun onState(s: BikeState, now: Long) {
        val connected = s.connection == ConnectionStatus.Connected
        if (!connected) {
            if (disconnectedAt == null) disconnectedAt = now
        } else if (disconnectedAt != null) {
            disconnectedAt = null
            quietSince = now
        }
        val fresh = connected && s.lastFrameAt?.let { now - it <= STALE_AFTER_MS } == true
        val main = if (fresh) s.main else null
        val speed = main?.speedKmh ?: 0
        val rpm = main?.engineRpm ?: 0
        val active = speed > 0 || rpm > 0

        var r = ride
        if (r == null) {
            if (!active) {
                if (now - lastFlushAt >= FLUSH_EVERY_MS) {
                    sink.flush()
                    lastFlushAt = now
                }
                return
            }
            r = RideAggregate(startMs = now, endMs = now)
            r = r.copy(id = sink.open(r))
            lastActiveAt = now
            quietSince = now
            lastSampleAt = null
            lastFreshAt = null
            lastFlushAt = now
            integratedKm = 0.0
            fuel = FuelTrack()
            settledReported = false
        }

        val dt = if (fresh) lastFreshAt?.let { now - it }?.takeIf { it in 1..MAX_STEP_MS } ?: 0L else 0L
        lastFreshAt = if (fresh) now else null

        if (main != null) {
            val odo = main.odometerKm.takeIf { it > 0 }
            r = r.copy(
                maxSpeed = max(r.maxSpeed, speed),
                maxRpm = max(r.maxRpm, rpm),
                startOdoKm = r.startOdoKm ?: odo,
                endOdoKm = odo ?: r.endOdoKm,
            )
        }
        val f = fuel
        if (f != null) {
            if (main != null) f.onMain(now, (main.odometerKm * 10).roundToLong(), main.fuelRaw)
            if (fresh) s.ems?.let { f.onCounter(it.fuelInjectionVolume) }
            r = r.copy(fuelStartPct = f.fuelStart, fuelEndPct = f.fuelEnd, fuelCounts = f.counts, fuelKm = f.fuelKm)
        }
        val lean = if (fresh) s.range?.leanAngleRaw else null
        if (lean != null) r = r.copy(maxLeanRaw = max(r.maxLeanRaw ?: lean, lean))
        if (speed > 0) {
            r = r.copy(movingMs = r.movingMs + dt)
            integratedKm += speed * dt / 3_600_000.0
        }
        if (active) {
            r = when (s.status?.rideMode) {
                MODE_URBAN -> r.copy(urbanMs = r.urbanMs + dt)
                MODE_SPORT -> r.copy(sportMs = r.sportMs + dt)
                MODE_RAIN -> r.copy(rainMs = r.rainMs + dt)
                else -> r.copy(otherMs = r.otherMs + dt)
            }
            lastActiveAt = now
            quietSince = now
        }
        val distance = odometerDistance(r.startOdoKm, r.endOdoKm) ?: integratedKm
        r = r.copy(
            endMs = lastActiveAt,
            distanceKm = distance,
            avgMovingSpeed = if (r.movingMs > 0) distance / (r.movingMs / 3_600_000.0) else 0.0,
        )
        ride = r
        sink.update(r)
        if (f != null && f.startSettled && !settledReported) {
            settledReported = true
            sink.fuelStartSettled(r.id)
        }

        if (fresh && lastSampleAt.let { it == null || now - it >= SAMPLE_EVERY_MS }) {
            lastSampleAt = now
            sink.sample(
                SampleRow(
                    rideId = r.id, tMs = now,
                    speed = main?.speedKmh, rpm = main?.engineRpm, gear = s.gear,
                    throttle = main?.throttlePct, fuelPct = main?.fuelRaw, odoKm = main?.odometerKm,
                    rideMode = s.status?.rideMode, leanRaw = lean, emsVolts = s.ems?.batteryVolts,
                    ignition = main?.ignitionOn, fuelTotal = f?.counts,
                ),
            )
        }

        val off = disconnectedAt
        val reason = when {
            off != null && now - off > END_AFTER_MS -> END_DISCONNECTED
            connected && now - quietSince >= END_AFTER_MS -> END_IDLE
            else -> null
        }
        when {
            reason != null -> close(reason)
            now - lastFlushAt >= FLUSH_EVERY_MS -> {
                sink.flush()
                lastFlushAt = now
            }
        }
    }

    /**
     * Records a raw frame if raw capture is enabled and a ride is open, or the frame belongs to a
     * connected session ([sessionStartMs] set; outside a ride it is stored with no ride id). The
     * whole session is kept until the bike disconnects: a 60 s window lost the end of the
     * key-on test.
     * [evidence] = inside a settings-write evidence window: always recorded, even with raw capture
     * off (the user asked for the 15 s after every stored write; text frames are already redacted).
     */
    fun onFrame(tMs: Long, dir: String, hex: String, sessionStartMs: Long? = null, evidence: Boolean = false) {
        if (!keepRawFrames && !evidence) return
        val id = ride?.id
        val inConnectionWindow = sessionStartMs != null && tMs >= sessionStartMs
        if (id != null || inConnectionWindow || evidence) sink.frame(FrameRow(id, tMs, dir, hex))
    }

    /** Closes the open ride, if any (e.g. the user stopped the bike link). */
    fun finish(reason: String) {
        if (ride != null) close(reason)
    }

    private fun close(reason: String) {
        val r = checkNotNull(ride).copy(endReason = reason, endMs = lastActiveAt)
        sink.update(r)
        sink.flush()
        if (!settledReported) sink.fuelStartSettled(r.id)
        settledReported = true
        fuel = null
        ride = null
        lastFreshAt = null
        lastSampleAt = null
    }
}
