package app.jarvis.mobile.buffer

import kotlin.math.max

/**
 * The timestamps a clip's frames get in the MP4. Pure, so it can be unit-tested.
 *
 * Two things differ from simply shifting the frames to start at zero:
 *
 * - **A still screen at the end.** Android only sends frames when the screen changes, so the last
 *   frame can be seconds older than the moment the clip was asked for. It is kept on screen until then
 *   (the end of the clip), instead of the clip ending early.
 * - **A still screen at the start.** Encoders count keyframes in frames, so after a still period the
 *   keyframe a clip has to start from can be far older than the requested start. If it is more than
 *   [START_SLACK_US] older, the frames before the requested start are squeezed into its first
 *   milliseconds: they still decode (every later frame depends on them), but the clip starts at the
 *   requested time instead of growing by the whole still period. With a keyframe every second, as
 *   normally, nothing is squeezed and the clip starts at its keyframe.
 */
object ClipTiming {
    /** A keyframe this much older than the requested start is used as it is (the keyframe interval plus some). */
    const val START_SLACK_US = 1_500_000L
    private const val SQUEEZE_STEP_US = 1_000L

    class Plan(
        /** Presentation time of each frame in the MP4; the first is 0. */
        val ptsUs: LongArray,
        /** When the last frame stops showing, on the same scale: the clip's duration. */
        val endUs: Long,
    ) {
        val durationUs: Long get() = endUs
    }

    /**
     * @param framePts presentation times of the clip's frames, keyframe first, in capture order.
     * @param requestedStartUs the trigger time minus the clip length.
     * @param requestedEndUs when the clip should end: the trigger time plus the post-trigger time, at
     *   most the time saving began.
     * @param frameDurationUs one frame at the chosen frame rate.
     * @param canSetLastFrameDuration whether the muxer can be told how long the last frame lasts
     *   (Android 12+). Without it the last frame lasts as long as the one before it.
     */
    fun plan(
        framePts: LongArray,
        requestedStartUs: Long,
        requestedEndUs: Long,
        frameDurationUs: Long,
        canSetLastFrameDuration: Boolean = true,
    ): Plan {
        require(framePts.isNotEmpty()) { "a clip needs at least one frame" }
        val floor = if (framePts.first() < requestedStartUs - START_SLACK_US) requestedStartUs else framePts.first()
        val squeezed = framePts.count { it < floor }
        val out = LongArray(framePts.size) { i ->
            if (i < squeezed) floor - (squeezed - i) * SQUEEZE_STEP_US else framePts[i]
        }
        for (i in 1 until out.size) {
            if (out[i] <= out[i - 1]) out[i] = out[i - 1] + 1 // MP4 needs strictly increasing times
        }
        val base = out[0]
        for (i in out.indices) out[i] -= base
        val end = when {
            canSetLastFrameDuration -> max(out.last() + frameDurationUs, requestedEndUs - base)
            out.size >= 2 -> out.last() + (out.last() - out[out.size - 2])
            else -> out.last() + frameDurationUs
        }
        return Plan(out, end)
    }
}
