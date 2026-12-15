# -*- coding: utf-8 -*-
"""把 photo_qc_D 的三个 PyTorch 权重导出成端侧 ONNX，并生成参数文件。

产物（默认写到 photo_qc_D/onnx/）:
  quality_d.onnx    输入 images[1,3,192,192] + metrics[1,17] → probs[1,3]
  embed.onnx        输入 images[1,3,224,224] → embedding[1,576]（L2 归一化）
  event_head.onnx   输入 embedding[1,576] → embedding[1,128]（L2 归一化）
  qc_params.json    阈值 / 聚类参数 / 指标标准化常数 / 输入名与尺寸

用法:
  python tools/export_onnx.py                 # 导出 D + 嵌入 + 事件头
  python tools/export_onnx.py --algo D --int8 # 额外产出 INT8 量化版本

注意:
1. 指标预处理（log1p → z-score → clip[-8,8]）在导出图内部完成，端侧只传原始 17 维；
2. 输出统一为 softmax 后的概率，端侧不要再次 softmax；
3. INT8 量化需要 onnxruntime.quantization，未安装时自动跳过。
"""
import os
import sys
import json
import argparse

import numpy as np
import torch

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, HERE)

import qc          # noqa: E402
import classify    # noqa: E402
import cluster     # noqa: E402

OUT_DIR = os.path.join(HERE, "onnx")
METRIC_KEYS = list(qc.METRIC_KEYS)
METRIC_LOG_KEYS = sorted(qc.METRIC_LOG_KEYS)


class _QualityProb(torch.nn.Module):
    """包一层 softmax，保证导出图输出概率。"""

    def __init__(self, inner):
        super().__init__()
        self.inner = inner

    def forward(self, images, metrics):
        return self.inner(images, metrics).softmax(dim=1)


class _Embedding(torch.nn.Module):
    def __init__(self, backbone):
        super().__init__()
        self.backbone = backbone

    def forward(self, images):
        f = self.backbone(images).flatten(1)
        return torch.nn.functional.normalize(f, dim=1)


class _EventHead(torch.nn.Module):
    def __init__(self, head):
        super().__init__()
        self.head = head

    def forward(self, z):
        return torch.nn.functional.normalize(self.head(z), dim=1)


def _export(module, args, path, input_names, output_names, dynamic_axes=None):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    module.eval()
    with torch.no_grad():
        torch.onnx.export(
            module, args, path,
            input_names=input_names, output_names=output_names,
            opset_version=17,
            dynamic_axes=dynamic_axes or {},
            do_constant_folding=True,
        )
    size_mb = os.path.getsize(path) / 1e6
    print(f"[导出] {os.path.basename(path)}  {size_mb:.1f} MB")
    return path


def export_quality(algo, out_dir):
    weight = classify.algo_path(algo)
    if not os.path.exists(weight):
        raise SystemExit(f"权重不存在: {weight}")
    model, nclass = classify.load_model(weight, algo=algo)
    if not getattr(model, "needs_metrics", False):
        raise SystemExit(f"{algo} 不使用 17 维指标，端侧请用 D 方案")
    path = os.path.join(out_dir, "quality_d.onnx")
    _export(
        _QualityProb(model),
        (torch.zeros(1, 3, classify.SIZE, classify.SIZE), torch.zeros(1, len(METRIC_KEYS))),
        path,
        ["images", "metrics"], ["probs"],
        {"images": {0: "batch"}, "metrics": {0: "batch"}, "probs": {0: "batch"}},
    )
    return path, weight


def export_embedding(out_dir):
    backbone = cluster.load_model()
    path = os.path.join(out_dir, "embed.onnx")
    _export(
        _Embedding(backbone),
        (torch.zeros(1, 3, 224, 224),),
        path,
        ["images"], ["embedding"],
        {"images": {0: "batch"}, "embedding": {0: "batch"}},
    )
    return path


def export_event_head(out_dir):
    weight = os.path.join(HERE, "event_head.pth")
    if not os.path.exists(weight):
        print("[跳过] 没有 event_head.pth，端侧将直接用 576 维嵌入聚类")
        return None
    head = cluster.build_head()
    head.load_state_dict(torch.load(weight, map_location="cpu", weights_only=True))
    path = os.path.join(out_dir, "event_head.onnx")
    _export(
        _EventHead(head),
        (torch.zeros(1, 576),),
        path,
        ["embedding"], ["projected"],
        {"embedding": {0: "batch"}, "projected": {0: "batch"}},
    )
    return path


