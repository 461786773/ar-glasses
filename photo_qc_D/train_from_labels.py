# -*- coding: utf-8 -*-
"""用人工标注 labels.json 训练:
1. 质量三分类(清晰/中间/模糊) MobileNetV3-Small -> quality_clf.pth
2. 事件聚类参数标定: 以人工事件号为 ground truth, 搜索 cos_thr/session_gap 最大化 pair-F1 -> tuned_params.json
用法: python train_from_labels.py [--epochs 8]
"""
import os
import json
import argparse
import itertools
import cv2
import numpy as np
import torch
import torchvision
import cluster

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = r"D:\脑电项目\BiAi\测试数据\拍照测试\jilipic"
LABELS = os.path.join(HERE, "labels.json")
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)
SIZE = 192
CLS = ["sharp", "mid", "blur"]
NORM = {"sharp": "sharp", "mid": "mid", "blur": "blur", "reject": "blur"}  # reject 即第三类(废片)
rng = np.random.default_rng(7)


def load_img(f):
    img = cv2.imdecode(np.fromfile(os.path.join(SRC, f), np.uint8), cv2.IMREAD_REDUCED_COLOR_4)
    return cv2.resize(img, (800, 600), interpolation=cv2.INTER_AREA)


def to_tensor(img):
    img = cv2.resize(img, (SIZE, SIZE), interpolation=cv2.INTER_AREA)
    img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
    return torch.from_numpy(((img - MEAN) / STD).transpose(2, 0, 1))


def train_quality(labels, epochs):
    files = [f for f in labels if labels[f].get("quality") in NORM]
    if len(files) < 12:
        print(f"质量标注仅 {len(files)} 张, 不足训练(>=12), 跳过"); return
    y = np.array([CLS.index(NORM[labels[f]["quality"]]) for f in files])
    perm = rng.permutation(len(files))
    valset = set(perm[:max(4, len(files) // 5)])
    X, Y, S = [], [], []
    for i, f in enumerate(files):
        img = load_img(f)
        split = 1 if i in valset else 0
        for im in (img, cv2.flip(img, 1)):
            X.append(to_tensor(im)); Y.append(y[i]); S.append(split)
        if split == 0:
            for g in (0.8, 1.25):
                lut = np.clip(((np.arange(256) / 255.0) ** g) * 255, 0, 255).astype(np.uint8)
                X.append(to_tensor(cv2.LUT(img, lut))); Y.append(y[i]); S.append(0)
    X = torch.stack(X); Y = torch.tensor(Y); S = torch.tensor(S)
    tr, va = S == 0, S == 1
    cnt = np.bincount(Y[tr].numpy(), minlength=3).astype(np.float32)
    w = torch.tensor(cnt.sum() / (3 * np.maximum(cnt, 1)))
    model = torchvision.models.mobilenet_v3_small(
        weights=torchvision.models.MobileNet_V3_Small_Weights.DEFAULT)
    model.classifier[-1] = torch.nn.Linear(model.classifier[-1].in_features, 3)
    opt = torch.optim.AdamW(model.parameters(), lr=3e-4, weight_decay=1e-4)
    lossf = torch.nn.CrossEntropyLoss(weight=w)
    torch.set_num_threads(6)
    best = -1
    print(f"质量三分类: {len(files)} 源图, 样本{len(Y)}, 类分布{cnt.astype(int).tolist()}")
    for ep in range(epochs):
        model.train()
        ti = torch.where(tr)[0][torch.randperm(int(tr.sum()))]
        tot = 0
        for i in range(0, len(ti), 32):
            b = ti[i:i + 32]
            opt.zero_grad(); loss = lossf(model(X[b]), Y[b])
            loss.backward(); opt.step(); tot += float(loss.detach()) * len(b)
        model.eval()
        with torch.no_grad():
            vi = torch.where(va)[0]
            pred = model(X[vi]).argmax(1)
            acc = float((pred == Y[vi]).float().mean())
            cm = np.zeros((3, 3), int)
            for t, p in zip(Y[vi].tolist(), pred.tolist()):
                cm[t][p] += 1
        print(f"ep{ep+1} loss={tot/len(ti):.3f} val acc={acc:.3f} 混淆(行真/列预)=\n{cm}")
        if acc > best:
            best = acc
            torch.save(model.state_dict(), os.path.join(HERE, "quality_clf.pth"))
    print(f"最佳 val acc={best:.3f} -> quality_clf.pth")


def pair_f1(pred_groups, gt_groups):
    def pairs(groups):
        s = set()
        for g in groups:
            g = sorted(g)
            for a, b in itertools.combinations(g, 2):
                s.add((a, b))
        return s
    P, G = pairs(pred_groups), pairs(gt_groups)
    if not P or not G:
        return 0.0
    tp = len(P & G)
    prec = tp / len(P); rec = tp / len(G)
    return 2 * prec * rec / max(prec + rec, 1e-9)


def calibrate_events(labels):
    files = [f for f in labels if labels[f].get("event") not in (None, "", 0)]
    if len(files) < 8:
        print(f"事件标注仅 {len(files)} 张, 不足标定(>=8), 跳过"); return
    gt = {}
    for f in files:
        gt.setdefault(labels[f]["event"], []).append(f)
    gt_groups = [[files.index(f) for f in g] for g in gt.values()]
    embs, mtimes = cluster.embed([os.path.join(SRC, f) for f in files])
    best = (-1, None)
    for thr in np.arange(0.60, 0.83, 0.02):
        for gap in (900, 1800, 3600):
            groups = cluster.cluster(embs, mtimes, list(range(len(files))),
                                     cos_thr=float(thr), session_gap=gap)
            f1 = pair_f1(groups, gt_groups)
            if f1 > best[0]:
                best = (f1, (round(float(thr), 2), gap))
    f1, (thr, gap) = best
    json.dump(dict(cos_thr=thr, session_gap=gap, pair_f1=round(f1, 3)),
              open(os.path.join(HERE, "tuned_params.json"), "w", encoding="utf-8"))
    print(f"事件标定: 最佳 pair-F1={f1:.3f} cos_thr={thr} session_gap={gap} -> tuned_params.json")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--epochs", type=int, default=8)
    args = ap.parse_args()
    if not os.path.exists(LABELS):
        print("无 labels.json, 请先在标定工作台标注"); return
    labels = json.load(open(LABELS, encoding="utf-8"))
    train_quality(labels, args.epochs)
    calibrate_events(labels)


if __name__ == "__main__":
    main()
