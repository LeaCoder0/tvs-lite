package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.SampleRow

/**
 * One step between two consecutive 1 Hz samples of a ride, described by the later sample. Pure.
 * [km] integrates the speed byte over the step (it matches the odometer within ~3% on
 * recorded rides; the odometer's 0.1 km steps are too coarse per second). The speed byte reads 0
 * at walking pace, so crawling counts as standing. [counts] = injection counts burnt during the
 * step (sample.fuel_total delta); null when either sample has no fuel data.
 */
data class Step(
    val rideId: Long,
    val tMs: Long,
    val dtMs: Long,
    val km: Double,
    val counts: Long?,
    val speed: Int,
    val rpm: Int,
    val gear: Int?,
    val mode: Int?,
    val throttle: Int?,
) {
    val moving: Boolean get() = speed > 0
    /** Engine running, standing still. */
    val idling: Boolean get() = speed == 0 && rpm > 0
}

object Steps {
    /** Longer gaps between samples (link drop-outs) are not steps. */
    const val MAX_DT_MS = 5_000L

    /** [samples] of one ride in time order. Samples without speed or rpm are skipped. */
    fun of(samples: List<SampleRow>): List<Step> = samples.zipWithNext().mapNotNull { (a, b) ->
        val dt = b.tMs - a.tMs
        val speed = b.speed ?: return@mapNotNull null
        val rpm = b.rpm ?: return@mapNotNull null
        if (dt !in 1..MAX_DT_MS || a.rideId != b.rideId) return@mapNotNull null
        val counts = if (a.fuelTotal != null && b.fuelTotal != null) (b.fuelTotal - a.fuelTotal).takeIf { it >= 0 } else null
        Step(b.rideId, b.tMs, dt, speed * dt / 3_600_000.0, counts, speed, rpm, b.gear, b.rideMode, b.throttle)
    }
}
