# -*- coding: utf-8 -*-
"""阶段1.5 质量模型推理。

支持四种可切换架构（都输出 sharp/mid/blur 三类概率）:
  base : MobileNetV3-Small 三分类基线（quality_clf.pth）
  B    : 分类头前拼接  [576 维 CNN 特征 + 17 维指标] -> 1024 -> 3
  D    : 双分支残差    CNN logits + gate * MetricMLP(17)
  E    : 决策级 stacker  [3 个 base 概率 + 17 维指标] -> LogisticRegression -> 3
"""
import os
import numpy as np
import cv2
import torch
import torchvision

import qc
import fusion

SIZE = 192
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)
HERE = os.path.dirname(os.path.abspath(__file__))
WEIGHTS = os.path.join(HERE, "quality_clf.pth")
ALGO_FILES = {
    "B": "quality_clf_B.pth",
    "D": "quality_clf_D.pth",
    "E": "quality_clf_E.pth",
}


def build_mobilenet(nclass=3, weights=None):
    m = torchvision.models.mobilenet_v3_small(weights=weights)
    m.classifier[-1] = torch.nn.Linear(m.classifier[-1].in_features, nclass)
    return m


_LOG_IDX = [i for i, k in enumerate(qc.METRIC_KEYS) if k in qc.METRIC_LOG_KEYS]


def _log_mask(n_met):
    """1=该列做 log1p, 0=保持原值; 非持久 buffer, 不进 state_dict。"""
    mask = torch.zeros(1, n_met)
    for i in _LOG_IDX:
        if i < n_met:
            mask[0, i] = 1.0
    return mask


def _prep_metrics(m, mean, std, log_mask):
    """原始 17 维 -> log1p(指定列) -> z-score -> clip[-8,8]。"""
    m = torch.log1p(m.clamp_min(0.0)) * log_mask + m * (1.0 - log_mask)
    return ((m - mean) / std).clamp(-8, 8)


class QualityConcat(torch.nn.Module):
    """B: 576 维 GAP 特征与 17 维指标拼接后送入原分类头。"""
    needs_metrics = True

    def __init__(self, backbone, n_met=17, nclass=3):
        super().__init__()
        self.features = backbone.features
        self.avgpool = backbone.avgpool
        self.classifier = torch.nn.Sequential(
            torch.nn.Linear(576 + n_met, 1024),
            torch.nn.Hardswish(),
            torch.nn.Dropout(0.2),
            torch.nn.Linear(1024, nclass),
        )
        self.register_buffer("met_mean", torch.zeros(n_met))
        self.register_buffer("met_std", torch.ones(n_met))
        self.register_buffer("met_log_mask", _log_mask(n_met), persistent=False)
        self.n_met = n_met

    def forward(self, x, m):
        f = self.avgpool(self.features(x)).flatten(1)
        m = _prep_metrics(m, self.met_mean, self.met_std, self.met_log_mask)
        return self.classifier(torch.cat([f, m], dim=1))


class QualityFusion(torch.nn.Module):
    """D: 保留原 CNN 分类头，另加一条指标分支，logit 上相加。"""
    needs_metrics = True

    def __init__(self, backbone, n_met=17, nclass=3):
        super().__init__()
        self.features = backbone.features
        self.avgpool = backbone.avgpool
        self.classifier = backbone.classifier
        self.met_head = torch.nn.Sequential(
            torch.nn.Linear(n_met, 16),
            torch.nn.ReLU(),
            torch.nn.Dropout(0.1),
            torch.nn.Linear(16, nclass),
        )
        # gate=1 且指标头末层零初始化：训练起点完全等价旧模型，但梯度可流入指标头
        self.gate = torch.nn.Parameter(torch.ones(1))
        torch.nn.init.zeros_(self.met_head[-1].weight)
        torch.nn.init.zeros_(self.met_head[-1].bias)
        self.register_buffer("met_mean", torch.zeros(n_met))
        self.register_buffer("met_std", torch.ones(n_met))
        self.register_buffer("met_log_mask", _log_mask(n_met), persistent=False)
        self.n_met = n_met

    def forward(self, x, m):
        f = self.avgpool(self.features(x)).flatten(1)
        m = _prep_metrics(m, self.met_mean, self.met_std, self.met_log_mask)
        return self.classifier(f) + self.gate * self.met_head(m)


