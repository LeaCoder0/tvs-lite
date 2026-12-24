package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.analysis.FuelAnalysis.Acc
import io.github.leacoder0.tvslite.data.Mileage
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Riding habits per ride, a 0–100 score and the one tip that would have helped most. Pure.
 *
 * Detectors (thresholds from [RiderProfile.Params], learned from your rides; the bike doesn't
 * report brake or lean, so there is no braking or cornering habit):
 * - Long idling: engine on, standing, beyond the first [LONG_IDLE_S] of each stop.
 * - Lugging: 3rd gear or higher, under that gear's lugging RPM with the throttle at the
 *   open-throttle level or more.
 * - Low gear: steady speed in a gear while the next gear would still turn [UPSHIFT_MIN_RPM]+, at
 *   [LOW_GEAR_RPM]+ (next-gear RPM from the learned gear ratios); over-revving seconds excluded.
 * - Over-revving: at or above that gear's over-rev RPM.
 * - Throttle bursts: the throttle rises by the burst threshold within [BURST_WINDOW_MS]; one per
 *   [BURST_GAP_MS]; the burst's seconds are the [BURST_WINDOW_MS] from it.
 * - Short trip: under [SHORT_TRIP_KM].
 * Steady cruising (good habit): share of time at [CRUISE_MIN_KMH]+ with speed changing at most
 * [STEADY_KMH_PER_S] per second.
 *
 * Every flagged second keeps its distance and fuel per speed band, next to the unflagged moving
 * seconds ([Counts.baseline]), so [HabitCost] can measure what each habit actually costs.
 */
object RidingHabits {
    const val LONG_IDLE_S = 60
    const val LOW_GEAR_RPM = 4000
    const val UPSHIFT_MIN_RPM = 3000
    const val LOW_GEAR_MIN_KMH = 15
    const val BURST_WINDOW_MS = 2_000L
    const val BURST_GAP_MS = 5_000L
    const val SHORT_TRIP_KM = 2.0
    const val CRUISE_MIN_KMH = 30
    const val STEADY_KMH_PER_S = 2.0
    /** A tip is only given for a habit costing at least this many points. */
    const val TIP_MIN_PENALTY = 3.0

    enum class Habit(val title: String, val cap: Double) {
        LONG_IDLE("Long idling", 25.0),
        LUGGING("Lugging (low RPM, open throttle)", 15.0),
        LOW_GEAR("Staying in a low gear", 20.0),
        OVER_REV("Over-revving", 15.0),
        THROTTLE_BURSTS("Hard throttle bursts", 10.0),
        SHORT_TRIP("Short trip", 10.0),
    }

    /** Habits measured second by second (the others are per stop / per ride). */
    val TIMED = listOf(Habit.LUGGING, Habit.LOW_GEAR, Habit.OVER_REV, Habit.THROTTLE_BURSTS)

    private fun Map<Int, Acc>.merge(o: Map<Int, Acc>) = (keys + o.keys).associateWith { (this[it] ?: Acc()) + (o[it] ?: Acc()) }

