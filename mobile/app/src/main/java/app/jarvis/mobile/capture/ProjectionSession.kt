package app.jarvis.mobile.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.view.Surface
import app.jarvis.mobile.JLog
import app.jarvis.mobile.capture.CaptureGeometry.Size

/**
 * A screen-capture session: the MediaProjection the user allowed, and the one virtual display it may
 * create (Android 14+ forbids a second one per consent). The display can be pointed at a new encoder
 * surface, or at none while paused, without asking the user again.
 */
class ProjectionSession(
    private val projection: MediaProjection,
    private val handler: Handler,
    private val listener: Listener,
) {
    interface Listener {
        /** The user or the system ended the capture (status-bar chip, screen lock on Android 15+, another app capturing). */
        fun onProjectionStopped()

        /** Android 14+: the captured app or screen changed size, e.g. rotated. */
        fun onCapturedContentResized(size: Size)

        /** Android 14+: the captured app was hidden or shown again. */
        fun onCapturedContentVisibilityChanged(visible: Boolean)
    }

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            listener.onProjectionStopped()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) listener.onCapturedContentResized(Size(width, height))
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            listener.onCapturedContentVisibilityChanged(isVisible)
        }
    }

    private var display: VirtualDisplay? = null
    private var released = false

    init {
        // Android 14+ requires the callback before the virtual display is created.
        projection.registerCallback(callback, handler)
    }

    fun createDisplay(size: Size, densityDpi: Int, surface: Surface) {
        check(display == null) { "the virtual display exists already" }
        display = projection.createVirtualDisplay(
            "Jarvis replay buffer",
            size.width,
            size.height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            handler,
        ) ?: throw IllegalStateException("Android did not create the capture display")
    }

    /** Points the capture at [surface]; null pauses it (nothing is drawn or encoded). */
    fun attach(surface: Surface?) {
        display?.surface = surface
    }

    fun resize(size: Size, densityDpi: Int) {
        display?.resize(size.width, size.height, densityDpi)
    }

    fun release() {
        if (released) return
        released = true
        display?.release()
        display = null
        projection.unregisterCallback(callback)
        try {
            projection.stop()
        } catch (e: Exception) {
            JLog.w("Stopping the projection failed", e)
        }
    }
}
