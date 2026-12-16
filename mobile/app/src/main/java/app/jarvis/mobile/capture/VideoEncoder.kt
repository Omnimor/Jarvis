package app.jarvis.mobile.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.view.Surface
import app.jarvis.mobile.JLog
import app.jarvis.mobile.buffer.EncodedRingBuffer

/**
 * One hardware H.264 encoder fed by a Surface (the screen capture renders straight into it, so raw
 * frames never pass through the app). Every encoded frame goes into the replay buffer, tagged with the
 * current [generation]. All callbacks run on [handler]'s thread.
 */
class VideoEncoder(
    val choice: EncoderSelector.Choice,
    generation: Int,
    private val ring: EncodedRingBuffer,
    private val handler: Handler,
    private val listener: Listener,
) {
    interface Listener {
        fun onOutputFormat(encoder: VideoEncoder, format: MediaFormat)
        fun onFrameEncoded(encoder: VideoEncoder, bytes: Int, keyFrame: Boolean)

        /** The encoder produced B-frames (frames out of order) although none were asked for. */
        fun onReorderedFrames(encoder: VideoEncoder)
        fun onEncoderError(encoder: VideoEncoder, error: Exception)
    }

    /** Generation stamped on the frames from now on; bumped when capture resumes after a pause. */
    @Volatile
    var generation: Int = generation
        private set

    /** Frames stamped before this time (µs, the frames' clock) belong to before the current generation. */
    @Volatile
    private var generationStartUs = Long.MIN_VALUE

    /** Frames dropped in the current generation because they were stamped before it started. */
    private var staleFrames = 0

    /** The encoder's output description (with SPS/PPS), needed to write MP4 files. */
    @Volatile
    var outputFormat: MediaFormat? = null
        private set

    @Volatile
    private var released = false
    private var lastPtsUs = Long.MIN_VALUE
    private var lastKeyFramePtsUs = Long.MIN_VALUE
    private var lastKeyFrameRequestNs = 0L
    private var reorderReported = false

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // input comes from the Surface

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            handleOutput(codec, index, info)
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (!released) listener.onEncoderError(this@VideoEncoder, e)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            outputFormat = format
            listener.onOutputFormat(this@VideoEncoder, format)
        }
    }

    private val codec: MediaCodec = MediaCodec.createByCodecName(choice.codecName)

    /** Where the screen capture draws. */
    val surface: Surface = try {
        configure()
        codec.createInputSurface().also { codec.start() }
    } catch (e: Exception) {
        codec.release()
        throw e
    }

    /**
     * Starts a new generation: capture resumes after a pause at [nowUs] (the frames' clock). When the
     * encoder resumes, its input re-sends the last frame from before the pause, stamped with that old
     * time plus [REPEAT_FRAME_AFTER_US]; such frames are dropped, or a clip would stretch over the pause.
     */
    fun startGeneration(generation: Int, nowUs: Long) {
        generationStartUs = nowUs - STALE_FRAME_TOLERANCE_US
        staleFrames = 0
        this.generation = generation
    }

    fun requestKeyFrame() {
        if (released) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            lastKeyFrameRequestNs = System.nanoTime()
        } catch (e: IllegalStateException) {
            JLog.w("Could not request a keyframe", e)
        }
    }

    /**
     * Suspended, the encoder drops every input frame, including the repeats of the last frame it would
     * otherwise make on a still screen: nothing is encoded while capture is paused.
     */
    fun setSuspended(suspended: Boolean) {
        if (released) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (suspended) 1 else 0) })
        } catch (e: IllegalStateException) {
            JLog.w("Could not ${if (suspended) "suspend" else "resume"} the encoder", e)
        }
    }

    /** Stops and frees the encoder. Call on [handler]'s thread. */
    fun release() {
        if (released) return
        released = true
        try {
            codec.stop()
        } catch (e: Exception) {
            JLog.d("Encoder stop: ${e.message}")
        }
        codec.release()
        surface.release()
    }

    private enum class Tier { FULL, WITHOUT_PROFILE, MINIMAL }

    /** Vendor encoders reject settings they do not know; fall back to fewer settings rather than fail. */
    private fun configure() {
        var lastError: Exception? = null
        for (tier in Tier.entries) {
            try {
                codec.setCallback(callback, handler)
                codec.configure(format(tier), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                if (tier != Tier.FULL) JLog.w("${choice.codecName} rejected some settings; using the $tier configuration")
                return
            } catch (e: Exception) {
                if (e !is IllegalArgumentException && e !is IllegalStateException) throw e
                JLog.w("${choice.codecName} rejected the $tier configuration", e)
                lastError = e
                codec.reset()
            }
        }
        throw lastError ?: IllegalStateException("the encoder could not be configured")
    }

    private fun format(tier: Tier): MediaFormat =
        MediaFormat.createVideoFormat(EncoderSelector.MIME, choice.size.width, choice.size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, choice.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, choice.fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_INTERVAL_S)
            // A still screen produces no new frames; repeat the last one now and then so a clip still
            // reaches its full length and keeps getting keyframes.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_FRAME_AFTER_US)
            if (tier != Tier.MINIMAL) {
                // Screens refresh at up to 120-144 Hz; never encode more frames than the chosen rate.
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, choice.fps.toFloat())
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (choice.variableBitrate) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
            }
            if (tier == Tier.FULL) {
                // Tells the encoder the real frame rate, so it can run at the lowest clock that keeps up.
                setInteger(MediaFormat.KEY_OPERATING_RATE, choice.fps)
                choice.profile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                choice.level?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
            }
        }

    private fun handleOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (released) return
        try {
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (!isConfig && info.size > 0) {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null) {
                    buffer.limit(info.offset + info.size)
                    buffer.position(info.offset)
                    val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val pts = info.presentationTimeUs
                    if (pts < generationStartUs) {
                        // From before the pause (see startGeneration). It took the keyframe asked for on
                        // resuming, so ask again: the first real frame must be able to start a clip.
                        if (staleFrames++ == 0) {
                            JLog.i("Dropped a frame from before the pause (stamped ${(generationStartUs - pts) / 1000} ms early)")
                        }
                        if (keyFrame) requestKeyFrame()
                        codec.releaseOutputBuffer(index, false)
                        return
                    }
                    if (lastPtsUs != Long.MIN_VALUE && pts < lastPtsUs && !reorderReported) {
                        reorderReported = true
                        listener.onReorderedFrames(this)
                    }
                    if (pts > lastPtsUs) lastPtsUs = pts
                    ring.append(buffer, pts, keyFrame, generation)
                    if (keyFrame) {
                        lastKeyFramePtsUs = pts
                    } else {
                        keepKeyFramesFrequent(pts)
                    }
                    listener.onFrameEncoded(this, info.size, keyFrame)
                }
            }
            codec.releaseOutputBuffer(index, false)
        } catch (e: IllegalStateException) {
            if (!released) listener.onEncoderError(this, e)
        }
    }

    /**
     * Encoders count the keyframe interval in frames. When few frames arrive (still screen, menus)
     * keyframes get rare and clips would start much earlier than asked; ask for one when it has been
     * too long.
     */
    private fun keepKeyFramesFrequent(ptsUs: Long) {
        if (lastKeyFramePtsUs == Long.MIN_VALUE) return
        if (ptsUs - lastKeyFramePtsUs < MAX_KEYFRAME_GAP_US) return
        if (System.nanoTime() - lastKeyFrameRequestNs < KEYFRAME_REQUEST_SPACING_NS) return
        requestKeyFrame()
    }

    private companion object {
        const val KEYFRAME_INTERVAL_S = 1f
        const val REPEAT_FRAME_AFTER_US = 250_000L

        /** The first frame drawn after resuming may carry a time a little before the resume call. */
        const val STALE_FRAME_TOLERANCE_US = 50_000L
        const val MAX_KEYFRAME_GAP_US = 1_500_000L
        const val KEYFRAME_REQUEST_SPACING_NS = 1_000_000_000L
    }
}
