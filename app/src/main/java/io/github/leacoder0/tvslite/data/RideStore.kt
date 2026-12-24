package io.github.leacoder0.tvslite.data

import app.cash.sqldelight.db.SqlDriver
import io.github.leacoder0.tvslite.ble.ApacheCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * DB access for rides: buffered recorder writes ([RideSink]), reads, retention, recovery and CSV.
 * No Android imports; JVM tests use an in-memory JdbcSqliteDriver.
 *
 * The [RideSink] methods buffer in memory and must be called from one thread (the recorder's);
 * [flush] writes the buffer in a single transaction.
 */
class RideStore(driver: SqlDriver) : RideSink {
    companion object {
        const val RETENTION_MS = 365L * 24 * 60 * 60 * 1000

        val SAMPLES_CSV_HEADER = listOf(
            "time", "t_ms", "speed_kmh", "rpm", "gear", "throttle_pct", "fuel_pct", "odo_km",
            "ride_mode", "lean_raw", "ems_volts", "ignition", "fuel_total",
        )
        val RIDES_CSV_HEADER = listOf(
            "id", "start", "end", "duration_s", "distance_km", "moving_s", "avg_moving_kmh",
            "max_speed_kmh", "max_rpm", "fuel_start_pct", "fuel_end_pct", "start_odo_km", "end_odo_km",
            "max_lean_raw", "urban_s", "sport_s", "rain_s", "other_s", "end_reason",
        )

        fun create(driver: SqlDriver): RideStore {
            TvsLiteDb.Schema.create(driver)
            return RideStore(driver)
        }
    }

    private val db = TvsLiteDb(driver)
    private val q = db.ridesQueries
    private val refuelQ = db.refuelQueries

    private val pendingRides = LinkedHashMap<Long, RideAggregate>()
    private val pendingSamples = ArrayList<SampleRow>()
    private val pendingFrames = ArrayList<FrameRow>()

    /** Bumped whenever the schema v5 backfill fills in sample.fuel_total of closed rides. */
    @Volatile var sampleFuelVersion = 0L
        private set

    private val _changes = MutableStateFlow(0L)
    /** Bumped after every committed write; UIs re-query on change. */
    val changes: StateFlow<Long> = _changes.asStateFlow()
    private fun changed() { _changes.value = _changes.value + 1 }

    override fun open(ride: RideAggregate): Long {
        val id = q.transactionWithResult {
            with(ride) {
                q.insertRide(
                    startMs, endMs, startOdoKm, endOdoKm, distanceKm, movingMs.s, maxSpeed.toLong(),
                    avgMovingSpeed, maxRpm.toLong(), fuelStartPct?.toLong(), fuelEndPct?.toLong(),
                    maxLeanRaw?.toLong(), urbanMs.s, sportMs.s, rainMs.s, otherMs.s, endReason, fuelCounts, fuelKm,
                )
            }
            checkNotNull(q.lastInsertId().executeAsOne().MAX)
        }
        changed()
        return id
    }

    override fun update(ride: RideAggregate) { pendingRides[ride.id] = ride }
    override fun sample(row: SampleRow) { pendingSamples += row }
    override fun frame(row: FrameRow) { pendingFrames += row }

    override fun flush() {
        if (pendingRides.isEmpty() && pendingSamples.isEmpty() && pendingFrames.isEmpty()) return
        q.transaction {
            pendingSamples.forEach { r ->
                q.insertSample(
                    r.rideId, r.tMs, r.speed?.toLong(), r.rpm?.toLong(), r.gear?.toLong(), r.throttle?.toLong(),
                    r.fuelPct?.toLong(), r.odoKm, r.rideMode?.toLong(), r.leanRaw?.toLong(), r.emsVolts,
                    r.ignition?.let { if (it) 1L else 0L }, r.fuelTotal,
                )
            }
            pendingFrames.forEach { q.insertFrame(it.rideId, it.tMs, it.dir, it.hex) }
            pendingRides.values.forEach { r ->
                q.updateRide(
                    r.endMs, r.startOdoKm, r.endOdoKm, r.distanceKm, r.movingMs.s, r.maxSpeed.toLong(),
                    r.avgMovingSpeed, r.maxRpm.toLong(), r.fuelStartPct?.toLong(), r.fuelEndPct?.toLong(),
                    r.maxLeanRaw?.toLong(), r.urbanMs.s, r.sportMs.s, r.rainMs.s, r.otherMs.s, r.endReason,
                    r.fuelCounts, r.fuelKm, r.id,
                )
            }
        }
        pendingSamples.clear()
        pendingFrames.clear()
        pendingRides.clear()
        changed()
    }

    /** Writes the settled start reading, then checks for a refuel before this (possibly open) ride. */
    override fun fuelStartSettled(rideId: Long) {
        flush()
        detectRefuels(settledOpenRideId = rideId)
    }

    /**
     * Startup backfill (idempotent): every closed ride with NULL fuel_counts is recomputed from its
     * stored RX raw frames with the recorder's [FuelTrack] rules, and its fuel readings become the
     * window medians. The XOR mask is detected from the frames' checksums, else [fallbackMask];
     * with neither, the ride stays NULL for a later run. A ride without RX frames (raw capture off,
     * or swept after a year) gets 0 counts and no distance: no mileage. Then refuels are detected
     * across the history. Returns the number of rides updated.
     */
    fun backfillFuel(fallbackMask: Int? = null): Int {
        var updated = 0
        for (id in q.selectRidesWithoutFuel().executeAsList()) {
            val frames = rxFrames(id)
            if (frames.isEmpty()) {
                q.setRideFuel(0, null, null, null, id)
            } else {
                val mask = ApacheCodec.detectMask(frames.map { it.second }) ?: fallbackMask ?: continue
                val t = FuelTrack.fromWireFrames(frames, mask)
                q.setRideFuel(t.counts, t.fuelKm, t.fuelStart?.toLong(), t.fuelEnd?.toLong(), id)
            }
            updated++
        }
        val detected = detectRefuels()
        if (updated > 0 && detected == 0) changed()
        return updated
    }

    /**
     * Startup backfill for schema v5 (idempotent): every closed ride with samples lacking
     * fuel_total gets the counts its stored RX frames give at each sample time ([FuelTrack.countsAt]).
     * A ride without frames, or whose mask is unknown, stays NULL (no per-second fuel; the
     * analysis skips it). Returns the number of rides updated.
     */
    fun backfillSampleFuel(fallbackMask: Int? = null): Int {
        var updated = 0
        for (id in q.selectRidesWithoutSampleFuel().executeAsList()) {
            val frames = rxFrames(id).takeIf { it.isNotEmpty() } ?: continue
            val mask = ApacheCodec.detectMask(frames.map { it.second }) ?: fallbackMask ?: continue
            val times = q.selectSampleTimes(id).executeAsList()
            val totals = FuelTrack.countsAt(frames, mask, times)
            q.transaction { times.forEachIndexed { i, t -> q.setSampleFuel(totals[i], id, t) } }
            updated++
        }
        if (updated > 0) {
            sampleFuelVersion++
            changed()
        }
        return updated
    }

    private fun rxFrames(rideId: Long): List<Pair<Long, ByteArray>> =
        q.selectRideRxFrames(rideId).executeAsList().mapNotNull { row -> parseHex(row.hex)?.let { row.t_ms to it } }

    /**
     * Records refuels [RefuelDetector] finds between closed rides (plus [settledOpenRideId], the
     * open ride whose start reading just settled). Idempotent. Returns the number added.
     */
    fun detectRefuels(settledOpenRideId: Long? = null): Int {
        val rides = rides().filter { !it.isOpen || it.id == settledOpenRideId }
            .map { RefuelDetector.RideFuel(it.id, it.startMs, it.fuelStartPct, it.fuelEndPct) }
        val found = RefuelDetector.detect(rides, refuels().map { it.atMs })
        if (found.isEmpty()) return 0
        refuelQ.transaction {
            found.forEach { refuelQ.insertRefuel(it.atMs, it.rideIdAfter, it.fuelBefore.toLong(), it.fuelAfter.toLong(), null, null) }
        }
        changed()
        return found.size
    }

    fun refuels(): List<RefuelRow> = refuelQ.selectRefuels().executeAsList().map {
        RefuelRow(
            id = it.id, atMs = it.detected_ms, rideIdAfter = it.ride_id_after, fuelBefore = it.fuel_before?.toInt(),
            fuelAfter = it.fuel_after?.toInt(), litres = it.litres, fullTank = it.full_tank?.let { v -> v != 0L },
            skipped = it.skipped != 0L,
        )
    }

    /** The user's answer to a refuel prompt; [litres] must be within [Mileage.MIN_LITRES]..[Mileage.MAX_LITRES]. */
    fun answerRefuel(id: Long, litres: Double, fullTank: Boolean) {
        require(litres in Mileage.MIN_LITRES..Mileage.MAX_LITRES) { "litres out of range: $litres" }
        refuelQ.answerRefuel(litres, if (fullTank) 1L else 0L, id)
        changed()
    }

    fun skipRefuel(id: Long) {
        refuelQ.skipRefuel(id)
        changed()
    }

    /** A refuel logged by hand (a missed detection), at [atMs]; readings are null when unknown. */
    fun logRefuel(atMs: Long, litres: Double, fullTank: Boolean, fuelBefore: Int?, fuelAfter: Int?) {
        require(litres in Mileage.MIN_LITRES..Mileage.MAX_LITRES) { "litres out of range: $litres" }
        refuelQ.insertRefuel(atMs, null, fuelBefore?.toLong(), fuelAfter?.toLong(), litres, if (fullTank) 1L else 0L)
        changed()
    }

    private fun parseHex(hex: String): ByteArray? = runCatching {
        hex.trim().split(' ').map { it.toInt(16).toByte() }.toByteArray()
    }.getOrNull()

    fun rides(): List<RideAggregate> = q.selectRides().executeAsList().map { it.toAggregate() }
    fun ride(id: Long): RideAggregate? = q.selectRide(id).executeAsOneOrNull()?.toAggregate()
    fun samples(rideId: Long): List<SampleRow> = q.selectSamples(rideId).executeAsList().map { it.toRow() }
    fun sampleCount(): Long = q.countSamples().executeAsOne()
    fun frameCount(): Long = q.countFrames().executeAsOne()
    /** Frames captured at connection starts outside any ride. */
    fun connectionFrameCount(): Long = q.countConnectionFrames().executeAsOne()

    /** Deletes sample and raw_frame rows older than [RETENTION_MS]. Ride summaries are kept. */
    fun sweep(now: Long) {
        val cutoff = now - RETENTION_MS
        q.transaction {
            q.deleteSamplesBefore(cutoff)
            q.deleteFramesBefore(cutoff)
        }
        changed()
    }

    /**
     * Close-on-process-death recovery. Closes ("recovered") every open ride whose last sample (or
     * last activity) is more than [RideRecorder.END_AFTER_MS] old, and any open ride but the newest.
     * Returns the remaining open ride, which the recorder should resume.
     */
    fun recover(now: Long): RideAggregate? {
        val open = q.selectOpenRides().executeAsList().map { it.toAggregate() }
        var resumable: RideAggregate? = null
        q.transaction {
            open.forEachIndexed { i, r ->
                val last = maxOf(q.lastSampleAt(r.id).executeAsOne().MAX ?: 0L, r.endMs)
                if (i == 0 && now - last <= RideRecorder.END_AFTER_MS) resumable = r
                else q.closeRide(RideRecorder.END_RECOVERED, r.id)
            }
        }
        if (open.isNotEmpty()) changed()
        return resumable
    }

    fun deleteRide(id: Long) {
        q.transaction {
            q.deleteRideSamples(id)
            q.deleteRideFrames(id)
            q.deleteRide(id)
        }
        changed()
    }

    fun writeSamplesCsv(rideId: Long, out: Appendable, zone: ZoneId = ZoneId.systemDefault()) {
        out.csvLine(SAMPLES_CSV_HEADER)
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(zone)
        samples(rideId).forEach { s ->
            out.csvLine(
                listOf(
                    fmt.format(Instant.ofEpochMilli(s.tMs)), s.tMs.toString(), s.speed.str(), s.rpm.str(),
                    s.gear.str(), s.throttle.str(), s.fuelPct.str(), s.odoKm.dec(1), s.rideMode.str(),
                    s.leanRaw.str(), s.emsVolts.dec(1), s.ignition?.let { if (it) "1" else "0" }.orEmpty(),
                    s.fuelTotal?.toString().orEmpty(),
                ),
            )
        }
    }

    fun writeRidesCsv(out: Appendable, zone: ZoneId = ZoneId.systemDefault()) {
        out.csvLine(RIDES_CSV_HEADER)
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(zone)
        rides().sortedBy { it.startMs }.forEach { r ->
            out.csvLine(
                listOf(
                    r.id.toString(), fmt.format(Instant.ofEpochMilli(r.startMs)), fmt.format(Instant.ofEpochMilli(r.endMs)),
                    (r.durationMs / 1000).toString(), r.distanceKm.dec(2), r.movingMs.s.toString(),
                    r.avgMovingSpeed.dec(1), r.maxSpeed.toString(), r.maxRpm.toString(), r.fuelStartPct.str(),
                    r.fuelEndPct.str(), r.startOdoKm.dec(1), r.endOdoKm.dec(1), r.maxLeanRaw.str(),
                    r.urbanMs.s.toString(), r.sportMs.s.toString(), r.rainMs.s.toString(), r.otherMs.s.toString(),
                    r.endReason.orEmpty(),
                ),
            )
        }
    }

    private fun Appendable.csvLine(fields: List<String>) {
        fields.joinTo(this, ",") { f -> if (f.any { it == ',' || it == '"' || it == '\n' }) "\"${f.replace("\"", "\"\"")}\"" else f }
        append('\n')
    }

    private fun Int?.str() = this?.toString().orEmpty()
    private fun Double?.dec(places: Int) = this?.let { String.format(Locale.ROOT, "%.${places}f", it) }.orEmpty()
    private val Long.s: Long get() = this / 1000

    private fun Ride.toAggregate() = RideAggregate(
        id = id, startMs = start_ms, endMs = end_ms, startOdoKm = start_odo_km, endOdoKm = end_odo_km,
        distanceKm = distance_km, movingMs = moving_s * 1000, maxSpeed = max_speed.toInt(),
        avgMovingSpeed = avg_moving_speed, maxRpm = max_rpm.toInt(), fuelStartPct = fuel_start_pct?.toInt(),
        fuelEndPct = fuel_end_pct?.toInt(), maxLeanRaw = max_lean_raw?.toInt(), urbanMs = urban_s * 1000,
        sportMs = sport_s * 1000, rainMs = rain_s * 1000, otherMs = other_s * 1000, endReason = end_reason,
        fuelCounts = fuel_counts, fuelKm = fuel_km,
    )

    private fun Sample.toRow() = SampleRow(
        rideId = ride_id, tMs = t_ms, speed = speed?.toInt(), rpm = rpm?.toInt(), gear = gear?.toInt(),
        throttle = throttle?.toInt(), fuelPct = fuel_pct?.toInt(), odoKm = odo_km, rideMode = ride_mode?.toInt(),
        leanRaw = lean_raw?.toInt(), emsVolts = ems_volts, ignition = ignition?.let { it != 0L },
        fuelTotal = fuel_total,
    )
}
