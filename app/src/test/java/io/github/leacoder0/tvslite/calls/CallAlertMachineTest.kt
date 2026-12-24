package io.github.leacoder0.tvslite.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake clock + scheduler drive the pure call-alert sequencing (report §10.5). */
class CallAlertMachineTest {
    /** Virtual time: tasks run in due order; [lateMs] delays every run, like a busy handler. */
    private class FakeScheduler(var lateMs: Long = 0) : CallAlertMachine.Scheduler {
        var now = 0L
        private var seq = 0
        private val tasks = mutableListOf<Triple<Long, Int, () -> Unit>>()

        override fun schedule(delayMs: Long, task: () -> Unit): CallAlertMachine.Cancellable {
            val entry = Triple(now + delayMs + lateMs, seq++, task)
            tasks += entry
            return CallAlertMachine.Cancellable { tasks.remove(entry) }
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
    private val out = mutableListOf<String>()
    private val machine = CallAlertMachine(
        now = { sched.now },
        scheduler = sched,
        out = object : CallAlertMachine.Output {
            override fun sendCaller(text: String) { out += "C:$text@${sched.now}" }
            override fun sendStatus() { out += "S@${sched.now}" }
        },
    )

    private fun callerTimes() = out.filter { it.startsWith("C:") }.map { it.substringAfter('@').toLong() }

    @Test fun ringingWhileLiveSendsStatusTwiceThenCallerEvery500msThenEndStatus() {
        machine.onLive(true)
        sched.advanceTo(1_000)
        machine.onRinging("Ravi")
        sched.advanceTo(3_000)
        assertEquals(
            listOf("S@1000", "S@1400", "C:Ravi@1400", "C:Ravi@1900", "C:Ravi@2400", "C:Ravi@2900"),
            out,
        )
        machine.onCallEnded()
        assertEquals("S@3000", out.last())
        val n = out.size
        sched.advanceTo(10_000)
        assertEquals(n, out.size)
        assertEquals(0, sched.pending)
        assertFalse(machine.ringing)
    }

    /** Fixed rate, like Timer.scheduleAtFixedRate: each due time is the first + k * 500. */
    @Test fun fixedRateDoesNotDriftWhenTheHandlerRunsLate() {
        sched.lateMs = 120
        machine.onLive(true)
        machine.onRinging("9876543210")
        sched.advanceTo(5_000)
        val t = callerTimes()
        assertTrue(t.size >= 8)
        val first = t.first()
        t.forEachIndexed { k, at -> assertTrue("frame $k at $at", at - (first + k * 500) in 0..120) }
    }

    @Test fun nothingIsSentUntilTheBikeIsLive() {
        machine.onRinging("Ravi")
        sched.advanceTo(5_000)
        assertTrue(out.isEmpty())
        machine.onLive(true)
        sched.advanceTo(6_000)
        assertEquals(listOf("S@5000", "S@5400", "C:Ravi@5400", "C:Ravi@5900"), out)
    }

    /** A call that ends while the link is down sends no frames at all. */
    @Test fun linkLostMidRingStopsWithoutAnEndFrameAndResumesWhenLiveAgain() {
        machine.onLive(true)
        machine.onRinging("Ravi")
        sched.advanceTo(1_000)
        machine.onLive(false)
        val n = out.size
        sched.advanceTo(3_000)
        assertEquals(n, out.size)
        assertEquals(0, sched.pending)
        machine.onLive(true)
        sched.advanceTo(3_400)
        assertEquals(listOf("S@3000", "S@3400", "C:Ravi@3400"), out.drop(n))
        machine.onLive(false)
        val m = out.size
        machine.onCallEnded()
        machine.onLive(true)
        sched.advanceTo(9_000)
        assertEquals(m, out.size)
    }

    /** No restart and no extra status frame. */
    @Test fun laterTextReplacesTheCallerInPlace() {
        machine.onLive(true)
        machine.onRinging("9876543210")
        sched.advanceTo(500)
        machine.onRinging("Ravi Kumar")
        sched.advanceTo(1_000)
        assertEquals(listOf("S@0", "S@400", "C:9876543210@400", "C:Ravi Kumar@900"), out)
    }

    /** E.g. an outgoing call going IDLE. */
    @Test fun endWithoutAnyFrameSendsNothing() {
        machine.onCallEnded()
        machine.onLive(true)
        machine.onCallEnded()
        sched.advanceTo(5_000)
        assertTrue(out.isEmpty())
        assertEquals(0, sched.pending)
    }
}
