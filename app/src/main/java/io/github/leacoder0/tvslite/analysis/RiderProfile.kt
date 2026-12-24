package io.github.leacoder0.tvslite.analysis

import kotlin.math.roundToInt

/**
 * What the analysis learns about how you ride: the habit thresholds come from your own data
 * instead of fixed numbers. Pure.
 *
 * Each closed ride contributes threshold-free histograms ([Data], mergeable and cached per ride);
 * [learn] turns their sum into [Params]. Every learned value needs a minimum amount of data,
 * stays within guard rails, and is rounded so it doesn't move with every ride (the per-ride habit
 * counts are rebuilt only when a value changes). Without enough data the fixed default is used.
 */
object RiderProfile {
    /** Below this the 2 s throttle rise (or anything else) isn't learned. */
    const val MIN_RISES = 3_000L
    const val MIN_RATIO_SAMPLES = 60L
    const val MIN_GEAR_SAMPLES = 300L
    const val MIN_THROTTLE_SAMPLES = 600L
    /** Ratios are taken from steps at this speed or faster (slow steps are clutch slip). */
    const val RATIO_MIN_KMH = 10

    const val BURST_PERCENTILE = 0.995
    const val LUG_PERCENTILE = 0.10
    const val OVER_REV_PERCENTILE = 0.99
    const val OPEN_THROTTLE_PERCENTILE = 0.90

    val BURST_RANGE = 40..150
    val LUG_RANGE = 1500..3000
    val OVER_REV_RANGE = 6500..9000
    val OPEN_THROTTLE_RANGE = 20..120
    val GEARS = 1..5
    val LUG_GEARS = 3..5

    /** Fixed defaults: (gear ratios measured on one RTR 160 4V, thresholds by judgement). */
    const val DEFAULT_BURST = 80
    const val DEFAULT_LUG_RPM = 2500
    const val DEFAULT_OVER_REV_RPM = 7000
    const val DEFAULT_OPEN_THROTTLE = 40
    val DEFAULT_RPM_PER_KMH = mapOf(1 to 239, 2 to 161, 3 to 116, 4 to 91, 5 to 76)

    /** Counts per integer bin. Immutable, mergeable. */
    data class Histogram(val bins: Map<Int, Long> = emptyMap()) {
        val total: Long get() = bins.values.sum()

        operator fun plus(o: Histogram) = Histogram((bins.keys + o.bins.keys).associateWith { (bins[it] ?: 0) + (o.bins[it] ?: 0) })

        /** The smallest bin at or below which at least [q] of the counts fall; null when empty. */
        fun percentile(q: Double): Int? {
            val n = total
            if (n == 0L) return null
            val target = q * n
            var seen = 0L
            for (k in bins.keys.sorted()) {
                seen += bins.getValue(k)
                if (seen >= target) return k
            }
            return bins.keys.max()
        }

        class Builder {
            private val m = HashMap<Int, Long>()
            fun add(bin: Int) { m[bin] = (m[bin] ?: 0) + 1 }
            fun build() = Histogram(m)
        }
    }

