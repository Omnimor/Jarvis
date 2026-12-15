from __future__ import annotations

import itertools
from pathlib import Path

import pytest

from jarvis.recorder.segments import (
    SESSION_PREFIX,
    PinSet,
    Segment,
    SegmentList,
    cleanup_stale_sessions,
    expired,
    parse_list_line,
    segment_index,
    select_segments,
)

BASE = 1_700_000_000.0


def make_segments(count: int, *, start: float = BASE, length: float = 1.0, session: str = "s1") -> list[Segment]:
    return [
        Segment(session, i, Path(f"seg_{i:06d}.ts"), start + i * length, start + (i + 1) * length) for i in range(count)
    ]


# --------------------------------------------------------------------------- list parsing


def test_parse_list_line() -> None:
    assert parse_list_line("seg_000003.ts,3.000000,4.016667\n") == ("seg_000003.ts", 3.0, 4.016667)
    assert parse_list_line("") is None
    assert parse_list_line("garbage") is None
    assert segment_index("seg_000123.ts") == 123
    assert segment_index("other.txt") is None


def test_segment_list_follows_a_growing_file_and_skips_the_first_entry(tmp_path: Path) -> None:
    csv_file = tmp_path / "segments.csv"
    segments = SegmentList("s1", tmp_path, csv_file, anchor=BASE)
    assert segments.poll() == []  # file does not exist yet
    csv_file.write_bytes(b"seg_000000.ts,0.000000,1.500000\nseg_000001.ts,1.500000,2.5")
    assert segments.poll() == []  # first entry skipped (its start time is wrong), second line incomplete
    with open(csv_file, "ab") as handle:
        handle.write(b"00000\nseg_000002.ts,2.500000,3.500000\n")
    added = segments.poll()
    assert [s.index for s in added] == [1, 2]
    assert added[0].start == pytest.approx(BASE + 1.5)
    assert added[0].end == pytest.approx(BASE + 2.5)
    assert added[0].path == tmp_path / "seg_000001.ts"
    assert segments.poll() == []
    assert segments.latest_end() == pytest.approx(BASE + 3.5)
    segments.forget(added[:1])
    assert [s.index for s in segments.segments()] == [2]


# --------------------------------------------------------------------------- selection


def test_selects_from_the_keyframe_before_the_start() -> None:
    segments = make_segments(60)
    selection = select_segments(segments, BASE + 20.4, BASE + 50.4)
    assert selection is not None
    assert [s.index for s in selection.segments] == list(range(20, 51))
    assert selection.video_start == BASE + 20
    assert selection.duration == pytest.approx(30.4)
    assert selection.lead == pytest.approx(0.4)
    assert not selection.truncated_start and not selection.truncated_end


def test_exact_boundaries_do_not_add_extra_segments() -> None:
    segments = make_segments(60)
    selection = select_segments(segments, BASE + 10, BASE + 40)
    assert selection is not None
    assert [s.index for s in selection.segments] == list(range(10, 40))
    assert selection.duration == pytest.approx(30)
    assert selection.lead == 0


def test_short_buffer_truncates_the_start() -> None:
    segments = make_segments(10, start=BASE + 100)
    selection = select_segments(segments, BASE + 80, BASE + 108.5)
    assert selection is not None
    assert selection.truncated_start
    assert selection.video_start == BASE + 100
    assert selection.duration == pytest.approx(8.5)


def test_end_beyond_the_footage_is_clamped() -> None:
    segments = make_segments(10)
    selection = select_segments(segments, BASE + 5, BASE + 12)
    assert selection is not None
    assert selection.truncated_end
    assert selection.t_end == BASE + 10


def test_a_gap_starts_the_clip_after_it() -> None:
    segments = make_segments(10)
    later = [
        Segment("s1", 20 + i, Path(f"g{i}.ts"), BASE + 15 + i, BASE + 16 + i) for i in range(10)
    ]  # 5 s gap after BASE+10
    selection = select_segments(segments + later, BASE + 2, BASE + 20.5)
    assert selection is not None
    assert selection.video_start == BASE + 15
    assert selection.truncated_start


def test_sessions_are_never_mixed() -> None:
    first = make_segments(10, session="a")
    second = make_segments(10, start=BASE + 10, session="b")  # touches the first one but is another session
    selection = select_segments(first + second, BASE + 5, BASE + 15)
    assert selection is not None
    assert {s.session_id for s in selection.segments} == {"b"}
    assert selection.truncated_start


def test_no_overlap_returns_none() -> None:
    segments = make_segments(10)
    assert select_segments(segments, BASE + 20, BASE + 30) is None
    assert select_segments(segments, BASE - 30, BASE - 1) is None
    assert select_segments([], BASE, BASE + 1) is None
    with pytest.raises(ValueError, match="t_end"):
        select_segments(segments, BASE + 5, BASE + 5)


def test_variable_segment_lengths() -> None:
    times = [0.0, 1.0, 2.5, 3.0, 4.75, 6.0]
    segments = [
        Segment("s", i, Path(f"{i}.ts"), BASE + a, BASE + b) for i, (a, b) in enumerate(itertools.pairwise(times))
    ]
    selection = select_segments(segments, BASE + 2.0, BASE + 5.0)
    assert selection is not None
    assert [s.index for s in selection.segments] == [1, 2, 3, 4]
    assert selection.video_start == BASE + 1.0
    assert selection.duration == pytest.approx(4.0)


# --------------------------------------------------------------------------- pins and cleanup


def test_pinned_segments_are_kept() -> None:
    segments = make_segments(20)
    pins = PinSet()
    token = pins.pin(BASE + 3.5, BASE + 6)
    old = expired(segments, keep_from=BASE + 10, pins=pins)
    assert [s.index for s in old] == [0, 1, 2, 6, 7, 8]
    pins.unpin(token)
    assert len(expired(segments, keep_from=BASE + 10, pins=pins)) == 9  # segment 9 ends at the boundary


def test_cleanup_only_touches_jarvis_session_folders(tmp_path: Path) -> None:
    stale = tmp_path / f"{SESSION_PREFIX}old"
    stale.mkdir()
    (stale / "seg_000001.ts").write_bytes(b"x")
    (stale / "segments.csv").write_text("x")
    foreign_in_session = tmp_path / f"{SESSION_PREFIX}with-user-file"
    foreign_in_session.mkdir()
    (foreign_in_session / "notes.docx").write_text("keep me")
    other = tmp_path / "my-folder"
    other.mkdir()
    (other / "seg_000001.ts").write_bytes(b"x")
    (tmp_path / "video.ts").write_bytes(b"x")

    assert cleanup_stale_sessions(tmp_path) == 1
    assert not stale.exists()
    assert (foreign_in_session / "notes.docx").exists()
    assert (other / "seg_000001.ts").exists()
    assert (tmp_path / "video.ts").exists()
