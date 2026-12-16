package app.jarvis.mobile

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Until
import app.jarvis.mobile.E2e.Companion.TAG
import app.jarvis.mobile.buffer.ClipTiming
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.debug.TestPatternActivity
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.settings.Settings
import app.jarvis.mobile.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * The whole phase-1 pipeline on an emulator: Android's real screen-capture dialog, a moving test
 * pattern, the notification's Clip button, and the MP4 that lands in MediaStore.
 *
 * Emulators have no hardware video encoder, so the test allows the software one ([TestHooks]).
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class CaptureEndToEndTest {

    private val e2e = E2e()
    private val context = e2e.context
    private val device = e2e.device
    private val graph get() = e2e.graph

    /** A stuck step fails the test with a stack trace instead of hanging CI. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(420)

    @Before
    fun setUp() {
        // The test pattern animates all the time, so the screen is never "idle"; don't wait long for it.
        Configurator.getInstance().waitForIdleTimeout = 500
        TestHooks.allowSoftwareEncoder = true
        if (Build.VERSION.SDK_INT >= 33) {
            e2e.instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        runBlocking {
            graph.settings.update {
                it.copy(
                    clipSeconds = CLIP_SECONDS,
                    postTriggerSeconds = 0,
                    cooldownSeconds = 0,
                    quality = QualityPreset.BATTERY_SAVER,
                    captureMode = CaptureMode.ENTIRE_SCREEN,
                )
            }
        }
        e2e.waitFor("settings to load", 5_000) { graph.settings.current.value.clipSeconds == CLIP_SECONDS }
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
    }

    @After
    fun tearDown() {
        if (graph.captureState.value.status != CaptureStatus.IDLE) {
            context.startService(CaptureService.actionIntent(context, CaptureService.ACTION_STOP))
            e2e.waitFor("capture to stop", 20_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        }
        e2e.deleteSavedClips()
        runBlocking { graph.settings.update { Settings() } }
        TestHooks.allowSoftwareEncoder = false
    }

    @Test
    fun replayBufferSavesClipsFromTheNotificationAndHonoursPause() {
        context.startActivity(Intent(context, TestPatternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.waitForIdle()
        context.startActivity(CaptureActivity.intent(context, CaptureMode.ENTIRE_SCREEN))
        e2e.acceptScreenCaptureDialog()
        e2e.waitFor("recording to start", 30_000) {
            val state = graph.captureState.value
            if (state.message?.isError == true) fail("Capture failed: ${state.message.text}")
            state.status == CaptureStatus.RECORDING
        }
        val info = graph.captureState.value.info
        assertNotNull(info)
        Log.i(TAG, "Recording with ${info!!.encoderName} at ${info.width}x${info.height} ${info.fps} fps")
        // Started by hand in Jarvis: the clip is named after the screen, not a game.
        assertEquals(null, graph.captureState.value.app)

        // The home screen shows the live numbers while recording (and does not crash doing so).
        // A crash there kills the process and fails the test; the lifecycle check needs no screen reading.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        e2e.waitFor("the home screen", 20_000) { e2e.resumedActivity() is MainActivity }
        SystemClock.sleep(3_000) // a few refreshes of the live numbers
        assertTrue("the home screen closed while showing live numbers", e2e.resumedActivity() is MainActivity)
        assertTrue("Jarvis stopped while showing the home screen", graph.captureState.value.status == CaptureStatus.RECORDING)
        // The debug lines themselves, read through accessibility. On a loaded emulator accessibility
        // sometimes cannot read the window at all; only then are these checks skipped.
        if (device.wait(Until.findObject(By.text("Jarvis Mobile")), 30_000) != null) {
            e2e.findByScrolling(By.textStartsWith("Encoder fps:"))
            e2e.findByScrolling(By.textStartsWith("Jarvis CPU:"))
        } else {
            Log.w(TAG, "Accessibility could not read the home screen; skipping its text checks.\n" + e2e.dumpWindow())
        }
        context.startActivity(Intent(context, TestPatternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.waitForIdle()

        // 1. Record more than a clip's length of moving content, then press Clip in the notification.
        SystemClock.sleep((CLIP_SECONDS + 4) * 1000L)
        val first = e2e.clipAndWait { before ->
            e2e.pressNotificationAction("Clip") { graph.captureState.value.let { it.savingClips > 0 || it.lastClip != before } }
        }
        val firstFile = e2e.checkMp4(first)
        Log.i(TAG, "First clip: $firstFile")
        // A clip starts on a keyframe up to ClipTiming.START_SLACK_US before the asked-for start.
        val longest = CLIP_SECONDS * 1_000_000L + ClipTiming.START_SLACK_US + 100_000
        assertTrue("clip lasts ${firstFile.durationUs} µs", firstFile.durationUs in CLIP_SECONDS * 1_000_000L..longest)
        // Emulators draw this screen at about 5 fps (software rendering), so only ask for a steady stream.
        assertTrue("only ${firstFile.frames} frames", firstFile.frames >= CLIP_SECONDS * 2)
        assertTrue(
            "reported ${first.durationMs} ms, file ${firstFile.durationUs} µs",
            kotlin.math.abs(first.durationMs * 1000 - firstFile.durationUs) < 100_000,
        )
        e2e.checkMediaStoreEntry(first, namePrefix = CaptureEngine.MANUAL_CAPTURE_LABEL + "_")

        // 2. While paused, clips are refused; after resuming, a clip only holds frames recorded since.
        graph.engine!!.pause()
        e2e.waitFor("pause", 5_000) { graph.captureState.value.status == CaptureStatus.PAUSED }
        val refused = graph.engine!!.requestClip(TriggerSource.APP_BUTTON)
        assertTrue("clip while paused: $refused", refused is CaptureEngine.ClipAnswer.Rejected)
        SystemClock.sleep(2_000)
        graph.engine!!.resume()
        e2e.waitFor("resume", 5_000) { graph.captureState.value.status == CaptureStatus.RECORDING }
        SystemClock.sleep(4_000)
        val second = e2e.clipAndWait {
            assertEquals(CaptureEngine.ClipAnswer.Accepted, graph.engine!!.requestClip(TriggerSource.APP_BUTTON))
        }
        val secondFile = e2e.checkMp4(second)
        Log.i(TAG, "Clip after resume: $secondFile")
        assertTrue("clip after resume lasts ${secondFile.durationUs} µs", secondFile.durationUs in 2_000_000L..5_500_000L)

        // 3. Stop from the notification.
        e2e.pressNotificationAction("Stop") { graph.captureState.value.status != CaptureStatus.RECORDING }
        e2e.waitFor("capture to stop", 20_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        assertTrue(graph.engine == null)
    }

    private companion object {
        const val CLIP_SECONDS = 10
    }
}