    /** Raw habit amounts of one ride (or several rides summed). Mergeable. */
    data class Counts(
        val rides: Int = 0,
        val engineMs: Long = 0,
        val movingMs: Long = 0,
        /** Every step with fuel data: the ride's distance and injection counts. */
        val total: Acc = Acc(),
        val idleOver: Acc = Acc(),
        val longStops: Int = 0,
        /** Time flagged per [TIMED] habit (every flagged step). */
        val flaggedTime: Map<Habit, Long> = emptyMap(),
        /** Flagged steps with fuel data per [TIMED] habit, keyed by speed band ([FuelAnalysis.SPEED_BANDS] index). */
        val flagged: Map<Habit, Map<Int, Acc>> = emptyMap(),
        /** Moving steps no habit flagged, per speed band: the "normal riding" baseline. */
        val baseline: Map<Int, Acc> = emptyMap(),
        val bursts: Int = 0,
        val cruiseMs: Long = 0,
        val steadyCruiseMs: Long = 0,
        val shortTrips: Int = 0,
        /** Totals of the short rides / the other rides (short-trip cost). */
        val shortTotal: Acc = Acc(),
        val otherTotal: Acc = Acc(),
    ) {
        operator fun plus(o: Counts) = Counts(
            rides + o.rides, engineMs + o.engineMs, movingMs + o.movingMs, total + o.total, idleOver + o.idleOver,
            longStops + o.longStops,
            (flaggedTime.keys + o.flaggedTime.keys).associateWith { (flaggedTime[it] ?: 0) + (o.flaggedTime[it] ?: 0) },
            (flagged.keys + o.flagged.keys).associateWith { (flagged[it] ?: emptyMap()).merge(o.flagged[it] ?: emptyMap()) },
            baseline.merge(o.baseline), bursts + o.bursts, cruiseMs + o.cruiseMs, steadyCruiseMs + o.steadyCruiseMs,
            shortTrips + o.shortTrips, shortTotal + o.shortTotal, otherTotal + o.otherTotal,
        )

        fun flaggedMs(h: Habit): Long = when (h) {
            Habit.LONG_IDLE -> idleOver.ms
            else -> flaggedTime[h] ?: 0
        }

        val steadyCruiseShare: Double? get() = if (cruiseMs >= 60_000) steadyCruiseMs.toDouble() / cruiseMs else null
        private fun share(ms: Long, of: Long) = if (of > 0) ms.toDouble() / of else 0.0

        /**
         * Injection counts this ride lost to [h], or null when the cost isn't measured yet:
         * long idling is always measured (all of it is waste); the others use the [model]'s
         * excess rate per flagged second (short trips: per km).
         */
        fun wastedCounts(h: Habit, model: HabitCost.Model): Double? = when (h) {
            Habit.LONG_IDLE -> idleOver.counts.toDouble()
            Habit.SHORT_TRIP -> model.shortExcessPerKm?.let { it * shortTotal.km }
            else -> model.excessPerSecond[h]?.let { it * flaggedMs(h) / 1000.0 }
        }

        fun wastedLitres(h: Habit, model: HabitCost.Model, ulPerCount: Double): Double? =
            wastedCounts(h, model)?.let { Mileage.litres(it.roundToLong(), ulPerCount) }

        private fun Double.roundToLong() = Math.round(this)

        /**
         * Points lost per habit (0 = none). Measured: [HabitCost.POINTS_PER_WASTED_PCT] per percent
         * of the ride's fuel wasted. Not measured yet: the fixed estimate from shares of engine /
         * moving time (bursts per 10 min moving, short trips per ride).
         */
        fun penalties(model: HabitCost.Model = HabitCost.Model.NONE): Map<Habit, Double> = Habit.entries.associateWith { h ->
            val wasted = if (total.counts > 0) wastedCounts(h, model) else null
            val points = if (wasted != null) HabitCost.POINTS_PER_WASTED_PCT * 100 * wasted / total.counts else when (h) {
                Habit.LONG_IDLE -> 100 * share(idleOver.ms, engineMs)
                Habit.LUGGING -> 150 * share(flaggedMs(h), movingMs)
                Habit.LOW_GEAR -> 100 * share(flaggedMs(h), movingMs)
                Habit.OVER_REV -> 200 * share(flaggedMs(h), movingMs)
                Habit.THROTTLE_BURSTS -> if (movingMs >= 60_000) 2.0 * bursts / (movingMs / 600_000.0) else 0.0
                Habit.SHORT_TRIP -> if (rides > 0) 10.0 * shortTrips / rides else 0.0
            }
            minOf(h.cap, points.coerceAtLeast(0.0))
        }

        /** 0–100; null without a minute of engine time. */
        fun score(model: HabitCost.Model = HabitCost.Model.NONE): Int? =
            if (engineMs >= 60_000) (100 - penalties(model).values.sum()).roundToInt().coerceIn(0, 100) else null

        /** The habit that cost the most points, if it cost at least [TIP_MIN_PENALTY]. */
        fun worst(model: HabitCost.Model = HabitCost.Model.NONE): Habit? =
            penalties(model).filterValues { it >= TIP_MIN_PENALTY }.maxByOrNull { it.value }?.key

        fun rating(h: Habit, model: HabitCost.Model = HabitCost.Model.NONE): FuelAnalysis.Rating {
            val p = penalties(model).getValue(h)
            return when {
                p < TIP_MIN_PENALTY -> FuelAnalysis.Rating.GOOD
                p < 8 -> FuelAnalysis.Rating.OK
                else -> FuelAnalysis.Rating.COSTLY
            }
        }

        /** What was measured, e.g. "3 min beyond the first minute at 2 stops". */
        fun amount(h: Habit): String = when (h) {
            Habit.LONG_IDLE -> "${dur(idleOver.ms)} past the first minute at $longStops stop${plural(longStops)}"
            Habit.LUGGING, Habit.LOW_GEAR -> "${dur(flaggedMs(h))} (${pct(flaggedMs(h), movingMs)} of moving time)"
            Habit.OVER_REV -> "${dur(flaggedMs(h))} above your usual top RPM"
            Habit.THROTTLE_BURSTS -> "$bursts burst${plural(bursts)} in ${dur(movingMs)} of riding"
            Habit.SHORT_TRIP -> "$shortTrips of $rides ride${plural(rides)} under ${SHORT_TRIP_KM.toInt()} km"
        }

        private fun pct(ms: Long, of: Long) = "${(share(ms, of) * 100).roundToInt()}%"
    }

    fun tip(h: Habit): String = when (h) {
        Habit.LONG_IDLE -> "Switch the engine off at stops longer than a minute."
        Habit.LUGGING -> "Shift down before opening the throttle at low RPM in 3rd–5th; lugging wastes fuel and strains the engine."
        Habit.LOW_GEAR -> "Shift up sooner: the next gear would still have been above $UPSHIFT_MIN_RPM rpm."
        Habit.OVER_REV -> "Shift up earlier; your highest revs burn much more fuel."
        Habit.THROTTLE_BURSTS -> "Open the throttle more gradually; hard bursts cost fuel for little time gained."
        Habit.SHORT_TRIP -> "Trips under ${SHORT_TRIP_KM.toInt()} km burn more per km (cold engine, more idling); combine short errands."
    }

