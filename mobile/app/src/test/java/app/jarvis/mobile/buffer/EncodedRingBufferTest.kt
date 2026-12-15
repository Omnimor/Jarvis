package app.jarvis.mobile.buffer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class EncodedRingBufferTest {

    private fun frame(seq: Int, size: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(size) { (seq * 31 + it).toByte() })

    private fun expected(seq: Int, size: Int) = ByteArray(size) { (seq * 31 + it).toByte() }

    private fun read(ring: EncodedRingBuffer, seq: Long, capacity: Int = 4096): ByteArray? {
        val dst = ByteBuffer.allocate(capacity)
        if (!ring.copyFrame(seq, dst)) return null
        return ByteArray(dst.remaining()).also { dst.get(it) }
    }

    @Test
    fun framesComeBackExactlyAsWritten() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(1000), 16)
        val sizes = listOf(100, 1, 250, 37)
        sizes.forEachIndexed { i, size -> assertEquals(i.toLong(), ring.append(frame(i, size), i * 1000L, i == 0, 1)) }
        sizes.forEachIndexed { i, size -> assertArrayEquals(expected(i, size), read(ring, i.toLong())) }
        val snap = ring.snapshot()
        assertEquals(0L, snap.firstSeq)
        assertArrayEquals(sizes.toIntArray(), snap.sizes)
        assertArrayEquals(longArrayOf(0, 1000, 2000, 3000), snap.ptsUs)
        assertArrayEquals(booleanArrayOf(true, false, false, false), snap.keyFrames)
        assertEquals(3000L, ring.newestPtsUs())
    }

    @Test
    fun appendAdvancesTheSourceAndRespectsItsPositionAndLimit() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(100), 4)
        val src = ByteBuffer.wrap(byteArrayOf(9, 1, 2, 3, 9))
        src.position(1).limit(4)
        ring.append(src, 0, true, 0)
        assertEquals(4, src.position())
        assertArrayEquals(byteArrayOf(1, 2, 3), read(ring, 0))
    }

    @Test
    fun oldestFramesAreEvictedWhenBytesRunOut() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(1000), 64)
        repeat(25) { ring.append(frame(it, 100), it.toLong(), it % 5 == 0, 0) }
        // Only the last 10 frames of 100 bytes fit in 1000 bytes.
        val snap = ring.snapshot()
        assertEquals(15L, snap.firstSeq)
        assertEquals(10, snap.count)
        assertNull(read(ring, 14))
        for (seq in 15..24) assertArrayEquals(expected(seq, 100), read(ring, seq.toLong()))
        val stats = ring.stats()
        assertEquals(15L, stats.evictedFrames)
        assertEquals(25L, stats.totalFrames)
        assertEquals(2, stats.keyFrames) // frames 15 and 20
        assertEquals(1000L, stats.usedBytes)
    }

    @Test
    fun aFrameThatDoesNotFitBeforeTheEndWrapsWholeToTheStart() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(1000), 64)
        ring.append(frame(0, 400), 0, true, 0) // [0, 400)
        ring.append(frame(1, 400), 1, false, 0) // [400, 800)
        ring.append(frame(2, 300), 2, false, 0) // 800 + 300 > 1000: written at [1000, 1300) = offset 0
        assertNull("frame 0 was overwritten", read(ring, 0))
        assertArrayEquals(expected(1, 400), read(ring, 1))
        assertArrayEquals(expected(2, 300), read(ring, 2))
        ring.append(frame(3, 450), 3, true, 0) // [1300, 1750): overwrites frame 1 at [400, 800)
        assertNull(read(ring, 1))
        assertArrayEquals(expected(2, 300), read(ring, 2))
        assertArrayEquals(expected(3, 450), read(ring, 3))
    }

    @Test
    fun theIndexEvictsTheOldestFrameWhenFull() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(1_000_000), 8)
        repeat(20) { ring.append(frame(it, 10), it.toLong(), true, 0) }
        val snap = ring.snapshot()
        assertEquals(12L, snap.firstSeq)
        assertEquals(8, snap.count)
        for (seq in 12..19) assertArrayEquals(expected(seq, 10), read(ring, seq.toLong()))
    }

    @Test
    fun aFrameAsLargeAsTheWholeBufferEvictsEverythingElse() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(100), 8)
        ring.append(frame(0, 30), 0, true, 0)
        ring.append(frame(1, 100), 1, true, 0)
        assertEquals(1, ring.snapshot().count)
        assertArrayEquals(expected(1, 100), read(ring, 1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aFrameLargerThanTheBufferIsRejected() {
        EncodedRingBuffer(ByteBuffer.allocate(100), 8).append(frame(0, 101), 0, true, 0)
    }

    @Test
    fun unknownSequenceNumbersCopyNothing() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(100), 8)
        assertNull(read(ring, 0))
        ring.append(frame(0, 10), 0, true, 0)
        assertNull(read(ring, 1))
        assertNull(read(ring, -1))
        assertNull(ring.snapshot().let { if (it.count == 1) null else it })
    }

    @Test
    fun spanAndGenerationsAreReported() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(10_000), 64)
        repeat(30) { ring.append(frame(it, 10), 1_000_000L + it * 33_333L, it % 10 == 0, if (it < 15) 1 else 2) }
        assertEquals(29 * 33_333L, ring.stats().spanUs)
        val gens = ring.snapshot().generations
        assertEquals(1, gens.first())
        assertEquals(2, gens.last())
    }

    @Test
    fun readersNeverSeeTornFramesWhileTheWriterKeepsWriting() {
        // A writer fills the ring as fast as it can while a reader copies frames out. Every frame the
        // reader manages to copy must be byte-for-byte the frame that was written under that number.
        val ring = EncodedRingBuffer(ByteBuffer.allocateDirect(64 * 1024), 256)
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<String?>(null)
        val writer = thread {
            var seq = 0
            while (!stop.get()) {
                val size = 1 + (seq * 7919) % 3000
                ring.append(frame(seq, size), seq.toLong(), seq % 30 == 0, 0)
                seq++
            }
        }
        val dst = ByteBuffer.allocateDirect(4096)
        var copied = 0
        val deadline = System.nanoTime() + 1_500_000_000L
        while (System.nanoTime() < deadline && failure.get() == null) {
            val snap = ring.snapshot()
            for (i in 0 until snap.count) {
                val seq = snap.seqAt(i)
                if (!ring.copyFrame(seq, dst)) continue
                val bytes = ByteArray(dst.remaining()).also { dst.get(it) }
                val size = 1 + (seq.toInt() * 7919) % 3000
                if (!bytes.contentEquals(expected(seq.toInt(), size))) {
                    failure.set("frame $seq came back corrupted")
                    break
                }
                copied++
            }
        }
        stop.set(true)
        writer.join()
        assertNull(failure.get())
        assertTrue("the reader copied frames", copied > 100)
    }

    @Test
    fun markEndedIsVisible() {
        val ring = EncodedRingBuffer(ByteBuffer.allocate(10), 2)
        assertFalse(ring.isEnded)
        ring.markEnded()
        assertTrue(ring.isEnded)
    }
}
