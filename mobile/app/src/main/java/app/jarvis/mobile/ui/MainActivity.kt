package app.jarvis.mobile.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.core.content.ContextCompat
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
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.SavedClip
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.ui.theme.JarvisTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    /** Capture works without notifications, but then the Clip button only shows in Android's task manager. */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startActivity(CaptureActivity.intent(this)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            JarvisTheme {
                val state by graph.captureState.collectAsStateWithLifecycle()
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
                val notificationsAllowed by produceState(graph.notifications.canPost(), lifecycle) {
                    // Re-checked whenever Jarvis comes back to the front (e.g. from Android's settings).
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { value = graph.notifications.canPost() }
                }
                HomeScreen(
                    state = state,
                    settings = settings,
                    live = live,
                    notificationsAllowed = notificationsAllowed,
                    actions = HomeActions(
                        openNotificationSettings = ::openNotificationSettings,
                        start = ::startCapture,
                        clip = ::clipNow,
                        pause = { graph.engine?.pause() },
                        resume = { graph.engine?.resume() },
                        stop = { startService(CaptureService.actionIntent(this, CaptureService.ACTION_STOP)) },
                        captureMode = { mode: CaptureMode -> lifecycleScope.launch { graph.settings.update { it.copy(captureMode = mode) } } },
                        quality = { preset: QualityPreset -> lifecycleScope.launch { graph.settings.update { it.copy(quality = preset) } } },
                        openClip = ::openClip,
                        shareClip = ::shareClip,
                        shareReport = { shareReport(live) },
                    ),
                )
            }
        }
    }

    private fun startCapture() {
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startActivity(CaptureActivity.intent(this))
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
        }
    }

    private fun clipNow() {
        val engine = graph.engine ?: return
        when (val answer = engine.requestClip(TriggerSource.APP_BUTTON)) {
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
        val report = DebugReport.build(this, graph.captureState.value, graph.settings.current.value, live?.stats, live?.rates)
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Jarvis Mobile debug report")
            .putExtra(Intent.EXTRA_TEXT, report)
        startActivity(Intent.createChooser(intent, "Share debug report"))
    }
}
