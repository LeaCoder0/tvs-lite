package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.ApacheCodec

/**
 * Sums the per-frame increases of the EMS injection counter 0x18[16..17] (u16). Pure.
 * The live recorder and the backfill both
 * use this class, so there is one implementation:
 * - `v >= prev`: add `v - prev`;
 * - `prev > 60000 && v < 5000`: the u16 wrapped, add `v + 65536 - prev`;
 * - otherwise the counter reset at key-off, add `v` (counted from 0).
 * Hypothesis: 1 count = 1 µL; see [Mileage] for the calibration.
 */
class FuelCounter {
    companion object {
        const val WRAP_FROM = 60_000
        const val WRAP_TO = 5_000
        const val U16 = 65_536
    }

    var counts = 0L
        private set
    var wraps = 0
        private set
    var resets = 0
        private set
    private var prev: Int? = null

    fun add(v: Int) {
        val p = prev
        if (p != null) {
            when {
                v >= p -> counts += v - p
                p > WRAP_FROM && v < WRAP_TO -> { counts += v + U16 - p; wraps++ }
                else -> { counts += v; resets++ }
            }
        }
        prev = v
    }
}

/**
 * Per-ride fuel accounting, fed in time order from either live telemetry (recorder) or stored raw
 * frames (backfill). Pure.
 * - [counts]: [FuelCounter] over the 0x18 counter values.
 * - [fuelKm]: odometer distance over the same readings (first to last reading > 0), the distance
 *   the mileage divides; null with fewer than two readings (no usable data).
 * - [fuelStart] / [fuelEnd]: median 0x10[6] fuel reading of the first / last [WINDOW_MS], so the
 *   ±1–2 flicker near empty can't fake a refuel. Readings are taken with odometer readings > 0.
 */
class FuelTrack {
    companion object {
        const val WINDOW_MS = 10_000L

        /** Lower median, so an even split between two values picks the lower one. */
        fun median(values: List<Int>): Int? = values.sorted().let { if (it.isEmpty()) null else it[(it.size - 1) / 2] }

        /** Replays one ride's stored RX wire frames (in t_ms order) with [mask]. */
        fun fromWireFrames(frames: List<Pair<Long, ByteArray>>, mask: Int): FuelTrack =
            FuelTrack().apply { frames.forEach { (t, wire) -> onPlainFrame(t, ApacheCodec.xor(wire, mask)) } }

        /**
         * Schema v5 backfill: [counts] after every frame at or before each of [sampleTimes]
         * (ascending), as the recorder would have written them into sample.fuel_total.
         */
        fun countsAt(frames: List<Pair<Long, ByteArray>>, mask: Int, sampleTimes: List<Long>): List<Long> {
            val t = FuelTrack()
            var i = 0
            return sampleTimes.map { at ->
                while (i < frames.size && frames[i].first <= at) {
                    t.onPlainFrame(frames[i].first, ApacheCodec.xor(frames[i].second, mask))
                    i++
                }
                t.counts
            }
        }

        /**
         * Continues a ride found open in the DB: its counts, distance and start reading are kept;
         * the counter's previous value is unknown, so the first new value only sets the baseline.
         */
        fun resumed(counts: Long, fuelKm: Double?, endOdoKm: Double?, fuelStart: Int?): FuelTrack = FuelTrack().apply {
            baseCounts = counts
            if (fuelKm != null && endOdoKm != null) {
                lastOdo = Math.round(endOdoKm * 10)
                firstOdo = lastOdo!! - Math.round(fuelKm * 10)
                odoReadings = 2
            }
            resumedStart = fuelStart
            startDone = true
        }
    }

    private val counter = FuelCounter()
    private var baseCounts = 0L
    private var firstOdo: Long? = null
    private var lastOdo: Long? = null
    private var odoReadings = 0
    private var firstReadingAt: Long? = null
    private var resumedStart: Int? = null
    private var startDone = false
    private val startWindow = ArrayList<Int>()
    private val endWindow = ArrayDeque<Pair<Long, Int>>()

    val counts: Long get() = baseCounts + counter.counts
    val wraps: Int get() = counter.wraps
    val resets: Int get() = counter.resets
    val fuelKm: Double? get() {
        val a = firstOdo ?: return null
        val b = lastOdo ?: return null
        return if (odoReadings >= 2) (b - a) / 10.0 else null
    }
    val fuelStart: Int? get() = if (resumedStart != null) resumedStart else median(startWindow)
    val fuelEnd: Int? get() = median(endWindow.map { it.second })

    /** True once a reading [WINDOW_MS] after the first was seen (or the ride was resumed): [fuelStart] is final. */
    val startSettled: Boolean get() = startDone

    fun onCounter(v: Int) = counter.add(v)

    /** A 0x10 odometer reading in raw tenths of a km; ≤ 0 (cluster not ready) is ignored with its fuel byte. */
    fun onMain(tMs: Long, odoTenths: Long, fuelReading: Int) {
        if (odoTenths <= 0) return
        if (firstOdo == null) firstOdo = odoTenths
        lastOdo = odoTenths
        odoReadings++
        val first = firstReadingAt ?: tMs.also { firstReadingAt = it }
        if (tMs - first <= WINDOW_MS) { if (!startDone) startWindow += fuelReading } else startDone = true
        endWindow.addLast(tMs to fuelReading)
        while (endWindow.first().first < tMs - WINDOW_MS) endWindow.removeFirst()
    }

    /** A plaintext (XOR-ed back) frame: 20 bytes starting 0x5A. */
    fun onPlainFrame(tMs: Long, f: ByteArray) {
        if (f.size != ApacheCodec.FRAME_LEN || f.u8(0) != ApacheCodec.START_VEHICLE) return
        when (f.u8(1)) {
            ApacheCodec.ID_MAIN -> onMain(tMs, ((f.u8(3) shl 16) or (f.u8(4) shl 8) or f.u8(5)).toLong(), f.u8(6))
            ApacheCodec.ID_EMS -> onCounter((f.u8(16) shl 8) or f.u8(17))
        }
    }

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
}
