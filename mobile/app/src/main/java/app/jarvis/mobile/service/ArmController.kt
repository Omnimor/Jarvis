package app.jarvis.mobile.service

/**
 * Decides when Jarvis gets ready for a game ("armed": bubble plus "tap to start" notification), and
 * when a capture made for a game is paused and then stopped because the game left the front.
 *
 * Pure logic, driven by [ArmService]: it reports the app in front ([onForeground]) and the capture's
 * state ([onCapture]) and carries out the [Effects]. Times are milliseconds on a monotonic clock.
 *
 * - A game (or an app set to Always) in front arms Jarvis; any other app disarms it. Android's own
 *   dialogs, the share sheet and Jarvis itself don't count either way (see [isTransient]).
 * - "Not now" hides Jarvis until that game has left the front and comes back.
 * - While capturing for a game: once the game is hidden (Android reports this for one-app captures) or
 *   another app is in front, the buffer pauses at once (nothing outside the game is recorded), and the
 *   capture stops if the game is not back within [leaveGraceMs]. If it comes back in time, recording
 *   resumes — unless the user had paused it.
 * - Once a capture has reported its game hidden, it is a one-app capture, and Android's reports alone
 *   decide: the slower "app in front" check can lag behind a quick return to the game (or name the other
 *   half of a split screen), and must not pause a game that is on screen. That check then stops too.
 */
class ArmController(
    private val effects: Effects,
    private val shouldArm: (String) -> Boolean,
    private val isTransient: (String) -> Boolean,
    private val leaveGraceMs: Long = LEAVE_GRACE_MS,
) {
    interface Effects {
        /** Get ready for [packageName]; null: not ready for anything. */
        fun setArmed(packageName: String?)

        /** Show Android's screen-capture dialog for [packageName] ("ask as soon as the game opens"). */
        fun showConsent(packageName: String)

        fun pauseCapture()
        fun resumeCapture()
        fun stopCapture()

        /** Call [onTimer] in [delayMs], replacing any earlier request; null cancels. */
        fun setTimer(delayMs: Long?)
    }

    /** What the controller needs to know about the capture. */
    data class Capture(
        val status: CaptureStatus = CaptureStatus.IDLE,
        /** The game the capture was started for; null if it was started by hand in Jarvis. */
        val packageName: String? = null,
        /** Android says the captured app is hidden (one-app captures, Android 14+). */
        val hidden: Boolean = false,
    )

    /** Ask for capture consent as soon as a game opens. */
    var askConsentOnOpen: Boolean = false

    var armed: String? = null
        private set

    var foreground: String? = null
        private set

    private var capture = Capture()

    /** This capture has reported its game hidden at least once, so Android tells when the game leaves. */
    var gameVisibilityKnown = false
        private set

    private var dismissed: String? = null
    private var consentShownFor: String? = null
    private var awaySinceMs: Long? = null
    private var autoPaused = false

    fun onForeground(packageName: String?, nowMs: Long) {
        if (packageName == null || isTransient(packageName)) return
        foreground = packageName
        update(nowMs)
    }

    fun onCapture(capture: Capture, nowMs: Long) {
        if (capture.status == CaptureStatus.IDLE || capture.packageName != this.capture.packageName) gameVisibilityKnown = false
        if (capture.hidden) gameVisibilityKnown = true
        this.capture = capture
        update(nowMs)
    }

    fun onTimer(nowMs: Long) = update(nowMs)

    /** App rules or settings changed. */
    fun onRulesChanged(nowMs: Long) = update(nowMs)

    /** "Not now": stay hidden until this game has left the front. */
    fun onNotNow(nowMs: Long) {
        dismissed = armed ?: foreground
        update(nowMs)
    }

    private fun update(nowMs: Long) {
        val front = foreground
        // "Not now" and "already asked" last until that app has left the front.
        if (front != null && front != dismissed) dismissed = null
        if (front != null && front != consentShownFor) consentShownFor = null

        when (capture.status) {
            CaptureStatus.RECORDING, CaptureStatus.PAUSED -> {
                followCapturedGame(nowMs)
                return
            }
            // Mid-way: the dialog is up, the capture is starting or stopping. Decide once it settles.
            CaptureStatus.WAITING_FOR_CONSENT, CaptureStatus.STARTING, CaptureStatus.STOPPING -> return
            CaptureStatus.IDLE -> if (awaySinceMs != null || autoPaused) {
                awaySinceMs = null
                autoPaused = false
                effects.setTimer(null)
            }
        }

        val target = front?.takeIf { it != dismissed && shouldArm(it) }
        if (target != armed) {
            armed = target
            effects.setArmed(target)
        }
        if (target != null && askConsentOnOpen && consentShownFor != target) {
            consentShownFor = target
            effects.showConsent(target)
        }
    }

    private fun followCapturedGame(nowMs: Long) {
        val game = capture.packageName ?: return // started by hand: not tied to a game
        val away = capture.hidden || (!gameVisibilityKnown && foreground != null && foreground != game)
        if (!away) {
            if (awaySinceMs != null) {
                awaySinceMs = null
                effects.setTimer(null)
            }
            if (autoPaused) {
                autoPaused = false
                if (capture.status == CaptureStatus.PAUSED) effects.resumeCapture()
            }
            return
        }
        val since = awaySinceMs ?: nowMs.also { awaySinceMs = it }
        if (capture.status == CaptureStatus.RECORDING && !autoPaused) {
            autoPaused = true
            effects.pauseCapture()
        }
        val remaining = since + leaveGraceMs - nowMs
        if (remaining > 0) {
            effects.setTimer(remaining)
        } else {
            effects.setTimer(null)
            effects.stopCapture()
        }
    }

    companion object {
        /** How long a game may be away (home screen, another app) before its capture stops. */
        const val LEAVE_GRACE_MS = 15_000L

        const val WATCH_POLL_MS = 3_000L
        const val ARMED_POLL_MS = 5_000L
        const val CAPTURE_POLL_MS = 5_000L

        /**
         * During a one-app capture Android reports the game being hidden, so no fast checking is needed;
         * this slow check only matters if "entire screen" was picked in Android's dialog after all.
         */
        const val SAFETY_POLL_MS = 30_000L

        /**
         * How often to check the app in front; null: not at all. [gameVisibilityKnown]: the capture has
         * shown that Android reports its game leaving and coming back ([ArmController.gameVisibilityKnown]).
         */
        fun pollIntervalMs(
            screenOn: Boolean,
            armed: Boolean,
            capture: Capture,
            appOnlyCapture: Boolean,
            gameVisibilityKnown: Boolean = false,
        ): Long? = when {
            !screenOn -> null
            capture.status == CaptureStatus.RECORDING || capture.status == CaptureStatus.PAUSED -> when {
                capture.packageName == null -> null // started by hand: nothing to follow
                gameVisibilityKnown -> null // Android reports the game leaving and coming back
                appOnlyCapture -> SAFETY_POLL_MS
                else -> CAPTURE_POLL_MS
            }
            capture.status != CaptureStatus.IDLE -> null // the service checks again once this settles
            armed -> ARMED_POLL_MS
            else -> WATCH_POLL_MS
        }
    }
}
