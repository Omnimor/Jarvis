@file:OptIn(ExperimentalMaterial3Api::class)

package app.jarvis.mobile.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.jarvis.mobile.power.EngineStats
import app.jarvis.mobile.power.LiveRates
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.service.SavedClip
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.settings.Settings

data class LiveStats(val stats: EngineStats, val rates: LiveRates?)

class HomeActions(
    val openNotificationSettings: () -> Unit,
    val autoArm: (Boolean) -> Unit,
    val grantUsageAccess: () -> Unit,
    val grantOverlay: () -> Unit,
    val allowBackground: () -> Unit,
    val openAppInfo: () -> Unit,
    val openApps: () -> Unit,
    val openSettings: () -> Unit,
    val start: () -> Unit,
    val clip: () -> Unit,
    val pause: () -> Unit,
    val resume: () -> Unit,
    val stop: () -> Unit,
    val captureMode: (CaptureMode) -> Unit,
    val quality: (QualityPreset) -> Unit,
    val openClip: (SavedClip) -> Unit,
    val shareClip: (SavedClip) -> Unit,
    val shareReport: () -> Unit,
)

@Composable
fun HomeScreen(
    state: CaptureState,
    arm: ArmState,
    settings: Settings,
    live: LiveStats?,
    permissions: PermissionState,
    notificationsAllowed: Boolean,
    actions: HomeActions,
) {
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Jarvis Mobile", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Keeps the last ${settings.clipSeconds} s of your game in memory and saves them as a clip when you " +
                    "long-press the bubble or tap Clip. Clips go to Movies/Jarvis.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!notificationsAllowed) NotificationsOffCard(actions)
            GamesCard(settings, arm, permissions, actions)
            StatusCard(state, actions)
            OptionsCard(settings, editable = state.status == CaptureStatus.IDLE, actions)
            state.lastClip?.let { LastClipCard(it, actions) }
            DebugCard(state, arm, live, actions)
            Text(
                "Android asks for permission every time screen capture starts; apps cannot skip this. " +
                    "Choose \"one app\" and pick your game: then notifications and Jarvis itself never appear in clips.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NotificationsOffCard(actions: HomeActions) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Notifications are off", style = MaterialTheme.typography.titleSmall)
            Text(
                "The Clip, Pause and Stop buttons live in Jarvis' notification. Without notifications you can " +
                    "only clip from this screen.",
                style = MaterialTheme.typography.bodyMedium,
            )
            FilledTonalButton(onClick = actions.openNotificationSettings) { Text("Turn on notifications") }
        }
    }
}

@Composable
private fun GamesCard(settings: Settings, arm: ArmState, permissions: PermissionState, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Start with games", style = MaterialTheme.typography.titleSmall)
                    val status = when {
                        !settings.autoArm -> "Off: start the replay buffer yourself below."
                        !permissions.usageAccess -> "Needs Usage access to see when a game opens."
                        arm.armed != null -> "Armed for ${arm.armed.label}: tap the bubble or the notification to start."
                        arm.watching -> "Watching for games."
                        else -> "Starting…"
                    }
                    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = settings.autoArm, onCheckedChange = actions.autoArm)
            }
            if (settings.autoArm) {
                if (!permissions.usageAccess) {
                    PermissionRow(
                        "Usage access (required)",
                        "Lets Jarvis see which app is in front, so it gets ready when a game opens. Jarvis checks every " +
                            "few seconds while the screen is on and keeps nothing.",
                        "Allow",
                        actions.grantUsageAccess,
                    )
                }
                if (!permissions.overlay) {
                    PermissionRow(
                        "Display over other apps (for the bubble)",
                        "The floating clip button over your game. Without it, use the notification.",
                        "Allow",
                        actions.grantOverlay,
                    )
                }
                if ((!permissions.usageAccess || !permissions.overlay) && Build.VERSION.SDK_INT >= 33) {
                    PermissionRow(
                        "Switch greyed out, or \"Restricted setting\"?",
                        "Android 15 and newer block these two switches for apps installed from a file. Try the switch " +
                            "once, then open Jarvis' app info, tap ⋮ (top right), choose \"Allow restricted settings\" " +
                            "and try again.",
                        "App info",
                        actions.openAppInfo,
                    )
                }
                if (!permissions.batteryUnrestricted) {
                    PermissionRow(
                        "Run in the background (optional)",
                        "Stops Android, and Samsung's \"sleeping apps\", from closing Jarvis while it waits for a game. " +
                            "Waiting costs very little battery: no recording happens until you start it.",
                        "Allow",
                        actions.allowBackground,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = actions.openApps) { Text("Games & apps") }
                OutlinedButton(onClick = actions.openSettings) { Text("Settings") }
            }
        }
    }
}

@Composable
private fun PermissionRow(title: String, reason: String, button: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onClick) { Text(button) }
    }
}

