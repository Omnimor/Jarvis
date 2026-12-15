package app.jarvis.mobile.capture

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.jarvis.mobile.settings.CaptureMode

/**
 * The intent for Android's screen-capture dialog. Android asks the user every time capture starts;
 * apps cannot skip or remember this. Which choices the dialog offers depends on the Android version:
 *
 * - Android 17+: "one app" or "entire screen", with the user's preferred one preselected.
 * - Android 14-16: one app → the dialog offers both (the system picks the default); entire screen →
 *   only the screen.
 * - Android 10-13: always the entire screen.
 */
object ConsentRequest {

    fun intent(context: Context, mode: CaptureMode): Intent {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        return when {
            mode == CaptureMode.ENTIRE_SCREEN && Build.VERSION.SDK_INT >= 34 ->
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            Build.VERSION.SDK_INT >= 37 -> manager.createScreenCaptureIntent(oneAppFirst())
            Build.VERSION.SDK_INT >= 34 -> manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            else -> manager.createScreenCaptureIntent()
        }
    }

    @RequiresApi(37)
    private fun oneAppFirst(): MediaProjectionConfig = MediaProjectionConfig.Builder()
        .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_APP, true)
        .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, true)
        .setInitiallySelectedSource(MediaProjectionConfig.PROJECTION_SOURCE_APP)
        .build()
}
