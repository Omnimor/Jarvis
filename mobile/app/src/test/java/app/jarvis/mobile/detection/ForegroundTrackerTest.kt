package app.jarvis.mobile.detection

import app.jarvis.mobile.detection.ForegroundTracker.Event
import app.jarvis.mobile.detection.ForegroundTracker.Kind.PAUSED
import app.jarvis.mobile.detection.ForegroundTracker.Kind.RESUMED
import app.jarvis.mobile.detection.ForegroundTracker.Kind.STOPPED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundTrackerTest {

    private val tracker = ForegroundTracker()

    @Test
    fun theLatestResumedActivityIsInFront() {
        tracker.apply(listOf(Event(1, "launcher", "Home", RESUMED)))
        assertEquals("launcher", tracker.foreground)
        tracker.apply(listOf(Event(2, "launcher", "Home", PAUSED), Event(3, "game", "Main", RESUMED)))
        assertEquals("game", tracker.foreground)
        tracker.apply(listOf(Event(4, "game", "Main", PAUSED), Event(5, "launcher", "Home", RESUMED), Event(6, "game", "Main", STOPPED)))
        assertEquals("launcher", tracker.foreground)
    }

    @Test
    fun movingBetweenActivitiesOfOneAppKeepsItInFront() {
        tracker.apply(
            listOf(
                Event(1, "game", "Splash", RESUMED),
                Event(2, "game", "Splash", PAUSED),
                Event(3, "game", "Main", RESUMED),
                Event(4, "game", "Splash", STOPPED),
            ),
        )
        assertEquals("game", tracker.foreground)
    }

    @Test
    fun overlappingReadsGiveTheSameAnswer() {
        val first = listOf(Event(10, "game", "Main", RESUMED), Event(20, "game", "Main", PAUSED))
        val second = listOf(Event(10, "game", "Main", RESUMED), Event(20, "game", "Main", PAUSED), Event(21, "launcher", "Home", RESUMED))
        tracker.apply(first)
        tracker.apply(second) // the second read repeats the first one's last events
        assertEquals("launcher", tracker.foreground)
    }

    @Test
    fun eventsAreAppliedInTimeOrder() {
        tracker.apply(listOf(Event(30, "launcher", "Home", RESUMED), Event(10, "game", "Main", RESUMED)))
        assertEquals("launcher", tracker.foreground)
    }

    @Test
    fun nothingKnownAfterAReset() {
        tracker.apply(listOf(Event(1, "game", "Main", RESUMED)))
        tracker.reset()
        assertNull(tracker.foreground)
    }

    @Test
    fun splitScreenShowsTheMostRecentlyResumedApp() {
        tracker.apply(listOf(Event(1, "game", "Main", RESUMED), Event(2, "chat", "Main", RESUMED)))
        assertEquals("chat", tracker.foreground)
        tracker.apply(listOf(Event(3, "chat", "Main", PAUSED)))
        assertEquals("game", tracker.foreground)
    }
}