class StackedModel(torch.nn.Module):
    """E: 先取 base 模型三类概率，再与 17 维指标一起送进 logistic stacker。"""
    needs_metrics = True

    def __init__(self, base, n_met=17, nclass=3):
        super().__init__()
        self.base = base
        self.register_buffer("met_mean", torch.zeros(n_met))
        self.register_buffer("met_std", torch.ones(n_met))
        self.register_buffer("met_log_mask", _log_mask(n_met), persistent=False)
        self.linear = torch.nn.Linear(3 + n_met, nclass)

    def forward(self, x, m):
        p = self.base(x).softmax(1)
        m = _prep_metrics(m, self.met_mean, self.met_std, self.met_log_mask)
        return self.linear(torch.cat([p, m], dim=1))


def _detect_algo(sd):
    keys = set(sd)
    if "linear.weight" in keys and any(str(k).startswith("base.") for k in keys):
        return "E"
    if "met_head.0.weight" in keys:
        return "D"
    if "classifier.0.weight" in keys and sd["classifier.0.weight"].shape[1] > 576:
        return "B"
    return "base"


def load_model(path=WEIGHTS, algo=None):
    """加载任意架构，返回 (model, nclass)。algo=None 时按 state_dict 自动识别。"""
    sd = torch.load(path, map_location="cpu", weights_only=True)
    algo = algo or _detect_algo(sd)

    if algo == "B":
        n_met = int(sd["classifier.0.weight"].shape[1]) - 576
        nclass = int(sd["classifier.3.weight"].shape[0])
        model = QualityConcat(build_mobilenet(nclass), n_met, nclass)
    elif algo == "D":
        n_met = int(sd["met_head.0.weight"].shape[1])
        nclass = int(sd["classifier.3.weight"].shape[0])
        model = QualityFusion(build_mobilenet(nclass), n_met, nclass)
    elif algo == "E":
        nclass = int(sd["linear.weight"].shape[0])
        n_met = int(sd["linear.weight"].shape[1]) - 3
        model = StackedModel(build_mobilenet(nclass), n_met, nclass)
    else:
        algo = "base"
        nclass = int(sd["classifier.3.weight"].shape[0])
        model = build_mobilenet(nclass)

    model.load_state_dict(sd)
    model.eval()
    model.algo = algo
    return model, nclass


def algo_path(algo):
    if algo == "base":
        return WEIGHTS
    return os.path.join(HERE, ALGO_FILES[algo])


def needs_metrics(model):
    return bool(getattr(model, "needs_metrics", False))


def predict(files, model=None, metrics=None, batch=32, threads=6):
    """返回 (n, C) 概率矩阵。B/D/E 需要 metrics=[N,17]；缺省时现场用 qc.metrics 计算。"""
    torch.set_num_threads(threads)
    cv2.setNumThreads(2)
    if model is None:
        model, _ = load_model()
    model.eval()

    if isinstance(model, StackedModel):
        nclass = model.linear.out_features
    else:
        nclass = model.classifier[-1].out_features

    needs = needs_metrics(model)
    if needs and metrics is None:
        metrics = []
        for p in files:
            m = qc.metrics(p)
            metrics.append(qc.metric_vector(m) if m else np.zeros(len(qc.METRIC_KEYS), np.float32))
    if needs:
        metrics = np.asarray(metrics, dtype=np.float32)

    probs = []
    with torch.no_grad():
        buf_x, buf_m = [], []
        for i, p in enumerate(files):
            img = cv2.imdecode(np.fromfile(p, np.uint8), cv2.IMREAD_REDUCED_COLOR_4)
            if img is None:
                img = np.zeros((SIZE, SIZE, 3), np.uint8)
            else:
                # 与训练一致: 先长边 800, 再 192 方形（4:3 时等价 800x600）
                oh, ow = img.shape[:2]
                sc = qc.LONG_EDGE / max(oh, ow)
                if sc < 1:
                    img = cv2.resize(img, (int(ow * sc), int(oh * sc)),
                                     interpolation=cv2.INTER_AREA)
            img = cv2.resize(img, (SIZE, SIZE), interpolation=cv2.INTER_AREA)
            img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
            buf_x.append(((img - MEAN) / STD).transpose(2, 0, 1))
            if needs:
                buf_m.append(metrics[i])
            if len(buf_x) == batch or i == len(files) - 1:
                x = torch.from_numpy(np.stack(buf_x))
                if needs:
                    out = model(x, torch.from_numpy(np.stack(buf_m)))
                else:
                    out = model(x)
                probs.extend(out.softmax(1).tolist())
                buf_x, buf_m = [], []
    return np.array(probs).reshape(len(files), nclass)