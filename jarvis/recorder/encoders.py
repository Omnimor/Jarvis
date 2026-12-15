"""Video encoder selection and per-vendor arguments.

Every encoder is configured for clean stream-copy cuts: a fixed keyframe interval (GOP), keyframes that are
IDR frames, no scene-cut keyframes, and no B-frames.
"""

from __future__ import annotations

from dataclasses import dataclass

from jarvis.config.schema import Codec, EncoderChoice, RateControl, VideoSettings
from jarvis.recorder.capabilities import CapabilityProbe

ENCODER_NAMES: dict[EncoderChoice, dict[Codec, str]] = {
    EncoderChoice.NVENC: {Codec.H264: "h264_nvenc", Codec.HEVC: "hevc_nvenc", Codec.AV1: "av1_nvenc"},
    EncoderChoice.AMF: {Codec.H264: "h264_amf", Codec.HEVC: "hevc_amf", Codec.AV1: "av1_amf"},
    EncoderChoice.QSV: {Codec.H264: "h264_qsv", Codec.HEVC: "hevc_qsv", Codec.AV1: "av1_qsv"},
    EncoderChoice.X264: {Codec.H264: "libx264", Codec.HEVC: "libx265", Codec.AV1: "libsvtav1"},
}

FAMILY_LABELS: dict[EncoderChoice, str] = {
    EncoderChoice.NVENC: "NVIDIA NVENC",
    EncoderChoice.AMF: "AMD AMF",
    EncoderChoice.QSV: "Intel Quick Sync",
    EncoderChoice.X264: "CPU (software)",
}

_VENDOR_FAMILY = {"nvidia": EncoderChoice.NVENC, "amd": EncoderChoice.AMF, "intel": EncoderChoice.QSV}
_HARDWARE_ORDER = (EncoderChoice.NVENC, EncoderChoice.AMF, EncoderChoice.QSV)


@dataclass(frozen=True)
class EncoderSpec:
    family: EncoderChoice
    codec: Codec
    name: str

    @property
    def hardware(self) -> bool:
        return self.family is not EncoderChoice.X264

    @property
    def label(self) -> str:
        return f"{FAMILY_LABELS[self.family]} {self.codec.value.upper()} ({self.name})"


def spec(family: EncoderChoice, codec: Codec) -> EncoderSpec:
    return EncoderSpec(family, codec, ENCODER_NAMES[family][codec])


def candidate_encoders(choice: EncoderChoice, codec: Codec, preferred_vendor: str | None = None) -> list[EncoderSpec]:
    """Encoders to try, best first. Always ends with x264 (H.264 on the CPU) as the last resort.

    Auto puts the GPU that drives the captured monitor first. If the chosen codec is unavailable, H.264 on
    the GPU is preferred over HEVC/AV1 on the CPU (those are too slow for real-time capture while gaming).
    """
    if choice is EncoderChoice.AUTO:
        families = list(_HARDWARE_ORDER)
        first = _VENDOR_FAMILY.get(preferred_vendor or "")
        if first is not None:
            families.remove(first)
            families.insert(0, first)
    elif choice is EncoderChoice.X264:
        families = []
    else:
        families = [choice]

    ordered: list[EncoderSpec] = []
    if choice is EncoderChoice.X264:
        ordered.append(spec(EncoderChoice.X264, codec))
    ordered += [spec(f, codec) for f in families]
    if codec is not Codec.H264:
        ordered += [spec(f, Codec.H264) for f in families]
    ordered.append(spec(EncoderChoice.X264, Codec.H264))
    unique: list[EncoderSpec] = []
    for item in ordered:
        if item not in unique:
            unique.append(item)
    return unique


def resolve_encoders(
    choice: EncoderChoice, codec: Codec, probe: CapabilityProbe, preferred_vendor: str | None = None
) -> list[EncoderSpec]:
    """Candidates that this FFmpeg has and (for GPUs) that pass a test encode."""
    return [c for c in candidate_encoders(choice, codec, preferred_vendor) if probe.encoder_works(c.name)]


def _kbps(value: int) -> str:
    return f"{value}k"


def encoder_args(encoder: EncoderSpec, video: VideoSettings, gop: int) -> list[str]:
    """Output arguments for ``encoder`` (codec, preset, GOP and rate control)."""
    target = video.bitrate_kbps
    peak = video.max_bitrate_kbps or int(target * 1.5)
    quality = str(video.quality)
    rc = video.rate_control
    args = ["-c:v", encoder.name]

    if encoder.family is EncoderChoice.NVENC:
        args += ["-preset", "p5", "-tune", "hq", "-bf", "0", "-g", str(gop)]
        if encoder.codec is not Codec.AV1:
            args += ["-forced-idr", "1", "-no-scenecut", "1"]
        if rc is RateControl.CQP:
            args += ["-rc", "constqp", "-qp", quality]
        elif rc is RateControl.CBR:
            args += ["-rc", "cbr", "-b:v", _kbps(target), "-maxrate", _kbps(target), "-bufsize", _kbps(2 * target)]
        else:
            args += ["-rc", "vbr", "-b:v", _kbps(target), "-maxrate", _kbps(peak), "-bufsize", _kbps(2 * peak)]
    elif encoder.family is EncoderChoice.AMF:
        args += ["-usage", "transcoding", "-quality", "balanced", "-bf", "0", "-g", str(gop)]
        if rc is RateControl.CQP:
            args += ["-rc", "cqp", "-qp_i", quality, "-qp_p", quality]
        elif rc is RateControl.CBR:
            args += ["-rc", "cbr", "-b:v", _kbps(target), "-maxrate", _kbps(target), "-bufsize", _kbps(2 * target)]
        else:
            args += ["-rc", "vbr_peak", "-b:v", _kbps(target), "-maxrate", _kbps(peak), "-bufsize", _kbps(2 * peak)]
    elif encoder.family is EncoderChoice.QSV:
        args += ["-preset", "veryfast", "-bf", "0", "-g", str(gop), "-look_ahead", "0"]
        if rc is RateControl.CQP:
            args += ["-q:v", quality]
        elif rc is RateControl.CBR:
            args += ["-b:v", _kbps(target), "-maxrate", _kbps(target), "-bufsize", _kbps(2 * target)]
        else:
            args += ["-b:v", _kbps(target), "-maxrate", _kbps(peak), "-bufsize", _kbps(2 * peak)]
    elif encoder.name == "libx265":
        args += ["-preset", "veryfast", "-x265-params", f"keyint={gop}:min-keyint={gop}:scenecut=0:bframes=0"]
        args += _software_rc(rc, quality, target, peak)
    elif encoder.name == "libsvtav1":
        args += ["-preset", "10", "-g", str(gop), "-svtav1-params", "scd=0"]
        args += _software_rc(rc, quality, target, peak)
    else:  # libx264
        args += ["-preset", "veryfast", "-bf", "0", "-g", str(gop), "-keyint_min", str(gop), "-sc_threshold", "0"]
        args += _software_rc(rc, quality, target, peak)
        if rc is RateControl.CBR:
            args += ["-x264-params", "nal-hrd=cbr"]
    return args


def _software_rc(rc: RateControl, quality: str, target: int, peak: int) -> list[str]:
    if rc is RateControl.CQP:
        return ["-crf", quality]
    if rc is RateControl.CBR:
        return ["-b:v", _kbps(target), "-maxrate", _kbps(target), "-bufsize", _kbps(2 * target)]
    return ["-b:v", _kbps(target), "-maxrate", _kbps(peak), "-bufsize", _kbps(2 * peak)]
