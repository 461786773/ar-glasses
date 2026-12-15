# -*- coding: utf-8 -*-
"""导出 PC 版 17 维指标，供端侧 QcMetrics 做逐维对比（S1 一致性实验）。

用法:
  python tools/dump_metrics_reference.py --src <照片目录> --out metrics_ref.jsonl
  python tools/dump_metrics_reference.py --src <照片目录> --reduced 1   # 全尺寸解码后 resize

输出每行一个 JSON：
  {"file": "IMG_0001.jpg", "size_bytes": 5234123,
   "source_w": 1152, "source_h": 864,
   "metrics": {"grad95": ..., "lap_var": ..., ...}}

对比方式:
1. 同一批照片在 Pad 上跑 Kotlin 的 QcMetrics，导出同样字段；
2. 逐维计算均值偏差 / 分位偏差；
3. 偏差 > 10%（均值）或 > 15%（分位）时，先查解码方式，再决定是否重标阈值。
"""
import os
import sys
import json
import argparse

import cv2
import numpy as np

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, HERE)

import qc  # noqa: E402

REDUCED = {
    1: cv2.IMREAD_COLOR,
    2: cv2.IMREAD_REDUCED_COLOR_2,
    4: cv2.IMREAD_REDUCED_COLOR_4,
    8: cv2.IMREAD_REDUCED_COLOR_8,
}

EXTS = (".jpg", ".jpeg", ".png")


def reference_row(path, reduced):
    buf = np.fromfile(path, np.uint8)
    img = cv2.imdecode(buf, REDUCED[reduced])
    if img is None:
        return None
    oh, ow = img.shape[:2]
    s = qc.LONG_EDGE / max(oh, ow)
    if s < 1:
        img = cv2.resize(img, (int(ow * s), int(oh * s)), interpolation=cv2.INTER_AREA)
    row = qc.metrics_from_bgr(
        img, ow, oh, os.path.getsize(path), os.path.basename(path)
    )
    return {
        "file": row["file"],
        "size_bytes": os.path.getsize(path),
        "source_w": ow,
        "source_h": oh,
        "metrics": {k: float(row[k]) for k in qc.METRIC_KEYS},
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", default=os.path.join(HERE, "tools", "metrics_ref.jsonl"))
    ap.add_argument("--reduced", type=int, default=4, choices=sorted(REDUCED))
    args = ap.parse_args()

    files = sorted(
        f for f in os.listdir(args.src) if f.lower().endswith(EXTS)
    )
    if not files:
        raise SystemExit("目录里没有 jpg/jpeg/png")

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    n = 0
    with open(args.out, "w", encoding="utf-8") as fp:
        for name in files:
            row = reference_row(os.path.join(args.src, name), args.reduced)
            if row is None:
                print(f"[跳过] 解码失败: {name}")
                continue
            fp.write(json.dumps(row, ensure_ascii=False) + "\n")
            n += 1
    print(f"[完成] {n} 张 → {args.out} (reduced={args.reduced})")


if __name__ == "__main__":
    main()
