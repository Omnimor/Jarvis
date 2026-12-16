package app.jarvis.mobile.overlay

import app.jarvis.mobile.overlay.BubbleGeometry.Area
import app.jarvis.mobile.service.AppTarget
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.settings.BubbleEdge
import app.jarvis.mobile.settings.BubbleSettings
import app.jarvis.mobile.settings.CaptureMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleTest {

    private val area = Area(left = 0, top = 100, right = 1080, bottom = 2300) // 2200 px usable height

    @Test
    fun placesOnTheChosenEdgeAtTheStoredHeight() {
        assertEquals(BubbleGeometry.Position(10, 100), BubbleGeometry.place(area, 120, 120, BubbleEdge.LEFT, 0f, margin = 10))
        assertEquals(BubbleGeometry.Position(950, 2180), BubbleGeometry.place(area, 120, 120, BubbleEdge.RIGHT, 1f, margin = 10))
        assertEquals(1140, BubbleGeometry.place(area, 120, 120, BubbleEdge.LEFT, 0.5f, margin = 0).y)
    }

    @Test
    fun aDroppedBubbleSnapsToTheNearerEdge() {
        assertEquals(BubbleEdge.LEFT to 0.5f, BubbleGeometry.snap(area, 120, 120, x = 300, y = 1140))
        val (edge, fraction) = BubbleGeometry.snap(area, 120, 120, x = 700, y = 100)
        assertEquals(BubbleEdge.RIGHT, edge)
        assertEquals(0f, fraction, 0.001f)
    }

    @Test
    fun theStoredPositionSurvivesARotation() {
        val (edge, fraction) = BubbleGeometry.snap(area, 120, 120, x = 950, y = 640)
        val landscape = Area(left = 80, top = 0, right = 2300, bottom = 1080)
        val position = BubbleGeometry.place(landscape, 120, 120, edge, fraction, margin = 0)
        assertEquals(2180, position.x)
        assertEquals(((1080 - 120) * fraction).toInt().toFloat(), position.y.toFloat(), 1f)
    }

    @Test
    fun draggingStopsAtTheScreenEdges() {
        assertEquals(BubbleGeometry.Position(0, 100), BubbleGeometry.clamp(area, 120, 120, x = -50, y = -10))
        assertEquals(BubbleGeometry.Position(960, 2180), BubbleGeometry.clamp(area, 120, 120, x = 2000, y = 9000))
    }

    @Test
    fun noBubbleWithoutAGameOrACapture() {
        assertNull(OverlayController.bubbleModel(CaptureState(), ArmState(watching = true), BubbleSettings(), sdkInt = 35))
    }

    @Test
    fun armedRecordingAndPausedLooks() {
        val armed = ArmState(watching = true, armed = AppTarget("com.example.game", "Game"))
        assertEquals(BubbleView.Look.ARMED, OverlayController.bubbleModel(CaptureState(), armed, BubbleSettings(), 35)?.look)
        val recording = CaptureState(status = CaptureStatus.RECORDING, mode = CaptureMode.ONE_APP, savingClips = 1)
        val model = OverlayController.bubbleModel(recording, armed, BubbleSettings(), 35)
        assertEquals(BubbleView.Look.RECORDING, model?.look)
        assertTrue(model!!.saving)
        assertFalse("one-app captures leave the bubble out of the video", model.handle)
        val paused = recording.copy(status = CaptureStatus.PAUSED)
        assertEquals(BubbleView.Look.PAUSED, OverlayController.bubbleModel(paused, armed, BubbleSettings(), 35)?.look)
    }

    @Test
    fun recordingTheWholeScreenShrinksTheBubbleToAHandle() {
        val recording = CaptureState(status = CaptureStatus.RECORDING, mode = CaptureMode.ENTIRE_SCREEN)
        assertTrue(OverlayController.bubbleModel(recording, ArmState(), BubbleSettings(), 35)!!.handle)
        // Before Android 14 there is no one-app capture.
        val oneApp = recording.copy(mode = CaptureMode.ONE_APP)
        assertTrue(OverlayController.bubbleModel(oneApp, ArmState(), BubbleSettings(), 33)!!.handle)
    }

    @Test
    fun theBubbleCanBeTurnedOffOrKeptAfterTheGame() {
        val armed = ArmState(watching = true, armed = AppTarget("com.example.game", "Game"))
        assertNull(OverlayController.bubbleModel(CaptureState(), armed, BubbleSettings(enabled = false), 35))
        val kept = ArmState(watching = true, bubbleKept = true)
        assertEquals(BubbleView.Look.IDLE, OverlayController.bubbleModel(CaptureState(), kept, BubbleSettings(), 35)?.look)
    }
}
