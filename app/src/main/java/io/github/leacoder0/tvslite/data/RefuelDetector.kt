package io.github.leacoder0.tvslite.data

/**
 * Refuel detection from the ride history. Pure.
 *
 * Fuelling always happens key-off, so a refuel shows as a ride whose start fuel
 * reading (0x10[6], median of its first 10 s) is at least [MIN_JUMP] above the previous ride's end
 * reading (median of its last 10 s). 2 units clears the ±1–2 flicker near empty; a 2 L refuel from 1
 * to 3 qualifies.
 */
object RefuelDetector {
    const val MIN_JUMP = 2

    /** The fields detection reads from a ride. */
    data class RideFuel(val id: Long, val startMs: Long, val fuelStart: Int?, val fuelEnd: Int?)

    /** A refuel to record: before [rideIdAfter], at that ride's start. */
    data class Detected(val rideIdAfter: Long, val atMs: Long, val fuelBefore: Int, val fuelAfter: Int)

    /**
     * [rides] in any order; [existingRefuelTimes] = every refuel already recorded (detected, manual,
     * answered or skipped). A jump is reported only if no refuel is recorded after the previous
     * ride's start and at or before this ride's start, so a hand-logged refuel or an earlier
     * detection is never duplicated: running this again is a no-op.
     * The previous ride is the latest earlier one with an end reading.
     */
    fun detect(rides: List<RideFuel>, existingRefuelTimes: List<Long>): List<Detected> {
        val out = ArrayList<Detected>()
        var prev: RideFuel? = null
        for (r in rides.sortedBy { it.startMs }) {
            val p = prev
            val before = p?.fuelEnd
            val after = r.fuelStart
            if (p != null && before != null && after != null && after >= before + MIN_JUMP &&
                existingRefuelTimes.none { it > p.startMs && it <= r.startMs }
            ) {
                out += Detected(r.id, r.startMs, before, after)
            }
            if (r.fuelEnd != null) prev = r
        }
        return out
    }
}

/** Which refuel the litres prompt asks about. Pure. */
object RefuelPrompt {
    /** The oldest unanswered refuel, or null while the bike moves ([speedKmh] > 0): never prompt mid-ride. */
    fun current(refuels: List<RefuelRow>, speedKmh: Int?): RefuelRow? =
        if ((speedKmh ?: 0) > 0) null else refuels.filter { it.pending }.minByOrNull { it.atMs }
}
