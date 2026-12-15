# -*- coding: utf-8 -*-
"""训练 B / D / E 三种质量模型。

B: [576 CNN 特征 + 17 指标] -> 1024 -> 3
D: CNN logits + gate * MetricMLP(17)
E: [3 个 base 概率 + 17 指标] -> LogisticRegression

用法:
  python train_fusion.py --algo B --epochs 8
  python train_fusion.py --algo D --epochs 8
  python train_fusion.py --algo E --folds 5 --epochs 8
  python train_fusion.py --algo E --fast      # 跳过 OOF，快速看流程

产物: quality_clf_B.pth / quality_clf_D.pth / quality_clf_E.pth
"""
import os
import json
import argparse
import numpy as np
import cv2
import torch
from sklearn.model_selection import GroupShuffleSplit, GroupKFold, cross_val_predict
from sklearn.linear_model import LogisticRegression

import qc
import fusion
import classify

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = r"D:\脑电项目\BiAi\测试数据\拍照测试\jilipic"
LABELS = os.path.join(HERE, "labels.json")
CLS = ["sharp", "mid", "blur"]
NORM = {"sharp": "sharp", "mid": "mid", "blur": "blur", "reject": "blur"}
N_MET = len(qc.METRIC_KEYS)


def _y(labels, f):
    return CLS.index(NORM[labels[f]["quality"]])


def load_base_image(f):
    """与 qc.metrics 一致：1/4 DCT 解码，长边缩到 800。"""
    img = cv2.imdecode(np.fromfile(os.path.join(SRC, f), np.uint8),
                       cv2.IMREAD_REDUCED_COLOR_4)
    if img is None:
        return None
    oh, ow = img.shape[:2]
    s = qc.LONG_EDGE / max(oh, ow)
    if s < 1:
        img = cv2.resize(img, (int(ow * s), int(oh * s)), interpolation=cv2.INTER_AREA)
    return img, ow, oh


def _gamma(img, g):
    lut = np.clip(((np.arange(256) / 255.0) ** g) * 255, 0, 255).astype(np.uint8)
    return cv2.LUT(img, lut)


def to_tensor(img):
    img = cv2.resize(img, (classify.SIZE, classify.SIZE), interpolation=cv2.INTER_AREA)
    img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
    return torch.from_numpy(((img - classify.MEAN) / classify.STD).transpose(2, 0, 1))


def make_xy(files, labels, aug=False, with_metrics=True):
    """返回 X[B,3,192,192], Mraw[N,17]（或 None）, Y[N]。"""
    X, M, Y = [], [], []
    for f in files:
        loaded = load_base_image(f)
        if loaded is None:
            continue
        base, ow, oh = loaded
        fs = os.path.getsize(os.path.join(SRC, f))
        variants = [base]
        if aug:
            variants += [cv2.flip(base, 1), _gamma(base, 0.8), _gamma(base, 1.25)]
        for im in variants:
            X.append(to_tensor(im))
            if with_metrics:
                m = qc.metrics_from_bgr(im, ow, oh, fs, f)
                M.append(qc.metric_vector(m))
            Y.append(_y(labels, f))
    X = torch.stack(X)
    M = np.asarray(M, dtype=np.float32) if with_metrics else None
    Y = np.asarray(Y, dtype=np.int64)
    return X, M, Y


def group_of(files, labels):
    return np.array([str(labels[f].get("event") or ("__" + f)) for f in files])


def split_files(files, labels, test_size=0.2, seed=7):
    groups = group_of(files, labels)
    if len(np.unique(groups)) >= 5:
        gss = GroupShuffleSplit(n_splits=1, test_size=test_size, random_state=seed)
        tr, va = next(gss.split(np.arange(len(files)), groups=groups))
        arr = np.array(files)
        return list(arr[tr]), list(arr[va])
    rng = np.random.default_rng(seed)
    perm = rng.permutation(len(files))
    n_va = max(1, int(round(len(files) * test_size)))
    arr = np.array(files)
    return list(arr[perm[n_va:]]), list(arr[perm[:n_va]])


def init_bd_model(algo, mean, std):
    base, nclass = classify.load_model(classify.WEIGHTS, "base")
    if algo == "B":
        model = classify.QualityConcat(base, N_MET, nclass)
        with torch.no_grad():
            model.classifier[0].weight.zero_()
            model.classifier[0].weight[:, :576].copy_(base.classifier[0].weight)
            model.classifier[0].bias.copy_(base.classifier[0].bias)
            model.classifier[3].weight.copy_(base.classifier[3].weight)
            model.classifier[3].bias.copy_(base.classifier[3].bias)
    elif algo == "D":
        model = classify.QualityFusion(base, N_MET, nclass)
    else:
        raise ValueError(algo)
    with torch.no_grad():
        model.met_mean.copy_(torch.from_numpy(mean))
        model.met_std.copy_(torch.from_numpy(std))
    return model, nclass


