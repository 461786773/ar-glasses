# -*- coding: utf-8 -*-
"""阶段1: 图像质量删选（零模型经典指标 + 规则判废）
指标统一在长边800缩放后计算, JPEG 采用 DCT 域 1/4 解码加速。
"""
import os
import cv2
import numpy as np
from concurrent.futures import ProcessPoolExecutor

LONG_EDGE = 800

# 17 维指标的固定顺序（训练/推理/CSV 必须共用，避免 dict 顺序漂移）
METRIC_KEYS = [
    "grad95", "lap_var", "tenengrad", "mean_l", "std_l", "over", "under",
    "entropy", "edges", "texture", "colorfulness", "noise_ratio", "aniso",
    "block_med", "sharp_frac", "fine", "bpp",
]
# 正值、重尾分布的指标，融合前做 log1p
METRIC_LOG_KEYS = {
    "grad95", "lap_var", "tenengrad", "texture", "colorfulness",
    "noise_ratio", "aniso", "block_med", "fine", "bpp",
}

# 判废阈值（已按 1/4 DCT 解码校准: lap_var×0.64, texture×0.78, grad95×0.96;
# 若改用全尺寸解码, 需换回 lap=50/texture=5/grad95=25/review 60,100）
THRESHOLDS = dict(
    grad95=24.0, lap=32.0,          # 模糊
    mean_lo=50.0, mean_hi=200.0,    # 曝光
    over=0.01,                      # 过曝溢出比
    edges=0.005, texture=4.0,       # 遮挡/纯色
    entropy=5.0, std_low=15.0,      # 低信息量
    noise=0.8, std_cap=25.0,        # 噪声伪清晰
    aniso=12.0, aniso_bm=130.0,     # 方向性运动模糊(梯度能量比+分块清晰度)
    review_grad95=57.0, review_lap=64.0,
)


def metrics_from_bgr(img, ow, oh, filesize, name=""):
    """在已缩放到长边 800 的 BGR 图上计算 17 维指标。

    ow/oh 为缩放前（1/4 DCT 解码）的宽高；生产约定 bpp=filesize/(ow*oh)。
    训练时传入增强后的图 + 原图 filesize/ow/oh，可得到与生产一致的指标。
    """
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)

    lap = cv2.Laplacian(gray, cv2.CV_32F)
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1)
    mag = cv2.magnitude(gx, gy)
    Ex, Ey = float(np.mean(gx * gx)), float(np.mean(gy * gy))
    aniso = max(Ex, Ey) / max(min(Ex, Ey), 1e-6)
    hh, ww = mag.shape
    bs = [float(np.percentile(mag[by * hh // 4:(by + 1) * hh // 4,
                                bx * ww // 4:(bx + 1) * ww // 4], 95))
          for by in range(4) for bx in range(4)]
    block_med = float(np.median(bs))
    sharp_frac = float((np.array(bs) >= 40).mean())
    fine = float(lap.var()) / max(float(np.percentile(mag, 95)) ** 2, 1e-6)

    hist = cv2.calcHist([gray], [0], None, [256], [0, 256]).ravel()
    n = hist.sum()
    idx = np.arange(256, dtype=np.float32)
    mean_l = float((hist * idx).sum() / n)
    std_l = float(np.sqrt((hist * (idx - mean_l) ** 2).sum() / n))
    p = hist / n

    b, g, r = (img[..., i].astype(np.float32) for i in range(3))
    rg = r - g
    yb = 0.5 * (r + g) - b
    texture = float(np.mean(np.abs(lap)))

    return dict(
        file=name,
        grad95=float(np.percentile(mag, 95)),
        lap_var=float(lap.var()),
        tenengrad=float(np.mean(mag * mag)),
        mean_l=mean_l, std_l=std_l,
        over=float(hist[250:].sum() / n),
        under=float(hist[:11].sum() / n),
        entropy=float(-(p[p > 0] * np.log2(p[p > 0])).sum()),
        edges=float((cv2.Canny(gray, 50, 150) > 0).mean()),
        texture=texture,
        colorfulness=float(np.sqrt(rg.var() + yb.var())
                           + 0.3 * np.sqrt(rg.mean() ** 2 + yb.mean() ** 2)),
        noise_ratio=texture / max(std_l, 1e-6),
        aniso=aniso, block_med=block_med, sharp_frac=sharp_frac, fine=fine,
        bpp=filesize / (ow * oh),
    )


def metrics(path):
    buf = np.fromfile(path, np.uint8)
    img = cv2.imdecode(buf, cv2.IMREAD_REDUCED_COLOR_4)
    if img is None:
        return None
    oh, ow = img.shape[:2]
    s = LONG_EDGE / max(oh, ow)
    if s < 1:
        img = cv2.resize(img, (int(ow * s), int(oh * s)), interpolation=cv2.INTER_AREA)
    return metrics_from_bgr(img, ow, oh, os.path.getsize(path), os.path.basename(path))


def metric_vector(row):
    """按 METRIC_KEYS 固定顺序把一行指标转成 float32[17]。"""
    return np.array([float(row[k]) for k in METRIC_KEYS], dtype=np.float32)


def verdict(m, T=None):
    """返回 (verdict, reasons)。规则与调研报告第五节一致。"""
    T = T or THRESHOLDS
    reasons = []
    if m["grad95"] < T["grad95"] or m["lap_var"] < T["lap"]:
        reasons.append("模糊")
    if m["mean_l"] < T["mean_lo"] or m["mean_l"] > T["mean_hi"]:
        reasons.append("曝光")
    if m["over"] > T["over"]:
        reasons.append("过曝")
    if m["edges"] < T["edges"] and m["texture"] < T["texture"]:
        reasons.append("遮挡/纯色")
    if m["entropy"] < T["entropy"] and m["std_l"] < T["std_low"]:
        reasons.append("低信息量")
    if m["std_l"] > 0 and m["noise_ratio"] > T["noise"] and m["std_l"] < T["std_cap"]:
        reasons.append("噪声伪清晰")
    if m.get("aniso", 1) > T["aniso"] and m.get("block_med", 999) < T["aniso_bm"]:
        reasons.append("方向性运动模糊")
    if reasons:
        return "reject", reasons
    if m["grad95"] < T["review_grad95"] or m["lap_var"] < T["review_lap"]:
        return "review", ["轻度模糊嫌疑"]
    return "keep", []


def _init():
    cv2.setNumThreads(1)


def run_qc(files, workers=8):
    if workers > 1:
        with ProcessPoolExecutor(max_workers=workers, initializer=_init) as ex:
            rows = [r for r in ex.map(metrics, files, chunksize=4) if r]
    else:
        _init()
        rows = [r for r in (metrics(f) for f in files) if r]
    for r in rows:
        v, reasons = verdict(r)
        r["verdict"], r["reasons"] = v, reasons
    return rows
