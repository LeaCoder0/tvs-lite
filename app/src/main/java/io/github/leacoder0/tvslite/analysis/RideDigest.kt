package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.RideAggregate
import io.github.leacoder0.tvslite.data.RideStore
import io.github.leacoder0.tvslite.data.SampleRow

/** Everything the analysis needs from one closed ride. */
data class RideDigest(
    val ride: RideAggregate,
    val fuel: FuelAnalysis.Partial,
    val profile: RiderProfile.Data,
    val battery: Battery.RideVolts?,
    /** Counted with the [Snapshot.params] of the pass that built it. */
    val habits: RidingHabits.Counts,
) {
    companion object {
        /** A one-off digest (tests); [DigestCache] builds the two layers separately. */
        fun of(ride: RideAggregate, samples: List<SampleRow>, params: RiderProfile.Params = RiderProfile.DEFAULTS): RideDigest {
            val steps = Steps.of(samples)
            return RideDigest(
                ride, FuelAnalysis.Partial.of(steps), RiderProfile.Data.of(steps), Battery.of(samples),
                RidingHabits.of(steps, ride.distanceKm, params),
            )
        }
    }
}

/** One analysis pass: the closed rides' digests, the learned thresholds and the measured habit costs. */
data class Snapshot(val rides: List<RideDigest>, val params: RiderProfile.Params, val model: HabitCost.Model) {
    fun score(d: RideDigest): Int? = d.habits.score(model)
}

/**
 * Per-ride digests of the closed rides, cached in memory, read one ride's samples at a time.
 *
 * Two layers: the threshold-free part (fuel buckets, profile histograms, battery) is rebuilt only
 * when its ride row or [RideStore.sampleFuelVersion] changes; the habit counts also depend on the
 * learned [RiderProfile.Params], so they are rebuilt for every ride when those change (they are
 * rounded, so that's occasional, not every ride).
 */
class DigestCache(private val store: RideStore) {
    private class Base(val ride: RideAggregate, val fuel: FuelAnalysis.Partial, val profile: RiderProfile.Data, val battery: Battery.RideVolts?)

    private val base = HashMap<Long, Base>()
    private val habits = HashMap<Long, Pair<RideAggregate, RidingHabits.Counts>>()
    private var habitParams: RiderProfile.Params? = null
    private var version = -1L

    @Synchronized
    fun snapshot(): Snapshot {
        val v = store.sampleFuelVersion
        if (v != version) {
            base.clear()
            habits.clear()
            version = v
        }
        val rides = store.rides().filter { !it.isOpen }
        val ids = rides.map { it.id }.toSet()
        base.keys.retainAll(ids)
        habits.keys.retainAll(ids)

        val bases = rides.map { r ->
            base[r.id]?.takeIf { it.ride == r } ?: run {
                val samples = store.samples(r.id)
                val steps = Steps.of(samples)
                Base(r, FuelAnalysis.Partial.of(steps), RiderProfile.Data.of(steps), Battery.of(samples)).also { base[r.id] = it }
            }
        }
        val params = RiderProfile.learn(bases.fold(RiderProfile.Data()) { a, b -> a + b.profile })
        if (params != habitParams) {
            habits.clear()
            habitParams = params
        }
        val digests = bases.map { b ->
            val counts = habits[b.ride.id]?.takeIf { it.first == b.ride }?.second
                ?: RidingHabits.of(Steps.of(store.samples(b.ride.id)), b.ride.distanceKm, params).also { habits[b.ride.id] = b.ride to it }
            RideDigest(b.ride, b.fuel, b.profile, b.battery, counts)
        }
        val model = HabitCost.measure(digests.fold(RidingHabits.Counts()) { a, d -> a + d.habits })
        return Snapshot(digests, params, model)
    }
}
