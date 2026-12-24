package io.github.leacoder0.tvslite.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.nav.MapsCapture
import io.github.leacoder0.tvslite.nav.MapsNotificationListener
import io.github.leacoder0.tvslite.nav.NavBridge
import io.github.leacoder0.tvslite.nav.NavPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Notification access, the "Navigation on cluster" opt-in (default off, needs access) and the
 * separate "Maps capture" debug switch. Both switches may be on at once.
 */
@Composable
fun NavigationCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val capturing by MapsCapture.enabled.collectAsStateWithLifecycle()
    val navOn by NavBridge.enabled.collectAsStateWithLifecycle()
    val navPhase by NavBridge.phase.collectAsStateWithLifecycle()
    val stats by MapsCapture.stats.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(MapsNotificationListener.isAccessGranted(context)) }
    LifecycleResumeEffect(Unit) {
        granted = MapsNotificationListener.isAccessGranted(context)
        onPauseOrDispose {}
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Navigation", fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (granted) "Notification access: granted" else "Notification access: not granted",
                    color = if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = { openListenerSettings(context) }) { Text(if (granted) "Settings" else "Grant") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Navigation on cluster", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Shows Google Maps turn-by-turn directions on the bike while the bike is connected. " +
                            "Needs notification access. Directions stay between this phone and the bike.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (navOn && granted) {
                        Text(
                            when (navPhase) {
                                null -> "Waiting for Google Maps navigation"
                                NavPhase.STARTING -> "Maps is starting navigation"
                                NavPhase.REROUTING -> "Maps is rerouting"
                                NavPhase.ARRIVING -> "Arriving"
                                else -> "Navigating"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Switch(checked = navOn && granted, enabled = granted, onCheckedChange = { NavBridge.setEnabled(it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Maps capture (debug)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Records Google Maps navigation notifications to a file for building the parser. " +
                            "The file may contain street names; it stays on this phone. Turn it off after the test.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = capturing, onCheckedChange = { MapsCapture.setEnabled(it) })
            }
            if (capturing && !granted) {
                Text("Capture needs notification access.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stats.file?.let { "${stats.lines} lines · ${stats.icons} icons · ${stats.skipped} duplicates skipped" }
                        ?: "No capture yet",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = stats.file != null,
                    onClick = {
                        scope.launch {
                            val zip = withContext(Dispatchers.IO) { runCatching { MapsCapture.exportZip(context) }.getOrNull() }
                            if (zip == null) Toast.makeText(context, "Could not build the zip", Toast.LENGTH_LONG).show()
                            else shareZip(context, zip)
                        }
                    },
                ) { Text("Share capture") }
            }
        }
    }
}

private fun openListenerSettings(context: Context) {
    val component = MapsNotificationListener.component(context).flattenToString()
    val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
    try {
        context.startActivity(detail)
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
}

/** Shares the zip through the "<applicationId>.logs" FileProvider (cache-path "exports"). */
private fun shareZip(context: Context, file: java.io.File) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share Maps capture"))
    } catch (e: Exception) {
        Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
    }
}
