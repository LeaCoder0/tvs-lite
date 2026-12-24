package io.github.leacoder0.tvslite.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake clock + scheduler drive the cluster cadence and end sequence (report §11.2 / §11.4). */
class NavCadenceTest {
    private class FakeScheduler : NavCadence.Scheduler {
        var now = 0L
        private var seq = 0
        private val tasks = mutableListOf<Triple<Long, Int, () -> Unit>>()

        override fun schedule(delayMs: Long, task: () -> Unit): NavCadence.Cancellable {
            val entry = Triple(now + delayMs, seq++, task)
            tasks += entry
            return NavCadence.Cancellable { tasks.remove(entry) }
        }

        fun advanceTo(t: Long) {
            while (true) {
                val next = tasks.filter { it.first <= t }.minWithOrNull(compareBy({ it.first }, { it.second })) ?: break
                tasks.remove(next)
                now = next.first
                next.third()
            }
            now = t
        }

        val pending get() = tasks.size
    }

    private val sched = FakeScheduler()
    private var noGps = false
    private val out = mutableListOf<Pair<Long, ByteArray>>()
    private val cadence = NavCadence(sched, { noGps }) { out += sched.now to it }

    /** "t:XXYY" with the frame's start + id, plus the pictogram for 5A 4E. */
    private fun log(): List<String> = out.map { (t, f) ->
        val id = "%02X%02X".format(f[0].toInt() and 0xFF, f[1].toInt() and 0xFF)
        if (id == "5A4E") "$t:$id/%02X".format(f[9].toInt() and 0xFF) else "$t:$id"
    }

    private fun state(d: Int, m: Maneuver = Maneuver.TURN_LEFT, rem: Int = 900) =
        NavState(NavPhase.NAVIGATING, d, m, rem, 3, "Turn left")

    /** A change sends at once and restarts the 400 ms resend from there; the same state again is not a change (no extra frame). */
    @Test fun sendsOnChangeResendsEvery400msAndTextFollows400msLater() {
        cadence.onLive(true)
        cadence.onState(state(500))
        sched.advanceTo(1_000)
        assertEquals(
            listOf("0:5A4E/00", "400:5B4F", "400:5A4E/00", "800:5B4F", "800:5A4E/00"),
            log(),
        )
        cadence.onState(state(450, Maneuver.TURN_RIGHT))
        sched.advanceTo(1_800)
        assertEquals(
            listOf("1000:5A4E/03", "1200:5B4F", "1400:5B4F", "1400:5A4E/03", "1800:5B4F", "1800:5A4E/03"),
            log().drop(5),
        )
        val n = out.size
        cadence.onState(state(450, Maneuver.TURN_RIGHT))
        assertEquals(n, out.size)
    }

    /** Going not-live cancels the pending text and resend. */
    @Test fun nothingWhileNotLiveAndLiveResumes() {
        cadence.onState(state(500))
        sched.advanceTo(5_000)
        assertTrue(out.isEmpty())
        cadence.onLive(true)
        assertEquals(listOf("5000:5A4E/00"), log())
        cadence.onLive(false)
        sched.advanceTo(10_000)
        assertEquals(1, out.size)
        assertEquals(0, sched.pending)
    }

    @Test fun startingSendsNothing() {
        cadence.onLive(true)
        cadence.onState(NavState(NavPhase.STARTING, null, Maneuver.UNKNOWN, null, null, "Starting navigation…"))
        sched.advanceTo(2_000)
        assertTrue(out.isEmpty())
    }

    @Test fun nearDestinationSendsArrivedTextBeforeEachTick() {
        cadence.onLive(true)
        cadence.onState(NavState(NavPhase.ARRIVING, 0, Maneuver.DESTINATION, 0, 0, "Arriving"))
        sched.advanceTo(400)
        assertEquals(listOf("0:5B4C", "0:5A4E/08", "400:5B4F", "400:5B4C", "400:5A4E/08"), log())
    }

    /** The end arrives at 1000 ms, after ticks at 0, 400, 800, while the text due at 1200 is pending. */
    @Test fun endSequenceIs0x22ThenTheZeroFrame2sLater() {
        cadence.onLive(true)
        cadence.onState(state(100))
        sched.advanceTo(1_000)
        out.clear()
        cadence.onState(NavState.ended(arrived = true))
        sched.advanceTo(10_000)
        assertEquals(listOf("1000:5A4E/22", "3000:5A4E/00"), log())
        assertEquals(NavFrameBuilder.endFrame().toList(), out.last().second.toList())
        assertEquals(0, sched.pending)
    }

    @Test fun endWithoutAnythingShownSendsNothing() {
        cadence.onState(state(100))
        cadence.onState(NavState.ended(arrived = false))
        cadence.onLive(true)
        sched.advanceTo(5_000)
        assertTrue(out.isEmpty())
    }

    @Test fun linkLossDuringTheEndSequenceDropsTheZeroFrame() {
        cadence.onLive(true)
        cadence.onState(state(100))
        out.clear()
        cadence.onState(NavState.ended(arrived = false))
        sched.advanceTo(1_000)
        cadence.onLive(false)
        sched.advanceTo(5_000)
        assertEquals(listOf("0:5A4E/22"), log())
    }

    @Test fun newNavigationDuringTheEndSequenceCancelsIt() {
        cadence.onLive(true)
        cadence.onState(state(100))
        cadence.onState(NavState.ended(arrived = false))
        out.clear()
        sched.advanceTo(500)
        cadence.onState(state(700, Maneuver.TURN_RIGHT))
        sched.advanceTo(3_000)
        assertTrue(log().none { it.endsWith("5A4E/00") && it.startsWith("2000") })
        assertEquals("500:5A4E/03", log().first())
    }

    @Test fun stopRunsTheEndSequence() {
        cadence.onLive(true)
        cadence.onState(state(100))
        out.clear()
        cadence.stop()
        sched.advanceTo(3_000)
        assertEquals(listOf("0:5A4E/22", "2000:5A4E/00"), log())
    }

    @Test fun noGpsIsReadAtEachTick() {
        cadence.onLive(true)
        cadence.onState(state(100))
        noGps = true
        sched.advanceTo(400)
        assertEquals(listOf("0:5A4E/00", "400:5B4F", "400:5A4E/FF"), log())
    }
}