@Composable
private fun StatusCard(state: CaptureState, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (label, color) = when (state.status) {
                    CaptureStatus.IDLE -> "Not recording" to Color.Gray
                    CaptureStatus.WAITING_FOR_CONSENT -> "Waiting for Android's screen-capture dialog…" to Color(0xFFF9A825)
                    CaptureStatus.STARTING -> "Starting…" to Color(0xFFF9A825)
                    CaptureStatus.RECORDING -> "Recording buffer" to Color(0xFFD32F2F)
                    CaptureStatus.PAUSED -> "Paused" to Color(0xFF757575)
                    CaptureStatus.STOPPING -> "Saving clips, then stopping…" to Color(0xFFF9A825)
                }
                Box(Modifier.size(12.dp).background(color, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(label, style = MaterialTheme.typography.titleMedium)
            }
            state.info?.takeIf { state.status == CaptureStatus.RECORDING || state.status == CaptureStatus.PAUSED }?.let {
                val kind = if (it.hardware) "hardware" else "software"
                Text(
                    "${it.width}×${it.height} · ${it.fps} fps · " + "%.1f Mbps".format(it.bitrate / 1e6) + " · ${it.encoderName} ($kind)",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.contentHidden) Text("The captured app is not visible right now.", style = MaterialTheme.typography.bodySmall)
            if (state.savingClips > 0) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.message?.let {
                Text(
                    it.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (it.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state.status) {
                    CaptureStatus.IDLE -> Button(onClick = actions.start) { Text("Start replay buffer now") }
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
    }
}

@Composable
private fun OptionsCard(settings: Settings, editable: Boolean, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Capture", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                CaptureMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = settings.captureMode == mode,
                        onClick = { actions.captureMode(mode) },
                        enabled = editable,
                        shape = SegmentedButtonDefaults.itemShape(index, CaptureMode.entries.size),
                    ) { Text(mode.label) }
                }
            }
            Text("Quality", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                QualityPreset.entries.forEachIndexed { index, preset ->
                    SegmentedButton(
                        selected = settings.quality == preset,
                        onClick = { actions.quality(preset) },
                        enabled = editable,
                        shape = SegmentedButtonDefaults.itemShape(index, QualityPreset.entries.size),
                    ) { Text(preset.label) }
                }
            }
            val q = settings.quality
            Text(
                "${q.shortSide}p · ${q.fps} fps · %.1f Mbps. ".format(q.bitrate / 1e6) +
                    if (editable) "Applies when capture starts." else "Stop capture to change.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LastClipCard(clip: SavedClip, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Last clip", style = MaterialTheme.typography.titleSmall)
            Text(clip.displayName, style = MaterialTheme.typography.bodyMedium)
            Text(
                "%.1f s · %.1f MB".format(clip.durationMs / 1000.0, clip.sizeBytes / 1e6),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { actions.openClip(clip) }) { Text("Play") }
                OutlinedButton(onClick = { actions.shareClip(clip) }) { Text("Share") }
            }
        }
    }
}

@Composable
private fun DebugCard(state: CaptureState, arm: ArmState, live: LiveStats?, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Debug", style = MaterialTheme.typography.titleSmall)
            val lines = mutableListOf<String>()
            lines += "Watching: ${if (arm.watching) "yes" else "no"} · in front: ${arm.foreground ?: "?"} · armed: ${arm.armed?.label ?: "no"}"
            if (live == null) {
                lines += "Start the replay buffer to see live numbers."
            } else {
                val s = live.stats
                val r = live.rates
                val fpsNow = r?.let { "%.1f".format(it.fps) } ?: "…"
                val bitrateNow = r?.let { "%.2f".format(it.bitrate / 1e6) } ?: "…"
                lines += "Encoder fps: $fpsNow now, " + "%.1f average".format(s.averageFps)
                lines += "Bitrate: $bitrateNow Mbps now, " + "%.2f average".format(s.averageBitrate / 1e6)
                val cpuNow = r?.let { "%.1f%%".format(it.cpuPercent) } ?: "…"
                lines += "Jarvis CPU: $cpuNow now, " + "%.1f%% average (of one core)".format(s.averageCpuPercent)
                lines += "Buffer RAM: %.1f of %.1f MB (%s), %.1f s held".format(
                    s.ring.usedBytes / 1e6,
                    s.ring.capacityBytes / 1e6,
                    s.ringStorage,
                    s.ring.spanUs / 1e6,
                )
                lines += "Frames: ${s.framesEncoded} encoded, ${s.ring.frames} in buffer, ${s.ring.keyFrames} keyframes, ${s.ring.evictedFrames} dropped as old"
                lines += "Running ${s.uptimeMs / 1000} s · generation ${s.generation} · status ${state.status}"
            }
            lines.forEach {
                Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            Text(
                "Video encoding itself runs in Android's media service, so it does not show in Jarvis' CPU.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = actions.shareReport) { Text("Share debug report") }
        }
    }
}
