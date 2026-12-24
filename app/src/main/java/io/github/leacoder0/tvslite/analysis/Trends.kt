package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.RefuelRow
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Mileage over time and by when you ride, plus best / worst rides and why. Pure; built from the
 * closed rides' digests.
 *
 * - Per tank: the rides between two consecutive refuel rows (the last tank is still open).
 * - Per week: ISO weeks.
 * - Day type and time of day: groups rated against the overall km/L like the other breakdowns.
 * - Best / worst: rides of [RANKED_MIN_KM]+ ranked by their own km/L (odometer distance over
 *   injection counts); each gets the reasons it differs from the average ride.
 */
object Trends {
    const val RANKED_MIN_KM = 2.0
    /** A difference worth naming: this many times (or 1 / this) the average. */
    const val REASON_RATIO = 1.3

    data class Period(val label: String, val startMs: Long, val rides: Int, val km: Double, val litres: Double, val score: Int?) {
        val kmpl: Double? get() = if (litres > 0 && km >= FuelAnalysis.MIN_KM) km / litres else null
    }

    data class Ranked(val digest: RideDigest, val kmpl: Double, val reasons: List<String>)

    data class Report(
        val tanks: List<Period>,
        val weeks: List<Period>,
        val byDay: FuelAnalysis.Breakdown,
        val byTime: FuelAnalysis.Breakdown,
        val best: List<Ranked>,
        val worst: List<Ranked>,
        val battery: Battery.Health?,
    )

    /** Time-of-day bands by the ride's local start hour. */
    enum class TimeOfDay(val label: String, val hours: IntRange?) {
        MORNING("Morning (5–11)", 5..10),
        MIDDAY("Midday (11–16)", 11..15),
        EVENING("Evening (16–21)", 16..20),
        NIGHT("Night (21–5)", null);

        companion object {
            fun of(hour: Int): TimeOfDay = entries.firstOrNull { it.hours?.contains(hour) == true } ?: NIGHT
        }
    }

    /** Each period's mileage is odometer distance over the ride totals, the same as each ride's km/L. */
    fun report(
        digests: List<RideDigest>,
        refuels: List<RefuelRow>,
        ulPerCount: Double,
        model: HabitCost.Model = HabitCost.Model.NONE,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Report {
        val rides = digests.sortedBy { it.ride.startMs }
        val overall = FuelAnalysis.overallKmpl(rides.fold(FuelAnalysis.Acc()) { a, d -> a + d.fuel.total }, ulPerCount)
        fun local(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone)

        fun period(label: String, startMs: Long, ds: List<RideDigest>): Period {
            val withFuel = ds.filter { Mileage.kmpl(it.ride, ulPerCount) != null }
            val scores = ds.mapNotNull { it.habits.score(model) }
            return Period(
                label, startMs, ds.size, withFuel.sumOf { it.ride.fuelKm!! },
                Mileage.litres(withFuel.sumOf { it.ride.fuelCounts!! }, ulPerCount),
                if (scores.isEmpty()) null else scores.average().roundToInt(),
            )
        }

        val fills = refuels.filter { !it.skipped }.sortedBy { it.atMs }
        val tanks = buildList {
            val before = rides.filter { fills.isEmpty() || it.ride.startMs < fills.first().atMs }
            if (fills.isNotEmpty() && before.isNotEmpty()) add(period("Before the first logged refuel", before.first().ride.startMs, before))
            fills.forEachIndexed { i, f ->
                val end = fills.getOrNull(i + 1)?.atMs ?: Long.MAX_VALUE
                val ds = rides.filter { it.ride.startMs >= f.atMs && it.ride.startMs < end }
                val what = f.litres?.let { "%.1f L%s".format(Locale.ROOT, it, if (f.fullTank == true) ", full" else "") } ?: "litres not logged"
                if (ds.isNotEmpty()) add(period("${if (end == Long.MAX_VALUE) "Current tank" else "Tank"} from ${local(f.atMs).toLocalDate()} ($what)", f.atMs, ds))
            }
        }

        val weeks = rides.groupBy { local(it.ride.startMs).let { z -> z.get(IsoFields.WEEK_BASED_YEAR) * 100 + z.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) } }
            .toSortedMap().map { (_, ds) ->
                val monday = local(ds.first().ride.startMs).toLocalDate().with(DayOfWeek.MONDAY)
                period("Week of $monday", ds.first().ride.startMs, ds)
            }

        fun sum(ds: List<RideDigest>) = ds.fold(FuelAnalysis.Acc()) { a, d -> a + d.fuel.total }
        val weekend = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        val (we, wd) = rides.partition { local(it.ride.startMs).dayOfWeek in weekend }
        val byDay = FuelAnalysis.groups("Weekday vs weekend", listOf("Weekdays" to sum(wd), "Weekends" to sum(we)), ulPerCount, overall)
        val byTimeGroups = rides.groupBy { TimeOfDay.of(local(it.ride.startMs).hour) }
        val byTime = FuelAnalysis.groups(
            "Time of day", TimeOfDay.entries.map { it.label to sum(byTimeGroups[it].orEmpty()) }, ulPerCount, overall,
        )

        val ranked = rides.filter { it.ride.distanceKm >= RANKED_MIN_KM }
            .mapNotNull { d -> Mileage.kmpl(d.ride, ulPerCount)?.let { d to it } }
            .sortedByDescending { it.second }
        val n = if (ranked.size >= 4) 2 else if (ranked.size >= 2) 1 else 0
        val profiles = ranked.map { profile(it.first) }
        val avg = Profile.average(profiles)
        fun rank(p: Pair<RideDigest, Double>, best: Boolean) = Ranked(p.first, p.second, reasons(profile(p.first), avg, best))

        return Report(
            tanks = tanks,
            weeks = weeks,
            byDay = byDay,
            byTime = byTime,
            best = ranked.take(n).map { rank(it, best = true) },
            worst = ranked.takeLast(n).reversed().map { rank(it, best = false) },
            battery = Battery.health(rides.mapNotNull { it.battery }),
        )
    }

