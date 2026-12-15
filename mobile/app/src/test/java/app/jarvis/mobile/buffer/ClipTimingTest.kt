package app.jarvis.mobile.buffer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipTimingTest {

    private val s = 1_000_000L
    private val frame = 33_333L

    private fun frames(fromUs: Long, count: Int) = LongArray(count) { fromUs + it * frame }

    @Test
    fun aNormalClipIsOnlyShiftedToZero() {
        val pts = frames(100 * s, 931) // keyframe 0.4 s before the requested start, then 31 s of frames
        val plan = ClipTiming.plan(pts, requestedStartUs = 100 * s + 400_000, requestedEndUs = pts.last(), frameDurationUs = frame)
        assertArrayEquals(LongArray(pts.size) { pts[it] - pts[0] }, plan.ptsUs)
        assertEquals(plan.ptsUs.last() + frame, plan.durationUs)
    }

    @Test
    fun aStillScreenAtTheEndKeepsTheLastFrameUntilTheTrigger() {
        val pts = frames(100 * s, 600) // 20 s of frames, then the screen stood still for 10 s
        val trigger = pts.last() + 10 * s
        val plan = ClipTiming.plan(pts, requestedStartUs = trigger - 30 * s, requestedEndUs = trigger, frameDurationUs = frame)
        assertEquals(trigger - pts[0], plan.durationUs)
    }

    @Test
    fun aStillScreenAtTheStartDoesNotMakeTheClipLonger() {
        // A keyframe and a few repeats 50 s ago (still screen), then normal frames for the last 30 s.
        val still = longArrayOf(50 * s, 50 * s + 250_000, 50 * s + 500_000)
        val moving = frames(70 * s, 900)
        val pts = still + moving
        val trigger = moving.last()
        val plan = ClipTiming.plan(pts, requestedStartUs = trigger - 30 * s, requestedEndUs = trigger, frameDurationUs = frame)
        assertTrue("duration ${plan.durationUs}", plan.durationUs in 30 * s..30 * s + frame + 10_000)
        assertEquals(0L, plan.ptsUs[0])
        for (i in 1 until plan.ptsUs.size) assertTrue(plan.ptsUs[i] > plan.ptsUs[i - 1])
        // Everything from the requested start on keeps its real spacing.
        val firstReal = still.size
        assertEquals(moving[1] - moving[0], plan.ptsUs[firstReal + 1] - plan.ptsUs[firstReal])
    }

    @Test
    fun aKeyframeWithinTheSlackIsUsedAsItIs() {
        val pts = frames(100 * s, 960) // keyframe 1.2 s before the requested start
        val plan = ClipTiming.plan(pts, requestedStartUs = 101_200_000, requestedEndUs = pts.last(), frameDurationUs = frame)
        assertArrayEquals(LongArray(pts.size) { pts[it] - pts[0] }, plan.ptsUs)
    }

    @Test
    fun withoutAnEndMarkerTheLastFrameLastsAsLongAsThePreviousOne() {
        val pts = longArrayOf(0, 40_000, 70_000)
        val plan = ClipTiming.plan(pts, 0, 5 * s, frame, canSetLastFrameDuration = false)
        assertEquals(100_000L, plan.durationUs)
    }

    @Test
    fun equalTimestampsBecomeStrictlyIncreasing() {
        val plan = ClipTiming.plan(longArrayOf(10, 10, 10, 20), requestedStartUs = 0, requestedEndUs = 20, frameDurationUs = frame)
        for (i in 1 until plan.ptsUs.size) assertTrue(plan.ptsUs[i] > plan.ptsUs[i - 1])
    }

    @Test
    fun aSingleFrameLastsAtLeastOneFrame() {
        val plan = ClipTiming.plan(longArrayOf(5 * s), requestedStartUs = 0, requestedEndUs = 5 * s, frameDurationUs = frame)
        assertArrayEquals(longArrayOf(0), plan.ptsUs)
        assertEquals(frame, plan.durationUs)
    }
}
