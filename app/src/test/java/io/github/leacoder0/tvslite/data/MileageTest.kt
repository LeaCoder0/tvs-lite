package io.github.leacoder0.tvslite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MileageTest {
    private fun ride(startMs: Long, counts: Long?, km: Double?) =
        RideAggregate(startMs = startMs, endMs = startMs + 1, fuelCounts = counts, fuelKm = km, endReason = "idle")

    private fun refuel(atMs: Long, litres: Double?, full: Boolean?, skipped: Boolean = false, before: Int? = null, after: Int? = null) =
        RefuelRow(atMs = atMs, rideIdAfter = null, fuelBefore = before, fuelAfter = after, litres = litres, fullTank = full, skipped = skipped)

    @Test fun noPairIsEstimatedAtOneMicrolitrePerCount() {
        val c = Mileage.calibrate(listOf(ride(10, 100_000, 4.0)), listOf(refuel(0, 2.0, true)))
        assertFalse(c.calibrated)
        assertEquals(1.0, c.ulPerCount, 0.0)
        assertEquals(0, c.pairs)
    }

    /** 2.4 L refilled after rides that counted 2,000,000 -> 1.2 µL per count. */
    @Test fun fullToFullPairCalibrates() {
        val rides = listOf(ride(100, 1_500_000, 60.0), ride(200, 500_000, 20.0), ride(400, 9_999, 1.0))
        val refuels = listOf(refuel(50, 5.0, true), refuel(300, 2.4, true))
        val c = Mileage.calibrate(rides, refuels)
        assertTrue(c.calibrated)
        assertEquals(1, c.pairs)
        assertEquals(1.2, c.ulPerCount, 1e-12)
        assertEquals(80.0 / 2.4, Mileage.total(rides.take(2), c.ulPerCount).kmpl!!, 1e-9)
    }

    /** Pair 1: 1.0 µL/count over 30 km; pair 2: 2.0 over 10 km -> (30 + 20) / 40. */
    @Test fun severalPairsUseTheDistanceWeightedMean() {
        val rides = listOf(ride(100, 1_000_000, 30.0), ride(300, 1_000_000, 10.0))
        val refuels = listOf(refuel(0, 3.0, true), refuel(200, 1.0, true), refuel(400, 2.0, true))
        val c = Mileage.calibrate(rides, refuels)
        assertEquals(2, c.pairs)
        assertEquals(1.25, c.ulPerCount, 1e-12)
    }

    /** Covers a not-full refuel, one skipped in between, an unanswered one, a ride without counter data, and no rides. */
    @Test fun brokenChainsDoNotCalibrate() {
        val rides = listOf(ride(100, 1_000_000, 30.0), ride(300, 1_000_000, 10.0))
        assertFalse(Mileage.calibrate(rides, listOf(refuel(0, 3.0, false), refuel(200, 1.0, true))).calibrated)
        assertFalse(Mileage.calibrate(rides, listOf(refuel(0, 3.0, true), refuel(150, null, null, skipped = true), refuel(400, 2.0, true))).calibrated)
        assertFalse(Mileage.calibrate(rides, listOf(refuel(0, 3.0, true), refuel(200, null, true))).calibrated)
        assertFalse(Mileage.calibrate(listOf(ride(100, null, 3.0)), listOf(refuel(0, 3.0, true), refuel(200, 1.0, true))).calibrated)
        assertFalse(Mileage.calibrate(emptyList(), listOf(refuel(0, 3.0, true), refuel(200, 1.0, true))).calibrated)
    }

    @Test fun kmplNeedsCountsAndDistance() {
        assertEquals(40.0, Mileage.kmpl(ride(0, 50_000, 2.0), 1.0)!!, 1e-12)
        assertNull(Mileage.kmpl(ride(0, 0, 2.0), 1.0))
        assertNull(Mileage.kmpl(ride(0, null, 2.0), 1.0))
        assertNull(Mileage.kmpl(ride(0, 50_000, null), 1.0))
        val t = Mileage.total(listOf(ride(0, 50_000, 2.0), ride(1, 0, 9.0), ride(2, 150_000, 4.0)), 1.0)
        assertEquals(2, t.rides)
        assertEquals(6.0 / 0.2, t.kmpl!!, 1e-9)
    }

    @Test fun litresFieldIsLimitedToPointOneToTwenty() {
        assertEquals(2.0, Mileage.parseLitres(" 2 ")!!, 0.0)
        assertEquals(0.1, Mileage.parseLitres("0.1")!!, 0.0)
        assertEquals(20.0, Mileage.parseLitres("20")!!, 0.0)
        assertEquals(1.5, Mileage.parseLitres("1,5")!!, 0.0)
        listOf("", "0", "0.09", "20.1", "-2", "abc", "NaN", "Infinity").forEach { assertNull(it, Mileage.parseLitres(it)) }
    }

    @Test fun readingCrossCheck() {
        assertEquals(1.0, Mileage.litresPerReadingUnit(refuel(0, 2.0, false, before = 1, after = 3))!!, 0.0)
        assertNull(Mileage.litresPerReadingUnit(refuel(0, 2.0, false, before = 3, after = 3)))
        assertNull(Mileage.litresPerReadingUnit(refuel(0, null, false, before = 1, after = 3)))
        assertEquals(43.7 * 3, Mileage.rangeKm(43.7, 3, 1.0), 1e-9)
    }
}