def predict_tensors(model, X, M=None, batch=64):
    model.eval()
    out = []
    with torch.no_grad():
        for i in range(0, len(X), batch):
            xb = X[i:i + batch]
            if M is not None:
                o = model(xb, M[i:i + batch])
            else:
                o = model(xb)
            out.append(o.softmax(1))
    return torch.cat(out, 0).numpy()


def train_loop(model, X, M, Y, epochs, freeze_epochs, lr_feat, lr_head,
               batch=32, mdrop=0.1, Xv=None, Mv=None, Yv=None, save_path=None):
    Xt = X if isinstance(X, torch.Tensor) else torch.from_numpy(np.asarray(X, dtype=np.float32))
    Yt = torch.from_numpy(np.asarray(Y, dtype=np.int64))
    Mt = torch.from_numpy(np.asarray(M, dtype=np.float32)) if M is not None else None
    Mv_t = torch.from_numpy(np.asarray(Mv, dtype=np.float32)) if Mv is not None else None
    Yv_t = torch.from_numpy(np.asarray(Yv, dtype=np.int64)) if Yv is not None else None

    cnt = np.bincount(Yt.numpy(), minlength=3).astype(np.float32)
    w = torch.tensor(cnt.sum() / (3 * np.maximum(cnt, 1)), dtype=torch.float32)
    lossf = torch.nn.CrossEntropyLoss(weight=w)

    def set_feat_grad(flag):
        for p in model.features.parameters():
            p.requires_grad_(flag)

    def make_opt():
        feat = [p for n, p in model.named_parameters()
                if n.startswith("features.") and p.requires_grad]
        head = [p for n, p in model.named_parameters()
                if not n.startswith("features.") and p.requires_grad]
        return torch.optim.AdamW([
            {"params": feat, "lr": lr_feat},
            {"params": head, "lr": lr_head},
        ], weight_decay=1e-4)

    frozen = freeze_epochs > 0
    set_feat_grad(not frozen)
    opt = make_opt()
    best = -1.0
    last = -1.0

    for ep in range(epochs):
        if frozen and ep == freeze_epochs:
            frozen = False
            set_feat_grad(True)
            opt = make_opt()

        model.train()
        if frozen:
            model.features.eval()          # 冻结 BN 统计
        perm = torch.randperm(len(Xt))
        tot = 0.0
        for i in range(0, len(perm), batch):
            b = perm[i:i + batch]
            xb, yb = Xt[b], Yt[b]
            opt.zero_grad()
            if Mt is not None:
                mb = Mt[b]
                if mdrop > 0:
                    keep = (torch.rand(mb.size(0), 1) > mdrop).float()
                    mb = mb * keep
                out = model(xb, mb)
            else:
                out = model(xb)
            loss = lossf(out, yb)
            loss.backward()
            opt.step()
            tot += float(loss.detach()) * len(b)

        acc = -1.0
        if Xv is not None and len(Xv):
            model.eval()
            with torch.no_grad():
                vo = model(Xv, Mv_t) if Mv_t is not None else model(Xv)
                pred = vo.argmax(1)
                acc = float((pred == Yv_t).float().mean())
                cm = np.zeros((3, 3), int)
                for t, p in zip(Yv_t.tolist(), pred.tolist()):
                    cm[t][p] += 1
            print(f"  ep{ep+1} loss={tot/len(perm):.3f} val_acc={acc:.3f}\n{cm}")
            last = acc
            if save_path and acc > best:
                best = acc
                torch.save(model.state_dict(), save_path)
        else:
            print(f"  ep{ep+1} loss={tot/len(perm):.3f}")

    return best, last


def train_bd(algo, labels, files, args):
    tr, va = split_files(files, labels, seed=args.seed)
    print(f"[{algo}] 训练 {len(tr)} 图 / 验证 {len(va)} 图（按事件分组）")
    Xtr, Mtr_raw, Ytr = make_xy(tr, labels, aug=True, with_metrics=True)
    Xva, Mva_raw, Yva = make_xy(va, labels, aug=False, with_metrics=True)
    mean, std = fusion.fit_scaler(Mtr_raw)
    # 前向里做 log1p + z-score, 训练直接喂原始指标, 保证与推理同分布
    Mtr, Mva = Mtr_raw, Mva_raw
    print(f"[{algo}] 样本 {len(Xtr)}/{len(Xva)}, 类别分布 {np.bincount(Ytr, minlength=3).tolist()}")

    model, nclass = init_bd_model(algo, mean, std)
    out = args.out or os.path.join(HERE, f"quality_clf_{algo}.pth")
    best, last = train_loop(
        model, Xtr, Mtr, Ytr, epochs=args.epochs, freeze_epochs=args.freeze,
        lr_feat=1e-4, lr_head=3e-4, batch=32, mdrop=0.1,
        Xv=Xva, Mv=Mva, Yv=Yva, save_path=out)
    print(f"[{algo}] 最佳 val_acc={best:.3f} -> {out}")
    return out


