package app.teadroid.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.teadroid.data.Graph
import app.teadroid.data.UpdateInfo
import app.teadroid.data.UpdateState
import app.teadroid.ui.common.SegmentCard
import app.teadroid.ui.common.formatBytes
import app.teadroid.ui.common.segmentShape

/** Checks for updates once after sign-in and offers to install a newer release. */
@Composable
fun UpdatePrompt() {
    val updater = Graph.updater
    LaunchedEffect(Unit) { updater.checkAsync(force = false) }

    val state = updater.state
    if (updater.promptDismissed) return
    when (state) {
        is UpdateState.Available -> UpdateDialog(
            info = state.info,
            current = updater.currentVersion,
            body = {},
            confirmLabel = "Update",
            onConfirm = { updater.downloadAsync(state.info) },
            onDismiss = { updater.promptDismissed = true },
        )
        is UpdateState.Downloading -> UpdateDialog(
            info = state.info,
            current = updater.currentVersion,
            body = { Progress(state.progress, state.info.size) },
            confirmLabel = null,
            onConfirm = {},
            onDismiss = { updater.promptDismissed = true },
            dismissLabel = "Hide",
        )
        is UpdateState.Ready -> UpdateDialog(
            info = state.info,
            current = updater.currentVersion,
            body = { Text("Downloaded. Tap Install to finish.") },
            confirmLabel = "Install",
            onConfirm = { updater.install(state.file) },
            onDismiss = { updater.promptDismissed = true },
        )
        else -> Unit
    }
}

@Composable
private fun UpdateDialog(
    info: UpdateInfo,
    current: String,
    body: @Composable () -> Unit,
    confirmLabel: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismissLabel: String = "Later",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${info.title} is out (you have $current).", style = MaterialTheme.typography.bodyLarge)
                val notes = info.notes.trim()
                if (notes.isNotEmpty()) {
                    Text(
                        notes.take(500),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                body()
            }
        },
        confirmButton = {
            if (confirmLabel != null) TextButton(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

@Composable
private fun Progress(progress: Float, size: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        Text(
            "${(progress * 100).toInt()}% of ${formatBytes(size)}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The "Updates" card in Settings. */
@Composable
fun UpdateSection() {
    val updater = Graph.updater
    val state = updater.state
    SegmentCard(shape = segmentShape(0, 1)) {
        Text("Version ${updater.currentVersion}", style = MaterialTheme.typography.titleMedium)
        val status = when (state) {
            UpdateState.Idle -> "Updates come from GitHub Releases."
            UpdateState.Checking -> "Checking for updates…"
            UpdateState.UpToDate -> "You're on the latest version."
            is UpdateState.Available -> "${state.info.title} is available (${formatBytes(state.info.size)})."
            is UpdateState.Downloading -> "Downloading ${state.info.title}…"
            is UpdateState.Ready -> "${state.info.title} is ready to install."
            is UpdateState.Failed -> state.message
        }
        Text(
            status,
            style = MaterialTheme.typography.bodyMedium,
            color = if (state is UpdateState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (state is UpdateState.Downloading) {
            Column(Modifier.padding(top = 12.dp)) { Progress(state.progress, state.info.size) }
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (state) {
                is UpdateState.Available -> Button(onClick = { updater.downloadAsync(state.info) }, shapes = ButtonDefaults.shapes()) { Text("Download") }
                is UpdateState.Ready -> Button(onClick = { updater.install(state.file) }, shapes = ButtonDefaults.shapes()) { Text("Install") }
                UpdateState.Checking, is UpdateState.Downloading -> Unit
                else -> FilledTonalButton(onClick = { updater.checkAsync(force = true) }, shapes = ButtonDefaults.shapes()) { Text("Check for updates") }
            }
        }
    }
}
