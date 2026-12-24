package io.github.leacoder0.tvslite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelCounterTest {
    private fun count(vararg v: Int) = FuelCounter().apply { v.forEach(::add) }

    @Test fun sumsIncrements() {
        val c = count(100, 100, 250, 1_000)
        assertEquals(900L, c.counts)
        assertEquals(0, c.wraps)
        assertEquals(0, c.resets)
    }

    @Test fun firstValueIsOnlyTheBaseline() {
        assertEquals(0L, count(42_000).counts)
    }

    @Test fun u16WrapAddsAcrossTheTop() {
        val c = count(65_000, 65_530, 200)
        assertEquals(530L + (200 + 65_536 - 65_530), c.counts)
        assertEquals(1, c.wraps)
        assertEquals(0, c.resets)
    }

    @Test fun keyOffResetCountsTheNewValueFromZero() {
        val c = count(30_000, 31_000, 400, 900)
        assertEquals(1_000L + 400 + 500, c.counts)
        assertEquals(1, c.resets)
    }

    /** prev 60000 is not > 60000; and prev > 60000 with v >= 5000 is a reset too. */
    @Test fun dropNotNearTheTopIsAResetNotAWrap() {
        assertEquals(1L, count(60_000, 1).counts)
        assertEquals(1, count(60_000, 1).resets)
        assertEquals(5_000L, count(61_000, 5_000).counts)
        assertEquals(1, count(61_000, 5_000).resets)
    }

    /** Steps: +1000, wrap +1536, +2000, reset +10, +10, +65510, +5. */
    @Test fun mixedSequence() {
        val c = count(64_000, 65_000, 1_000, 3_000, 10, 20, 65_535 - 5, 65_535)
        assertEquals(1_000L + 1_536 + 2_000 + 10 + 10 + 65_510 + 5, c.counts)
        assertEquals(1, c.wraps)
        assertEquals(1, c.resets)
    }

    /** The recorded fixture rides reproduce the reference per-ride output exactly. */
    @Test fun fixtureRidesMatchTheReference() {
        assertEquals(6, FuelFixture.rides.size)
        for (r in FuelFixture.rides) {
            val t = FuelTrack()
            r.odo.forEachIndexed { i, o -> t.onMain(i * 1_000L, o, 3) }
            r.counter.forEach(t::onCounter)
            val exp = FuelFixture.expected.getValue(r.id)
            val km = checkNotNull(t.fuelKm)
            val ride = RideAggregate(startMs = 0, endMs = 0, fuelCounts = t.counts, fuelKm = km)
            assertEquals("ride ${r.id} km", exp.km, FuelFixture.py1(km))
            assertEquals("ride ${r.id} mL", exp.fuelMl, FuelFixture.py1(t.counts / 1000.0))
            assertEquals("ride ${r.id} km/L", exp.kmpl, FuelFixture.py1(Mileage.kmpl(ride, 1.0)!!))
        }
        assertEquals(
            listOf("38.0", "50.3", "45.0", "43.9", "44.0"),
            FuelFixture.rides.take(5).map { FuelFixture.expected.getValue(it.id).kmpl },
        )
    }

    /** First 10 s: 3 for 2 s then 2; a late flicker to 2 among 1s at the end. */
    @Test fun startAndEndReadingsAreWindowMedians() {
        val t = FuelTrack()
        var ms = 0L
        repeat(8) { t.onMain(ms, 100_411, 3); ms += 250 }
        repeat(32) { t.onMain(ms, 100_411, 2); ms += 250 }
        assertFalse(t.startSettled)
        repeat(400) { t.onMain(ms, 100_412, 1); ms += 250 }
        listOf(2, 1, 2, 1).forEach { t.onMain(ms, 100_420, it); ms += 250 }
        repeat(36) { t.onMain(ms, 100_430, 1); ms += 250 }
        assertTrue(t.startSettled)
        assertEquals(2, t.fuelStart)
        assertEquals(1, t.fuelEnd)
        assertEquals(1.9, t.fuelKm!!, 1e-9)
    }

    @Test fun zeroOdometerFramesAreIgnoredAndOneReadingIsNoDistance() {
        val t = FuelTrack()
        t.onMain(0, 0, 9)
        assertNull(t.fuelStart)
        t.onMain(1_000, 100_500, 3)
        assertNull(t.fuelKm)
        assertEquals(3, t.fuelStart)
    }

    @Test fun medianPicksTheLowerMiddle() {
        assertEquals(1, FuelTrack.median(listOf(3, 1)))
        assertEquals(2, FuelTrack.median(listOf(3, 2, 1)))
        assertNull(FuelTrack.median(emptyList()))
    }

    /** The first counter after resuming has an unknown previous value, so it is a baseline only. */
    @Test fun resumedTrackKeepsCountsDistanceAndStart() {
        val t = FuelTrack.resumed(counts = 5_000, fuelKm = 1.2, endOdoKm = 10043.0, fuelStart = 3)
        t.onCounter(20_000)
        t.onCounter(20_500)
        t.onMain(0, 100_435, 1)
        assertEquals(5_500L, t.counts)
        assertEquals(1.7, t.fuelKm!!, 1e-9)
        assertEquals(3, t.fuelStart)
        assertEquals(1, t.fuelEnd)
    }
}
