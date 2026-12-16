package app.jarvis.mobile.capture

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.update
import app.jarvis.mobile.JLog
import app.jarvis.mobile.graph
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.StatusMessage
import app.jarvis.mobile.settings.CaptureMode

/**
 * Invisible activity that shows Android's screen-capture dialog and hands the answer to
 * [CaptureService].
 *
 * The service is started *before* the dialog, while this activity is visible: Android only lets an app
 * start a foreground service, and later use the microphone from it, while the app is in the foreground.
 * In "one app" mode Android brings the chosen app to the front before it returns the answer, so by then
 * Jarvis is in the background.
 */
class CaptureActivity : ComponentActivity() {

    private lateinit var consent: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Registered without a lifecycle owner so the answer is delivered at once, even while this
        // activity is stopped behind the chosen app.
        consent = activityResultRegistry.register(KEY_CONSENT, ActivityResultContracts.StartActivityForResult(), ::onConsent)
        if (savedInstanceState == null) askForConsent()
    }

    override fun onDestroy() {
        consent.unregister()
        super.onDestroy()
    }

    private fun askForConsent() {
        val mode = intent.getStringExtra(EXTRA_MODE)?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() }
            ?: graph.settings.current.value.forApp(graph.armState.value.armed?.packageName).captureMode
        try {
            ContextCompat.startForegroundService(this, CaptureService.prepareIntent(this, mode))
        } catch (e: Exception) {
            JLog.e("Could not start the capture service", e)
            graph.captureState.update {
                it.copy(message = StatusMessage("Android did not let Jarvis start capturing: ${e.message}", isError = true))
            }
            finish()
            return
        }
        try {
            consent.launch(ConsentRequest.intent(this, mode))
        } catch (e: Exception) {
            JLog.e("Could not show the screen-capture dialog", e)
            startService(CaptureService.cancelIntent(this, "Android's screen-capture dialog could not be shown."))
            finish()
        }
    }

    private fun onConsent(result: ActivityResult) {
        val data = result.data
        try {
            if (result.resultCode == RESULT_OK && data != null) {
                startService(CaptureService.startIntent(this, result.resultCode, data))
            } else {
                startService(CaptureService.cancelIntent(this, null))
            }
        } catch (e: IllegalStateException) {
            JLog.e("The capture service was gone when the screen-capture answer arrived", e)
        }
        finish()
    }

    companion object {
        private const val KEY_CONSENT = "screen-capture-consent"
        private const val EXTRA_MODE = "app.jarvis.mobile.extra.CAPTURE_MODE"

        /** Starts capture; [mode] overrides the setting (the tests use the entire screen). */
        fun intent(context: Context, mode: CaptureMode? = null): Intent =
            Intent(context, CaptureActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { if (mode != null) putExtra(EXTRA_MODE, mode.name) }
    }
}
