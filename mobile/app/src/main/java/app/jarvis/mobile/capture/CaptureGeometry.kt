package app.jarvis.mobile.capture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Video size arithmetic; pure so it can be unit-tested. */
object CaptureGeometry {

    data class Size(val width: Int, val height: Int) {
        val isLandscape: Boolean get() = width > height
        override fun toString(): String = "${width}x$height"
    }

    /** Aspect-ratio error up to which a size counts as exact (black bars of about one pixel). */
    private const val ASPECT_TOLERANCE = 0.0025

    /**
     * The size to encode a [source] screen at so its short side is about [shortSide] pixels, keeping
     * its orientation. Never upscales. Both sides are multiples of [align] (16 suits every hardware
     * encoder). Prefers a slightly smaller size with the screen's exact aspect ratio, because the
     * system letterboxes the mirrored screen into the video: a wrong ratio means black bars.
     */
    fun scaledSize(source: Size, shortSide: Int, align: Int = 16): Size {
        require(source.width > 0 && source.height > 0) { "invalid source size $source" }
        require(shortSide >= align) { "short side $shortSide is below the alignment $align" }
        val srcShort = min(source.width, source.height)
        val srcLong = max(source.width, source.height)
        val aspect = srcLong.toDouble() / srcShort
        val firstShort = alignDown(min(shortSide, srcShort), align)
        val lowestShort = max(align, (firstShort * 0.9).roundToInt())

        var best: Pair<Int, Int>? = null
        var short = firstShort
        while (short >= lowestShort) {
            val long = min(alignNearest(short * aspect, align), alignDown(srcLong, align))
            if (abs(long.toDouble() / short - aspect) / aspect <= ASPECT_TOLERANCE) {
                best = short to long
                break
            }
            short -= align
        }
        val (s, l) = best ?: (firstShort to min(alignNearest(firstShort * aspect, align), alignDown(srcLong, align)))
        return if (source.width >= source.height) Size(l, s) else Size(s, l)
    }

    /** Short sides to try, best first, when the encoder rejects a size: the preset's, then smaller ones. */
    fun fallbackShortSides(preferred: Int): List<Int> =
        (listOf(preferred) + listOf(1080, 900, 720, 600, 540, 480).filter { it < preferred }).distinct()

    private fun alignDown(value: Int, align: Int): Int = max(align, value / align * align)

    private fun alignNearest(value: Double, align: Int): Int = max(align, (value / align).roundToInt() * align)

    @Suppress("unused")
    private fun alignNearest(value: Int, align: Int): Int = alignNearest(value.toDouble(), align)
}
