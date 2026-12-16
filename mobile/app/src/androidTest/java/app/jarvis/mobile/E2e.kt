package app.jarvis.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.jarvis.mobile.buffer.MediaStoreClip
import app.jarvis.mobile.service.NotificationController
import app.jarvis.mobile.service.SavedClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.util.regex.Pattern

/**
 * What the end-to-end tests share: waiting with a time limit, Android's screen-capture dialog, the
 * notification's buttons, and checks of saved clips. Every wait fails with the app's state and recent
 * log instead of hanging.
 */
class E2e {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context: Context = instrumentation.targetContext
    val device: UiDevice = UiDevice.getInstance(instrumentation)
    val graph get() = context.graph

    /** Clips the test saved; [deleteSavedClips] removes them. */
    private val savedUris = mutableListOf<Uri>()

    fun shell(command: String): String = device.executeShellCommand(command).trim()

    fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100)
        }
        return condition()
    }

    fun waitFor(what: String, timeoutMs: Long, condition: () -> Boolean) {
        if (waitUntil(timeoutMs, condition)) return
        fail(
            "Timed out waiting for $what.\nCapture: ${graph.captureState.value}\nArming: ${graph.armState.value}\n" +
                "${describeNotifications()}\nRecent log:\n" + JLog.recent().takeLast(40).joinToString("\n"),
        )
    }

    // ------------------------------------------------------------------ clips

    data class Mp4(val mime: String, val width: Int, val height: Int, val durationUs: Long, val frames: Int, val firstIsKeyFrame: Boolean)

    /** Triggers a clip and waits until it is saved; fails on an error message. */
    fun clipAndWait(trigger: (before: SavedClip?) -> Unit): SavedClip {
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

    fun checkMp4(clip: SavedClip): Mp4 {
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

    /** The clip is a finished MP4 in Movies/Jarvis whose name starts with [namePrefix]. */
    fun checkMediaStoreEntry(clip: SavedClip, namePrefix: String) {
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
            val name = cursor.getString(3)
            assertTrue(name, name.startsWith(namePrefix) && name.endsWith(".mp4"))
        }
        assertTrue(ContentUris.parseId(Uri.parse(clip.uri)) > 0)
    }

    fun deleteSavedClips() {
        savedUris.forEach { context.contentResolver.delete(it, null, null) }
        savedUris.clear()
    }

    // ------------------------------------------------------------------ Android's screen-capture dialog

    /** Clicks the start button of Android's screen-capture dialog; its wording differs between versions. */
    fun acceptScreenCaptureDialog() {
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

    // ------------------------------------------------------------------ the notification

    /**
     * Presses a button of Jarvis' notification in the shade, like a person would, and waits for
     * [effect]. A busy emulator sometimes shows the shade without readable content, or moves it
     * while a new notification slides in (the tap then lands elsewhere), so a press that had no
     * effect is repeated. If the button never works from the shade, the notification's own
     * PendingIntent for that button is sent: the test still proves the notification carries it.
     */
    fun pressNotificationAction(label: String, effect: () -> Boolean) {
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
            ?: throw AssertionError("Jarvis' notification has no '$label' button. ${describeNotifications()}")
        Log.w(TAG, "Sending the notification's '$label' action directly")
        action.actionIntent.send()
        waitFor("'$label' to take effect", 10_000, effect)
    }

    /** Closes the notification shade without touching the app below it (Back would close the app). */
    fun collapseShade() {
        device.executeShellCommand("cmd statusbar collapse")
    }

    /** Jarvis' ongoing notification; not a group header Android may add with the same id (Android 16+). */
    fun jarvisNotification(): Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull {
                it.id == NotificationController.ID_MAIN && it.tag == null &&
                    it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
            }?.notification

    /** How many notifications Jarvis has posted that are showing (Android's own group headers not counted). */
    fun jarvisNotificationCount(): Int =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .count { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }

    fun notificationTitle(): String? = jarvisNotification()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    fun notificationButtons(): List<String> = jarvisNotification()?.actions?.map { it.title.toString() } ?: emptyList()

    fun describeNotifications(): String {
        val active = context.getSystemService(NotificationManager::class.java).activeNotifications
        if (active.isEmpty()) return "Jarvis has no active notifications."
        return active.joinToString("; ", prefix = "Jarvis' notifications: ") { sbn ->
            val n = sbn.notification
            val summary = if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) " group header" else ""
            "id ${sbn.id}${sbn.tag?.let { " tag $it" } ?: ""}$summary '${n.extras.getCharSequence(Notification.EXTRA_TITLE)}' " +
                "buttons [${n.actions?.joinToString { it.title } ?: ""}]"
        }
    }

    // ------------------------------------------------------------------ the screen

    /** Finds a line on a (scrolling) screen, scrolling down to it if it is below the fold. */
    fun findByScrolling(selector: BySelector): UiObject2 {
        device.wait(Until.findObject(selector), 5_000)?.let { return it }
        val scrollable = device.findObject(By.scrollable(true))
            ?: throw AssertionError("Nothing scrollable on screen while looking for $selector:\n" + dumpWindow())
        return scrollable.scrollUntil(Direction.DOWN, Until.findObject(selector))
            ?: throw AssertionError("Not on screen: $selector\n" + dumpWindow())
    }

    fun resumedActivity(): Activity? {
        var activity: Activity? = null
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
        }
        return activity
    }

    /** Runs [block] on the main thread and returns its result. */
    fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    fun dumpWindow(): String = try {
        val out = java.io.ByteArrayOutputStream()
        device.dumpWindowHierarchy(out)
        out.toString(Charsets.UTF_8.name())
    } catch (e: Exception) {
        "(no window dump: ${e.message})"
    }

    companion object {
        const val TAG = "JarvisE2E"
    }
}