    private fun plural(n: Int) = if (n == 1) "" else "s"
    internal fun dur(ms: Long): String {
        val s = ms / 1000
        return if (s >= 60) "${s / 60} min ${"%02d".format(s % 60)} s" else "$s s"
    }

    /**
     * One ride's habits from its [steps] (time order); [rideKm] = the ride's odometer distance.
     * - A stop is a run of idling steps; the first minute ([LONG_IDLE_S]) of each is free. Idle fuel
     *   counts only the part past it, a step's fuel spread evenly over the step.
     * - Over-revving seconds count once, as over-revving, never also as low gear.
     */
    fun of(steps: List<Step>, rideKm: Double, p: RiderProfile.Params = RiderProfile.DEFAULTS): Counts {
        if (steps.isEmpty()) return Counts()
        var engineMs = 0L
        var movingMs = 0L
        var total = Acc()
        var idleOver = Acc()
        var longStops = 0
        var stopMs = 0L
        val flaggedTime = HashMap<Habit, Long>()
        val flagged = HashMap<Habit, HashMap<Int, Acc>>()
        val baseline = HashMap<Int, Acc>()
        var bursts = 0
        var lastBurstAt: Long? = null
        var cruiseMs = 0L
        var steadyMs = 0L
        val window = ArrayDeque<Step>()
        var prev: Step? = null
        val burstRise = p.burstRise.value
        val openThrottle = p.openThrottle.value

        fun fuelOnly(s: Step) = if (s.counts != null) Acc(s.dtMs, s.km, s.counts) else Acc()

        for (s in steps) {
            if (s.rpm > 0 || s.moving) engineMs += s.dtMs
            total += fuelOnly(s)
            if (s.idling) {
                val before = stopMs
                stopMs += s.dtMs
                val free = LONG_IDLE_S * 1000L
                if (stopMs > free) {
                    val over = stopMs - maxOf(before, free)
                    idleOver += Acc(over, 0.0, s.counts?.let { it * over / s.dtMs } ?: 0)
                    if (before <= free) longStops++
                }
            } else stopMs = 0

            window.addLast(s)
            while (s.tMs - window.first().tMs > BURST_WINDOW_MS) window.removeFirst()
            val low = window.minOf { it.throttle ?: 0 }
            if ((s.throttle ?: 0) - low >= burstRise && lastBurstAt.let { it == null || s.tMs - it >= BURST_GAP_MS }) {
                bursts++
                lastBurstAt = s.tMs
            }

            if (s.moving) {
                movingMs += s.dtMs
                val hits = ArrayList<Habit>(2)
                val gear = s.gear
                val throttle = s.throttle ?: 0
                val lug = gear?.let { p.lug(it) }
                if (lug != null && s.rpm < lug && throttle >= openThrottle) hits += Habit.LUGGING
                val overRev = s.rpm >= p.overRev(gear)
                if (overRev) hits += Habit.OVER_REV
                val pr = prev
                val steady = pr != null && pr.moving && abs(s.speed - pr.speed) / (s.dtMs / 1000.0) <= STEADY_KMH_PER_S
                val next = gear?.let { p.ratio(it + 1) }
                if (!overRev && steady && next != null && s.speed >= LOW_GEAR_MIN_KMH && s.rpm >= LOW_GEAR_RPM && s.speed * next >= UPSHIFT_MIN_RPM) {
                    hits += Habit.LOW_GEAR
                }
                if (lastBurstAt.let { it != null && s.tMs - it <= BURST_WINDOW_MS }) hits += Habit.THROTTLE_BURSTS
                if (s.speed >= CRUISE_MIN_KMH && pr != null && pr.moving) {
                    cruiseMs += s.dtMs
                    if (steady) steadyMs += s.dtMs
                }
                val band = FuelAnalysis.SPEED_BANDS.indexOfFirst { s.speed in it }
                val a = Acc(s.dtMs, s.km, s.counts ?: 0)
                for (h in hits) {
                    flaggedTime[h] = (flaggedTime[h] ?: 0) + s.dtMs
                    if (s.counts != null) flagged.getOrPut(h) { HashMap() }.let { m -> m[band] = (m[band] ?: Acc()) + a }
                }
                if (hits.isEmpty() && s.counts != null) baseline[band] = (baseline[band] ?: Acc()) + a
            }
            prev = s
        }
        val short = rideKm < SHORT_TRIP_KM
        return Counts(
            rides = 1, engineMs = engineMs, movingMs = movingMs, total = total, idleOver = idleOver, longStops = longStops,
            flaggedTime = flaggedTime, flagged = flagged, baseline = baseline, bursts = bursts, cruiseMs = cruiseMs, steadyCruiseMs = steadyMs,
            shortTrips = if (short) 1 else 0, shortTotal = if (short) total else Acc(), otherTotal = if (short) Acc() else total,
        )
    }
}
