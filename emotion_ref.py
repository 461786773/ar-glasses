#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
geely_eeg_v0.2.hex 中 emotion / confidence 算法的 Python 参考实现。

纯 Python，无第三方依赖。用途：
  1. 逐步骤复现固件里的每一步中间量（-v 打印全部中间值）
  2. 拿 logs4/ 的真实采样点回放，和固件实际输出的 emotion 对照
  3. 让你改一个常量就能看到 emotion 怎么变（做“假设分析”）

用法：
  python3 emotion_ref.py                 # 跑日志回放验证
  python3 emotion_ref.py -v              # 额外打印第 1 块的全部中间值
  python3 emotion_ref.py --gain 0.5      # 把采样增益乘 0.5 再看结果
  python3 emotion_ref.py --csv f.csv     # 指定 raw_frames csv
"""
import argparse
import csv
import math
import os
import statistics
import sys

# ---------------------------------------------------------------- 固件常量
# 全部来自 hex 文件里的字面量池，地址标注在右侧
K_SAMPLE = 0.9 / 2048.0      # 0x39E66666 @0x08004D74  采样归一化
MA_TAPS = 5                  # 0x0800505C movs r3,#5   5 点居中滑动平均
A_HP = 0.724413              # 0x3F397328 @0x0800515C  一阶高通系数
A_LP = 0.375515              # 0x3EC0438D @0x08005164  一阶低通系数
BINS = 50                    # 0x080051F8 cmp #0x32   直方图 50 个 bin
EPS_RANGE = 1e-12            # 0x2B8CBCCC @0x08005294  range 太小则 A=0

A_LO, A_MID, A_HI = -4.5, -3.8, -2.6      # 0x080050F2 / 0x080050EA / 0x080050EE
B_LO, B_MID, B_HI = 1e-5, 5e-5, 6e-4      # 0x08005112 / 0x0800510A / 0x0800510E

W_A = 0.8                    # 0x3F4CCCCD @0x0800511A
W_B = 0.2                    # 0x3E4CCCCD @0x0800511E
E_MIN, E_MAX = 30.0, 95.0    # 0x42BE0000 / 0x41F00000


# ---------------------------------------------------------------- 各步骤
def normalize(samples, gain=1.0):
    """步骤 1：int16 ADC 码 -> float。0x08004D04 ldrsh / 0x08004D20 vmul"""
    return [s * K_SAMPLE * gain for s in samples]


def moving_average(x, taps=MA_TAPS):
    """步骤 2：居中 5 点滑动平均，边界窗口自动缩小。0x08005320"""
    n = len(x)
    half = taps // 2
    out = []
    for i in range(n):
        lo, hi = max(0, i - half), min(n, i + half + 1)
        out.append(sum(x[lo:hi]) / (hi - lo))
    return out


def high_pass(x, a=A_HP):
    """步骤 3：一阶高通 y[n]=a*(y[n-1]+x[n]-x[n-1])。0x0800505E..0x080050A0"""
    if not x:
        return []
    y = [x[0]]
    for n in range(1, len(x)):
        y.append(a * (y[-1] + x[n] - x[n - 1]))
    return y


def low_pass(x, a=A_LP):
    """步骤 4：一阶低通 y[n]=y[n-1]+a*(x[n]-y[n-1])。0x080050A8..0x080050D8"""
    if not x:
        return []
    y = [x[0]]
    for n in range(1, len(x)):
        y.append(y[-1] + (x[n] - y[-1]) * a)
    return y


def feature_A(x, bins=BINS):
    """步骤 5：50-bin 幅度直方图的微分熵（自然对数）。返回 A = ln(w) - sum(p*ln p)。
    0x08005190。注意返回值是固件里的 -H，即 A。"""
    n = len(x)
    if n == 0:
        return 0.0
    lo, hi = min(x), max(x)
    rng = hi - lo
    if abs(rng) < EPS_RANGE:
        return 0.0                      # 0x080051E8 blt -> 直接跳过，A=0
    w = rng / bins
    counts = [0] * bins
    for v in x:
        k = int((v - lo) / w)           # 0x08005218 vcvt.s32：向零截断
        counts[min(bins - 1, max(0, k))] += 1
    H = 0.0
    for c in counts:
        if c <= 0:
            continue
        p = c / n
        u = p / w
        if u > 1e-12:                   # 0x0800526C
            H += p * math.log(u)        # 0x08005274 logf
    return -H


def feature_B(x):
    """步骤 6：同一段信号的方差（总体方差，除以 n）。0x080053AC"""
    n = len(x)
    if n <= 1:
        return 0.0
    mean = sum(x) / n
    return sum((v - mean) ** 2 for v in x) / n


def remap(v, lo, mid, hi):
    """步骤 7：三段线性映射 + 量化到 0.01。0x080052A0

    v<=lo -> 25 ；v==mid -> 60（从上方靠近）或 75（从下方靠近）；v>=hi -> 110
    """
    v = max(lo, min(hi, v))                       # 0x080052A8 / 0x080052B6
    if v < mid:                                   # 0x080052C8 blt
        r = 25.0 + 50.0 * (v - lo) / (mid - lo)   # 0x080052E0..0x080052F0
    else:
        r = 60.0 + 50.0 * (v - mid) / (hi - mid)  # 0x080052CA..0x080052DA
    return math.floor(0.5 + 100.0 * r) / 100.0    # 0x080052F4..0x0800530C


def emotion(samples, gain=1.0, verbose=False):
    """完整链路。返回 (emotion, 中间量 dict)。0x08005050"""
    x = normalize(samples, gain)
    ma = moving_average(x)
    hp = high_pass(ma)
    lp = low_pass(hp)
    A = feature_A(lp)
    B = feature_B(lp)
    Aq = remap(A, A_LO, A_MID, A_HI)
    Bq = remap(B, B_LO, B_MID, B_HI)
    mix = W_A * Aq + W_B * Bq
    e = min(E_MAX, max(E_MIN, mix))               # 0x08005132 / 0x08005140
    out = int(e)                                  # 0x0800514C vcvt.u32.f32
    dbg = dict(x=x, ma=ma, hp=hp, lp=lp, A=A, B=B, Aq=Aq, Bq=Bq, mix=mix, e=e)
    return out, dbg


def confidence(e):
    """0x08004AA8。注意：它只吃 emotion，不看信号。"""
    e = int(e)
    if e < 70:
        return 50
    if e >= 98:
        return 100
    # sdiv 向零取整；这里 (50*e-3486) 恒为正，等价于向下取整
    return 50 + int((50 * e - 3486) / 28)


# ---------------------------------------------------------------- 回放验证
def load_frames(path):
    """把 raw_frames csv 里的 samples 数组按包顺序拼起来"""
    out = []
    with open(path, newline='') as f:
        for row in csv.DictReader(f):
            s = row['samples'].strip().strip('[]')
            out += [int(v) for v in s.split(',') if v.strip()]
    return out


def load_results(path):
    with open(path, newline='') as f:
        return [r for r in csv.DictReader(f) if r.get('emotion')]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--csv', default='logs4/bci_raw_frames_20261203_150353.csv')
    ap.add_argument('--result', default='logs4/bci_result_20261203_150353.csv')
    ap.add_argument('--gain', type=float, default=1.0)
    ap.add_argument('-v', '--verbose', action='store_true')
    ap.add_argument('--blocks', type=int, default=0, help='只算前 N 块')
    args = ap.parse_args()

    # 1) confidence 关系：日志里 emotion -> confidence 是否 100% 由公式决定
    if os.path.exists(args.result):
        rec = load_results(args.result)
        bad = [(r['emotion'], r['confidence']) for r in rec
               if confidence(int(r['emotion'])) != int(r['confidence'])]
        print("[confidence] 日志 %d 组，公式不符 %d 组" % (len(rec), len(bad)))

    if not os.path.exists(args.csv):
        print("[!] 找不到 %s，跳过回放" % args.csv)
        return 0

    # 2) emotion 回放
    samples = load_frames(args.csv)
    nblocks = len(samples) // 512
    if args.blocks:
        nblocks = min(nblocks, args.blocks)
    print("[回放] 采样点 %d，切成 %d 块（每块 512 点 = 512 Hz 下 1 秒）"
          % (len(samples), nblocks))

    sims = []
    for i in range(nblocks):
        e, dbg = emotion(samples[i * 512:(i + 1) * 512], gain=args.gain)
        sims.append(e)
        if args.verbose and i == 0:
            print("\n--- 第 1 块全部中间量 ---")
            lp = dbg['lp']
            print("  输入前 8 个 ADC 码      :", samples[:8])
            print("  归一化后 x[0:4]         : %s" % ['%.6f' % v for v in dbg['x'][:4]])
            print("  5 点滑动平均 ma[0:4]    : %s" % ['%.6f' % v for v in dbg['ma'][:4]])
            print("  高通后 hp[0:4]          : %s" % ['%.6f' % v for v in dbg['hp'][:4]])
            print("  低通后 lp[0:4]          : %s" % ['%.6f' % v for v in dbg['lp'][:4]])
            print("  lp 的 min / max / range : %.6f / %.6f / %.6f"
                  % (min(lp), max(lp), max(lp) - min(lp)))
            print("  bin 宽度 w = range/50   : %.6f   (ln w = %.3f)"
                  % ((max(lp) - min(lp)) / 50, math.log((max(lp) - min(lp)) / 50)
                     if max(lp) > min(lp) else float('nan')))
            print("  特征 A（微分熵，nat）   : %.4f" % dbg['A'])
            print("  特征 B（方差）          : %.3e" % dbg['B'])
            print("  A' = remap(A)           : %.2f  (窗口 %.2f / %.2f / %.2f)"
                  % (dbg['Aq'], A_LO, A_MID, A_HI))
            print("  B' = remap(B)           : %.2f  (窗口 %g / %g / %g)"
                  % (dbg['Bq'], B_LO, B_MID, B_HI))
            print("  0.8*A' + 0.2*B'         : %.2f" % dbg['mix'])
            print("  clamp(30,95) -> uint8   : %d" % e)

    hist = {}
    for e in sims:
        hist[e] = hist.get(e, 0) + 1
    print("[回放] emotion 分布:", dict(sorted(hist.items())))
    sat = sum(1 for e in sims if e == 95)
    print("[回放] 饱和在 95 的比例: %.1f%%   饱和在 30 的比例: %.1f%%"
          % (100.0 * sat / max(1, len(sims)),
             100.0 * sum(1 for e in sims if e == 30) / max(1, len(sims))))
    if sims:
        print("[回放] mean=%.2f min=%d max=%d"
              % (sum(sims) / len(sims), min(sims), max(sims)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
