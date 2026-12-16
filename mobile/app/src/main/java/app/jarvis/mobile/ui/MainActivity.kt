package app.jarvis.mobile.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.graph
import app.jarvis.mobile.power.DebugReport
import app.jarvis.mobile.power.RateSampler
import app.jarvis.mobile.service.ArmService
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.SavedClip
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.settings.Settings
import app.jarvis.mobile.ui.theme.JarvisTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private enum class Screen { HOME, APPS, SETTINGS }

    /** Runs once Android's notification question has been answered (either way). */
    private var afterNotificationAnswer: (() -> Unit)? = null

    /** Works without notifications too, but then the Start/Clip buttons only show in Android's task manager. */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        afterNotificationAnswer?.invoke()
        afterNotificationAnswer = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            JarvisTheme {
                val state by graph.captureState.collectAsStateWithLifecycle()
                val arm by graph.armState.collectAsStateWithLifecycle()
                val settings by graph.settings.current.collectAsStateWithLifecycle()
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                val live by produceState<LiveStats?>(null, lifecycle) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        val sampler = RateSampler()
                        while (true) {
                            val stats = graph.engine?.stats()
                            val rates = sampler.sample(stats)
                            value = stats?.let { LiveStats(it, rates) }
                            delay(1000)
                        }
                    }
                }
                // Re-read whenever Jarvis comes back to the front, e.g. from Android's settings.
                val permissions by produceState(PermissionState.read(this), lifecycle) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        value = PermissionState.read(this@MainActivity)
                        graph.overlay.refresh()
                    }
                }
                LaunchedEffect(settings.autoArm, permissions.usageAccess) { syncWatcher() }

                var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
                BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }
                when (screen) {
                    Screen.HOME -> HomeScreen(
                        state = state,
                        arm = arm,
                        settings = settings,
                        live = live,
                        permissions = permissions,
                        notificationsAllowed = graph.notifications.canPost(),
                        actions = HomeActions(
                            openNotificationSettings = { PermissionScreens.notifications(this) },
                            autoArm = ::setAutoArm,
                            grantUsageAccess = { PermissionScreens.usageAccess(this) },
                            grantOverlay = { PermissionScreens.overlay(this) },
                            allowBackground = { PermissionScreens.batteryUnrestricted(this) },
                            openAppInfo = { PermissionScreens.appInfo(this) },
                            openApps = { screen = Screen.APPS },
                            openSettings = { screen = Screen.SETTINGS },
                            start = { withNotificationPermission { startActivity(CaptureActivity.intent(this)) } },
                            clip = ::clipNow,
                            pause = { graph.engine?.pause() },
                            resume = { graph.engine?.resume() },
                            stop = { startService(CaptureService.actionIntent(this, CaptureService.ACTION_STOP)) },
                            captureMode = { mode: CaptureMode -> update { it.copy(captureMode = mode) } },
                            quality = { preset: QualityPreset -> update { it.copy(quality = preset) } },
                            openClip = ::openClip,
                            shareClip = ::shareClip,
                            shareReport = { shareReport(live) },
                        ),
                    )
                    Screen.APPS -> AppsScreen(
                        apps = graph.apps,
                        settings = settings,
                        onBack = { screen = Screen.HOME },
                        onRule = { packageName, rule -> update { it.copy(appRules = it.appRules + (packageName to rule)) } },
                    )
                    Screen.SETTINGS -> SettingsScreen(settings, onBack = { screen = Screen.HOME }, update = ::update)
                }
            }
        }
    }

    private fun update(transform: (Settings) -> Settings) {
        lifecycleScope.launch { graph.settings.update(transform) }
    }

    private fun setAutoArm(on: Boolean) {
        if (on) withNotificationPermission { update { it.copy(autoArm = true) } } else update { it.copy(autoArm = false) }
    }

    /** Watches for games while "Start with games" is on and Jarvis has Usage access; stops otherwise. */
    private fun syncWatcher() {
        lifecycleScope.launch {
            val settings = graph.settings.load()
            if (settings.autoArm && PermissionState.read(this@MainActivity).usageAccess) {
                ArmService.start(this@MainActivity)
            } else if (graph.armState.value.watching) {
                ArmService.stop(this@MainActivity)
            }
        }
    }

    private fun withNotificationPermission(then: () -> Unit) {
        val needed = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needed) {
            afterNotificationAnswer = then
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            then()
        }
    }

    private fun clipNow() {
        when (val answer = graph.requestClip(TriggerSource.APP_BUTTON)) {
            CaptureEngine.ClipAnswer.Accepted -> Toast.makeText(this, "Saving clip…", Toast.LENGTH_SHORT).show()
            is CaptureEngine.ClipAnswer.Rejected -> Toast.makeText(this, answer.message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openClip(clip: SavedClip) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(clip.uri.toUri(), "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No app to play videos is installed.", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareClip(clip: SavedClip) {
        val intent = Intent(Intent.ACTION_SEND).setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, clip.uri.toUri())
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Share clip"))
    }

    private fun shareReport(live: LiveStats?) {
        val report = DebugReport.build(
            this, graph.captureState.value, graph.armState.value, graph.settings.current.value, live?.stats, live?.rates,
        )
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Jarvis Mobile debug report")
            .putExtra(Intent.EXTRA_TEXT, report)
        startActivity(Intent.createChooser(intent, "Share debug report"))
    }
}
