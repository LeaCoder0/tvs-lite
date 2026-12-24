package io.github.leacoder0.tvslite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideGapsTest {
    private fun ride(id: Long, startMs: Long, from: Double?, to: Double?, counts: Long = 100_000, km: Double = 1.0) =
        RideAggregate(id = id, startMs = startMs, endMs = startMs + 50, startOdoKm = from, endOdoKm = to, fuelCounts = counts, fuelKm = km, endReason = "idle")

    /** Ride 1 ended at 10043.0, ride 2 started at 10043.7; the rest chain exactly. */
    @Test fun findsTheOdometerJumpOnly() {
        val rides = listOf(
            ride(3, 300, 10045.3, 10046.1),
            ride(1, 100, 10041.1, 10043.0),
            ride(2, 200, 10043.7, 10045.3),
            ride(4, 400, 10046.1, 10051.9),
        )
        val g = RideGaps.find(rides).single()
        assertEquals(1L, g.afterRideId)
        assertEquals(2L, g.beforeRideId)
        assertEquals(0.7, g.km, 1e-12)
        assertEquals(150L, g.fromMs)
        assertEquals(200L, g.toMs)
    }

    @Test fun ridesWithoutOdometerAreSkippedAndRoundingIsNotAGap() {
        val rides = listOf(ride(1, 100, 100.0, 100.04), ride(2, 200, null, null), ride(3, 300, 100.09, 101.0))
        assertEquals(emptyList<RideGaps.Gap>(), RideGaps.find(rides))
    }

    private fun refuel(atMs: Long, litres: Double) =
        RefuelRow(atMs = atMs, rideIdAfter = null, fuelBefore = null, fuelAfter = null, litres = litres, fullTank = true, skipped = false)

    /**
     * - gapInside: 5 km ridden without the phone between rides 1 and 2.
     * - gapAtB: unrecorded riding just before fill B (the ride after it starts at B), so its fuel is in B's litres.
     * - gapBefore: a gap well before fill A doesn't matter (ride 0 -> ride 9 jumps 3 km, then all chain).
     * - gapAtA: touching fill A (the ride after A starts at A) is an unknown side of the fill, so rejected.
     */
    @Test fun calibrationSkipsAPairWithUnrecordedRiding() {
        val refuels = listOf(refuel(100, 5.0), refuel(400, 2.0))
        val chained = listOf(ride(1, 100, 10.0, 20.0), ride(2, 200, 20.0, 30.0), ride(3, 400, 30.0, 31.0))
        assertTrue(Mileage.calibrate(chained, refuels).calibrated)
        val gapInside = listOf(ride(1, 100, 10.0, 20.0), ride(2, 200, 25.0, 30.0), ride(3, 400, 30.0, 31.0))
        assertFalse(Mileage.calibrate(gapInside, refuels).calibrated)
        val gapAtB = listOf(ride(1, 100, 10.0, 20.0), ride(2, 200, 20.0, 30.0), ride(3, 400, 33.0, 34.0))
        assertFalse(Mileage.calibrate(gapAtB, refuels).calibrated)
        val gapBefore = listOf(ride(0, 10, 0.0, 5.0), ride(9, 50, 8.0, 10.0)) + chained
        assertTrue(Mileage.calibrate(gapBefore, refuels).calibrated)
        val gapAtA = listOf(ride(0, 10, 0.0, 5.0)) + chained
        assertFalse(Mileage.calibrate(gapAtA, refuels).calibrated)
    }
}
