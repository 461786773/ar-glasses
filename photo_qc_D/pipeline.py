# -*- coding: utf-8 -*-
"""照片质检 + 事件聚类 两阶段管线（入口）
阶段1 质量删选 -> 阶段2 事件聚类 -> 缩略图/结果/HTML 可视化

用法:
  python pipeline.py --src "D:\\脑电项目\\BiAi\\测试数据\\拍照测试\\jilipic"
  python pipeline.py --src <目录> --out <输出目录> --workers 8 --cos-thr 0.77 --copy
输出(默认 <脚本目录>/output):
  qc_results.csv   阶段1 全量指标+判定
  events.csv       阶段2 事件归属
  results.json     完整结果(HTML 数据源)
  thumbs/          缩略图
  photo-qc-report.html  可视化功能检测台
  分拣/            (--copy 时) 好图按事件分文件夹, 废片单独存放; 原图不动
"""
import os
import sys
import csv
import json
import time
import shutil
import argparse
from datetime import datetime, timezone, timedelta

import cv2
import numpy as np

import qc

TZ = timezone(timedelta(hours=8))


def ts_str(ts):
    return datetime.fromtimestamp(ts, TZ).strftime("%Y-%m-%d %H:%M:%S")


def make_thumbs(files, out_dir, size=480):
    tdir = os.path.join(out_dir, "thumbs")
    os.makedirs(tdir, exist_ok=True)
    cv2.setNumThreads(2)
    for p in files:
        dst = os.path.join(tdir, os.path.basename(p))
        if os.path.exists(dst):
            continue
        img = cv2.imdecode(np.fromfile(p, np.uint8), cv2.IMREAD_REDUCED_COLOR_8)
        if img is None:
            continue
        h, w = img.shape[:2]
        s = size / max(h, w)
        if s < 1:
            img = cv2.resize(img, (int(w * s), int(h * s)), interpolation=cv2.INTER_AREA)
        ok, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 72])
        if ok:
            buf.tofile(dst)
    return tdir


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default=r"D:\脑电项目\BiAi\测试数据\拍照测试\jilipic")
    ap.add_argument("--out", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "output"))
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--cos-thr", type=float, default=None)
    ap.add_argument("--session-gap", type=int, default=None)
    ap.add_argument("--thumb", type=int, default=480)
    ap.add_argument("--quality-algo", default="base", choices=["base", "B", "D"],
                    help="阶段1.5 质量模型: base/B(头前拼接)/D(双分支); E 已评估排除")
    ap.add_argument("--copy", action="store_true", help="按判定/事件复制分拣(原图不动)")
    ap.add_argument("--no-feedback", action="store_true",
                    help="禁用 keep/bad 人工覆盖(干净算法测试); 真实标签仍仅作对比显示")
    args = ap.parse_args()
    # 标定参数优先(tuned_params.json), 其次命令行, 最后默认
    tp = os.path.join(os.path.dirname(os.path.abspath(__file__)), "tuned_params.json")
    tuned = json.load(open(tp, encoding="utf-8")) if os.path.exists(tp) else {}
    if args.cos_thr is None:
        args.cos_thr = tuned.get("cos_thr", 0.77)
    if args.session_gap is None:
        args.session_gap = tuned.get("session_gap", 1800)

    os.makedirs(args.out, exist_ok=True)
    import cluster  # 延迟导入: 避免 Windows 子进程 spawn 时重复加载 torch
    import visualize
    files = [os.path.join(args.src, f) for f in sorted(os.listdir(args.src))
             if f.lower().endswith((".jpg", ".jpeg", ".png"))]
    if not files:
        print("源目录无图片"); return
    names = [os.path.basename(f) for f in files]
    timings = {}

    # ---------- 阶段1: 质量删选 ----------
    t0 = time.perf_counter()
    rows = qc.run_qc(files, workers=args.workers)
    timings["qc_s"] = round(time.perf_counter() - t0, 2)
    by_name = {r["file"]: r for r in rows}

    # 人工确认覆盖(全量行, 含经典硬判废): 白名单强制keep / 黑名单强制reject
    here = os.path.dirname(os.path.abspath(__file__))
    wl = set() if args.no_feedback else (
        {ln.strip() for ln in open(os.path.join(here, "keep_list.txt"), encoding="utf-8")
         if ln.strip()} if os.path.exists(os.path.join(here, "keep_list.txt")) else set())
    bl = set() if args.no_feedback else (
        {ln.strip() for ln in open(os.path.join(here, "bad_list.txt"), encoding="utf-8")
         if ln.strip()} if os.path.exists(os.path.join(here, "bad_list.txt")) else set())
    for r in rows:
        if r["file"] in wl:
            r["verdict"], r["reasons"] = "keep", []
        elif r["file"] in bl:
            r["verdict"], r["reasons"] = "reject", r["reasons"] + ["人工确认废片"]

    # ---------- 阶段1.5: 轻量废片分类器(串联经典规则) ----------
    import classify
    t0 = time.perf_counter()
    wl_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "keep_list.txt")
    whitelist = set()
    if os.path.exists(wl_path) and not args.no_feedback:
        whitelist = {ln.strip() for ln in open(wl_path, encoding="utf-8") if ln.strip()}
    bl_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "bad_list.txt")
    badlist = set()
    if os.path.exists(bl_path) and not args.no_feedback:
        badlist = {ln.strip() for ln in open(bl_path, encoding="utf-8") if ln.strip()}
    surv = [i for i, nm in enumerate(names)
            if nm in by_name and by_name[nm]["verdict"] != "reject"]
    q3 = os.path.join(here, "quality_clf.pth")
    algo_req = args.quality_algo
    algo = algo_req
    mpath = q3 if algo == "base" else classify.algo_path(algo)
    if algo != "base" and not os.path.exists(mpath):
        print(f"[阶段1.5] 未找到 {os.path.basename(mpath)}，回退 base")
        algo = "base"
        mpath = q3
    if not os.path.exists(mpath):
        mpath = classify.WEIGHTS
    model = None
    nclass = 0
    clf_uses_metrics = False
    if os.path.exists(mpath) and surv:
        model, nclass = classify.load_model(mpath, algo=algo)
        clf_uses_metrics = classify.needs_metrics(model)
        mets = [qc.metric_vector(by_name[names[i]]) for i in surv] if clf_uses_metrics else None
        probs = classify.predict([files[i] for i in surv], model=model, metrics=mets)
        print(f"[阶段1.5] 质量算法={algo} ({os.path.basename(mpath)})"
              f"{' +17维指标' if clf_uses_metrics else ''}")
        for k, i in enumerate(surv):
            r = by_name[names[i]]
            if names[i] in badlist:
                r["verdict"] = "reject"
                r["reasons"] = r["reasons"] + ["人工确认废片"]
                r["p_bad"] = round(float(probs[k, -1]), 4)
                continue
            if names[i] in whitelist:
                r["verdict"] = "keep"   # 用户确认好图, 强制保留(覆盖经典复检/误判)
                r["reasons"] = []
                r["p_bad"] = round(float(probs[k, -1]), 4)
                continue
            if nclass == 3:
                p_sharp, p_mid, p_blur = (float(probs[k, 0]), float(probs[k, 1]), float(probs[k, 2]))
                r["p_bad"] = round(p_blur, 4)
                hard = r["verdict"] == "reject"      # 经典硬判废
                crev = r["verdict"] == "review"      # 经典复检
                if p_blur > 0.4:                     # 平衡阈值: 保召回且少误伤好图
                    r["verdict"] = "reject"
                    r["reasons"] = r["reasons"] + ["模型判废"]
                elif 0.24 < p_blur <= 0.4 and (
                        (r["block_med"] < 50 and r["sharp_frac"] < 0.7) or
                        (r["block_med"] < 70 and 0.6 <= r["sharp_frac"] < 0.8)):
                    r["verdict"] = "reject"          # 模型不确定区+分块二次裁决
                    r["reasons"] = r["reasons"] + ["模型+分块模糊"]
                elif hard:
                    pass                             # 保留经典硬判废
                elif p_mid > 0.4:
                    r["verdict"] = "review"
                    r["reasons"] = ["模型中间"]
                elif crev and p_sharp < 0.4:
                    pass                             # 经典复检且模型不确信清晰
                else:
                    r["verdict"] = "keep"            # 模型确信清晰, 覆盖经典复检(暗光好图)
                    r["reasons"] = []
            else:
                p = float(probs[k, 1])
                r["p_bad"] = round(p, 4)
                classical_review = r["verdict"] == "review"
                if p > 0.5 or (classical_review and p > 0.3):
                    r["verdict"] = "reject"
                    r["reasons"] = r["reasons"] + ["模型判废"]
                elif p > 0.45 and r["verdict"] == "keep":
                    r["verdict"] = "review"
                    r["reasons"] = ["模型嫌疑"]
        print(f"[阶段1.5] {'三分类' if nclass==3 else '二分类'}模型 {len(surv)} 张 {time.perf_counter()-t0:.2f}s 白名单{len(whitelist)}")
    timings["clf_s"] = round(time.perf_counter() - t0, 2)

    cnt = {v: sum(1 for r in rows if r["verdict"] == v) for v in ("keep", "review", "reject")}
    print(f"[阶段1] {len(rows)} 张 {timings['qc_s']}s -> keep={cnt['keep']} "
          f"review={cnt['review']} reject={cnt['reject']}")
    fields = ["file"] + qc.METRIC_KEYS + ["verdict", "reasons"]
    if any("p_bad" in r for r in rows):
        fields.append("p_bad")
    with open(os.path.join(args.out, "qc_results.csv"), "w", newline="", encoding="utf-8-sig") as fp:
        w = csv.DictWriter(fp, fieldnames=fields, restval="")
        w.writeheader()
        for r in rows:
            rr = dict(r); rr["reasons"] = "+".join(r["reasons"])
            w.writerow(rr)

    # ---------- 阶段2: 事件聚类(仅存活图) ----------
    t0 = time.perf_counter()
    active = [i for i, nm in enumerate(names)
              if nm in by_name and by_name[nm]["verdict"] != "reject"]
    embs, mtimes = cluster.embed([files[i] for i in active])
    embs = cluster.project(embs)   # 监督投影头(若存在)提升事件判别力
    timings["embed_s"] = round(time.perf_counter() - t0, 2)
    t0 = time.perf_counter()
    groups = cluster.cluster(embs, mtimes, list(range(len(active))),
                             cos_thr=args.cos_thr, session_gap=args.session_gap)
    timings["cluster_s"] = round(time.perf_counter() - t0, 2)

    file2event = {nm: "废片" for nm in names if by_name.get(nm, {}).get("verdict") == "reject"}
    events = []
    for gi, g in enumerate(groups, 1):
        tag = f"event_{gi:02d}"
        gidx = sorted(g, key=lambda k: mtimes[k])
        members = [names[active[k]] for k in gidx]
        for nm in members:
            file2event[nm] = tag
        events.append(dict(id=tag, files=members, count=len(members),
                           start=ts_str(mtimes[gidx[0]]), end=ts_str(mtimes[gidx[-1]])))
    for nm in names:
        file2event.setdefault(nm, "未分组")
    print(f"[阶段2] {len(active)} 张存活图 {timings['embed_s']}s嵌入 -> {len(events)} 个事件")

    with open(os.path.join(args.out, "events.csv"), "w", newline="", encoding="utf-8-sig") as fp:
        w = csv.writer(fp)
        w.writerow(["file", "event", "verdict", "reasons"])
        for nm in names:
            r = by_name.get(nm, {})
            w.writerow([nm, file2event[nm], r.get("verdict", ""), "+".join(r.get("reasons", []))])

    # ---------- 缩略图 + 结果 ----------
    t0 = time.perf_counter()
    make_thumbs(files, args.out, size=args.thumb)
    timings["thumb_s"] = round(time.perf_counter() - t0, 2)

    images = []
    lp = os.path.join(os.path.dirname(os.path.abspath(__file__)), "labels.json")
    labels = json.load(open(lp, encoding="utf-8")) if os.path.exists(lp) else {}
    for nm in names:
        r = by_name.get(nm)
        if not r:
            continue
        m = {k: (round(v, 4) if isinstance(v, float) else v) for k, v in r.items()
             if k not in ("verdict", "reasons")}
        m["p_bad"] = r.get("p_bad", 0.0)
        gl = labels.get(nm, {})
        images.append(dict(file=nm, thumb=f"thumbs/{nm}", verdict=r["verdict"],
                           reasons=r["reasons"], event=file2event[nm], metrics=m,
                           gt=dict(quality=gl.get("quality", ""), event=gl.get("event", "")),
                           mtime=ts_str(os.path.getmtime(os.path.join(args.src, nm)))))
    gtm = {"sharp": "keep", "mid": "review", "reject": "reject"}
    gt_n = sum(1 for im in images if im["gt"].get("quality") in gtm)
    gt_a = sum(1 for im in images
               if gtm.get(im["gt"].get("quality")) == im["verdict"])
    results = dict(
        generated_at=ts_str(time.time()), src=args.src,
        stats=dict(total=len(images), **cnt, events=len(events),
                   gt_quality_n=gt_n, gt_quality_agree=gt_a),
        timings=timings, total_s=round(sum(timings.values()), 2),
        no_feedback=bool(args.no_feedback),
        thresholds=qc.THRESHOLDS,
        quality_algo=algo, quality_algo_requested=algo_req,
        quality_params=dict(algo=algo, requested=algo_req,
                            model=os.path.basename(mpath), nclass=nclass,
                            uses_metrics=clf_uses_metrics),
        cluster_params=dict(cos_thr=args.cos_thr, session_gap=args.session_gap,
                            model="MobileNetV3-Small(2.5M)"),
        images=images, events=events)
    with open(os.path.join(args.out, "results.json"), "w", encoding="utf-8") as fp:
        json.dump(results, fp, ensure_ascii=False)

    html_path = visualize.build_html(results, args.out)
    print(f"[输出] {html_path}")

    # ---------- 可选分拣 ----------
    if args.copy:
        root = os.path.join(args.out, "分拣")
        if os.path.exists(root):
            shutil.rmtree(root)  # 清理上次分拣, 避免残留旧事件文件夹
        for im in images:
            sub = "废片" if im["verdict"] == "reject" else im["event"]
            dst = os.path.join(root, sub)
            os.makedirs(dst, exist_ok=True)
            shutil.copy2(os.path.join(args.src, im["file"]), os.path.join(dst, im["file"]))
        print(f"[分拣] 已复制到 {root} (原图未动)")


if __name__ == "__main__":
    main()
