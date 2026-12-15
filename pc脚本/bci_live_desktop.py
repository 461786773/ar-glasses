#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
G520 脑电实时频谱（桌面版，PyQtGraph）

接收眼镜通过 UDP 推送的脑电数据，实时分解 α / β / γ 三条波形并绘图。

## 一键启停

点「开始接收」时自动完成四件事：

  1. 检测本机与眼镜同网段的局域网 IPv4
  2. 绑定 UDP 端口（默认 9000）
  3. 通过 ADB 把 ip:port 下发给眼镜的 `PcDebugTargetReceiver`
  4. 开启眼镜端镜像开关

点「停止接收」时反向执行：先关眼镜镜像开关，再释放端口。
配置在眼镜端**持久化**，所以停止后必须显式 disable，否则眼镜会一直空发。

## 为什么用 ADB 广播而不是改 `eeg_start`

眼镜端提供专门的控制组件 `com.goolton.eegservice/.control.PcDebugTargetReceiver`，
通过 `CONFIGURE_PC_DEBUG_TARGET` 广播配置目标地址并开关镜像，
不依赖手机 App 的 EEG 会话，也不需要手机在场。详见
`PC端BCI-UDP调试接收使用说明.md`。

## 依赖

PySide6 + pyqtgraph + numpy；ADB 需在 PATH 或 SDK 路径下。

## 启动

    python3 bci_live_desktop.py
    python3 bci_live_desktop.py -p 9000 -W 8
    python3 bci_live_desktop.py --ip 192.168.14.247   # 手动指定本机 IP
    python3 bci_live_desktop.py --no-adb              # 不自动配置眼镜（只接收）

## 频段与换算

    0.1–45 Hz  临床标准脑电带宽，天然避开工频 50 Hz
    α 8–13     β 13–30     γ 31–45

    μV = ADC 刻度 × 0.2197265625
    （1.8V 总跨度 ÷ 前置增益 2000 ÷ 4096 格）
