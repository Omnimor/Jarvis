package app.jarvis.mobile.settings

import app.jarvis.mobile.buffer.FileNamer
import kotlinx.serialization.Serializable

/**
 * Everything the user can configure, stored as JSON (see [SettingsStore]). Fields only ever get added
 * with defaults, so older files keep loading; [schemaVersion] is there for changes that need migrating.
 */
@Serializable
data class Settings(
    val schemaVersion: Int = CURRENT_SCHEMA,
    /** Length of a saved clip, in seconds (5–600). */
    val clipSeconds: Int = 30,
    /** Keep recording this long after a trigger before saving (0–60 s). */
    val postTriggerSeconds: Int = 0,
    /** Ignore new triggers for this long after one is accepted (0–120 s). */
    val cooldownSeconds: Int = 5,
    val filenameTemplate: String = FileNamer.DEFAULT_TEMPLATE,
    val quality: QualityPreset = QualityPreset.BALANCED,
    val captureMode: CaptureMode = CaptureMode.ONE_APP,
) {
    /** How much video the replay buffer keeps: the longest clip plus the post-trigger time. */
    val bufferSeconds: Int get() = clipSeconds + postTriggerSeconds

    /** A copy with every value inside its allowed range. */
    fun sanitized(): Settings = copy(
        schemaVersion = CURRENT_SCHEMA,
        clipSeconds = clipSeconds.coerceIn(5, 600),
        postTriggerSeconds = postTriggerSeconds.coerceIn(0, 60),
        cooldownSeconds = cooldownSeconds.coerceIn(0, 120),
        filenameTemplate = filenameTemplate.takeIf { FileNamer.validate(it) == null } ?: FileNamer.DEFAULT_TEMPLATE,
    )

    companion object {
        const val CURRENT_SCHEMA = 1
    }
}

/** Video quality. The short side is scaled to [shortSide] pixels (never upscaled). */
@Serializable
enum class QualityPreset(val label: String, val shortSide: Int, val fps: Int, val bitrate: Int) {
    BATTERY_SAVER("Battery saver", 540, 30, 2_500_000),
    BALANCED("Balanced", 720, 30, 4_000_000),
    QUALITY("Quality", 1080, 60, 12_000_000),
}

/** What Android's screen-capture dialog offers first. */
@Serializable
enum class CaptureMode(val label: String) {
    /** Only the game's window: Jarvis' own bubble, notifications and pop-ups never appear in clips. */
    ONE_APP("One app"),

    /** The whole screen, including anything shown on top of the game. */
    ENTIRE_SCREEN("Entire screen"),
}
