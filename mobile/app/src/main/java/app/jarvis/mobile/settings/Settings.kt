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

    /** Watch for games and get ready (bubble + notification) when one opens. */
    val autoArm: Boolean = true,
    /** Start watching again after the phone restarts (only while [autoArm] is on). */
    val startOnBoot: Boolean = true,
    /** Show Android's screen-capture dialog as soon as a game opens, instead of waiting for a tap. */
    val askConsentOnGameOpen: Boolean = false,
    /** Leave the bubble on screen after the game is closed (tap it to open the control panel). */
    val keepBubbleAfterGame: Boolean = false,
    val bubble: BubbleSettings = BubbleSettings(),
    /** Per-app choices and overrides, by package name. Apps without an entry follow game detection. */
    val appRules: Map<String, AppRule> = emptyMap(),
) {
    /** How much video the replay buffer keeps: the longest clip plus the post-trigger time. */
    val bufferSeconds: Int get() = clipSeconds + postTriggerSeconds

    /** The rule for [packageName]; the default rule (follow game detection, no overrides) if it has none. */
    fun ruleFor(packageName: String): AppRule = appRules[packageName] ?: AppRule()

    /** These settings with [packageName]'s overrides (clip length, quality) applied. */
    fun forApp(packageName: String?): Settings {
        val rule = packageName?.let { appRules[it] } ?: return this
        return copy(
            clipSeconds = rule.clipSeconds ?: clipSeconds,
            quality = rule.quality ?: quality,
        ).sanitized()
    }

    /** A copy with every value inside its allowed range. */
    fun sanitized(): Settings = copy(
        schemaVersion = CURRENT_SCHEMA,
        clipSeconds = clipSeconds.coerceIn(MIN_CLIP_SECONDS, MAX_CLIP_SECONDS),
        postTriggerSeconds = postTriggerSeconds.coerceIn(0, 60),
        cooldownSeconds = cooldownSeconds.coerceIn(0, 120),
        filenameTemplate = filenameTemplate.takeIf { FileNamer.validate(it) == null } ?: FileNamer.DEFAULT_TEMPLATE,
        bubble = bubble.sanitized(),
        // Rules that say nothing beyond the defaults are dropped, so the file only lists real choices.
        appRules = appRules
            .filterKeys { it.isNotBlank() }
            .mapValues { it.value.sanitized() }
            .filterValues { !it.isDefault },
    )

    companion object {
        const val CURRENT_SCHEMA = 1
        const val MIN_CLIP_SECONDS = 5
        const val MAX_CLIP_SECONDS = 600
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

/** Whether Jarvis gets ready when an app opens. */
@Serializable
enum class AppMode(val label: String) {
    /** Follow game detection: Android's "game" category, or the app declaring itself a game. */
    AUTO("Auto"),
    ALWAYS("Always"),
    NEVER("Never"),
}

/** The user's choice for one app, with optional overrides; null means "use the general setting". */
@Serializable
data class AppRule(
    val mode: AppMode = AppMode.AUTO,
    val clipSeconds: Int? = null,
    val quality: QualityPreset? = null,
    /** Voice trigger on or off for this app (the voice trigger arrives in phase 4). */
    val voice: Boolean? = null,
) {
    val isDefault: Boolean get() = mode == AppMode.AUTO && clipSeconds == null && quality == null && voice == null

    fun sanitized(): AppRule =
        copy(clipSeconds = clipSeconds?.coerceIn(Settings.MIN_CLIP_SECONDS, Settings.MAX_CLIP_SECONDS))
}

/** The floating clip button shown over games. */
@Serializable
data class BubbleSettings(
    /** Off: no bubble; use the notification (and, later, your voice). */
    val enabled: Boolean = true,
    /** Diameter in dp (32–72). */
    val sizeDp: Int = 48,
    /** How visible the bubble is after it fades (0.15–1). */
    val idleOpacity: Float = 0.45f,
    /** Seconds without a touch before the bubble fades (1–30). */
    val fadeAfterSeconds: Int = 3,
    /** Which screen edge it snaps to. */
    val edge: BubbleEdge = BubbleEdge.RIGHT,
    /** Vertical position, 0 = top, 1 = bottom of the usable area. */
    val verticalFraction: Float = 0.35f,
) {
    fun sanitized(): BubbleSettings = copy(
        sizeDp = sizeDp.coerceIn(32, 72),
        idleOpacity = (if (idleOpacity.isNaN()) 0.45f else idleOpacity).coerceIn(0.15f, 1f),
        fadeAfterSeconds = fadeAfterSeconds.coerceIn(1, 30),
        verticalFraction = (if (verticalFraction.isNaN()) 0.35f else verticalFraction).coerceIn(0f, 1f),
    )
}

@Serializable
enum class BubbleEdge { LEFT, RIGHT }
