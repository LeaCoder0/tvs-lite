package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.SampleRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelAnalysisTest {
    private fun sample(t: Long, speed: Int?, rpm: Int?, fuel: Long?, gear: Int? = 3, mode: Int? = 1, ride: Long = 1) =
        SampleRow(ride, t, speed, rpm, gear, 10, 3, null, mode, null, null, true, fuel)

    /**
     * A ride of [seconds] 1 Hz samples at [speed] km/h burning [countsPerS] µL per second.
     * Returns the samples, the fuel total continuing from [fuel0].
     */
    private fun stretch(t0: Long, seconds: Int, speed: Int, rpm: Int, countsPerS: Long, gear: Int?, mode: Int = 1, fuel0: Long = 0) =
        (0..seconds).map { i -> sample(t0 + i * 1000L, speed, rpm, fuel0 + i * countsPerS, gear, mode) }

    /** Steps 0->1 s, 1->2 s (no fuel), 2->3 s (no fuel); 3->9 s is a gap; 9->10 s has no speed. */
    @Test fun stepsIntegrateSpeedAndFuelAndSkipGaps() {
        val samples = listOf(
            sample(0, 36, 3000, 0), sample(1000, 36, 3000, 250), sample(2000, 36, 3000, null),
            sample(3000, 36, 3000, 700), sample(9000, 36, 3000, 900), sample(10_000, null, 3000, 950),
        )
        val s = Steps.of(samples)
        assertEquals(3, s.size)
        assertEquals(0.01, s[0].km, 1e-12)
        assertEquals(250L, s[0].counts)
        assertNull(s[1].counts)
        assertNull(s[2].counts)
    }

    /**
     * - 600 s in 5th at 54 km/h on 200 µL/s (9 km, 0.12 L -> 75 km/L).
     * - 600 s in 2nd at 18 km/h on 200 µL/s (3 km, 0.12 L -> 25 km/L).
     * - 120 s idling at 50 µL/s (6 mL).
     *
     * Mode includes idling: all of it is Urban here.
     */
    @Test fun bucketsRatingsAndIdle() {
        val a = stretch(0, 600, 54, 4000, 200, gear = 5)
        val b = stretch(600_000, 600, 18, 2900, 200, gear = 2, fuel0 = a.last().fuelTotal!!)
        val c = stretch(1_200_000, 120, 0, 1600, 50, gear = 0, fuel0 = b.last().fuelTotal!!)
        val steps = mapOf(1L to Steps.of(a + b.drop(1) + c.drop(1)))

        val r = FuelAnalysis.analyse(steps, ulPerCount = 1.0)

        assertEquals(1, r.rides)
        assertEquals(12.0, r.km, 1e-9)
        assertEquals(0.246, r.litres, 1e-9)
        assertEquals(12.0 / 0.246, r.kmpl!!, 1e-9)

        val gears = r.byGear.rows.associate { it.bucket.label to it }
        assertEquals(setOf("Gear 2", "Gear 5"), gears.keys)
        assertEquals(75.0, gears.getValue("Gear 5").bucket.kmpl!!, 1e-9)
        assertEquals(FuelAnalysis.Rating.GOOD, gears.getValue("Gear 5").rating)
        assertEquals(FuelAnalysis.Rating.COSTLY, gears.getValue("Gear 2").rating)
        assertEquals("Gear 5", r.byGear.best!!.label)
        assertFalse(gears.getValue("Gear 5").bucket.early)
        assertTrue("3 km is early", gears.getValue("Gear 2").bucket.early)

        val speeds = r.bySpeed.rows.associate { it.bucket.label to it.bucket }
        assertEquals(3.0, speeds.getValue("1–19 km/h").km, 1e-9)
        assertEquals(9.0, speeds.getValue("40–59 km/h").km, 1e-9)
        assertEquals("empty bands are dropped", 2, r.bySpeed.rows.size)
        assertEquals(listOf("2000–2999 rpm", "4000–4999 rpm"), r.byRpm.rows.map { it.bucket.label })

        assertEquals(120.0, r.idle.seconds, 1e-9)
        assertEquals(0.006, r.idle.litres, 1e-12)
        assertEquals(0.006 / 0.246, r.idle.shareOfFuel, 1e-12)
        assertEquals(0.18, r.idle.litresPerHour!!, 1e-9)

        assertEquals(listOf("Urban"), r.byMode.rows.map { it.bucket.label })
        assertEquals(FuelAnalysis.Rating.OK, r.byMode.rows.single().rating)
    }

    @Test fun thinBucketsHaveNoKmpl() {
        val s = stretch(0, 30, 36, 3000, 200, gear = 4)
        val r = FuelAnalysis.analyse(mapOf(1L to Steps.of(s)), 1.0)
        assertNull("30 s is under the minimum", r.byGear.rows.single().bucket.kmpl)
        assertNull(r.byGear.rows.single().rating)
        assertNull(r.byGear.best)
    }

    @Test fun calibrationScalesLitres() {
        val s = stretch(0, 600, 54, 4000, 200, gear = 5)
        assertEquals(75.0 / 1.5, FuelAnalysis.analyse(mapOf(1L to Steps.of(s)), 1.5).kmpl!!, 1e-9)
    }
}
