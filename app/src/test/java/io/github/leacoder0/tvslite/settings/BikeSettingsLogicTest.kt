package io.github.leacoder0.tvslite.settings

import io.github.leacoder0.tvslite.ble.ApacheCodec
import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import io.github.leacoder0.tvslite.ble.Direction
import io.github.leacoder0.tvslite.ble.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class BikeSettingsLogicTest {

    private fun statusByte3(limit: Int): Int =
        ApacheCodec.buildMobileStatus(
            ApacheCodec.MobileStatus.at(LocalDateTime.of(2026, 10, 20, 9, 0), 3, 90, overspeedLimitKmh = limit),
        )[3].toInt() and 0xFF

    @Test fun overspeedByteOnCarriesTheLimitOffCarries120() {
        assertEquals(60, statusByte3(Overspeed.statusByte(enabled = true, limitKmh = 60)))
        assertEquals(30, statusByte3(Overspeed.statusByte(enabled = true, limitKmh = 30)))
        assertEquals(120, statusByte3(Overspeed.statusByte(enabled = false, limitKmh = 60)))
        assertEquals(120, Overspeed.statusByte(enabled = false, limitKmh = 200))
    }

    @Test fun overspeedClampsWireTo1Until255AndSnapsThePicker() {
        assertEquals(1, Overspeed.statusByte(true, 0))
        assertEquals(1, Overspeed.statusByte(true, -5))
        assertEquals(255, Overspeed.statusByte(true, 300))
        assertEquals(255, statusByte3(Overspeed.statusByte(true, 999)))
        assertEquals(20, Overspeed.snapUi(5))
        assertEquals(200, Overspeed.snapUi(250))
        assertEquals(85, Overspeed.snapUi(83))
        assertEquals(80, Overspeed.snapUi(82))
        assertEquals(Overspeed.DEFAULT_LIMIT, Overspeed.snapUi(Overspeed.DEFAULT_LIMIT))
        assertFalse(Overspeed.DEFAULT_ENABLED)
    }

    @Test fun timerFramesForStockDefaults() {
        assertEquals("5B 73 08 12 02 00 00 10 27 AB 00 00 00 00 00 00 00 00 00 FF", BikeTimer.FOLLOW_ME.write(BikeTimer.FOLLOW_ME.stockDefault).hex)
        assertEquals("5B 73 08 09 02 00 00 B8 0B 28 00 00 00 00 00 00 00 00 00 FF", BikeTimer.ISS.write(BikeTimer.ISS.stockDefault).hex)
        assertEquals(
            "5B 73 E3 E2 E9 EB EB 53 E0 C3 EB EB EB EB EB EB EB EB EB FF",
            ApacheCodec.xor(BikeTimer.ISS.write(3f).plain, ApacheCodec.MASK_U449).toHex(),
        )
    }

    /**
     * Follow-me slider values are 10, 20, 30; ISS is 3.0 .. 10.0 by 0.5. The ISS wire seconds use
     * roundToInt, which rounds half up (3.5 -> 4).
     */
    @Test fun timerClampingSnappingAndStockRounding() {
        val fm = BikeTimer.FOLLOW_ME
        assertEquals(10f, fm.snap(0f))
        assertEquals(30f, fm.snap(99f))
        assertEquals(20f, fm.snap(17f))
        assertEquals(1, fm.sliderSteps)
        val iss = BikeTimer.ISS
        assertEquals(3f, iss.snap(1f))
        assertEquals(10f, iss.snap(12f))
        assertEquals(3.5f, iss.snap(3.4f))
        assertEquals(13, iss.sliderSteps)
        assertEquals(4, iss.wireSeconds(3.5f))
        assertEquals(4_000, iss.write(3.5f).valueMs)
        assertEquals(10_000, iss.write(50f).valueMs)
        assertEquals(30_000, fm.write(1000f).valueMs)
    }

    private class Clock(var t: Long = 1_000_000)

    @Test fun noSendWhileNotLive() {
        val sent = ArrayList<TimerWrite>()
        val gate = TimerApplyGate({ 0L }, { sent += it })
        assertEquals(TimerApplyGate.Decision.NotLive, gate.apply(BikeTimer.ISS, 3f, live = false))
        assertFalse(gate.canApply(false))
        assertTrue(sent.isEmpty())
    }

    /** A double tap (or the other timer) right after a send is refused, nothing sent. */
    @Test fun oneSendPerTapThenThreeSecondCooldown() {
        val clock = Clock()
        val sent = ArrayList<TimerWrite>()
        val gate = TimerApplyGate({ clock.t }, { sent += it })
        assertTrue(gate.canApply(true))
        assertTrue(gate.apply(BikeTimer.FOLLOW_ME, 10f, live = true) is TimerApplyGate.Decision.Sent)
        assertTrue(gate.apply(BikeTimer.FOLLOW_ME, 10f, live = true) is TimerApplyGate.Decision.CoolingDown)
        assertTrue(gate.apply(BikeTimer.ISS, 3f, live = true) is TimerApplyGate.Decision.CoolingDown)
        assertEquals(1, sent.size)
        clock.t += 2_999
        assertFalse(gate.canApply(true))
        assertEquals(1L, gate.cooldownRemainingMs())
        clock.t += 1
        assertTrue(gate.canApply(true))
        assertFalse("still needs live data", gate.canApply(false))
        assertTrue(gate.apply(BikeTimer.ISS, 3f, live = true) is TimerApplyGate.Decision.Sent)
        assertEquals(2, sent.size)
        assertEquals("5B 73 08 12 02 00 00 10 27 AB 00 00 00 00 00 00 00 00 00 FF", sent[0].hex)
        assertEquals(BikeTimer.ISS, sent[1].timer)
    }

    @Test fun liveMeansConnectedWithFreshFrames() {
        val now = 50_000L
        assertTrue(isLive(BikeState(connection = ConnectionStatus.Connected, lastFrameAt = now - 1_000), now))
        assertFalse(isLive(BikeState(connection = ConnectionStatus.Connected, lastFrameAt = now - 6_000), now))
        assertFalse(isLive(BikeState(connection = ConnectionStatus.Connected, lastFrameAt = null), now))
        assertFalse(isLive(BikeState(connection = ConnectionStatus.WaitingForData, lastFrameAt = now), now))
        assertFalse(isLive(BikeState(connection = ConnectionStatus.AwaitingBike, lastFrameAt = now), now))
    }

    /** Our own TX is captured but not flagged. */
    @Test fun capturesEveryFrameFor15sAndFlagsUnknownRxIds() {
        val ev = EvidenceTracker()
        assertFalse(ev.onFrame(0, Direction.RX, 0x10).capture)
        ev.start(historyId = 7, startMs = 1_000)
        assertTrue(ev.onFrame(1_000, Direction.TX, 0x73).let { it.capture && it.flags.isEmpty() })
        for (id in ApacheCodec.KNOWN_RX_IDS) assertTrue(ev.onFrame(2_000, Direction.RX, id).flags.isEmpty())
        val f = ev.onFrame(3_000, Direction.RX, 0x73)
        assertTrue(f.capture)
        assertEquals(listOf(EvidenceTracker.Flag(7, setOf(0x73))), f.flags)
        assertTrue("already flagged", ev.onFrame(3_500, Direction.RX, 0x73).flags.isEmpty())
        assertEquals(setOf(0x00, 0x73), ev.onFrame(4_000, Direction.RX, 0x00).flags.single().unknownIds)
        assertTrue(ev.onFrame(15_999, Direction.RX, 0x10).capture)
        assertFalse("window is 15 s", ev.onFrame(16_000, Direction.RX, 0x2A).capture)
        assertTrue("not closed before the grace", ev.expire(17_999).isEmpty())
        val closed = ev.expire(18_000).single()
        assertEquals(7L, closed.historyId)
        assertEquals(1 + ApacheCodec.KNOWN_RX_IDS.size + 4, closed.frames)
        assertEquals("0x00, 0x73", EvidenceTracker.formatIds(closed.unknownIds))
        assertFalse(ev.active)
    }

    /** At 17,000 ms only window 2 (started at 3,000) is still capturing. */
    @Test fun overlappingWindowsEachGetTheFrame() {
        val ev = EvidenceTracker()
        ev.start(1, 0)
        ev.start(2, 3_000)
        val o = ev.onFrame(5_000, Direction.RX, 0x99)
        assertEquals(listOf(1L, 2L), o.flags.map { it.historyId })
        assertTrue(ev.onFrame(17_000, Direction.RX, 0x10).capture)
        assertEquals(listOf(1L), ev.expire(17_000).map { it.historyId })
        assertEquals(listOf(2L), ev.expire(20_000).map { it.historyId })
    }
}

/** The evidence flag reuses the raw_frame capture and bypasses the "keep raw frames" switch. */
class EvidenceCaptureTest {
    /** With no ride open, the evidence frames are stored with ride_id NULL. */
    @Test fun evidenceFramesAreStoredEvenWithRawCaptureOff() {
        val store = io.github.leacoder0.tvslite.data.memoryStore()
        val rec = io.github.leacoder0.tvslite.data.RideRecorder(store, keepRawFrames = false)
        rec.onFrame(1_000, "RX", "5A 10", sessionStartMs = 900)
        rec.onFrame(1_100, "TX", "5B 73 E3", sessionStartMs = null, evidence = true)
        rec.onFrame(1_200, "RX", "5A 2A", sessionStartMs = null, evidence = true)
        store.flush()
        assertEquals(2L, store.frameCount())
        assertEquals(2L, store.connectionFrameCount())
    }
}
