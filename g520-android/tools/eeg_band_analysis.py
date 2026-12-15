#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
脑电频带分解分析工具（离线，不依赖 App）

用法：
    python3 eeg_band_analysis.py <bci_raw_frames_*.csv> [--start 秒] [--dur 秒] [--out 目录]

输入：bci_udp_receiver.py 生成的 bci_raw_frames_*.csv
      列：recv_time,seq,tick,rate,sample_count,samples
      samples 是 JSON 数组，每点一个 12 位 ADC 刻度（-2048 ~ 2047）

输出：
    <out>/band_summary.csv     各频带 RMS / 峰峰值（逐窗口）
    <out>/band_wave.csv        选定区间的逐点波形（原始 + 各频带）
    <out>/band_chart.svg       四面板分解图（浏览器可开）

设计要点
--------
1. 0.1–45 Hz 是临床标准脑电带宽，天然避开工频 50 Hz。
2. **窗口长度决定能滤到的低频**：
   FFT 的频率分辨率 = 1/窗口秒数。想分辨 0.1 Hz，窗口需 ≥ 10 秒。
   用 1 秒窗口做 0.1–45 Hz 滤波，等效于只做了 1–45 Hz，δ/θ 会失真。
3. 因此默认用 10 秒窗口做全带滤波，再从结果里截取要显示的秒数。
4. 电压换算：μV = 刻度 × 0.2197265625
   （1.8V 总跨度 ÷ 前置增益 2000 ÷ 4096 格）
