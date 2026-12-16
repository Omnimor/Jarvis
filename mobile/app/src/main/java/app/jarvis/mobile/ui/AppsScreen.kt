@file:OptIn(ExperimentalMaterial3Api::class)

package app.jarvis.mobile.ui

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.jarvis.mobile.detection.GameRules
import app.jarvis.mobile.detection.InstalledApp
import app.jarvis.mobile.detection.InstalledApps
import app.jarvis.mobile.settings.AppMode
import app.jarvis.mobile.settings.AppRule
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class AppFilter(val label: String) { GAMES("Games"), ALL("All"), SELECTED("Selected") }

/** Which apps Jarvis gets ready for, and per-app clip length, quality and voice. */
@Composable
fun AppsScreen(apps: InstalledApps, settings: Settings, onBack: () -> Unit, onRule: (String, AppRule) -> Unit) {
    val installed by produceState<List<InstalledApp>?>(null) { value = withContext(Dispatchers.IO) { apps.launchable() } }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(AppFilter.GAMES) }
    var editing by remember { mutableStateOf<InstalledApp?>(null) }
    val iconSize = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icons = remember { LruCache<String, ImageBitmap>(120) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Games & apps") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            Text(
                "Jarvis gets ready (bubble and \"tap to start\" notification) when one of the selected apps opens. " +
                    "Auto follows Android's game category.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search apps") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                AppFilter.entries.forEach { option ->
                    FilterChip(selected = filter == option, onClick = { filter = option }, label = { Text(option.label) })
                }
            }
            val list = installed
            if (list == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            val shown = list.filter { app ->
                val rule = settings.ruleFor(app.packageName)
                val matchesFilter = when (filter) {
                    AppFilter.GAMES -> app.isGame
                    AppFilter.ALL -> true
                    AppFilter.SELECTED -> GameRules.shouldArm(rule, app.isGame)
                }
                matchesFilter && (query.isBlank() || app.label.contains(query, ignoreCase = true) || app.packageName.contains(query, ignoreCase = true))
            }
            if (shown.isEmpty()) {
                Text(
                    when (filter) {
                        AppFilter.GAMES -> "No installed app says it is a game. Find yours under All and set it to Always."
                        AppFilter.SELECTED -> "No app selected. Set an app to Always, or install a game."
                        AppFilter.ALL -> "No apps match."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.packageName }) { app ->
                    AppRow(app, settings.ruleFor(app.packageName), icons, iconSize, apps, onRule, onOpen = { editing = app })
                    HorizontalDivider()
                }
            }
        }
    }
    editing?.let { app ->
        OverridesSheet(app, settings, onDismiss = { editing = null }, onRule = { onRule(app.packageName, it) })
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    rule: AppRule,
    icons: LruCache<String, ImageBitmap>,
    iconSize: Int,
    apps: InstalledApps,
    onRule: (String, AppRule) -> Unit,
    onOpen: () -> Unit,
) {
    val icon by produceState(icons.get(app.packageName), app.packageName) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { apps.icon(app.packageName, iconSize)?.asImageBitmap() }
            value?.let { icons.put(app.packageName, it) }
        }
    }
    Column(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp)) { icon?.let { Image(it, contentDescription = null, modifier = Modifier.size(40.dp)) } }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(if (app.isGame) "Game" else null, overridesSummary(rule)).joinToString(" · ").ifEmpty { app.packageName },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            AppMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = rule.mode == mode,
                    onClick = { onRule(app.packageName, rule.copy(mode = mode)) },
                    shape = SegmentedButtonDefaults.itemShape(index, AppMode.entries.size),
                ) { Text(mode.label) }
            }
        }
    }
}

private fun overridesSummary(rule: AppRule): String? = listOfNotNull(
    rule.clipSeconds?.let { "$it s clips" },
    rule.quality?.label,
    rule.voice?.let { if (it) "voice on" else "voice off" },
).joinToString(", ").ifEmpty { null }

@Composable
private fun OverridesSheet(app: InstalledApp, settings: Settings, onDismiss: () -> Unit, onRule: (AppRule) -> Unit) {
    val rule = settings.ruleFor(app.packageName)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(app.label, style = MaterialTheme.typography.titleLarge)
            Text("Overrides for this app. Default uses Jarvis' general setting.", style = MaterialTheme.typography.bodySmall)

            Text("Clip length", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = rule.clipSeconds == null,
                    onClick = { onRule(rule.copy(clipSeconds = null)) },
                    label = { Text("Default (${settings.clipSeconds} s)") },
                )
                listOf(15, 30, 60, 90, 120).forEach { seconds ->
                    FilterChip(
                        selected = rule.clipSeconds == seconds,
                        onClick = { onRule(rule.copy(clipSeconds = seconds)) },
                        label = { Text("$seconds s") },
                    )
                }
            }

            Text("Quality", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = rule.quality == null,
                    onClick = { onRule(rule.copy(quality = null)) },
                    label = { Text("Default (${settings.quality.label})") },
                )
                QualityPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = rule.quality == preset,
                        onClick = { onRule(rule.copy(quality = preset)) },
                        label = { Text(preset.label) },
                    )
                }
            }

            Text("Voice trigger", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to "Default", true to "On", false to "Off").forEach { (value, label) ->
                    FilterChip(selected = rule.voice == value, onClick = { onRule(rule.copy(voice = value)) }, label = { Text(label) })
                }
            }
            Text(
                "The voice trigger (\"Jarvis clip that\") arrives in a later update; this choice is kept for it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { onRule(AppRule()) }, label = { Text("Reset this app") })
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("Done") }
            }
        }
    }
}
