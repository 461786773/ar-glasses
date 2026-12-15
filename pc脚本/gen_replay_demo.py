#!/usr/bin/env python3
"""生成一段「拟真」的脑电 + 情绪回放素材（.jsonl）。

## 为什么需要它

回放列表里的内置样本 `eeg_pad_demo.jsonl` 是 2026-12-05 的现场录制，但当时
固件还没输出情绪结果——373 条 `result` 全是 `valid=false`，情绪曲线恒为零，
看不出任何东西（见 `EegReplay` 的 KDoc）。

这个脚本按脑电的生理特征合成一段 4 分钟的静息态数据，**格式与固件真实上报的
UDP 包完全一致**（每行一个 JSON，字段同名同义，`raw` 与 `result` 按 500 ms /
1000 ms 的节奏交错），因此走的是 App 回放通道里同一条解析链路，不需要任何
「假数据」分支。

## 信号构成

单位为 μV，按 `0.2197 μV/格` 换算成 12 位 ADC 计数（满量程 ±450 μV）：

| 成分 | 说明 |
| --- | --- |
| 1/f 背景 | 0.3–45 Hz，谱斜率 f^-1.1，RMS 30 μV |
| α 节律 | 9.6–10.6 Hz，峰-峰 50–85 μV，纺锤包络；两段「睁眼」期间抑制到 25% |
| θ / β | 5–7 Hz、15–28 Hz 的小幅成分 |
| 漂移 | 0.008–0.093 Hz（呼吸 + 电极慢漂），±25 μV |
| 眨眼 | 每 9–21 s 一次，150–800 μV，上升 70 ms / 回落 250 ms，少量撞满量程削顶 |
| 肌电爆发 | 每 30–52 s 一次，20–48 Hz、40–110 μV，持续 0.3–0.6 s |
| 工频 | 50 Hz、3 μV（会被 0.1–45 Hz 带通滤掉，但原始值里如实存在） |

情绪**不是随机数**：由 α 包络（放松程度）+ 呼吸周期 + 0.035/0.068 Hz 的摆动推导，
再过 5 s 一阶平滑，所以曲线会跟着波形缓慢起伏，而不是锯齿抖动。

`valid=false` 按真实固件的行为构造（240 条里约 26 条，最长连续 7 s）：
* 肌电爆发期间（算法不输出，约 70% 概率）
* 一次电极调整造成的约 7 s 断流
* 零星 1–2 s 丢点

## 用法

```bash
python3 pc脚本/gen_replay_demo.py \
    --out g520-android/phone/src/main/assets/replay/eeg_demo_rest_alpha.jsonl \
    --preview /tmp/replay_preview.png
```

`--preview` 会画一张自检图（12 s 波形 + 全程情绪曲线 + 无效段标记），
只用于人工核对观感，不进仓库也不进 APK。
"""

import argparse
import json
import os
import time

import numpy as np

FS = 512                     # 与固件一致
PACKET = 256                 # 每包 256 点 = 500 ms
UV_PER_COUNT = 900.0 / 4096.0
COUNT_MIN, COUNT_MAX = -2048, 2047
DEVICE_IP = "192.168.14.168"


# ---------- 基础工具 ----------

def smooth_noise(n, fs, cutoff_hz, rng):
    """低通白噪声，均值 0、单位标准差，用来做慢包络。"""
    white = rng.standard_normal(n)
    spec = np.fft.rfft(white)
    freq = np.fft.rfftfreq(n, 1.0 / fs)
    spec[freq > cutoff_hz] = 0.0
    out = np.fft.irfft(spec, n)
    out -= out.mean()
    std = out.std()
    return out / std if std > 0 else out


def band_noise(n, fs, low_hz, high_hz, rng):
    """带限白噪声，均值 0、单位标准差。"""
    white = rng.standard_normal(n)
    spec = np.fft.rfft(white)
    freq = np.fft.rfftfreq(n, 1.0 / fs)
    spec[(freq < low_hz) | (freq > high_hz)] = 0.0
    out = np.fft.irfft(spec, n)
    out -= out.mean()
    std = out.std()
    return out / std if std > 0 else out


def pink_background(n, fs, rms_uv, rng):
    """1/f 背景：谱斜率 f^-1.1，限制在 0.3–45 Hz。"""
    white = rng.standard_normal(n)
    spec = np.fft.rfft(white)
    freq = np.fft.rfftfreq(n, 1.0 / fs)
    spec[0] = 0.0
    shape = np.zeros_like(freq)
    band = (freq >= 0.3) & (freq <= 45.0)
    shape[band] = freq[band] ** -1.1
    out = np.fft.irfft(spec * shape, n)
    out -= out.mean()
    return out / out.std() * rms_uv


