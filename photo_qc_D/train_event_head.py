# -*- coding: utf-8 -*-
"""监督度量学习提升事件聚类: 在冻结 MobileNetV3 嵌入上训投影头(SupCon),
以人工事件号为正样本对, 学习"同地点换主体"相似性。
输出 event_head.pth + 重新标定 tuned_params.json; 报告 in-sample 与留一事件(LOEO) pair-F1。
用法: python train_event_head.py
"""
import os
import json
import itertools
import numpy as np
import torch
import cluster

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = r"D:\脑电项目\BiAi\测试数据\拍照测试\jilipic"
LABELS = os.path.join(HERE, "labels.json")


def pair_f1(pred, gt):
    def pairs(gs):
        s = set()
        for g in gs:
            for a, b in itertools.combinations(sorted(g), 2):
                s.add((a, b))
        return s
    P, G = pairs(pred), pairs(gt)
    if not P or not G:
        return 0.0
    tp = len(P & G)
    pr, rc = tp / len(P), tp / len(G)
    return 2 * pr * rc / max(pr + rc, 1e-9)


def supcon_loss(z, y, temp=0.1):
    z = torch.nn.functional.normalize(z, dim=1)
    sim = z @ z.T / temp
    n = len(y)
    eye = torch.eye(n, dtype=torch.bool)
    pos = (y[:, None] == y[None, :]) & ~eye
    sim = sim - sim.max(1, keepdim=True).values.detach()
    exp = sim.exp()
    denom = (exp * (~eye).float()).sum(1, keepdim=True)
    log_prob = sim - denom.log()
    pos_cnt = pos.sum(1).clamp(min=1)
    loss = -(log_prob * pos.float()).sum(1) / pos_cnt
    return loss[pos.sum(1) > 0].mean()


def train_head(X, y, epochs=300, lr=1e-3):
    head = cluster.build_head()
    opt = torch.optim.Adam(head.parameters(), lr=lr)
    Xt = torch.from_numpy(X.astype(np.float32))
    yt = torch.from_numpy(y)
    for _ in range(epochs):
        opt.zero_grad()
        loss = supcon_loss(head(Xt), yt)
        loss.backward()
        opt.step()
    return head


def best_params(embs, mtimes, gt_groups):
    best = (-1, None)
    for thr in np.arange(0.5, 0.95, 0.02):
        for gap in (900, 1800, 3600):
            g = cluster.cluster(embs, mtimes, list(range(len(embs))),
                                cos_thr=float(thr), session_gap=gap)
            f = pair_f1(g, gt_groups)
            if f > best[0]:
                best = (f, (round(float(thr), 2), gap))
    return best


def main():
    torch.set_num_threads(6)
    labels = json.load(open(LABELS, encoding="utf-8"))
    import csv
    verdict = {r["file"]: r["verdict"] for r in csv.DictReader(
        open(os.path.join(HERE, "output", "qc_results.csv"), encoding="utf-8-sig"))}
    names = sorted(f for f in os.listdir(SRC) if f.lower().endswith(".jpg"))
    files = [f for f in names if verdict.get(f) != "reject"
             and labels.get(f, {}).get("event") not in (None, "", 0)]
    y = np.array([labels[f]["event"] for f in files])
    gt_groups = [[i for i in range(len(files)) if y[i] == e] for e in np.unique(y)]
    embs, mtimes = cluster.embed([os.path.join(SRC, f) for f in files])
    print(f"样本 {len(files)} 张, GT 事件 {len(gt_groups)} 组")

    f_raw, p_raw = best_params(embs, mtimes, gt_groups)
    print(f"[基线] 原始嵌入 best pair-F1={f_raw:.3f} params={p_raw}")

    head = train_head(embs, y, epochs=300)
    torch.save(head.state_dict(), os.path.join(HERE, "event_head.pth"))
    with torch.no_grad():
        z = torch.nn.functional.normalize(head(torch.from_numpy(embs.astype(np.float32))), dim=1).numpy()
    f_proj, p_proj = best_params(z, mtimes, gt_groups)
    print(f"[投影头] in-sample best pair-F1={f_proj:.3f} params={p_proj}")

    # 留一事件交叉验证(泛化能力)
    loeo = []
    for e in np.unique(y):
        tr = y != e
        h = train_head(embs[tr], y[tr], epochs=150)
        with torch.no_grad():
            zz = torch.nn.functional.normalize(h(torch.from_numpy(embs.astype(np.float32))), dim=1).numpy()
        g = cluster.cluster(zz, mtimes, list(range(len(zz))), cos_thr=p_proj[0], session_gap=p_proj[1])
        # 只评估 held-out 事件涉及的 pair
        te_idx = [i for i in range(len(y)) if y[i] == e]
        gt_te = [[i for i in te_idx]]
        pr_te = [gg for gg in g if set(gg) & set(te_idx)]
        loeo.append(pair_f1(pr_te, gt_te))
    print(f"[LOEO] 留一事件平均 pair-F1={np.mean(loeo):.3f} (min={min(loeo):.3f})")

    json.dump(dict(cos_thr=p_proj[0], session_gap=p_proj[1], pair_f1=round(f_proj, 3)),
              open(os.path.join(HERE, "tuned_params.json"), "w", encoding="utf-8"))
    print(f"已保存 event_head.pth + tuned_params.json (cos_thr={p_proj[0]}, gap={p_proj[1]})")


if __name__ == "__main__":
    main()
