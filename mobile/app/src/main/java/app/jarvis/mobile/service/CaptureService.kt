package app.jarvis.mobile.service

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.jarvis.mobile.AppGraph
import app.jarvis.mobile.JLog
import app.jarvis.mobile.buffer.ClipOutcome
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.graph
import app.jarvis.mobile.settings.CaptureMode
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The foreground service that owns screen capture, the encoder and the replay buffer (through
 * [CaptureEngine]), with the ongoing notification and its Clip / Pause buffer / Stop buttons. That
 * notification is shared with [ArmService] (see [NotificationController]).
 *
 * Start-up follows the current Android rules:
 * 1. [CaptureActivity][app.jarvis.mobile.capture.CaptureActivity] starts this service while it is
 *    visible ([ACTION_PREPARE]): foreground type `specialUse` on Android 14+, because `mediaProjection`
 *    is only allowed once the user has agreed.
 * 2. The user agrees in Android's dialog ([ACTION_START]): the service switches to type
 *    `mediaProjection`, and only then asks for the MediaProjection (Android 14+ requires this order).
 */
class CaptureService : Service(), CaptureEngine.Listener {

    private lateinit var graph: AppGraph
    private val main = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var engine: CaptureEngine? = null
    private var inForeground = false
    private var screenOffRegistered = false

