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
import app.jarvis.mobile.overlay.BubbleView
import app.jarvis.mobile.service.ArmService
import app.jarvis.mobile.service.CaptureService
import app.jarvis.mobile.service.CaptureStatus
import app.jarvis.mobile.settings.AppMode
import app.jarvis.mobile.settings.AppRule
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

/**
 * Phase 2 on an emulator: Jarvis watches which app is in front, arms itself for a game, and the
 * bubble starts the replay buffer and saves clips; leaving the game pauses and then stops the capture.
 *
 * The game is [StandInGameActivity] in the test package, which declares itself a game the way real
 * games do, so Jarvis' own detection (Auto) picks it up. (Android's apps, such as Settings, hide other
 * apps' overlays and so cannot stand in.) Usage access and "display over other apps" are granted the
 * way the user grants them in Android's settings (the same app-op switches).
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class GameArmingEndToEndTest {

    private val e2e = E2e()
    private val context = e2e.context
    private val device = e2e.device
    private val graph get() = e2e.graph

    /** The stand-in game: the test package (see StandInGameActivity). */
    private val game: String = e2e.instrumentation.context.packageName

    @get:Rule
    val timeout: Timeout = Timeout.seconds(480)

    @Before
    fun setUp() {
        Configurator.getInstance().waitForIdleTimeout = 500
        TestHooks.allowSoftwareEncoder = true
        TestHooks.leaveGraceMs = LEAVE_GRACE_MS
        // A watcher left over from another test would still use the normal grace time.
        ArmService.stop(context)
        e2e.waitFor("an earlier watcher to stop", 10_000) { !graph.armState.value.watching }
        if (Build.VERSION.SDK_INT >= 33) {
            e2e.instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        e2e.shell("appops set ${context.packageName} GET_USAGE_STATS allow")
        e2e.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        runBlocking {
            graph.settings.update {
                Settings(
                    clipSeconds = 10,
                    postTriggerSeconds = 0,
                    cooldownSeconds = 0,
                    quality = QualityPreset.BATTERY_SAVER,
                    captureMode = CaptureMode.ENTIRE_SCREEN, // the one-app picker lists apps differently on each version
                    autoArm = true,
                    // Auto: armed because the app says it is a game. The clip length is this game's own.
                    appRules = mapOf(game to AppRule(mode = AppMode.AUTO, clipSeconds = GAME_CLIP_SECONDS)),
                )
            }
        }
        e2e.waitFor("settings to load", 5_000) { graph.settings.current.value.appRules.containsKey(game) }
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        Log.i(TAG, "Stand-in game: $game (${graph.apps.label(game)})")
        assertTrue("Jarvis does not see $game as a game", graph.apps.isGame(game))
    }

    @After
    fun tearDown() {
        if (graph.captureState.value.status != CaptureStatus.IDLE) {
            context.startService(CaptureService.actionIntent(context, CaptureService.ACTION_STOP))
            e2e.waitUntil(20_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        }
        ArmService.stop(context)
        e2e.waitUntil(10_000) { !graph.armState.value.watching }
        e2e.shell("appops set ${context.packageName} GET_USAGE_STATS default")
        e2e.shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default")
        graph.overlay.hidePanel()
        graph.overlay.refresh()
        e2e.deleteSavedClips()
        runBlocking { graph.settings.update { Settings() } }
        TestHooks.allowSoftwareEncoder = false
        TestHooks.leaveGraceMs = null
        device.pressHome()
    }

    @Test
    fun gameInFrontArmsJarvisAndTheBubbleStartsAndClips() {
        // 1. Opening Jarvis with usage access granted starts watching for games.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        e2e.waitFor("Jarvis to watch for games", 20_000) { graph.armState.value.watching }
        assertTrue("usage access", graph.armState.value.usageAccess)
        e2e.waitFor("the 'watching' notification", 10_000) { e2e.notificationTitle() == "Watching for games" }

        // 2. The game comes to the front: Jarvis arms itself, with the bubble and a Start notification.
        openGame()
        e2e.waitFor("Jarvis to arm for the game", 20_000) { graph.armState.value.armed?.packageName == game }
        e2e.waitFor("the bubble", 5_000) { bubbleLook() == BubbleView.Look.ARMED }
        e2e.waitFor("the 'armed' notification", 10_000) { e2e.notificationTitle() == "Armed: tap to start" }
        assertEquals(listOf("Start", "Not now"), e2e.notificationButtons())

        // 3. "Not now" hides Jarvis until the game has left the front; coming back arms it again.
        e2e.pressNotificationAction("Not now") { graph.armState.value.armed == null }
        e2e.waitFor("the bubble to go", 5_000) { bubbleLook() == null }
        device.pressHome()
        e2e.waitFor("the home screen in front", 20_000) { graph.armState.value.foreground.let { it != null && it != game } }
        openGame()
        e2e.waitFor("Jarvis to arm again", 20_000) { graph.armState.value.armed?.packageName == game }
        e2e.waitFor("the bubble", 5_000) { bubbleLook() == BubbleView.Look.ARMED }

        // 4. A tap on the bubble starts the replay buffer for the game, with the game's clip length.
        touchBubble(long = false) { graph.captureState.value.status != CaptureStatus.IDLE }
        e2e.acceptScreenCaptureDialog()
        e2e.waitFor("recording to start", 30_000) {
            val state = graph.captureState.value
            if (state.message?.isError == true) fail("Capture failed: ${state.message.text}")
            state.status == CaptureStatus.RECORDING
        }
        val app = graph.captureState.value.app
        assertEquals(game, app?.packageName)
        assertEquals(GAME_CLIP_SECONDS, graph.captureState.value.clipSeconds)
        e2e.waitFor("the recording bubble", 5_000) { bubbleLook() == BubbleView.Look.RECORDING }
        e2e.waitFor("the recording notification", 10_000) { e2e.notificationTitle() == "Recording buffer" }

        // 5. A long press on the bubble saves a clip of the game's length, named after the game.
        SystemClock.sleep((GAME_CLIP_SECONDS + 3) * 1000L)
        val clip = e2e.clipAndWait { before ->
            touchBubble(long = true) { graph.captureState.value.let { it.savingClips > 0 || it.lastClip != before } }
        }
        val mp4 = e2e.checkMp4(clip)
        Log.i(TAG, "Clip from the bubble: $mp4")
        val longest = GAME_CLIP_SECONDS * 1_000_000L + ClipTiming.START_SLACK_US + 100_000
        assertTrue("clip lasts ${mp4.durationUs} µs", mp4.durationUs in GAME_CLIP_SECONDS * 1_000_000L..longest)
        e2e.checkMediaStoreEntry(clip, namePrefix = app!!.label + "_")
        graph.overlay.hidePanel() // in case the emulator turned the long press into a tap
        // While recording, the clip is reported by a toast, not by a second notification: Android 16 would
        // bundle the two and hide the Clip / Pause / Stop buttons in the group.
        assertEquals("Jarvis' notifications while recording: ${e2e.describeNotifications()}", 1, e2e.jarvisNotificationCount())

        // 6. The notification and a tap on the bubble open the control panel.
        e2e.jarvisNotification()!!.contentIntent.send()
        e2e.waitFor("the control panel from the notification", 10_000) { panelShowing() }
        graph.overlay.hidePanel()
        e2e.waitFor("the control panel to close", 5_000) { !panelShowing() }
        touchBubble(long = false) { panelShowing() }
        // Its "Clip now" button, pressed like a person would (if accessibility can read the panel).
        val clipNow = device.wait(Until.findObject(By.text("Clip now")), 10_000)
        if (clipNow != null) {
            val panelClip = e2e.clipAndWait { clipNow.click() }
            e2e.checkMp4(panelClip)
            e2e.waitFor("the control panel to close after clipping", 5_000) { !panelShowing() }
        } else {
            Log.w(TAG, "Accessibility could not read the control panel; skipping its button.\n" + e2e.dumpWindow())
            graph.overlay.hidePanel()
        }

        // 7. The game leaves the front: the buffer pauses at once, and resumes when the game is back.
        device.pressHome()
        e2e.waitFor("the buffer to pause", 20_000) { graph.captureState.value.status == CaptureStatus.PAUSED }
        openGame()
        e2e.waitFor("the buffer to resume", 20_000) { graph.captureState.value.status == CaptureStatus.RECORDING }

        // 8. The game stays away: the capture stops after the grace time, and Jarvis keeps watching.
        device.pressHome()
        e2e.waitFor("the buffer to pause again", 20_000) { graph.captureState.value.status == CaptureStatus.PAUSED }
        e2e.waitFor("the capture to stop", LEAVE_GRACE_MS + 30_000) { graph.captureState.value.status == CaptureStatus.IDLE }
        e2e.waitFor("Jarvis to disarm", 15_000) { graph.armState.value.armed == null }
        assertTrue("still watching for games", graph.armState.value.watching)
        e2e.waitFor("the bubble to go", 5_000) { bubbleLook() == null }
        e2e.waitFor("the 'watching' notification after the capture", 10_000) { e2e.notificationTitle() == "Watching for games" }

        // 9. Turning "Start with games" off stops watching and removes the notification.
        runBlocking { graph.settings.update { it.copy(autoArm = false) } }
        e2e.waitFor("watching to stop", 10_000) { !graph.armState.value.watching }
        e2e.waitFor("the notification to go", 10_000) { e2e.jarvisNotification() == null }
    }

    private fun openGame() {
        context.startActivity(
            Intent().setClassName(game, StandInGameActivity::class.java.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun bubbleLook(): BubbleView.Look? = e2e.onMain { graph.overlay.bubbleLook() }

    private fun panelShowing(): Boolean = e2e.onMain { graph.overlay.isPanelShowing() }

    /**
     * Taps or long-presses the bubble on screen like a person would, and waits for [effect]. If
     * accessibility cannot see the bubble, or the touch had no effect, the bubble's own handler is
     * called instead: the rest of the test still checks what the bubble does.
     */
    private fun touchBubble(long: Boolean, effect: () -> Boolean) {
        val what = if (long) "long press" else "tap"
        val bubble = device.wait(Until.findObject(By.descStartsWith("Jarvis:")), 5_000)
        if (bubble != null) {
            Log.i(TAG, "Bubble $what at ${bubble.visibleBounds}")
            if (long) bubble.longClick() else bubble.click()
            if (e2e.waitUntil(10_000, effect)) return
            Log.w(TAG, "The bubble $what had no effect")
        } else {
            Log.w(TAG, "Accessibility does not see the bubble.\n" + e2e.dumpWindow())
        }
        Log.w(TAG, "Calling the bubble's $what handler directly")
        if (long) graph.overlay.longPressBubble() else graph.overlay.tapBubble()
        e2e.waitFor("the bubble $what to take effect", 10_000, effect)
    }

    private companion object {
        /** Per-game clip length (the app rule), different from the global 10 s. */
        const val GAME_CLIP_SECONDS = 8
        const val LEAVE_GRACE_MS = 8_000L
    }
}
