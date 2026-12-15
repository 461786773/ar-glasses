"""Desktop window to view, record, and replay live EEG waveforms.

The waveform axis is the shared estimated microvolt scale. It is labeled as
an assumption, not a calibration. Samples in the session stay raw counts.
Both the 115200 8N1 serial connection and the UDP listener are receive-only.
"""

from __future__ import annotations

import sys
import threading
import tkinter as tk
import tkinter.font as tkfont
from concurrent.futures import Future, ThreadPoolExecutor
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

import numpy as np

from .demo_stream import demo_bytes
from .live import CONNECTED, DEMO, DISCONNECTED, ERROR, SERIAL, WIFI, LiveSession, LiveSnapshot
from .parser import FS
from .playback import PLAYBACK_SPEEDS, Playback, load_playback
from .quality_style import LEGEND, QualityAppearance, quality_appearance
from .recording import Recording
from .scale import estimated_uv_per_count
from .serial_link import SerialLink, explain_open_error, list_serial_ports
from .wave import COUNT_RAIL, build_wave, rail_tick_label
from .wifi_link import (
    DEFAULT_UDP_PORT,
    WifiLink,
    explain_listen_error,
    local_ipv4_addresses,
    parse_udp_port,
)

BG = "#f4f6fa"
CARD = "#ffffff"
INK = "#172a3b"
MUTED = "#6e7e8f"
LINE = "#e6ebf1"
TEAL = "#087e8b"
TEAL_DARK = "#066d78"
TEAL_SOFT = "#e9f6f5"
WAVE = "#087e8b"
RAIL = "#c62828"
DANGER = "#c62828"
DANGER_SOFT = "#fff1f0"
_PROJECT_ROOT = Path(__file__).resolve().parents[1]
_SOURCE_LABELS = {SERIAL: "串口", WIFI: "Wi-Fi"}

_FONT_CANDIDATES = (
    "Microsoft YaHei UI",
    "Microsoft YaHei",
    "PingFang SC",
    "Noto Sans CJK SC",
    "Source Han Sans SC",
    "WenQuanYi Micro Hei",
    "SimHei",
    "Droid Sans Fallback",
)


def pick_font(root: tk.Misc) -> str:
    families = {name.casefold(): name for name in tkfont.families(root)}
    for candidate in _FONT_CANDIDATES:
        found = families.get(candidate.casefold())
        if found:
            return found
    if "dejavu sans" in families:
        return families["dejavu sans"]
    return "TkDefaultFont"


def _format_time(seconds: float) -> str:
    whole = int(seconds)
    tenths = 10 * whole + round((seconds - whole) * 10)
    minutes, remainder = divmod(tenths, 600)
    secs, fraction = divmod(remainder, 10)
    return f"{minutes:02d}:{secs:02d}.{fraction}"


class ClickButton(tk.Label):
    """Colored button that keeps its fill on Windows, macOS, and Linux."""

    def __init__(
        self,
        parent: tk.Misc,
        text: str,
        command,
        *,
        bg: str,
        fg: str,
        active_bg: str,
        font,
        border: str | None = None,
    ) -> None:
        edge = border or bg
        super().__init__(
            parent,
            text=text,
            bg=bg,
            fg=fg,
            font=font,
            padx=8,
            pady=8,
            cursor="hand2",
            takefocus=1,
            anchor="center",
            highlightthickness=1,
            highlightbackground=edge,
            highlightcolor=TEAL,
        )
        self._command = command
        self._bg = bg
        self._fg = fg
        self._active = active_bg
        self._border = edge
        self._enabled = True
        self.bind("<Button-1>", self._activate)
        self.bind("<Return>", self._activate)
        self.bind("<space>", self._activate)
        self.bind("<Enter>", self._enter)
        self.bind("<Leave>", self._leave)

    def _activate(self, _event=None):
        if self._enabled and self._command is not None:
            self._command()

    def _enter(self, _event=None):
        if self._enabled:
            self.configure(bg=self._active, highlightbackground=self._active)

    def _leave(self, _event=None):
        if self._enabled:
            self.configure(bg=self._bg, highlightbackground=self._border)

    def set_enabled(self, enabled: bool) -> None:
        self._enabled = enabled
        if enabled:
            self.configure(bg=self._bg, fg=self._fg, cursor="hand2", highlightbackground=self._border)
        else:
            self.configure(bg="#edf1f5", fg="#9aaab8", cursor="arrow", highlightbackground="#edf1f5")


