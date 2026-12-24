package io.github.leacoder0.tvslite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class RideStoreTest {
    private val day = 24L * 60 * 60 * 1000
    /** 2026-10-19. */
    private val now = 1_792_400_000_000L
    private val store = memoryStore()

    private fun sample(rideId: Long, t: Long, speed: Int? = 40) = SampleRow(
        rideId, t, speed = speed, rpm = 5000, gear = 3, throttle = 22, fuelPct = 40, odoKm = 10041.1,
        rideMode = 1, leanRaw = 4, emsVolts = 12.5, ignition = true,
    )

    private fun ride(start: Long, end: Long, reason: String? = RideRecorder.END_IDLE): Long {
        val id = store.open(RideAggregate(startMs = start, endMs = start))
        store.update(
            RideAggregate(
                id = id, startMs = start, endMs = end, startOdoKm = 10041.1, endOdoKm = 10045.3, distanceKm = 4.2,
                movingMs = 480_000, maxSpeed = 72, avgMovingSpeed = 31.5, maxRpm = 8100, fuelStartPct = 40,
                fuelEndPct = 38, maxLeanRaw = 18, urbanMs = 400_000, sportMs = 200_000, endReason = reason,
            ),
        )
        store.flush()
        return id
    }

    @Test
    fun retentionDeletesOldSamplesAndFramesButKeepsSummaries() {
        val old = ride(now - 366 * day, now - 366 * day + 600_000)
        val recent = ride(now - 364 * day, now - 364 * day + 600_000)
        listOf(old to now - 366 * day, recent to now - 364 * day).forEach { (id, t) ->
            repeat(3) { store.sample(sample(id, t + it * 1000)) }
            store.frame(FrameRow(id, t, "RX", "B1 FB"))
        }
        store.flush()
        store.sweep(now)

        assertEquals(2, store.rides().size)
        assertTrue(store.samples(old).isEmpty())
        assertEquals(3, store.samples(recent).size)
        assertEquals(1L, store.frameCount())
    }

    @Test
    fun retentionCutoffIsExactly365Days() {
        val id = ride(now - 400 * day, now - 400 * day)
        val cutoff = now - RideStore.RETENTION_MS
        store.sample(sample(id, cutoff - 1))
        store.sample(sample(id, cutoff))
        store.flush()
        store.sweep(now)
        assertEquals(listOf(cutoff), store.samples(id).map { it.tMs })
    }

    /** After recovery, the recorder continues the same ride. */
    @Test
    fun recoveryClosesStaleOpenRideAndResumesRecentOne() {
        val stale = ride(now - 3_600_000, now - 3_000_000, reason = null)
        store.sample(sample(stale, now - 2_990_000))
        store.flush()
        assertNull(store.recover(now))
        assertEquals(RideRecorder.END_RECOVERED, store.ride(stale)!!.endReason)
        assertEquals("end time is the last activity, not the recovery time", now - 3_000_000, store.ride(stale)!!.endMs)

        val recent = ride(now - 600_000, now - 60_000, reason = null)
        store.sample(sample(recent, now - 30_000))
        store.flush()
        val open = store.recover(now)!!
        assertEquals(recent, open.id)
        assertNull(store.ride(recent)!!.endReason)

        val rec = RideRecorder(store)
        rec.resume(open, now)
        rec.onState(live(now, mainFrame(speed = 30, rpm = 4000)), now)
        assertEquals(recent, rec.activeRideId)
        assertEquals(1, store.rides().count { it.isOpen })
    }

    @Test
    fun samplesCsvHeaderAndRows() {
        val id = ride(now, now + 2000)
        store.sample(sample(id, now).copy(fuelTotal = 120))
        store.sample(sample(id, now + 1000, speed = null).copy(ignition = false, emsVolts = null))
        store.flush()
        val csv = StringBuilder().also { store.writeSamplesCsv(id, it, ZoneOffset.UTC) }.toString()
        assertEquals(
            listOf(
                "time,t_ms,speed_kmh,rpm,gear,throttle_pct,fuel_pct,odo_km,ride_mode,lean_raw,ems_volts,ignition,fuel_total",
                "2026-10-19T08:53:20Z,$now,40,5000,3,22,40,10041.1,1,4,12.5,1,120",
                "2026-10-19T08:53:21Z,${now + 1000},,5000,3,22,40,10041.1,1,4,,0,",
            ),
            csv.trimEnd('\n').lines(),
        )
    }

    @Test
    fun ridesCsvHeaderAndRows() {
        ride(now, now + 600_000)
        val csv = StringBuilder().also { store.writeRidesCsv(it, ZoneOffset.UTC) }.toString().trimEnd('\n').lines()
        assertEquals(RideStore.RIDES_CSV_HEADER.joinToString(","), csv[0])
        assertEquals(
            "1,2026-10-19T08:53:20Z,2026-10-19T09:03:20Z,600,4.20,480,31.5,72,8100,40,38,10041.1,10045.3,18,400,200,0,0,idle",
            csv[1],
        )
        assertEquals(2, csv.size)
    }

    @Test
    fun deleteRideRemovesItsSamplesAndFrames() {
        val keep = ride(now, now + 1000)
        val gone = ride(now + 5000, now + 6000)
        listOf(keep, gone).forEach {
            store.sample(sample(it, now))
            store.frame(FrameRow(it, now, "TX", "B0"))
        }
        store.flush()
        store.deleteRide(gone)
        assertEquals(listOf(keep), store.rides().map { it.id })
        assertEquals(1L, store.sampleCount())
        assertEquals(1L, store.frameCount())
    }
}
