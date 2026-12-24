package io.github.leacoder0.tvslite.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.RefuelRow
import io.github.leacoder0.tvslite.data.RideAggregate
import io.github.leacoder0.tvslite.data.RideGaps
import io.github.leacoder0.tvslite.data.Rides
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RidesScreen(onOpenRide: (Long) -> Unit) {
    val version by Rides.store.changes.collectAsStateWithLifecycle()
    val data by produceState<RidesData?>(null, version) {
        value = withContext(Dispatchers.IO) {
            RidesData(Rides.store.rides(), Rides.store.refuels(), digests.snapshot().let { s -> s.rides.associate { it.ride.id to s.score(it) } })
        }
    }
    val rides = data?.rides
    val refuels = data?.refuels.orEmpty()
    val prompt = rememberRefuelPrompt()
    var logRefuel by remember { mutableStateOf(false) }
    val activeId by Rides.activeRideId.collectAsStateWithLifecycle()
    val keepRaw by Rides.keepRawFrames.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Rides") },
                actions = {
                    IconButton(onClick = {
                        scope.launch {
                            val file = withContext(Dispatchers.IO) { Rides.exportAllRidesCsv(context) }
                            shareCsv(context, file, "Export all rides (CSV)")
                        }
                    }) { Icon(Icons.Filled.Share, "Export all rides (CSV)") }
                },
            )
        },
    ) { padding ->
        val list = rides.orEmpty()
        val calibration = remember(list, refuels) { Mileage.calibrate(list, refuels) }
        val gaps = remember(list) { RideGaps.find(list) }
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            if (prompt != null) item(key = "prompt") { RefuelPromptCard(prompt) }
            item { Totals(list, calibration, gaps) }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { logRefuel = true }) { Text("+ Log refuel") }
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Keep raw bike frames")
                        Text(
                            "Stores every RX/TX frame while the bike is connected, until it disconnects (kept 1 year; about 1 MB per hour)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = keepRaw, onCheckedChange = Rides::setKeepRawFrames)
                }
                HorizontalDivider()
            }
            if (rides != null && list.isEmpty()) {
                item {
                    Text(
                        "No rides yet. A ride starts when the engine runs or the bike moves while connected.",
                        Modifier.padding(vertical = 24.dp),
                    )
                }
            }
            val entries = list.map { HistoryEntry.RideEntry(it) } + refuels.map { HistoryEntry.RefuelEntry(it) } +
                gaps.map { HistoryEntry.GapEntry(it) }
            items(entries.sortedWith(compareByDescending<HistoryEntry> { it.atMs }.thenBy { it.order }), key = { it.key }) { e ->
                when (e) {
                    is HistoryEntry.RideEntry ->
                        RideRow(e.ride, calibration, data?.scores?.get(e.ride.id), recording = e.ride.id == activeId) { onOpenRide(e.ride.id) }
                    is HistoryEntry.RefuelEntry -> RefuelMarker(e.refuel)
                    is HistoryEntry.GapEntry -> GapMarker(e.gap)
                }
            }
        }
    }
    if (logRefuel) LogRefuelDialog(onDismiss = { logRefuel = false })
}

private class RidesData(val rides: List<RideAggregate>, val refuels: List<RefuelRow>, val scores: Map<Long, Int?>)

/** History list entry. Sorted newest first; a refuel or gap sits below the ride it preceded (same time: the ride first). */
private sealed class HistoryEntry(val atMs: Long, val order: Int, val key: String) {
    class RideEntry(val ride: RideAggregate) : HistoryEntry(ride.startMs, 0, "ride-${ride.id}")
    class RefuelEntry(val refuel: RefuelRow) : HistoryEntry(refuel.atMs, 1, "refuel-${refuel.id}")
    class GapEntry(val gap: RideGaps.Gap) : HistoryEntry(gap.toMs, 2, "gap-${gap.beforeRideId}")
}