    /** What tends to explain a ride's km/L. */
    data class Profile(val avgSpeed: Double, val idleShare: Double, val lowGearsShare: Double, val burstsPer10: Double, val km: Double) {
        companion object {
            fun average(ps: List<Profile>) = if (ps.isEmpty()) null else Profile(
                ps.map { it.avgSpeed }.average(), ps.map { it.idleShare }.average(), ps.map { it.lowGearsShare }.average(),
                ps.map { it.burstsPer10 }.average(), ps.map { it.km }.average(),
            )
        }
    }

    fun profile(d: RideDigest): Profile {
        val f = d.fuel
        val moving = f.byGear.values.sumOf { it.ms }
        val low = (f.byGear[1]?.ms ?: 0) + (f.byGear[2]?.ms ?: 0)
        val h = d.habits
        return Profile(
            avgSpeed = d.ride.avgMovingSpeed,
            idleShare = if (f.total.ms > 0) f.idle.ms.toDouble() / f.total.ms else 0.0,
            lowGearsShare = if (moving > 0) low.toDouble() / moving else 0.0,
            burstsPer10 = if (h.movingMs > 0) h.bursts / (h.movingMs / 600_000.0) else 0.0,
            km = d.ride.distanceKm,
        )
    }

    /**
     * The ways [p] differs from the average ride by [REASON_RATIO] or more, biggest first. Only
     * differences that explain the result are named: better than usual for a [best] ride (faster,
     * longer, less idling, less time in 1st–2nd, fewer bursts), worse for a worst one.
     */
    fun reasons(p: Profile, avg: Profile?, best: Boolean): List<String> {
        if (avg == null) return emptyList()
        fun ratio(a: Double, b: Double) = if (b > 0) a / b else if (a > 0) Double.POSITIVE_INFINITY else 1.0
        fun pct(x: Double) = "${(x * 100).roundToInt()}%"
        val out = ArrayList<Pair<Double, String>>()
        /** [r] = this ride / average; [higherIsBetter] says which way helps mileage. */
        fun consider(r: Double, higherIsBetter: Boolean, text: String) {
            val strength = if (r >= 1) r else 1 / r
            val better = (r > 1) == higherIsBetter
            if (strength >= REASON_RATIO && better == best) out += strength to text
        }
        consider(ratio(p.avgSpeed, avg.avgSpeed), true, "average speed ${p.avgSpeed.roundToInt()} km/h (usual ${avg.avgSpeed.roundToInt()})")
        consider(ratio(p.idleShare, avg.idleShare), false, "idled ${pct(p.idleShare)} of engine time (usual ${pct(avg.idleShare)})")
        consider(ratio(p.lowGearsShare, avg.lowGearsShare), false, "${pct(p.lowGearsShare)} of riding in 1st–2nd (usual ${pct(avg.lowGearsShare)})")
        if (p.burstsPer10 > 0 || avg.burstsPer10 > 0) {
            consider(ratio(p.burstsPer10, avg.burstsPer10), false, "%.1f throttle bursts per 10 min (usual %.1f)".format(Locale.ROOT, p.burstsPer10, avg.burstsPer10))
        }
        consider(ratio(p.km, avg.km), true, "%.1f km long (usual %.1f)".format(Locale.ROOT, p.km, avg.km))
        return out.sortedByDescending { it.first }.take(3).map { it.second }
    }
}
