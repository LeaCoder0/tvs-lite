package io.github.leacoder0.tvslite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.analysis.HabitCost
import io.github.leacoder0.tvslite.analysis.RidingHabits
import io.github.leacoder0.tvslite.analysis.Steps
import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.RideAggregate
import io.github.leacoder0.tvslite.data.Rides
import io.github.leacoder0.tvslite.data.SampleRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private class RideDetail(
    val ride: RideAggregate?,
    val samples: List<SampleRow>,
    val calibration: Mileage.Calibration,
    val habits: RidingHabits.Counts?,
    val model: HabitCost.Model,
)

/**
 * A closed ride's habits come from the analysis pass; an open one is counted with its
 * thresholds. Delete is disabled while recording: the recorder still writes to an open ride, so
 * it can be deleted once it has ended.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RideDetailScreen(rideId: Long, onBack: () -> Unit) {
    val version by Rides.store.changes.collectAsStateWithLifecycle()
    val detail by produceState<RideDetail?>(null, rideId, version) {
        value = withContext(Dispatchers.IO) {
            val store = Rides.store
            val ride = store.ride(rideId)
            val samples = store.samples(rideId)
            val snap = digests.snapshot()
            val habits = ride?.let { r ->
                snap.rides.firstOrNull { it.ride.id == r.id }?.habits ?: RidingHabits.of(Steps.of(samples), r.distanceKm, snap.params)
            }
            RideDetail(ride, samples, Mileage.calibrate(store.rides(), store.refuels()), habits, snap.model)
        }
    }
    val activeId by Rides.activeRideId.collectAsStateWithLifecycle()
    val recording = activeId == rideId
    var confirmDelete by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(detail?.ride?.let { formatDateTime(it.startMs) } ?: "Ride") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            val file = withContext(Dispatchers.IO) { Rides.exportRideCsv(context, rideId) }
                            shareCsv(context, file, "Export ride samples (CSV)")
                        }
                    }) { Icon(Icons.Filled.Share, "Export samples (CSV)") }
                    IconButton(onClick = { confirmDelete = true }, enabled = !recording) {
                        Icon(Icons.Filled.Delete, "Delete ride")
                    }
                },
            )
        },
    ) { padding ->
        val d = detail
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
            when {
                d == null -> Text("Loading…", Modifier.padding(16.dp))
                d.ride == null -> Text("This ride no longer exists.", Modifier.padding(16.dp))
                else -> {
                    Summary(d.ride, recording, d.calibration)
                    d.habits?.let { RideScoreCard(it, d.model, d.calibration) }
                    ChartCard("Speed (km/h)", d.samples, MaterialTheme.colorScheme.primary) { it.speed }
                    ChartCard("RPM", d.samples, MaterialTheme.colorScheme.tertiary) { it.rpm }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this ride?") },
            text = { Text("The summary, samples and raw frames of this ride are removed permanently.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        withContext(Dispatchers.IO) { Rides.store.deleteRide(rideId) }
                        onBack()
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** The ride's 0–100 score, the habits that cost points and the one tip to act on. */
@Composable
private fun RideScoreCard(h: RidingHabits.Counts, model: HabitCost.Model, calibration: Mileage.Calibration) {
    val score = h.score(model) ?: return
    val costly = h.penalties(model).filterValues { it >= RidingHabits.TIP_MIN_PENALTY }.entries.sortedByDescending { it.value }
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Riding score", "$score / 100")
                h.steadyCruiseShare?.let { Stat("Steady cruising", "%.0f%%".format(Locale.ROOT, it * 100)) }
            }
            if (costly.isEmpty()) Text("Smooth, efficient ride: nothing to change.", style = MaterialTheme.typography.bodyMedium)
            costly.forEach { (habit, points) ->
                Text(
                    "−%.0f  %s: %s".format(Locale.ROOT, points, habit.title, h.amount(habit)),
                    style = MaterialTheme.typography.bodySmall,
                    color = ratingColor(h.rating(habit, model)),
                )
                Text(costLine(h, habit, model, calibration), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            h.worst(model)?.let { Text("Tip: ${RidingHabits.tip(it)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
        }
    }
}

/**
 * - Fuel reading: the 0x10[6] reading's unit is unconfirmed (litres?), so no "%"; the values
 *   are medians of the first / last 10 s.
 * - Mode values 2 / 3 = Sport / Rain are inferred, not yet confirmed on the bike.
 */
@Composable
private fun Summary(r: RideAggregate, recording: Boolean, calibration: Mileage.Calibration) {
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val status = when {
                recording -> "recording"
                r.isOpen -> "unfinished"
                else -> "ended: ${r.endReason}"
            }
            Text("${formatDateTime(r.startMs)} → ${formatDateTime(r.endMs).substringAfter(", ")}  ($status)")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Distance", "%.1f km".format(Locale.ROOT, r.distanceKm))
                Stat("Duration", formatDuration(r.durationMs))
                Stat("Moving", formatDuration(r.movingMs))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Avg moving", "%.1f km/h".format(Locale.ROOT, r.avgMovingSpeed))
                Stat("Top speed", "${r.maxSpeed} km/h")
                Stat("Max RPM", r.maxRpm.toString())
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Mileage", formatKmpl(Mileage.kmpl(r, calibration.ulPerCount), calibration))
                Stat(
                    "Fuel used",
                    r.fuelCounts?.takeIf { it > 0 }
                        ?.let { "%.1f mL".format(Locale.ROOT, Mileage.litres(it, calibration.ulPerCount) * 1000) } ?: "—",
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Fuel reading", "${r.fuelStartPct ?: "—"} → ${r.fuelEndPct ?: "—"}")
                Stat("Odometer", r.startOdoKm?.let { "%.1f km".format(Locale.ROOT, it) } ?: "—")
            }
            Text("Time per ride mode", style = MaterialTheme.typography.labelMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Urban", formatDuration(r.urbanMs))
                Stat("Sport?", formatDuration(r.sportMs))
                Stat("Rain?", formatDuration(r.rainMs))
                if (r.otherMs > 0) Stat("Other", formatDuration(r.otherMs))
            }
        }
    }
}

