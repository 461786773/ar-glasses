#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
G520 脑电实时频谱查看器（PC 端，浏览器界面，零安装）

接收眼镜 UDP 推送的脑电数据，实时分解 α / β / γ 三条波形，在浏览器里画出来。

## 为什么用浏览器而不是 tkinter

macOS 自带 Python 3.9 的 Tk 8.5 在新系统上创建窗口会卡死，而本机没有 brew /
其他 Python。浏览器方案只用 Python 标准库（http.server + 内置 json），
不装任何东西，且绘图性能更好（Canvas + requestAnimationFrame）。

## 依赖

仅 Python 3 标准库 + numpy（本机已有）。**不需要 pip install。**

## 启动

    python3 bci_live_view.py                    # 监听 UDP 9000，网页 8000
    python3 bci_live_view.py -p 9000 -w 8080
    python3 bci_live_view.py -d ./bci_logs -W 8 -f 15

启动后浏览器打开 http://127.0.0.1:8000

## 让眼镜把数据推到本机

App 的 `eeg_start` 里带的是手机自己的 ip:port。要让数据到 PC：

  1. 手机与 PC 连同一 Wi-Fi
  2. 把 `eeg_start` 的 ip 改为 PC 的局域网 IP，port 改为本脚本的 UDP 端口
  3. 或在手机上做端口转发把 UDP 9000 转到 PC

## 频段与换算

    0.1–45 Hz  临床标准脑电带宽，天然避开工频 50 Hz
    α 8–13     β 13–30     γ 31–45

    μV = ADC 刻度 × 0.2197265625
    （1.8V 总跨度 ÷ 前置增益 2000 ÷ 4096 格）

## 显示窗口与低频分辨

