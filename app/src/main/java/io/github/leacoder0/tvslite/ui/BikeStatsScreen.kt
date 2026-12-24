package io.github.leacoder0.tvslite.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.cloud.CloudRepository
import io.github.leacoder0.tvslite.cloud.GearUsage
import io.github.leacoder0.tvslite.cloud.ModeStats
import io.github.leacoder0.tvslite.cloud.OverviewState
import io.github.leacoder0.tvslite.cloud.Vehicle
import io.github.leacoder0.tvslite.cloud.VehicleOverview
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

/**
 * Loads on open unless both vehicles and stats are already cached (cached vehicles alone left the
 * stats card empty after an update cleared the overview cache).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BikeStatsScreen(onSignIn: () -> Unit) {
    val session by CloudRepository.session.collectAsStateWithLifecycle()
    val vehicles by CloudRepository.vehicles.collectAsStateWithLifecycle()
    val primary by CloudRepository.primaryVehicle.collectAsStateWithLifecycle()
    val overview by CloudRepository.overview.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirmSignOut by remember { mutableStateOf(false) }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out?") },
            text = { Text("Your TVS session and cached vehicle details will be removed from this phone. The live bike dashboard keeps working.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    scope.launch { CloudRepository.signOut() }
                }) { Text("Sign out") }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }

    val signedIn = session != null
    LaunchedEffect(signedIn) {
        if (signedIn && (CloudRepository.vehicles.value.isEmpty() || CloudRepository.overview.value.data == null)) {
            CloudRepository.refresh()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bike & Stats") },
                actions = {
                    if (signedIn) {
                        IconButton(
                            onClick = { scope.launch { CloudRepository.refresh() } },
                            enabled = !overview.loading,
                        ) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                        IconButton(onClick = { confirmSignOut = true }) {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "Sign out")
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (!signedIn) {
            SignedOutPrompt(onSignIn, Modifier.padding(padding))
            return@Scaffold
        }
        PullToRefreshBox(
            isRefreshing = overview.loading,
            onRefresh = { scope.launch { CloudRepository.refresh() } },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                session?.fullName?.let { name ->
                    item { Text("Hi, $name", style = MaterialTheme.typography.titleMedium) }
                }
                overview.error?.let { msg ->
                    item { Text(msg, color = MaterialTheme.colorScheme.error) }
                }
                if (vehicles.size > 1) {
                    item { VehiclePicker(vehicles, primary) }
                }
                val bike = primary
                if (bike == null) {
                    item {
                        Text(
                            if (overview.loading) "Loading your vehicles..."
                            else "No TVS vehicles found on this account.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    item { IdentityCard(bike) }
                    item { ServiceCard(bike) }
                    overview.data?.takeIf { overview.vehicleId == bike.userVehicleId }?.let { o ->
                        item { StatsCard(o) }
                        item { HealthCard(o) }
                        if (o.modes.isNotEmpty()) item { ModesCard(o.modes) }
                        if (o.gears.isNotEmpty()) item { GearsCard(o.gears) }
                    }
                    item { UpdatedLine(overview) }
                }
            }
        }
    }
}

@Composable
private fun SignedOutPrompt(onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Not signed in", style = MaterialTheme.typography.titleLarge)
        Text(
            "Sign in with your TVS Connect mobile number to see your bike's details, " +
                "service dates and ride statistics.",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onSignIn) { Text("Sign in") }
    }
}

@Composable
private fun VehiclePicker(vehicles: List<Vehicle>, selected: Vehicle?) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(vehicles, key = { it.userVehicleId ?: it.hashCode().toString() }) { v ->
            FilterChip(
                selected = v.userVehicleId == selected?.userVehicleId,
                onClick = { v.userVehicleId?.let(CloudRepository::selectVehicle) },
                label = { Text(listOfNotNull(v.displayName, v.regNo).joinToString(" · ")) },
            )
        }
    }
}

@Composable
private fun IdentityCard(v: Vehicle) {
    Section(v.displayName) {
        Field("Model", v.modelName)
        Field("Registration", v.regNo)
        Field("VIN", v.vin?.let(::maskVin))
        Field("Bluetooth", v.macId)
        Field("Purchased", v.saleDate?.let(::formatDate))
    }
}

@Composable
private fun ServiceCard(v: Vehicle) {
    if (listOf(v.lastServiceDate, v.nextServiceDate, v.warranty).all { it.isNullOrBlank() }) return
    Section("Service") {
        Field("Last service", v.lastServiceDate?.let(::formatDate))
        Field("Next service", v.nextServiceDate?.let(::formatDate))
        Field("Warranty", v.warranty?.let(::formatDate))
    }
}

/** The fuel unit (percent vs bars) is not confirmed from the app; shown as reported. */
@Composable
private fun StatsCard(o: VehicleOverview) {
    Section("Overall") {
        Field("Odometer", o.odometerReading.num("km"))
        Field("Fuel (last reported)", o.lastFuelStatus.num(""))
        Field("Range", o.cruisingRange.num("km"))
        Field("Rides", o.totalRides?.takeIf { it > 0 }?.toString())
        Field("Tours", o.totalTours?.takeIf { it > 0 }?.toString())
        Field("Distance", o.totalTravelledDistance.num("km"))
        Field("Riding time", o.rideTimeMs.duration())
        Field("Average speed", (o.averageSpeed ?: o.vehicleAverageSpeed).num("km/h"))
        Field("Top speed", (o.topSpeed ?: o.vehicleTopSpeed).num("km/h"))
        Field("Best 0-60", o.best0to60.num("s", decimals = 2))
        Field("Best 0-100", o.best0to100.num("s", decimals = 2))
        Field("Max acceleration", o.maxAcceleration.num(""))
        Field("Max deceleration", o.maxDeceleration.num(""))
    }
}

