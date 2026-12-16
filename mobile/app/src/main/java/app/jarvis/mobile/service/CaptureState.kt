package app.jarvis.mobile.service

import app.jarvis.mobile.settings.CaptureMode

enum class CaptureStatus {
    IDLE,

    /** The capture service is up and Android's screen-capture dialog is showing. */
    WAITING_FOR_CONSENT,
    STARTING,
    RECORDING,
    PAUSED,

    /** Capture ended; clips asked for earlier are still being saved. */
    STOPPING,
}

/** What the home screen and the notification show. */
data class CaptureState(
    val status: CaptureStatus = CaptureStatus.IDLE,
    val info: CaptureInfo? = null,
    /** The game this capture is for; null when it was started by hand in Jarvis. */
    val app: AppTarget? = null,
    /** What Android's dialog was asked to offer first. */
    val mode: CaptureMode? = null,
    /** Length of the clips saved now (the control panel can change it while recording). */
    val clipSeconds: Int = 30,
    /** Android 14+: the captured app is not visible right now. */
    val contentHidden: Boolean = false,
    val savingClips: Int = 0,
    val lastClip: SavedClip? = null,
    /** The latest message for the user (errors, why capture stopped). */
    val message: StatusMessage? = null,
)

data class CaptureInfo(
    val encoderName: String,
    val hardware: Boolean,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val bufferSeconds: Int,
    val ringBytes: Int,
    /** "RAM" or "file". */
    val ringStorage: String,
)

data class SavedClip(
    val uri: String,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val savedAtMs: Long,
)

data class StatusMessage(val text: String, val isError: Boolean, val id: Long = System.nanoTime())

/** An app Jarvis is ready for or capturing. */
data class AppTarget(val packageName: String, val label: String)

/** What the arming service knows; the bubble, the notification and the home screen show it. */
data class ArmState(
    /** The arming service runs and watches for games. */
    val watching: Boolean = false,
    /** Jarvis has Usage access, which it needs to see which app is in front. */
    val usageAccess: Boolean = false,
    /** A game (or an app set to Always) is in front and Jarvis is ready for it. */
    val armed: AppTarget? = null,
    /** The last app seen in front (debug panel). */
    val foreground: String? = null,
    /** "Keep the bubble after the game": a game was armed since the bubble was last hidden. */
    val bubbleKept: Boolean = false,
    /** The capture's game left the front and Jarvis paused the buffer; it resumes when the game is back. */
    val gameAway: Boolean = false,
)
