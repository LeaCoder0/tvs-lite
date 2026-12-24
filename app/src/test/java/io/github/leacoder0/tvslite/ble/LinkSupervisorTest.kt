package io.github.leacoder0.tvslite.ble

import io.github.leacoder0.tvslite.ble.LinkSupervisor.Action
import io.github.leacoder0.tvslite.ble.LinkSupervisor.FrameKind
import io.github.leacoder0.tvslite.ble.LinkSupervisor.Phase
import io.github.leacoder0.tvslite.data.mainFrame
import io.github.leacoder0.tvslite.data.status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSupervisorTest {
    private var now = 1_000_000L
    private val sup = LinkSupervisor { now }

    /** Advances the clock one second at a time, ticking like BikeConnection's watchdog. */
    private fun runFor(ms: Long, frame: FrameKind? = null): List<Action> {
        val out = ArrayList<Action>()
        val end = now + ms
        while (now < end) {
            now += 1_000
            frame?.let { out += sup.onFrame(it) }
            out += sup.tick()
        }
        return out
    }

    private fun session() {
        assertEquals(listOf(Action.OpenLink), sup.start(manual = true))
        sup.onLinkUp()
        assertEquals(listOf(Action.NewSession, Action.SendInitial("session start")), sup.onSessionReady())
    }

    /** The next session starts a fresh watchdog. */
    @Test fun zeroFramesResendAt8sThenReconnectAt20s() {
        session()
        assertEquals(Phase.WAITING_FOR_DATA, sup.phase)
        assertTrue(runFor(7_000, FrameKind.NOT_READY).isEmpty())
        val resend = runFor(1_000, FrameKind.NOT_READY)
        assertEquals(listOf(Action.SendInitial("no bike data for 8 s")), resend)
        assertEquals(Phase.WAITING_FOR_DATA, sup.phase)
        assertTrue("resent only once", runFor(11_000, FrameKind.NOT_READY).isEmpty())
        val reconnect = runFor(1_000, FrameKind.NOT_READY)
        assertEquals(listOf(Action.Reconnect("no bike data for 20 s")), reconnect)
        assertEquals(Phase.AWAITING_BIKE, sup.phase)
        sup.onLinkUp()
        assertEquals(Action.NewSession, sup.onSessionReady().first())
        assertTrue(runFor(7_000, FrameKind.NOT_READY).isEmpty())
    }

    @Test fun telemetryFrameGoesLiveAndStopsTheWatchdog() {
        session()
        runFor(3_000, FrameKind.NOT_READY)
        assertTrue(sup.onFrame(FrameKind.OTHER).isEmpty())
        assertEquals("unknown ids prove nothing", Phase.WAITING_FOR_DATA, sup.phase)
        sup.onFrame(FrameKind.TELEMETRY)
        assertEquals(Phase.LIVE, sup.phase)
        assertTrue(runFor(60_000, FrameKind.TELEMETRY).isEmpty())
        assertEquals(Phase.LIVE, sup.phase)
    }

    /** The 8 s resend and 20 s reconnect are counted from the last telemetry frame. */
    @Test fun liveThenOnlyZerosClearsTelemetryAndRecovers() {
        session()
        sup.onFrame(FrameKind.TELEMETRY)
        val lost = runFor(5_000, FrameKind.NOT_READY)
        assertEquals(listOf(Action.ClearTelemetry), lost)
        assertEquals(Phase.WAITING_FOR_DATA, sup.phase)
        assertEquals(listOf(Action.SendInitial("no bike data for 8 s")), runFor(3_000, FrameKind.NOT_READY))
        assertEquals(listOf(Action.Reconnect("no bike data for 20 s")), runFor(12_000, FrameKind.NOT_READY))
    }

    /** NewSession resets the dashboard state: nothing from the previous session survives. */
    @Test fun everySessionClearsTelemetryOnReconnect() {
        session()
        sup.onFrame(FrameKind.TELEMETRY)
        assertEquals(listOf(Action.Reconnect("link lost (status 8)")), sup.onLinkLost("link lost (status 8)"))
        sup.onLinkUp()
        assertEquals(Action.NewSession, sup.onSessionReady().first())
        assertEquals(Phase.WAITING_FOR_DATA, sup.phase)

        val old = BikeState(
            connection = ConnectionStatus.Connected, mac = "AA:BB:CC:DD:EE:FF", deviceName = "TVS0000000000",
            mask = 0xEB, maskVerified = true, verifiedMac = "AA:BB:CC:DD:EE:FF",
            main = mainFrame(speed = 42, rpm = 5000), status = status(gear = 3), gear = 3, lastFrameAt = 5L,
        )
        val fresh = old.forNewSession(now = 99L)
        assertNull(fresh.main); assertNull(fresh.status); assertNull(fresh.gear); assertNull(fresh.lastFrameAt)
        assertEquals(99L, fresh.sessionStartedAt)
        assertEquals("AA:BB:CC:DD:EE:FF", fresh.verifiedMac)
        assertEquals(0xEB, fresh.mask)
        assertTrue(fresh.maskVerified)
    }

    /** If the new pending connection fails before linking, the retry uses backoff. */
    @Test fun keyOffLinkLossReconnectsAtOnceAndPendingFailuresBackOff() {
        session()
        sup.onFrame(FrameKind.TELEMETRY)
        assertEquals(listOf(Action.Reconnect("timeout", backoff = false)), sup.onLinkLost("timeout"))
        assertEquals(listOf(Action.Reconnect("133", backoff = true)), sup.onLinkLost("133"))
        assertTrue(sup.intent)
    }

    /** Only the next Connect turns it back on. */
    @Test fun userDisconnectStopsAutoConnect() {
        session()
        sup.onFrame(FrameKind.TELEMETRY)
        assertEquals(listOf(Action.CloseLink), sup.stop())
        assertFalse(sup.intent)
        assertEquals(Phase.STOPPED, sup.phase)
        assertTrue("no reconnect after a late link-loss callback", sup.onLinkLost("status 0").isEmpty())
        assertTrue(runFor(60_000).isEmpty())
        assertTrue(sup.onSessionReady().isEmpty())
        assertEquals(Phase.STOPPED, sup.phase)
        assertEquals(listOf(Action.OpenLink), sup.start(manual = true))
        assertTrue(sup.intent)
    }

    @Test fun manualConnectWhileWaitingForBikeRetriesAutomaticDoesNot() {
        sup.start(manual = false)
        assertEquals(Phase.AWAITING_BIKE, sup.phase)
        assertTrue("presence while pending", sup.start(manual = false).isEmpty())
        assertEquals(listOf(Action.Reconnect("manual retry")), sup.start(manual = true))
        sup.onLinkUp(); sup.onSessionReady()
        assertTrue("never disturbs an open link", sup.start(manual = true).isEmpty())
    }

    @Test fun haltKeepsTheIntent() {
        sup.start(manual = true)
        assertEquals(listOf(Action.CloseLink), sup.halt())
        assertTrue(sup.intent)
        assertEquals(Phase.STOPPED, sup.phase)
        assertTrue(sup.onLinkLost("x").isEmpty())
    }

    @Test fun classifyFrames() {
        assertEquals(FrameKind.NOT_READY, LinkSupervisor.classify(ApacheCodec.decodeWire(ByteArray(20), 0xEB)))
        assertEquals(FrameKind.TELEMETRY, LinkSupervisor.classify(mainFrame()))
        assertEquals(FrameKind.OTHER, LinkSupervisor.classify(Telemetry.Unknown(0x19, "")))
    }

    /** Bike off after a ride: parked once, PARK_AFTER_MS after the link was lost, retries don't delay it. */
    @Test fun parksOnceAfterTheBikeHasBeenAway() {
        session()
        sup.onFrame(FrameKind.TELEMETRY)
        assertEquals(listOf(Action.Reconnect("link lost")), sup.onLinkLost("link lost"))
        now += LinkSupervisor.PARK_AFTER_MS / 2
        assertEquals(listOf(Action.Reconnect("retry", backoff = true)), sup.onLinkLost("retry"))
        assertTrue("too early", sup.onParkTimer().isEmpty())
        now += LinkSupervisor.PARK_AFTER_MS / 2
        assertEquals(listOf(Action.Park), sup.onParkTimer())
        assertEquals("the link stays pending", Phase.AWAITING_BIKE, sup.phase)
        assertTrue(sup.intent)
        assertTrue("once per wait", sup.onParkTimer().isEmpty())
    }

    /** CDM presence restarts the service while waiting: the wait starts again. */
    @Test fun startWhileWaitingRestartsTheParkWait() {
        sup.start(manual = false)
        now += LinkSupervisor.PARK_AFTER_MS
        assertEquals(listOf(Action.Park), sup.onParkTimer())
        assertTrue(sup.start(manual = false).isEmpty())
        now += LinkSupervisor.PARK_AFTER_MS - 1
        assertTrue(sup.onParkTimer().isEmpty())
        now += 1
        assertEquals(listOf(Action.Park), sup.onParkTimer())
    }

    @Test fun neverParksWhileLinkedOrAfterDisconnect() {
        session()
        now += LinkSupervisor.PARK_AFTER_MS
        assertTrue("waiting for data", sup.onParkTimer().isEmpty())
        sup.onFrame(FrameKind.TELEMETRY)
        assertTrue("live", sup.onParkTimer().isEmpty())
        sup.stop()
        now += LinkSupervisor.PARK_AFTER_MS
        assertTrue("intent off", sup.onParkTimer().isEmpty())
    }
}
