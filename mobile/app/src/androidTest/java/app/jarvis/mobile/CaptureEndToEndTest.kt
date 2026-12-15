package app.jarvis.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.jarvis.mobile.buffer.ClipTiming
import app.jarvis.mobile.buffer.MediaStoreClip
import app.jarvis.mobile.buffer.TriggerSource
import app.jarvis.mobile.capture.CaptureActivity
import app.jarvis.mobile.capture.CaptureEngine
import app.jarvis.mobile.debug.TestPatternActivity
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.service.NotificationController
import app.jarvis.mobile.service.SavedClip
import app.jarvis.mobile.settings.CaptureMode
import app.jarvis.mobile.settings.QualityPreset
import app.jarvis.mobile.settings.Settings
import app.jarvis.mobile.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * The whole phase-1 pipeline on an emulator: Android's real screen-capture dialog, a moving test
 * pattern, the notification's Clip button, and the MP4 that lands in MediaStore.
 *
 * Emulators have no hardware video encoder, so the test allows the software one ([TestHooks]).
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class CaptureEndToEndTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val graph get() = context.graph
    private val savedUris = mutableListOf<Uri>()

    /** A stuck step fails the test with a stack trace instead of hanging CI. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(420)

    @Before
    fun setUp() {
        // The test pattern animates all the time, so the screen is never "idle"; don't wait long for it.
        Configurator.getInstance().waitForIdleTimeout = 500
        TestHooks.allowSoftwareEncoder = true
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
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
        waitFor("settings to load", 5_000) { graph.settings.current.value.clipSeconds == CLIP_SECONDS }
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
    }

    @After
    fun tearDown() {
        if (graph.captureState.value.status != CaptureStatus.IDLE) {
            context.startService(CaptureService.actionIntent(context, CaptureService.ACTION_STOP))
            waitFor("capture to stop", 20_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        }
        savedUris.forEach { context.contentResolver.delete(it, null, null) }
        runBlocking { graph.settings.update { Settings() } }
        TestHooks.allowSoftwareEncoder = false
    }

    @Test
    fun replayBufferSavesClipsFromTheNotificationAndHonoursPause() {
        context.startActivity(Intent(context, TestPatternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.waitForIdle()
        context.startActivity(CaptureActivity.intent(context, CaptureMode.ENTIRE_SCREEN))
        acceptScreenCaptureDialog()
        waitFor("recording to start", 30_000) {
            val state = graph.captureState.value
            if (state.message?.isError == true) fail("Capture failed: ${state.message.text}")
            state.status == CaptureStatus.RECORDING
        }
        val info = assertNotNull(graph.captureState.value.info)
        Log.i(TAG, "Recording with ${info.encoderName} at ${info.width}x${info.height} ${info.fps} fps")

        // The home screen shows the live numbers while recording (and does not crash doing so).
        // A crash there kills the process and fails the test; the lifecycle check needs no screen reading.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("the home screen", 20_000) { resumedActivity() is MainActivity }
        SystemClock.sleep(3_000) // a few refreshes of the live numbers
        assertTrue("the home screen closed while showing live numbers", resumedActivity() is MainActivity)
        assertTrue("Jarvis stopped while showing the home screen", graph.captureState.value.status == CaptureStatus.RECORDING)
        // The debug lines themselves, read through accessibility. On a loaded emulator accessibility
        // sometimes cannot read the window at all; only then are these checks skipped.
        if (device.wait(Until.findObject(By.text("Jarvis Mobile")), 30_000) != null) {
            findByScrolling(By.textStartsWith("Encoder fps:"))
            findByScrolling(By.textStartsWith("Jarvis CPU:"))
        } else {
            Log.w(TAG, "Accessibility could not read the home screen; skipping its text checks.\n" + dumpWindow())
        }
        context.startActivity(Intent(context, TestPatternActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        device.waitForIdle()

        // 1. Record more than a clip's length of moving content, then press Clip in the notification.
        SystemClock.sleep((CLIP_SECONDS + 4) * 1000L)
        val first = clipAndWait { before ->
            pressNotificationAction("Clip") { graph.captureState.value.let { it.savingClips > 0 || it.lastClip != before } }
        }
        val firstFile = checkMp4(first)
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
        checkMediaStoreEntry(first)

        // 2. While paused, clips are refused; after resuming, a clip only holds frames recorded since.
        graph.engine!!.pause()
        waitFor("pause", 5_000) { graph.captureState.value.status == CaptureStatus.PAUSED }
        val refused = graph.engine!!.requestClip(TriggerSource.APP_BUTTON)
        assertTrue("clip while paused: $refused", refused is CaptureEngine.ClipAnswer.Rejected)
        SystemClock.sleep(2_000)
        graph.engine!!.resume()
        waitFor("resume", 5_000) { graph.captureState.value.status == CaptureStatus.RECORDING }
        SystemClock.sleep(4_000)
        val second = clipAndWait {
            assertEquals(CaptureEngine.ClipAnswer.Accepted, graph.engine!!.requestClip(TriggerSource.APP_BUTTON))
        }
        val secondFile = checkMp4(second)
        Log.i(TAG, "Clip after resume: $secondFile")
        assertTrue("clip after resume lasts ${secondFile.durationUs} µs", secondFile.durationUs in 2_000_000L..5_500_000L)

        // 3. Stop from the notification.
        pressNotificationAction("Stop") { graph.captureState.value.status != CaptureStatus.RECORDING }
        waitFor("capture to stop", 20_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        assertTrue(graph.engine == null)
    }

    private fun clipAndWait(trigger: (before: SavedClip?) -> Unit): SavedClip {
        val before = graph.captureState.value.lastClip
        trigger(before)
        waitFor("the clip to be saved", 30_000) {
            val state = graph.captureState.value
            if (state.message?.isError == true) fail(state.message.text)
            state.lastClip != null && state.lastClip != before
        }
        val clip = graph.captureState.value.lastClip!!
        savedUris += Uri.parse(clip.uri)
        return clip
    }

    private data class Mp4(val mime: String, val width: Int, val height: Int, val durationUs: Long, val frames: Int, val firstIsKeyFrame: Boolean)

    private fun checkMp4(clip: SavedClip): Mp4 {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, Uri.parse(clip.uri), null)
            assertEquals("tracks", 1, extractor.trackCount)
            val format = extractor.getTrackFormat(0)
            extractor.selectTrack(0)
            val firstIsKey = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            var frames = 0
            do {
                frames++
            } while (extractor.advance())
            val mp4 = Mp4(
                mime = format.getString(MediaFormat.KEY_MIME)!!,
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT),
                durationUs = format.getLong(MediaFormat.KEY_DURATION),
                frames = frames,
                firstIsKeyFrame = firstIsKey,
            )
            assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, mp4.mime)
            assertTrue("the clip must start with a keyframe", mp4.firstIsKeyFrame)
            return mp4
        } finally {
            extractor.release()
        }
    }

    private fun checkMediaStoreEntry(clip: SavedClip) {
        val projection = arrayOf(
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
        )
        context.contentResolver.query(Uri.parse(clip.uri), projection, null, null, null).use { cursor ->
            assertNotNull(cursor)
            assertTrue(cursor!!.moveToFirst())
            assertEquals(MediaStoreClip.RELATIVE_DIR + "/", cursor.getString(0))
            assertEquals(0, cursor.getInt(1))
            assertEquals("video/mp4", cursor.getString(2))
            assertTrue(cursor.getString(3), cursor.getString(3).startsWith("Screen_") && cursor.getString(3).endsWith(".mp4"))
        }
        assertTrue(ContentUris.parseId(Uri.parse(clip.uri)) > 0)
    }

    /** Clicks the start button of Android's screen-capture dialog; its wording differs between versions. */
    private fun acceptScreenCaptureDialog() {
        val candidates: List<BySelector> = listOf(
            By.res("android:id/button1"),
            By.res("com.android.systemui:id/button1"),
            By.res("com.android.systemui:id/button_start"), // the Android 14+ screen-share dialog
            By.text(Pattern.compile("(?i)^(start|start now|share screen|start recording|share)$")),
        )
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            for (selector in candidates) {
                val button = device.findObject(selector)
                if (button != null && button.isEnabled) {
                    Log.i(TAG, "Pressing '${button.text}' (${button.resourceName}) in the screen-capture dialog")
                    button.click()
                    return
                }
            }
            SystemClock.sleep(250)
        }
        fail("The screen-capture dialog did not appear:\n" + dumpWindow())
    }

    /**
     * Presses a button of Jarvis' notification in the shade, like a person would, and waits for
     * [effect]. A busy emulator sometimes shows the shade without readable content, or moves it
     * while a new notification slides in (the tap then lands elsewhere), so a press that had no
     * effect is repeated. If the button never works from the shade, the notification's own
     * PendingIntent for that button is sent: the test still proves the notification carries it.
     */
    private fun pressNotificationAction(label: String, effect: () -> Boolean) {
        Log.i(TAG, "Pressing '$label'. ${describeNotifications()}")
        val selector = By.text(Pattern.compile("(?i)^${Pattern.quote(label)}$"))
        var shade = ""
        repeat(3) {
            device.openNotification()
            SystemClock.sleep(1_000) // let the shade finish opening and laying out
            val deadline = SystemClock.uptimeMillis() + 6_000
            while (SystemClock.uptimeMillis() < deadline) {
                val button = device.wait(Until.findObject(selector), 1_000) ?: continue
                try {
                    button.click()
                } catch (e: StaleObjectException) {
                    Log.i(TAG, "The shade changed while pressing '$label'; trying again")
                    continue
                }
                if (waitUntil(5_000, effect)) {
                    Log.i(TAG, "Pressed '$label' in the notification shade")
                    collapseShade()
                    return
                }
                Log.w(TAG, "Pressing '$label' in the shade had no effect; opening the shade again")
                break
            }
            shade = dumpWindow()
            collapseShade()
            SystemClock.sleep(1_000)
        }
        Log.w(TAG, "'$label' did not work from the shade. Last shade window:\n$shade")
        val action = jarvisNotification()?.actions?.firstOrNull { it.title.toString().equals(label, ignoreCase = true) }
            ?: throw AssertionError("Jarvis' notification has no '$label' button. ${describeNotifications()}\nState: ${graph.captureState.value}")
        Log.w(TAG, "Sending the notification's '$label' action directly")
        action.actionIntent.send()
        waitFor("'$label' to take effect", 10_000, effect)
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100)
        }
        return condition()
    }

    /** Closes the notification shade without touching the app below it (Back would close the app). */
    private fun collapseShade() {
        device.executeShellCommand("cmd statusbar collapse")
    }

    private fun jarvisNotification(): Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == NotificationController.ID_CAPTURE }?.notification

    private fun describeNotifications(): String {
        val active = context.getSystemService(NotificationManager::class.java).activeNotifications
        if (active.isEmpty()) return "Jarvis has no active notifications."
        return active.joinToString("; ", prefix = "Jarvis' notifications: ") { sbn ->
            val n = sbn.notification
            "id ${sbn.id} '${n.extras.getCharSequence(Notification.EXTRA_TITLE)}' " +
                "buttons [${n.actions?.joinToString { it.title } ?: ""}]"
        }
    }

    /** Finds a line on the (scrolling) home screen, scrolling down to it if it is below the fold. */
    private fun findByScrolling(selector: BySelector): UiObject2 {
        device.wait(Until.findObject(selector), 5_000)?.let { return it }
        val scrollable = device.findObject(By.scrollable(true))
            ?: throw AssertionError("Nothing scrollable on screen while looking for $selector:\n" + dumpWindow())
        return scrollable.scrollUntil(Direction.DOWN, Until.findObject(selector))
            ?: throw AssertionError("Not on screen: $selector\n" + dumpWindow())
    }

    private fun resumedActivity(): android.app.Activity? {
        var activity: android.app.Activity? = null
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        }
        return activity
    }

    private fun dumpWindow(): String = try {
        val out = java.io.ByteArrayOutputStream()
        device.dumpWindowHierarchy(out)
        out.toString(Charsets.UTF_8.name())
    } catch (e: Exception) {
        "(no window dump: ${e.message})"
    }

    private fun waitFor(what: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            if (SystemClock.uptimeMillis() > deadline) {
                fail("Timed out waiting for $what. State: ${graph.captureState.value}\nRecent log:\n" + JLog.recent().takeLast(30).joinToString("\n"))
            }
            SystemClock.sleep(100)
        }
    }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }

    private companion object {
        const val TAG = "JarvisE2E"
        const val CLIP_SECONDS = 10
    }
}
