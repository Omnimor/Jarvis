package app.jarvis.mobile.capture

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import app.jarvis.mobile.capture.CaptureGeometry.Size
import app.jarvis.mobile.settings.QualityPreset

/** Picks the hardware H.264 encoder and the size, frame rate and bitrate it can actually do. */
object EncoderSelector {
    const val MIME: String = MediaFormat.MIMETYPE_VIDEO_AVC

    class NoEncoderException(message: String) : Exception(message)

    data class Choice(
        val codecName: String,
        val hardware: Boolean,
        val size: Size,
        /** The short side the size was scaled for; kept when the screen rotates. */
        val shortSide: Int,
        val fps: Int,
        val bitrate: Int,
        /** H.264 profile to ask for, or null for the encoder's default. */
        val profile: Int?,
        val level: Int?,
        val variableBitrate: Boolean,
    ) {
        val frameDurationUs: Long get() = 1_000_000L / fps
    }

    /** H.264 encoders, hardware first in the vendor's order of preference; software only if [allowSoftware]. */
    fun encoders(allowSoftware: Boolean): List<MediaCodecInfo> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info ->
                info.isEncoder && !info.isAlias && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) } &&
                    (allowSoftware || isHardware(info))
            }
            .sortedBy { if (isHardware(it)) 0 else 1 }

    fun isHardware(info: MediaCodecInfo): Boolean = info.isHardwareAccelerated && !info.isSoftwareOnly

    /** The best encoder setup for a [source]-sized screen at [preset]; throws [NoEncoderException] with a message for the user. */
    fun choose(source: Size, preset: QualityPreset, allowSoftware: Boolean): Choice {
        val candidates = encoders(allowSoftware)
        if (candidates.isEmpty()) {
            throw NoEncoderException(
                "This phone has no hardware H.264 video encoder that Jarvis can use. Jarvis never encodes " +
                    "video in software, because that would drain the battery and heat the phone.",
            )
        }
        for (shortSide in CaptureGeometry.fallbackShortSides(preset.shortSide)) {
            for (info in candidates) {
                val choice = fit(info, source, shortSide, preset.fps, preset.bitrate) ?: continue
                return choice
            }
        }
        throw NoEncoderException("The video encoder (${candidates.first().name}) cannot record this screen size.")
    }

    /** [current] adapted to captured content of size [content] (after a rotation), or null if the encoder cannot do it. */
    fun resized(current: Choice, content: Size): Choice? {
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == current.codecName } ?: return null
        return fit(info, content, current.shortSide, current.fps, current.bitrate, current.profile)
    }

    /** [current] with the Baseline profile, which has no B-frames. */
    fun withoutBFrames(current: Choice): Choice {
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == current.codecName }
        val caps = info?.getCapabilitiesForType(MIME)
        val (profile, level) = if (caps != null) pickProfile(caps, baselineOnly = true) else null to null
        return current.copy(profile = profile, level = level)
    }

    private fun fit(
        info: MediaCodecInfo,
        source: Size,
        shortSide: Int,
        fps: Int,
        bitrate: Int,
        profileOverride: Int? = null,
    ): Choice? {
        val caps = info.getCapabilitiesForType(MIME)
        val video = caps.videoCapabilities ?: return null
        if (CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) return null
        val size = CaptureGeometry.scaledSize(source, shortSide)
        if (!video.isSizeSupported(size.width, size.height)) return null
        val rate = listOf(fps, 30).distinct().firstOrNull { video.areSizeAndRateSupported(size.width, size.height, it.toDouble()) }
            ?: return null
        val (profile, level) = if (profileOverride != null) {
            profileOverride to caps.profileLevels.filter { it.profile == profileOverride }.maxOfOrNull { it.level }
        } else {
            pickProfile(caps, baselineOnly = false)
        }
        return Choice(
            codecName = info.name,
            hardware = isHardware(info),
            size = size,
            shortSide = shortSide,
            fps = rate,
            bitrate = video.bitrateRange.clamp(bitrate),
            profile = profile,
            level = level,
            variableBitrate = caps.encoderCapabilities?.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            ) == true,
        )
    }

    /** High profile (smaller files) when offered, else Main; or Constrained Baseline / Baseline. */
    private fun pickProfile(caps: CodecCapabilities, baselineOnly: Boolean): Pair<Int?, Int?> {
        val wanted = if (baselineOnly) {
            listOf(CodecProfileLevel.AVCProfileConstrainedBaseline, CodecProfileLevel.AVCProfileBaseline)
        } else {
            listOf(CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCProfileMain)
        }
        for (profile in wanted) {
            val level = caps.profileLevels.filter { it.profile == profile }.maxOfOrNull { it.level } ?: continue
            return profile to level
        }
        return null to null
    }

    /** One line per H.264/HEVC encoder, for the debug report. */
    fun describeAll(): List<String> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.startsWith("video/avc") || t.startsWith("video/hevc") } }
            .map { info ->
                val types = info.supportedTypes.filter { it.startsWith("video/") }.joinToString(",")
                val kind = if (isHardware(info)) "hardware" else "software"
                val alias = if (info.isAlias) ", alias" else ""
                "${info.name} [$types] $kind$alias"
            }
}
