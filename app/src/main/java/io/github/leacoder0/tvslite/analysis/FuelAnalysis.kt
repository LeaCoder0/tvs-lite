package io.github.leacoder0.tvslite.analysis

import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.RideRecorder

/**
 * Where the fuel goes: km/L by ride mode, gear, speed band and RPM band, plus the cost of idling.
 * Pure; built from [Step]s with fuel data (schema v5 sample.fuel_total).
 *
 * A bucket shows a km/L only with at least [MIN_KM] and [MIN_S] of riding, and is "early" (shown,
 * flagged as thin data) below [SOLID_KM] or [SOLID_S]. Its rating compares it with the overall
 * km/L of all analysed riding: [GOOD_RATIO] above = good, [COSTLY_RATIO] below = costly.
 */
object FuelAnalysis {
    const val MIN_KM = 0.3
    const val MIN_S = 60.0
    const val SOLID_KM = 5.0
    const val SOLID_S = 600.0
    const val GOOD_RATIO = 1.10
    const val COSTLY_RATIO = 0.90

    enum class Rating { GOOD, OK, COSTLY }

    data class Bucket(val label: String, val seconds: Double, val km: Double, val litres: Double) {
        val kmpl: Double? get() = if (km >= MIN_KM && seconds >= MIN_S && litres > 0) km / litres else null
        val early: Boolean get() = km < SOLID_KM || seconds < SOLID_S
    }

    data class Row(val bucket: Bucket, val rating: Rating?)

    data class Breakdown(val title: String, val rows: List<Row>) {
        /** The most efficient bucket, preferring solid data over early data. */
        val best: Bucket? get() = rows.map { it.bucket }.filter { it.kmpl != null }
            .sortedWith(compareBy<Bucket> { it.early }.thenByDescending { it.kmpl }).firstOrNull()
    }

    data class Idle(val seconds: Double, val litres: Double, val totalLitres: Double) {
        val shareOfFuel: Double get() = if (totalLitres > 0) litres / totalLitres else 0.0
        val litresPerHour: Double? get() = if (seconds >= MIN_S) litres / (seconds / 3600) else null
    }

    data class Report(
        val rides: Int,
        val seconds: Double,
        val km: Double,
        val litres: Double,
        val byMode: Breakdown,
        val byGear: Breakdown,
        val bySpeed: Breakdown,
        val byRpm: Breakdown,
        val idle: Idle,
    ) {
        val kmpl: Double? get() = if (litres > 0 && km >= MIN_KM) km / litres else null
    }

    fun modeLabel(mode: Int): String = when (mode) {
        RideRecorder.MODE_URBAN -> "Urban"
        RideRecorder.MODE_SPORT -> "Sport"
        RideRecorder.MODE_RAIN -> "Rain"
        else -> "Mode $mode"
    }

    fun gearLabel(gear: Int): String = if (gear == 0) "Neutral (coasting)" else "Gear $gear"

    /** Speed bands of 20 km/h, the last open-ended. */
    val SPEED_BANDS = listOf(1..19, 20..39, 40..59, 60..79, 80..Int.MAX_VALUE)
    fun speedLabel(band: IntRange): String = if (band.last == Int.MAX_VALUE) "${band.first}+ km/h" else "${band.first}–${band.last} km/h"

    /** RPM bands of 1000, below 2000 and from 6000 open-ended. */
    val RPM_BANDS = listOf(0..1999, 2000..2999, 3000..3999, 4000..4999, 5000..5999, 6000..Int.MAX_VALUE)
    fun rpmLabel(band: IntRange): String = when {
        band.first == 0 -> "under ${band.last + 1} rpm"
        band.last == Int.MAX_VALUE -> "${band.first}+ rpm"
        else -> "${band.first}–${band.last} rpm"
    }

    /** Engine time, speed-integrated distance and injection counts of a set of steps. */
    data class Acc(val ms: Long = 0, val km: Double = 0.0, val counts: Long = 0) {
        operator fun plus(o: Acc) = Acc(ms + o.ms, km + o.km, counts + o.counts)
        operator fun plus(s: Step) = Acc(ms + s.dtMs, km + s.km, counts + (s.counts ?: 0))
    }

