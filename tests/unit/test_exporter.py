from __future__ import annotations

from datetime import UTC, datetime
from pathlib import Path, PurePosixPath, PureWindowsPath

import pytest

from jarvis.config.schema import Container
from jarvis.recorder.exporter import ExportRequest, build_export_args, concat_list_entry, write_concat_list
from jarvis.recorder.segments import Segment, Selection


@pytest.mark.parametrize(
    ("path", "line"),
    [
        # av_get_token would turn C:\Users\me into C:Usersme: use forward slashes on Windows
        (PureWindowsPath(r"C:\Users\runneradmin\AppData\Local\Jarvis\seg_000001.ts"),
         "C:/Users/runneradmin/AppData/Local/Jarvis/seg_000001.ts"),
        # a quote would start a quoted section
        (PureWindowsPath(r"D:\Clips\O'Brien's buffer\seg_000002.ts"), r"D:/Clips/O\'Brien\'s buffer/seg_000002.ts"),
        (PureWindowsPath(r"\\nas\share\buffer\seg_000003.ts"), "//nas/share/buffer/seg_000003.ts"),
        (PurePosixPath("/tmp/plain/seg_000004.ts"), "/tmp/plain/seg_000004.ts"),
        (PurePosixPath("/tmp/odd \\ name's/seg_000005.ts"), r"/tmp/odd \\ name\'s/seg_000005.ts"),
    ],
)  # fmt: skip
def test_concat_list_entries_survive_ffmpeg_unescaping(path: PureWindowsPath | PurePosixPath, line: str) -> None:
    assert concat_list_entry(path) == line
    assert unescape_like_av_get_token(line) == (path.as_posix() if isinstance(path, PureWindowsPath) else str(path))


def unescape_like_av_get_token(text: str) -> str:
    """Python model of FFmpeg's ``av_get_token`` for one line (backslash escapes, single-quoted sections)."""
    out: list[str] = []
    i = 0
    while i < len(text):
        char = text[i]
        if char == "\\" and i + 1 < len(text):
            out.append(text[i + 1])
            i += 2
        elif char == "'":
            end = text.find("'", i + 1)
            end = len(text) if end < 0 else end
            out.append(text[i + 1 : end])
            i = end + 1
        else:
            out.append(char)
            i += 1
    return "".join(out)


def test_list_file_uses_unix_newlines(tmp_path: Path) -> None:
    list_file = tmp_path / "list.txt"
    write_concat_list(list_file, [tmp_path / "a.ts", tmp_path / "b.ts"])
    assert list_file.read_bytes().count(b"\r") == 0
    assert len(list_file.read_text(encoding="utf-8").splitlines()) == 2


def test_export_args_stream_copy_and_cut_at_the_end(tmp_path: Path) -> None:
    segments = tuple(Segment("s", i, tmp_path / f"seg_{i:06d}.ts", 100.0 + i, 101.0 + i) for i in range(3))
    selection = Selection(segments, 100.0, 100.4, 102.5, truncated_start=False, truncated_end=False)
    request = ExportRequest(selection, tmp_path / "clip.mp4", Container.MP4, created=datetime(2026, 1, 2, tzinfo=UTC))
    argv = build_export_args(Path("ffmpeg"), request, tmp_path / "list.txt", tmp_path / "clip.partial.mp4")
    assert argv[argv.index("-i") + 1] == f"concatf:{tmp_path / 'list.txt'}"
    assert argv[argv.index("-c") + 1] == "copy"
    assert argv[argv.index("-t") + 1] == "2.500000"  # from the keyframe at 100.0 to t_end
    assert "+faststart" in argv and argv[-1].endswith("clip.partial.mp4")
