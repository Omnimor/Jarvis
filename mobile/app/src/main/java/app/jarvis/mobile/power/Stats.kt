package app.jarvis.mobile.power

import android.os.Process
import android.os.SystemClock
import app.jarvis.mobile.buffer.RingStats

/** Counters from a running capture, for the debug panel and report. */
data class EngineStats(
    val ring: RingStats,
    val ringStorage: String,
    val framesEncoded: Long,
    val bytesEncoded: Long,
    val keyFramesEncoded: Long,
    val uptimeMs: Long,
    /** CPU time the app's process used since capture started (encoding itself runs in the media server). */
    val cpuMs: Long,
    val generation: Int,
) {
    /** Average CPU use of Jarvis' own process since capture started, in % of one core. */
    val averageCpuPercent: Double get() = if (uptimeMs <= 0) 0.0 else cpuMs * 100.0 / uptimeMs
    val averageFps: Double get() = if (uptimeMs <= 0) 0.0 else framesEncoded * 1000.0 / uptimeMs
    val averageBitrate: Double get() = if (uptimeMs <= 0) 0.0 else bytesEncoded * 8_000.0 / uptimeMs
}

/** Rates between two samples, e.g. one second apart. */
data class LiveRates(val fps: Double, val bitrate: Double, val cpuPercent: Double)

class RateSampler {
    private var lastFrames = -1L
    private var lastBytes = 0L
    private var lastCpuMs = 0L
    private var lastAtMs = 0L

    fun sample(stats: EngineStats?): LiveRates? {
        val now = SystemClock.elapsedRealtime()
        val cpu = Process.getElapsedCpuTime()
        val result = if (stats != null && lastFrames >= 0 && now > lastAtMs && stats.framesEncoded >= lastFrames) {
            val seconds = (now - lastAtMs) / 1000.0
            LiveRates(
                fps = (stats.framesEncoded - lastFrames) / seconds,
                bitrate = (stats.bytesEncoded - lastBytes) * 8 / seconds,
                cpuPercent = (cpu - lastCpuMs) * 100.0 / (now - lastAtMs),
            )
        } else {
            null
        }
        lastFrames = stats?.framesEncoded ?: -1
        lastBytes = stats?.bytesEncoded ?: 0
        lastCpuMs = cpu
        lastAtMs = now
        return result
    }
}
