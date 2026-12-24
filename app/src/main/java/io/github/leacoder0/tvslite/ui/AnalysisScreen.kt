package io.github.leacoder0.tvslite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.analysis.Battery
import io.github.leacoder0.tvslite.analysis.DigestCache
import io.github.leacoder0.tvslite.analysis.FuelAnalysis
import io.github.leacoder0.tvslite.analysis.HabitCost
import io.github.leacoder0.tvslite.analysis.RiderProfile
import io.github.leacoder0.tvslite.analysis.RidingHabits
import io.github.leacoder0.tvslite.analysis.Trends
import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.Rides
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** Per-ride digests of the closed rides, shared by the Analysis and Rides tabs. */
internal val digests by lazy { DigestCache(Rides.store) }

/** Everything the Analysis tab shows, computed off the main thread from the closed rides. */
private class AnalysisData(
    val calibration: Mileage.Calibration,
    val fuel: FuelAnalysis.Report,
    val habits: RidingHabits.Counts,
    /** Per-ride scores, oldest first. */
    val scores: List<Int>,
    val trends: Trends.Report,
    val params: RiderProfile.Params,
    val model: HabitCost.Model,
)

private fun loadAnalysis(): AnalysisData {
    val store = Rides.store
    val refuels = store.refuels()
    val calibration = Mileage.calibrate(store.rides(), refuels)
    val snap = digests.snapshot()
    val all = snap.rides.sortedBy { it.ride.startMs }
    return AnalysisData(
        calibration,
        FuelAnalysis.report(all.map { it.fuel }.fold(FuelAnalysis.Partial()) { a, b -> a + b }, calibration.ulPerCount),
        all.map { it.habits }.fold(RidingHabits.Counts()) { a, b -> a + b },
        all.mapNotNull { snap.score(it) },
        Trends.report(all, refuels, calibration.ulPerCount, snap.model),
        snap.params,
        snap.model,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnalysisScreen(onOpenRide: (Long) -> Unit) {
    val version by Rides.store.changes.collectAsStateWithLifecycle()
    val data by produceState<AnalysisData?>(null, version) {
        value = withContext(Dispatchers.IO) { loadAnalysis() }
    }
    Scaffold(topBar = { TopAppBar(title = { Text("Analysis") }) }) { padding ->
        val d = data
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (d == null) return@LazyColumn
            if (d.fuel.kmpl == null) {
                item {
                    Text(
                        "Not enough ride data with fuel readings yet. Analysis starts after a few minutes of riding.",
                        Modifier.padding(vertical = 24.dp),
                    )
                }
                return@LazyColumn
            }
            item { Overview(d) }
            item { Highlights(d.fuel) }
            item { HabitsCard(d.habits, d.scores, d.model, d.calibration) }
            item { IdleCard(d.fuel.idle) }
            listOf(d.fuel.byMode, d.fuel.byGear, d.fuel.bySpeed, d.fuel.byRpm).forEach { b ->
                item(key = b.title) { BreakdownCard(b) }
            }
            item { RankedCard(d.trends, d.calibration, onOpenRide) }
            item { PeriodsCard("Mileage per tank", d.trends.tanks, "Log refuels to see each tank's mileage.") }
            item { PeriodsCard("Weekly", d.trends.weeks.takeLast(8).reversed(), null) }
            listOf(d.trends.byDay, d.trends.byTime).forEach { b -> item(key = b.title) { BreakdownCard(b) } }
            item { BatteryCard(d.trends.battery) }
            item { LearnedCard(d.params, d.model, d.habits, d.calibration) }
            item { Text(FOOTNOTE, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 16.dp)) }
        }
    }
}

private const val FOOTNOTE =
    "km/L per gear, speed and RPM uses the distance from the speed reading over each second and the " +
        "injection counter. Ratings compare each row with your overall km/L: Good is 10% or more better, " +
        "Costly 10% or more worse. \"Early\" rows have under 5 km or 10 min of data."

private fun kmpl(v: Double) = "%.1f km/L".format(Locale.ROOT, v)

