package app.jarvis.mobile

import android.content.Context
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.detection.InstalledApps
import app.jarvis.mobile.overlay.OverlayController
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.NotificationController
import app.jarvis.mobile.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** The app's long-lived objects, created once in [JarvisApp]. */
class AppGraph(context: Context) {
    val context: Context = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(this.context, scope)
    val notifications = NotificationController(this.context)
    val apps = InstalledApps(this.context)

    /** What the UI and the notification show. Written by the capture service only. */
    val captureState = MutableStateFlow(CaptureState())

    /** Game detection and arming. Written by the arming service only. */
    val armState = MutableStateFlow(ArmState())

    /** The running capture, if any; the debug panel reads its statistics. */
    @Volatile
    var engine: CaptureEngine? = null

    /** The bubble and the control panel drawn over other apps. */
    val overlay = OverlayController(this.context, this)

    /** Asks the running capture for a clip of the current clip length. */
    fun requestClip(source: TriggerSource): CaptureEngine.ClipAnswer {
        val engine = engine ?: return CaptureEngine.ClipAnswer.Rejected("Jarvis is not recording.")
        return engine.requestClip(source, captureState.value.clipSeconds)
    }
}