/** Line chart over time; gaps longer than 5 s (link drops) break the line. */
@Composable
private fun ChartCard(title: String, samples: List<SampleRow>, color: Color, value: (SampleRow) -> Int?) {
    val points = remember(samples) { samples.mapNotNull { s -> value(s)?.let { s.tMs to it.toFloat() } } }
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            val maxV = points.maxOfOrNull { it.second } ?: 0f
            Text("$title · max ${maxV.toInt()}", style = MaterialTheme.typography.labelLarge)
            if (points.size < 2) {
                Text("No samples", Modifier.padding(vertical = 24.dp))
                return@Column
            }
            val grid = MaterialTheme.colorScheme.outlineVariant
            Canvas(Modifier.fillMaxWidth().height(160.dp).padding(top = 8.dp)) {
                val t0 = points.first().first
                val span = (points.last().first - t0).coerceAtLeast(1L).toFloat()
                val top = if (maxV > 0f) maxV * 1.1f else 1f
                fun x(t: Long) = (t - t0) / span * size.width
                fun y(v: Float) = size.height - v / top * size.height
                for (i in 0..4) {
                    val gy = size.height * i / 4f
                    drawLine(grid, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
                }
                val path = Path()
                var prevT: Long? = null
                for ((t, v) in points) {
                    if (prevT == null || t - prevT > 5_000) path.moveTo(x(t), y(v)) else path.lineTo(x(t), y(v))
                    prevT = t
                }
                drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatDateTime(points.first().first).substringAfter(", "), style = MaterialTheme.typography.bodySmall)
                Text(formatDateTime(points.last().first).substringAfter(", "), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