"""

import argparse
import csv
import json
import os
import re
import socket
import subprocess
import sys
import threading
import time

import numpy as np
import pyqtgraph as pg
from PySide6.QtCore import Qt, QTimer
from PySide6.QtGui import QFont
from PySide6.QtWidgets import (
    QApplication, QLabel, QMainWindow, QVBoxLayout, QWidget, QHBoxLayout,
    QPushButton, QCheckBox, QLineEdit, QMessageBox
)

# ---------------- 常量 ----------------
FS_DEFAULT = 512
UV_PER_COUNT = 0.2197265625
CLIP_LEVEL = 2040

BANDS = [
    ("full", "0.1–45 Hz 全带", 0.1, 45.0, (94, 53, 177)),
    ("alpha", "α 波  8–13 Hz", 8.0, 13.0, (0, 137, 123)),
    ("beta", "β 波  13–30 Hz", 13.0, 30.0, (30, 136, 229)),
    ("gamma", "γ 波  31–45 Hz", 31.0, 45.0, (239, 108, 0)),
]

# 眼镜端控制组件
ADB_ACTION = "com.goolton.eegservice.action.CONFIGURE_PC_DEBUG_TARGET"
ADB_TARGET = "com.goolton.eegservice/.control.PcDebugTargetReceiver"
ADB_PKG = "com.goolton.eegservice"


# ---------------- 本机 IP 检测 ----------------
def detect_lan_ip(prefer_subnet="192.168."):
    """
    获取本机局域网 IPv4。

    先用 UDP connect 探路（不会真的发包），得到系统默认出口网卡地址；
    如果它不在 prefer_subnet 里（比如走了 VPN），再回退到解析 `ifconfig`
    找匹配网段的地址。
    """
    ip = None
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(0.5)
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
    except Exception:
        pass

    if ip and ip.startswith(prefer_subnet):
        return ip

    # 回退：解析 ifconfig，找 prefer_subnet 且非回环的地址
    try:
        out = subprocess.run(
            ["/sbin/ifconfig"], capture_output=True, text=True, timeout=3
        ).stdout
    except Exception:
        return ip or "127.0.0.1"

    found = re.findall(r"inet (\d+\.\d+\.\d+\.\d+)", out)
    for cand in found:
        if cand.startswith("127."):
            continue
        if cand.startswith(prefer_subnet):
            return cand
    for cand in found:
        if not cand.startswith("127."):
            return cand
    return ip or "127.0.0.1"


def find_adb():
    """定位 adb 可执行文件：PATH → ANDROID_HOME → 常见 SDK 路径。"""
    from shutil import which
    p = which("adb")
    if p:
        return p
    candidates = []
    home = os.path.expanduser("~")
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(env)
        if root:
            candidates.append(os.path.join(root, "platform-tools", "adb"))
    candidates += [
        os.path.join(home, "Library/Android/sdk/platform-tools/adb"),
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
    ]
    for c in candidates:
        if os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    return None


# ---------------- 眼镜端控制 ----------------
class GlassesControl:
    """通过 ADB 广播配置眼镜的 PC 镜像目标并开关镜像。"""

    def __init__(self):
        self.adb = find_adb()

    @property
    def adb_available(self) -> bool:
        return self.adb is not None

    def device_ready(self):
        """返回 (就绪?, 描述)。"""
        if not self.adb:
            return False, "未找到 adb（请安装 Android Platform-Tools）"
        try:
            out = subprocess.run(
                [self.adb, "devices"], capture_output=True, text=True, timeout=6
            ).stdout
        except Exception as exc:
            return False, "adb 执行失败：%s" % exc
        lines = [ln.strip() for ln in out.splitlines()[1:] if ln.strip()]
        ready = [ln.split()[0] for ln in lines if "\tdevice" in ln or " device" in ln]
        if not ready:
            unauth = [ln.split()[0] for ln in lines if "unauthorized" in ln]
            if unauth:
                return False, "设备未授权（请在眼镜上允许 USB 调试）：%s" % unauth[0]
            return False, "未发现设备（请确认眼镜已开机并连接 USB）"
        return True, "已连接：%s" % ", ".join(ready)

    def _broadcast(self, extra_args):
        if not self.adb:
            return False, "未找到 adb"
        cmd = [self.adb, "shell", "am", "broadcast",
               "-n", ADB_TARGET, "-a", ADB_ACTION] + extra_args
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
        except Exception as exc:
            return False, "adb 调用失败：%s" % exc
        text = (proc.stdout or "") + (proc.stderr or "")
        # 广播成功会打印 Broadcast completed: result=0
        if "Broadcast completed" in text:
            return True, text.strip().splitlines()[-1]
        # 常见失败：找不到组件（旧版 APK）
        if "Unable to find" in text or "Error" in text:
            hint = ""
            if "Unable to find" in text:
                hint = "（眼镜端 BCI 服务可能不是新版，缺少 PcDebugTargetReceiver）"
            return False, text.strip().splitlines()[-1] + hint
        return False, text.strip() or "未知结果"

    def configure_target(self, ip, port):
        return self._broadcast(["--es", "ip", str(ip), "--ei", "port", str(int(port))])

    def set_enabled(self, enabled: bool):
        return self._broadcast(["--ez", "enabled", "true" if enabled else "false"])


# ---------------- 环形缓冲 ----------------
class RingBuffer:
    """UDP 线程写、UI 线程读。"""

    def __init__(self, cap):
        self.cap = cap
        self.buf = np.zeros(cap, dtype=np.float64)
        self.count = 0
        self.lock = threading.Lock()
        self.sample_rate = FS_DEFAULT

    def append_many(self, samples, rate):
        arr = np.asarray(samples, dtype=np.float64)
        n = len(arr)
        if n == 0:
            return
        with self.lock:
            if rate:
                self.sample_rate = int(rate)
            if n >= self.cap:
                self.buf[:] = arr[-self.cap:]
            else:
                self.buf[:-n] = self.buf[n:]
                self.buf[-n:] = arr
            self.count += n

    def tail(self, n):
        with self.lock:
            valid = min(self.count, self.cap)
            n = min(int(n), valid)
            if n <= 0:
                return np.zeros(0), self.sample_rate
            return self.buf[-n:].copy(), self.sample_rate

    def clear(self):
        with self.lock:
            self.buf[:] = 0.0
            self.count = 0


# ---------------- 录制文件回放 ----------------
class RecordingPlayer:
    """
    把 `bci_raw_frames_*.csv` 当数据源回放，供热力图/波形复现。

    两种用法：

    * [load] 一次性载入全部帧到内存（749 帧 × 256 点 ≈ 0.65 MB，很轻）
    * [start_playback] 起线程按真实 `tick` 节奏推进，写入同一个 RingBuffer，
      因此**绘图与实时接收共用同一套渲染路径**，所见即所得

    回放不受网络影响，也不会碰眼镜端。
    """

    def __init__(self, ring):
        self.ring = ring
        self.frames = []          # [(rel_ms, samples_int_array)]
        self.base_tick = 0
        self.total_ms = 0
        self.stop_flag = threading.Event()
        self.thread = None
        self.speed = 1.0
        self.playing = False
        self.cursor_ms = 0

    def load(self, path):
        """载入 CSV，返回 (帧数, 总时长秒)。"""
        self.stop()
        frames = []
        with open(path, newline="", encoding="utf-8") as fh:
            reader = csv.DictReader(fh)
            base = None
            for row in reader:
                try:
                    tick = int(row["tick"])
                    samples = json.loads(row["samples"])
                except Exception:
                    continue
                if not samples:
                    continue
                if base is None:
                    base = tick
                frames.append((tick - base, np.asarray(samples, dtype=np.float64)))
        self.frames = frames
        self.base_tick = base or 0
        self.total_ms = frames[-1][0] if frames else 0
        self.cursor_ms = 0
        return len(frames), self.total_ms / 1000.0

    def start_playback(self, speed=1.0, on_finish=None):
        """从当前位置按 tick 节奏推进；到末尾后自动停止。"""
        if not self.frames or self.thread is not None:
            return
        self.speed = max(0.05, float(speed))
        self.stop_flag.clear()
        self.playing = True

        def loop():
            start_wall = time.time()
            start_virtual = self.cursor_ms
            idx = 0
            # 找到起点之后的第一帧
            while idx < len(self.frames) and self.frames[idx][0] < start_virtual:
                idx += 1
            try:
                while not self.stop_flag.is_set() and idx < len(self.frames):
                    rel, samples = self.frames[idx]
                    self.cursor_ms = rel
                    self.ring.append_many(samples, FS_DEFAULT)
                    idx += 1
                    if idx >= len(self.frames):
                        break
                    # 按真实 tick 间隔等待（考虑倍速）
                    next_rel = self.frames[idx][0]
                    elapsed = (time.time() - start_wall) * 1000.0 * self.speed
                    target = next_rel - start_virtual
                    wait_ms = target - elapsed
                    if wait_ms > 0:
                        self.stop_flag.wait(min(wait_ms / 1000.0 / self.speed, 0.5))
                    else:
                        time.sleep(0.001)
            finally:
                self.playing = False
                self.thread = None
                if on_finish:
                    on_finish()

        self.thread = threading.Thread(target=loop, name="playback", daemon=True)
        self.thread.start()

    def pause(self):
        self.playing = False
        self.stop_flag.set()
        t = self.thread
        if t is not None:
            t.join(timeout=1.0)
        self.thread = None

    def seek(self, ms):
        """定位到某个时刻（会清空缓冲，重新填充到该点前一个窗口）。"""
        self.pause()
        self.cursor_ms = max(0, min(int(ms), self.total_ms))
        self.ring.clear()

    def seek_fill(self, window_sec):
        """跳到 [cursor] 后立刻把该点之前的 window_sec 填满缓冲，便于立刻看到波形。"""
        self.pause()
        end_ms = self.cursor_ms
        start_ms = max(0, end_ms - int(window_sec * 1000))
        self.ring.clear()
        for rel, samples in self.frames:
            if rel < start_ms:
                continue
            if rel > end_ms:
                break
            self.ring.append_many(samples, FS_DEFAULT)

    def stop(self):
        self.pause()
        self.frames = []
        self.total_ms = 0
        self.cursor_ms = 0


# ---------------- 滤波 ----------------
def bandpass(seg, lo, hi, fs):
    """频域硬截断带通（零相位）。"""
    if len(seg) < 8:
        return np.zeros_like(seg)
    x = seg - seg.mean()
    sp = np.fft.rfft(x)
    f = np.fft.rfftfreq(len(x), 1.0 / fs)
    sp[~((f >= lo) & (f < hi))] = 0.0
    return np.fft.irfft(sp, len(x))


def rms(v):
    return float(np.sqrt((v ** 2).mean())) if len(v) else 0.0


# ---------------- UDP 接收（可启停） ----------------
class Receiver:
    """
    可反复 start/stop 的 UDP 接收器。

    绑定失败会把原因写进 [bind_error]；统计量在每次 start 时清零。
    """

    def __init__(self, ring):
        self.ring = ring
        self.stop_flag = threading.Event()
        self.thread = None
        self.sock = None
        self.lock = threading.Lock()

        self.port = 0
        self.bind_error = None
        self.running = False

        self.count = {"raw": 0, "result": 0}
        self.lost = {"raw": 0, "result": 0}
        self.last_seq = {"raw": None, "result": None}
        self.sample_min = None
        self.sample_max = None
        self.clip_total = 0
        self.sample_total = 0
        self.last_emotion = None
        self.last_quality = None
        self.last_artifact = None
        self.last_packet_at = 0.0
        self.started_at = 0.0

        self.paths = {}
        self._writers = None
        self._wr = None
        self._wf = None

    # ---- 生命周期 ----
    def start(self, port, out_dir=""):
        """绑定端口并开始收包；返回 (成功?, 说明)。"""
        self.stop()
        with self.lock:
            self._reset_stats()
            self.bind_error = None
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
                sock.bind(("0.0.0.0", int(port)))
                sock.settimeout(0.4)
            except OSError as exc:
                self.bind_error = "UDP %d 绑定失败：%s" % (port, exc)
                self.running = False
                return False, self.bind_error

            self.sock = sock
            self.port = int(port)
            self.running = True
            self.started_at = time.time()
            self.stop_flag.clear()

            if out_dir:
                self._open_writers(out_dir)

            self.thread = threading.Thread(target=self._loop, name="udp-rx", daemon=True)
            self.thread.start()
        return True, "监听 UDP %d" % port

    def stop(self):
        """停止收包并关闭文件；返回 None。"""
        with self.lock:
            if not self.running and self.sock is None:
                return
            self.running = False
            self.stop_flag.set()
            sock = self.sock
            self.sock = None
            if sock is not None:
                try:
                    sock.close()
                except Exception:
                    pass
            thread = self.thread
            self.thread = None
        if thread is not None:
            thread.join(timeout=1.5)
        self._close_writers()

    # ---- 内部 ----
    def _reset_stats(self):
        self.count = {"raw": 0, "result": 0}
        self.lost = {"raw": 0, "result": 0}
        self.last_seq = {"raw": None, "result": None}
        self.sample_min = None
        self.sample_max = None
        self.clip_total = 0
        self.sample_total = 0
        self.last_emotion = None
        self.last_quality = None
        self.last_artifact = None
        self.last_packet_at = 0.0
        self.ring.clear()

    def _open_writers(self, out_dir):
        try:
            os.makedirs(out_dir, exist_ok=True)
            stamp = time.strftime("%Y%m%d_%H%M%S")
            base = os.path.join(out_dir, "bci_%s" % stamp)
            self.paths = {
                "jsonl": base + ".jsonl",
                "result": base + "_result.csv",
                "frames": base + "_raw_frames.csv",
            }
            self._writers = (
                open(self.paths["jsonl"], "w", encoding="utf-8"),
                open(self.paths["result"], "w", newline="", encoding="utf-8"),
                open(self.paths["frames"], "w", newline="", encoding="utf-8"),
            )
            self._wr = csv.writer(self._writers[1])
            self._wf = csv.writer(self._writers[2])
            self._wr.writerow(["recv_time", "seq", "tick", "quality", "emotion",
                               "confidence", "artifact", "valid"])
            self._wf.writerow(["recv_time", "seq", "tick", "rate", "sample_count", "samples"])
        except Exception as exc:
            self.paths = {}
            self._writers = None
            self.bind_error = (self.bind_error or "") + " 写文件失败：%s" % exc

    def _close_writers(self):
        writers = self._writers
        self._writers = None
        self._wr = None
        self._wf = None
        if not writers:
            return
        for f in writers:
            try:
                f.flush()
                f.close()
            except Exception:
                pass

    def _loop(self):
        sock = self.sock
        last_flush = time.time()
        while not self.stop_flag.is_set():
            try:
                data, _ = sock.recvfrom(65535)
            except socket.timeout:
                data = None
            except OSError:
                break       # socket 被 stop() 关闭
            now = time.time()
            if self._writers and now - last_flush > 2:
                for f in self._writers:
                    try:
                        f.flush()
                    except Exception:
                        pass
                last_flush = now
            if data is None:
                continue
            self._handle(data, now)

    def _handle(self, data, now):
        try:
            m = json.loads(data.decode("utf-8"))
        except Exception:
            return
        t = m.get("type")
        if t not in self.count:
            return
        seq = m.get("seq")
        if isinstance(seq, int):
            prev = self.last_seq[t]
            if prev is not None and seq > prev + 1:
                self.lost[t] += seq - prev - 1
            self.last_seq[t] = seq
        self.count[t] += 1
        self.last_packet_at = now

        if self._writers:
            try:
                self._writers[0].write(json.dumps(m, ensure_ascii=False) + "\n")
            except Exception:
                pass

        if t == "result":
            self.last_quality = m.get("quality")
            self.last_artifact = m.get("artifact")
            if m.get("valid") and isinstance(m.get("emotion"), (int, float)):
                self.last_emotion = m.get("emotion")
            if self._wr:
                try:
                    self._wr.writerow([
                        "%.3f" % now, seq, m.get("tick"), m.get("quality"),
                        m.get("emotion"), m.get("confidence"),
                        m.get("artifact"), m.get("valid")])
                except Exception:
                    pass
        else:
            rate = m.get("rate") or FS_DEFAULT
            samples = m.get("samples") or []
            if samples:
                self.ring.append_many(samples, rate)
                arr = np.asarray(samples, dtype=np.float64)
                self.sample_total += len(arr)
                self.clip_total += int(np.sum(np.abs(arr) >= CLIP_LEVEL))
                lo, hi = float(arr.min()), float(arr.max())
                self.sample_min = lo if self.sample_min is None else min(self.sample_min, lo)
                self.sample_max = hi if self.sample_max is None else max(self.sample_max, hi)
            if self._wf:
                try:
                    self._wf.writerow([
                        "%.3f" % now, seq, m.get("tick"), rate, len(samples),
                        json.dumps(samples, separators=(",", ":"))])
                except Exception:
                    pass


# ---------------- 主窗口 ----------------
class MainWindow(QMainWindow):
    def __init__(self, ring, recv, glasses, window_sec, fps, out_dir, fixed_ip=None,
                 use_adb=True, default_port=9000):
        super().__init__()
        self.ring = ring
        self.recv = recv
        self.glasses = glasses
        self.window_sec = window_sec
        self.fps = fps
        self.out_dir = out_dir
        self.fixed_ip = fixed_ip
        self.use_adb = use_adb
        self.port = default_port

        # 回放器与实时接收共用 ring，但不能同时运行
        self.player = RecordingPlayer(ring)
        self.play_timer = QTimer()
        self.play_timer.timeout.connect(self._update_play_ui)
        self.play_timer.start(200)

        self.setWindowTitle("G520 脑电实时频谱（桌面版）")
        self.resize(1280, 960)

        central = QWidget()
        self.setCentralWidget(central)
        root = QVBoxLayout(central)
        root.setContentsMargins(10, 8, 10, 8)
        root.setSpacing(4)

        # ---- 第 1 行：启停 + 地址 ----
        bar = QHBoxLayout()
        bar.setSpacing(8)

        self.btn_start = QPushButton("开始接收")
        self.btn_start.setMinimumWidth(104)
        self.btn_start.setStyleSheet(
            "QPushButton{background:#6750A4;color:#fff;border-radius:6px;padding:6px 12px;"
            "font-weight:600;}QPushButton:disabled{background:#CAC4D0;color:#8A858C;}")
        self.btn_start.clicked.connect(self.on_start)
        bar.addWidget(self.btn_start)

        self.btn_stop = QPushButton("停止接收")
        self.btn_stop.setMinimumWidth(104)
        self.btn_stop.setEnabled(False)
        self.btn_stop.clicked.connect(self.on_stop)
        bar.addWidget(self.btn_stop)

        bar.addSpacing(8)
        bar.addWidget(QLabel("本机 IP"))
        self.ed_ip = QLineEdit(self.fixed_ip or detect_lan_ip())
        self.ed_ip.setFixedWidth(140)
        self.ed_ip.setFont(QFont("Menlo", 11))
        bar.addWidget(self.ed_ip)

        bar.addWidget(QLabel("端口"))
        self.ed_port = QLineEdit(str(default_port))
        self.ed_port.setFixedWidth(78)
        self.ed_port.setFont(QFont("Menlo", 11))
        bar.addWidget(self.ed_port)

        bar.addSpacing(8)
        self.lbl_target = QLabel("未启动")
        self.lbl_target.setFont(QFont("Menlo", 11))
        self.lbl_target.setStyleSheet("color:#49454F;")
        bar.addWidget(self.lbl_target, 1)
        root.addLayout(bar)

        # ---- 第 1.5 行：回放录制文件 ----
        prow = QHBoxLayout()
        prow.setSpacing(8)
        self.btn_open = QPushButton("打开录制文件…")
        self.btn_open.clicked.connect(self.on_open_recording)
        prow.addWidget(self.btn_open)

        self.btn_play = QPushButton("▶ 播放")
        self.btn_play.setEnabled(False)
        self.btn_play.setMinimumWidth(78)
        self.btn_play.clicked.connect(self.on_toggle_play)
        prow.addWidget(self.btn_play)

        prow.addWidget(QLabel("倍速"))
        from PySide6.QtWidgets import QComboBox
        self.cb_speed = QComboBox()
        for s in ("0.5x", "1x", "2x", "4x", "8x"):
            self.cb_speed.addItem(s)
        self.cb_speed.setCurrentText("1x")
        self.cb_speed.setFixedWidth(70)
        prow.addWidget(self.cb_speed)

        prow.addWidget(QLabel("位置"))
        from PySide6.QtWidgets import QSlider
        self.slider = QSlider(Qt.Horizontal)
        self.slider.setRange(0, 1000)
        self.slider.setValue(0)
        self.slider.sliderReleased.connect(self.on_seek)
        prow.addWidget(self.slider, 1)

        self.lbl_pos = QLabel("—")
        self.lbl_pos.setFont(QFont("Menlo", 11))
        self.lbl_pos.setMinimumWidth(120)
        self.lbl_pos.setStyleSheet("color:#49454F;")
        prow.addWidget(self.lbl_pos)
        root.addLayout(prow)

        # ---- 第 2 行：状态 ----
        self.status = QLabel("点「开始接收」以侦听并在眼镜端开启镜像")
        self.status.setFont(QFont("Menlo", 11))
        self.status.setWordWrap(True)
        root.addWidget(self.status)

        hint = QLabel(
            "α 8–13 Hz（放松 / 闭眼）· β 13–30 Hz（警觉 / 思考）· "
            "γ 31–45 Hz（易受肌电干扰）· 滚轮缩放 · 拖拽平移"
        )
        hint.setStyleSheet("color:#8A858C;font-size:11px;")
        root.addWidget(hint)

        # ---- 第 3 行：显示选项 ----
        ctrl = QHBoxLayout()
        ctrl.setSpacing(10)
        self.auto_scale = QCheckBox("纵轴自适应")
        self.auto_scale.setChecked(True)
        ctrl.addWidget(self.auto_scale)

        self.freeze = QCheckBox("冻结（暂停刷新）")
        ctrl.addWidget(self.freeze)

        btn_reset = QPushButton("重置缩放")
        btn_reset.clicked.connect(self._reset_zoom)
        ctrl.addWidget(btn_reset)

        ctrl.addStretch(1)
        self.rms_label = QLabel("")
        self.rms_label.setFont(QFont("Menlo", 11))
        self.rms_label.setStyleSheet("color:#49454F;")
        ctrl.addWidget(self.rms_label)
        root.addLayout(ctrl)

        # ---- 绘图区 ----
        pg.setConfigOptions(antialias=True, background="w", foreground="#49454F")
        self.plots = {}
        self.curves = {}
        self.last_span = None
        # 性能：文字标签重排代价高，降到 ~4Hz 更新；数据没变就不重画
        self._ui_tick = 0
        self._text_every = 4
        self._last_version = None

        for key, title, lo, hi, color in BANDS:
            row = QHBoxLayout()
            row.setSpacing(6)
            lab = QLabel(title)
            lab.setFixedWidth(150)
            lab.setAlignment(Qt.AlignRight | Qt.AlignTop)
            lab.setStyleSheet("color:rgb(%d,%d,%d);font-size:12px;font-weight:600;" % color)
            row.addWidget(lab)

            pw = pg.PlotWidget()
            pw.setMouseEnabled(x=True, y=False)
            pw.showGrid(x=True, y=True, alpha=0.15)
            pw.setLabel("bottom", "秒")
            pw.getAxis("left").setWidth(56)
            if key != BANDS[-1][0]:
                pw.getAxis("bottom").setStyle(showValues=False)
            # 线宽必须是 1.0：非整数线宽 + 抗锯齿会让 Qt 走慢速描边路径（实测 16x 差距）
            c = pg.PlotDataItem(pen=pg.mkPen(color=color, width=1))
            # 按屏幕像素自动做 peak 降采样：4096 点画到 ~1000 px 时省掉一半以上绘制量
            c.setDownsampling(auto=True, method="peak")
            c.setClipToView(True)
            pw.addItem(c)
            row.addWidget(pw, 1)
            root.addLayout(row, 1)
            self.plots[key] = pw
            self.curves[key] = c

        self.timer = QTimer()
        self.timer.timeout.connect(self.refresh)
        self.timer.start(max(16, int(1000 / self.fps)))

    # ---------- 回放 ----------
    def on_open_recording(self):
        from PySide6.QtWidgets import QFileDialog
        start_dir = os.path.expanduser("~/Desktop/Ar/g520-eeg-logs/live")
        if not os.path.isdir(start_dir):
            start_dir = os.path.expanduser("~")
        path, _ = QFileDialog.getOpenFileName(
            self, "选择 bci_raw_frames_*.csv", start_dir,
            "录制文件 (*_raw_frames.csv *.csv)")
        if not path:
            return
        # 回放与实时接收互斥：先停掉实时
        if self.recv.running:
            self.on_stop()
        try:
            n, dur = self.player.load(path)
        except Exception as exc:
            QMessageBox.critical(self, "载入失败", str(exc))
            return
        if n == 0:
            QMessageBox.warning(self, "文件为空", "没有可用的 raw 帧。")
            return

        self.btn_play.setEnabled(True)
        self.slider.setEnabled(True)
        self.btn_start.setEnabled(False)
        self.setWindowTitle("G520 脑电实时频谱 — 回放 %s" % os.path.basename(path))
        self.status.setText(
            "已载入 %d 帧 / %.1f 秒（%s）。点「▶ 播放」按真实节奏回放。"
            % (n, dur, os.path.basename(path)))
        # 直接定位到开头并预填一个窗口，让波形立刻可见
        self.player.seek(0)
        self.player.seek_fill(self.window_sec)
        self.slider.setValue(0)
        self._update_play_ui()

    def on_toggle_play(self):
        if not self.player.frames:
            return
        if self.player.playing:
            self.player.pause()
        else:
            if self.player.cursor_ms >= self.player.total_ms - 10:
                self.player.seek(0)
                self.player.seek_fill(self.window_sec)
            speed = float(self.cb_speed.currentText().rstrip("x"))
            self.player.start_playback(speed=speed, on_finish=self._on_play_finished)
        self._update_play_ui()

    def _on_play_finished(self):
        # 回调在后台线程，交给 UI 线程处理
        QTimer.singleShot(0, self._update_play_ui)

    def on_seek(self):
        if not self.player.frames:
            return
        ms = int(self.slider.value() / 1000.0 * self.player.total_ms)
        self.player.seek(ms)
        self.player.seek_fill(self.window_sec)
        self._update_play_ui()

    def _update_play_ui(self):
        p = self.player
        if not p.frames:
            return
        self.btn_play.setText("⏸ 暂停" if p.playing else "▶ 播放")
        pos = p.cursor_ms / 1000.0
        total = p.total_ms / 1000.0
        self.lbl_pos.setText("%.1f / %.1f s" % (pos, total))
        if not self.slider.isSliderDown():
            self.slider.setValue(int(1000 * p.cursor_ms / max(p.total_ms, 1)))

    # ---------- 启停 ----------
    def on_start(self):
        ip = (self.fixed_ip or self.ed_ip.text().strip())
        try:
            port = int(self.ed_port.text().strip() or "9000")
            if not (1 <= port <= 65535):
                raise ValueError
        except ValueError:
            QMessageBox.warning(self, "端口无效", "端口必须是 1–65535 的整数。")
            return
        if not ip:
            QMessageBox.warning(self, "IP 为空", "请填写本机局域网 IP。")
            return

        # 1) 先绑端口（UDP 不缓存，必须在眼镜开镜像前就绪）
        ok, msg = self.recv.start(port, self.out_dir)
        if not ok:
            self.status.setText("❌ " + msg)
            QMessageBox.critical(self, "无法开始", msg)
            return

        self.port = port
        self.btn_start.setEnabled(False)
        self.btn_stop.setEnabled(True)
        self.lbl_target.setText("%s:%d" % (ip, port))
        self.lbl_target.setStyleSheet("color:#1F7A6B;font-weight:600;")

        # 2) 通知眼镜
        if self.use_adb and self.glasses.adb_available:
            ready, info = self.glasses.device_ready()
            if not ready:
                self.status.setText(
                    "⚠ 本地已在 %s:%d 监听，但无法配置眼镜：%s" % (ip, port, info))
                return
            ok1, m1 = self.glasses.configure_target(ip, port)
            if not ok1:
                self.status.setText("⚠ 监听中，但下发目标失败：%s" % m1)
                return
            ok2, m2 = self.glasses.set_enabled(True)
            if not ok2:
                self.status.setText("⚠ 监听中，开启镜像失败：%s" % m2)
                return
            self.status.setText(
                "✅ 已监听 %s:%d，眼镜端镜像已开启（%s）" % (ip, port, info))
        else:
            self.status.setText(
                "✅ 已监听 %s:%d（未配置眼镜：adb 不可用或已禁用）" % (ip, port))

    def on_stop(self):
        # 先关眼镜镜像，避免它继续空发
        note = ""
        if self.use_adb and self.glasses.adb_available:
            ready, _ = self.glasses.device_ready()
            if ready:
                ok, msg = self.glasses.set_enabled(False)
                note = "眼镜端镜像已关闭" if ok else ("关闭镜像失败：%s" % msg)
            else:
                note = "眼镜未连接，镜像开关保持原状（配置已持久化）"
        self.recv.stop()
        self.btn_start.setEnabled(True)
        self.btn_stop.setEnabled(False)
        self.lbl_target.setText("未启动")
        self.lbl_target.setStyleSheet("color:#49454F;")
        self.status.setText("已停止接收。%s" % note)

    # ---------- 显示 ----------
    def _reset_zoom(self):
        for pw in self.plots.values():
            pw.enableAutoRange(axis=pg.ViewBox.XAxis, enable=True)
            pw.setXRange(0, self.window_sec, padding=0)
        self.last_span = None

    def refresh(self):
        if self.freeze.isChecked():
            return
        r = self.recv
        # 两种数据源：实时接收（recv）或录制回放（player）
        replay = bool(self.player.frames) and not r.running
        if not r.running and not replay:
            return

        # 文字标签降频：QLabel 文本变化会触发整窗重排，是最大的卡顿来源
        self._ui_tick += 1
        tick_text = (self._ui_tick % self._text_every) == 0

        seg, fs = self.ring.tail(int(self.window_sec * FS_DEFAULT))

        if tick_text:
            if replay:
                p = self.player
                # 回放模式下统计量按当前缓冲估算，避免误导
                self.status.setText(
                    "回放 %s · 第 %.1f/%.1f 秒 · %s · 采样 %d Hz · %d 点"
                    % ("播放中" if p.playing else "暂停",
                       p.cursor_ms / 1000.0, p.total_ms / 1000.0,
                       "%.1fx" % p.speed, fs, len(seg)))
            else:
                clip = (100.0 * r.clip_total / r.sample_total) if r.sample_total else 0.0
                age = time.time() - r.last_packet_at if r.last_packet_at else None
                parts = [
                    "raw %d 包" % r.count["raw"],
                    "result %d 包" % r.count["result"],
                    "丢包 %d/%d" % (r.lost["raw"], r.lost["result"]),
                    "削顶 %.2f%%" % clip,
                    "采样 %d Hz" % fs,
                    "%d 点" % len(seg),
                ]
                if age is not None:
                    parts.append("%.1f 秒前收到数据" % age)
                if r.last_emotion is not None:
                    parts.append("情绪 %s (q=%s art=%s)" % (
                        r.last_emotion, r.last_quality, r.last_artifact))
                self.status.setText(" · ".join(parts))

        if len(seg) < 32:
            return

        # 数据没变就跳过重算重画（回放 1x 时数据 2Hz 才来一次，可省掉大部分帧）
        version = (self.ring.count, len(seg))
        if version == self._last_version:
            return
        self._last_version = version

        xs = np.arange(len(seg)) / float(fs)
        auto = self.auto_scale.isChecked()
        vals = {}

        for key, title, lo, hi, color in BANDS:
            v = bandpass(seg, lo, hi, fs) * UV_PER_COUNT
            vals[key] = rms(v)
            self.curves[key].setData(xs, v)
            if auto:
                amp = max(float(np.abs(v).max()), 1.0) * 1.15
                self.plots[key].setYRange(-amp, amp, padding=0)

        span = (float(xs[0]), float(xs[-1]))
        if self.last_span != span:
            self.last_span = span
            for pw in self.plots.values():
                pw.setXRange(xs[0], xs[-1], padding=0)

        self.rms_label.setText(
            "RMS(μV)  全带 %.1f · α %.1f · β %.1f · γ %.1f"
            % (vals["full"], vals["alpha"], vals["beta"], vals["gamma"]))

    def closeEvent(self, event):
        if self.recv.running:
            self.on_stop()
        self.timer.stop()
        event.accept()


def main():
    ap = argparse.ArgumentParser(description="G520 脑电实时频谱（桌面版，一键启停）")
    ap.add_argument("-p", "--port", type=int, default=9000, help="UDP 端口，默认 9000")
    ap.add_argument("-d", "--dir", default="./bci_logs", help="落盘目录，默认 ./bci_logs")
    ap.add_argument("-W", "--window", type=float, default=8.0, help="显示窗口秒数，默认 8")
    ap.add_argument("-f", "--fps", type=int, default=15, help="刷新帧率，默认 15")
    ap.add_argument("--ip", default=None, help="本机 IP（默认自动检测，锁定后不可改）")
    ap.add_argument("--no-adb", action="store_true", help="不自动配置眼镜，只本地接收")
    ap.add_argument("--no-save", action="store_true", help="不落盘")
    ap.add_argument("--auto-start", action="store_true", help="启动后立即开始接收")
    ap.add_argument("--replay", default=None,
                    help="启动时载入录制文件（bci_raw_frames_*.csv）并回放")
    ap.add_argument("--speed", type=float, default=1.0,
                    help="回放倍速，默认 1.0")
    ap.add_argument("--at", type=float, default=0.0,
                    help="回放起始位置（秒），配合 --replay 使用")
    args = ap.parse_args()

    cap = int(max(args.window, 12.0) * FS_DEFAULT) + FS_DEFAULT * 4
    ring = RingBuffer(cap)
    recv = Receiver(ring)
    glasses = GlassesControl()

    print("=" * 62)
    print("本机 IP  :", args.ip or detect_lan_ip(), "（可在界面修改）")
    print("UDP 端口 :", args.port)
    print("adb      :", glasses.adb or "未找到")
    print("落盘目录 :", "(关闭)" if args.no_save else os.path.abspath(args.dir))
    print("=" * 62)
    print("提示：点「开始接收」会自动通知眼镜 ip:port 并开启镜像")

    app = QApplication(sys.argv)
    win = MainWindow(
        ring, recv, glasses, args.window, args.fps,
        "" if args.no_save else args.dir,
        fixed_ip=args.ip, use_adb=not args.no_adb, default_port=args.port)
    win.show()

    if args.replay:
        # 直接载入录制文件并跳到指定位置，再按倍速播放
        def _auto_replay():
            if not os.path.isfile(args.replay):
                QMessageBox.critical(win, "文件不存在", args.replay)
                return
            n, dur = win.player.load(args.replay)
            if n == 0:
                QMessageBox.warning(win, "文件为空", "没有可用的 raw 帧。")
                return
            win.btn_play.setEnabled(True)
            win.slider.setEnabled(True)
            win.setWindowTitle("G520 脑电实时频谱 — 回放 %s" % os.path.basename(args.replay))
            start_ms = int(max(0.0, min(args.at, dur - win.window_sec)) * 1000)
            win.player.seek(start_ms)
            win.player.seek_fill(win.window_sec)
            win.cb_speed.setCurrentText(
                ("%.1fx" % args.speed).replace(".0x", "x"))
            win.player.start_playback(speed=args.speed)
            win._update_play_ui()
            print("回放 %d 帧 / %.1f 秒，起始 %.1f 秒，%.1fx"
                  % (n, dur, args.at, args.speed))
        QTimer.singleShot(400, _auto_replay)
    elif args.auto_start:
        QTimer.singleShot(300, win.on_start)

    try:
        code = app.exec()
    finally:
        recv.stop()
        for k, v in recv.paths.items():
            print("已保存 %-8s %s" % (k, v))
    sys.exit(code)


if __name__ == "__main__":
    main()
