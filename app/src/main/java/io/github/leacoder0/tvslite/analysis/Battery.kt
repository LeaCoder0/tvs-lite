package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.SampleRow

/**
 * Charging-system health from the EMS battery voltage (0x18[11] × 0.1 V, live-confirmed 12.5 V
 * with the engine off). Pure.
 *
 * With the engine above [CHARGING_RPM] a healthy regulator holds about 13.5–14.6 V (14.4 V median
 * on the test bike). Below [LOW_V] it isn't charging properly; above [HIGH_V] it's
 * overcharging (a regulator fault, which also boils the battery). A drop of [DROP_V] from the first
 * rides to the recent ones is worth a check before it fails.
 */
object Battery {
    const val CHARGING_RPM = 3000
    const val LOW_V = 13.2
    const val HIGH_V = 15.0
    const val DROP_V = 0.4
    /** Rides averaged at each end of the history for the drift check. */
    const val DRIFT_RIDES = 3
    /** Samples above [CHARGING_RPM] a ride needs for a reading. */
    const val MIN_SAMPLES = 30

    /** One ride: median voltage while charging, and how many samples it rests on. */
    data class RideVolts(val startMs: Long, val chargingV: Double, val samples: Int)

    enum class Status { OK, LOW, HIGH, DROPPING }

    data class Health(val latestV: Double, val firstV: Double?, val status: Status, val rides: List<RideVolts>)

    fun of(samples: List<SampleRow>): RideVolts? {
        val v = samples.filter { (it.rpm ?: 0) >= CHARGING_RPM }.mapNotNull { it.emsVolts }.sorted()
        if (v.size < MIN_SAMPLES) return null
        return RideVolts(samples.first().tMs, v[v.size / 2], v.size)
    }

    fun health(rides: List<RideVolts>): Health? {
        val sorted = rides.sortedBy { it.startMs }
        if (sorted.isEmpty()) return null
        val recent = sorted.takeLast(DRIFT_RIDES).map { it.chargingV }.average()
        val first = if (sorted.size >= 2 * DRIFT_RIDES) sorted.take(DRIFT_RIDES).map { it.chargingV }.average() else null
        val status = when {
            recent < LOW_V -> Status.LOW
            recent > HIGH_V -> Status.HIGH
            first != null && first - recent >= DROP_V -> Status.DROPPING
            else -> Status.OK
        }
        return Health(recent, first, status, sorted)
    }
}
