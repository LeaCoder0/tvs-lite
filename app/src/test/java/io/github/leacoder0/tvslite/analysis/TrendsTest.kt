package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.RefuelRow
import io.github.leacoder0.tvslite.data.RideAggregate
import io.github.leacoder0.tvslite.data.SampleRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TrendsTest {
    private val utc = ZoneOffset.UTC
    private fun at(day: Int, hour: Int): Long = ZonedDateTime.of(2026, 10, day, hour, 0, 0, 0, utc).toInstant().toEpochMilli()

    /**
     * A ride of [minutes] at [speed] km/h and 3500 rpm in [gear], burning [countsPerS] per second,
     * with [idleS] seconds of idling at the start. Ride totals match the samples.
     */
    private fun digest(id: Long, start: Long, minutes: Int, speed: Int, countsPerS: Long, gear: Int = 4, idleS: Int = 0, volts: Double = 14.4): RideDigest {
        val samples = ArrayList<SampleRow>()
        var fuel = 0L
        for (i in 0..(minutes * 60 + idleS)) {
            val idling = i < idleS
            if (i > 0) fuel += if (idling) 50 else countsPerS
            samples += SampleRow(id, start + i * 1000L, if (idling) 0 else speed, if (idling) 1600 else 3500, if (idling) 0 else gear, 10, 3, null, 1, null, volts, true, fuel)
        }
        val km = speed * minutes / 60.0
        val ride = RideAggregate(
            id = id, startMs = start, endMs = samples.last().tMs, distanceKm = km, avgMovingSpeed = speed.toDouble(),
            movingMs = minutes * 60_000L, fuelCounts = fuel, fuelKm = km, endReason = "idle",
        )
        return RideDigest.of(ride, samples)
    }

    private fun refuel(atMs: Long, litres: Double?, full: Boolean = true, skipped: Boolean = false) =
        RefuelRow(atMs = atMs, rideIdAfter = null, fuelBefore = null, fuelAfter = null, litres = litres, fullTank = full, skipped = skipped)

    /** Rides on Thu 22 Oct morning (6 km), Sat 24 evening (8 km), Mon 26 morning (next ISO week). */
    @Test fun tanksWeeksAndWhen() {
        val d1 = digest(1, at(22, 8), 10, 36, 150)
        val d2 = digest(2, at(24, 18), 10, 48, 150)
        val d3 = digest(3, at(26, 7), 10, 36, 150)
        val r = Trends.report(listOf(d3, d1, d2), listOf(refuel(at(24, 17), 8.0), refuel(at(25, 9), null, skipped = true)), 1.0, zone = utc)

        assertEquals(listOf("Before the first logged refuel", "Current tank from 2026-10-24 (8.0 L, full)"), r.tanks.map { it.label })
        assertEquals(listOf(1, 2), r.tanks.map { it.rides })
        assertEquals(6.0 / 0.09, r.tanks[0].kmpl!!, 1e-9)
        assertEquals(listOf("Week of 2026-10-19", "Week of 2026-10-26"), r.weeks.map { it.label })
        assertEquals(listOf(2, 1), r.weeks.map { it.rides })
        assertEquals(100, r.weeks[0].score)

        assertEquals(listOf("Weekdays", "Weekends"), r.byDay.rows.map { it.bucket.label })
        assertEquals(8.0, r.byDay.rows[1].bucket.km, 1e-9)
        assertEquals(listOf("Morning (5–11)", "Evening (16–21)"), r.byTime.rows.map { it.bucket.label })
        assertEquals(Trends.TimeOfDay.NIGHT, Trends.TimeOfDay.of(23))
        assertEquals(Trends.TimeOfDay.NIGHT, Trends.TimeOfDay.of(3))
        assertEquals(Trends.TimeOfDay.EVENING, Trends.TimeOfDay.of(16))
    }

    /**
     * The bad ride is slow, in 2nd, with 4 minutes of idling; the 1 km one is too short to rank.
     * Reasons give only differences that explain the result: "x (usual y)" is lower-is-better for
     * idling and 1st–2nd, so a best ride's x is below y and a worst ride's above.
     */
    @Test fun bestAndWorstRidesWithReasons() {
        val good = digest(1, at(20, 8), 15, 50, 120, gear = 5)
        val ok1 = digest(2, at(21, 8), 15, 36, 150)
        val ok2 = digest(3, at(22, 8), 15, 36, 150)
        val bad = digest(4, at(23, 8), 15, 15, 150, gear = 2, idleS = 240)
        val short = digest(5, at(24, 8), 2, 30, 40)
        val r = Trends.report(listOf(good, ok1, ok2, bad, short), emptyList(), 1.0, zone = utc)

        assertEquals(listOf(1L, 2L), r.best.map { it.digest.ride.id })
        assertEquals(listOf(4L, 3L), r.worst.map { it.digest.ride.id })
        val why = r.worst.first().reasons
        assertTrue(why.toString(), why.any { it.startsWith("idled") })
        assertTrue(why.toString(), why.any { it.contains("in 1st–2nd") })
        assertTrue(why.toString(), why.any { it.startsWith("average speed 15") })
        assertTrue(r.best.first().reasons.toString(), r.best.first().reasons.any { it.startsWith("average speed 50") })
        fun nums(reason: String) = Regex("""(\d+)%.*usual (\d+)%""").find(reason)?.destructured?.let { (x, y) -> x.toInt() to y.toInt() }
        for (reason in r.best.flatMap { it.reasons }) nums(reason)?.let { (x, y) -> assertTrue(reason, x < y) }
        for (reason in r.worst.flatMap { it.reasons }) nums(reason)?.let { (x, y) -> assertTrue(reason, x > y) }
    }

    /** A ride needs 30 samples above 3000 rpm for a battery reading; the reading is their median. */
    @Test fun batteryHealth() {
        assertNull(Battery.health(emptyList()))
        fun rides(vararg v: Double) = v.mapIndexed { i, x -> Battery.RideVolts(i.toLong(), x, 100) }
        assertEquals(Battery.Status.OK, Battery.health(rides(14.4, 14.3, 14.4))!!.status)
        assertEquals(Battery.Status.LOW, Battery.health(rides(14.4, 13.0, 13.1, 13.0))!!.status)
        assertEquals(Battery.Status.HIGH, Battery.health(rides(15.2, 15.3, 15.1))!!.status)
        val drop = Battery.health(rides(14.5, 14.5, 14.5, 14.0, 13.9, 14.0))!!
        assertEquals(Battery.Status.DROPPING, drop.status)
        assertEquals(14.5, drop.firstV!!, 1e-9)
        val d = digest(9, 0, 1, 40, 100, volts = 13.9)
        assertEquals(13.9, d.battery!!.chargingV, 1e-9)
        assertNull(Battery.of(d.let { emptyList() }))
    }
}
