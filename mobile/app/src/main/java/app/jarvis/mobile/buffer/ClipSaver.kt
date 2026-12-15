package app.jarvis.mobile.buffer

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import app.jarvis.mobile.JLog
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Saves clips on its own thread, one at a time, so saving never touches the encoder's thread. A clip is
 * muxed into an MP4 straight from the replay buffer (no re-encoding) and written to MediaStore
 * (Movies/Jarvis), where it stays hidden from other apps until it is complete.
 */
class ClipSaver(
    private val context: Context,
    private val ring: EncodedRingBuffer,
    private val formatFor: (generation: Int) -> MediaFormat?,
    private val frameDurationUs: Long,
    private val onOutcome: (ClipOutcome) -> Unit,
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "jarvis-saver").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val pending = AtomicInteger()

    /** Clips asked for and not finished yet. */
    val pendingCount: Int get() = pending.get()

    fun submit(request: ClipRequest) {
        pending.incrementAndGet()
        try {
            executor.execute {
                val outcome = try {
                    save(request)
                } catch (e: ClipException) {
                    JLog.w("Clip not saved: ${e.message}")
                    ClipOutcome.Failed(request, e.message ?: "Unknown error")
                } catch (e: Exception) {
                    JLog.e("Clip not saved", e)
                    ClipOutcome.Failed(request, "Saving failed: ${e.message ?: e.javaClass.simpleName}")
                }
                pending.decrementAndGet()
                onOutcome(outcome)
            }
        } catch (e: RejectedExecutionException) {
            pending.decrementAndGet()
            onOutcome(ClipOutcome.Failed(request, "Capture has stopped"))
        }
    }

    /** Runs [then] on the saving thread once every clip asked for so far is finished, then stops the thread. */
    fun shutdown(then: () -> Unit) {
        try {
            executor.execute(then)
        } catch (e: RejectedExecutionException) {
            then()
        }
        executor.shutdown()
    }

    private fun save(request: ClipRequest): ClipOutcome {
        val endUs = request.triggerUs + request.postSeconds * 1_000_000L
        waitForFramesUpTo(endUs)
        val snapshot = ring.snapshot()
        val clip = when (val selection = ClipWindow.select(snapshot, endUs, request.lengthSeconds * 1_000_000L)) {
            is ClipWindow.Unavailable -> throw ClipException(selection.reason)
            is ClipWindow.Clip -> selection
        }
        val format = formatFor(clip.generation) ?: throw ClipException("The encoder has not started producing video yet.")

        var bytes = 0L
        var largestFrame = 0
        for (i in clip.startIndex..clip.endIndex) {
            bytes += snapshot.sizes[i]
            largestFrame = max(largestFrame, snapshot.sizes[i])
        }
        requireFreeSpace(bytes)

        val framePts = LongArray(clip.frameCount) { snapshot.ptsUs[clip.startIndex + it] }
        val timing = ClipTiming.plan(
            framePts,
            requestedStartUs = endUs - request.lengthSeconds * 1_000_000L,
            requestedEndUs = minOf(endUs, System.nanoTime() / 1000),
            frameDurationUs = frameDurationUs,
            canSetLastFrameDuration = CAN_SET_LAST_FRAME_DURATION,
        )
        val durationUs = timing.durationUs
        val stem = FileNamer.render(
            request.filenameTemplate,
            FileNamer.Context(request.appLabel, LocalDateTime.now(), durationUs / 1e6, request.source.token),
        )
        val target = MediaStoreClip.create(context.contentResolver, stem)
        try {
            target.open().use { writeMp4(it.fileDescriptor, format, snapshot, clip, timing, largestFrame) }
            val (name, size) = target.publish()
            JLog.i("Saved $name: ${clip.frameCount} frames, ${durationUs / 1000} ms, $size bytes")
            return ClipOutcome.Saved(request, target.uri, name, durationUs / 1000, size)
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    /**
     * Waits until a frame shown after [endUs] is in the buffer, so every frame up to [endUs] has left
     * the encoder. Gives up a second after [endUs] (a static screen produces few frames) or when capture
     * stops.
     */
    private fun waitForFramesUpTo(endUs: Long) {
        val deadlineUs = endUs + WAIT_GRACE_US
        while (true) {
            val newest = ring.newestPtsUs()
            if (newest != null && newest >= endUs) return
            if (ring.isEnded || System.nanoTime() / 1000 >= deadlineUs) return
            Thread.sleep(WAIT_STEP_MS)
        }
    }

    private fun writeMp4(
        fd: FileDescriptor,
        format: MediaFormat,
        snapshot: RingSnapshot,
        clip: ClipWindow.Clip,
        timing: ClipTiming.Plan,
        largestFrame: Int,
    ) {
        val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            val frame = ByteBuffer.allocateDirect(largestFrame)
            val info = MediaCodec.BufferInfo()
            for (i in clip.startIndex..clip.endIndex) {
                if (!ring.copyFrame(snapshot.seqAt(i), frame)) {
                    throw ClipException("The replay buffer moved on before the clip was copied. Try a shorter clip.")
                }
                val flags = if (snapshot.keyFrames[i]) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, frame.remaining(), timing.ptsUs[i - clip.startIndex], flags)
                muxer.writeSampleData(track, frame, info)
            }
            if (CAN_SET_LAST_FRAME_DURATION) {
                // An empty end-of-stream sample sets how long the last frame shows (documented for MP4).
                frame.clear().limit(0)
                info.set(0, 0, timing.endUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                muxer.writeSampleData(track, frame, info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private fun requireFreeSpace(clipBytes: Long) {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val free = StatFs(dir.path).availableBytes
        if (free < clipBytes + MIN_FREE_BYTES) {
            throw ClipException("Not enough free storage for the clip (${free / 1_048_576} MB free).")
        }
    }

    private companion object {
        /** MediaMuxer takes the last frame's duration from an empty end-of-stream sample (Android 12+). */
        val CAN_SET_LAST_FRAME_DURATION = Build.VERSION.SDK_INT >= 31
        const val WAIT_GRACE_US = 1_000_000L
        const val WAIT_STEP_MS = 40L
        const val MIN_FREE_BYTES = 64L * 1024 * 1024
    }
}

/** A clip file in MediaStore's Movies/Jarvis, pending (invisible to other apps) until [publish]. */
class MediaStoreClip private constructor(private val resolver: ContentResolver, val uri: Uri) {

    fun open(): ParcelFileDescriptor =
        resolver.openFileDescriptor(uri, "rw") ?: throw ClipException("Android did not open the clip file.")

    /** Makes the clip visible; returns its final file name (MediaStore renames duplicates) and size. */
    fun publish(): Pair<String, Long> {
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) return it.getString(0) to it.getLong(1)
        }
        return (uri.lastPathSegment ?: "clip") to 0L
    }

    fun delete() {
        try {
            resolver.delete(uri, null, null)
        } catch (e: Exception) {
            JLog.w("Could not delete the unfinished clip $uri", e)
        }
    }

    companion object {
        val RELATIVE_DIR: String = Environment.DIRECTORY_MOVIES + "/Jarvis"

        fun create(resolver: ContentResolver, stem: String): MediaStoreClip {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$stem.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
                put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: throw ClipException("Android did not create the clip file.")
            return MediaStoreClip(resolver, uri)
        }
    }
}