    /**
     * One ride's (or several merged rides') sums per bucket. Mergeable, so the Analysis tab digests
     * each closed ride once and adds the digests up instead of holding every sample in memory.
     * Keys: ride mode, gear, index into [SPEED_BANDS] / [RPM_BANDS].
     */
    data class Partial(
        val rides: Int = 0,
        val total: Acc = Acc(),
        val idle: Acc = Acc(),
        val byMode: Map<Int, Acc> = emptyMap(),
        val byGear: Map<Int, Acc> = emptyMap(),
        val bySpeed: Map<Int, Acc> = emptyMap(),
        val byRpm: Map<Int, Acc> = emptyMap(),
    ) {
        operator fun plus(o: Partial) = Partial(
            rides + o.rides, total + o.total, idle + o.idle,
            byMode.merge(o.byMode), byGear.merge(o.byGear), bySpeed.merge(o.bySpeed), byRpm.merge(o.byRpm),
        )

        companion object {
            private fun Map<Int, Acc>.merge(o: Map<Int, Acc>): Map<Int, Acc> =
                (keys + o.keys).associateWith { (this[it] ?: Acc()) + (o[it] ?: Acc()) }

            private fun MutableMap<Int, Acc>.add(key: Int?, s: Step) {
                if (key != null) this[key] = (this[key] ?: Acc()) + s
            }

            /** One ride's steps; only steps with fuel data count. Mode includes idling: it's part of what a mode costs. */
            fun of(steps: List<Step>): Partial {
                val fuelled = steps.filter { it.counts != null }
                if (fuelled.isEmpty()) return Partial()
                var total = Acc()
                var idle = Acc()
                val mode = HashMap<Int, Acc>()
                val gear = HashMap<Int, Acc>()
                val speed = HashMap<Int, Acc>()
                val rpm = HashMap<Int, Acc>()
                for (s in fuelled) {
                    total += s
                    mode.add(s.mode, s)
                    if (s.idling) idle += s
                    if (s.moving) {
                        gear.add(s.gear, s)
                        speed.add(SPEED_BANDS.indexOfFirst { s.speed in it }.takeIf { it >= 0 }, s)
                        rpm.add(RPM_BANDS.indexOfFirst { s.rpm in it }.takeIf { it >= 0 }, s)
                    }
                }
                return Partial(1, total, idle, mode, gear, speed, rpm)
            }
        }
    }

    /** Test / one-shot entry: digests each ride's steps and reports on their sum. */
    fun analyse(stepsByRide: Map<Long, List<Step>>, ulPerCount: Double): Report =
        report(stepsByRide.values.map { Partial.of(it) }.fold(Partial()) { a, b -> a + b }, ulPerCount)

    fun overallKmpl(total: Acc, ulPerCount: Double): Double? {
        val litres = Mileage.litres(total.counts, ulPerCount)
        return if (litres > 0 && total.km >= MIN_KM) total.km / litres else null
    }

    fun rate(b: Bucket, overall: Double?): Rating? {
        val k = b.kmpl ?: return null
        val o = overall ?: return null
        return when {
            k >= o * GOOD_RATIO -> Rating.GOOD
            k <= o * COSTLY_RATIO -> Rating.COSTLY
            else -> Rating.OK
        }
    }

    /** Labelled groups (in the given order), each rated against [overall]; empty groups dropped. */
    fun groups(title: String, groups: List<Pair<String, Acc>>, ulPerCount: Double, overall: Double?): Breakdown =
        Breakdown(
            title,
            groups.map { (label, a) -> Bucket(label, a.ms / 1000.0, a.km, Mileage.litres(a.counts, ulPerCount)) }
                .filter { it.seconds > 0 }.map { Row(it, rate(it, overall)) },
        )

    fun report(p: Partial, ulPerCount: Double): Report {
        fun litres(a: Acc) = Mileage.litres(a.counts, ulPerCount)
        val totalLitres = litres(p.total)
        val overall = overallKmpl(p.total, ulPerCount)
        fun breakdown(title: String, m: Map<Int, Acc>, label: (Int) -> String) =
            groups(title, m.toSortedMap().map { (k, a) -> label(k) to a }, ulPerCount, overall)

        return Report(
            rides = p.rides,
            seconds = p.total.ms / 1000.0,
            km = p.total.km,
            litres = totalLitres,
            byMode = breakdown("Ride mode", p.byMode, ::modeLabel),
            byGear = breakdown("Gear (while moving)", p.byGear, ::gearLabel),
            bySpeed = breakdown("Speed (while moving)", p.bySpeed) { speedLabel(SPEED_BANDS[it]) },
            byRpm = breakdown("RPM (while moving)", p.byRpm) { rpmLabel(RPM_BANDS[it]) },
            idle = Idle(p.idle.ms / 1000.0, litres(p.idle), totalLitres),
        )
    }
}
