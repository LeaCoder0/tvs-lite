package io.github.leacoder0.tvslite.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.calls.CallAlertSettings

/**
 * "Call alerts on cluster", off by default; turning it on asks for 3 permissions.
 * Revalidated on every resume, so a permission revoked in system settings shows up here as "off, and why".
 */
@Composable
fun CallAlertsCard() {
    val context = LocalContext.current
    val enabled by CallAlertSettings.enabled.collectAsStateWithLifecycle()
    val reason by CallAlertSettings.reason.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        CallAlertSettings.onPermissionResult(context)
    }
    LifecycleResumeEffect(Unit) {
        CallAlertSettings.revalidate(context)
        onPauseOrDispose {}
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Call alerts on cluster", fontWeight = FontWeight.SemiBold)
                Text(
                    "Shows the caller's name or number on the bike while the phone rings, and the " +
                        "missed-call count. Names and numbers go only to the bike: they are never logged " +
                        "or stored (raw frames show them as <redacted>). Needs Phone, Call logs and Contacts.",
                    style = MaterialTheme.typography.bodySmall,
                )
                reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
            Switch(
                checked = enabled,
                onCheckedChange = { on ->
                    if (!on) CallAlertSettings.disable()
                    else if (CallAlertSettings.missing(context).isEmpty()) CallAlertSettings.onPermissionResult(context)
                    else launcher.launch(CallAlertSettings.PERMISSIONS)
                },
            )
        }
    }
}
