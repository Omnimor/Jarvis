package app.jarvis.mobile.detection

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process

/**
 * Finds the app in front through Usage access. Android has no event for "another app came to the
 * front" that ordinary apps can listen to, so the arming service calls [poll] every few seconds while
 * the screen is on; each call reads only the events since the previous one.
 */
class ForegroundAppMonitor(context: Context, private val clockMs: () -> Long = System::currentTimeMillis) {

    private val usage = context.getSystemService(UsageStatsManager::class.java)
    private val tracker = ForegroundTracker()
    private var readUntilMs = 0L

    /** Reads new activity events and returns the package in front (null if unknown). */
    fun poll(): String? {
        val now = clockMs()
        val from = if (readUntilMs == 0L) now - FIRST_LOOK_BACK_MS else readUntilMs - OVERLAP_MS
        tracker.apply(read(from.coerceAtMost(now - 1), now))
        readUntilMs = now
        return tracker.foreground
    }

    /** Forget what is known, e.g. after the screen was off; the next [poll] looks back a while again. */
    fun reset() {
        tracker.reset()
        readUntilMs = 0L
    }

    private fun read(fromMs: Long, toMs: Long): List<ForegroundTracker.Event> {
        val events = try {
            usage.queryEvents(fromMs, toMs)
        } catch (e: SecurityException) { // Usage access was taken away
            null
        } ?: return emptyList()
        val event = UsageEvents.Event()
        val result = ArrayList<ForegroundTracker.Event>()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val kind = when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> ForegroundTracker.Kind.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED -> ForegroundTracker.Kind.PAUSED
                UsageEvents.Event.ACTIVITY_STOPPED, ACTIVITY_DESTROYED -> ForegroundTracker.Kind.STOPPED
                else -> continue
            }
            result += ForegroundTracker.Event(event.timeStamp, event.packageName, event.className.orEmpty(), kind)
        }
        return result
    }

    companion object {
        private const val FIRST_LOOK_BACK_MS = 30 * 60_000L
        private const val OVERLAP_MS = 2_000L

        /** Android's (hidden) event for a destroyed activity; treated like "stopped". */
        private const val ACTIVITY_DESTROYED = 24

        /** True if the user has given Jarvis Usage access (Settings → Apps → Special access). */
        fun hasAccess(context: Context): Boolean {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            return if (mode == AppOpsManager.MODE_DEFAULT) {
                context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
            } else {
                mode == AppOpsManager.MODE_ALLOWED
            }
        }
    }
}
