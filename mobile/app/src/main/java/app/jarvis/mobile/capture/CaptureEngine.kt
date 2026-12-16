package app.jarvis.mobile.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Display
import app.jarvis.mobile.JLog
import app.jarvis.mobile.TestHooks
import app.jarvis.mobile.buffer.ClipOutcome
import app.jarvis.mobile.buffer.ClipRequest
import app.jarvis.mobile.buffer.ClipSaver
import app.jarvis.mobile.buffer.EncodedRingBuffer
import app.jarvis.mobile.buffer.RingStorage
import app.jarvis.mobile.buffer.TriggerGate
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureGeometry.Size
import app.jarvis.mobile.power.EngineStats
import app.jarvis.mobile.service.CaptureInfo
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One capture session: screen → virtual display → hardware encoder → replay buffer, plus clip saving.
 * Everything except clip saving runs on one thread ("jarvis-capture"), so the pieces never race.
 *
 * Lifecycle: [start] → recording ([pause]/[resume], [requestClip]) → [stop] or the system ends the
 * capture → clips still being saved finish → memory is freed → [Listener.onEngineReleased].
 */
class CaptureEngine(
    private val context: Context,
    private val settings: Settings,
    private val state: MutableStateFlow<CaptureState>,
    private val listener: Listener,
    /** Name of the captured app, for `{game}` in file names. */
    private val appLabel: String = MANUAL_CAPTURE_LABEL,
) : ProjectionSession.Listener, VideoEncoder.Listener {

    /** Called on the engine's own threads. */
    interface Listener {
        /** Capture has ended, because of [reason] if it was not asked for. Clips may still be saving. */
        fun onCaptureEnded(engine: CaptureEngine, reason: EndReason?)

        /** All memory is freed and every clip is saved; nothing of this engine runs any more. */
        fun onEngineReleased(engine: CaptureEngine)

        fun onClipOutcome(engine: CaptureEngine, outcome: ClipOutcome)
    }

    data class EndReason(val message: String, val isError: Boolean)

    sealed interface ClipAnswer {
        data object Accepted : ClipAnswer
        data class Rejected(val message: String) : ClipAnswer
    }

    private val thread = HandlerThread("jarvis-capture", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
    private val handler = Handler(thread.looper)
    private val gate = TriggerGate(settings.cooldownSeconds * 1000L)
    private val formats = ConcurrentHashMap<Int, MediaFormat>()

    @Volatile private var storage: RingStorage? = null
    @Volatile private var ring: EncodedRingBuffer? = null
    @Volatile private var saver: ClipSaver? = null
    @Volatile private var encoder: VideoEncoder? = null
    @Volatile private var generation = 0
    private var session: ProjectionSession? = null
    private var densityDpi = 0
    private var paused = false
    private var ended = false
    private var encoderFailures = 0
    private var pendingContentSize: Size? = null
    private var displayListenerRegistered = false

    private val framesEncoded = AtomicLong()
    private val bytesEncoded = AtomicLong()
    private val keyFramesEncoded = AtomicLong()
    @Volatile private var startedAtMs = 0L
    @Volatile private var cpuMsAtStart = 0L

    fun start(projection: MediaProjection) {
        handler.post {
            try {
                startNow(projection)
            } catch (e: Exception) {
                JLog.e("Capture did not start", e)
                if (session == null) {
                    try {
                        projection.stop()
                    } catch (stopError: Exception) {
                        JLog.w("Stopping the unused projection failed", stopError)
                    }
                }
                endCapture(EndReason(describe(e), isError = true))
            }
        }
    }

    fun pause() {
        handler.post {
            if (ended || paused) return@post
            paused = true
            session?.attach(null) // nothing is drawn for the encoder any more
            encoder?.setSuspended(true) // and it does not repeat its last frame either
            JLog.i("Buffer paused")
            publish(CaptureStatus.PAUSED)
        }
    }

    fun resume() {
        handler.post {
            if (ended || !paused) return@post
            val encoder = encoder ?: return@post
            paused = false
            // Frames from before the pause are a separate generation: a clip never jumps over the gap.
            generation++
            encoder.startGeneration(generation, System.nanoTime() / 1000) // the clock frames are stamped with
            encoder.outputFormat?.let { formats[generation] = it }
            encoder.setSuspended(false)
            session?.attach(encoder.surface)
            encoder.requestKeyFrame()
            JLog.i("Buffer resumed")
            publish(CaptureStatus.RECORDING)
        }
    }

    /**
     * Asks for a clip of the last [lengthSeconds] (at most what the buffer holds); answers at once, the clip
     * is saved in the background.
     */
    fun requestClip(source: TriggerSource, lengthSeconds: Int = settings.clipSeconds): ClipAnswer {
        val triggerUs = System.nanoTime() / 1000 // the clock video frames are stamped with
        val saver = saver
        when (state.value.status) {
            CaptureStatus.RECORDING -> Unit
            CaptureStatus.PAUSED -> return ClipAnswer.Rejected("The buffer is paused; resume it to clip.")
            else -> return ClipAnswer.Rejected("Jarvis is not recording.")
        }
        if (saver == null) return ClipAnswer.Rejected("Jarvis is not recording.")
        val decision = gate.tryAccept()
        if (!decision.accepted) {
            return ClipAnswer.Rejected("Wait %.1f s before the next clip.".format(decision.remainingMs / 1000.0))
        }
        JLog.i("Clip of $lengthSeconds s requested (${source.token})")
        saver.submit(
            ClipRequest(
                triggerUs = triggerUs,
                lengthSeconds = lengthSeconds.coerceIn(Settings.MIN_CLIP_SECONDS, Settings.MAX_CLIP_SECONDS),
                postSeconds = settings.postTriggerSeconds,
                source = source,
                appLabel = appLabel,
                filenameTemplate = settings.filenameTemplate,
            ),
        )
        state.update { it.copy(savingClips = saver.pendingCount) }
        return ClipAnswer.Accepted
    }

    /** Ends capture. Clips asked for earlier are still saved; then [Listener.onEngineReleased] follows. */
    fun stop(reason: EndReason? = null) {
        handler.post { endCapture(reason) }
    }

    fun stats(): EngineStats? {
        val ring = ring ?: return null
        return EngineStats(
            ring = ring.stats(),
            ringStorage = storage?.kind ?: "?",
            framesEncoded = framesEncoded.get(),
            bytesEncoded = bytesEncoded.get(),
            keyFramesEncoded = keyFramesEncoded.get(),
            uptimeMs = SystemClock.elapsedRealtime() - startedAtMs,
            cpuMs = Process.getElapsedCpuTime() - cpuMsAtStart,
            generation = generation,
        )
    }

    private fun startNow(projection: MediaProjection) {
        val source = DisplayInfo.realSize(context)
        densityDpi = DisplayInfo.densityDpi(context)
        val choice = EncoderSelector.choose(source, settings.quality, TestHooks.allowSoftwareEncoder)
        JLog.i(
            "Capturing a $source screen at ${choice.size}, ${choice.fps} fps, ${choice.bitrate / 1000} kbps " +
                "with ${choice.codecName} (${if (choice.hardware) "hardware" else "SOFTWARE, tests only"})",
        )
        val bytes = RingStorage.bytesFor(choice.bitrate, settings.bufferSeconds)
        val storage = RingStorage.allocate(context, bytes).also { storage = it }
        val ring = EncodedRingBuffer(storage.buffer, RingStorage.indexCapacityFor(choice.fps, settings.bufferSeconds))
        this.ring = ring
        saver = ClipSaver(context, ring, { formats[it] }, choice.frameDurationUs, ::onClipSaved)
        generation = 1
        val encoder = VideoEncoder(choice, generation, ring, handler, this).also { encoder = it }
        val session = ProjectionSession(projection, handler, this).also { session = it }
        session.createDisplay(choice.size, densityDpi, encoder.surface)
        // Android 14+ reports rotations through the projection callback; before that, follow the display.
        if (Build.VERSION.SDK_INT < 34) registerDisplayListener()
        startedAtMs = SystemClock.elapsedRealtime()
        cpuMsAtStart = Process.getElapsedCpuTime()
        publish(CaptureStatus.RECORDING)
    }

    private fun endCapture(reason: EndReason?) {
        if (ended) return
        ended = true
        handler.removeCallbacks(applyContentSize)
        unregisterDisplayListener()
        session?.release()
        session = null
        encoder?.release()
        encoder = null
        ring?.markEnded()
        reason?.let { if (it.isError) JLog.e("Capture ended: ${it.message}") else JLog.i("Capture ended: ${it.message}") }
        listener.onCaptureEnded(this, reason)
        val saver = saver
        if (saver == null) releaseMemory() else saver.shutdown(::releaseMemory)
    }

    /** Runs after the last clip is saved: frees the buffer memory and the capture thread. */
    private fun releaseMemory() {
        ring?.close()
        storage?.close()
        thread.quitSafely()
        listener.onEngineReleased(this)
    }

    private fun onClipSaved(outcome: ClipOutcome) {
        state.update { it.copy(savingClips = saver?.pendingCount ?: 0) }
        listener.onClipOutcome(this, outcome)
    }

    private fun reconfigure(choice: EncoderSelector.Choice) {
        val session = session ?: return
        val ring = ring ?: return
        session.attach(null)
        encoder?.release()
        encoder = null
        generation++
        val next = try {
            VideoEncoder(choice, generation, ring, handler, this)
        } catch (e: Exception) {
            JLog.e("The encoder could not be restarted", e)
            endCapture(EndReason(describe(e), isError = true))
            return
        }
        encoder = next
        session.resize(choice.size, densityDpi)
        if (paused) next.setSuspended(true) else session.attach(next.surface)
        publish(null)
    }

    private fun publish(status: CaptureStatus?) {
        val encoder = encoder
        val storage = storage
        state.update { current ->
            current.copy(
                status = status ?: current.status,
                info = if (encoder != null && storage != null) {
                    CaptureInfo(
                        encoderName = encoder.choice.codecName,
                        hardware = encoder.choice.hardware,
                        width = encoder.choice.size.width,
                        height = encoder.choice.size.height,
                        fps = encoder.choice.fps,
                        bitrate = encoder.choice.bitrate,
                        bufferSeconds = settings.bufferSeconds,
                        ringBytes = storage.buffer.capacity(),
                        ringStorage = storage.kind,
                    )
                } else {
                    current.info
                },
            )
        }
    }

    // ProjectionSession.Listener (capture thread)

    override fun onProjectionStopped() {
        endCapture(EndReason("Android ended the screen capture (screen locked, or stopped from the status bar).", isError = false))
    }

    override fun onCapturedContentResized(size: Size) {
        scheduleContentSize(size)
    }

    override fun onCapturedContentVisibilityChanged(visible: Boolean) {
        JLog.i(if (visible) "Captured app visible again" else "Captured app hidden")
        state.update { it.copy(contentHidden = !visible) }
    }

    // VideoEncoder.Listener (capture thread)

    override fun onOutputFormat(encoder: VideoEncoder, format: MediaFormat) {
        if (encoder === this.encoder) formats[encoder.generation] = format
    }

    override fun onFrameEncoded(encoder: VideoEncoder, bytes: Int, keyFrame: Boolean) {
        framesEncoded.incrementAndGet()
        bytesEncoded.addAndGet(bytes.toLong())
        if (keyFrame) keyFramesEncoded.incrementAndGet()
    }

    // Restarting the encoder happens after the callback has returned: a codec should not be released
    // from inside its own callback.

    override fun onReorderedFrames(encoder: VideoEncoder) {
        handler.post {
            if (encoder !== this.encoder || ended) return@post
            JLog.w("${encoder.choice.codecName} produced B-frames although none were asked for; switching to Baseline profile")
            reconfigure(EncoderSelector.withoutBFrames(encoder.choice))
        }
    }

    override fun onEncoderError(encoder: VideoEncoder, error: Exception) {
        handler.post {
            if (encoder !== this.encoder || ended) return@post
            encoderFailures++
            JLog.e("Encoder error #$encoderFailures", error)
            if (encoderFailures <= MAX_ENCODER_RESTARTS) {
                reconfigure(encoder.choice)
            } else {
                endCapture(EndReason("The video encoder keeps failing: ${error.message}", isError = true))
            }
        }
    }

    // Rotation and resizing

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) scheduleContentSize(DisplayInfo.realSize(context))
        }
    }

    private val applyContentSize = Runnable {
        val content = pendingContentSize ?: return@Runnable
        val current = encoder?.choice ?: return@Runnable
        if (ended) return@Runnable
        val next = EncoderSelector.resized(current, content) ?: return@Runnable
        if (next.size != current.size) {
            JLog.i("Captured content is now $content; encoding at ${next.size}")
            reconfigure(next)
        }
    }

    /** Rotations arrive as a burst of changes; act once they settle. */
    private fun scheduleContentSize(size: Size) {
        pendingContentSize = size
        handler.removeCallbacks(applyContentSize)
        handler.postDelayed(applyContentSize, RESIZE_SETTLE_MS)
    }

    private fun registerDisplayListener() {
        context.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, handler)
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        context.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        displayListenerRegistered = false
    }

    private fun describe(e: Exception): String = when (e) {
        is EncoderSelector.NoEncoderException -> e.message ?: "No usable video encoder."
        is SecurityException -> "Android refused the screen capture: ${e.message}"
        else -> "Capture failed: ${e.message ?: e.javaClass.simpleName}"
    }

    companion object {
        private const val MAX_ENCODER_RESTARTS = 2
        private const val RESIZE_SETTLE_MS = 300L

        /** `{game}` in file names when capture was started by hand rather than for a game. */
        const val MANUAL_CAPTURE_LABEL = "Screen"
    }
}
