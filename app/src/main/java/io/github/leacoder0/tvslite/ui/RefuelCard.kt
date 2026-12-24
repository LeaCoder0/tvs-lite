package io.github.leacoder0.tvslite.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.data.Mileage
import io.github.leacoder0.tvslite.data.RefuelPrompt
import io.github.leacoder0.tvslite.data.RefuelRow
import io.github.leacoder0.tvslite.data.Rides
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** The refuel the litres prompt asks about; null while the bike moves (speed > 0) or none is pending. */
@Composable
internal fun rememberRefuelPrompt(): RefuelRow? {
    val version by Rides.store.changes.collectAsStateWithLifecycle()
    val refuels by produceState<List<RefuelRow>>(emptyList(), version) {
        value = withContext(Dispatchers.IO) { Rides.store.refuels() }
    }
    val bike by BikeRepository.state.collectAsStateWithLifecycle()
    return RefuelPrompt.current(refuels, bike.main?.speedKmh)
}

private fun RefuelRow.title(): String =
    "Refuel detected" + if (fuelBefore != null && fuelAfter != null) " (fuel $fuelBefore → $fuelAfter)" else ""

/** Litres field (0.1–20 L) + "Filled to full tank"; [onChange] gets the parsed litres or null. */
@Composable
private fun RefuelForm(onChange: (litres: Double?, fullTank: Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }
    val litres = Mileage.parseLitres(text)
    Column {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it; onChange(Mileage.parseLitres(it), full) },
            label = { Text("Litres") },
            singleLine = true,
            isError = text.isNotBlank() && litres == null,
            supportingText = {
                Text("%.1f–%.0f L".format(Locale.ROOT, Mileage.MIN_LITRES, Mileage.MAX_LITRES))
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = full, onCheckedChange = { full = it; onChange(litres, it) })
            Text("Filled to full tank")
        }
    }
}

/** Rides tab: the litres prompt for a detected refuel (Save / Skip). Never composed while riding. */
@Composable
fun RefuelPromptCard(refuel: RefuelRow) {
    var litres by remember(refuel.id) { mutableStateOf<Double?>(null) }
    var full by remember(refuel.id) { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${refuel.title()}. How many litres?", fontWeight = FontWeight.SemiBold)
            RefuelForm { l, f -> litres = l; full = f }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { litres?.let { Rides.answerRefuel(refuel.id, it, full) } }, enabled = litres != null) {
                    Text("Save")
                }
                TextButton(onClick = { Rides.skipRefuel(refuel.id) }) { Text("Skip") }
            }
        }
    }
}

/** Dashboard: a small banner for a pending refuel; the litres form opens in a dialog. */
@Composable
fun RefuelBanner() {
    val refuel = rememberRefuelPrompt() ?: return
    var open by remember(refuel.id) { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(refuel.title(), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { open = true }) { Text("Log litres") }
        }
    }
    if (open) {
        RefuelDialog(
            title = "${refuel.title()}. How many litres?",
            onSave = { l, f -> Rides.answerRefuel(refuel.id, l, f) },
            onSkip = { Rides.skipRefuel(refuel.id) },
            onDismiss = { open = false },
        )
    }
}

/** "+ Log refuel" for a missed detection: a refuel since the last ride. */
@Composable
fun LogRefuelDialog(onDismiss: () -> Unit) {
    RefuelDialog(
        title = "Log a refuel since the last ride",
        onSave = { l, f -> Rides.logRefuel(l, f) },
        onSkip = null,
        onDismiss = onDismiss,
    )
}

@Composable
private fun RefuelDialog(
    title: String,
    onSave: (Double, Boolean) -> Unit,
    onSkip: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var litres by remember { mutableStateOf<Double?>(null) }
    var full by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { RefuelForm { l, f -> litres = l; full = f } },
        confirmButton = {
            TextButton(onClick = { litres?.let { onSave(it, full) }; onDismiss() }, enabled = litres != null) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = { onSkip?.invoke(); onDismiss() }) { Text(if (onSkip != null) "Skip" else "Cancel") }
        },
    )
}
