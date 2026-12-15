package app.jarvis.mobile

import android.content.Context
import app.jarvis.mobile.capture.CaptureEngine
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

    /** What the UI and the notification show. Written by the capture service only. */
    val captureState = MutableStateFlow(CaptureState())

    /** The running capture, if any; the debug panel reads its statistics. */
    @Volatile
    var engine: CaptureEngine? = null
}
