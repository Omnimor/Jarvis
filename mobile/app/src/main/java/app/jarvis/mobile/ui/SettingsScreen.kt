@file:OptIn(ExperimentalMaterial3Api::class)

package app.jarvis.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.jarvis.mobile.settings.Settings
import kotlin.math.roundToInt

/** Settings for game detection, the bubble and clips. The full settings screen comes with phase 5. */
@Composable
fun SettingsScreen(settings: Settings, onBack: () -> Unit, update: ((Settings) -> Settings) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Section("Games") {
                SwitchRow("Start with games", "Watch for games and get ready when one opens.", settings.autoArm) { on ->
                    update { it.copy(autoArm = on) }
                }
                SwitchRow("Start with phone", "Watch for games again after the phone restarts.", settings.startOnBoot) { on ->
                    update { it.copy(startOnBoot = on) }
                }
                SwitchRow(
                    "Ask for capture as soon as a game opens",
                    "Android's screen-capture dialog appears by itself instead of after a tap. Needs \"Display over other apps\".",
                    settings.askConsentOnGameOpen,
                ) { on -> update { it.copy(askConsentOnGameOpen = on) } }
                SwitchRow(
                    "Keep the bubble after the game",
                    "Leave the bubble on screen when the game closes. Off: it goes away with the game.",
                    settings.keepBubbleAfterGame,
                ) { on -> update { it.copy(keepBubbleAfterGame = on) } }
            }

            Section("Bubble") {
                SwitchRow(
                    "Show the bubble",
                    "Off: start and clip from the notification only.",
                    settings.bubble.enabled,
                ) { on -> update { it.copy(bubble = it.bubble.copy(enabled = on)) } }
                SliderRow("Size", settings.bubble.sizeDp.toFloat(), 32f..72f, steps = 9, label = { "${it.roundToInt()} dp" }) { value ->
                    update { it.copy(bubble = it.bubble.copy(sizeDp = value.roundToInt())) }
                }
                SliderRow(
                    "Visibility when faded",
                    settings.bubble.idleOpacity,
                    0.15f..1f,
                    steps = 16,
                    label = { "${(it * 100).roundToInt()} %" },
                ) { value -> update { it.copy(bubble = it.bubble.copy(idleOpacity = value)) } }
                SliderRow(
                    "Fade after",
                    settings.bubble.fadeAfterSeconds.toFloat(),
                    1f..10f,
                    steps = 8,
                    label = { "${it.roundToInt()} s" },
                ) { value -> update { it.copy(bubble = it.bubble.copy(fadeAfterSeconds = value.roundToInt())) } }
                Text(
                    "Long-press the bubble to clip. Tap it to start recording, or for the control panel while recording. " +
                        "Drag it to move it; it snaps to the nearest edge.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Section("Clips") {
                Text("Clip length", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (listOf(15, 30, 60, 90, 120) + settings.clipSeconds).distinct().sorted().forEach { seconds ->
                        FilterChip(
                            selected = settings.clipSeconds == seconds,
                            onClick = { update { it.copy(clipSeconds = seconds) } },
                            label = { Text("$seconds s") },
                        )
                    }
                }
                Text(
                    "Apps can override this under Games & apps. The control panel changes it for the game you are playing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** A slider that saves when the finger lifts, not on every step of the drag. */
@Composable
private fun SliderRow(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: (Float) -> String,
    onDone: (Float) -> Unit,
) {
    var dragging by remember(value) { mutableFloatStateOf(value) }
    Column {
        Row {
            Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(label(dragging), style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = dragging,
            onValueChange = { dragging = it },
            onValueChangeFinished = { onDone(dragging) },
            valueRange = range,
            steps = steps,
        )
    }
}
