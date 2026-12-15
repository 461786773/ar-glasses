# -*- coding: utf-8 -*-
"""B/D/E 三种质量模型共用的 17 维指标变换与标准化。

训练与推理必须走同一套 transform/fit/apply，否则指标分布错配。
"""
import numpy as np

import qc


def transform_raw(vecs):
    """log1p 变换重尾正指标。输入 [N,17] 或 [17]，返回同形状 float32。"""
    X = np.asarray(vecs, dtype=np.float32)
    single = X.ndim == 1
    if single:
        X = X[None, :]
    X = X.copy()
    for i, k in enumerate(qc.METRIC_KEYS):
        if k in qc.METRIC_LOG_KEYS:
            X[:, i] = np.log1p(np.maximum(X[:, i], 0.0))
    return X[0] if single else X


def fit_scaler(vecs_raw):
    """在训练集原始指标上拟合 mean/std（先 log1p）。返回 float32[17] 各一份。"""
    X = transform_raw(vecs_raw)
    if X.ndim == 1:
        X = X[None, :]
    mean = X.mean(0).astype(np.float32)
    std = X.std(0).astype(np.float32)
    std[std < 1e-6] = 1.0
    return mean, std


def apply_scaler(vecs_raw, mean, std):
    """用训练集 mean/std 做稳健标准化并裁剪到 [-8, 8]。"""
    X = transform_raw(vecs_raw)
    single = X.ndim == 1
    if single:
        X = X[None, :]
    mean = np.asarray(mean, dtype=np.float32)
    std = np.maximum(np.asarray(std, dtype=np.float32), 1e-6)
    Z = np.clip((X - mean) / std, -8.0, 8.0).astype(np.float32)
    return Z[0] if single else Z


def stack_features(probs, vecs_raw, mean, std):
    """E 的 stacker 输入: [p_sharp,p_mid,p_blur] + 标准化后的 17 维指标。"""
    P = np.asarray(probs, dtype=np.float32)
    return np.concatenate([P, apply_scaler(vecs_raw, mean, std)], axis=1)