FFT 频率分辨率 = 1 / 窗口秒数。默认 8 秒 → 0.125 Hz，
对 α/β/γ 完全够用；若要观察 δ(0.5–4 Hz) 需 ≥ 10 秒窗口。
"""

import argparse
import csv
import json
import os
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

import numpy as np

# ---------------- 常量 ----------------
FS_DEFAULT = 512
UV_PER_COUNT = 0.2197265625
CLIP_LEVEL = 2040            # |x| >= 此值算削顶

BANDS = [
    # key, 显示名, 下界, 上界, 颜色
    ("alpha", "α 波  8–13 Hz", 8.0, 13.0, "#00897B"),
    ("beta", "β 波  13–30 Hz", 13.0, 30.0, "#1E88E5"),
    ("gamma", "γ 波  31–45 Hz", 31.0, 45.0, "#EF6C00"),
]
FULL_LO, FULL_HI = 0.1, 45.0


# ---------------- 环形缓冲 ----------------
class RingBuffer:
    """UDP 线程写、HTTP 线程读的滑动缓冲。"""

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


# ---------------- 滤波 ----------------
def bandpass(seg, lo, hi, fs):
    """频域硬截断带通，零相位。"""
    if len(seg) < 8:
        return np.zeros_like(seg)
    x = seg - seg.mean()
    sp = np.fft.rfft(x)
    f = np.fft.rfftfreq(len(x), 1.0 / fs)
    sp[~((f >= lo) & (f < hi))] = 0.0
    return np.fft.irfft(sp, len(x))


def rms(v):
    return float(np.sqrt((v ** 2).mean())) if len(v) else 0.0


def to_display(v, cols):
    """
    降到 cols 个像素列，返回 (下面沿, 上面沿) 两组值。

    用 min-max 而非抽样：512Hz × 8s = 4096 点压到约 1000 列，
    抽样会丢棘波，min-max 保住峰谷。
    """
    n = len(v)
    if n <= cols:
        return v.tolist(), v.tolist()
    idx = np.linspace(0, n, cols + 1).astype(int)
    idx[-1] = n
    lo = np.minimum.reduceat(v, idx[:-1])
    hi = np.maximum.reduceat(v, idx[:-1])
    return lo.tolist(), hi.tolist()


# ---------------- UDP 接收 ----------------
class Receiver(threading.Thread):
    def __init__(self, port, ring, out_dir=''):
        super().__init__(daemon=True)
        self.port = int(port)
        self.ring = ring
        self.stop_flag = threading.Event()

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
        self.started_at = time.time()

        self.paths = {}
        self._writers = None
        if out_dir:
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

    def run(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
        try:
            sock.bind(("0.0.0.0", self.port))
        except OSError as exc:
            print("!! 绑定 UDP %d 失败：%s" % (self.port, exc))
            return
        sock.settimeout(0.5)
        last_flush = time.time()
        try:
            while not self.stop_flag.is_set():
                try:
                    data, _ = sock.recvfrom(65535)
                except socket.timeout:
                    data = None
                now = time.time()
                if self._writers and now - last_flush > 2:
                    for f in self._writers:
                        f.flush()
                    last_flush = now
                if data is None:
                    continue
                try:
                    m = json.loads(data.decode("utf-8"))
                except Exception:
                    continue
                t = m.get("type")
                if t not in self.count:
                    continue
                seq = m.get("seq")
                if isinstance(seq, int):
                    prev = self.last_seq[t]
                    if prev is not None and seq > prev + 1:
                        self.lost[t] += seq - prev - 1
                    self.last_seq[t] = seq
                self.count[t] += 1
                self.last_packet_at = now

                if self._writers:
                    self._writers[0].write(json.dumps(m, ensure_ascii=False) + "\n")

                if t == "result":
                    self.last_quality = m.get("quality")
                    self.last_artifact = m.get("artifact")
                    if m.get("valid") and isinstance(m.get("emotion"), (int, float)):
                        self.last_emotion = m.get("emotion")
                    if self._writers:
                        self._wr.writerow([
                            "%.3f" % now, seq, m.get("tick"), m.get("quality"),
                            m.get("emotion"), m.get("confidence"),
                            m.get("artifact"), m.get("valid")])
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
                    if self._writers:
                        self._wf.writerow([
                            "%.3f" % now, seq, m.get("tick"), rate, len(samples),
                            json.dumps(samples, separators=(",", ":"))])
        finally:
            sock.close()
            if self._writers:
                for f in self._writers:
                    try:
                        f.flush()
                        f.close()
                    except Exception:
                        pass

    def stop(self):
        self.stop_flag.set()


# ---------------- 帧编码 ----------------
def build_frame(recv, ring, window_sec, cols):
    """
    生成一帧给前端。cols 为画布像素列数，Python 端先降采样，减少传输量。
    """
    seg, fs = ring.tail(int(window_sec * FS_DEFAULT))
    stat = {
        "raw_packets": recv.count["raw"],
        "result_packets": recv.count["result"],
        "lost_raw": recv.lost["raw"],
        "lost_result": recv.lost["result"],
        "clip_pct": round(100.0 * recv.clip_total / recv.sample_total, 2) if recv.sample_total else 0.0,
        "sample_min": recv.sample_min,
        "sample_max": recv.sample_max,
        "emotion": recv.last_emotion,
        "quality": recv.last_quality,
        "artifact": recv.last_artifact,
        "age_s": round(time.time() - recv.last_packet_at, 1) if recv.last_packet_at else None,
        "uptime_s": round(time.time() - recv.started_at, 0),
        "sample_rate": fs,
        "points": int(len(seg)),
    }
    if len(seg) < 32:
        return {"status": stat, "series": []}

    duration = len(seg) / float(fs)
    series = []

    # 全带（0.1–45）用于背景参考
    full = bandpass(seg, FULL_LO, FULL_HI, fs) * UV_PER_COUNT
    lo, hi = to_display(full, cols)
    series.append({
        "key": "full", "label": "0.1–45 Hz 全带", "color": "#5E35B1",
        "rms": round(rms(full), 2), "lo": lo, "hi": hi,
    })

    for key, label, blo, bhi, color in BANDS:
        v = bandpass(seg, blo, bhi, fs) * UV_PER_COUNT
        lo, hi = to_display(v, cols)
        series.append({
            "key": key, "label": label, "color": color,
            "rms": round(rms(v), 2),
            "peak": round(float(np.abs(v).max()), 2) if len(v) else 0.0,
            "lo": lo, "hi": hi,
        })

    return {"status": stat, "duration": round(duration, 2), "series": series}


HTML_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>G520 脑电实时频谱</title>
<style>
  * { box-sizing: border-box; }
  body {
    margin: 0; background: #FEF7FF; color: #1D1B20;
    font-family: -apple-system, "PingFang SC", "Helvetica Neue", sans-serif;
  }
  #bar { padding: 12px 18px 6px; }
  #title { font-size: 19px; font-weight: 600; }
  #stats {
    margin-top: 4px; font-size: 12px; color: #49454F;
    font-family: Menlo, monospace; line-height: 1.6;
  }
  #stats b { color: #1D1B20; }
  .warn { color: #C62828; }
  #hint { padding: 0 18px 8px; font-size: 11px; color: #8A858C; }
  #charts { padding: 0 18px 18px; }
  .card {
    background: #fff; border: 1px solid #E6E0E9; border-radius: 12px;
    margin-bottom: 10px; padding: 8px 12px 4px; position: relative;
  }
  .card h3 {
    margin: 0 0 2px; font-size: 13px; font-weight: 600;
    display: flex; justify-content: space-between; align-items: baseline;
  }
  .card h3 span.val { font-family: Menlo, monospace; font-size: 11px; color: #6b6b6b; font-weight: 400; }
  .card .box { position: relative; height: 132px; }
  .card.big .box { height: 210px; }
  canvas { width: 100%; height: 100%; display: block; }
  #waiting {
    position: fixed; inset: 0; display: flex; align-items: center; justify-content: center;
    font-size: 15px; color: #8A858C; pointer-events: none;
  }
</style>
</head>
<body>
<div id="bar">
  <div id="title">G520 脑电实时频谱</div>
  <div id="stats">等待数据…</div>
</div>
<div id="hint">
  α 8–13 Hz（放松 / 闭眼）· β 13–30 Hz（警觉 / 思考）· γ 31–45 Hz（易受肌电干扰）·
  纵轴单位 μV，每格为面板峰值的一半 · 数据由眼镜通过 UDP 推送
</div>
<div id="charts"></div>
<div id="waiting">等待脑电数据…<br>请确认眼镜已开始推流且 ip/port 指向本机</div>

<script>
const $charts = document.getElementById('charts');
const $stats = document.getElementById('stats');
const $waiting = document.getElementById('waiting');

let cards = [];          // {key, canvas, ctx, labelEl, valueEl}
let lastFrame = null;
let dpr = window.devicePixelRatio || 1;

function ensureCards(series) {
  const want = ['full', 'alpha', 'beta', 'gamma'];
  const have = cards.map(c => c.key).join(',');
  if (have === want.join(',')) return;
  $charts.innerHTML = '';
  cards = [];
  for (const s of series) {
    const card = document.createElement('div');
    card.className = 'card' + (s.key === 'full' ? ' big' : '');
    const h3 = document.createElement('h3');
    h3.style.color = s.color;
    h3.textContent = s.label;
    const val = document.createElement('span');
    val.className = 'val';
    h3.appendChild(val);
    const box = document.createElement('div');
    box.className = 'box';
    const cv = document.createElement('canvas');
    box.appendChild(cv);
    card.appendChild(h3);
    card.appendChild(box);
    $charts.appendChild(card);
    cards.push({ key: s.key, canvas: cv, ctx: cv.getContext('2d'),
                 labelEl: h3, valueEl: val });
  }
  resizeAll();
}

function resizeAll() {
  dpr = window.devicePixelRatio || 1;
  for (const c of cards) {
    const r = c.canvas.getBoundingClientRect();
    c.canvas.width = Math.max(2, Math.round(r.width * dpr));
    c.canvas.height = Math.max(2, Math.round(r.height * dpr));
  }
}
window.addEventListener('resize', resizeAll);

function drawSeries(card, s, duration) {
  const cv = card.canvas, ctx = card.ctx;
  const W = cv.width, H = cv.height;
  ctx.clearRect(0, 0, W, H);

  // 纵轴：以 |峰值| 对称，留 12% 余量
  let amp = 1;
  for (let i = 0; i < s.lo.length; i++) {
    amp = Math.max(amp, Math.abs(s.lo[i]), Math.abs(s.hi[i]));
  }
  amp *= 1.12;
  const mid = H / 2, half = H / 2 - 10 * dpr;

  // 网格
  ctx.strokeStyle = '#F0F0F0'; ctx.lineWidth = 1;
  for (const f of [0.25, 0.5, 0.75]) {
    ctx.beginPath(); ctx.moveTo(0, H * f); ctx.lineTo(W, H * f); ctx.stroke();
  }
  ctx.strokeStyle = '#E0E0E0';
  ctx.beginPath(); ctx.moveTo(0, mid); ctx.lineTo(W, mid); ctx.stroke();

  // 时间刻度
  ctx.fillStyle = '#B0ADB3';
  ctx.font = (10 * dpr) + 'px Menlo, monospace';
  const step = Math.max(1, Math.round(duration / 6));
  for (let t = 0; t <= duration; t += step) {
    const x = (t / duration) * W;
    ctx.strokeStyle = '#F5F5F5';
    ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, H); ctx.stroke();
    ctx.fillText(t + 's', Math.min(x + 2, W - 22 * dpr), H - 3 * dpr);
  }

  // 纵轴刻度（±amp/2 与 0）
  ctx.fillStyle = '#C4C0C8';
  ctx.textAlign = 'right';
  for (const [frac, val] of [[0, amp], [0.5, 0], [1, -amp]]) {
    ctx.fillText(val.toFixed(0), W - 4 * dpr, H * frac + (frac === 0 ? 12 * dpr : 4 * dpr));
  }
  ctx.textAlign = 'left';

  // 波形：放大后 min-max 区域用填充表示强度，再描上沿
  const n = s.lo.length;
  const sx = W / Math.max(1, n - 1);
  ctx.beginPath();
  ctx.moveTo(0, mid - s.lo[0] / amp * half);
  for (let i = 1; i < n; i++) {
    ctx.lineTo(i * sx, mid - s.lo[i] / amp * half);
  }
  for (let i = n - 1; i >= 0; i--) {
    ctx.lineTo(i * sx, mid - s.hi[i] / amp * half);
  }
  ctx.closePath();
  ctx.fillStyle = s.color + '33';
  ctx.fill();

  ctx.strokeStyle = s.color;
  ctx.lineWidth = 1.1 * dpr;
  ctx.beginPath();
  for (let i = 0; i < n; i++) {
    const x = i * sx, y = mid - s.hi[i] / amp * half;
    i === 0 ? ctx.moveTo(x, y) : ctx.lineTo(x, y);
  }
  ctx.stroke();
}

function render(frame) {
  const st = frame.status || {};
  const parts = [];
  parts.push(`<b>raw</b> ${st.raw_packets} 包 · <b>result</b> ${st.result_packets} 包`);
  parts.push(`丢包 ${st.lost_raw}/${st.lost_result}`);
  const clip = st.clip_pct || 0;
  parts.push(`削顶 <span class="${clip > 5 ? 'warn' : ''}">${clip}%</span>`);
  if (st.sample_min !== null && st.sample_min !== undefined) {
    parts.push(`刻度 ${Math.round(st.sample_min)} ~ ${Math.round(st.sample_max)}`);
  }
  if (st.emotion !== null && st.emotion !== undefined) {
    parts.push(`情绪 <b>${st.emotion}</b> (q=${st.quality} art=${st.artifact})`);
  }
  if (st.age_s !== null) parts.push(`${st.age_s} 秒前收到数据`);
  parts.push(`采样 ${st.sample_rate} Hz · ${st.points} 点`);
  $stats.innerHTML = parts.join(' · ');

  if (!frame.series || !frame.series.length) {
    $waiting.style.display = 'flex';
    return;
  }
  $waiting.style.display = 'none';
  ensureCards(frame.series);

  const dur = frame.duration || 8;
  const byKey = {};
  for (const s of frame.series) byKey[s.key] = s;
  for (const c of cards) {
    const s = byKey[c.key];
    if (!s) continue;
    c.valueEl.textContent = s.key === 'full'
      ? `RMS ${s.rms} μV`
      : `RMS ${s.rms} μV · 峰值 ${s.peak} μV`;
    drawSeries(c, s, dur);
  }
}

// 轮询 /frame（比 SSE 简单，且天然背压：慢的时候自动跳过帧）
async function loop() {
  try {
    const r = await fetch('/frame', { cache: 'no-store' });
    const f = await r.json();
    render(f);
  } catch (e) {
    $stats.innerHTML = `<span class="warn">连接断开：${e}</span>`;
  }
  setTimeout(loop, 100);
}
loop();
</script>
</body>
</html>
"""


