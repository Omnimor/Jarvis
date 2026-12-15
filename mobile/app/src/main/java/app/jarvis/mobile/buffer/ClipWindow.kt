package app.jarvis.mobile.buffer

/**
 * Chooses which buffered frames make up a clip. Same rules as the desktop app:
 *
 * - The clip ends with the last frame shown at or before `end` (the trigger time plus the post-trigger
 *   seconds).
 * - It starts at the keyframe at or before `end - length`, because a video can only start at a keyframe
 *   when nothing is re-encoded. With a keyframe every second a 30 s clip is 30–31 s long.
 * - If the buffer holds less than `length`, the clip starts at the oldest keyframe that is there.
 * - A clip never mixes generations (capture paused and resumed, rotation, a change of quality): it only
 *   uses frames of the generation of its last frame.
 */
object ClipWindow {

    sealed interface Selection

    /** Indices into the snapshot, both inclusive. */
    data class Clip(
        val startIndex: Int,
        val endIndex: Int,
        val generation: Int,
        val startPtsUs: Long,
        val endPtsUs: Long,
    ) : Selection {
        val frameCount: Int get() = endIndex - startIndex + 1

        /** Duration a player shows: first to last frame, plus the last frame's own duration. */
        fun durationUs(frameDurationUs: Long): Long = endPtsUs - startPtsUs + frameDurationUs
    }

    data class Unavailable(val reason: String) : Selection

    fun select(snapshot: RingSnapshot, endUs: Long, lengthUs: Long): Selection {
        require(lengthUs > 0) { "clip length must be positive" }
        if (snapshot.count == 0) return Unavailable("The replay buffer is empty.")
        var last = snapshot.count - 1
        while (last >= 0 && snapshot.ptsUs[last] > endUs) last--
        if (last < 0) return Unavailable("Nothing was recorded before the clip was requested.")

        val generation = snapshot.generations[last]
        val startTarget = endUs - lengthUs
        var start = -1
        var earliestKeyFrame = -1
        var i = last
        while (i >= 0 && snapshot.generations[i] == generation) {
            if (snapshot.keyFrames[i]) {
                earliestKeyFrame = i
                if (snapshot.ptsUs[i] <= startTarget) {
                    start = i
                    break
                }
            }
            i--
        }
        if (start < 0) start = earliestKeyFrame
        if (start < 0) return Unavailable("The replay buffer has no keyframe yet; try again in a second.")
        return Clip(start, last, generation, snapshot.ptsUs[start], snapshot.ptsUs[last])
    }
}
