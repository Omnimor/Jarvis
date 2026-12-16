package app.jarvis.mobile.buffer

import android.net.Uri

/** What asked for a clip; `token` goes into file names through `{trigger}`. */
enum class TriggerSource(val token: String) {
    NOTIFICATION("notification"),
    APP_BUTTON("button"),
    BUBBLE("bubble"),
    PANEL("panel"),
}

data class ClipRequest(
    /** When the clip was asked for, on the monotonic clock video frames are stamped with (µs). */
    val triggerUs: Long,
    val lengthSeconds: Int,
    val postSeconds: Int,
    val source: TriggerSource,
    /** Name of the captured app, for `{game}`. */
    val appLabel: String,
    val filenameTemplate: String,
)

sealed interface ClipOutcome {
    val request: ClipRequest

    data class Saved(
        override val request: ClipRequest,
        val uri: Uri,
        val displayName: String,
        val durationMs: Long,
        val sizeBytes: Long,
    ) : ClipOutcome

    data class Failed(override val request: ClipRequest, val message: String) : ClipOutcome
}

class ClipException(message: String) : Exception(message)
