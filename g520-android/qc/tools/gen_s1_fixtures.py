# -*- coding: utf-8 -*-
"""生成 S1 指标一致性测试的 fixture（供 :qc 的 JVM 单测使用）。

## 这一步在验证什么

只验证一件事：**Kotlin 的 17 维指标实现与 Python 的 `qc.metrics_from_bgr` 等价**。

做法是「同一份像素喂两边」：脚本把 Python 侧最终送去算指标的那张 800 长边图
（1/4 DCT 解码 + INTER_AREA 缩放后的结果）原样落成 PNG，单测再用它去跑 Kotlin
的 `QcMetrics`。PNG 是无损的，所以两边输入逐像素相同，任何差异都只可能来自算法本身。

## 这一步不验证什么

**不验证解码路径**。Android 的 `BitmapFactory(inSampleSize=4)` 与 OpenCV 的
`IMREAD_REDUCED_COLOR_4` 都是 DCT 域降采样，路径一致，但 JVM 单测里用
`javax.imageio` 复制不了这个行为，因此「解码后像素是否相同」只能在真机上验一次。
本脚本把 `source_w/source_h`（降采样后的宽高，bpp 的分母）一并写进 fixture，
单测直接注入，绕开解码。

## 用法

    python3 qc/tools/gen_s1_fixtures.py --src ../../g520-photos-20261204 --limit 8

产物：
    qc/src/test/resources/s1/index.json     每张图的期望指标
    qc/src/test/resources/s1/*.rgb.gz       R,G,B 交错裸像素，gzip 压缩

## 为什么是裸像素而不是 PNG

Android 单测的编译类路径里没有 `java.awt`，`javax.imageio` 用不了（`BitmapFactory`
又只有真机有）。gzip + 裸像素只依赖 `java.base`，而且**逐字节精确**：不存在任何
编解码器差异，比较的就是算法本身。
"""
import os
import sys
import gzip
import json
import argparse

import cv2
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(os.path.dirname(os.path.dirname(HERE)))
sys.path.insert(0, os.path.join(REPO, "photo_qc_D"))

import qc  # noqa: E402

EXTS = (".jpg", ".jpeg", ".png")


def prepare(path):
    """复刻 qc.metrics()：1/4 DCT 解码 → 长边 800（INTER_AREA）。"""
    buf = np.fromfile(path, np.uint8)
    bgr = cv2.imdecode(buf, cv2.IMREAD_REDUCED_COLOR_4)
    if bgr is None:
        return None
    oh, ow = bgr.shape[:2]
    s = qc.LONG_EDGE / max(oh, ow)
    if s < 1:
        bgr = cv2.resize(bgr, (int(ow * s), int(oh * s)), interpolation=cv2.INTER_AREA)
    return bgr, ow, oh


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True)
    ap.add_argument("--out", default=os.path.join(
        REPO, "g520-android", "qc", "src", "test", "resources", "s1"))
    ap.add_argument("--limit", type=int, default=8)
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    names = sorted(n for n in os.listdir(args.src) if n.lower().endswith(EXTS))
    if not names:
        raise SystemExit(f"{args.src} 里没有图片")
    # 均匀抽样，避免只取到连拍里高度相似的几张
    if len(names) > args.limit:
        step = len(names) / args.limit
        names = [names[int(i * step)] for i in range(args.limit)]

    entries = []
    for name in names:
        src = os.path.join(args.src, name)
        prepared = prepare(src)
        if prepared is None:
            print(f"[跳过] 解码失败 {name}")
            continue
        bgr, ow, oh = prepared
        size = os.path.getsize(src)
        row = qc.metrics_from_bgr(bgr, ow, oh, size, name)

        png_name = os.path.splitext(name)[0] + ".rgb.gz"
        png_path = os.path.join(args.out, png_name)
        # cv2 是 BGR，端侧 RgbImage 是 R,G,B 交错，必须翻通道，否则指标全错
        rgb = np.ascontiguousarray(bgr[:, :, ::-1])
        with gzip.open(png_path, "wb", compresslevel=9) as fp:
            fp.write(rgb.tobytes())

        # 回读校验：gzip 必须无损，否则 fixture 和期望值就对不上了
        with gzip.open(png_path, "rb") as fp:
            back = np.frombuffer(fp.read(), np.uint8).reshape(rgb.shape)
        if not np.array_equal(back, rgb):
            raise SystemExit(f"fixture 回读像素不一致: {png_name}")

        entries.append({
            "file": png_name,
            "source_name": name,
            "source_w": int(ow),
            "source_h": int(oh),
            "size_bytes": int(size),
            "width": int(bgr.shape[1]),
            "height": int(bgr.shape[0]),
            "metrics": {k: float(row[k]) for k in qc.METRIC_KEYS},
            # 阶段 1（零模型）判定：端侧必须逐张逐原因一致
            "verdict": qc.verdict(row)[0],
            "reasons": list(qc.verdict(row)[1]),
        })
        print(f"[ok] {name}  {bgr.shape[1]}x{bgr.shape[0]}  "
              f"fixture={os.path.getsize(png_path)/1024:.0f}KB")

    index = {
        "schema": "g520.qc.s1/v1",
        "long_edge": qc.LONG_EDGE,
        "python": {"cv2": cv2.__version__, "numpy": np.__version__},
        "entries": entries,
    }
    index_path = os.path.join(args.out, "index.json")
    with open(index_path, "w", encoding="utf-8") as fp:
        json.dump(index, fp, ensure_ascii=False, indent=1)
    total = sum(os.path.getsize(os.path.join(args.out, e["file"])) for e in entries)
    print(f"[完成] {len(entries)} 张，fixture 共 {total/1024/1024:.1f} MB → {args.out}")


if __name__ == "__main__":
    main()
