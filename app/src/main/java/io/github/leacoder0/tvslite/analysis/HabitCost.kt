package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.analysis.RidingHabits.Habit

/**
 * What each habit actually costs you, measured from your rides. Pure.
 *
 * A flagged second is compared with your normal riding (moving seconds no habit flagged) at the
 * same speed band: excess = its fuel − its distance × your normal fuel per km at that speed. The
 * excess per flagged second becomes the habit's cost rate once it rests on [MIN_FLAGGED_S] of
 * flagged riding (bands without [MIN_BASELINE_KM] of normal riding are left out). Short trips
 * compare the fuel per km of short rides with the other rides ([MIN_RIDES] of each). Long idling
 * needs no model: all fuel past the first minute is waste.
 *
 * The score then takes [POINTS_PER_WASTED_PCT] points per percent of a ride's fuel a habit
 * wasted, so a habit that turns out to cost you little stops costing points.
 */
object HabitCost {
    const val MIN_FLAGGED_S = 120.0
    const val MIN_BASELINE_KM = 0.5
    const val MIN_RIDES = 3
    const val POINTS_PER_WASTED_PCT = 2.0

    /** Injection counts wasted per flagged second (per km for short trips); absent = not measured yet. */
    data class Model(val excessPerSecond: Map<Habit, Double>, val shortExcessPerKm: Double?) {
        fun measured(h: Habit): Boolean = when (h) {
            Habit.LONG_IDLE -> true
            Habit.SHORT_TRIP -> shortExcessPerKm != null
            else -> h in excessPerSecond
        }

        companion object {
            val NONE = Model(emptyMap(), null)
        }
    }

    /** [all] = every closed ride's habit counts, summed. Timed habits use fuel-data steps only, which is all [RidingHabits.Counts.flagged] holds. */
    fun measure(all: RidingHabits.Counts): Model {
        val rates = HashMap<Habit, Double>()
        for (h in RidingHabits.TIMED) {
            var excess = 0.0
            var ms = 0L
            for ((band, f) in all.flagged[h].orEmpty()) {
                val base = all.baseline[band]?.takeIf { it.km >= MIN_BASELINE_KM } ?: continue
                excess += f.counts - f.km * (base.counts / base.km)
                ms += f.ms
            }
            if (ms / 1000.0 >= MIN_FLAGGED_S) rates[h] = (excess / (ms / 1000.0)).coerceAtLeast(0.0)
        }
        val others = all.rides - all.shortTrips
        val short = if (all.shortTrips >= MIN_RIDES && others >= MIN_RIDES && all.shortTotal.km > 0 && all.otherTotal.km > 0) {
            (all.shortTotal.counts / all.shortTotal.km - all.otherTotal.counts / all.otherTotal.km).coerceAtLeast(0.0)
        } else null
        return Model(rates, short)
    }
}
