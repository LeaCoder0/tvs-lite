package io.github.leacoder0.tvslite.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.data.SettingsHistoryRow
import io.github.leacoder0.tvslite.settings.BikeSettings
import io.github.leacoder0.tvslite.settings.BikeTimer
import io.github.leacoder0.tvslite.settings.Overspeed
import io.github.leacoder0.tvslite.settings.TimerApplyGate
import io.github.leacoder0.tvslite.settings.TimerWrite
import io.github.leacoder0.tvslite.settings.isLive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun secondsText(v: Float): String = if (v % 1f == 0f) "${v.toInt()} s" else "$v s"

/** One user action on the card waiting for its confirmation dialog. */
private class PendingAction(val title: String, val message: String, val onConfirm: () -> Unit, val onCancel: () -> Unit = {})

/**
 * Overspeed alert + the two experimental `5B 73` timers + write history.
 * Collapsed by default; every change to the bike's settings is confirmed in a dialog first.
 * Whether a write can be applied is re-evaluated on every state change (each RX frame updates
 * lastFrameAt) and when a cooldown ends.
 */
@Composable
fun BikeSettingsCard(state: BikeState) {
    val overspeed by BikeSettings.overspeed.collectAsStateWithLifecycle()
    val applied by BikeSettings.applied.collectAsStateWithLifecycle()
    var cooldownTick by remember { mutableIntStateOf(0) }
    val live = isLive(state, System.currentTimeMillis())
    val cooldownLeft = remember(cooldownTick, state) { BikeSettings.cooldownRemainingMs() }
    val canApply = live && cooldownLeft == 0L
    LaunchedEffect(cooldownTick) {
        val left = BikeSettings.cooldownRemainingMs()
        if (left > 0) {
            delay(left + 50)
            cooldownTick++
        }
    }
    var confirm by remember { mutableStateOf<TimerWrite?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingAction?>(null) }
    val context = LocalContext.current

    confirm?.let { w ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("${w.timer.label}: ${w.seconds} s") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Experimental: TVS doesn't offer this for the RTR 160 4V. This writes a stored value " +
                            "to the bike and can't be read back. Send ${w.seconds} s?",
                    )
                    Text("Frame (before XOR): ${w.hex}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    val msg = when (val d = BikeSettings.applyTimer(w.timer, w.seconds.toFloat())) {
                        is TimerApplyGate.Decision.Sent -> "Sent once. Frames for 15 s are kept as evidence."
                        TimerApplyGate.Decision.NotLive -> "Not sent: the bike is not connected with live data."
                        is TimerApplyGate.Decision.CoolingDown -> "Not sent: wait ${(d.remainingMs + 999) / 1000} s."
                    }
                    cooldownTick++
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }

    pending?.let { p ->
        AlertDialog(
            onDismissRequest = { pending = null; p.onCancel() },
            title = { Text(p.title) },
            text = { Text(p.message) },
            confirmButton = { TextButton(onClick = { pending = null; p.onConfirm() }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { pending = null; p.onCancel() }) { Text("Cancel") } },
        )
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Bike settings", fontWeight = FontWeight.SemiBold)
                    if (!expanded) {
                        Text(
                            if (overspeed.enabled) "Overspeed alert at ${overspeed.limitKmh} km/h" else "Overspeed alert off",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                )
            }
            if (!expanded) return@Column
            OverspeedRow(overspeed.enabled, overspeed.limitKmh) { pending = it }
            HorizontalDivider()
            Text(
                "Experimental timers: the stock app has these only for other TVS models. Apply works only " +
                    "while connected with live data, sends one frame per confirmation, then waits 3 s.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            BikeTimer.entries.forEach { t ->
                TimerRow(t, applied[t], canApply) { confirm = it }
            }
            if (!live) Text("Connect to the bike (live data) to apply.", style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "Hide history" else "History") }
            if (showHistory) HistoryList()
        }
    }
}

