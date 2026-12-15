"""Load a recording and advance its waveform and quality on one clock."""

from __future__ import annotations

import csv
import math
from array import array
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from time import monotonic

import numpy as np

from .live import WINDOW_SECONDS
from .parser import CLIP_ABS, FS

PLAYBACK_SPEEDS = (0.25, 0.5, 1.0, 2.0, 4.0, 8.0)
_COLUMNS = ("相对秒", "原始码值", "最近质量")
_NO_QUALITY = -1


@dataclass(frozen=True)
class PlaybackData:
    path: Path
    seconds: np.ndarray
    samples: np.ndarray
    qualities: np.ndarray

    @property
    def duration(self) -> float:
        # The last sample occupies one more sample interval.
        return float(self.seconds[-1]) + 1 / FS


def load_playback(source: Path | str) -> PlaybackData:
    """Read a recording directory or a UTF-8 recording CSV, with or without BOM."""
    path = Path(source)
    seconds = array("d")
    samples = array("h")
    qualities = array("h")
    try:
        if path.is_dir():
            path = path / "samples.csv"
        if path.suffix.casefold() != ".csv":
            raise ValueError("请选择录制文件夹或 CSV 文件。")
        with path.open(encoding="utf-8-sig", newline="") as handle:
            rows = csv.DictReader(handle, strict=True)
            missing = [name for name in _COLUMNS if name not in (rows.fieldnames or ())]
            if missing:
                raise ValueError(f"CSV 缺少列：{'、'.join(missing)}。请选择录制窗口导出的 CSV。")
            for row in rows:
                try:
                    when = float(row["相对秒"])
                    count = int(row["原始码值"])
                    quality_text = row["最近质量"].strip()
                    quality = int(quality_text) if quality_text else _NO_QUALITY
                except (AttributeError, TypeError, ValueError) as exc:
                    raise ValueError(f"CSV 第 {rows.line_num} 行的样本格式有误。") from exc
                if not math.isfinite(when) or when < 0 or (seconds and when <= seconds[-1]):
                    raise ValueError(f"CSV 第 {rows.line_num} 行的相对秒须为非负数，并按顺序递增。")
                if not -32768 <= count <= 32767 or (quality_text and not 0 <= quality <= 255):
                    raise ValueError(f"CSV 第 {rows.line_num} 行的原始码值或最近质量超出范围。")
                seconds.append(when)
                samples.append(count)
                qualities.append(quality)
    except FileNotFoundError as exc:
        raise ValueError("找不到录制 CSV。请选择包含 samples.csv 的文件夹或已有的 CSV 文件。") from exc
    except (OSError, UnicodeError, csv.Error) as exc:
        raise ValueError(f"无法读取「{path.name}」。请确认文件可访问，并且是录制导出的 UTF-8 CSV。") from exc
    if not seconds:
        raise ValueError("CSV 中没有波形样本。请选择一段有数据的录制。")
    times = np.asarray(seconds)
    times -= times[0]
    return PlaybackData(path, times, np.asarray(samples), np.asarray(qualities))


@dataclass(frozen=True)
class PlaybackSnapshot:
    position: float
    playing: bool
    samples: np.ndarray
    sample_ages: np.ndarray
    quality: int | None
    n_clip: int


class Playback:
    """Advance by elapsed monotonic time, independent of the UI refresh rate."""

    def __init__(
        self,
        data: PlaybackData,
        *,
        capacity: int = int(WINDOW_SECONDS * FS),
        clock: Callable[[], float] | None = None,
    ) -> None:
        self.data = data
        self.capacity = capacity
        self.duration = data.duration
        self.speed = 1.0
        self._clock = monotonic if clock is None else clock
        self._position = 0.0
        self._last_tick: float | None = None

    @property
    def playing(self) -> bool:
        return self._last_tick is not None

    def play(self) -> None:
        if self.playing:
            return
        if self._position >= self.duration:
            self._position = 0.0
        self._last_tick = self._clock()

    def pause(self) -> None:
        self._advance()
        self._last_tick = None

    def seek(self, position: float) -> None:
        self._position = min(self.duration, max(0.0, position))
        if self.playing:
            self._last_tick = self._clock() if self._position < self.duration else None

    def set_speed(self, speed: float) -> None:
        if speed not in PLAYBACK_SPEEDS:
            raise ValueError("不支持的回放倍速。")
        self._advance()
        self.speed = speed

    def snapshot(self) -> PlaybackSnapshot:
        self._advance()
        seconds = self.data.seconds
        end = int(seconds.searchsorted(self._position, side="right"))
        oldest = int(seconds.searchsorted(self._position - self.capacity / FS))
        start = max(oldest, end - self.capacity)
        samples = self.data.samples[start:end]
        quality = int(self.data.qualities[end - 1])
        return PlaybackSnapshot(
            position=self._position,
            playing=self.playing,
            samples=samples,
            sample_ages=self._position - seconds[start:end],
            quality=None if quality == _NO_QUALITY else quality,
            n_clip=int(np.count_nonzero((samples >= CLIP_ABS) | (samples <= -CLIP_ABS))),
        )

    def _advance(self) -> None:
        if self._last_tick is None:
            return
        now = self._clock()
        self._position = min(self.duration, self._position + (now - self._last_tick) * self.speed)
        self._last_tick = now if self._position < self.duration else None
