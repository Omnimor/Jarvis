package app.jarvis.mobile.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipWindowTest {

    private val second = 1_000_000L
    private val frameUs = 33_333L // 30 fps

    /** [seconds] of 30 fps frames starting at [startUs], a keyframe every second. */
    private fun frames(
        seconds: Int,
        startUs: Long = 100 * second,
        keyEvery: Int = 30,
        generation: (Int) -> Int = { 1 },
        firstKeyAt: Int = 0,
    ): RingSnapshot {
        val n = seconds * 30
        return RingSnapshot(
            firstSeq = 1000,
            ptsUs = LongArray(n) { startUs + it * frameUs },
            sizes = IntArray(n) { 100 },
            keyFrames = BooleanArray(n) { it >= firstKeyAt && (it - firstKeyAt) % keyEvery == 0 },
            generations = IntArray(n) { generation(it) },
        )
    }

    private fun clip(selection: ClipWindow.Selection): ClipWindow.Clip {
        assertTrue("expected a clip, got $selection", selection is ClipWindow.Clip)
        return selection as ClipWindow.Clip
    }

    @Test
    fun aFullBufferGivesThirtyToThirtyOneSeconds() {
        val snap = frames(60)
        val end = snap.ptsUs.last()
        val c = clip(ClipWindow.select(snap, end, 30 * second))
        assertEquals(snap.count - 1, c.endIndex)
        assertTrue(snap.keyFrames[c.startIndex])
        val duration = c.durationUs(frameUs)
        assertTrue("duration $duration", duration in 30 * second..31 * second + frameUs)
        // It is the latest keyframe at or before end - 30 s.
        assertTrue(snap.ptsUs[c.startIndex] <= end - 30 * second)
        assertTrue(snap.ptsUs[c.startIndex] + second > end - 30 * second)
    }

    @Test
    fun theClipEndsAtTheLastFrameAtOrBeforeTheTrigger() {
        val snap = frames(60)
        val trigger = snap.ptsUs[1200] + 10 // between frames 1200 and 1201
        val c = clip(ClipWindow.select(snap, trigger, 10 * second))
        assertEquals(1200, c.endIndex)
        assertEquals(snap.ptsUs[1200], c.endPtsUs)
    }

    @Test
    fun aShortBufferStartsAtTheOldestKeyframe() {
        val snap = frames(12, firstKeyAt = 7) // oldest frames are P-frames whose keyframe was evicted
        val c = clip(ClipWindow.select(snap, snap.ptsUs.last(), 30 * second))
        assertEquals(7, c.startIndex)
        assertEquals(snap.count - 1, c.endIndex)
    }

    @Test
    fun aClipNeverSpansGenerations() {
        // Generation 1 for 40 s, then generation 2 (e.g. after a rotation) for 10 s.
        val snap = frames(50, generation = { if (it < 40 * 30) 1 else 2 }, keyEvery = 30)
        val c = clip(ClipWindow.select(snap, snap.ptsUs.last(), 30 * second))
        assertEquals(2, c.generation)
        assertEquals(40 * 30, c.startIndex)
        for (i in c.startIndex..c.endIndex) assertEquals(2, snap.generations[i])
    }

    @Test
    fun aTriggerBeforeAGenerationChangeUsesTheOlderGeneration() {
        val snap = frames(50, generation = { if (it < 40 * 30) 1 else 2 })
        val trigger = snap.ptsUs[40 * 30 - 1]
        val c = clip(ClipWindow.select(snap, trigger, 30 * second))
        assertEquals(1, c.generation)
        assertEquals(40 * 30 - 1, c.endIndex)
        assertTrue(c.durationUs(frameUs) in 30 * second..31 * second + frameUs)
    }

    @Test
    fun postTriggerTimeExtendsTheEnd() {
        val snap = frames(60)
        val trigger = snap.ptsUs[900]
        val c = clip(ClipWindow.select(snap, trigger + 5 * second, 30 * second))
        assertEquals(900 + 150, c.endIndex)
    }

    @Test
    fun sparseKeyframesStillStartOnAKeyframe() {
        val snap = frames(60, keyEvery = 300) // a keyframe only every 10 s
        val c = clip(ClipWindow.select(snap, snap.ptsUs.last(), 30 * second))
        assertTrue(snap.keyFrames[c.startIndex])
        assertTrue(c.durationUs(frameUs) in 30 * second..40 * second + frameUs)
    }

    @Test
    fun emptyBufferAndNoKeyframeAreReported() {
        val empty = RingSnapshot(0, LongArray(0), IntArray(0), BooleanArray(0), IntArray(0))
        assertTrue(ClipWindow.select(empty, 0, second) is ClipWindow.Unavailable)
        val noKeys = frames(5, keyEvery = Int.MAX_VALUE, firstKeyAt = Int.MAX_VALUE)
        assertTrue(ClipWindow.select(noKeys, noKeys.ptsUs.last(), second) is ClipWindow.Unavailable)
    }

    @Test
    fun aTriggerBeforeEveryFrameIsReported() {
        val snap = frames(5)
        assertTrue(ClipWindow.select(snap, snap.ptsUs.first() - 1, second) is ClipWindow.Unavailable)
    }

    @Test
    fun aTriggerAfterTheNewestFrameUsesTheNewestFrame() {
        // With a static screen no frames arrive; the clip still ends at the newest one.
        val snap = frames(40)
        val c = clip(ClipWindow.select(snap, snap.ptsUs.last() + 3 * second, 30 * second))
        assertEquals(snap.count - 1, c.endIndex)
    }
}