@Composable
private fun OverspeedRow(enabled: Boolean, limitKmh: Int, onConfirm: (PendingAction) -> Unit) {
    var dragging by remember(limitKmh) { mutableFloatStateOf(limitKmh.toFloat()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Overspeed alert", style = MaterialTheme.typography.bodyLarge)
            Text(
                if (enabled) "Limit sent to the cluster every 2 s: ${Overspeed.snapUi(dragging.toInt())} km/h"
                else "Off (the cluster gets the stock 120 km/h)",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(checked = enabled, onCheckedChange = { on ->
            onConfirm(
                PendingAction(
                    title = if (on) "Turn on the overspeed alert?" else "Turn off the overspeed alert?",
                    message = if (on) "The cluster will warn above ${Overspeed.snapUi(limitKmh)} km/h." else "The cluster goes back to the stock 120 km/h.",
                    onConfirm = { BikeSettings.setOverspeed(on, limitKmh) },
                ),
            )
        })
    }
    if (enabled) {
        Slider(
            value = dragging,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                val kmh = Overspeed.snapUi(dragging.toInt())
                if (kmh == Overspeed.snapUi(limitKmh)) return@Slider
                onConfirm(
                    PendingAction(
                        title = "Set the overspeed limit to $kmh km/h?",
                        message = "The cluster will warn above $kmh km/h (now ${Overspeed.snapUi(limitKmh)} km/h).",
                        onConfirm = { BikeSettings.setOverspeed(true, dragging.toInt()) },
                        onCancel = { dragging = limitKmh.toFloat() },
                    ),
                )
            },
            valueRange = Overspeed.UI_MIN.toFloat()..Overspeed.UI_MAX.toFloat(),
            steps = (Overspeed.UI_MAX - Overspeed.UI_MIN) / Overspeed.UI_STEP - 1,
        )
    }
}

@Composable
private fun TimerRow(t: BikeTimer, appliedSeconds: Int?, canApply: Boolean, onConfirm: (TimerWrite) -> Unit) {
    var value by remember { mutableFloatStateOf(appliedSeconds?.toFloat() ?: t.stockDefault) }
    val snapped = t.snap(value)
    val sent = t.wireSeconds(snapped)
    Column {
        Text("${t.label} (experimental)", style = MaterialTheme.typography.bodyLarge)
        Text(
            buildString {
                append(secondsText(snapped))
                if (sent.toFloat() != snapped) append(" (sent as $sent s, stock rounding)")
                append(" · last applied by TVS Lite: ")
                append(appliedSeconds?.let { "$it s" } ?: "unknown")
            },
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = snapped,
            onValueChange = { value = t.snap(it) },
            valueRange = t.min..t.max,
            steps = t.sliderSteps,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = canApply, onClick = { onConfirm(t.write(snapped)) }) { Text("Apply") }
            TextButton(enabled = canApply, onClick = { onConfirm(t.write(t.stockDefault)) }) {
                Text("Restore stock default (${secondsText(t.stockDefault)})")
            }
        }
    }
}

@Composable
private fun HistoryList() {
    val changes by BikeSettings.historyChanges.collectAsStateWithLifecycle()
    val rows by produceState(emptyList<SettingsHistoryRow>(), changes) {
        value = withContext(Dispatchers.IO) { BikeSettings.historyRows() }
    }
    if (rows.isEmpty()) {
        Text("No settings written yet.", style = MaterialTheme.typography.bodySmall)
        return
    }
    rows.forEach { r ->
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            val label = BikeTimer.byKey(r.setting)?.label ?: r.setting
            Text("${BikeRepository.formatTime(r.tMs)} · $label: ${r.oldValue} → ${r.newValue}", style = MaterialTheme.typography.bodyMedium)
            Text(r.result ?: "pending", style = MaterialTheme.typography.bodySmall)
            Text(
                r.unknownRx?.let { "Unknown RX frames after the write: $it" }
                    ?: (r.capturedFrames?.let { "No unknown RX frames; $it frames kept" } ?: "Evidence capture running…"),
                style = MaterialTheme.typography.bodySmall,
                color = if (r.unknownRx != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(r.frameHex, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}
