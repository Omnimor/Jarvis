package app.jarvis.mobile.buffer

import java.nio.ByteBuffer

/**
 * The replay buffer: encoded video frames, exactly as the hardware encoder produced them, kept in one
 * fixed block of memory used as a ring, plus an index of those frames. Raw frames are never stored.
 *
 * Bytes are addressed by a "virtual position" that only grows; virtual position p lives at
 * `p % capacityBytes` in the block. A frame is never split across the end of the block: if it does not
 * fit before the end, it is written at the start instead. Writing a frame evicts the oldest frames
 * whose bytes it would overwrite, and the oldest frame when the index is full.
 *
 * Thread-safety: one writer (the encoder callback) and any number of readers (clip saving). Every call
 * is short (at most one frame copy) and synchronised, so saving a clip never stalls the encoder for
 * longer than copying one frame.
 */
class EncodedRingBuffer(storage: ByteBuffer, val indexCapacity: Int) {

    init {
        require(storage.capacity() > 0) { "the buffer needs some memory" }
        require(indexCapacity >= 2) { "the index needs room for at least two frames" }
    }

    private val arena: ByteBuffer = storage.duplicate().also { it.clear() }

    /** Size of the memory block in bytes. */
    val capacityBytes: Int = arena.capacity()

    private val positions = LongArray(indexCapacity)
    private val sizes = IntArray(indexCapacity)
    private val presentationUs = LongArray(indexCapacity)
    private val keyFrames = BooleanArray(indexCapacity)
    private val generations = IntArray(indexCapacity)

    private var head = 0L // sequence number of the oldest frame kept
    private var tail = 0L // sequence number the next frame gets
    private var writePosition = 0L
    private var evicted = 0L
    private var keyFramesKept = 0

    @Volatile
    private var ended = false
    private var closed = false

    /** True once capture has stopped and no more frames will arrive. */
    val isEnded: Boolean get() = ended

    /**
     * Appends the bytes between [frame]'s position and limit as one frame and returns its sequence
     * number. [frame]'s position is advanced to its limit.
     */
    fun append(frame: ByteBuffer, ptsUs: Long, keyFrame: Boolean, generation: Int): Long {
        // Returns -1, writing nothing, once the buffer is closed.
        val size = frame.remaining()
        require(size in 1..capacityBytes) { "a frame of $size bytes does not fit in a $capacityBytes-byte buffer" }
        synchronized(this) {
            if (closed) return -1
            var start = writePosition
            val offset = (start % capacityBytes).toInt()
            if (offset + size > capacityBytes) start += capacityBytes - offset // continue at the start of the block
            val end = start + size
            while (head < tail && positions[slot(head)] < end - capacityBytes) evictOldest()
            if (tail - head == indexCapacity.toLong()) evictOldest()

            val at = (start % capacityBytes).toInt()
            arena.clear()
            arena.position(at)
            arena.limit(at + size)
            arena.put(frame)

            val s = slot(tail)
            positions[s] = start
            sizes[s] = size
            presentationUs[s] = ptsUs
            keyFrames[s] = keyFrame
            generations[s] = generation
            if (keyFrame) keyFramesKept++
            writePosition = end
            return tail++
        }
    }

    /**
     * Copies frame [seq] into [dst], which must have room for it (see [RingSnapshot.sizes]), and flips
     * [dst] for reading. Returns false, leaving [dst] cleared, if the frame is no longer in the buffer.
     */
    fun copyFrame(seq: Long, dst: ByteBuffer): Boolean {
        synchronized(this) {
            dst.clear()
            if (closed || seq < head || seq >= tail) return false
            val s = slot(seq)
            val size = sizes[s]
            require(dst.capacity() >= size) { "frame $seq has $size bytes, the destination only ${dst.capacity()}" }
            val at = (positions[s] % capacityBytes).toInt()
            arena.clear()
            arena.position(at)
            arena.limit(at + size)
            dst.put(arena)
            dst.flip()
            return true
        }
    }

    /** A copy of the index of every frame currently kept, oldest first. */
    fun snapshot(): RingSnapshot = synchronized(this) {
        val count = (tail - head).toInt()
        val pts = LongArray(count)
        val frameSizes = IntArray(count)
        val keys = BooleanArray(count)
        val gens = IntArray(count)
        for (i in 0 until count) {
            val s = slot(head + i)
            pts[i] = presentationUs[s]
            frameSizes[i] = sizes[s]
            keys[i] = keyFrames[s]
            gens[i] = generations[s]
        }
        RingSnapshot(head, pts, frameSizes, keys, gens)
    }

    /** Presentation time of the newest frame, or null while the buffer is empty. */
    fun newestPtsUs(): Long? = synchronized(this) { if (tail == head) null else presentationUs[slot(tail - 1)] }

    fun stats(): RingStats = synchronized(this) {
        val frames = (tail - head).toInt()
        RingStats(
            frames = frames,
            keyFrames = keyFramesKept,
            usedBytes = if (frames == 0) 0 else writePosition - positions[slot(head)],
            capacityBytes = capacityBytes,
            spanUs = if (frames < 2) 0 else presentationUs[slot(tail - 1)] - presentationUs[slot(head)],
            evictedFrames = evicted,
            totalFrames = tail,
        )
    }

    /** Marks the end of capture: waiting clip saves stop waiting for newer frames. */
    fun markEnded() {
        ended = true
    }

    /**
     * Stops all access to the memory block; afterwards [append] writes nothing and [copyFrame] copies
     * nothing. Call it before freeing the memory, so a late reader can never touch freed memory.
     */
    fun close() {
        synchronized(this) {
            closed = true
            ended = true
        }
    }

    private fun evictOldest() {
        if (keyFrames[slot(head)]) keyFramesKept--
        head++
        evicted++
    }

    private fun slot(seq: Long): Int = (seq % indexCapacity).toInt()
}

/** The index of the frames in an [EncodedRingBuffer] at one moment. Frame `i` has sequence number `firstSeq + i`. */
class RingSnapshot(
    val firstSeq: Long,
    val ptsUs: LongArray,
    val sizes: IntArray,
    val keyFrames: BooleanArray,
    val generations: IntArray,
) {
    val count: Int get() = ptsUs.size

    fun seqAt(index: Int): Long = firstSeq + index
}

data class RingStats(
    val frames: Int,
    val keyFrames: Int,
    /** Bytes between the oldest kept frame and the write position (memory actually holding frames). */
    val usedBytes: Long,
    val capacityBytes: Int,
    /** Time between the oldest and newest kept frame. */
    val spanUs: Long,
    val evictedFrames: Long,
    /** Frames written since the buffer was created. */
    val totalFrames: Long,
)