@Composable
private fun HealthCard(o: VehicleOverview) {
    if (listOf(o.batteryVoltage, o.frontTyrePressure, o.rearTyrePressure, o.temperature)
            .all { it == null || it == 0.0 }
    ) return
    Section("Health") {
        Field("Battery", o.batteryVoltage.num("V"))
        Field("Front tyre", o.frontTyrePressure.num("psi"))
        Field("Rear tyre", o.rearTyrePressure.num("psi"))
        Field("Temperature", o.temperature.num("°C"))
    }
}

@Composable
private fun ModesCard(modes: List<ModeStats>) {
    Section("By ride mode") {
        modes.forEachIndexed { i, m ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text(m.name, style = MaterialTheme.typography.titleSmall)
            Field("Distance", m.distance.num("km"))
            Field("Riding time", m.durationMs.duration())
            Field("Mileage", m.mileage.num("km/l"))
        }
    }
}

@Composable
private fun GearsCard(gears: List<GearUsage>) {
    Section("By gear") {
        gears.forEachIndexed { i, g ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Gear ${g.gearNumber ?: "?"}", style = MaterialTheme.typography.titleSmall)
            Field("Distance", g.totalDistanceCovered.num("km"))
            Field("Time", g.totalDuration.duration())
            Field("Top speed", g.topSpeed.num("km/h"))
            Field("Average speed", g.averageSpeed.num("km/h"))
            Field("Average RPM", g.averageRpm.num("rpm"))
        }
    }
}

@Composable
private fun UpdatedLine(state: OverviewState) {
    val at = state.updatedAt ?: return
    val text = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))
    Text(
        "Last updated $text",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/** A label/value row; hidden when the value is missing. */
@Composable
private fun Field(label: String, value: String?) {
    if (value.isNullOrBlank()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.padding(start = 16.dp)) {
            Text(value, fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
        }
    }
}

/** Show only the last 6 characters of a VIN. */
internal fun maskVin(vin: String): String {
    val v = vin.trim()
    return if (v.length <= 6) v else "•".repeat(v.length - 6) + v.takeLast(6)
}

/** Formats a positive number with a unit; zero / null are treated as "no data". */
private fun Double?.num(unit: String, decimals: Int = 1): String? {
    val d = this ?: return null
    if (d == 0.0 || d.isNaN()) return null
    val body = if (d % 1.0 == 0.0) "%,d".format(Locale.getDefault(), d.toLong())
    else "%,.${decimals}f".format(Locale.getDefault(), d)
    return if (unit.isEmpty()) body else "$body $unit"
}

private fun Long?.duration(): String? {
    val ms = this ?: return null
    if (ms <= 0) return null
    val totalMin = ms / 60_000
    val h = totalMin / 60
    val m = totalMin % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m"
        else -> "${ms / 1000}s"
    }
}

private val dateOut: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())

/** Server date strings have an unconfirmed format; format ISO-like values, else show as-is. */
private fun formatDate(raw: String): String? {
    val s = raw.trim()
    if (s.isEmpty() || s.startsWith("0001-01-01")) return null
    return runCatching { LocalDateTime.parse(s).toLocalDate() }
        .recoverCatching { OffsetDateTime.parse(s).toLocalDate() }
        .recoverCatching { LocalDate.parse(s.take(10)) }
        .map { dateOut.format(it) }
        .getOrDefault(s)
}
