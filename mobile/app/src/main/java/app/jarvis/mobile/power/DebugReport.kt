package app.jarvis.mobile.power

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.view.Display
import app.jarvis.mobile.BuildConfig
import app.jarvis.mobile.JLog
import app.jarvis.mobile.capture.DisplayInfo
import app.jarvis.mobile.capture.EncoderSelector
import app.jarvis.mobile.service.ArmState
import app.jarvis.mobile.service.CaptureState
import app.jarvis.mobile.ui.PermissionState
import app.jarvis.mobile.settings.Settings
import app.jarvis.mobile.settings.SettingsSerializer
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** A plain-text report about the phone and the capture, for sharing when something goes wrong. */
object DebugReport {

    fun build(
        context: Context,
        state: CaptureState,
        arm: ArmState,
        settings: Settings,
        stats: EngineStats?,
        rates: LiveRates?,
    ): String = buildString {
        appendLine("Jarvis Mobile debug report, ${LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)}")
        appendLine()
        appendLine("App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${apiLevel()}), build ${Build.DISPLAY}, security patch ${Build.VERSION.SECURITY_PATCH}")
        oneUiVersion()?.let { appendLine("Samsung One UI: $it") }
        appendLine("Chip: ${if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE}")
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        appendLine("Screen: ${DisplayInfo.realSize(context)} at ${DisplayInfo.densityDpi(context)} dpi, ${"%.0f".format(display.refreshRate)} Hz")

        val activityManager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        appendLine(
            "RAM: ${memory.totalMem / MB} MB total, ${memory.availMem / MB} MB available, low-RAM device: " +
                "${activityManager.isLowRamDevice}, app heap limit ${activityManager.memoryClass} MB",
        )
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        appendLine(
            "Power: battery saver ${if (power.isPowerSaveMode) "on" else "off"}, thermal status " +
                "${thermalName(power.currentThermalStatus)}, battery ${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%" +
                (if (battery.isCharging) ", charging" else "") +
                ", current_now ${battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)} (raw)",
        )
        appendLine()
        appendLine("Settings: ${SettingsSerializer.json.encodeToString(Settings.serializer(), settings).replace(Regex("\\s+"), " ")}")
        val permissions = PermissionState.read(context)
        appendLine(
            "Permissions: notifications ${permissions.notifications}, usage access ${permissions.usageAccess}, " +
                "overlay ${permissions.overlay}, battery unrestricted ${permissions.batteryUnrestricted}",
        )
        appendLine(
            "Games: watching ${arm.watching}, in front ${arm.foreground ?: "?"}, armed ${arm.armed?.let { "${it.label} (${it.packageName})" } ?: "no"}",
        )
        appendLine(
            "Capture: ${state.status}${if (state.contentHidden) ", captured app hidden" else ""}, saving ${state.savingClips}, " +
                "app ${state.app?.packageName ?: "none"}, mode ${state.mode ?: "?"}, clip ${state.clipSeconds} s",
        )
        state.info?.let {
            appendLine(
                "Encoder: ${it.encoderName} (${if (it.hardware) "hardware" else "software"}), ${it.width}x${it.height} " +
                    "${it.fps} fps, ${it.bitrate / 1000} kbps target; buffer ${it.bufferSeconds} s in ${it.ringBytes / MB} MB (${it.ringStorage})",
            )
        }
        stats?.let {
            appendLine(
                "Stats: ${it.uptimeMs / 1000} s running, ${it.framesEncoded} frames (${it.keyFramesEncoded} keyframes), " +
                    "avg %.1f fps, avg %.2f Mbps, Jarvis CPU avg %.1f%% of one core".format(it.averageFps, it.averageBitrate / 1e6, it.averageCpuPercent),
            )
            appendLine(
                "Buffer: ${it.ring.frames} frames over %.1f s, %.1f of %.1f MB used, %d evicted, generation %d".format(
                    it.ring.spanUs / 1e6,
                    it.ring.usedBytes / 1e6,
                    it.ring.capacityBytes / 1e6,
                    it.ring.evictedFrames,
                    it.generation,
                ),
            )
        }
        rates?.let { appendLine("Now: %.1f fps, %.2f Mbps, Jarvis CPU %.1f%%".format(it.fps, it.bitrate / 1e6, it.cpuPercent)) }
        state.lastClip?.let { appendLine("Last clip: ${it.displayName}, ${it.durationMs} ms, ${it.sizeBytes} bytes") }
        state.message?.let { appendLine("Last message: ${it.text}") }
        appendLine()
        appendLine("Video encoders:")
        try {
            EncoderSelector.describeAll().forEach { appendLine("  $it") }
        } catch (e: Exception) {
            appendLine("  (could not list: ${e.message})")
        }
        appendLine()
        appendLine("Recent log:")
        JLog.recent().forEach { appendLine("  $it") }
    }

    private fun apiLevel(): String =
        if (Build.VERSION.SDK_INT >= 36) {
            val full = Build.VERSION.SDK_INT_FULL
            "${full / 100_000}.${full % 100_000}"
        } else {
            Build.VERSION.SDK_INT.toString()
        }

    /** Samsung puts its One UI version in a field of its own; absent on other phones. */
    private fun oneUiVersion(): String? = try {
        val value = Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null) - 90_000
        if (value > 0) "${value / 10_000}.${value % 10_000 / 100}" else null
    } catch (e: Exception) {
        null
    }

    private fun thermalName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown ($status)"
    }

    private const val MB = 1024 * 1024
}
