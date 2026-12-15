package app.jarvis.mobile.service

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
