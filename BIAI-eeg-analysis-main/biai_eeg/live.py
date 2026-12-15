"""Session state for the live display and its optional disk recording."""

from __future__ import annotations

import threading
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from .parser import CLIP_ABS, FLAT_STD, FS
from .quality_style import QualityAppearance, quality_appearance
from .recording import Recording, RecordingSource
from .stream import QualityFrame, RawFrame, StreamDecoder
from .wifi_link import UdpStats

WINDOW_SECONDS = 4.0

IDLE = "idle"
CONNECTED = "connected"
DISCONNECTED = "disconnected"
ERROR = "error"
DEMO = "demo"
SERIAL = "serial"
WIFI = "wifi"


@dataclass(frozen=True)
class LiveSnapshot:
    state: str
    connected: bool
    port: str
    error: str | None
    quality: int | None
    appearance: QualityAppearance
    samples: np.ndarray
    n_quality: int
    n_raw: int
    n_crc_fail: int
    n_clip: int
    bytes_in: int
    latest_flat: bool
    total_samples: int
    capacity: int
    recording_samples: int | None = None
    recording_error: str | None = None
    source: RecordingSource = SERIAL
    listen_endpoint: tuple[str, int] | None = None
    udp_stats: UdpStats | None = None


class LiveSession:
    """Apply decoded frames to a fixed window of raw samples.

    Reader threads call ``feed`` or ``feed_frames``. The window thread takes
    snapshots and calls ``begin`` after the previous reader stops.
    """

    def __init__(self, window_seconds: float = WINDOW_SECONDS) -> None:
        self.capacity = max(2, int(round(window_seconds * FS)))
        self.decoder = StreamDecoder()
        self.values = np.zeros(self.capacity, dtype=np.float64)
        self.pos = 0
        self.filled = 0
        self.total_samples = 0
        self.quality: int | None = None
        self.n_quality = 0
        self.n_raw = 0
        self.bytes_in = 0
        self.n_crc_fail = 0
        self.latest_flat = False
        self.connected = False
        self.port = ""
        self.source: RecordingSource = SERIAL
        self.listen_endpoint: tuple[str, int] | None = None
        self.udp_stats: UdpStats | None = None
        self.last_error: str | None = None
        self.state = IDLE
        self._failed = False
        self._recording: Recording | None = None
        self._lock = threading.Lock()

    def feed(self, data: bytes) -> None:
        if not data:
            return
        with self._lock:
            if self.source == WIFI or self.state in (DISCONNECTED, ERROR):
                return
            events = self.decoder.feed(data)
            self.bytes_in += len(data)
            self.n_crc_fail = self.decoder.n_crc_fail
            self._apply_frames_unlocked(events)

    def feed_frames(
        self,
        events: Iterable[QualityFrame | RawFrame],
        udp_stats: UdpStats | None = None,
        byte_count: int = 0,
    ) -> None:
        """Accept decoded frames and optionally the latest UDP receiver stats."""
        with self._lock:
            if self.state in (DISCONNECTED, ERROR):
                return
            if udp_stats is not None:
                if self.source != WIFI:
                    return
                self.udp_stats = udp_stats
            self.bytes_in += byte_count
            self._apply_frames_unlocked(events)

    def _apply_frames_unlocked(self, events: Iterable[QualityFrame | RawFrame]) -> None:
        for event in events:
            if isinstance(event, QualityFrame):
                self.quality = int(event.quality)
                self.n_quality += 1
            elif isinstance(event, RawFrame) and event.samples.size:
                self._append_unlocked(event.samples)
                self.n_raw += 1
                self.latest_flat = bool(float(np.std(event.samples)) < FLAT_STD)
                if self._recording is not None:
                    self._recording.append(event, self.quality)

    def start_recording(self, parent: Path | str) -> Path:
        with self._lock:
            if self._recording is not None:
                raise RuntimeError("已有录制正在进行。")
            if self.state not in (CONNECTED, DEMO):
                raise RuntimeError("请先开始采集或演示。")
            self._recording = Recording(parent, source=self.source)
            return self._recording.directory

    @property
    def recording_path(self) -> Path | None:
        with self._lock:
            return None if self._recording is None else self._recording.csv_path

    def stop_recording(self) -> Recording | None:
        """Detach at a frame boundary so finalizing cannot hold up new input."""
        with self._lock:
            recording = self._recording
            self._recording = None
            return recording

    def begin(
        self,
        port: str = "",
        *,
        source: RecordingSource = SERIAL,
        listen_endpoint: tuple[str, int] | None = None,
    ) -> None:
        """Clear the trace before a new source starts reading."""
        with self._lock:
            if self._recording is not None:
                raise RuntimeError("请先结束上一段录制。")
            if self.state in (CONNECTED, DEMO):
                raise RuntimeError("请先结束当前采集或演示。")
            self.decoder.reset()
            self.values.fill(0.0)
            self.pos = 0
            self.filled = 0
            self.total_samples = 0
            self.quality = None
            self.n_quality = 0
            self.n_raw = 0
            self.bytes_in = 0
            self.n_crc_fail = 0
            self.latest_flat = False
            self.connected = False
            self.port = port
            self.source = source
            self.listen_endpoint = listen_endpoint
            self.udp_stats = UdpStats() if source == WIFI else None
            self.last_error = None
            self.state = IDLE
            self._failed = False

    def mark_connected(self) -> None:
        with self._lock:
            if self._failed or self.source == DEMO:
                return
            self.connected = True
            self.state = CONNECTED
            self.last_error = None

    def mark_disconnected(self) -> None:
        with self._lock:
            self.connected = False
            self.state = DISCONNECTED
            self.last_error = None
            self._failed = False

    def mark_demo(self) -> None:
        with self._lock:
            if self.connected or self._recording is not None:
                raise RuntimeError("请先结束当前采集或录制。")
            self.connected = False
            self.port = ""
            self.source = DEMO
            self.listen_endpoint = None
            self.udp_stats = None
            self.last_error = None
            self.state = DEMO
            self._failed = False

    def fail(self, message: str) -> None:
        with self._lock:
            self.connected = False
            self.state = ERROR
            self.last_error = message
            self._failed = True

    def snapshot(self) -> LiveSnapshot:
        with self._lock:
            samples = self._ordered_unlocked()
            quality = self.quality
            recording = self._recording
            if samples.size:
                n_clip = int(np.count_nonzero(np.abs(samples) >= CLIP_ABS))
            else:
                n_clip = 0
            return LiveSnapshot(
                state=self.state,
                connected=self.connected,
                port=self.port,
                error=self.last_error,
                quality=quality,
                appearance=quality_appearance(quality),
                samples=samples,
                n_quality=self.n_quality,
                n_raw=self.n_raw,
                n_crc_fail=self.n_crc_fail,
                n_clip=n_clip,
                bytes_in=self.bytes_in,
                latest_flat=self.latest_flat,
                total_samples=self.total_samples,
                capacity=self.capacity,
                recording_samples=None if recording is None else recording.n_samples,
                recording_error=None if recording is None else recording.error,
                source=self.source,
                listen_endpoint=self.listen_endpoint,
                udp_stats=self.udp_stats,
            )

    def _append_unlocked(self, samples: np.ndarray) -> None:
        data = np.asarray(samples, dtype=np.float64).reshape(-1)
        count = int(data.size)
        if count <= 0:
            return
        self.total_samples += count
        if count >= self.capacity:
            self.values[:] = data[-self.capacity :]
            self.pos = 0
            self.filled = self.capacity
            return
        end = self.pos + count
        if end <= self.capacity:
            self.values[self.pos : end] = data
        else:
            first = self.capacity - self.pos
            self.values[self.pos :] = data[:first]
            self.values[: count - first] = data[first:]
        self.pos = end % self.capacity
        self.filled = min(self.capacity, self.filled + count)

    def _ordered_unlocked(self) -> np.ndarray:
        if self.filled <= 0:
            return np.array([], dtype=np.float64)
        if self.filled < self.capacity:
            return self.values[: self.filled].copy()
        if self.pos == 0:
            return self.values.copy()
        return np.concatenate((self.values[self.pos :], self.values[: self.pos]))