def slow_wave(t, components):
    """若干个 (频率 Hz, 幅度 μV, 随机相位) 的正弦叠加。"""
    out = np.zeros_like(t)
    for freq, amp, phase in components:
        out += amp * np.sin(2 * np.pi * freq * t + phase)
    return out


# ---------- 各成分 ----------

def alpha_rhythm(t, rng):
    """α 节律 + 纺锤包络；返回 (信号, 0–1 的包络)。"""
    n = t.size

    # 包络：0.06 Hz 的慢起伏 × 0.25 Hz 的纺锤，再压到 0–1
    slow = 0.55 + 0.45 * np.tanh(smooth_noise(n, FS, 0.06, rng))
    spindle = 0.75 + 0.25 * smooth_noise(n, FS, 0.25, rng)
    env = np.clip(slow * spindle, 0.0, 1.0)

    # 两段「睁眼」：α 被抑制（闭眼静息态里很典型）
    for start_s, end_s, depth in ((52.0, 86.0, 0.25), (150.0, 178.0, 0.3)):
        lo, hi = int(start_s * FS), min(int(end_s * FS), n)
        ramp = min(int(2.0 * FS), max(1, (hi - lo) // 4))
        seg = np.full(hi - lo, depth)
        seg[:ramp] = np.linspace(1.0, depth, ramp)
        seg[-ramp:] = np.linspace(depth, 1.0, ramp)
        env[lo:hi] *= seg

    # 频率 9.6–10.6 Hz 缓慢游走，相位连续积分避免咔哒声
    freq = 10.1 + 0.45 * smooth_noise(n, FS, 0.05, rng)
    phase = 2 * np.pi * np.cumsum(freq) / FS
    # 闭眼静息态里 α 是主导节律：峰-峰 50–85 μV，明显盖过背景
    return env * 55.0 * np.sin(phase), env


def eye_blinks(t, rng):
    """眨眼：上升 70 ms、回落 250 ms 的双相脉冲，幅度 150–400 μV。

    其中约 1/4 幅值超过 450 μV，会在 ADC 上削顶成 ±2048——真实录制里
    同样能看到这种平顶（满量程 900 μV 跨对，眨眼很容易撞到）。
    """
    out = np.zeros_like(t)
    at = 6.0 + rng.exponential(14.0)
    while at < t[-1]:
        amp = rng.uniform(150.0, 400.0)
        if rng.random() < 0.25:
            amp *= rng.uniform(1.3, 2.0)
        if rng.random() < 0.2:
            amp = -amp * rng.uniform(0.2, 0.45)
        rel = t - at
        main = np.exp(-((rel - 0.07) / 0.06) ** 2)
        tail = 0.25 * np.exp(-((rel - 0.22) / 0.12) ** 2)
        out += amp * (main - tail)
        at += rng.uniform(9.0, 21.0)
    return out


def muscle_bursts(t, rng):
    """肌电/咀嚼爆发；返回 (信号, 爆发区间列表)。"""
    n = t.size
    hiss = band_noise(n, FS, 20.0, 48.0, rng)
    env = np.zeros(n)
    windows = []
    at = 18.0 + rng.exponential(30.0)
    while at < t[-1] - 2.0:
        width = rng.uniform(0.30, 0.60)
        amp = rng.uniform(40.0, 110.0)
        lo = int(at * FS)
        hi = min(int((at + width) * FS), n)
        if hi > lo:
            span = hi - lo
            shape = np.hanning(span)
            env[lo:hi] = np.maximum(env[lo:hi], amp * shape)
            windows.append((at, at + width))
        at += rng.uniform(30.0, 52.0)
    return env * hiss, windows


def electrode_drift(t, rng):
    """呼吸 + 电极慢漂，±15 μV 量级。"""
    return slow_wave(
        t,
        [
            (0.021, 9.0, rng.uniform(0, 2 * np.pi)),
            (0.047, 5.5, rng.uniform(0, 2 * np.pi)),
            (0.093, 2.5, rng.uniform(0, 2 * np.pi)),
            (0.008, 8.0, rng.uniform(0, 2 * np.pi)),
        ],
    )


# ---------- 情绪 ----------

def emotion_curve(t, alpha_env, rng):
    """由 α 包络推导情绪：放松（α 强）→ 分值高，叠加呼吸周期与极慢漂移。"""
    n = t.size
    # 呼吸/极慢漂移用 0.012 Hz 与 0.004 Hz 两条慢波
    breathing = 5.0 * np.sin(2 * np.pi * 0.012 * t + rng.uniform(0, 2 * np.pi))
    very_slow = 9.0 * smooth_noise(n, FS, 0.004, rng)
    # 0.03–0.07 Hz 的短周期起伏：真实算法在 30 秒窗口里也会有这种来回摆动，
    # 否则曲线在固定 0–100 坐标下会显得过于平直。
    wobble = slow_wave(
        t,
        [
            (0.035, 5.0, rng.uniform(0, 2 * np.pi)),
            (0.068, 3.0, rng.uniform(0, 2 * np.pi)),
        ],
    )
    # 有效值里再叠一点逐秒抖动：固件每包独立算一次，曲线不会像数学函数那么顺
    jitter = 1.2 * rng.standard_normal(n)
    raw = 35.0 + 52.0 * alpha_env + breathing + very_slow + wobble + jitter

    # 5 s 一阶平滑：与「算法按秒输出、内部还有平滑窗」的行为一致
    tau_s = 5.0
    alpha_coef = 1.0 / (tau_s * FS)
    out = np.empty_like(raw)
    acc = raw[0]
    for i in range(n):
        acc += (raw[i] - acc) * alpha_coef
        out[i] = acc

    # 断流期间曲线仍按 0 落点（产品决定 2026-12-04），但这里只负责给有效值
    return np.clip(out, 5.0, 95.0)


def valid_flags(duration_s, burst_windows, dropout, rng):
    """逐秒判定 result 是否有效，模拟固件「算不出就不发值」。"""
    valid = np.ones(duration_s, dtype=bool)

    for start_s, end_s in burst_windows:
        for sec in range(int(np.floor(start_s)), min(int(np.ceil(end_s)) + 1, duration_s)):
            if rng.random() < 0.7:
                valid[sec] = False

    lo, hi = int(dropout[0]), min(int(dropout[1]), duration_s)
    valid[lo:hi] = False

    for sec in range(duration_s):
        if rng.random() < 0.018:
            valid[sec] = False
            if sec + 1 < duration_s and rng.random() < 0.5:
                valid[sec + 1] = False
    return valid


# ---------- 组装 ----------

def build(duration_s, seed):
    rng = np.random.default_rng(seed)
    n = duration_s * FS
    t = np.arange(n) / FS

    bg = pink_background(n, FS, 30.0, rng)
    alpha, alpha_env = alpha_rhythm(t, rng)
    theta = 6.0 * np.sin(2 * np.pi * (5.4 + 0.3 * smooth_noise(n, FS, 0.05, rng)) * t)
    beta = 4.5 * band_noise(n, FS, 15.0, 28.0, rng)
    drift = electrode_drift(t, rng)
    blinks = eye_blinks(t, rng)
    emg, burst_windows = muscle_bursts(t, rng)
    line = 3.0 * np.sin(2 * np.pi * 50.0 * t + rng.uniform(0, 2 * np.pi))

    uv = bg + alpha + theta + beta + drift + blinks + emg + line

    counts = np.clip(np.round(uv / UV_PER_COUNT), COUNT_MIN, COUNT_MAX).astype(int)
    clipped = float(np.mean((counts <= COUNT_MIN) | (counts >= COUNT_MAX)))

    dropout = (97.0, 104.0)
    emotion = emotion_curve(t, alpha_env, rng)
    valid = valid_flags(duration_s, burst_windows, dropout, rng)

    return {
        "t": t,
        "counts": counts,
        "emotion": emotion,
        "valid": valid,
        "clipped": clipped,
    }


def write_jsonl(path, data, duration_s, stamp):
    counts = data["counts"]
    emotion = data["emotion"]
    valid = data["valid"]
    t = data["t"]

    base_epoch = stamp
    tick = 4_800_000
    seq_raw = 90_112
    seq_result = 5_204

    raw_frames = 0
    result_frames = 0
    valid_results = 0

    with open(path, "w", encoding="utf-8") as out:
        for sec in range(duration_s):
            for half in (0, 1):
                tick += 500
                start = (sec * 2 + half) * PACKET
                samples = counts[start:start + PACKET].tolist()
                packet = {
                    "recv": round(base_epoch + sec + (half + 1) * 0.5, 6),
                    "from": DEVICE_IP,
                    "rate": FS,
                    "samples": samples,
                    "seq": seq_raw,
                    "tick": tick,
                    "type": "raw",
                }
                out.write(json.dumps(packet, ensure_ascii=False, separators=(",", ":")) + "\n")
                seq_raw = (seq_raw + 1) & 0xFFFFFFFF
                raw_frames += 1

            idx = min(int((sec + 1) * FS), counts.size - 1)
            ok = bool(valid[sec])
            packet = {
                "recv": round(base_epoch + sec + 1.0, 6),
                "from": DEVICE_IP,
                "artifact": 0 if ok else None,
                "confidence": int(np.clip(82 + 6 * np.sin(sec / 9.0), 60, 96)) if ok else None,
                "emotion": int(round(float(emotion[idx]))) if ok else None,
                "quality": int(np.clip(198 + 14 * np.sin(sec / 23.0), 150, 220)),
                "seq": seq_result,
                "tick": tick,
                "type": "result",
                "valid": ok,
            }
            out.write(json.dumps(packet, ensure_ascii=False, separators=(",", ":")) + "\n")
            seq_result = (seq_result + 1) & 0xFFFFFFFF
            result_frames += 1
            if ok:
                valid_results += 1

    return raw_frames, result_frames, valid_results


def render_preview(path, data, duration_s):
    """自检图：12 s 波形（0.1–45 Hz 带通，与 App 同口径）+ 全程情绪曲线。"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    t = data["t"]
    counts = data["counts"]

    # 与 App 显示一致：0.1–45 Hz 零相位带通，再换算回 μV
    spec = np.fft.rfft(counts * UV_PER_COUNT)
    freq = np.fft.rfftfreq(counts.size, 1.0 / FS)
    spec[(freq < 0.1) | (freq > 45.0)] = 0.0
    shown = np.fft.irfft(spec, counts.size)

    start = int(20 * FS)
    span = int(12 * FS)

    fig, axes = plt.subplots(2, 1, figsize=(11, 6), gridspec_kw={"height_ratios": [2, 1.2]})
    ax = axes[0]
    ax.plot(t[start:start + span], shown[start:start + span], lw=0.8, color="#6750A4")
    ax.set_title("EEG 0.1-45 Hz band-pass (20-32 s), as the app draws it")
    ax.set_xlabel("time / s")
    ax.set_ylabel("uV")
    ax.grid(alpha=0.25)

    ax = axes[1]
    secs = np.arange(duration_s) + 1
    # 与 App 的落点规则一致：无效包记 0，所以直接画写进文件的值
    emo = [
        float(int(round(data["emotion"][min(int(s * FS), counts.size - 1)]))) if ok else 0.0
        for s, ok in zip(secs, data["valid"])
    ]
    ax.plot(secs, emo, lw=1.2, color="#6750A4")
    ax.set_title(
        f"emotion as written (valid {int(data['valid'].sum())}/{duration_s}, invalid -> 0)"
    )
    ax.set_ylim(0, 100)
    ax.set_xlabel("time / s")
    ax.set_ylabel("emotion")
    ax.grid(alpha=0.25)

    fig.tight_layout()
    fig.savefig(path, dpi=120)
    plt.close(fig)


def main():
    ap = argparse.ArgumentParser(description="生成拟真脑电 + 情绪回放素材")
    ap.add_argument("--out", required=True, help="输出的 .jsonl 路径")
    ap.add_argument("--duration", type=int, default=240, help="时长（秒），默认 240")
    ap.add_argument("--seed", type=int, default=20261210)
    ap.add_argument("--preview", default=None, help="自检图输出路径（PNG）")
    args = ap.parse_args()

    data = build(args.duration, args.seed)
    stamp = time.mktime(time.strptime("2026-12-10 23:30:00", "%Y-%m-%d %H:%M:%S"))
    raw_frames, result_frames, valid_results = write_jsonl(args.out, data, args.duration, stamp)

    size = os.path.getsize(args.out)
    print(f"输出：{args.out}")
    print(f"  时长 {args.duration} s · {size / 1024:.0f} KB")
    print(f"  {raw_frames} 帧波形 · {result_frames} 条情绪（有效 {valid_results}）")
    print(f"  削顶样本占比 {data['clipped'] * 100:.2f}%"
          f"（眨眼撞满量程，真实录制里同样存在）")

    if args.preview:
        render_preview(args.preview, data, args.duration)
        print(f"自检图：{args.preview}")


if __name__ == "__main__":
    main()