def _stacker():
    return LogisticRegression(max_iter=2000, class_weight="balanced", C=1.0)


def train_e(labels, files, args):
    y = np.array([_y(labels, f) for f in files], dtype=np.int64)
    groups = group_of(files, labels)
    Mraw = []
    for f in files:
        m = qc.metrics(os.path.join(SRC, f))
        Mraw.append(qc.metric_vector(m))
    Mraw = np.asarray(Mraw, dtype=np.float32)
    mean, std = fusion.fit_scaler(Mraw)

    if args.fast:
        print("[E] fast 模式：用现有 quality_clf 的在样本概率")
        base, nclass = classify.load_model(classify.WEIGHTS, "base")
        probs = classify.predict([os.path.join(SRC, f) for f in files], model=base)
    else:
        n_splits = min(args.folds, len(np.unique(groups)))
        print(f"[E] 生成 OOF 概率: {n_splits} 折按事件分组")
        oof = np.zeros((len(files), 3), np.float32)
        gkf = GroupKFold(n_splits=n_splits)
        for k, (tr, va) in enumerate(gkf.split(np.arange(len(files)), y, groups)):
            tr_files = [files[i] for i in tr]
            va_files = [files[i] for i in va]
            Xtr, _, Ytr = make_xy(tr_files, labels, aug=True, with_metrics=False)
            base, nclass = classify.load_model(classify.WEIGHTS, "base")
            print(f"  fold{k+1}: 训练 {len(tr_files)} 图")
            train_loop(base, Xtr, None, Ytr, epochs=args.epochs, freeze_epochs=1,
                       lr_feat=1e-4, lr_head=3e-4, batch=32, mdrop=0.0)
            Xva, _, _ = make_xy(va_files, labels, aug=False, with_metrics=False)
            oof[va] = predict_tensors(base, Xva)
        probs = oof

    F = fusion.stack_features(probs, Mraw, mean, std)
    lr = _stacker()
    if len(np.unique(groups)) >= 3:
        pred = cross_val_predict(_stacker(), F, y, groups=groups, method="predict")
        acc = float((pred == y).mean())
        cm = np.zeros((3, 3), int)
        for t, p in zip(y.tolist(), pred.tolist()):
            cm[t][p] += 1
        print(f"[E] stacker 分组CV acc={acc:.3f}\n{cm}")
    lr.fit(F, y)

    # 把 stacker 权重装进可推理的 StackedModel，base 用现有 quality_clf
    base, nclass = classify.load_model(classify.WEIGHTS, "base")
    sm = classify.StackedModel(base, N_MET, nclass)
    with torch.no_grad():
        sm.met_mean.copy_(torch.from_numpy(mean))
        sm.met_std.copy_(torch.from_numpy(std))
        sm.linear.weight.copy_(torch.from_numpy(lr.coef_.astype(np.float32)))
        sm.linear.bias.copy_(torch.from_numpy(lr.intercept_.astype(np.float32)))
    out = args.out or os.path.join(HERE, "quality_clf_E.pth")
    torch.save(sm.state_dict(), out)
    print(f"[E] stacker 已保存 -> {out}")
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--algo", choices=["B", "D", "E"], required=True)
    ap.add_argument("--epochs", type=int, default=8)
    ap.add_argument("--freeze", type=int, default=2)
    ap.add_argument("--folds", type=int, default=5)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--fast", action="store_true",
                    help="E: 跳过 OOF，直接用现有 base 模型的在样本概率")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()

    torch.set_num_threads(6)
    cv2.setNumThreads(2)
    labels = json.load(open(LABELS, encoding="utf-8"))
    files = sorted(f for f in labels if labels[f].get("quality") in NORM)
    print(f"标注图片 {len(files)} 张, 质量分布 "
          f"{np.bincount([_y(labels, f) for f in files], minlength=3).tolist()}")

    if args.algo in ("B", "D"):
        train_bd(args.algo, labels, files, args)
    else:
        train_e(labels, files, args)


if __name__ == "__main__":
    main()