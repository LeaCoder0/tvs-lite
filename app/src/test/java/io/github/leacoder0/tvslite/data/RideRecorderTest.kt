package io.github.leacoder0.tvslite.data

import io.github.leacoder0.tvslite.ble.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideRecorderTest {
    private val t0 = 1_760_880_000_000L
    private val store = memoryStore()
    private val rec = RideRecorder(store)

    private val parked = { t: Long -> live(t, mainFrame(speed = 0, rpm = 0, ignition = false)) }
    private fun riding(speed: Int = 40, rpm: Int = 5000, mode: Int = 1) =
        { t: Long -> live(t, mainFrame(speed = speed, rpm = rpm, ignition = true), status(rideMode = mode, gear = 3)) }

    /** Key on, engine off -> ~4 frames/s, speed 0, rpm 0, ignitionOn=false, odo 10041.1. */
    @Test
    fun noRideWhileParkedKeyOn() {
        var t = t0
        while (t < t0 + 10 * 60_000) {
            rec.onFrame(t, "RX", "B1 FB 00")
            rec.onState(parked(t), t)
            t += 250
        }
        store.flush()
        assertNull(rec.activeRideId)
        assertTrue(store.rides().isEmpty())
        assertEquals(0L, store.sampleCount())
        assertEquals(0L, store.frameCount())
    }

    /** Samples are 1 Hz from start to close: ~600 s riding + ~120 s idle tail. */
    @Test
    fun startsOnMotionAndEndsAfter120sIdle() {
        var t = drive(rec, t0, t0 + 30_000, state = parked)
        val start = t
        t = drive(rec, t, start + 600_000, state = riding())
        val lastActive = t - 250
        assertNotNull(rec.activeRideId)
        t = drive(rec, t, lastActive + 119_000, state = parked)
        assertNotNull("still open before 120 s", rec.activeRideId)
        drive(rec, t, lastActive + 121_000, state = parked)
        assertNull(rec.activeRideId)

        val ride = store.rides().single()
        assertEquals(start, ride.startMs)
        assertEquals(lastActive, ride.endMs)
        assertEquals(RideRecorder.END_IDLE, ride.endReason)
        assertEquals(720.0, store.sampleCount().toDouble(), 2.0)
    }

    @Test
    fun speedWithoutRpmStillStartsARide() {
        drive(rec, t0, t0 + 10_000, state = riding(speed = 20, rpm = 0))
        assertNotNull(rec.activeRideId)
    }

    @Test
    fun rpmWithoutSpeedStartsARide() {
        drive(rec, t0, t0 + 10_000, state = riding(speed = 0, rpm = 1400))
        assertNotNull(rec.activeRideId)
    }

    /**
     * The link drops for 100 s while the repository keeps the last (moving) telemetry.
     * The disconnected stretch is not counted as moving.
     */
    @Test
    fun reconnectWithin120sContinuesSameRide() {
        var t = drive(rec, t0, t0 + 60_000, state = riding())
        val id = rec.activeRideId
        val stale = live(t, mainFrame(speed = 40, rpm = 5000)).copy(connection = ConnectionStatus.Disconnected("lost"))
        t = drive(rec, t, t + 100_000, stepMs = 1_000) { stale }
        assertEquals(id, rec.activeRideId)
        t = drive(rec, t, t + 60_000, state = riding())
        assertEquals(id, rec.activeRideId)
        drive(rec, t, t + 125_000, state = parked)
        assertNull(rec.activeRideId)

        val ride = store.rides().single()
        assertEquals(RideRecorder.END_IDLE, ride.endReason)
        assertEquals(119.5, ride.movingMs / 1000.0, 1.0)
    }

    @Test
    fun disconnectLongerThan120sEndsRideAndReconnectStartsNewOne() {
        var t = drive(rec, t0, t0 + 60_000, state = riding())
        val lastActive = t - 250
        val first = rec.activeRideId
        val stale = live(lastActive, mainFrame(speed = 40, rpm = 5000)).copy(connection = ConnectionStatus.Disconnected("lost"))
        t = drive(rec, t, t + 125_000, stepMs = 1_000) { stale }
        assertNull(rec.activeRideId)
        drive(rec, t, t + 30_000, state = riding())
        assertNotEquals(first, rec.activeRideId)
        store.flush()

        val rides = store.rides().sortedBy { it.startMs }
        assertEquals(2, rides.size)
        assertEquals(RideRecorder.END_DISCONNECTED, rides[0].endReason)
        assertEquals(lastActive, rides[0].endMs)
        assertNull(rides[1].endReason)
    }

    /**
     * 60 s Urban at 30 km/h, 60 s Sport at 80 km/h / 8000 rpm, 30 s Rain idling at a light.
     * The average moving speed is computed from the unrounded moving ms.
     */
    @Test
    fun aggregatesModeSplitMovingTimeOdometerDistanceAndMaxima() {
        val odoStart = 10041.1
        var t = drive(rec, t0, t0 + 60_000) {
            live(it, mainFrame(speed = 30, rpm = 4000, odo = odoStart + 0.5 * (it - t0) / 60_000, fuel = 40), status(1, 3), lean = 12)
        }
        t = drive(rec, t, t0 + 120_000) {
            live(it, mainFrame(speed = 80, rpm = 8000, odo = 10041.6 + 1.4 * (it - t0 - 60_000) / 60_000, fuel = 39), status(2, 5), lean = 31)
        }
        t = drive(rec, t, t0 + 150_000) {
            live(it, mainFrame(speed = 0, rpm = 1500, odo = 10043.0, fuel = 39), status(3, 0), lean = 2)
        }
        drive(rec, t, t + 121_000, state = { live(it, mainFrame(odo = 10043.0, fuel = 39)) })
        assertNull(rec.activeRideId)

        val r = store.rides().single()
        assertEquals(10041.1, r.startOdoKm!!, 1e-9)
        assertEquals(10043.0, r.endOdoKm!!, 1e-9)
        assertEquals("odometer delta, not integrated speed (1.83)", 1.9, r.distanceKm, 1e-9)
        assertEquals(120.0, r.movingMs / 1000.0, 1.0)
        assertEquals(60.0, r.urbanMs / 1000.0, 1.0)
        assertEquals(60.0, r.sportMs / 1000.0, 1.0)
        assertEquals(30.0, r.rainMs / 1000.0, 1.0)
        assertEquals(0L, r.otherMs)
        assertEquals(80, r.maxSpeed)
        assertEquals(8000, r.maxRpm)
        assertEquals(31, r.maxLeanRaw)
        assertEquals(40, r.fuelStartPct)
        assertEquals(39, r.fuelEndPct)
        assertEquals(1.9 / (119.75 / 3600), r.avgMovingSpeed, 1e-6)
        assertEquals(t0 + 150_000 - 250, r.endMs)
    }

    @Test
    fun integratedSpeedOnlyWhenOdometerMissing() {
        val t = drive(rec, t0, t0 + 100_000) { live(it, mainFrame(speed = 36, rpm = 3000, odo = 0.0)) }
        drive(rec, t, t + 121_000, state = { live(it, mainFrame(odo = 0.0)) })
        val r = store.rides().single()
        assertNull(r.startOdoKm)
        assertEquals(1.0, r.distanceKm, 0.01)
    }

    @Test
    fun rawFramesOnlyWhileRideOpenAndEnabled() {
        rec.onFrame(t0, "RX", "AA")
        drive(rec, t0, t0 + 1_000, state = riding())
        rec.onFrame(t0 + 1_000, "RX", "BB")
        rec.onFrame(t0 + 1_001, "TX", "CC")
        rec.keepRawFrames = false
        rec.onFrame(t0 + 1_002, "RX", "DD")
        store.flush()
        assertEquals(2L, store.frameCount())
    }

    /** Regression: parked connections lost their capture because no ride ever flushed it. */
    @Test
    fun connectionStartFramesFlushWithoutRideOrManualFlush() {
        val session = t0
        drive(rec, session, session + 10_000) { t ->
            rec.onFrame(t, "RX", "00 00", sessionStartMs = session)
            parked(t)
        }
        assertEquals(0, store.rides().size)
        assertTrue("frames persisted by the recorder's own cadence", store.connectionFrameCount() > 0)
    }

    /**
     * Frames before the session or without one are dropped; frames past 60 s and an hour in are
     * still kept. Retention applies to them too.
     */
    @Test
    fun connectedSessionFramesKeptWithoutRideUntilDisconnect() {
        val session = t0
        rec.onFrame(session - 1, "NOTE", "link up", sessionStartMs = session)
        rec.onFrame(session, "TX", "5B 52", sessionStartMs = session)
        rec.onFrame(session + 59_999, "RX", "00 00", sessionStartMs = session)
        rec.onFrame(session + 60_000, "RX", "00 00", sessionStartMs = session)
        rec.onFrame(session + 3_600_000, "RX", "00 00", sessionStartMs = session)
        rec.onFrame(session + 1_000, "RX", "AA")
        rec.keepRawFrames = false
        rec.onFrame(session + 2_000, "RX", "00 00", sessionStartMs = session)
        store.flush()
        assertEquals(4L, store.frameCount())
        assertEquals(4L, store.connectionFrameCount())
        store.sweep(session + RideStore.RETENTION_MS + 3_600_001)
        assertEquals(0L, store.frameCount())
    }

    @Test
    fun writesAreBufferedAndFlushedAbout5s() {
        drive(rec, t0, t0 + 4_000, state = riding())
        assertEquals("buffered", 0L, store.sampleCount())
        drive(rec, t0 + 4_000, t0 + 5_250, state = riding())
        assertEquals(5.0, store.sampleCount().toDouble(), 1.0)
    }
}
