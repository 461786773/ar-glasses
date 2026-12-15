# -*- coding: utf-8 -*-
"""阶段2: 事件聚类（MobileNetV3-Small 嵌入 + 时间会话切分 + 平均链接层次聚类）
仅对阶段1存活图(keep/review)聚类; 废片不参与, 避免糊图嵌入互相吸附。
"""
import os
import cv2
import numpy as np
import torch
import torchvision
from sklearn.cluster import AgglomerativeClustering

HERE = os.path.dirname(os.path.abspath(__file__))


def build_head():
    return torch.nn.Sequential(torch.nn.Linear(576, 256), torch.nn.ReLU(),
                               torch.nn.Linear(256, 128))


def project(embs):
    """若存在监督投影头 event_head.pth, 将嵌入投影到事件判别空间"""
    p = os.path.join(HERE, "event_head.pth")
    if not os.path.exists(p):
        return embs
    head = build_head()
    head.load_state_dict(torch.load(p, map_location="cpu", weights_only=True))
    head.eval()
    with torch.no_grad():
        z = head(torch.from_numpy(embs.astype(np.float32)))
        z = torch.nn.functional.normalize(z, dim=1)
    return z.numpy()

MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


def load_model():
    m = torchvision.models.mobilenet_v3_small(weights=None)
    local = os.path.join(HERE, "mobilenet_v3_small.pth")
    if os.path.exists(local):
        # 离线包自带骨干权重, 避免首次运行下载
        m.load_state_dict(torch.load(local, map_location="cpu", weights_only=True))
    else:
        m.load_state_dict(
            torchvision.models.MobileNet_V3_Small_Weights.DEFAULT.get_state_dict(progress=False))
    m.eval()
    return torch.nn.Sequential(*list(m.children())[:-1])  # 576 维嵌入


def embed(files, batch=16, threads=6):
    torch.set_num_threads(threads)
    cv2.setNumThreads(2)
    model = load_model()
    embs, mtimes = [], []
    with torch.no_grad():
        buf_x, buf_i = [], []
        for i, p in enumerate(files):
            img = cv2.imdecode(np.fromfile(p, np.uint8), cv2.IMREAD_REDUCED_COLOR_4)
            img = cv2.resize(img, (224, 224), interpolation=cv2.INTER_AREA)
            img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
            buf_x.append(((img - MEAN) / STD).transpose(2, 0, 1))
            buf_i.append(i)
            mtimes.append(os.path.getmtime(p))
            if len(buf_x) == batch or i == len(files) - 1:
                f = model(torch.from_numpy(np.stack(buf_x))).flatten(1)
                f = torch.nn.functional.normalize(f, dim=1)
                for k, bi in enumerate(buf_i):
                    while len(embs) <= bi:
                        embs.append(None)
                    embs[bi] = f[k].numpy()
                buf_x, buf_i = [], []
    return np.stack(embs), np.array(mtimes)


def cluster(embs, mtimes, active, cos_thr=0.77, session_gap=1800):
    """会话切分(间隔>session_gap秒) + 会话内平均链接层次聚类(cosine)。
    返回按时间排序的组(下标列表)。平均链接避免单链接链式漂移。"""
    idx = sorted(active, key=lambda k: mtimes[k])
    if not idx:
        return []
    sessions, cur = [], [idx[0]]
    for k in idx[1:]:
        if mtimes[k] - mtimes[cur[-1]] > session_gap:
            sessions.append(cur)
            cur = [k]
        else:
            cur.append(k)
    sessions.append(cur)

    groups = []
    for s in sessions:
        if len(s) == 1:
            groups.append(s)
            continue
        lab = AgglomerativeClustering(
            n_clusters=None, distance_threshold=1 - cos_thr,
            metric="cosine", linkage="average").fit_predict(embs[s])
        for c in np.unique(lab):
            groups.append([s[i] for i in np.where(lab == c)[0]])
    return sorted(groups, key=lambda g: min(mtimes[k] for k in g))