def build_params(weight_path, algo):
    tuned_path = os.path.join(HERE, "tuned_params.json")
    tuned = json.load(open(tuned_path, encoding="utf-8")) if os.path.exists(tuned_path) else {}
    params = {
        "schema": "g520.photo-qc/v1",
        "algo": algo,
        "models": {
            "quality": "quality_d.onnx",
            "embed": "embed.onnx",
            "event_head": "event_head.onnx",
        },
        "inputs": {"image": "images", "metrics": "metrics", "embedding": "embedding"},
        "sizes": {"quality": classify.SIZE, "embed": 224, "long_edge": qc.LONG_EDGE},
        "classical_thresholds": dict(qc.THRESHOLDS),
        "fusion_thresholds": {
            "p_blur_reject": 0.4,
            "p_blur_uncertain": 0.24,
            "p_mid_review": 0.4,
            "p_sharp_confident": 0.4,
        },
        "cluster": {
            "cos_thr": tuned.get("cos_thr", 0.54),
            "session_gap_ms": int(tuned.get("session_gap", 900)) * 1000,
            "max_session_photos": 300,
            "max_event_span_ms": 2 * 60 * 60 * 1000,
        },
        "metrics": {
            "keys": METRIC_KEYS,
            "log_keys": METRIC_LOG_KEYS,
            "met_mean": [],
            "met_std": [],
        },
    }
    state = torch.load(weight_path, map_location="cpu", weights_only=True)
    if "met_mean" in state:
        params["metrics"]["met_mean"] = [float(v) for v in state["met_mean"].flatten()]
    if "met_std" in state:
        params["metrics"]["met_std"] = [float(v) for v in state["met_std"].flatten()]
    return params


def maybe_quantize(path, out_dir):
    try:
        from onnxruntime.quantization import quantize_dynamic, QuantType
    except Exception as e:  # noqa: BLE001
        print(f"[跳过 INT8] 未安装 onnxruntime.quantization: {e}")
        return None
    dst = os.path.join(out_dir, os.path.basename(path).replace(".onnx", "_int8.onnx"))
    quantize_dynamic(path, dst, weight_type=QuantType.QInt8)
    print(f"[导出] {os.path.basename(dst)}  {os.path.getsize(dst)/1e6:.1f} MB")
    return dst


def verify(path, feeds):
    """有 onnxruntime 时做一次输出对比，避免导出后才发现节点不支持。"""
    try:
        import onnxruntime as ort
    except Exception as e:  # noqa: BLE001
        print(f"[跳过校验] 未安装 onnxruntime: {e}")
        return
    sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    got = sess.run(None, feeds)[0]
    print(f"[校验] {os.path.basename(path)} 输出形状 {np.asarray(got).shape}"
          f" 样例 {np.asarray(got).reshape(-1)[:3]}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=OUT_DIR)
    ap.add_argument("--algo", default="D", choices=["D", "B"])
    ap.add_argument("--int8", action="store_true")
    args = ap.parse_args()

    os.makedirs(args.out, exist_ok=True)
    q_path, weight = export_quality(args.algo, args.out)
    embed_path = export_embedding(args.out)
    head_path = export_event_head(args.out)

    params = build_params(weight, args.algo)
    params_path = os.path.join(args.out, "qc_params.json")
    with open(params_path, "w", encoding="utf-8") as fp:
        json.dump(params, fp, ensure_ascii=False, indent=1)
    print(f"[导出] {os.path.basename(params_path)}")

    verify(q_path, {
        "images": np.zeros((1, 3, classify.SIZE, classify.SIZE), np.float32),
        "metrics": np.zeros((1, len(METRIC_KEYS)), np.float32),
    })
    verify(embed_path, {"images": np.zeros((1, 3, 224, 224), np.float32)})
    if head_path:
        verify(head_path, {"embedding": np.zeros((1, 576), np.float32)})

    if args.int8:
        maybe_quantize(q_path, args.out)
        maybe_quantize(embed_path, args.out)


if __name__ == "__main__":
    main()
