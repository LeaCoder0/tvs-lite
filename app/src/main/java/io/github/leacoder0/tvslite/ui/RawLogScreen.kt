package io.github.leacoder0.tvslite.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.leacoder0.tvslite.ble.BikeRepository
import io.github.leacoder0.tvslite.ble.Direction
import io.github.leacoder0.tvslite.ble.RawFrame

/** Raw frame log, newest first so live frames appear at the top without auto-scrolling. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RawLogScreen(onBack: () -> Unit) {
    val live by BikeRepository.rawLog.collectAsStateWithLifecycle()
    var paused by remember { mutableStateOf(false) }
    var frozen by remember { mutableStateOf<List<RawFrame>>(emptyList()) }
    val shown = if (paused) frozen else live
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Raw frames (${shown.size})") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(onClick = {
                        if (!paused) frozen = live
                        paused = !paused
                    }) {
                        if (paused) Icon(Icons.Filled.PlayArrow, "Resume") else Icon(Icons.Filled.Pause, "Pause")
                    }
                    IconButton(onClick = {
                        BikeRepository.clearLog()
                        frozen = emptyList()
                    }) { Icon(Icons.Filled.Delete, "Clear") }
                    IconButton(onClick = { share(context) }) { Icon(Icons.Filled.Share, "Export") }
                },
            )
        },
    ) { padding ->
        val rows = shown.asReversed()
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(horizontal = 8.dp)) {
            items(rows) { f -> FrameRow(f) }
        }
    }
}

@Composable
private fun FrameRow(f: RawFrame) {
    val color = when (f.direction) {
        Direction.RX -> MaterialTheme.colorScheme.primary
        Direction.TX -> MaterialTheme.colorScheme.tertiary
        Direction.NOTE -> MaterialTheme.colorScheme.secondary
    }
    Column(Modifier.padding(vertical = 3.dp)) {
        Text(
            "${BikeRepository.formatTime(f.timestamp).substring(11)} ${f.direction}",
            fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = color,
        )
        if (f.direction == Direction.NOTE) {
            Text(f.rawHex, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        } else {
            Text("wire ${f.rawHex}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            Text("dec  ${f.decodedHex ?: "-"}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
    }
    HorizontalDivider()
}

/**
 * Shares the exported log via a FileProvider with authority "<applicationId>.logs". Falls back to a
 * "Saved to" toast if the FileProvider is not declared in the manifest yet (IllegalArgumentException)
 * or no app can receive the share.
 */
private fun share(context: Context) {
    val file = BikeRepository.exportLog(context)
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.logs", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Export frame log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: IllegalArgumentException) {
        Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
    }
}