    /** One ride's (or several rides') distributions. Gear keys are 1..5. */
    data class Data(
        /** Per step: throttle minus the lowest throttle of the last [RidingHabits.BURST_WINDOW_MS]. */
        val rises: Histogram = Histogram(),
        /** Throttle while moving. */
        val throttle: Histogram = Histogram(),
        /** rpm ÷ km/h while moving at [RATIO_MIN_KMH]+, per gear. */
        val ratio: Map<Int, Histogram> = emptyMap(),
        /** rpm ÷ 100 while moving, per gear. */
        val rpm: Map<Int, Histogram> = emptyMap(),
    ) {
        operator fun plus(o: Data) = Data(rises + o.rises, throttle + o.throttle, ratio.merge(o.ratio), rpm.merge(o.rpm))

        private fun Map<Int, Histogram>.merge(o: Map<Int, Histogram>) =
            (keys + o.keys).associateWith { (this[it] ?: Histogram()) + (o[it] ?: Histogram()) }

        companion object {
            fun of(steps: List<Step>): Data {
                val rises = Histogram.Builder()
                val throttle = Histogram.Builder()
                val ratio = HashMap<Int, Histogram.Builder>()
                val rpm = HashMap<Int, Histogram.Builder>()
                val window = ArrayDeque<Step>()
                for (s in steps) {
                    window.addLast(s)
                    while (s.tMs - window.first().tMs > RidingHabits.BURST_WINDOW_MS) window.removeFirst()
                    s.throttle?.let { t -> rises.add(t - window.minOf { it.throttle ?: t }) }
                    if (!s.moving) continue
                    s.throttle?.let { throttle.add(it) }
                    val g = s.gear?.takeIf { it in GEARS } ?: continue
                    rpm.getOrPut(g) { Histogram.Builder() }.add(s.rpm / 100)
                    if (s.speed >= RATIO_MIN_KMH) ratio.getOrPut(g) { Histogram.Builder() }.add((s.rpm.toDouble() / s.speed).roundToInt())
                }
                return Data(rises.build(), throttle.build(), ratio.mapValues { it.value.build() }, rpm.mapValues { it.value.build() })
            }
        }
    }

    /** A threshold and whether it came from your data (true) or the fixed default. */
    data class Setting(val value: Int, val learned: Boolean)

    data class Params(
        val burstRise: Setting,
        val openThrottle: Setting,
        /** rpm per km/h, gears 1..5. */
        val rpmPerKmh: Map<Int, Setting>,
        /** Lugging below this rpm, gears 3..5. */
        val lugRpm: Map<Int, Setting>,
        /** Over-revving at this rpm or more, gears 1..5 (any other gear: the default). */
        val overRevRpm: Map<Int, Setting>,
    ) {
        fun overRev(gear: Int?): Int = gear?.let { overRevRpm[it]?.value } ?: DEFAULT_OVER_REV_RPM
        fun lug(gear: Int): Int? = lugRpm[gear]?.value
        fun ratio(gear: Int): Int? = rpmPerKmh[gear]?.value
    }

    /** The fixed defaults (no data). */
    val DEFAULTS = learn(Data())

    private fun Int.roundTo(step: Int) = ((this.toDouble() / step).roundToInt() * step)

    fun learn(d: Data): Params {
        fun setting(h: Histogram?, min: Long, q: Double, default: Int, range: IntRange, scale: Int = 1, step: Int = 1): Setting {
            val p = h?.takeIf { it.total >= min }?.percentile(q) ?: return Setting(default, false)
            return Setting((p * scale).coerceIn(range).roundTo(step).coerceIn(range), true)
        }
        return Params(
            burstRise = setting(d.rises, MIN_RISES, BURST_PERCENTILE, DEFAULT_BURST, BURST_RANGE, step = 5),
            openThrottle = setting(d.throttle, MIN_THROTTLE_SAMPLES, OPEN_THROTTLE_PERCENTILE, DEFAULT_OPEN_THROTTLE, OPEN_THROTTLE_RANGE, step = 5),
            rpmPerKmh = GEARS.associateWith { g ->
                setting(d.ratio[g], MIN_RATIO_SAMPLES, 0.5, DEFAULT_RPM_PER_KMH.getValue(g), 30..400)
            },
            lugRpm = LUG_GEARS.associateWith { g ->
                setting(d.rpm[g], MIN_GEAR_SAMPLES, LUG_PERCENTILE, DEFAULT_LUG_RPM, LUG_RANGE, scale = 100, step = 100)
            },
            overRevRpm = GEARS.associateWith { g ->
                setting(d.rpm[g], MIN_GEAR_SAMPLES, OVER_REV_PERCENTILE, DEFAULT_OVER_REV_RPM, OVER_REV_RANGE, scale = 100, step = 100)
            },
        )
    }
}
