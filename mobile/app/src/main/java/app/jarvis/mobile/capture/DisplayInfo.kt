package app.jarvis.mobile.capture

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import app.jarvis.mobile.capture.CaptureGeometry.Size

/** The phone's built-in screen. Works from a service (no window or activity needed). */
object DisplayInfo {

    /** Full screen size in pixels in the current orientation, system bars included. */
    fun realSize(context: Context): Size {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val point = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(point)
        return Size(point.x, point.y)
    }

    fun densityDpi(context: Context): Int = context.resources.displayMetrics.densityDpi
}