def make_handler(recv, ring, window_sec, cols):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass    # 不刷屏

        def do_GET(self):
            path = urlparse(self.path).path
            if path == "/" or path == "/index.html":
                body = HTML_PAGE.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif path == "/frame":
                # 前端可传 cols 覆盖（按实际画布宽度）
                qs = parse_qs(urlparse(self.path).query)
                c = cols
                if "cols" in qs:
                    try:
                        c = max(100, min(4000, int(qs["cols"][0])))
                    except Exception:
                        pass
                frame = build_frame(recv, ring, window_sec, c)
                body = json.dumps(frame, separators=(",", ":")).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(body)
            elif path == "/stats":
                body = json.dumps({
                    "raw": recv.count["raw"], "result": recv.count["result"],
                    "lost": recv.lost, "clip_total": recv.clip_total,
                    "sample_total": recv.sample_total,
                }).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(body)
            else:
                self.send_error(404)

    return Handler


def main():
    ap = argparse.ArgumentParser(description="G520 脑电实时频谱（浏览器版）")
    ap.add_argument("-p", "--port", type=int, default=9000, help="UDP 监听端口，默认 9000")
    ap.add_argument("-w", "--web", type=int, default=8000, help="网页端口，默认 8000")
    ap.add_argument("-d", "--dir", default="./bci_logs", help="落盘目录，默认 ./bci_logs")
    ap.add_argument("-W", "--window", type=float, default=8.0, help="显示窗口秒数，默认 8")
    ap.add_argument("--cols", type=int, default=1200, help="每帧降采样列数，默认 1200")
    ap.add_argument("--no-save", action="store_true", help="不落盘，只显示")
    args = ap.parse_args()

    cap = int(max(args.window, 12.0) * FS_DEFAULT) + FS_DEFAULT * 4
    ring = RingBuffer(cap)
    recv = Receiver(args.port, ring, "" if args.no_save else args.dir)
    recv.start()

    handler = make_handler(recv, ring, args.window, args.cols)
    server = ThreadingHTTPServer(("127.0.0.1", args.web), handler)

    print("=" * 60)
    print("UDP 监听   : 0.0.0.0:%d   （眼镜往这里推）" % args.port)
    print("网页地址   : http://127.0.0.1:%d" % args.web)
    print("显示窗口   : %.0f 秒" % args.window)
    print("落盘目录   : %s" % ("(关闭)" if args.no_save else os.path.abspath(args.dir)))
    print("=" * 60)
    print("提示：把 eeg_start 的 ip 改为本机局域网 IP、port 改为 %d" % args.port)

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        recv.stop()
        server.shutdown()
        print("\n已停止。")
        for k, v in recv.paths.items():
            print("  已保存 %-8s %s" % (k, v))


if __name__ == "__main__":
    main()