@Composable
private fun Overview(d: AnalysisData) {
    val f = d.fuel
    Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Mileage", formatKmpl(f.kmpl, d.calibration))
                Stat("Rides", f.rides.toString())
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Distance", "%.1f km".format(Locale.ROOT, f.km))
                Stat("Engine time", formatDuration((f.seconds * 1000).toLong()))
                Stat("Fuel", "%.2f L".format(Locale.ROOT, f.litres))
            }
            if (!d.calibration.calibrated) {
                Text(
                    "Estimated: fill to a full tank twice (log both as full) to calibrate the fuel counter.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** A ride mode is only "best" against another mode with solid data. */
@Composable
private fun Highlights(f: FuelAnalysis.Report) {
    val lines = buildList {
        f.byGear.best?.let { add("Most efficient gear: ${it.label} (${kmpl(it.kmpl!!)})" + early(it)) }
        f.bySpeed.best?.let { add("Most efficient speed: ${it.label} (${kmpl(it.kmpl!!)})" + early(it)) }
        f.byRpm.best?.let { add("Most efficient RPM: ${it.label} (${kmpl(it.kmpl!!)})" + early(it)) }
        val solidModes = f.byMode.rows.map { it.bucket }.filter { it.kmpl != null && !it.early }
        if (solidModes.size >= 2) f.byMode.best?.let { add("Best ride mode for mileage: ${it.label} (${kmpl(it.kmpl!!)})") }
        else {
            val thin = f.byMode.rows.map { it.bucket }.filter { it.early }
                .joinToString { "${it.label} ${formatDuration((it.seconds * 1000).toLong())}" }
            add("Ride mode: not enough data to compare yet" + (if (thin.isNotEmpty()) " ($thin so far)" else "") + ". Ride 10+ min in each mode.")
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Highlights", fontWeight = FontWeight.SemiBold)
            lines.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/** Habits are listed worst first; habits that cost nothing are listed as good. */
@Composable
private fun HabitsCard(h: RidingHabits.Counts, scores: List<Int>, model: HabitCost.Model, calibration: Mileage.Calibration) {
    val penalties = h.penalties(model)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Riding habits", fontWeight = FontWeight.SemiBold)
            if (scores.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Stat("Average score", "${scores.average().toInt()} / 100")
                    Stat("Last ride", "${scores.last()}")
                    val recent = scores.takeLast(5)
                    Stat("Best", "${scores.max()}")
                    if (scores.size >= 10) Stat("Last 5 avg", "${recent.average().toInt()}")
                }
            }
            h.worst(model)?.let {
                Text("Change first: ${RidingHabits.tip(it)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            RidingHabits.Habit.entries.sortedByDescending { penalties.getValue(it) }.forEach { habit ->
                val rating = h.rating(habit, model)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(habit.title, style = MaterialTheme.typography.bodyMedium)
                        Text(h.amount(habit), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(costLine(h, habit, model, calibration), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(ratingLabel(rating), style = MaterialTheme.typography.labelMedium, color = ratingColor(rating))
                }
            }
            h.steadyCruiseShare?.let {
                val rating = when {
                    it >= 0.7 -> FuelAnalysis.Rating.GOOD
                    it >= 0.5 -> FuelAnalysis.Rating.OK
                    else -> FuelAnalysis.Rating.COSTLY
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Steady cruising", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "%.0f%% of riding above %d km/h at an even speed".format(Locale.ROOT, it * 100, RidingHabits.CRUISE_MIN_KMH),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(ratingLabel(rating), style = MaterialTheme.typography.labelMedium, color = ratingColor(rating))
                }
            }
        }
    }
}

/** "Cost you 42 mL (4% of fuel), measured" / "cost not measured yet". */
internal fun costLine(h: RidingHabits.Counts, habit: RidingHabits.Habit, model: HabitCost.Model, calibration: Mileage.Calibration): String {
    val litres = h.wastedLitres(habit, model, calibration.ulPerCount) ?: return "Cost not measured yet (needs more of this habit); estimated from time"
    val total = Mileage.litres(h.total.counts, calibration.ulPerCount)
    return "Cost you about %.0f mL (%.1f%% of fuel)".format(Locale.ROOT, litres * 1000, if (total > 0) 100 * litres / total else 0.0)
}

/** What the analysis learned from your rides: the thresholds and each habit's measured cost. */
@Composable
private fun LearnedCard(p: RiderProfile.Params, model: HabitCost.Model, h: RidingHabits.Counts, calibration: Mileage.Calibration) {
    fun s(x: RiderProfile.Setting, unit: String = "") = "${x.value}$unit" + if (x.learned) "" else " (default)"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Learned from your riding", fontWeight = FontWeight.SemiBold)
            Text(
                "Thresholds follow your own data and update as it grows. \"(default)\" means there isn't enough data yet.",
                style = MaterialTheme.typography.bodySmall,
            )
            val small = MaterialTheme.typography.bodyMedium
            Text("Throttle burst: a rise of ${s(p.burstRise)} within 2 s (your top 0.5%)", style = small)
            Text("Open throttle: ${s(p.openThrottle)} or more (your top 10%)", style = small)
            Text("RPM per km/h: " + p.rpmPerKmh.entries.joinToString(" · ") { (g, x) -> "$g: ${s(x)}" }, style = small)
            Text("Lugging under (your bottom 10%): " + p.lugRpm.entries.joinToString(" · ") { (g, x) -> "$g: ${s(x)}" }, style = small)
            Text("Over-revving from (your top 1%): " + p.overRevRpm.entries.joinToString(" · ") { (g, x) -> "$g: ${s(x)}" }, style = small)
            Text("Measured cost per habit", style = MaterialTheme.typography.labelMedium)
            RidingHabits.Habit.entries.forEach { habit ->
                val rate = when (habit) {
                    RidingHabits.Habit.LONG_IDLE -> "all fuel past the first minute"
                    RidingHabits.Habit.SHORT_TRIP -> model.shortExcessPerKm?.let { "+%.1f mL per km vs longer rides".format(Locale.ROOT, Mileage.litres(Math.round(it), calibration.ulPerCount) * 1000) }
                    else -> model.excessPerSecond[habit]?.let { "+%.2f mL per second vs normal riding at the same speed".format(Locale.ROOT, it * calibration.ulPerCount / 1000) }
                } ?: "not measured yet (${RidingHabits.dur(h.flaggedMs(habit))} so far, needs ${HabitCost.MIN_FLAGGED_S.toInt()} s)".let {
                    if (habit == RidingHabits.Habit.SHORT_TRIP) "not measured yet (needs ${HabitCost.MIN_RIDES} short and ${HabitCost.MIN_RIDES} longer rides)" else it
                }
                Text("${habit.title}: $rate", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun early(b: FuelAnalysis.Bucket) = if (b.early) " · early" else ""

@Composable
private fun IdleCard(idle: FuelAnalysis.Idle) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Idling", fontWeight = FontWeight.SemiBold)
            Text(
                "%s standing with the engine on · %.0f mL · %.0f%% of all fuel".format(
                    Locale.ROOT, formatDuration((idle.seconds * 1000).toLong()), idle.litres * 1000, idle.shareOfFuel * 100,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            idle.litresPerHour?.let {
                Text("Idling burns about %.2f L per hour.".format(Locale.ROOT, it), style = MaterialTheme.typography.bodySmall)
            }
            val verdict = when {
                idle.shareOfFuel >= 0.10 -> "Costly: switch off at long stops (over a minute)."
                idle.shareOfFuel >= 0.05 -> "OK, but long stops with the engine on add up."
                else -> "Good: little fuel lost to idling."
            }
            Text(verdict, style = MaterialTheme.typography.bodySmall, color = ratingColor(
                when {
                    idle.shareOfFuel >= 0.10 -> FuelAnalysis.Rating.COSTLY
                    idle.shareOfFuel >= 0.05 -> FuelAnalysis.Rating.OK
                    else -> FuelAnalysis.Rating.GOOD
                },
            ))
        }
    }
}

@Composable
private fun RankedCard(t: Trends.Report, calibration: Mileage.Calibration, onOpenRide: (Long) -> Unit) {
    if (t.best.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Best and worst rides", fontWeight = FontWeight.SemiBold)
            Text(
                "Rides of %.0f km or more, by their own km/L. Tap one to open it.".format(Locale.ROOT, Trends.RANKED_MIN_KM),
                style = MaterialTheme.typography.bodySmall,
            )
            t.best.forEach { RankedRow(it, FuelAnalysis.Rating.GOOD, calibration, onOpenRide) }
            t.worst.forEach { RankedRow(it, FuelAnalysis.Rating.COSTLY, calibration, onOpenRide) }
        }
    }
}

@Composable
private fun RankedRow(r: Trends.Ranked, rating: FuelAnalysis.Rating, calibration: Mileage.Calibration, onOpenRide: (Long) -> Unit) {
    val ride = r.digest.ride
    Column(Modifier.fillMaxWidth().clickable { onOpenRide(ride.id) }.padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "${if (rating == FuelAnalysis.Rating.GOOD) "Best" else "Worst"}: ${formatDateTime(ride.startMs)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(formatKmpl(r.kmpl, calibration).substringBefore(" ("), color = ratingColor(rating), style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            if (r.reasons.isEmpty()) "%.1f km · nothing unusual about this ride".format(Locale.ROOT, ride.distanceKm)
            else "%.1f km · %s".format(Locale.ROOT, ride.distanceKm, r.reasons.joinToString("; ")),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PeriodsCard(title: String, periods: List<Trends.Period>, empty: String?) {
    if (periods.isEmpty() && empty == null) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (periods.isEmpty() && empty != null) Text(empty, style = MaterialTheme.typography.bodySmall)
            periods.forEach { p ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "%d ride%s · %.1f km".format(Locale.ROOT, p.rides, if (p.rides == 1) "" else "s", p.km) +
                                (p.score?.let { " · score $it" } ?: ""),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(p.kmpl?.let(::kmpl) ?: "—", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun BatteryCard(h: Battery.Health?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Battery and charging", fontWeight = FontWeight.SemiBold)
            if (h == null) {
                Text("No reading yet: needs half a minute above ${Battery.CHARGING_RPM} rpm in a ride.", style = MaterialTheme.typography.bodySmall)
                return@Column
            }
            Text(
                "Charging voltage: %.1f V (last %d rides, above %d rpm)".format(
                    Locale.ROOT, h.latestV, minOf(Battery.DRIFT_RIDES, h.rides.size), Battery.CHARGING_RPM,
                ) + (h.firstV?.let { " · first rides %.1f V".format(Locale.ROOT, it) } ?: ""),
                style = MaterialTheme.typography.bodyMedium,
            )
            val (text, rating) = when (h.status) {
                Battery.Status.OK -> "Good: the charging system is holding a healthy voltage." to FuelAnalysis.Rating.GOOD
                Battery.Status.LOW -> "Low: under %.1f V while riding means weak charging. Have the battery and regulator checked.".format(Locale.ROOT, Battery.LOW_V) to FuelAnalysis.Rating.COSTLY
                Battery.Status.HIGH -> "High: over %.1f V points to a regulator fault (overcharging). Have it checked.".format(Locale.ROOT, Battery.HIGH_V) to FuelAnalysis.Rating.COSTLY
                Battery.Status.DROPPING -> "Dropping: %.1f V lower than in your first rides. Worth a check at the next service.".format(Locale.ROOT, h.firstV!! - h.latestV) to FuelAnalysis.Rating.OK
            }
            Text(text, style = MaterialTheme.typography.bodySmall, color = ratingColor(rating))
        }
    }
}

@Composable
internal fun ratingColor(r: FuelAnalysis.Rating?): Color = when (r) {
    FuelAnalysis.Rating.GOOD -> Color(0xFF2E9E4F)
    FuelAnalysis.Rating.COSTLY -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

internal fun ratingLabel(r: FuelAnalysis.Rating?): String = when (r) {
    FuelAnalysis.Rating.GOOD -> "Good"
    FuelAnalysis.Rating.OK -> "OK"
    FuelAnalysis.Rating.COSTLY -> "Costly"
    null -> "—"
}

@Composable
private fun BreakdownCard(b: FuelAnalysis.Breakdown) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(b.title, fontWeight = FontWeight.SemiBold)
            b.rows.forEach { row ->
                val k = row.bucket
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(k.label, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "%s · %.1f km%s".format(Locale.ROOT, formatDuration((k.seconds * 1000).toLong()), k.km, early(k)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(k.kmpl?.let(::kmpl) ?: "too little data", style = MaterialTheme.typography.bodyMedium)
                        if (row.rating != null) {
                            Text(ratingLabel(row.rating), style = MaterialTheme.typography.labelMedium, color = ratingColor(row.rating))
                        }
                    }
                }
            }
        }
    }
}
