package io.github.leacoder0.tvslite.data

/** One `refuel` row (schema v4, Refuel.sq). [litres] null and not [skipped] = still to be answered. */
data class RefuelRow(
    val id: Long = 0,
    /** Detected refuels: the start of the ride after it. Logged by hand: the time it was logged. */
    val atMs: Long,
    val rideIdAfter: Long?,
    val fuelBefore: Int?,
    val fuelAfter: Int?,
    val litres: Double?,
    val fullTank: Boolean?,
    val skipped: Boolean,
) {
    val pending: Boolean get() = litres == null && !skipped
}

/**
 * Mileage from the injection counter (FuelCounter) and the odometer, plus its calibration. Pure.
 * Distance comes from [RideAggregate.fuelKm] (the odometer over the same readings as the counts).
 */
object Mileage {
    /** Hypothesis: 1 count = 1 µL. */
    const val DEFAULT_UL_PER_COUNT = 1.0
    const val MIN_LITRES = 0.1
    const val MAX_LITRES = 20.0

    data class Calibration(
        val ulPerCount: Double,
        /** False until at least one full-tank to full-tank pair exists: mileage is "estimated". */
        val calibrated: Boolean,
        val pairs: Int,
    )

    data class Total(val km: Double, val litres: Double, val rides: Int) {
        /** Distance-weighted average. */
        val kmpl: Double? get() = if (litres > 0) km / litres else null
    }

    /** Parses the prompt's litres field; null unless a number within [MIN_LITRES]..[MAX_LITRES]. */
    fun parseLitres(text: String): Double? =
        text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in MIN_LITRES..MAX_LITRES }

    fun litres(counts: Long, ulPerCount: Double): Double = counts * ulPerCount / 1e6

    /** Null when the ride has no usable counter or odometer data. */
    fun kmpl(r: RideAggregate, ulPerCount: Double): Double? {
        val counts = r.fuelCounts ?: return null
        val km = r.fuelKm ?: return null
        return if (counts > 0) km / litres(counts, ulPerCount) else null
    }

    fun total(rides: List<RideAggregate>, ulPerCount: Double): Total {
        val usable = rides.filter { kmpl(it, ulPerCount) != null }
        return Total(usable.sumOf { it.fuelKm!! }, usable.sumOf { litres(it.fuelCounts!!, ulPerCount) }, usable.size)
    }

    /**
     * Two consecutive refuels A then B, both filled to a full tank: the fuel burnt between them is
     * B's litres, so `ulPerCount = litres_B × 1e6 ÷ Σ fuel_counts` of the rides started in [A, B).
     * Consecutive = adjacent in time among ALL refuel rows, so a skipped or unanswered refuel in
     * between breaks the chain. A pair is unusable if any ride in between lacks counter data
     * (its fuel would be missing from the sum) or no distance was covered. It is also unusable if
     * unrecorded riding ([RideGaps]) may fall between the two fills: B's litres would include fuel
     * no ride counted. A gap touching either fill counts, since it's unknown which side of the
     * fill the riding was. Several pairs: the distance-weighted mean. No pair:
     * [DEFAULT_UL_PER_COUNT], not calibrated.
     */
    fun calibrate(rides: List<RideAggregate>, refuels: List<RefuelRow>): Calibration {
        val sorted = refuels.sortedBy { it.atMs }
        val gaps = RideGaps.find(rides)
        var weighted = 0.0
        var weight = 0.0
        var pairs = 0
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            val litresB = b.litres ?: continue
            if (a.fullTank != true || b.fullTank != true) continue
            val between = rides.filter { it.startMs >= a.atMs && it.startMs < b.atMs }
            if (between.isEmpty() || between.any { (it.fuelCounts ?: 0) <= 0 || it.fuelKm == null }) continue
            if (gaps.any { it.fromMs <= b.atMs && it.toMs >= a.atMs }) continue
            val counts = between.sumOf { it.fuelCounts!! }
            val km = between.sumOf { it.fuelKm!! }
            if (km <= 0) continue
            weighted += litresB * 1e6 / counts * km
            weight += km
            pairs++
        }
        return if (pairs > 0) Calibration(weighted / weight, true, pairs) else Calibration(DEFAULT_UL_PER_COUNT, false, 0)
    }

    /**
     * Fuel-reading cross-check: litres added per unit of 0x10[6] rise for one logged refuel. ~1.0
     * everywhere would confirm the byte reads litres. Null without both readings or a rise.
     */
    fun litresPerReadingUnit(r: RefuelRow): Double? {
        val l = r.litres ?: return null
        val before = r.fuelBefore ?: return null
        val after = r.fuelAfter ?: return null
        return if (after > before) l / (after - before) else null
    }

    /**
     * Range = km/L × litres left (fuel reading × litres per reading unit).
     * NOT shown in the UI: the unit of the 0x10[6] reading is unconfirmed,
     * and a guessed range is worse than none. Wire it in once the refuel cross-check
     * ([litresPerReadingUnit]) confirms the unit.
     */
    fun rangeKm(kmpl: Double, fuelReading: Int, litresPerUnit: Double): Double = kmpl * fuelReading * litresPerUnit
}
