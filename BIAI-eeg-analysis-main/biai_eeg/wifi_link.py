"""Receive the glasses' BCI debug mirror over IPv4 UDP."""

from __future__ import annotations

import errno
import json
import socket
import sys
import threading
from collections.abc import Callable
from contextlib import suppress
from dataclasses import dataclass

import numpy as np

from .parser import FS
from .stream import QualityFrame, RawFrame

DEFAULT_UDP_PORT = 9000
DEFAULT_UDP_HOST = "0.0.0.0"
MAX_RAW_SAMPLES = 256
_PORT_ERROR = "UDP 端口必须是 1 到 65535 之间的整数。"


@dataclass(frozen=True)
class UdpPacket:
    kind: str
    seq: int
    frame: QualityFrame | RawFrame | None


def parse_udp_datagram(data: bytes) -> UdpPacket | None:
    """Decode a packet header, with a frame only if the payload is usable."""
    try:
        message = json.loads(data.decode("utf-8"))
    except (ValueError, RecursionError):
        return None
    if not isinstance(message, dict):
        return None
    kind, seq, tick = message.get("type"), message.get("seq"), message.get("tick")
    if kind not in ("result", "raw"):
        return None
    if type(seq) is not int or type(tick) is not int:
        return None
    # Bound device counters before using them in gap estimates or exporting them.
    if not -(1 << 63) <= seq < (1 << 64) or not -(1 << 63) <= tick < (1 << 64):
        return None

    if kind == "result":
        quality = message.get("quality")
        frame = None
        # Quality codes use the same byte range as the serial recording format.
        if type(quality) is int and 0 <= quality <= 255:
            frame = QualityFrame(tick, quality, seq)
        return UdpPacket(kind, seq, frame)

    rate = message.get("rate")
    values = message.get("samples")
    # The firmware, the live window, and recording timestamps all use 512 Hz.
    if (rate is not None and rate != FS) or not isinstance(values, list):
        return UdpPacket(kind, seq, None)
    samples = [
        int(value) for value in values[:MAX_RAW_SAMPLES]
        if type(value) in (int, float) and -32768 <= value <= 32767
    ]
    frame = RawFrame(tick, np.asarray(samples, dtype=np.int16), seq) if samples else None
    return UdpPacket(kind, seq, frame)


@dataclass(frozen=True)
class UdpStats:
    sender: tuple[str, int] | None = None
    result_packets: int = 0
    raw_packets: int = 0
    result_lost: int = 0
    raw_lost: int = 0

    @property
    def lost(self) -> int:
        return self.result_lost + self.raw_lost


class _SequenceTracker:
    def __init__(self) -> None:
        self._last: dict[str, tuple[tuple[str, int], int]] = {}
        self._counts = {"result": 0, "raw": 0}
        self._lost = {"result": 0, "raw": 0}

    def observe(self, packet: UdpPacket, sender: tuple[str, int]) -> UdpStats:
        kind, seq = packet.kind, packet.seq
        previous = self._last.get(kind)
        if previous is None or previous[0] != sender:
            self._last[kind] = (sender, seq)
        elif seq > previous[1]:
            # Duplicates and late packets must not move the high-water mark back.
            self._lost[kind] += seq - previous[1] - 1
            self._last[kind] = (sender, seq)
        self._counts[kind] += 1
        return UdpStats(
            sender=sender,
            result_packets=self._counts["result"], raw_packets=self._counts["raw"],
            result_lost=self._lost["result"], raw_lost=self._lost["raw"],
        )


def parse_udp_port(text: str) -> int:
    text = text.strip()
    if text.isdecimal():
        try:
            port = int(text)
        except ValueError:
            pass
        else:
            if 1 <= port <= 65535:
                return port
    raise ValueError(_PORT_ERROR)


def local_ipv4_addresses() -> tuple[str, ...]:
    """Best-effort IPv4 hints from the local hostname."""
    try:
        results = socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_DGRAM)
    except OSError:
        return ()
    return tuple(dict.fromkeys(
        address[0] for *_, address in results
        if address[0] != DEFAULT_UDP_HOST and not address[0].startswith("127.")
    ))


def explain_listen_error(port: int | str, exc: BaseException) -> str:
    if isinstance(exc, (ValueError, OverflowError)):
        return _PORT_ERROR
    codes = (getattr(exc, "errno", None), getattr(exc, "winerror", None))
    if errno.EADDRINUSE in codes or 10048 in codes:
        return f"UDP 端口 {port} 已被占用。请关闭正在监听的程序或更换端口。"
    if isinstance(exc, PermissionError) or any(code in codes for code in (errno.EACCES, errno.EPERM, 10013)):
        return f"没有权限监听 UDP 端口 {port}。该端口可能被占用或由系统保留，请更换端口。"
    return f"无法监听 UDP 端口 {port}。"


class WifiLink:
    """Open and stop on the owner thread. Callbacks must stay off the UI."""

    def __init__(
        self,
        on_frames: Callable[[tuple[QualityFrame | RawFrame, ...], UdpStats, int], None],
        on_error: Callable[[str], None],
    ) -> None:
        self._on_frames = on_frames
        self._on_error = on_error
        self._socket: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()

    @property
    def is_open(self) -> bool:
        return self._socket is not None

    @property
    def running(self) -> bool:
        thread = self._thread
        return thread is not None and thread.is_alive()

    def open(self, port: int = DEFAULT_UDP_PORT, *, host: str = DEFAULT_UDP_HOST) -> tuple[str, int]:
        """Bind first so errors reach the caller. Port zero is for programmatic tests."""
        if self.is_open or self.running:
            raise RuntimeError("已打开 UDP 监听端口。")
        if type(port) is not int or not 0 <= port <= 65535:
            raise ValueError(_PORT_ERROR)
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            exclusive = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
            if exclusive is not None:
                sock.setsockopt(socket.SOL_SOCKET, exclusive, 1)
            with suppress(OSError):
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
            sock.bind((host, port))
            sock.settimeout(0.1)
            endpoint = sock.getsockname()
        except (OSError, TypeError, ValueError):
            with suppress(OSError):
                sock.close()
            raise
        self._socket = sock
        return endpoint

    def start_reading(self) -> None:
        if self.running:
            return
        sock = self._socket
        if sock is None:
            raise RuntimeError("还没有打开 UDP 监听端口。")
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, args=(sock,), name="eeg-wifi", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        thread = self._thread
        if thread is threading.current_thread():
            return
        if thread is not None and thread.is_alive():
            thread.join()
        self._thread = None
        if self._socket is not None:
            with suppress(OSError):
                self._socket.close()
            self._socket = None

    def _run(self, sock: socket.socket) -> None:
        tracker = _SequenceTracker()
        try:
            while not self._stop.is_set():
                try:
                    data, sender = sock.recvfrom(65535)
                except socket.timeout:
                    continue
                except OSError as exc:
                    if not self._stop.is_set():
                        print(f"UDP 接收中断：{exc}", file=sys.stderr)
                        self._on_error("UDP 接收中断，请重新开始监听。")
                    break
                if self._stop.is_set():
                    break
                packet = parse_udp_datagram(data)
                if packet is not None:
                    frames = () if packet.frame is None else (packet.frame,)
                    self._on_frames(frames, tracker.observe(packet, sender), len(data))
        finally:
            with suppress(OSError):
                sock.close()
            self._socket = None
