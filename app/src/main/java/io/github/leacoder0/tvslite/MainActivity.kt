package io.github.leacoder0.tvslite

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.app.Activity
import android.widget.Toast
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.ble.CompanionPairing
import io.github.leacoder0.tvslite.ble.ConnectionStatus
import io.github.leacoder0.tvslite.cloud.CloudRepository
import io.github.leacoder0.tvslite.ui.AnalysisScreen
import io.github.leacoder0.tvslite.ui.BikeStatsScreen
import io.github.leacoder0.tvslite.ui.DashboardScreen
import io.github.leacoder0.tvslite.ui.RawLogScreen
import io.github.leacoder0.tvslite.ui.RideDetailScreen
import io.github.leacoder0.tvslite.ui.RidesScreen
import io.github.leacoder0.tvslite.ui.SignInScreen

private object Routes {
    const val SIGN_IN = "signin"
    const val DASHBOARD = "dashboard"
    const val STATS = "stats"
    const val LOG = "log"
    const val RIDES = "rides"
    const val ANALYSIS = "analysis"
    const val RIDE = "ride/{id}"
    fun ride(id: Long) = "ride/$id"
}

private const val PREFS = "app"
private const val KEY_SKIPPED_SIGN_IN = "skipped_sign_in"

class MainActivity : ComponentActivity() {
    /** The session is restored from DataStore asynchronously; the start screen is picked only after. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                val start by produceState<String?>(null) {
                    CloudRepository.awaitRestored()
                    value = if (CloudRepository.session.value == null &&
                        !prefs.getBoolean(KEY_SKIPPED_SIGN_IN, false)
                    ) Routes.SIGN_IN else Routes.DASHBOARD
                }
                RequestRuntimePermissions()
                SyncRiderName()
                AutoConnect()
                start?.let { App(it, onSkip = { prefs.edit().putBoolean(KEY_SKIPPED_SIGN_IN, true).apply() }) }
            }
        }
    }
}

@Composable
private fun App(start: String, onSkip: () -> Unit) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    Scaffold(
        bottomBar = {
            if (route == Routes.DASHBOARD || route == Routes.STATS || route == Routes.RIDES || route == Routes.ANALYSIS) {
                NavigationBar {
                    NavigationBarItem(
                        selected = route == Routes.DASHBOARD,
                        onClick = { nav.switchTab(Routes.DASHBOARD) },
                        icon = { Icon(Icons.Filled.Speed, null) },
                        label = { Text("Ride") },
                    )
                    NavigationBarItem(
                        selected = route == Routes.STATS,
                        onClick = { nav.switchTab(Routes.STATS) },
                        icon = { Icon(Icons.Filled.Info, null) },
                        label = { Text("Bike & Stats") },
                    )
                    NavigationBarItem(
                        selected = route == Routes.RIDES,
                        onClick = { nav.switchTab(Routes.RIDES) },
                        icon = { Icon(Icons.Filled.History, null) },
                        label = { Text("Rides") },
                    )
                    NavigationBarItem(
                        selected = route == Routes.ANALYSIS,
                        onClick = { nav.switchTab(Routes.ANALYSIS) },
                        icon = { Icon(Icons.Filled.Insights, null) },
                        label = { Text("Analysis") },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(nav, startDestination = start, modifier = Modifier.padding(padding)) {
            composable(Routes.SIGN_IN) {
                val leave = {
                    nav.navigate(Routes.DASHBOARD) { popUpTo(Routes.SIGN_IN) { inclusive = true } }
                }
                SignInScreen(onSignedIn = leave, onSkip = { onSkip(); leave() })
            }
            composable(Routes.DASHBOARD) { DashboardScreen(onOpenLog = { nav.navigate(Routes.LOG) }) }
            composable(Routes.STATS) { BikeStatsScreen(onSignIn = { nav.navigate(Routes.SIGN_IN) }) }
            composable(Routes.LOG) { RawLogScreen(onBack = { nav.popBackStack() }) }
            composable(Routes.RIDES) { RidesScreen(onOpenRide = { nav.navigate(Routes.ride(it)) }) }
            composable(Routes.ANALYSIS) { AnalysisScreen(onOpenRide = { nav.navigate(Routes.ride(it)) }) }
            composable(Routes.RIDE, arguments = listOf(navArgument("id") { type = NavType.LongType })) { entry ->
                RideDetailScreen(rideId = entry.arguments?.getLong("id") ?: 0L, onBack = { nav.popBackStack() })
            }
        }
    }
}

private fun NavHostController.switchTab(route: String) = navigate(route) {
    popUpTo(Routes.DASHBOARD) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

@Composable
private fun RequestRuntimePermissions() {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val perms = buildList {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        launcher.launch(perms.toTypedArray())
    }
}

/** The cluster greets the rider by name; use the account's name unless the user set one. */
@Composable
private fun SyncRiderName() {
    val session by CloudRepository.session.collectAsStateWithLifecycle()
    LaunchedEffect(session?.fullName) {
        val name = session?.fullName?.trim().orEmpty()
        if (name.isNotEmpty() && BikeRepository.riderName.isEmpty()) BikeRepository.setRiderName(name)
    }
}

private const val PREFS_CDM = "companion"
private fun promptedKey(mac: String) = "prompted_$mac"

/**
 * Watch-like auto-connect.
 * - App launch: reconnect the remembered bike unless the user disconnected (autoConnect, no scan).
 * - Companion association: offered once, automatically, after the first verified live connection;
 *   afterwards from the dashboard's "Set up auto-connect" card. The dialog's IntentSender is
 *   launched here because it needs an Activity.
 */
@Composable
private fun AutoConnect() {
    val context = LocalContext.current
    val state by BikeRepository.state.collectAsStateWithLifecycle()
    val mac = state.verifiedMac
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val bike = BikeRepository.lastMac ?: return@rememberLauncherForActivityResult
        CompanionPairing.onDialogResult(context, bike, result.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(Unit) {
        if (BikeRepository.state.value.connection == ConnectionStatus.Idle) BikeRepository.autoConnect()
    }
    LaunchedEffect(Unit) {
        CompanionPairing.pending.collect { launcher.launch(IntentSenderRequest.Builder(it).build()) }
    }
    val associate = { bike: String ->
        CompanionPairing.associate(context, bike) { error ->
            Toast.makeText(context, "Auto-connect setup failed: $error", Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(Unit) {
        CompanionPairing.setupRequests.collect { BikeRepository.lastMac?.let(associate) }
    }
    LaunchedEffect(mac) { CompanionPairing.refresh(context, mac) }
    val live = state.connection == ConnectionStatus.Connected
    LaunchedEffect(mac, live) {
        if (mac == null || !live || CompanionPairing.associated.value || !CompanionPairing.isSupported(context)) return@LaunchedEffect
        val prefs = context.getSharedPreferences(PREFS_CDM, Context.MODE_PRIVATE)
        if (prefs.getBoolean(promptedKey(mac), false)) return@LaunchedEffect
        prefs.edit().putBoolean(promptedKey(mac), true).apply()
        associate(mac)
    }
}
