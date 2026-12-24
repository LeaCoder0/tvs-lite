package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.analysis.RiderProfile.Histogram
import io.github.leacoder0.tvslite.analysis.RiderProfile.Setting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RiderProfileTest {
    private fun hist(vararg pairs: Pair<Int, Long>) = Histogram(pairs.toMap())

    @Test fun histogramPercentilesAndMerge() {
        val h = hist(10 to 50, 20 to 40, 30 to 10)
        assertEquals(10, h.percentile(0.5))
        assertEquals(20, h.percentile(0.9))
        assertEquals(30, h.percentile(0.95))
        assertEquals(30, h.percentile(1.0))
        assertNull(Histogram().percentile(0.5))
        assertEquals(hist(10 to 51, 20 to 40, 30 to 10, 40 to 1), h + hist(10 to 1, 40 to 1))
    }

    @Test fun defaultsWithoutData() {
        val p = RiderProfile.learn(RiderProfile.Data())
        assertEquals(Setting(80, false), p.burstRise)
        assertEquals(Setting(40, false), p.openThrottle)
        assertEquals(Setting(116, false), p.rpmPerKmh[3])
        assertEquals(Setting(2500, false), p.lugRpm[4])
        assertEquals(7000, p.overRev(5))
        assertEquals(7000, p.overRev(null))
        assertNull("no lugging in 1st and 2nd", p.lug(2))
        assertEquals(p, RiderProfile.DEFAULTS)
    }

    /**
     * - Rises: 3,000 of them, the top 0.5% (and a bit more) at 92 -> 92, rounded to 90.
     * - Throttle: not enough samples, so the default.
     * - 4th: bottom 10% at 2,240 rpm -> 2,200; top 1% at 5,600 -> clamped up to 6,500.
     * - 3rd: bottom 10% at 1,000 rpm clamps to 1,500; top 1% at 8,000.
     */
    @Test fun learnsWithEnoughDataWithinGuardRails() {
        val d = RiderProfile.Data(
            rises = hist(0 to 2_950, 30 to 30, 92 to 20),
            throttle = hist(50 to 100),
            ratio = mapOf(4 to hist(88 to 30, 90 to 31), 5 to hist(70 to 10)),
            rpm = mapOf(4 to hist(22 to 40, 35 to 250, 56 to 10), 3 to hist(10 to 300, 80 to 300)),
        )
        val p = RiderProfile.learn(d)
        assertEquals(Setting(90, true), p.burstRise)
        assertEquals(Setting(40, false), p.openThrottle)
        assertEquals(Setting(90, true), p.rpmPerKmh[4])
        assertEquals("10 samples aren't enough", Setting(76, false), p.rpmPerKmh[5])
        assertEquals(Setting(2200, true), p.lugRpm[4])
        assertEquals(Setting(6500, true), p.overRevRpm[4])
        assertEquals(Setting(1500, true), p.lugRpm[3])
        assertEquals(Setting(8000, true), p.overRevRpm[3])
    }

    /** Throttle 0 then 90 a second later: one rise of 90. 4th at 40 km/h, 3600 rpm: ratio 90. */
    @Test fun dataFromSteps() {
        val steps = listOf(
            Step(1, 1000, 1000, 0.01, 100, 40, 3600, 4, 1, 0),
            Step(1, 2000, 1000, 0.01, 100, 40, 3600, 4, 1, 90),
            Step(1, 3000, 1000, 0.0, 50, 0, 1600, 0, 1, 0),
        )
        val d = RiderProfile.Data.of(steps)
        assertEquals(hist(0 to 2, 90 to 1), d.rises)
        assertEquals(hist(0 to 1, 90 to 1), d.throttle)
        assertEquals(hist(90 to 2), d.ratio[4])
        assertEquals(hist(36 to 2), d.rpm[4])
    }
}
