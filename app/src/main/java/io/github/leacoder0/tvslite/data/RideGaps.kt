package io.github.leacoder0.tvslite.data

import kotlin.math.roundToLong

/**
 * Unrecorded riding between rides. Pure.
 *
 * Every ride the phone saw starts at the odometer reading the previous one ended at. A ride
 * without the phone shows as a jump: the next ride's start odometer is past the previous end.
 */
object RideGaps {
    /** The odometer resolution: anything smaller is rounding, not riding. */
    const val MIN_KM = 0.1

    /** Unrecorded [km] between ride [afterRideId] (ended [fromMs]) and ride [beforeRideId] (started [toMs]). */
    data class Gap(val afterRideId: Long, val beforeRideId: Long, val fromMs: Long, val toMs: Long, val km: Double)

    /** Gaps between consecutive rides (by start time) that both have odometer readings. */
    fun find(rides: List<RideAggregate>): List<Gap> {
        val sorted = rides.filter { it.startOdoKm != null && it.endOdoKm != null }.sortedBy { it.startMs }
        return sorted.zipWithNext().mapNotNull { (a, b) ->
            val tenths = ((b.startOdoKm!! - a.endOdoKm!!) * 10).roundToLong()
            if (tenths >= (MIN_KM * 10).roundToLong()) Gap(a.id, b.id, a.endMs, b.startMs, tenths / 10.0) else null
        }
    }
}
