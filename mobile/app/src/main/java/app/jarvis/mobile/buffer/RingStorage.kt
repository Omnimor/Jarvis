package app.jarvis.mobile.buffer

import android.app.ActivityManager
import android.content.Context
import android.os.SharedMemory
import app.jarvis.mobile.JLog
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max

/**
 * The memory behind an [EncodedRingBuffer]: shared memory (RAM, outside the Java heap) normally, or a
 * memory-mapped file in the app's cache when RAM is short or the buffer is very large, so Android can
 * write it out to storage instead of keeping it all in RAM.
 */
sealed class RingStorage : Closeable {
    abstract val buffer: ByteBuffer

    /** "RAM" or "file", for the debug screen. */
    abstract val kind: String

    private class Shared(bytes: Int) : RingStorage() {
        private val memory: SharedMemory = SharedMemory.create("jarvis-replay", bytes)
        override val buffer: ByteBuffer = memory.mapReadWrite()
        override val kind = "RAM"

        override fun close() {
            SharedMemory.unmap(buffer)
            memory.close()
        }
    }

    private class Mapped(private val file: File, bytes: Int) : RingStorage() {
        private val raf = RandomAccessFile(file, "rw").apply { setLength(bytes.toLong()) }
        override val buffer: ByteBuffer = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, bytes.toLong())
        override val kind = "file"

        override fun close() {
            raf.close()
            file.delete()
        }
    }

    companion object {
        /** Extra seconds kept beyond the buffer length, so frames a clip needs are not overwritten while it is saved. */
        const val SAVE_MARGIN_SECONDS = 10

        /** Headroom over the nominal bitrate: the encoder's real bitrate swings with the picture. */
        private const val BITRATE_HEADROOM = 1.5
        private const val MIN_BYTES = 8 * 1024 * 1024
        private const val MAX_BYTES = 1536 * 1024 * 1024
        private const val MAX_RAM_BYTES = 256 * 1024 * 1024

        fun bytesFor(bitrate: Int, bufferSeconds: Int): Int {
            val bytes = bitrate / 8.0 * (bufferSeconds + SAVE_MARGIN_SECONDS) * BITRATE_HEADROOM
            return bytes.toLong().coerceIn(MIN_BYTES.toLong(), MAX_BYTES.toLong()).toInt()
        }

        /** Room in the index for twice the expected number of frames. */
        fun indexCapacityFor(fps: Int, bufferSeconds: Int): Int = max(256, fps * (bufferSeconds + SAVE_MARGIN_SECONDS) * 2)

        fun allocate(context: Context, bytes: Int): RingStorage {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
            val ramIsShort = activityManager.isLowRamDevice || memory.lowMemory || memory.availMem < bytes.toLong() * 4
            if (!ramIsShort && bytes <= MAX_RAM_BYTES) {
                try {
                    return Shared(bytes)
                } catch (e: Exception) {
                    JLog.w("Could not reserve ${bytes / 1_048_576} MB of RAM for the replay buffer; using a file", e)
                }
            } else {
                JLog.i("Replay buffer of ${bytes / 1_048_576} MB goes to a file (low RAM: $ramIsShort)")
            }
            return Mapped(File(context.cacheDir, "replay-buffer.bin"), bytes)
        }
    }
}