"""

import argparse
import csv
import json
import math
import os
import sys

import numpy as np

FS = 512                      # 采样率 Hz
UV_PER_COUNT = 0.2197265625   # 每刻度微伏

BANDS = [
    ("delta", 0.5, 4.0),
    ("theta", 4.0, 8.0),
    ("alpha", 8.0, 13.0),
    ("beta", 13.0, 30.0),
    ("gamma", 31.0, 45.0),
]
FULL_BAND = ("full", 0.1, 45.0)


def load_frames(path):
    """读取 raw frames，返回 (tick 数组, 采样数组, 采样率)"""
    ticks, samples = [], []
    rate = FS
    with open(path, newline="") as fh:
        for row in csv.DictReader(fh):
            ticks.append(int(row["tick"]))
            samples.extend(json.loads(row["samples"]))
            if row.get("rate"):
                rate = int(row["rate"])
    return np.array(ticks, dtype=np.int64), np.array(samples, dtype=float), rate


def bandpass(seg, lo, hi, fs=FS):
    """
    频域硬截断带通（FFT 版）。

    对整段做 FFT，把 [lo, hi) 之外的频率清零，再反变换。
    优点：实现简单、零相位（不会引入延迟）。
    缺点：边界有吉布斯振铃，且窗口越长低频越准。
    """
    x = seg - seg.mean()
    sp = np.fft.rfft(x)
    f = np.fft.rfftfreq(len(x), 1.0 / fs)
    sp[~((f >= lo) & (f < hi))] = 0.0
    return np.fft.irfft(sp, len(x))


def rms(v):
    return float(np.sqrt((v ** 2).mean()))


def to_uv(v):
    return v * UV_PER_COUNT


def analyze_windows(samples, ticks, window_sec=10.0, step_sec=5.0, fs=FS):
    """
    逐窗口统计各频带。窗口需足够长才能分辨低频（见模块文档）。
    """
    W = int(window_sec * fs)
    step = int(step_sec * fs)
    rows = []
    for i in range(0, len(samples) - W + 1, step):
        seg = samples[i:i + W]
        rec = {
            "t_sec": round(i / fs, 2),
            "clip_pct": round(100 * float(np.mean(np.abs(seg) >= 2040)), 2),
        }
        full = bandpass(seg, FULL_BAND[1], FULL_BAND[2], fs)
        rec["full_rms_uv"] = round(rms(to_uv(full)), 2)
        for name, lo, hi in BANDS:
            v = bandpass(seg, lo, hi, fs)
            rec[f"{name}_rms_uv"] = round(rms(to_uv(v)), 2)
        # α/γ 比值：判断高频是否被伪迹污染（健康 > 5）
        rec["alpha_over_gamma"] = round(
            rec["alpha_rms_uv"] / max(rec["gamma_rms_uv"], 1e-9), 2
        )
        rows.append(rec)
    return rows


def write_waves(path, samples, ticks, start_sec, dur_sec, fs=FS):
    """导出选定区间：原始 + 各频带，逐点，单位 μV"""
    i0 = int(start_sec * fs)
    n = int(dur_sec * fs)
    # 取 10 秒上下文，保证低频滤波准确
    ctx0 = max(0, i0 - 10 * fs // 2)
    ctx1 = min(len(samples), i0 + n + 10 * fs // 2)
    seg = samples[ctx0:ctx1]
    offset = i0 - ctx0

    full = to_uv(bandpass(seg, *FULL_BAND[1:]))
    waves = {name: to_uv(bandpass(seg, lo, hi)) for name, lo, hi in BANDS}

    with open(path, "w", newline="") as fh:
        w = csv.writer(fh)
        header = ["t_sec", "raw_uv", "full_uv"] + [f"{n_}_uv" for n_, _, _ in BANDS]
        w.writerow(header)
        for k in range(n):
            idx = offset + k
            if idx < 0 or idx >= len(seg):
                continue
            row = [
                round(k / fs, 4),
                round(samples[i0 + k] * UV_PER_COUNT, 2),
                round(float(full[idx]), 2),
            ]
            for name, _, _ in BANDS:
                row.append(round(float(waves[name][idx]), 2))
            w.writerow(row)


def write_chart(path, waves_path, start_sec, dur_sec):
    """四面板 SVG：全带 + α + β + γ"""
    rows = list(csv.DictReader(open(waves_path)))
    if not rows:
        print("无波形数据，跳过绘图")
        return
    t = np.array([float(r["t_sec"]) for r in rows])
    series = [
        ("① 0.1–45 Hz 全带（临床标准带宽）", "full_uv", "#5E35B1", -800, 800),
        ("② α 波  8–13 Hz（放松 / 闭眼）", "alpha_uv", "#00897B", -350, 350),
        ("③ β 波  13–30 Hz（警觉 / 思考）", "beta_uv", "#1E88E5", -400, 400),
        ("④ γ 波  31–45 Hz（易受肌电干扰）", "gamma_uv", "#EF6C00", -300, 300),
    ]
    W, H = 1500, 1000
    PL, PR, PT = 95, 35, 50
    PW = W - PL - PR
    h = 200
    out = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" '
        f'viewBox="0 0 {W} {H}">',
        '<rect width="100%" height="100%" fill="#fff"/>',
        '<style>text{font-family:-apple-system,"PingFang SC",sans-serif}</style>',
    ]
    y = PT + 30
    for title, key, color, ymin, ymax in series:
        vals = np.array([float(r[key]) for r in rows])
        out.append(f'<text x="{PL}" y="{y-26}" font-size="17" font-weight="600" '
                   f'fill="#1D1B20">{title}</text>')
        out.append(f'<text x="{PL}" y="{y-8}" font-size="12" fill="#666">'
                   f'RMS {rms(vals):.0f} μV · 范围 {vals.min():.0f} ~ {vals.max():.0f} μV</text>')
        for gv in np.linspace(ymin, ymax, 5):
            gy = y + h - (gv - ymin) / (ymax - ymin) * h
            out.append(f'<line x1="{PL}" y1="{gy:.1f}" x2="{PL+PW}" y2="{gy:.1f}" stroke="#EFEFEF"/>')
            out.append(f'<text x="{PL-8}" y="{gy+4:.1f}" font-size="11" fill="#999" '
                       f'text-anchor="end">{gv:.0f}</text>')
        step = max(1, len(vals) // 4500)
        pts = " ".join(
            f"{PL+tt/dur_sec*PW:.1f},{y+h-(min(max(v,ymin),ymax)-ymin)/(ymax-ymin)*h:.1f}"
            for tt, v in zip(t, vals) if True
        ) if False else " ".join(
            f"{PL+t[i]/dur_sec*PW:.1f},{y+h-(min(max(vals[i],ymin),ymax)-ymin)/(ymax-ymin)*h:.1f}"
            for i in range(0, len(vals), step)
        )
        out.append(f'<polyline points="{pts}" fill="none" stroke="{color}" stroke-width="0.8"/>')
        for s in range(0, int(dur_sec) + 1, max(1, int(dur_sec / 4))):
            sx = PL + s / dur_sec * PW
            out.append(f'<line x1="{sx:.1f}" y1="{y+h}" x2="{sx:.1f}" y2="{y+h+5}" stroke="#AAA"/>')
            out.append(f'<text x="{sx:.1f}" y="{y+h+20}" font-size="11" fill="#777" '
                       f'text-anchor="middle">{s}s</text>')
        y += h + 90
    out.append("</svg>")
    open(path, "w").write("\n".join(out))


def main():
    ap = argparse.ArgumentParser(description="脑电频带分解（0.1-45Hz + α/β/γ）")
    ap.add_argument("input", help="bci_raw_frames_*.csv")
    ap.add_argument("--start", type=float, default=0.0, help="绘图起点（秒）")
    ap.add_argument("--dur", type=float, default=8.0, help="绘图时长（秒）")
    ap.add_argument("--out", default="./band_out", help="输出目录")
    args = ap.parse_args()

    if not os.path.isfile(args.input):
        sys.exit("找不到输入文件：%s" % args.input)
    os.makedirs(args.out, exist_ok=True)

    ticks, samples, rate = load_frames(args.input)
    dur = len(samples) / rate
    print("载入 %d 点 = %.1f 秒，采样率 %d Hz" % (len(samples), dur, rate))

    # 1) 逐窗口统计
    rows = analyze_windows(samples, ticks)
    summary = os.path.join(args.out, "band_summary.csv")
    if rows:
        with open(summary, "w", newline="") as fh:
            w = csv.DictWriter(fh, fieldnames=list(rows[0].keys()))
            w.writeheader()
            w.writerows(rows)
        print("\n=== 各频带 RMS（中位数，μV）===")
        for key in ("full_rms_uv", "delta_rms_uv", "theta_rms_uv",
                    "alpha_rms_uv", "beta_rms_uv", "gamma_rms_uv"):
            vals = [r[key] for r in rows]
            print("  %-16s %7.1f  (范围 %.1f ~ %.1f)" % (
                key.replace("_rms_uv", ""), float(np.median(vals)), min(vals), max(vals)))
        ag = [r["alpha_over_gamma"] for r in rows]
        print("  α/γ 比值中位 %.2f  （健康应 > 5；偏低说明高频被伪迹污染）"
              % float(np.median(ag)))
        clip = [r["clip_pct"] for r in rows]
        print("  削顶比例中位 %.1f%%" % float(np.median(clip)))
        print("\n窗口统计 →", summary)

    # 2) 波形导出
    waves = os.path.join(args.out, "band_wave.csv")
    write_waves(waves, samples, ticks, args.start, args.dur, rate)
    print("逐点波形 →", waves)

    # 3) 图
    chart = os.path.join(args.out, "band_chart.svg")
    write_chart(chart, waves, args.start, args.dur)
    print("分解图   →", chart, "（浏览器可直接打开）")


if __name__ == "__main__":
    main()
