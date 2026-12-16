package app.jarvis.mobile.overlay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.ui.theme.JarvisTheme

class PanelActions(
    val close: () -> Unit,
    val start: () -> Unit,
    val notNow: () -> Unit,
    val clip: () -> Unit,
    val pause: () -> Unit,
    val resume: () -> Unit,
    val stop: () -> Unit,
    val clipLength: (Int) -> Unit,
    val openLastClip: () -> Unit,
    val openJarvis: () -> Unit,
    val hideBubble: () -> Unit,
)

/** Clip lengths the panel offers; the current one is added if it is not among them. */
private val CLIP_LENGTHS = listOf(15, 30, 60, 120)

/** The compact control panel that opens from the bubble or the notification, over the game. */
@Composable
fun ControlPanel(capture: CaptureState, arm: ArmState, clipSeconds: Int, actions: PanelActions) {
    JarvisTheme(dark = true) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 12.dp,
            modifier = Modifier.width(320.dp).semantics { contentDescription = "Jarvis control panel" },
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Header(capture, arm, actions)
                MainButtons(capture, arm, actions)
                if (capture.status != CaptureStatus.STOPPING) ClipLength(capture, clipSeconds, actions)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (capture.lastClip != null) TextButton(onClick = actions.openLastClip) { Text("Open last clip") }
                    TextButton(onClick = actions.openJarvis) { Text("Settings") }
                    TextButton(onClick = actions.hideBubble) { Text("Hide bubble") }
                }
            }
        }
    }
}

@Composable
private fun Header(capture: CaptureState, arm: ArmState, actions: PanelActions) {
    val app = capture.app ?: arm.armed
    val info = capture.info
    val status = when (capture.status) {
        CaptureStatus.IDLE -> if (arm.armed != null) "Armed: tap Start to record" else "Not recording"
        CaptureStatus.WAITING_FOR_CONSENT -> "Waiting for Android's screen-capture dialog…"
        CaptureStatus.STARTING -> "Starting…"
        CaptureStatus.RECORDING -> buildString {
            append("Recording buffer")
            if (info != null) append(" · ${info.height}p ${info.fps} fps")
            if (capture.savingClips > 0) append(" · saving clip…")
        }
        CaptureStatus.PAUSED -> if (capture.contentHidden) "Paused while the game is away" else "Paused"
        CaptureStatus.STOPPING -> "Saving clips, then stopping…"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(app?.label ?: "Jarvis", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = actions.close) { Text("Close") }
    }
}

@Composable
private fun MainButtons(capture: CaptureState, arm: ArmState, actions: PanelActions) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (capture.status) {
            CaptureStatus.IDLE -> {
                Button(onClick = actions.start) { Text(if (arm.armed != null) "Start" else "Start recording") }
                if (arm.armed != null) OutlinedButton(onClick = actions.notNow) { Text("Not now") }
            }
            CaptureStatus.RECORDING -> {
                Button(onClick = actions.clip) { Text("Clip now") }
                FilledTonalButton(onClick = actions.pause) { Text("Pause") }
                OutlinedButton(onClick = actions.stop) { Text("Stop") }
            }
            CaptureStatus.PAUSED -> {
                Button(onClick = actions.resume) { Text("Resume") }
                OutlinedButton(onClick = actions.stop) { Text("Stop") }
            }
            CaptureStatus.WAITING_FOR_CONSENT, CaptureStatus.STARTING -> OutlinedButton(onClick = actions.stop) { Text("Cancel") }
            CaptureStatus.STOPPING -> Unit
        }
    }
}

@Composable
private fun ClipLength(capture: CaptureState, clipSeconds: Int, actions: PanelActions) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Clip length", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (CLIP_LENGTHS + clipSeconds).distinct().sorted().forEach { seconds ->
                FilterChip(
                    selected = seconds == clipSeconds,
                    onClick = { actions.clipLength(seconds) },
                    label = { Text(if (seconds % 60 == 0 && seconds >= 60) "${seconds / 60} min" else "$seconds s") },
                )
            }
        }
        val buffered = capture.info?.bufferSeconds
        if (buffered != null && clipSeconds > buffered) {
            Text(
                "The buffer holds $buffered s this time; longer clips from the next start.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