/** Riding the phone didn't see: the odometer moved between two rides. */
@Composable
private fun GapMarker(g: RideGaps.Gap) {
    Text(
        "%.1f km not recorded (ridden without the phone)".format(Locale.ROOT, g.km),
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
    HorizontalDivider()
}

/** "43.7 km/L (estimated)": estimated until a full-to-full refuel pair calibrated the counter. */
internal fun formatKmpl(kmpl: Double?, calibration: Mileage.Calibration): String =
    kmpl?.let { "%.1f km/L (%s)".format(Locale.ROOT, it, if (calibration.calibrated) "calibrated" else "estimated") } ?: "—"

/** The "L per fuel unit" part cross-checks the 0x10[6] unit: ~1.00 at every fill would mean it reads litres. */
@Composable
private fun RefuelMarker(r: RefuelRow) {
    val parts = buildList {
        add(
            when {
                r.litres != null -> "%.1f L".format(Locale.ROOT, r.litres) + if (r.fullTank == true) " · full tank" else ""
                r.skipped -> "litres skipped"
                else -> "litres not logged"
            },
        )
        if (r.fuelBefore != null && r.fuelAfter != null) add("fuel ${r.fuelBefore} → ${r.fuelAfter}")
        Mileage.litresPerReadingUnit(r)?.let { add("%.2f L per fuel unit".format(Locale.ROOT, it)) }
    }
    Text(
        "Refuel" + (if (r.rideIdAfter == null) " (logged)" else "") + " · " + parts.joinToString(" · "),
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary,
    )
    HorizontalDivider()
}

/**
 * Mileage is distance-weighted over the rides with counter data. No range estimate: the unit of
 * the fuel reading is unconfirmed (Mileage.rangeKm stays unused until it is).
 */
@Composable
private fun Totals(rides: List<RideAggregate>, calibration: Mileage.Calibration, gaps: List<RideGaps.Gap>) {
    val fuel = Mileage.total(rides, calibration.ulPerCount)
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Rides", rides.size.toString())
                Stat("Distance", "%.1f km".format(Locale.ROOT, rides.sumOf { it.distanceKm }))
                Stat("Riding time", formatDuration(rides.sumOf { it.movingMs }))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Mileage", formatKmpl(fuel.kmpl, calibration))
                Stat("Fuel used", "%.0f mL".format(Locale.ROOT, fuel.litres * 1000))
            }
            if (gaps.isNotEmpty()) {
                Text(
                    "%.1f km on the odometer wasn't recorded (%d gap%s between rides)".format(
                        Locale.ROOT, gaps.sumOf { it.km }, gaps.size, if (gaps.size == 1) "" else "s",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
internal fun Stat(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun RideRow(r: RideAggregate, calibration: Mileage.Calibration, score: Int?, recording: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp)) {
        Text(
            formatDateTime(r.startMs) + when {
                recording -> "  · recording"
                r.isOpen -> "  · unfinished"
                else -> ""
            },
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "%.1f km · %s · top %d km/h".format(Locale.ROOT, r.distanceKm, formatDuration(r.durationMs), r.maxSpeed) +
                (Mileage.kmpl(r, calibration.ulPerCount)?.let { " · %.1f km/L".format(Locale.ROOT, it) } ?: "") +
                (score?.let { " · score $it" } ?: ""),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    HorizontalDivider()
}

private val dateTimeFmt = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm").withZone(ZoneId.systemDefault())
internal fun formatDateTime(ms: Long): String = dateTimeFmt.format(Instant.ofEpochMilli(ms))

internal fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return when {
        s >= 3600 -> "%d h %02d min".format(s / 3600, s % 3600 / 60)
        s >= 60 -> "%d min %02d s".format(s / 60, s % 60)
        else -> "$s s"
    }
}

/** Shares a CSV through the FileProvider with authority "<applicationId>.logs" (cache-path "exports"). */
internal fun shareCsv(context: Context, file: File, title: String) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: IllegalArgumentException) {
        Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
    }
}
