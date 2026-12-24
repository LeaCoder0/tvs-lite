package io.github.leacoder0.tvslite.ui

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
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.cloud.CloudRepository
import io.github.leacoder0.tvslite.ble.BikeState
import io.github.leacoder0.tvslite.ble.CompanionPairing
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import io.github.leacoder0.tvslite.ble.Telemetry

private const val NONE = "—"

private fun Any?.orDash(suffix: String = ""): String = this?.let { "$it$suffix" } ?: NONE
private fun Double?.fmt1(suffix: String = ""): String = this?.let { "%.1f%s".format(it, suffix) } ?: NONE

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(onOpenLog: () -> Unit) {
    val state by BikeRepository.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("TVS Lite") },
                actions = {
                    IconButton(onClick = onOpenLog) {
                        Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Raw frame log")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ConnectionBar(state)
            AutoConnectSetupCard(state)
            RefuelBanner()
            Hero(state)
            Details(state)
            BikeSettingsCard(state)
            CallAlertsCard()
            NavigationCard()
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * Disconnect only while a link is being set up or open. Bike off, stopped and errors show
 * Connect (an immediate retry; the link keeps reconnecting by itself while waiting).
 */
@Composable
private fun ConnectionBar(s: BikeState) {
    val (label, color) = when (val c = s.connection) {
        ConnectionStatus.Idle -> "Not connected" to MaterialTheme.colorScheme.outline
        ConnectionStatus.Scanning -> "Searching for bike…" to MaterialTheme.colorScheme.tertiary
        ConnectionStatus.AwaitingBike -> "Bike off — reconnects automatically" to MaterialTheme.colorScheme.outline
        ConnectionStatus.Connecting -> "Connecting…" to MaterialTheme.colorScheme.tertiary
        ConnectionStatus.WaitingForData -> "Waiting for bike data…" to MaterialTheme.colorScheme.tertiary
        ConnectionStatus.Connected -> "Connected" to Color(0xFF2E7D32)
        is ConnectionStatus.Disconnected -> c.reason to MaterialTheme.colorScheme.error
    }
    val linked = when (s.connection) {
        ConnectionStatus.Scanning, ConnectionStatus.Connecting, ConnectionStatus.WaitingForData,
        ConnectionStatus.Connected -> true
        else -> false
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = color, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val dev = listOfNotNull(s.deviceName, s.mac).joinToString(" · ").ifEmpty { "No bike yet" }
                Text(dev, style = MaterialTheme.typography.bodySmall)
                s.mask?.let {
                    Text(
                        "XOR %02X%s".format(it, if (s.maskVerified) "" else " (unverified)"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (linked) {
                OutlinedButton(onClick = { BikeRepository.disconnect() }) { Text("Disconnect") }
            } else {
                var confirmForget by remember { mutableStateOf(false) }
                if (confirmForget) {
                    AlertDialog(
                        onDismissRequest = { confirmForget = false },
                        title = { Text("Forget this bike?") },
                        text = { Text("Auto-connect is removed too. The next Connect pairs with the TVS bike with the strongest signal, so stand next to yours.") },
                        confirmButton = {
                            TextButton(onClick = { confirmForget = false; BikeRepository.forgetBike() }) { Text("Forget") }
                        },
                        dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (s.mac != null) TextButton(onClick = { confirmForget = true }) { Text("Forget") }
                    Button(onClick = { BikeRepository.connect(CloudRepository.primaryVehicle.value?.macId) }) { Text("Connect") }
                }
            }
        }
    }
}

/** The bike is known but has no companion association, so it can't wake the app. */
@Composable
private fun AutoConnectSetupCard(s: BikeState) {
    val context = LocalContext.current
    val associated by CompanionPairing.associated.collectAsStateWithLifecycle()
    if (s.verifiedMac == null || associated || !CompanionPairing.isSupported(context)) return
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Auto-connect is not set up", fontWeight = FontWeight.SemiBold)
                Text(
                    "Lets Android start TVS Lite when the bike powers on, even after the app was closed.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(onClick = { CompanionPairing.requestSetup() }) { Text("Set up") }
        }
    }
}

@Composable
private fun Hero(s: BikeState) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(s.main?.speedKmh.orDash(), fontSize = 72.sp, fontWeight = FontWeight.Bold, lineHeight = 72.sp)
                Text("km/h", style = MaterialTheme.typography.labelLarge)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(gearText(s.gear), fontSize = 56.sp, fontWeight = FontWeight.Bold, lineHeight = 56.sp)
                Text("gear", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(8.dp))
                Text(s.main?.engineRpm.orDash(), fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                Text("rpm", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private fun gearText(g: Int?): String = when (g) {
    null -> NONE
    0 -> "N"
    else -> g.toString()
}

/** Ride-mode names (Urban/Rain/Sport) are unconfirmed (report §8 Q7), so show the number. */
/**
 * RTR 160 4V has 3 modes. 1 = Urban is confirmed live. 2/3 follow the stock 3-mode
 * table order (Urban, Race, Rain) in ApacheLastRideRidingPatternFragment.addValuesToRideEntryLabels
 * with 1-based values; still unconfirmed, hence "?". [I]
 */
private fun rideModeText(st: Telemetry.Status?): String = st?.let {
    when (it.rideMode) {
        1 -> "Urban"
        2 -> "Sport?"
        3 -> "Rain?"
        else -> "Mode ${it.rideMode} (name?)"
    }
} ?: NONE

private fun yesNo(b: Boolean?, yes: String, no: String): String = when (b) {
    null -> NONE
    true -> yes
    false -> no
}

/**
 * Tiles for fields the bike doesn't populate are hidden.
 * - Fuel: % confirmed live (raw 3 while the cluster showed very low).
 * - Engine temp hidden: 0x11[13] took 00/01/21/A0/A1 live, so it's a bitfield, not °C. Raw byte
 *   stays in the log.
 * - Lean sign/offset unknown (report §8 Q6).
 * - Battery: EMS 0x18[11] / 10 read 12.5 V live; 0x11[6] is always 0 on this bike, so it isn't shown.
 * - No TPMS frames seen on this bike; the tyre tiles show only once one arrives.
 * - Brake: 0x11[3] bit1 was never seen set in a live test.
 * - High beam: [13] bit3 (confirmed; only with the engine running). ABS/MIL lamps lit at key-on
 *   with the engine off is normal.
 * - Service reminder units unknown (report §8 Q6); 0xFF = no data (seen live).
 */
@Composable
private fun Details(s: BikeState) {
    val m = s.main
    val st = s.status
    val r = s.range
    val tyresSeen = s.tpmsFront != null || s.tpmsRear != null
    val tiles = listOfNotNull(
        Tile("Fuel", m?.fuelRaw.orDash(" %")),
        Tile("Range", r?.rangeKm.orDash(" km")),
        Tile("Odometer", m?.odometerKm.fmt1(" km")),
        Tile("Trip", r?.tripKm.fmt1(" km"), r?.let { "fuel %.1f L · %d km/l".format(it.tripFuelL, it.tripMileageKmpl) }),
        Tile("Ride mode", rideModeText(st)),
        Tile("Lean angle", r?.leanAngleRaw.orDash(" °?")),
        Tile("Throttle", m?.throttlePct.orDash(" %")),
        Tile("Mileage", m?.mileageKmpl.orDash(" km/l"), m?.let { "avg ${it.averageMileageKmpl} km/l" }),
        Tile("Top speed", m?.topSpeedKmh.orDash(" km/h"), m?.zeroTo60s?.let { "0-60 %.1f s".format(it) }),
        Tile("Battery", s.ems?.batteryVolts.fmt1(" V")),
        Tile("Ignition", yesNo(m?.ignitionOn, "On", "Off")),
        Tile("Tyre front", tyre(s.tpmsFront), s.tpmsFront?.let { tyreSub(it) }).takeIf { tyresSeen },
        Tile("Tyre rear", tyre(s.tpmsRear), s.tpmsRear?.let { tyreSub(it) }).takeIf { tyresSeen },
        Tile("Side stand", yesNo(st?.sideStand, "Down", "Up")),
        Tile("Clutch / brake", st?.let { "${if (it.clutch) "Clutch" else "—"} / ${if (it.brake) "Brake" else "—"}" } ?: NONE),
        Tile("Indicators", st?.let { indicatorsText(it) } ?: NONE),
        Tile("Lamps", st?.let { lampsText(it) } ?: NONE, st?.let { if (it.milLamp && (s.main?.engineRpm ?: 0) == 0) "engine off: lamps normal" else null }),
        Tile("Service reminder", st?.serviceReminderRaw?.takeIf { it != 0xFF }.orDash(" (raw?)")),
        Tile("Overspeed", r?.let { if (it.overspeedEnabled) "${it.overspeedThresholdKmh} km/h" else "Off" } ?: NONE),
    )
    tiles.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { TileCard(it, Modifier.weight(1f)) }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    WarningsCard(s)
}

private fun indicatorsText(st: Telemetry.Status): String = when {
    st.leftIndicator && st.rightIndicator -> "◀ ▶ hazard"
    st.leftIndicator -> "◀ left"
    st.rightIndicator -> "right ▶"
    else -> "Off"
}

private fun lampsText(st: Telemetry.Status): String =
    listOfNotNull("High beam".takeIf { st.highBeamLamp }, "ABS".takeIf { st.absLamp }, "Engine check".takeIf { st.milLamp })
        .joinToString(" · ").ifEmpty { "None" }

private fun tyre(t: Telemetry.Tpms?): String = t?.let { "${it.pressurePsi} psi" } ?: NONE
private fun tyreSub(t: Telemetry.Tpms): String = "${t.tyreTempC} °C · sensor %.1f V".format(t.sensorBatteryV)

private data class Tile(val label: String, val value: String, val sub: String? = null)

@Composable
private fun TileCard(t: Tile, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(12.dp)) {
            Text(t.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(t.value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            t.sub?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/**
 * [10] bit5 is the MIL lamp (lit at key-on with the engine off); it is shown in "Lamps", and here
 * only while the engine runs, not as a fault.
 */
@Composable
private fun WarningsCard(s: BikeState) {
    val st = s.status
    val warnings = st?.let {
        buildList {
            if (it.milBlinkCode != 0) add("MIL blink code ${it.milBlinkCode}")
            if (it.milLamp && (s.main?.engineRpm ?: 0) > 0) add("Engine check lamp on while running")
            if (it.absMilBlinkCode != 0) add("ABS MIL blink code ${it.absMilBlinkCode}")
            if (it.generalWarningLegacy) add("General warning (legacy bit?)")
            if (it.lowBatteryLegacy) add("Low battery (legacy bit?)")
            if (it.sideStandSensor) add("Side-stand sensor")
        }
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = if (warnings.isNullOrEmpty()) CardDefaults.cardColors()
        else CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("Warnings", style = MaterialTheme.typography.labelMedium)
            when {
                warnings == null -> Text(NONE, style = MaterialTheme.typography.titleMedium)
                warnings.isEmpty() -> Text("None", style = MaterialTheme.typography.titleMedium)
                else -> warnings.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}