    private val refreshNotification = Runnable {
        if (inForeground) graph.notifications.showMain(graph.captureState.value, graph.armState.value)
    }
    private val consentTimeout = Runnable {
        if (engine == null) {
            JLog.w("No answer from the screen-capture dialog; giving up")
            graph.captureState.update { it.copy(status = CaptureStatus.IDLE) }
            finish()
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                engine?.stop(CaptureEngine.EndReason("Capture stopped because the screen turned off.", isError = false))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        graph = applicationContext.graph
        scope.launch {
            combine(graph.captureState, graph.armState) { capture, arm ->
                NotificationModel(
                    capture.status, capture.info?.height, capture.info?.fps, capture.contentHidden, capture.savingClips > 0,
                    capture.clipSeconds, capture.app, arm.armed, arm.gameAway,
                )
            }
                .distinctUntilChanged()
                .collect { if (inForeground) graph.notifications.showMain(graph.captureState.value, graph.armState.value) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PREPARE -> prepare(intent.getStringExtra(EXTRA_MODE))
            ACTION_START -> start(intent)
            ACTION_CANCEL -> cancel(intent.getStringExtra(EXTRA_MESSAGE))
            ACTION_CLIP -> clip()
            ACTION_PAUSE -> engine?.pause()
            ACTION_RESUME -> engine?.resume()
            ACTION_STOP -> stopCapture()
            ACTION_SHOW_PANEL -> graph.overlay.showPanel()
        }
        if (engine == null && !inForeground) stopSelf(startId)
        return START_NOT_STICKY // a capture cannot be restored without asking the user again
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        unregisterScreenOff()
        engine?.stop(null)
        scope.cancel()
        super.onDestroy()
    }

    private fun prepare(modeName: String?) {
        if (engine != null) return // already capturing with type mediaProjection; keep it
        // The game Jarvis is armed for, if any: its overrides apply, and its name goes into file names.
        val app = graph.armState.value.armed
        val settings = graph.settings.current.value.forApp(app?.packageName)
        val mode = modeName?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() } ?: settings.captureMode
        graph.notifications.cancelClipResult() // keep the capture notification on its own (see showsClipResults)
        graph.captureState.update {
            it.copy(
                status = CaptureStatus.WAITING_FOR_CONSENT,
                message = null,
                contentHidden = false,
                app = app,
                mode = mode,
                clipSeconds = settings.clipSeconds,
            )
        }
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (!goForeground(type)) return
        main.removeCallbacks(consentTimeout)
        main.postDelayed(consentTimeout, CONSENT_TIMEOUT_MS)
    }

    private fun start(intent: Intent) {
        main.removeCallbacks(consentTimeout)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (data == null || resultCode != Activity.RESULT_OK) {
            cancel(null)
            return
        }
        engine?.let {
            JLog.i("New capture replaces the running one")
            it.stop(null)
            engine = null
        }
        graph.captureState.update { it.copy(status = CaptureStatus.STARTING, message = null, contentHidden = false) }
        // Android 14+: the service must run as type mediaProjection *before* asking for the projection.
        if (!goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)) return
        val projection: MediaProjection? = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            JLog.e("getMediaProjection failed", e)
            null
        }
        if (projection == null) {
            graph.captureState.update {
                it.copy(status = CaptureStatus.IDLE, message = StatusMessage("Android did not hand over the screen capture. Try again.", isError = true))
            }
            finish()
            return
        }
        val app = graph.captureState.value.app
        val settings = graph.settings.current.value.forApp(app?.packageName)
        val engine = CaptureEngine(
            applicationContext, settings, graph.captureState, this, app?.label ?: CaptureEngine.MANUAL_CAPTURE_LABEL,
        )
        this.engine = engine
        graph.engine = engine
        registerScreenOff()
        engine.start(projection)
    }

    private fun cancel(message: String?) {
        main.removeCallbacks(consentTimeout)
        if (engine != null) return
        graph.captureState.update {
            it.copy(
                status = CaptureStatus.IDLE,
                message = StatusMessage(message ?: "Capture not started: the screen-capture dialog was cancelled.", isError = message != null),
            )
        }
        finish()
    }

    private fun clip() {
        if (engine == null) return
        when (val answer = graph.requestClip(TriggerSource.NOTIFICATION)) {
            CaptureEngine.ClipAnswer.Accepted -> Unit
            is CaptureEngine.ClipAnswer.Rejected -> toast(answer.message)
        }
    }

    private fun stopCapture() {
        main.removeCallbacks(consentTimeout)
        val engine = engine
        if (engine == null) {
            graph.captureState.update { it.copy(status = CaptureStatus.IDLE) }
            finish()
            return
        }
        graph.captureState.update { it.copy(status = CaptureStatus.STOPPING) }
        engine.stop(null)
    }

    // CaptureEngine.Listener: called on the engine's threads

    override fun onCaptureEnded(engine: CaptureEngine, reason: CaptureEngine.EndReason?) {
        main.post {
            if (engine !== this.engine) return@post
            unregisterScreenOff()
            graph.captureState.update {
                it.copy(
                    status = CaptureStatus.STOPPING,
                    contentHidden = false,
                    message = reason?.let { r -> StatusMessage(r.message, r.isError) } ?: it.message,
                )
            }
        }
    }

    override fun onEngineReleased(engine: CaptureEngine) {
        main.post {
            if (graph.engine === engine) graph.engine = null
            if (engine !== this.engine) return@post
            this.engine = null
            graph.captureState.update {
                it.copy(status = CaptureStatus.IDLE, info = null, savingClips = 0, contentHidden = false, app = null, mode = null)
            }
            finish()
        }
    }

    override fun onClipOutcome(engine: CaptureEngine, outcome: ClipOutcome) {
        main.post {
            when (outcome) {
                is ClipOutcome.Saved -> {
                    val clip = SavedClip(
                        uri = outcome.uri.toString(),
                        displayName = outcome.displayName,
                        durationMs = outcome.durationMs,
                        sizeBytes = outcome.sizeBytes,
                        savedAtMs = System.currentTimeMillis(),
                    )
                    graph.captureState.update { it.copy(lastClip = clip) }
                    if (graph.notifications.showsClipResults(graph.captureState.value, graph.armState.value)) {
                        graph.notifications.clipSaved(clip)
                    }
                    toast("Clip saved (${(clip.durationMs + 500) / 1000} s)")
                }
                is ClipOutcome.Failed -> {
                    graph.captureState.update { it.copy(message = StatusMessage("Clip not saved: ${outcome.message}", isError = true)) }
                    if (graph.notifications.showsClipResults(graph.captureState.value, graph.armState.value)) {
                        graph.notifications.clipFailed(outcome.message)
                    }
                    toast("Clip not saved: ${outcome.message}")
                }
            }
        }
    }

    private fun goForeground(type: Int): Boolean = try {
        ServiceCompat.startForeground(
            this, NotificationController.ID_MAIN, graph.notifications.main(graph.captureState.value, graph.armState.value), type,
        )
        inForeground = true
        // Android posts the startForeground() notification later, from its own thread. On a busy phone
        // that post can land after a newer notify() and bring back a stale notification (for example
        // "Starting…" without buttons while recording), so re-post the current one a little later.
        main.removeCallbacks(refreshNotification)
        main.postDelayed(refreshNotification, NOTIFICATION_REFRESH_MS)
        main.postDelayed(refreshNotification, NOTIFICATION_REFRESH_MS * 3)
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException, SecurityException (type not allowed right now), ...
        JLog.e("Android refused the foreground service (type $type)", e)
        graph.captureState.update {
            it.copy(status = CaptureStatus.IDLE, message = StatusMessage("Android did not allow Jarvis to capture the screen: ${e.message}", isError = true))
        }
        finish()
        false
    }

    private fun finish() {
        main.removeCallbacks(refreshNotification)
        unregisterScreenOff()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf()
    }

    private fun registerScreenOff() {
        if (screenOffRegistered) return
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        screenOffRegistered = true
    }

    private fun unregisterScreenOff() {
        if (!screenOffRegistered) return
        unregisterReceiver(screenOff)
        screenOffRegistered = false
    }

    private fun toast(text: String) {
        Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
    }

    private data class NotificationModel(
        val status: CaptureStatus,
        val height: Int?,
        val fps: Int?,
        val hidden: Boolean,
        val saving: Boolean,
        val clipSeconds: Int,
        val app: AppTarget?,
        val armed: AppTarget?,
        val gameAway: Boolean,
    )

    companion object {
        const val ACTION_PREPARE = "app.jarvis.mobile.action.PREPARE"
        const val ACTION_START = "app.jarvis.mobile.action.START"
        const val ACTION_CANCEL = "app.jarvis.mobile.action.CANCEL"
        const val ACTION_CLIP = "app.jarvis.mobile.action.CLIP"
        const val ACTION_PAUSE = "app.jarvis.mobile.action.PAUSE"
        const val ACTION_RESUME = "app.jarvis.mobile.action.RESUME"
        const val ACTION_STOP = "app.jarvis.mobile.action.STOP"
        const val ACTION_SHOW_PANEL = "app.jarvis.mobile.action.SHOW_PANEL"
        private const val EXTRA_RESULT_CODE = "app.jarvis.mobile.extra.RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "app.jarvis.mobile.extra.RESULT_DATA"
        private const val EXTRA_MESSAGE = "app.jarvis.mobile.extra.MESSAGE"
        private const val EXTRA_MODE = "app.jarvis.mobile.extra.MODE"
        private const val CONSENT_TIMEOUT_MS = 3 * 60 * 1000L
        private const val NOTIFICATION_REFRESH_MS = 1_000L

        fun prepareIntent(context: Context, mode: CaptureMode?): Intent =
            Intent(context, CaptureService::class.java).setAction(ACTION_PREPARE).putExtra(EXTRA_MODE, mode?.name)

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, CaptureService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)

        fun cancelIntent(context: Context, message: String?): Intent =
            Intent(context, CaptureService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_MESSAGE, message)

        fun actionIntent(context: Context, action: String): Intent = Intent(context, CaptureService::class.java).setAction(action)
    }
}
