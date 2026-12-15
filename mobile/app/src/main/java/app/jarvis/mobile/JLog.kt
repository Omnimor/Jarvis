package app.jarvis.mobile

import android.util.Log
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Logging to logcat plus the last few hundred lines in memory, for the debug report. */
object JLog {
    private const val TAG = "Jarvis"
    private const val MAX_LINES = 400
    private val lines = ArrayDeque<String>()
    private val stamp = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun d(message: String) {
        Log.d(TAG, message)
    }

    fun i(message: String) {
        Log.i(TAG, message)
        remember("I", message, null)
    }

    fun w(message: String, error: Throwable? = null) {
        Log.w(TAG, message, error)
        remember("W", message, error)
    }

    fun e(message: String, error: Throwable? = null) {
        Log.e(TAG, message, error)
        remember("E", message, error)
    }

    fun recent(): List<String> = synchronized(lines) { lines.toList() }

    private fun remember(level: String, message: String, error: Throwable?) {
        val text = buildString {
            append(LocalTime.now().format(stamp)).append(' ').append(level).append(' ').append(message)
            if (error != null) append(" (").append(error.javaClass.simpleName).append(": ").append(error.message).append(')')
        }
        synchronized(lines) {
            if (lines.size == MAX_LINES) lines.removeFirst()
            lines.addLast(text)
        }
    }
}