class LiveWindow:
    def __init__(
        self,
        root: tk.Tk,
        session: LiveSession | None = None,
        demo: bool = False,
        *,
        data_dir: Path | str | None = None,
    ) -> None:
        self.root = root
        self.data_dir = _PROJECT_ROOT / "data" if data_dir is None else Path(data_dir)
        self._playback: Playback | None = None
        self.session = session or LiveSession()
        self.link = SerialLink(self.session.feed, self.session.fail)
        self.wifi_link = WifiLink(self.session.feed_frames, self.session.fail)
        self._source = SERIAL
        self._opening = False
        self._demo = False
        self._alive = False
        self._after: str | None = None
        self._demo_stop: threading.Event | None = None
        self._demo_thread: threading.Thread | None = None
        self._export_pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="eeg-export")
        self._saving: tuple[Recording, Future[bool]] | None = None
        self._closing = False
        self._ports = []
        self.family = pick_font(root)
        self.font = (self.family, 11)
        self.small_font = (self.family, 9)
        self.title_font = (self.family, 22)
        self.section_font = (self.family, 13, "bold")
        self.quality_font = (self.family, 40, "bold")
        self.caption_font = (self.family, 16, "bold")
        self.metric_font = (self.family, 20, "bold")
        self.brand_font = (self.family, 18, "bold")
        self._build()
        if demo:
            self._start_demo()
        else:
            self.refresh()

    def start_polling(self) -> None:
        if self._alive or self._closing:
            return
        self._alive = True
        self._schedule()

    def close(self) -> None:
        if self._closing:
            return
        self._closing = True
        self._alive = False
        self._playback = None
        if self._after is not None:
            try:
                self.root.after_cancel(self._after)
            except tk.TclError:
                pass
            self._after = None
        self._stop_capture()
        if self._saving is None:
            self._destroy()
        else:
            self._apply_buttons(self.session.snapshot())

    def _destroy(self) -> None:
        self._export_pool.shutdown(wait=False)
        try:
            self.root.destroy()
        except tk.TclError:
            pass

    def refresh(self) -> None:
        snap = self.session.snapshot()
        if self._playback is None:
            self._apply_status(snap)
            self._apply_quality(snap.appearance)
            self._apply_metrics(snap)
            self._apply_wave(
                snap.samples, snap.capacity, n_clip=snap.n_clip,
                latest_flat=snap.latest_flat and snap.n_raw > 0,
            )
        else:
            self._apply_playback(self._playback)
        self._apply_buttons(snap)
        if snap.recording_samples is not None and (
            snap.recording_error or snap.state not in (CONNECTED, DEMO)
        ):
            self._finish_recording()
        else:
            self._apply_recording(snap)

    def _schedule(self) -> None:
        self._after = None
        if not self._alive:
            return
        try:
            self.refresh()
        except tk.TclError:
            return
        if self._alive:
            self._after = self.root.after(50, self._schedule)

    def _build(self) -> None:
        root = self.root
        root.title("BIAI 脑电")
        root.configure(bg=BG)
        root.geometry("1100x720")
        root.minsize(960, 640)
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.option_add("*Font", self.font)

        top = tk.Frame(root, bg=CARD, height=64)
        top.grid(row=0, column=0, sticky="ew")
        top.grid_propagate(False)
        tk.Label(top, text="BIAI", bg=CARD, fg=INK, font=self.brand_font).pack(side="left", padx=(22, 0))
        tk.Label(top, text="/", bg=CARD, fg="#c0cbd5", font=self.brand_font).pack(side="left", padx=8)
        self.mode_label = tk.Label(top, text="实时波形", bg=CARD, fg=MUTED, font=self.font)
        self.mode_label.pack(side="left")
        self.badge = tk.Frame(top, bg=CARD, highlightbackground=LINE, highlightthickness=1)
        self.badge.pack(side="right", padx=22, pady=16)
        self.dot = tk.Canvas(self.badge, width=14, height=14, bg=CARD, highlightthickness=0)
        self.dot.pack(side="left", padx=(10, 0))
        self.badge_text = tk.Label(self.badge, text="未连接", bg=CARD, fg=MUTED, font=self.small_font)
        self.badge_text.pack(side="left", padx=(4, 10), pady=4)
        tk.Frame(root, bg=LINE, height=1).grid(row=1, column=0, sticky="ew")

        body = tk.Frame(root, bg=BG)
        body.grid(row=2, column=0, sticky="nsew")
        root.grid_columnconfigure(0, weight=1)
        root.grid_rowconfigure(2, weight=1)
        body.grid_columnconfigure(0, minsize=280, weight=0)
        body.grid_columnconfigure(1, weight=1)
        body.grid_rowconfigure(1, weight=1)

        heading = tk.Frame(body, bg=BG)
        heading.grid(row=0, column=0, columnspan=2, sticky="ew", padx=22, pady=(18, 0))
        controls = tk.Frame(heading, bg=BG)
        controls.pack(side="right")
        self.record_btn = ClickButton(
            controls, "开始录制", self._toggle_recording,
            bg=TEAL, fg="white", active_bg=TEAL_DARK, font=self.font,
        )
        self.record_btn.configure(width=14)
        self.record_btn.pack(side="right")
        self.playback_btn = ClickButton(
            controls, "回放 ▾", self._show_playback_menu,
            bg=CARD, fg=INK, active_bg="#f1f6f9", font=self.font, border=LINE,
        )
        self.playback_btn.configure(width=8)
        self.playback_btn.pack(side="right", padx=(0, 8))
        self.playback_menu = tk.Menu(root, tearoff=False)
        self.playback_menu.add_command(label="打开录制文件夹…", command=lambda: self._open_playback(folder=True))
        self.playback_menu.add_command(label="打开 CSV 文件…", command=lambda: self._open_playback(folder=False))
        self.record_status = tk.Label(
            controls, text=f"{self.data_dir.name}/ · CSV + PNG", bg=BG, fg=MUTED, font=self.small_font,
            justify="right", wraplength=290,
        )
        self.record_status.pack(side="right", padx=(0, 10))
        introduction = tk.Frame(heading, bg=BG)
        introduction.pack(side="left")
        tk.Label(introduction, text="脑电采集", bg=BG, fg=INK, font=self.title_font).pack(anchor="w")
        tk.Label(
            introduction,
            text="查看实时信号，或回放已保存的录制。",
            bg=BG,
            fg=MUTED,
            font=self.font,
        ).pack(anchor="w", pady=(4, 0))

        self._build_connection_controls(body)

        right = tk.Frame(body, bg=BG)
        right.grid(row=1, column=1, sticky="nsew", padx=(10, 22), pady=16)
        right.grid_columnconfigure(0, weight=1)
        right.grid_rowconfigure(2, weight=1)

        self.quality_card = tk.Frame(right, bg="#f4f7f8", highlightbackground=LINE, highlightthickness=1)
        self.quality_card.grid(row=0, column=0, sticky="ew")
        self.quality_card.grid_columnconfigure(1, weight=1)
        self.quality_value = tk.Label(
            self.quality_card, text="—", bg="#f4f7f8", fg=MUTED, font=self.quality_font,
        )
        self.quality_value.grid(row=0, column=0, rowspan=2, sticky="w", padx=(18, 10), pady=12)
        self.quality_caption = tk.Label(
            self.quality_card, text="等待质量", bg="#f4f7f8", fg=MUTED, font=self.caption_font,
        )
        self.quality_caption.grid(row=0, column=1, sticky="sw", pady=(16, 0))
        self.quality_legend = tk.Label(
            self.quality_card, text=LEGEND, bg="#f4f7f8", fg=MUTED, font=self.small_font,
            wraplength=560, justify="left",
        )
        self.quality_legend.grid(row=1, column=1, sticky="nw", pady=(2, 14), padx=(0, 16))

        self.metrics = tk.Frame(right, bg=BG)
        self.metrics.grid(row=1, column=0, sticky="ew", pady=(12, 0))
        for column in range(3):
            self.metrics.grid_columnconfigure(column, weight=1)
        _, self.metric_quality = self._metric(self.metrics, "质量包", 0)
        _, self.metric_raw = self._metric(self.metrics, "波形包", 1)
        self.metric_check_title, self.metric_check = self._metric(self.metrics, "CRC 未通过", 2)
        self._build_playback_controls(right)

        wave_card = tk.Frame(right, bg=CARD, highlightbackground=LINE, highlightthickness=1)
        wave_card.grid(row=2, column=0, sticky="nsew", pady=(12, 0))
        wave_card.grid_columnconfigure(0, weight=1)
        wave_card.grid_rowconfigure(1, weight=1)
        header = tk.Frame(wave_card, bg=CARD)
        header.grid(row=0, column=0, sticky="ew", padx=16, pady=(12, 0))
        self.wave_title = tk.Label(
            header, text="估算微伏（假设，未标定）", bg=CARD, fg=INK, font=self.section_font,
        )
        self.wave_title.pack(side="left")
        self.wave_scale = tk.Label(
            header,
            text=f"大约 {estimated_uv_per_count():.2f} 微伏/点，估算",
            bg=CARD,
            fg=MUTED,
            font=self.small_font,
        )
        self.wave_scale.pack(side="left", padx=(12, 0))
        self.wave_note = tk.Label(header, text="", bg=CARD, fg=MUTED, font=self.small_font)
        self.wave_note.pack(side="left", padx=(12, 0))
        tk.Label(header, text="最近 4 秒", bg=CARD, fg=MUTED, font=self.small_font).pack(side="right")
        self.canvas = tk.Canvas(
            wave_card, bg=CARD, height=360, width=760, highlightthickness=0,
        )
        self.canvas.grid(row=1, column=0, sticky="nsew", padx=8, pady=(0, 8))

    def _build_connection_controls(self, parent: tk.Frame) -> None:
        left = tk.Frame(parent, bg=CARD, highlightbackground=LINE, highlightthickness=1)
        left.grid(row=1, column=0, sticky="nsew", padx=(22, 10), pady=16)
        left.grid_columnconfigure(0, weight=1)
        tk.Label(left, text="采集方式", bg=CARD, fg=INK, font=self.section_font).grid(
            row=0, column=0, sticky="w", padx=16, pady=(16, 8),
        )
        self.source_combo = ttk.Combobox(
            left, values=tuple(_SOURCE_LABELS.values()), font=self.font, state="readonly",
        )
        self.source_combo.grid(row=1, column=0, sticky="ew", padx=16)
        self.source_combo.bind("<<ComboboxSelected>>", self._change_source)

        serial_controls = self.serial_controls = tk.Frame(left, bg=CARD)
        tk.Label(serial_controls, text="串口 · 115200 · 8N1", bg=CARD, fg=MUTED, font=self.small_font).pack(anchor="w")
        self.port_var = tk.StringVar(self.root)
        self.combo = ttk.Combobox(serial_controls, textvariable=self.port_var, font=self.font)
        self.combo.pack(fill="x", pady=(4, 0))
        self.combo.bind("<<ComboboxSelected>>", lambda _event: self._show_port_description())
        self.combo.configure(postcommand=self._reload_ports)
        self.desc = tk.Label(
            serial_controls, bg=CARD, fg=MUTED, font=self.small_font, wraplength=230, justify="left",
        )
        self.desc.pack(anchor="w", pady=(6, 0))
        self.refresh_btn = ClickButton(
            serial_controls, "刷新端口", self._reload_ports,
            bg=CARD, fg=INK, active_bg="#f1f6f9", font=self.font, border=LINE,
        )
        self.refresh_btn.pack(fill="x", pady=(8, 0))
        self.serial_controls.grid(row=2, column=0, sticky="ew", padx=16, pady=(14, 0))

        wifi_controls = self.wifi_controls = tk.Frame(left, bg=CARD)
        tk.Label(wifi_controls, text="UDP 端口", bg=CARD, fg=MUTED, font=self.small_font).pack(anchor="w")
        self.udp_port_var = tk.StringVar(self.root, value=str(DEFAULT_UDP_PORT))
        self.udp_port_entry = ttk.Entry(wifi_controls, textvariable=self.udp_port_var, font=self.font)
        self.udp_port_entry.pack(fill="x", pady=(4, 0))
        self.ip_hint = tk.Label(
            wifi_controls, bg=CARD, fg=MUTED, font=self.small_font, wraplength=230, justify="left",
        )
        self.ip_hint.pack(anchor="w", pady=(6, 0))
        self.wifi_controls.grid(row=2, column=0, sticky="ew", padx=16, pady=(14, 0))

        actions = tk.Frame(left, bg=CARD)
        actions.grid(row=3, column=0, sticky="ew", padx=16, pady=(16, 0))
        actions.grid_columnconfigure(0, weight=1)
        actions.grid_columnconfigure(1, weight=1)
        self.connect_btn = ClickButton(
            actions, "连接", self._connect,
            bg=TEAL, fg="white", active_bg=TEAL_DARK, font=(self.family, 12, "bold"),
        )
        self.connect_btn.grid(row=0, column=0, sticky="nsew", padx=(0, 6))
        self.disconnect_btn = ClickButton(
            actions, "断开", self._disconnect,
            bg=CARD, fg=MUTED, active_bg="#f1f4f7", font=self.font, border=LINE,
        )
        self.disconnect_btn.grid(row=0, column=1, sticky="nsew")
        self.demo_btn = ClickButton(
            left, "演示", self._toggle_demo,
            bg=CARD, fg=INK, active_bg="#f1f6f9", font=self.small_font, border=LINE,
        )
        self.demo_btn.grid(row=4, column=0, sticky="ew", padx=16, pady=(8, 0))
        self.hint = tk.Label(
            left, text="", bg=CARD, fg=MUTED, font=self.small_font,
            wraplength=230, justify="left",
        )
        self.hint.grid(row=5, column=0, sticky="w", padx=16, pady=(12, 16))
        self._show_source_controls()

    def _build_playback_controls(self, parent: tk.Frame) -> None:
        card = tk.Frame(parent, bg=CARD, highlightbackground=LINE, highlightthickness=1)
        card.grid(row=1, column=0, sticky="ew", pady=(12, 0))
        card.grid_columnconfigure(0, weight=1)
        self.playback_controls = card
        card.grid_remove()

        controls = tk.Frame(card, bg=CARD)
        controls.grid(row=0, column=0, sticky="ew", padx=10, pady=(8, 0))
        self.play_btn = ClickButton(
            controls, "播放", self._toggle_playback,
            bg=TEAL, fg="white", active_bg=TEAL_DARK, font=self.small_font,
        )
        self.play_btn.configure(width=6)
        self.play_btn.pack(side="left")
        self.replay_btn = ClickButton(
            controls, "从头播放", self._restart_playback,
            bg=CARD, fg=INK, active_bg="#f1f6f9", font=self.small_font, border=LINE,
        )
        self.replay_btn.pack(side="left", padx=6)
        self.exit_playback_btn = ClickButton(
            controls, "退出回放", self._exit_playback,
            bg=CARD, fg=INK, active_bg="#f1f6f9", font=self.small_font, border=LINE,
        )
        self.exit_playback_btn.pack(side="right")

        progress = tk.Frame(card, bg=CARD)
        progress.grid(row=1, column=0, sticky="ew", padx=10, pady=(6, 8))
        self.speed_combo = ttk.Combobox(
            progress, values=[f"{speed:g}x" for speed in PLAYBACK_SPEEDS],
            state="readonly", width=5, font=self.small_font,
        )
        self.speed_combo.set("1x")
        self.speed_combo.pack(side="right")
        self.speed_combo.bind("<<ComboboxSelected>>", self._change_playback_speed)
        tk.Label(progress, text="倍速", bg=CARD, fg=MUTED, font=self.small_font).pack(side="right", padx=(12, 4))
        self.playback_time = tk.Label(progress, bg=CARD, fg=MUTED, font=self.small_font)
        self.playback_time.pack(side="right", padx=(8, 0))
        self.playback_progress = tk.DoubleVar(self.root)
        self.playback_scale = ttk.Scale(
            progress, from_=0.0, orient="horizontal", variable=self.playback_progress,
            command=self._seek_playback,
        )
        self.playback_scale.pack(side="left", fill="x", expand=True)

    def _metric(self, parent: tk.Frame, title: str, column: int) -> tuple[tk.Label, tk.Label]:
        frame = tk.Frame(parent, bg=CARD, highlightbackground=LINE, highlightthickness=1)
        pad = (0 if column == 0 else 8, 0)
        frame.grid(row=0, column=column, sticky="ew", padx=pad)
        label = tk.Label(frame, text=title, bg=CARD, fg=MUTED, font=self.small_font)
        label.pack(anchor="w", padx=12, pady=(8, 0))
        value = tk.Label(frame, text="0", bg=CARD, fg=INK, font=self.metric_font)
        value.pack(anchor="w", padx=12, pady=(0, 8))
        return label, value

    def _show_source_controls(self) -> None:
        self.source_combo.set(_SOURCE_LABELS[self._source])
        if self._source == WIFI:
            self.serial_controls.grid_remove()
            self.wifi_controls.grid()
            addresses = local_ipv4_addresses()
            hint = " / ".join(addresses[:3]) or "请查看网络设置"
            self.ip_hint.configure(text=f"本机 IPv4\n{hint}")
            self.connect_btn.configure(text="开始监听")
        else:
            self.wifi_controls.grid_remove()
            self.serial_controls.grid()
            self._reload_ports()
            self.connect_btn.configure(text="连接")

    def _change_source(self, _event=None) -> None:
        label = self.source_combo.get()
        if not self._capture_available() or self._connection_active(self.session.snapshot()):
            self.source_combo.set(_SOURCE_LABELS[self._source])
            return
        if label not in _SOURCE_LABELS.values():
            self.source_combo.set(_SOURCE_LABELS[self._source])
            return
        if label == _SOURCE_LABELS[self._source]:
            return
        self._finish_recording()
        self._source = WIFI if label == _SOURCE_LABELS[WIFI] else SERIAL
        self.session.begin(source=self._source)
        self._show_source_controls()
        self.refresh()

    def _capture_available(self) -> bool:
        return not (self._closing or self._opening or self._demo or self._playback is not None)

    def _connection_active(self, snap: LiveSnapshot) -> bool:
        return snap.connected or any(link.is_open or link.running for link in (self.link, self.wifi_link))

    def _reload_ports(self) -> None:
        try:
            self._ports = list_serial_ports()
        except Exception as exc:
            self._ports = []
            print(exc, file=sys.stderr)
        devices = [port.device for port in self._ports]
        self.combo["values"] = devices
        if self._demo:
            self.port_var.set("")
            self.desc.configure(text="演示不使用串口")
            return
        current = self.port_var.get().strip()
        if not current and devices:
            self.port_var.set(devices[0])
        self._show_port_description()

    def _show_port_description(self) -> None:
        current = self.port_var.get().strip()
        description = ""
        for port in self._ports:
            if port.device == current:
                description = port.description
                break
        if description and description.casefold() not in {current.casefold(), "n/a"}:
            self.desc.configure(text=description)
        elif current:
            self.desc.configure(text="")
        else:
            self.desc.configure(text="尚未选择端口")

    def _connect(self) -> None:
        if not self._capture_available() or self._connection_active(self.session.snapshot()):
            return
        use_wifi = self._source == WIFI
        port = (self.udp_port_var.get() if use_wifi else self.port_var.get()).strip()
        if not use_wifi and not port:
            self.session.fail("请先选择串口。")
            self.refresh()
            return
        self._opening = True
        try:
            self._finish_recording()
            if use_wifi:
                endpoint = self.wifi_link.open(parse_udp_port(port))
                self.session.begin(source=WIFI, listen_endpoint=endpoint)
                self.wifi_link.start_reading()
            else:
                self.link.open(port)
                self.session.begin(port)
                self.link.start_reading()
        except Exception as exc:
            if use_wifi:
                self.wifi_link.stop()
                message = explain_listen_error(port, exc)
            else:
                self.link.stop()
                message = explain_open_error(port, exc)
                print(message, file=sys.stderr)
            self.session.fail(message)
        else:
            self.session.mark_connected()
        finally:
            self._opening = False
        self.refresh()

    def _disconnect(self) -> None:
        if not self._capture_available():
            return
        self._stop_capture()
        self.refresh()

    def _stop_capture(self) -> None:
        self._stop_demo()
        self.link.stop()
        self.wifi_link.stop()
        if self.session.snapshot().state in (CONNECTED, DEMO):
            self.session.mark_disconnected()
        self._finish_recording()

    def _toggle_recording(self) -> None:
        if self._closing or self._saving is not None or self._playback is not None:
            return
        snap = self.session.snapshot()
        if snap.recording_samples is not None:
            self._finish_recording()
            return
        if snap.state not in (CONNECTED, DEMO):
            return
        try:
            self.session.start_recording(self.data_dir)
        except (OSError, RuntimeError) as exc:
            messagebox.showerror("无法开始录制", f"无法写入录制目录。\n{self.data_dir}\n\n{exc}", parent=self.root)
        self.refresh()

    def _finish_recording(self) -> None:
        recording = self.session.stop_recording()
        if recording is None:
            return
        self._saving = (recording, self._export_pool.submit(recording.finish))
        self.record_status.configure(text="正在保存 CSV 和波形图…", fg=MUTED)
        self._apply_recording(self.session.snapshot())
        self.root.after(50, self._check_export)

    def _check_export(self) -> None:
        if self._saving is None:
            return
        recording, future = self._saving
        if not future.done():
            self.root.after(50, self._check_export)
            return
        try:
            saved = future.result()
        except Exception as exc:
            self.record_status.configure(text="保存未完成", fg=DANGER)
            messagebox.showerror(
                "保存未完成", f"录制目录\n{recording.directory}\n\n{exc}", parent=self.root,
            )
        else:
            folder = f"{recording.directory.parent.name}/{recording.directory.name}"
            text = f"已保存 · {folder}" if saved else "未收到波形样本"
            self.record_status.configure(text=text, fg=TEAL if saved else MUTED)
        self._saving = None
        if self._closing:
            self._destroy()
        else:
            self._apply_recording(self.session.snapshot())

    def _apply_recording(self, snap: LiveSnapshot) -> None:
        if self._saving is not None:
            text, enabled = "正在保存…", False
        elif snap.recording_samples is not None:
            text, enabled = "停止并保存", True
            count = snap.recording_samples
            self.record_status.configure(text=f"录制中 · {count / FS:.1f} 秒 · {count:,} 点", fg=TEAL)
        else:
            text, enabled = "开始录制", snap.state in (CONNECTED, DEMO)
        self.record_btn.configure(text=text)
        self.record_btn.set_enabled(enabled and not self._closing and self._playback is None)

    def _show_playback_menu(self) -> None:
        if self._closing:
            return
        try:
            self.playback_menu.tk_popup(
                self.playback_btn.winfo_rootx(),
                self.playback_btn.winfo_rooty() + self.playback_btn.winfo_height(),
            )
        finally:
            self.playback_menu.grab_release()

    def _open_playback(self, *, folder: bool) -> None:
        if self._closing or self._opening:
            return
        start = self.data_dir if self.data_dir.is_dir() else _PROJECT_ROOT
        if folder:
            selected = filedialog.askdirectory(
                parent=self.root, initialdir=start, title="打开录制文件夹", mustexist=True,
            )
        else:
            selected = filedialog.askopenfilename(
                parent=self.root, initialdir=start, title="打开录制 CSV",
                filetypes=[("CSV 文件", "*.csv"), ("所有文件", "*")],
            )
        if not selected or self._closing or self._opening:
            return
        source = Path(selected)
        csv_path = source / "samples.csv" if folder else source
        try:
            active_csv = self.session.recording_path
            if active_csv is not None and csv_path.resolve() == active_csv.resolve():
                raise ValueError("这段数据仍在录制，请先停止并保存，再打开回放。")
            data = load_playback(source)
        except (OSError, ValueError) as exc:
            messagebox.showerror("无法回放", str(exc), parent=self.root)
            return
        if self._playback is None:
            self._stop_capture()
            self.session.begin(source=self._source)
            self.metrics.grid_remove()
            self.playback_controls.grid()
            self.mode_label.configure(text="录制回放")
        self._playback = Playback(data, capacity=self.session.capacity)
        self.playback_scale.configure(to=data.duration)
        self.speed_combo.set("1x")
        self._playback.play()
        self.refresh()

    def _toggle_playback(self) -> None:
        playback = self._playback
        if playback is None:
            return
        if playback.playing:
            playback.pause()
        else:
            playback.play()
        self.refresh()

    def _restart_playback(self) -> None:
        if self._playback is not None:
            self._playback.seek(0.0)
            self._playback.play()
            self.refresh()

    def _change_playback_speed(self, _event=None) -> None:
        if self._playback is not None:
            self._playback.set_speed(float(self.speed_combo.get().removesuffix("x")))
            self.refresh()

    def _seek_playback(self, position: str) -> None:
        if self._playback is not None:
            self._playback.seek(float(position))
            self.refresh()

    def _exit_playback(self) -> None:
        if self._playback is None:
            return
        self._playback = None
        self.playback_controls.grid_remove()
        self.metrics.grid()
        self.mode_label.configure(text="实时波形")
        if self._demo:
            self._start_demo()
        else:
            self.refresh()

    def _apply_playback(self, playback: Playback) -> None:
        snap = playback.snapshot()
        if snap.playing:
            status = "正在回放"
        elif snap.position >= playback.duration:
            status = "回放已结束"
        else:
            status = "回放已暂停"
        path = playback.data.path
        name = path.parent.name if path.name.casefold() == "samples.csv" else path.name
        next_mode = "继续演示" if self._demo else "开始采集"
        self._show_status(status, TEAL, "#1d6d78", TEAL_SOFT, f"{name}\n退出回放后可{next_mode}。")
        self._apply_quality(quality_appearance(snap.quality))
        self._apply_wave(snap.samples, playback.capacity, n_clip=snap.n_clip, sample_ages=snap.sample_ages)
        self.play_btn.configure(text="暂停" if snap.playing else "播放")
        self.playback_progress.set(snap.position)
        self.playback_time.configure(text=f"{_format_time(snap.position)} / {_format_time(playback.duration)}")

    def _toggle_demo(self) -> None:
        if self._closing or self._opening or self._playback is not None:
            return
        if not self._demo:
            self._start_demo()
            return
        self._stop_capture()
        self._demo = False
        self.session.begin(source=self._source)
        self._show_source_controls()
        self.refresh()

    def _start_demo(self) -> None:
        if self._closing or self._opening or self._playback is not None or self._demo_thread is not None:
            return
        self._stop_capture()
        self.session.begin(source=DEMO)
        self.session.mark_demo()
        self._demo = True
        self.port_var.set("")
        self.desc.configure(text="演示不使用串口")
        self.session.feed(demo_bytes(0))
        self._demo_stop = threading.Event()
        self._demo_thread = threading.Thread(target=self._demo_loop, name="eeg-demo", daemon=True)
        self._demo_thread.start()
        self.refresh()

    def _demo_loop(self) -> None:
        step = 1
        stop = self._demo_stop
        while stop is not None and not stop.is_set():
            if stop.wait(0.5):
                break
            self.session.feed(demo_bytes(step))
            step += 1

    def _stop_demo(self) -> None:
        if self._demo_stop is not None:
            self._demo_stop.set()
        thread = self._demo_thread
        if thread is not None and thread.is_alive() and thread is not threading.current_thread():
            thread.join()
        self._demo_thread = None
        self._demo_stop = None

    def _apply_status(self, snap: LiveSnapshot) -> None:
        if snap.state == DEMO:
            text, dot, fill, badge_bg = "演示数据", TEAL, MUTED, TEAL_SOFT
            hint = "正在播放合成数据，没有连接眼镜。"
        elif snap.state == CONNECTED and snap.source == WIFI:
            endpoint = snap.listen_endpoint
            text = f"监听中 · UDP {endpoint[1]}" if endpoint else "正在监听 UDP"
            dot, fill, badge_bg = TEAL, "#1d6d78", TEAL_SOFT
            sender = snap.udp_stats.sender if snap.udp_stats is not None else None
            hint = f"已收到数据 · 发送端 {sender[0]}" if sender else "UDP 已就绪，等待数据。"
        elif snap.state == CONNECTED:
            port = snap.port or "串口"
            shown = port if len(port) <= 28 else "…" + port[-24:]
            text, dot, fill, badge_bg = f"已连接 · {shown}", TEAL, "#1d6d78", TEAL_SOFT
            hint = "已打开串口，等待数据。" if snap.bytes_in == 0 else "正在接收。"
        elif snap.state == ERROR:
            text, dot, fill, badge_bg = "连接失败", DANGER, DANGER, DANGER_SOFT
            hint = snap.error or "无法开始采集。"
        elif snap.state == DISCONNECTED:
            text, dot, fill, badge_bg = "已断开", "#9aa8b5", MUTED, CARD
            hint = "已断开。"
        else:
            text, dot, fill, badge_bg = "未连接", "#9aa8b5", MUTED, CARD
            if self._source == WIFI:
                hint = "设置 UDP 端口后点「开始监听」。"
            elif self.port_var.get().strip() or self._ports:
                hint = "选中串口后点连接。"
            else:
                hint = "没有发现串口。接上眼镜后点刷新。"
        self._show_status(text, dot, fill, badge_bg, hint, error=snap.state == ERROR)

    def _show_status(self, text: str, dot: str, fill: str, badge_bg: str, hint: str, *, error: bool = False) -> None:
        self.badge.configure(bg=badge_bg)
        self.dot.configure(bg=badge_bg)
        self.badge_text.configure(text=text, bg=badge_bg, fg=fill)
        self.dot.delete("all")
        self.dot.create_oval(3, 3, 11, 11, fill=dot, outline=dot)
        self.hint.configure(text=hint, fg=DANGER if error else MUTED)

    def _apply_quality(self, look: QualityAppearance) -> None:
        number = "--" if look.quality is None else str(look.quality)
        border = LINE if look.quality is None else look.color
        self.quality_card.configure(bg=look.background, highlightbackground=border)
        self.quality_value.configure(text=number, fg=look.color, bg=look.background)
        self.quality_caption.configure(text=look.label, fg=look.color, bg=look.background)
        self.quality_legend.configure(bg=look.background)

    def _apply_metrics(self, snap: LiveSnapshot) -> None:
        self.metric_quality.configure(text=str(snap.n_quality))
        self.metric_raw.configure(text=str(snap.n_raw))
        if snap.udp_stats is None:
            title, count = "CRC 未通过", snap.n_crc_fail
        else:
            title, count = "UDP 序号缺口（估算）", snap.udp_stats.lost
        self.metric_check_title.configure(text=title)
        self.metric_check.configure(text=str(count), fg=DANGER if count else INK)

    def _apply_wave(
        self,
        samples: np.ndarray,
        capacity: int,
        *,
        n_clip: int,
        latest_flat: bool = False,
        sample_ages: np.ndarray | None = None,
    ) -> None:
        notes: list[str] = []
        if latest_flat:
            notes.append("最近一包近乎平坦")
        if n_clip:
            notes.append(f"削顶 {n_clip} 点")
        note_color = DANGER if n_clip else MUTED
        self.wave_note.configure(text=" · ".join(notes), fg=note_color)
        width, height = self._canvas_size()
        geom = build_wave(samples, capacity, width, height, FS, sample_ages=sample_ages)
        canvas = self.canvas
        canvas.delete("dyn")
        x0 = geom.plot_left
        x1 = geom.plot_left + geom.plot_width
        y_base = geom.plot_top + geom.plot_height
        canvas.create_line(x0, geom.zero_y, x1, geom.zero_y, fill="#e1e7ed", tags=("dyn", "axis"))
        canvas.create_line(
            x0, geom.rail_pos_y, x1, geom.rail_pos_y,
            fill=RAIL, dash=(5, 3), tags=("dyn", "rail"),
        )
        canvas.create_line(
            x0, geom.rail_neg_y, x1, geom.rail_neg_y,
            fill=RAIL, dash=(5, 3), tags=("dyn", "rail"),
        )
        canvas.create_text(
            x0 - 8, geom.rail_pos_y, text=rail_tick_label(COUNT_RAIL),
            anchor="e", fill=RAIL, font=self.small_font, tags="dyn",
        )
        canvas.create_text(
            x0 - 8, geom.rail_neg_y, text=rail_tick_label(-COUNT_RAIL),
            anchor="e", fill=RAIL, font=self.small_font, tags="dyn",
        )
        canvas.create_text(x0 - 8, geom.zero_y, text="0", anchor="e", fill=MUTED, font=self.small_font, tags="dyn")
        for x, label in geom.ticks:
            canvas.create_text(x, y_base + 4, text=label, anchor="n", fill=MUTED, font=self.small_font, tags="dyn")
        if geom.xs.size >= 2:
            coords: list[float] = []
            for x, y in zip(geom.xs.tolist(), geom.ys.tolist()):
                coords.append(float(x))
                coords.append(float(y))
            canvas.create_line(*coords, fill=WAVE, width=1.6, tags=("dyn", "wave"))
        elif geom.xs.size == 1:
            x = float(geom.xs[0])
            y = float(geom.ys[0])
            canvas.create_oval(x - 2, y - 2, x + 2, y + 2, fill=WAVE, outline=WAVE, tags=("dyn", "wave"))
        else:
            canvas.create_text(
                x0 + geom.plot_width / 2,
                geom.plot_top + geom.plot_height / 2,
                text="当前位置附近没有波形样本" if sample_ages is not None else "连接后显示估算波形",
                fill=MUTED,
                font=self.font,
                tags="dyn",
            )

    def _apply_buttons(self, snap: LiveSnapshot) -> None:
        self.playback_btn.set_enabled(not self._closing)
        available = self._capture_available()
        active = self._connection_active(snap)
        ready = available and not active
        self.source_combo.configure(state="readonly" if ready else "disabled")
        self.combo.configure(state="normal" if ready and self._source == SERIAL else "disabled")
        self.udp_port_entry.configure(state="normal" if ready and self._source == WIFI else "disabled")
        self.refresh_btn.set_enabled(ready and self._source == SERIAL)
        self.connect_btn.set_enabled(ready)
        self.disconnect_btn.set_enabled(available and active)
        self.demo_btn.configure(text="退出演示" if self._demo else "演示")
        self.demo_btn.set_enabled(not (self._closing or self._opening or self._playback is not None))

    def _canvas_size(self) -> tuple[int, int]:
        width = self.canvas.winfo_width()
        height = self.canvas.winfo_height()
        if width < 20:
            width = int(self.canvas["width"])
        if height < 20:
            height = int(self.canvas["height"])
        return width, height


def run_gui(demo: bool = False) -> int:
    root = tk.Tk()
    window = LiveWindow(root, demo=demo)
    window.start_polling()
    root.mainloop()
    return 0
