package app.jarvis.mobile.detection

/**
 * Works out which app is in front from Android's activity events (resumed, paused, stopped), as read
 * from Usage access. The app in front is the one whose activity was resumed most recently and has not
 * been paused or stopped since.
 *
 * Events may be applied more than once (each read overlaps the previous one a little so none is lost at
 * the boundary); applying them again in time order gives the same result.
 */
class ForegroundTracker {

    enum class Kind { RESUMED, PAUSED, STOPPED }

    data class Event(val timeMs: Long, val packageName: String, val className: String, val kind: Kind)

    private val resumed = HashMap<Pair<String, String>, Long>()

    fun reset() {
        resumed.clear()
    }

    fun apply(events: List<Event>) {
        for (event in events.sortedBy { it.timeMs }) { // stable: same-millisecond events keep their order
            val activity = event.packageName to event.className
            when (event.kind) {
                Kind.RESUMED -> resumed[activity] = event.timeMs
                Kind.PAUSED, Kind.STOPPED -> resumed.remove(activity)
            }
        }
    }

    /** The package in front, or null if no resumed activity is known (for example right after a reset). */
    val foreground: String? get() = resumed.maxByOrNull { it.value }?.key?.first
}
