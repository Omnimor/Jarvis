package app.jarvis.mobile.capture

import app.jarvis.mobile.capture.CaptureGeometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CaptureGeometryTest {

    private fun check(source: Size, shortSide: Int, expected: Size) {
        val got = CaptureGeometry.scaledSize(source, shortSide)
        assertEquals("$source at ${shortSide}p", expected, got)
        assertEquals(0, got.width % 16)
        assertEquals(0, got.height % 16)
    }

    @Test
    fun twentyByNineScreensScaleExactly() {
        check(Size(2400, 1080), 720, Size(1600, 720))
        check(Size(1080, 2400), 720, Size(720, 1600))
    }

    @Test
    fun nineteenAndAHalfByNineScreensKeepTheirAspectRatio() {
        // Galaxy S22-S24 class screens (2340x1080).
        val got = CaptureGeometry.scaledSize(Size(2340, 1080), 720)
        assertTrue(got.isLandscape)
        assertTrue("short side ${got.height}", got.height in 640..720)
        assertTrue(abs(got.width.toDouble() / got.height - 2340.0 / 1080) / (2340.0 / 1080) <= 0.0025)
    }

    @Test
    fun neverUpscales() {
        val got = CaptureGeometry.scaledSize(Size(1280, 720), 1080)
        assertTrue(got.width <= 1280 && got.height <= 720)
    }

    @Test
    fun orientationIsKept() {
        assertTrue(!CaptureGeometry.scaledSize(Size(1080, 2340), 540).isLandscape)
        assertTrue(CaptureGeometry.scaledSize(Size(3120, 1440), 540).isLandscape)
    }

    @Test
    fun fallbackSizesGoDown() {
        assertEquals(listOf(1080, 900, 720, 600, 540, 480), CaptureGeometry.fallbackShortSides(1080))
        assertEquals(listOf(720, 600, 540, 480), CaptureGeometry.fallbackShortSides(720))
        assertEquals(listOf(500, 480), CaptureGeometry.fallbackShortSides(500))
    }
}
