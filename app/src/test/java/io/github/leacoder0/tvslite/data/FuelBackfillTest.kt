package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.ApacheCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** RideStore.backfillFuel over stored raw frames, and the refuel rows it detects. */
class FuelBackfillTest {
    /** A closed pre-v4 ride (fuel_counts NULL) with the given RX wire frames, 250 ms apart. */
    private fun RideStore.closedRide(startMs: Long, frames: List<ByteArray>, fuelStart: Int? = null, fuelEnd: Int? = null): Long {
        val id = open(
            RideAggregate(
                startMs = startMs, endMs = startMs + frames.size * 250L, fuelStartPct = fuelStart, fuelEndPct = fuelEnd,
                endReason = RideRecorder.END_IDLE,
            ),
        )
        frames.forEachIndexed { i, f -> frame(FrameRow(id, startMs + i * 250L, "RX", FuelFixture.wireHex(f))) }
        frame(FrameRow(id, startMs, "TX", "5B 52 <redacted 18 bytes>"))
        flush()
        return id
    }

    /** Odometer and counter frames of one fixture ride, interleaved (their relative order doesn't matter). */
    private fun FuelFixture.Ride.frames(fuel: Int = 3): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (i in 0 until maxOf(odo.size, counter.size)) {
            odo.getOrNull(i)?.let { out += FuelFixture.main(it, fuel) }
            counter.getOrNull(i)?.let { out += FuelFixture.ems(it) }
        }
        return out
    }

    /** A second backfill is idempotent: nothing left to compute, values unchanged. */
    @Test fun backfillReproducesTheReferenceOnTheFixtureRides() {
        val store = memoryStore()
        val ids = FuelFixture.rides.mapIndexed { i, r -> r.id to store.closedRide(i * 3_600_000L, r.frames()) }.toMap()

        assertEquals(6, store.backfillFuel())

        for (r in FuelFixture.rides) {
            val ride = store.ride(ids.getValue(r.id))!!
            val exp = FuelFixture.expected.getValue(r.id)
            assertEquals("ride ${r.id} km", exp.km, FuelFixture.py1(ride.fuelKm!!))
            assertEquals("ride ${r.id} mL", exp.fuelMl, FuelFixture.py1(ride.fuelCounts!! / 1000.0))
            assertEquals("ride ${r.id} km/L", exp.kmpl, FuelFixture.py1(Mileage.kmpl(ride, 1.0)!!))
        }
        assertEquals(
            listOf("38.0", "50.3", "45.0", "43.9", "44.0"),
            store.rides().sortedBy { it.startMs }.take(5).map { FuelFixture.py1(Mileage.kmpl(it, 1.0)!!) },
        )

        val before = store.rides()
        assertEquals(0, store.backfillFuel())
        assertEquals(before, store.rides())
    }

    /** Pre-v5 samples: one per second, no fuel_total; the last at or after the last frame. */
    @Test fun sampleBackfillMatchesTheRideTotalsOnTheFixtureRides() {
        val store = memoryStore()
        val ids = FuelFixture.rides.mapIndexed { i, r ->
            val start = i * 3_600_000L
            val frames = r.frames()
            val id = store.closedRide(start, frames)
            val n = frames.size / 4 + 1
            repeat(n) { s -> store.sample(SampleRow(id, start + s * 1000L, 30, 4000, 3, 0, 3, null, 1, null, null, true)) }
            store.flush()
            id
        }
        store.backfillFuel()
        assertEquals(FuelFixture.rides.size, store.backfillSampleFuel())
        for (id in ids) {
            val totals = store.samples(id).map { it.fuelTotal!! }
            assertEquals(totals.sorted(), totals)
            assertEquals(store.ride(id)!!.fuelCounts, totals.last())
        }
        assertEquals(0, store.backfillSampleFuel())
    }

    @Test fun backfillSkipsTheOpenRideAndMarksFramelessRides() {
        val store = memoryStore()
        val frameless = store.closedRide(0, emptyList(), fuelStart = 40, fuelEnd = 38)
        val open = store.open(RideAggregate(startMs = 10_000, endMs = 10_000))
        store.frame(FrameRow(open, 10_000, "RX", FuelFixture.wireHex(FuelFixture.ems(5))))
        store.flush()

        assertEquals(1, store.backfillFuel())
        store.ride(frameless)!!.let {
            assertEquals(0L, it.fuelCounts)
            assertNull(it.fuelKm)
            assertNull(Mileage.kmpl(it, 1.0))
            assertEquals("readings kept without frames", 40, it.fuelStartPct)
        }
        assertNull(store.ride(open)!!.fuelCounts)
    }

    /** The ride's only frame has a bad checksum, so its mask can't be detected. */
    @Test fun backfillLeavesRidesWhoseMaskIsUnknownForALaterRun() {
        val store = memoryStore()
        val id = store.open(RideAggregate(startMs = 0, endMs = 1, endReason = RideRecorder.END_IDLE))
        store.frame(FrameRow(id, 0, "RX", "5A 10 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 FF"))
        store.flush()
        assertEquals(0, store.backfillFuel())
        assertNull(store.ride(id)!!.fuelCounts)
        assertEquals(1, store.backfillFuel(fallbackMask = ApacheCodec.MASK_U449))
    }

    private fun fuelFrames(readings: List<Int>, odo: Long): List<ByteArray> = readings.map { FuelFixture.main(odo, it) }

    /**
     * Ride 2 ended at 1, ride 3 started at 3 after a 2 L refuel. Ride 1: 3 -> 2 -> 1
     * (draining, noisy start); ride 2: 1 throughout; ride 3: 3 throughout. A second start
     * re-detects nothing.
     */
    @Test fun backfillDetectsTheRide2To3Refuel() {
        val store = memoryStore()
        val r1 = store.closedRide(0, fuelFrames(List(8) { 3 } + List(200) { 2 } + List(200) { 1 }, 100_411))
        val r2 = store.closedRide(3_600_000, fuelFrames(List(300) { 1 }, 100_438))
        val r3 = store.closedRide(7_200_000, fuelFrames(List(300) { 3 }, 100_453))

        store.backfillFuel()

        assertEquals(2, store.ride(r1)!!.fuelStartPct)
        assertEquals(1, store.ride(r1)!!.fuelEndPct)
        val refuel = store.refuels().single()
        assertEquals(r3, refuel.rideIdAfter)
        assertEquals(1, refuel.fuelBefore)
        assertEquals(3, refuel.fuelAfter)
        assertEquals(7_200_000L, refuel.atMs)
        assertEquals(true, refuel.pending)
        assertEquals(0, store.detectRefuels())
        assertEquals(1, store.refuels().size)
        assertEquals(r2, store.rides().first { it.startMs == 3_600_000L }.id)
    }

    /** Ride A ends on 1 with flickers to 2; ride B starts with flickers 2/3 around 1. */
    @Test fun flickerNearEmptyIsNotARefuel() {
        val store = memoryStore()
        store.closedRide(0, fuelFrames(List(100) { 1 } + List(40) { if (it % 3 == 0) 2 else 1 }, 100_000))
        store.closedRide(3_600_000, fuelFrames(List(40) { if (it % 4 == 0) 3 else if (it % 2 == 0) 2 else 1 } + List(100) { 1 }, 100_010))
        store.backfillFuel()
        assertEquals(emptyList<RefuelRow>(), store.refuels())
    }

    @Test fun answersAndManualLogs() {
        val store = memoryStore()
        store.closedRide(0, fuelFrames(List(60) { 1 }, 100_000))
        val after = store.closedRide(3_600_000, fuelFrames(List(60) { 4 }, 100_010))
        store.backfillFuel()
        val id = store.refuels().single().id
        store.answerRefuel(id, 3.0, fullTank = true)
        store.refuels().single().let {
            assertEquals(3.0, it.litres!!, 0.0)
            assertEquals(true, it.fullTank)
            assertEquals(1.0, Mileage.litresPerReadingUnit(it)!!, 1e-9)
            assertEquals(after, it.rideIdAfter)
        }
        store.logRefuel(9_000_000, 1.5, fullTank = false, fuelBefore = 4, fuelAfter = null)
        assertEquals(2, store.refuels().size)
        assertEquals(null, store.refuels().last().rideIdAfter)
        runCatching { store.answerRefuel(id, 25.0, true) }.let { assertEquals(true, it.isFailure) }
        runCatching { store.logRefuel(1, 0.05, true, null, null) }.let { assertEquals(true, it.isFailure) }
    }

    /**
     * Live: the recorder feeds FuelTrack from fresh telemetry, and the settled start reading triggers detection.
     * The ride is 480 steps of +50, one of them across the u16 top (a wrap, not a reset). Every sample
     * carries the ride's counts so far; the last (1 Hz) is at most a second behind.
     */
    @Test fun recorderCountsFuelAndDetectsARefuelOnceTheStartSettles() {
        val store = memoryStore()
        store.closedRide(0, fuelFrames(List(60) { 1 }, 100_438))
        store.backfillFuel()
        val rec = RideRecorder(store)
        val t0 = 3_600_000L
        var counter = 64_000
        var t = drive(rec, t0, t0 + 9_000) {
            counter = (counter + 50) % 65_536
            live(it, mainFrame(speed = 30, rpm = 4000, odo = 10045.3, fuel = 3)).copy(ems = ems().copy(fuelInjectionVolume = counter))
        }
        assertEquals("start window still open", 0, store.refuels().size)
        t = drive(rec, t, t0 + 120_000) {
            counter = (counter + 50) % 65_536
            live(it, mainFrame(speed = 30, rpm = 4000, odo = 10045.3 + (it - t0) / 120_000.0, fuel = 3))
                .copy(ems = ems().copy(fuelInjectionVolume = counter))
        }
        val refuel = store.refuels().single()
        assertEquals(1, refuel.fuelBefore)
        assertEquals(3, refuel.fuelAfter)
        assertEquals(rec.activeRideId, refuel.rideIdAfter)
        rec.finish(RideRecorder.END_STOPPED)
        val ride = store.rides().first()
        assertEquals(479L * 50, ride.fuelCounts)
        assertEquals(1.0, ride.fuelKm!!, 1e-9)
        assertEquals(3, ride.fuelStartPct)
        assertEquals(1, store.refuels().size)
        assertEquals("recorded rides are not backfilled again", 0, store.backfillFuel())
        val totals = store.samples(ride.id).map { it.fuelTotal!! }
        assertEquals(totals.sorted(), totals)
        assertEquals(true, ride.fuelCounts!! - totals.last() in 0L..4L * 50)
        assertEquals("recorded samples are not backfilled", 0, store.backfillSampleFuel())
        assertEquals(t0 + 120_000, t)
    }
}
