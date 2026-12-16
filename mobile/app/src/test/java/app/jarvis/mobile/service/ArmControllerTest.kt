package app.jarvis.mobile.service

import app.jarvis.mobile.service.ArmController.Capture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArmControllerTest {

    private class Recorder : ArmController.Effects {
        val calls = mutableListOf<String>()
        var timerMs: Long? = null

        override fun setArmed(packageName: String?) {
            calls += "armed:${packageName ?: "-"}"
        }

        override fun showConsent(packageName: String) {
            calls += "consent:$packageName"
        }

        override fun pauseCapture() {
            calls += "pause"
        }

        override fun resumeCapture() {
            calls += "resume"
        }

        override fun stopCapture() {
            calls += "stop"
        }

        override fun setTimer(delayMs: Long?) {
            timerMs = delayMs
        }

        fun take(): List<String> = calls.toList().also { calls.clear() }
    }

    private val effects = Recorder()
    private val games = mutableSetOf(GAME, OTHER_GAME)
    private val controller = ArmController(
        effects = effects,
        shouldArm = { it in games },
        isTransient = { it == "com.android.systemui" || it == "app.jarvis.mobile" },
        leaveGraceMs = GRACE,
    )

    @Test
    fun aGameInFrontArmsAndLeavingItDisarms() {
        controller.onForeground(LAUNCHER, 0)
        assertEquals(emptyList<String>(), effects.take())
        controller.onForeground(GAME, 1_000)
        assertEquals(listOf("armed:$GAME"), effects.take())
        controller.onForeground(GAME, 4_000) // the same app again: nothing new
        assertEquals(emptyList<String>(), effects.take())
        controller.onForeground(LAUNCHER, 7_000)
        assertEquals(listOf("armed:-"), effects.take())
    }

    @Test
    fun systemDialogsOverAGameChangeNothing() {
        controller.onForeground(GAME, 0)
        effects.take()
        controller.onForeground("com.android.systemui", 1_000)
        controller.onForeground("app.jarvis.mobile", 2_000)
        controller.onForeground(null, 3_000)
        assertEquals(emptyList<String>(), effects.take())
        assertEquals(GAME, controller.armed)
    }

    @Test
    fun switchingStraightToAnotherGameRearms() {
        controller.onForeground(GAME, 0)
        controller.onForeground(OTHER_GAME, 1_000)
        assertEquals(listOf("armed:$GAME", "armed:$OTHER_GAME"), effects.take())
    }

    @Test
    fun notNowLastsUntilTheGameLeavesTheFront() {
        controller.onForeground(GAME, 0)
        effects.take()
        controller.onNotNow(1_000)
        assertEquals(listOf("armed:-"), effects.take())
        controller.onForeground(GAME, 4_000) // still the same session
        assertEquals(emptyList<String>(), effects.take())
        controller.onForeground(LAUNCHER, 7_000)
        controller.onForeground(GAME, 10_000) // opened again
        assertEquals(listOf("armed:$GAME"), effects.take())
    }

    @Test
    fun consentIsAskedOncePerVisitWhenWanted() {
        controller.askConsentOnOpen = true
        controller.onForeground(GAME, 0)
        assertEquals(listOf("armed:$GAME", "consent:$GAME"), effects.take())
        controller.onForeground(GAME, 3_000)
        controller.onCapture(Capture(CaptureStatus.WAITING_FOR_CONSENT, GAME), 3_100)
        controller.onCapture(Capture(CaptureStatus.IDLE), 5_000) // the user cancelled the dialog
        controller.onForeground(GAME, 6_000)
        assertEquals(emptyList<String>(), effects.take()) // not asked again while the game stays open
        controller.onForeground(LAUNCHER, 9_000)
        controller.onForeground(GAME, 12_000)
        assertEquals(listOf("armed:-", "armed:$GAME", "consent:$GAME"), effects.take())
    }

    @Test
    fun rulesChangingWhileInFrontAreFollowed() {
        controller.onForeground("com.example.notes", 0)
        assertEquals(emptyList<String>(), effects.take())
        games += "com.example.notes" // the user set it to Always
        controller.onRulesChanged(1_000)
        assertEquals(listOf("armed:com.example.notes"), effects.take())
    }

    @Test
    fun theDialogAndStartingDoNotCountAsLeaving() {
        controller.onForeground(GAME, 0)
        effects.take()
        controller.onCapture(Capture(CaptureStatus.WAITING_FOR_CONSENT, GAME), 1_000)
        controller.onForeground(LAUNCHER, 2_000) // e.g. the app picker of Android's dialog
        controller.onCapture(Capture(CaptureStatus.STARTING, GAME), 3_000)
        assertEquals(emptyList<String>(), effects.take())
    }

    @Test
    fun aCaptureWhoseGameLeavesIsPausedThenStopped() {
        recording()
        controller.onForeground(LAUNCHER, 10_000)
        assertEquals(listOf("pause"), effects.take())
        assertEquals(GRACE, effects.timerMs)
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME), 10_050)
        controller.onTimer(10_000 + GRACE)
        assertEquals(listOf("stop"), effects.take())
    }

    @Test
    fun aGameBackInTimeResumesRecording() {
        recording()
        controller.onForeground(LAUNCHER, 10_000)
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME), 10_050)
        controller.onForeground(GAME, 14_000)
        assertEquals(listOf("pause", "resume"), effects.take())
        assertNull(effects.timerMs)
    }

    @Test
    fun androidReportingTheGameHiddenPausesAtOnce() {
        recording()
        controller.onCapture(Capture(CaptureStatus.RECORDING, GAME, hidden = true), 10_000)
        assertEquals(listOf("pause"), effects.take())
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME, hidden = true), 10_050)
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME, hidden = false), 12_000)
        assertEquals(listOf("resume"), effects.take())
    }

    @Test
    fun onceAndroidReportsTheGameHiddenALaggingAppInFrontCheckCannotPauseIt() {
        recording()
        // The player switches to another app: Android reports the game hidden, then the check sees the other app.
        controller.onCapture(Capture(CaptureStatus.RECORDING, GAME, hidden = true), 10_000)
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME, hidden = true), 10_050)
        controller.onForeground(CHAT_APP, 10_100)
        assertEquals(listOf("pause"), effects.take())
        assertTrue(controller.gameVisibilityKnown)
        // Back to the game 3 s later: Android says so before the check has seen the switch.
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME, hidden = false), 13_000)
        assertEquals(listOf("resume"), effects.take())
        assertNull(effects.timerMs)
        controller.onCapture(Capture(CaptureStatus.RECORDING, GAME, hidden = false), 13_050)
        // A check that still names the other app (or the other half of a split screen) changes nothing.
        controller.onForeground(CHAT_APP, 14_000)
        controller.onTimer(30_000)
        assertEquals(emptyList<String>(), effects.take())
    }

    @Test
    fun withoutVisibilityReportsTheAppInFrontDecides() {
        // E.g. "Entire screen" chosen in Android's dialog: nothing is ever reported hidden.
        recording()
        assertFalse(controller.gameVisibilityKnown)
        controller.onForeground(CHAT_APP, 10_000)
        assertEquals(listOf("pause"), effects.take())
    }

    @Test
    fun visibilityReportsCountForOneCaptureOnly() {
        recording()
        controller.onCapture(Capture(CaptureStatus.RECORDING, GAME, hidden = true), 1_000)
        assertTrue(controller.gameVisibilityKnown)
        controller.onCapture(Capture(CaptureStatus.STOPPING, GAME), 2_000)
        controller.onCapture(Capture(CaptureStatus.IDLE), 3_000)
        assertFalse(controller.gameVisibilityKnown)
    }

    @Test
    fun aBufferPausedByTheUserStaysPaused() {
        recording()
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME), 5_000) // the user paused
        controller.onForeground(LAUNCHER, 10_000)
        controller.onForeground(GAME, 12_000)
        assertEquals(emptyList<String>(), effects.take())
    }

    @Test
    fun aUserPausedBufferStillStopsWhenTheGameStaysAway() {
        recording()
        controller.onCapture(Capture(CaptureStatus.PAUSED, GAME), 5_000)
        controller.onForeground(LAUNCHER, 10_000)
        controller.onTimer(10_000 + GRACE)
        assertEquals(listOf("stop"), effects.take())
    }

    @Test
    fun aCaptureStartedByHandIsNotTiedToAGame() {
        controller.onCapture(Capture(CaptureStatus.RECORDING, packageName = null), 0)
        controller.onForeground(LAUNCHER, 1_000)
        controller.onTimer(1_000 + GRACE)
        assertEquals(emptyList<String>(), effects.take())
    }

    @Test
    fun afterTheCaptureEndsTheGameInFrontIsArmedAgain() {
        recording()
        controller.onCapture(Capture(CaptureStatus.STOPPING, GAME), 20_000) // the user pressed Stop
        controller.onCapture(Capture(CaptureStatus.IDLE), 21_000)
        assertEquals(GAME, controller.armed)
        controller.onForeground(LAUNCHER, 22_000)
        assertEquals(listOf("armed:-"), effects.take())
    }

    @Test
    fun pollingFollowsTheScreenAndTheCapture() {
        val idle = Capture()
        assertNull(ArmController.pollIntervalMs(screenOn = false, armed = false, capture = idle, appOnlyCapture = false))
        assertEquals(ArmController.WATCH_POLL_MS, ArmController.pollIntervalMs(true, armed = false, capture = idle, appOnlyCapture = false))
        assertEquals(ArmController.ARMED_POLL_MS, ArmController.pollIntervalMs(true, armed = true, capture = idle, appOnlyCapture = false))
        val forGame = Capture(CaptureStatus.RECORDING, GAME)
        assertEquals(ArmController.SAFETY_POLL_MS, ArmController.pollIntervalMs(true, true, forGame, appOnlyCapture = true))
        assertEquals(ArmController.CAPTURE_POLL_MS, ArmController.pollIntervalMs(true, true, forGame, appOnlyCapture = false))
        assertNull(ArmController.pollIntervalMs(true, false, Capture(CaptureStatus.RECORDING, null), appOnlyCapture = false))
        assertNull(ArmController.pollIntervalMs(true, true, Capture(CaptureStatus.WAITING_FOR_CONSENT, GAME), appOnlyCapture = false))
        assertNull(ArmController.pollIntervalMs(false, true, forGame, appOnlyCapture = false))
        // Once Android has reported the game hidden, its reports are enough: no checking during the capture.
        assertNull(ArmController.pollIntervalMs(true, true, forGame, appOnlyCapture = true, gameVisibilityKnown = true))
        assertEquals(
            ArmController.WATCH_POLL_MS,
            ArmController.pollIntervalMs(true, armed = false, capture = idle, appOnlyCapture = false, gameVisibilityKnown = true),
        )
    }

    /** The game is in front and recording since t = 0. */
    private fun recording() {
        controller.onForeground(GAME, 0)
        controller.onCapture(Capture(CaptureStatus.WAITING_FOR_CONSENT, GAME), 100)
        controller.onCapture(Capture(CaptureStatus.RECORDING, GAME), 200)
        effects.take()
        effects.timerMs = null
    }

    private companion object {
        const val GAME = "com.example.game"
        const val OTHER_GAME = "com.example.racer"
        const val LAUNCHER = "com.sec.android.app.launcher"
        const val CHAT_APP = "com.discord"
        const val GRACE = 15_000L
    }
}
