package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.analysis.RidingHabits.Habit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RidingHabitsTest {
    /** [n] 1 s steps from [t0] with the given state. */
    private fun run(t0: Long, n: Int, speed: Int, rpm: Int, gear: Int?, throttle: Int = 10) =
        (1..n).map { Step(1, t0 + it * 1000L, 1000, speed / 3600.0, 100, speed, rpm, gear, 1, throttle) }

    private fun List<Step>.then(n: Int, speed: Int, rpm: Int, gear: Int?, throttle: Int = 10) =
        this + run(last().tMs, n, speed, rpm, gear, throttle)

    /** 10 min at 50 km/h in 5th at 3800 rpm: next gear doesn't exist, nothing to flag. */
    @Test fun smoothRideScoresFullMarks() {
        val h = RidingHabits.of(run(0, 600, 50, 3800, 5), rideKm = 8.3)
        assertEquals(100, h.score())
        assertNull(h.worst())
        assertEquals(1.0, h.steadyCruiseShare!!, 1e-12)
    }

    /**
     * 5 min riding, a 3 min stop, 5 min riding, a 40 s stop. Idling is always measured: 12,000 of
     * 82,000 counts wasted = 14.6% of fuel, 2 points per % -> capped at 25.
     */
    @Test fun longIdlingCountsBeyondTheFirstMinuteOfEachStop() {
        val steps = run(0, 300, 40, 3500, 4).then(180, 0, 1600, 0).then(300, 40, 3500, 4).then(40, 0, 1600, 0)
        val h = RidingHabits.of(steps, rideKm = 6.7)
        assertEquals(120_000L, h.idleOver.ms)
        assertEquals(12_000L, h.idleOver.counts)
        assertEquals(1, h.longStops)
        assertEquals(25.0, h.penalties().getValue(Habit.LONG_IDLE), 1e-9)
        assertEquals(12_000.0, h.wastedCounts(Habit.LONG_IDLE, HabitCost.Model.NONE)!!, 1e-9)
        assertEquals(Habit.LONG_IDLE, h.worst())
        assertEquals(75, h.score())
    }

    /**
     * 60 s lugging in 4th (2200 rpm, throttle 50); 60 s steady in 2nd at 30 km/h and 4800 rpm
     * (3rd would turn 3480: shift up); 30 s at 7200 rpm in 3rd (over-revving only); then 450 s
     * clean in 4th. The first second of the 2nd-gear run is a speed change, not steady.
     */
    @Test fun luggingLowGearAndOverRevving() {
        val steps = run(0, 60, 24, 2200, 4, throttle = 50).then(60, 30, 4800, 2).then(30, 62, 7200, 3).then(450, 40, 3600, 4)
        val h = RidingHabits.of(steps, rideKm = 5.0)
        assertEquals(60_000L, h.flaggedMs(Habit.LUGGING))
        assertEquals(59_000L, h.flaggedMs(Habit.LOW_GEAR))
        assertEquals(30_000L, h.flaggedMs(Habit.OVER_REV))
        assertEquals(15.0, h.penalties().getValue(Habit.LUGGING), 1e-9)
        assertEquals(100.0 * 59 / 600, h.penalties().getValue(Habit.LOW_GEAR), 1e-9)
        assertEquals(10.0, h.penalties().getValue(Habit.OVER_REV), 1e-9)
        assertEquals(Habit.LUGGING, h.worst())
    }

    /**
     * Accelerating in 2nd (speed +5 km/h per s) isn't "staying in a low gear". 2nd at 15 km/h and
     * 4200 rpm isn't either: 3rd would turn 1740, too low to shift.
     */
    @Test fun lowGearNeedsSteadySpeedAndHeadroomInTheNextGear() {
        val accel = (1..10).map { Step(1, it * 1000L, 1000, 0.01, 100, 10 + it * 5, 5000, 2, 1, 60) }
        assertEquals(0L, RidingHabits.of(accel, 5.0).flaggedMs(Habit.LOW_GEAR))
        assertEquals(0L, RidingHabits.of(run(0, 60, 15, 4200, 2), 5.0).flaggedMs(Habit.LOW_GEAR))
    }

    /**
     * Throttle 0 -> 90 within a second, held 3 s, three times 10 s apart: 3 bursts, not 12.
     * A rise of 70 is an ordinary pull-away, not a burst.
     */
    @Test fun throttleBurstsAreDebounced() {
        val steps = (0 until 30).map { i ->
            val throttle = if (i % 10 in 1..4) 90 else 0
            Step(1, i * 1000L, 1000, 0.01, 100, 30, 4000, 3, 1, throttle)
        }
        assertEquals(3, RidingHabits.of(steps, 5.0).bursts)
        assertEquals(0, RidingHabits.of(steps.map { it.copy(throttle = (it.throttle ?: 0) * 7 / 9) }, 5.0).bursts)
    }

    @Test fun shortTripsAndMergedCounts() {
        val short = RidingHabits.of(run(0, 120, 30, 3500, 3), rideKm = 1.0)
        val long = RidingHabits.of(run(0, 600, 50, 3800, 5), rideKm = 8.3)
        assertEquals(1, short.shortTrips)
        assertEquals(10.0, short.penalties().getValue(Habit.SHORT_TRIP), 1e-9)
        val both = short + long
        assertEquals(2, both.rides)
        assertEquals(5.0, both.penalties().getValue(Habit.SHORT_TRIP), 1e-9)
        assertEquals(720_000L, both.movingMs)
    }

    @Test fun noScoreWithoutAMinuteOfEngineTime() {
        assertNull(RidingHabits.of(run(0, 30, 30, 3500, 3), 1.0).score())
        assertNull(RidingHabits.of(emptyList(), 0.0).score())
    }

    /**
     * - 4th at 2400 rpm with throttle 45 is lugging by default (under 2500, throttle 40+), but not
     *   for a rider whose 4th-gear bottom 10% is 2000 rpm, or whose open throttle is 60.
     * - Over-revving per gear: 6800 rpm in 2nd is fine by default, flagged at a learned 6500.
     */
    @Test fun learnedThresholdsChangeWhatIsFlagged() {
        val steps = run(0, 120, 26, 2400, 4, throttle = 45)
        assertEquals(120_000L, RidingHabits.of(steps, 5.0).flaggedMs(Habit.LUGGING))
        val d = RiderProfile.DEFAULTS
        val lowLug = d.copy(lugRpm = d.lugRpm + (4 to RiderProfile.Setting(2000, true)))
        assertEquals(0L, RidingHabits.of(steps, 5.0, lowLug).flaggedMs(Habit.LUGGING))
        val gentle = d.copy(openThrottle = RiderProfile.Setting(60, true))
        assertEquals(0L, RidingHabits.of(steps, 5.0, gentle).flaggedMs(Habit.LUGGING))
        val revs = run(0, 60, 40, 6800, 2)
        assertEquals(0L, RidingHabits.of(revs, 5.0).flaggedMs(Habit.OVER_REV))
        val lowRev = d.copy(overRevRpm = d.overRevRpm + (2 to RiderProfile.Setting(6500, true)))
        assertEquals(60_000L, RidingHabits.of(revs, 5.0, lowRev).flaggedMs(Habit.OVER_REV))
    }

    /**
     * 10 min normal at 40 km/h, 100 counts/s; 3 min lugging at 40 km/h, 160 counts/s. Same speed
     * band, so the excess is 60 counts per flagged second: 180 s x 60 = 10,800 of 88,800 counts =
     * 12.2% of fuel -> 24 points, capped at 15. A lugging habit that burns no more than normal
     * riding costs nothing once measured.
     */
    @Test fun measuredCostReplacesTheEstimate() {
        val normal = (1..600).map { Step(1, it * 1000L, 1000, 40 / 3600.0, 100, 40, 3500, 4, 1, 10) }
        val lugging = (601..780).map { Step(1, it * 1000L, 1000, 40 / 3600.0, 160, 40, 2200, 4, 1, 50) }
        val h = RidingHabits.of(normal + lugging, 8.0)
        val model = HabitCost.measure(h)
        assertEquals(60.0, model.excessPerSecond.getValue(Habit.LUGGING), 1e-9)
        assertTrue(model.measured(Habit.LUGGING))
        assertEquals(10_800.0, h.wastedCounts(Habit.LUGGING, model)!!, 1e-9)
        assertEquals(15.0, h.penalties(model).getValue(Habit.LUGGING), 1e-9)
        val cheap = RidingHabits.of(normal + lugging.map { it.copy(counts = 100) }, 8.0)
        val cheapModel = HabitCost.measure(cheap)
        assertEquals(0.0, cheapModel.excessPerSecond.getValue(Habit.LUGGING), 1e-9)
        assertEquals(0.0, cheap.penalties(cheapModel).getValue(Habit.LUGGING), 1e-9)
        assertTrue("the time-based estimate would have charged it", cheap.penalties().getValue(Habit.LUGGING) > 0)
    }

    /** Short rides: 150 counts per 1/120 km; longer: 100 per 1/120 km -> 6,000 extra counts per km. */
    @Test fun costNeedsEnoughFlaggedRidingAndShortTripsNeedRides() {
        val normal = (1..600).map { Step(1, it * 1000L, 1000, 40 / 3600.0, 100, 40, 3500, 4, 1, 10) }
        val brief = (601..660).map { Step(1, it * 1000L, 1000, 40 / 3600.0, 160, 40, 2200, 4, 1, 50) }
        val model = HabitCost.measure(RidingHabits.of(normal + brief, 8.0))
        assertNull("60 s of lugging is under 120 s", model.excessPerSecond[Habit.LUGGING])
        assertNull(model.shortExcessPerKm)

        val short = (1..3).map { RidingHabits.of(run(0, 120, 30, 3500, 3).map { it.copy(counts = 150) }, 1.0) }
        val long = (1..3).map { RidingHabits.of(run(0, 600, 30, 3500, 3), 5.0) }
        val all = (short + long).reduce { a, b -> a + b }
        assertEquals(6_000.0, HabitCost.measure(all).shortExcessPerKm!!, 1e-6)
    }
}
