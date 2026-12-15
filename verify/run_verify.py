"""
验证脚本：用 photo/ 里的真实照片派生带标签测试集，跑 kport.py 的实现，
输出《算法说明》中各条断言是否成立的实测结果。
"""
import os
import csv
import json
import math
import cv2
import numpy as np

import kport as K

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PHOTO_DIR = os.path.join(BASE_DIR, "photo")
OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out")
os.makedirs(OUT_DIR, exist_ok=True)


def load_rgb(path):
    img = cv2.imread(path, cv2.IMREAD_COLOR)
    if img is None:
        return None
    return cv2.cvtColor(img, cv2.COLOR_BGR2RGB)


def jpeg_roundtrip(img, quality):
    ok, buf = cv2.imencode(".jpg", cv2.cvtColor(img, cv2.COLOR_RGB2BGR),
                           [cv2.IMWRITE_JPEG_QUALITY, quality])
    return cv2.cvtColor(cv2.imdecode(buf, cv2.IMREAD_COLOR), cv2.COLOR_BGR2RGB)


def resize_scale(img, f):
    return cv2.resize(img, (int(img.shape[1] * f), int(img.shape[0] * f)),
                      interpolation=cv2.INTER_AREA)


def center_crop(img, keep):
    h, w = img.shape[:2]
    nh, nw = int(h * keep), int(w * keep)
    y0, x0 = (h - nh) // 2, (w - nw) // 2
    return img[y0:y0 + nh, x0:x0 + nw]


def brightness(img, gain, bias):
    return np.clip(img.astype(np.float32) * gain + bias, 0, 255).astype(np.uint8)


def motion_blur(img, k=11):
    kernel = np.zeros((k, k), np.float32)
    kernel[k // 2, :] = 1.0 / k
    return cv2.filter2D(img, -1, kernel)


def gauss_blur(img, sigma=1.5):
    return cv2.GaussianBlur(img, (5, 5), sigma)


def fps(arr, nd=4):
    return [round(float(v), nd) for v in arr]


def pct(arr, q):
    return float(np.percentile(np.asarray(arr), q))


def main():
    report = []
    log = report.append

    # ---------- 载入底图 ----------
    paths = sorted(f for f in os.listdir(PHOTO_DIR)
                   if f.lower().endswith((".jpg", ".jpeg", ".png")))
    bases = {}
    for i, fn in enumerate(paths):
        img = load_rgb(os.path.join(PHOTO_DIR, fn))
        if img is not None:
            bases[chr(ord("A") + i)] = img
    names = sorted(bases)
    log("## 0. 底图\n")
    log("| 代号 | 文件 | 分辨率 |")
    log("|---|---|---|")
    for n in names:
        h, w = bases[n].shape[:2]
        log("| %s | %s | %dx%d |" % (n, paths[names.index(n)], w, h))
    log("")

    # ---------- 派生变体 ----------
    variants = {}
    for n in names:
        b = bases[n]
        variants[(n, "orig")] = b
        variants[(n, "resave95")] = jpeg_roundtrip(b, 95)
        variants[(n, "jpeg60")] = jpeg_roundtrip(b, 60)
        variants[(n, "scale50")] = resize_scale(b, 0.5)
        variants[(n, "crop70")] = center_crop(b, 0.70)
        variants[(n, "bright15")] = brightness(b, 1.15, 20)
        variants[(n, "mblur11")] = motion_blur(b, 11)
        variants[(n, "gauss15")] = gauss_blur(b, 1.5)

    # ================= 测试 1：哈希确定性与鲁棒性 =================
    log("## 1. 感知哈希（DCT aHash 256bit）\n")
    det_ok = True
    for n in names:
        h1 = K.ahash_256(variants[(n, "orig")])
        h2 = K.ahash_256(variants[(n, "orig")])
        if not np.array_equal(h1, h2):
            det_ok = False
    log("- 同一图重复计算两次是否逐位一致：**%s**" % ("是" if det_ok else "否"))
    log("- 位宽：%d bit" % len(K.ahash_256(variants[(names[0], "orig")])))
    log("")

    log("**同图变体对的汉明距离**（文档：≤31 视为召回，约 12%）\n")
    log("| 底图 | 变体 | 汉明 | 归一化 | ≤31? |")
    log("|---|---|---|---|---|")
    pos_hamming = []
    for n in names:
        h0 = K.ahash_256(variants[(n, "orig")])
        for v in ["resave95", "jpeg60", "scale50", "crop70", "bright15", "mblur11", "gauss15"]:
            d = K.hamming(h0, K.ahash_256(variants[(n, v)]))
            pos_hamming.append((n, v, d))
            log("| %s | %s | %d | %.3f | %s |" % (n, v, d, d / 256.0, "是" if d <= 31 else "否"))
    log("")

    log("**不同底图之间的汉明距离**（应当远大于 31，否则误召回）\n")
    log("| 图A | 图B | 汉明 | 归一化 | >31? |")
    log("|---|---|---|---|---|")
    neg_hamming = []
    for i in range(len(names)):
        for j in range(i + 1, len(names)):
            a, b = names[i], names[j]
            d = K.hamming(K.ahash_256(variants[(a, "orig")]), K.ahash_256(variants[(b, "orig")]))
            neg_hamming.append(d)
            log("| %s | %s | %d | %.3f | %s |" % (a, b, d, d / 256.0, "是" if d > 31 else "否"))
    log("")

    pos_d = [d for _, _, d in pos_hamming]
    log("- 同图变体：min=%d, median=%d, max=%d；超过 31 的有 **%d/%d**"
        % (min(pos_d), int(np.median(pos_d)), max(pos_d),
           sum(1 for d in pos_d if d > 31), len(pos_d)))
    log("- 不同图：min=%d, median=%d；被误召回（≤31）的有 **%d/%d**"
        % (min(neg_hamming), int(np.median(neg_hamming)),
           sum(1 for d in neg_hamming if d <= 31), len(neg_hamming)))
    log("")

    # ================= 测试 2：SSIM 公式 =================
    log("## 2. 全局 SSIM 公式核对\n")
    log("Kotlin 实际计算的是：`num=(2+c1)*muX*muY`，`den=(2+c2)*covXY+muX²+muY²`；")
    log("标准 SSIM 应为：`num=(2*muX*muY+c1)*(2*covXY+c2)`，`den=(muX²+muY²+c1)*(varX+varY+c2)`。\n")

    ssim_rows = []
    a0 = variants[(names[0], "orig")]
    target_h, target_w = a0.shape[:2]
    ref = cv2.cvtColor(cv2.resize(a0, (target_w, target_h)), cv2.COLOR_RGB2GRAY)
    H_id = np.eye(3, dtype=np.float64)

    def ssim_pair(gray_b, label):
        kotlin_v, valid_px, std_v = K.aligned_ssim(ref, gray_b, H_id)
        ssim_rows.append((label, kotlin_v, std_v, valid_px))
        return kotlin_v, std_v, valid_px

    cases_ssim = [("同图（自身）", ref)]
    for v in ["resave95", "jpeg60", "scale50", "bright15", "gauss15"]:
        g = cv2.cvtColor(cv2.resize(variants[(names[0], v)], (target_w, target_h)), cv2.COLOR_RGB2GRAY)
        cases_ssim.append((v, g))
    for n in names[1:]:
        g = cv2.cvtColor(cv2.resize(variants[(n, "orig")], (target_w, target_h)), cv2.COLOR_RGB2GRAY)
        cases_ssim.append(("不同图 " + n, g))

    log("| 图对 | Kotlin 版 SSIM | 标准 SSIM | 有效像素 | 文档判据(Kotlin值) |")
    log("|---|---|---|---|---|")
    for label, g in cases_ssim:
        kv, sv, vp = ssim_pair(g, label)
        if kv is None:
            verdict = "无效（有效区过小）"
        elif kv >= 0.97:
            verdict = "hard_excluded（判重）"
        elif kv >= 0.80:
            verdict = "soft_similar"
        else:
            verdict = "distinct"
        log("| %s | %.4f | %s | %d | %s |"
            % (label, kv if kv is not None else -1,
               ("%.4f" % sv) if sv is not None else "-", vp, verdict))
    log("")

    kotlin_vals = [r[1] for r in ssim_rows if r[1] is not None]
    std_vals = [r[2] for r in ssim_rows if r[2] is not None]
    diff_ident = [abs(r[1] - r[2]) for r in ssim_rows if r[1] is not None and r[2] is not None]
    log("- Kotlin 版取值范围：[%.4f, %.4f]" % (min(kotlin_vals), max(kotlin_vals)))
    log("- 标准 SSIM 取值范围：[%.4f, %.4f]" % (min(std_vals), max(std_vals)))
    log("- 两者最大偏差：**%.4f**" % max(diff_ident))
    over = sum(1 for v in kotlin_vals if v >= 0.97)
    log("- Kotlin 版下 ≥0.97（会被判重）的图对：**%d/%d**，其中包含 %d 组不同底图"
        % (over, len(kotlin_vals), sum(1 for r in ssim_rows
                                       if r[1] is not None and r[1] >= 0.97 and r[0].startswith("不同图"))))
    log("")

    # ================= 测试 3：带标签批次的判定行为 =================
    log("## 3. 端到端判定（9 张一批，模拟 HybridDetector.detect）\n")

    batch = [
        ("A_orig", variants[(names[0], "orig")], 0.0),
        ("A_resave95", variants[(names[0], "resave95")], 1.0),
        ("A_jpeg60", variants[(names[0], "jpeg60")], 2.0),
        ("A_scale50", variants[(names[0], "scale50")], 3.0),
        ("A_crop70", variants[(names[0], "crop70")], 4.0),
        ("A_bright15", variants[(names[0], "bright15")], 5.0),
        ("B_orig", variants[(names[1], "orig")], 6.0),
        ("C_orig", variants[(names[2], "orig")], 7.0),
        ("D_orig", variants[(names[3], "orig")], 8.0),
    ]
    items = [{"id": bid, "rgb": img.copy(), "t": t} for bid, img, t in batch]
    results = K.detect(items)

    # 真值定义：只要两张图派生自同一张底图，就是"重复"
    def same_base(id_a, id_b):
        return id_a.split("_")[0] == id_b.split("_")[0]

    truth = {}
    for r in results:
        key = tuple(sorted((r["idA"], r["idB"])))
        truth[key] = same_base(r["idA"], r["idB"])

    log("| 图对 | 真值 | 状态 | inliers | coverage | ssim(Kotlin) | 哈希 | CLIP cos |")
    log("|---|---|---|---|---|---|---|---|")
    mis = []
    for r in sorted(results, key=lambda x: (x["idA"], x["idB"])):
        key = tuple(sorted((r["idA"], r["idB"])))
        is_dup = truth[key]
        mark = ""
        if r["hard_excluded"] and not is_dup:
            mark = " ❌误删"
        elif not r["hard_excluded"] and is_dup:
            mark = " ⚠️漏检"
        log("| %s - %s | %s | %s%s | %d | %.3f | %s | %d | %s |"
            % (r["idA"], r["idB"], "重复" if is_dup else "不同", r["status"], mark,
               r["orb_inliers"], r["orb_coverage"],
               ("%.4f" % r["global_ssim"]) if r["global_ssim"] is not None else "-",
               r["pdq_hamming"],
               ("%.3f" % r["clip_cosine"]) if r["clip_cosine"] is not None else "-"))
        if mark:
            mis.append((r["idA"], r["idB"], is_dup, r["status"]))

    tp = sum(1 for r in results if r["hard_excluded"] and truth[tuple(sorted((r["idA"], r["idB"])))])
    fp = sum(1 for r in results if r["hard_excluded"] and not truth[tuple(sorted((r["idA"], r["idB"])))])
    fn = sum(1 for r in results if not r["hard_excluded"] and truth[tuple(sorted((r["idA"], r["idB"])))])
    negatives = sum(1 for k, v in truth.items() if not v)
    # 跨底图被标 similar_scene 的数量（会降低多样性精选的概率）
    cross_similar = 0
    for r in results:
        key = tuple(sorted((r["idA"], r["idB"])))
        if not truth[key] and (r["similar_scene"] or "similar" in r["status"]):
            cross_similar += 1
    log("")
    log("- 同图变体对（真值=重复，共 %d 对）：判重命中 **%d/%d**，漏检 %d"
        % (tp + fn, tp, tp + fn, fn))
    log("- 跨底图对（真值=不同，共 %d 对）：被硬判重 **%d 对**（误删率 %.1f%%）"
        % (negatives, fp, 100.0 * fp / negatives if negatives else 0.0))
    log("- 跨底图对中仍被标为相似场景（similar_scene/soft）的有 **%d/%d**，"
        "文档称这类会「降低同时入选概率」，即不同场景之间也会互相压制"
        % (cross_similar, negatives))
    log("")

    # 写出 pairs.csv
    with open(os.path.join(OUT_DIR, "pairs.csv"), "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["idA", "idB", "truth_dup", "status", "hard_excluded", "orb_inliers",
                    "orb_coverage", "global_ssim", "pdq_hamming", "clip_cosine", "recall_sources"])
        for r in sorted(results, key=lambda x: (x["idA"], x["idB"])):
            key = tuple(sorted((r["idA"], r["idB"])))
            w.writerow([r["idA"], r["idB"], truth[key], r["status"], r["hard_excluded"],
                        r["orb_inliers"], "%.4f" % r["orb_coverage"],
                        "" if r["global_ssim"] is None else "%.4f" % r["global_ssim"],
                        r["pdq_hamming"],
                        "" if r["clip_cosine"] is None else "%.4f" % r["clip_cosine"],
                        "|".join(r["recall_sources"])])

    # ================= 测试 4：质量分 =================
    log("## 4. 质量分（QualityBackend）\n")
    h, w = bases[names[0]].shape[:2]
    white = np.full((h, w, 3), 255, np.uint8)
    black = np.zeros((h, w, 3), np.uint8)
    gray = np.full((h, w, 3), 128, np.uint8)
    checker = (np.indices((h, w)).sum(axis=0) // 8 % 2 * 255).astype(np.uint8)
    checker = np.stack([checker] * 3, axis=-1)
    over = np.clip(bases[names[0]].astype(np.float32) * 1.6 + 90, 0, 255).astype(np.uint8)
    under = np.clip(bases[names[0]].astype(np.float32) * 0.04, 0, 255).astype(np.uint8)

    quality_cases = [("%s_orig" % n, bases[n]) for n in names]
    quality_cases += [
        ("synthetic_white", white), ("synthetic_black", black),
        ("synthetic_gray", gray), ("synthetic_checker", checker),
        ("A_overexposed", over), ("A_underexposed", under),
    ]

    log("| 图像 | score | gate | 原因 | 分块Lap | Tenengrad | 暗比 | 亮比 | 拖影 | fallback |")
    log("|---|---|---|---|---|---|---|---|---|---|")
    qrows = []
    for label, img in quality_cases:
        q = K.quality_score(img)
        qrows.append((label, q))
        log("| %s | %.4f | %s | %s | %.1f | %.1f | %.3f | %.3f | %.3f | %s |"
            % (label, q["score"], q["gate_pass"], ",".join(q["gate_reasons"]) or "-",
               q["blocked_laplacian"], q["tenengrad"], q["dark_ratio"], q["bright_ratio"],
               q["motion_penalty"], q["fallback"]))
    log("")

    # 门控 ×0.1 校验
    for label, img in [("A_overexposed", over), ("A_underexposed", under)]:
        q = K.quality_score(img)
        ungated = (q["score"] / 0.1) if q["gate_reasons"] else None
        log("- %s：gate_pass=%s，score=%.4f，还原未惩罚分数=%s"
            % (label, q["gate_pass"], q["score"],
               ("%.4f" % ungated) if ungated else "N/A（未触发门控）"))
    log("")

    with open(os.path.join(OUT_DIR, "quality.csv"), "w", newline="") as f:
        w_ = csv.writer(f)
        w_.writerow(["image", "score", "gate_pass", "gate_reasons", "blocked_laplacian",
                     "tenengrad", "dark_ratio", "bright_ratio", "motion_penalty",
                     "effective_fraction", "fallback"])
        for label, q in qrows:
            w_.writerow([label, "%.4f" % q["score"], q["gate_pass"],
                         "|".join(q["gate_reasons"]), "%.2f" % q["blocked_laplacian"],
                         "%.2f" % q["tenengrad"], "%.4f" % q["dark_ratio"],
                         "%.4f" % q["bright_ratio"], "%.4f" % q["motion_penalty"],
                         "%.4f" % q["effective_fraction"], q["fallback"]])

    # ================= 测试 5：覆盖率阈值随分辨率松动 =================
    log("## 5. `minCov = max(0.25 * resizeScale^6, 1e-4)` 的实际效果\n")
    log("| 原图长边 | resizeScale | minCov | ratioThr | 含义 |")
    log("|---|---|---|---|---|")
    for long_side in [1280, 1920, 2560, 3024, 4000, 4608]:
        scale = min(1.0, K.MAX_SIDE / float(long_side))
        min_cov = max(0.25 * math.pow(scale, 6.0), 0.0001)
        ratio_thr = max(0.30, 0.45 * math.pow(scale, 0.5))
        log("| %d | %.3f | %.6f | %.3f | 覆盖率只需 %.3f%% 即可过判重 |"
            % (long_side, scale, min_cov, ratio_thr, min_cov * 100))
    log("")

    # ================= 测试 6：9 张 vs 10 张 分桶突变 =================
    log("## 6. 时间分桶在 10 张处行为突变\n")
    log("构造：同一张图与其 JPEG 重存版，拍摄时间相差 600 秒（远超 120s 窗口）。\n")
    log("| 候选数 | 该图对是否进入比较 | 状态 | 说明 |")
    log("|---|---|---|---|")
    for total in [9, 10]:
        b_items = [{"id": "A_orig", "rgb": variants[(names[0], "orig")].copy(), "t": 0.0},
                   {"id": "A_resave", "rgb": variants[(names[0], "resave95")].copy(), "t": 600.0}]
        filler = 0
        for n in names[1:]:
            for v in ["orig", "resave95"]:
                if len(b_items) >= total:
                    break
                b_items.append({"id": "f%d_%s_%s" % (filler, n, v),
                                "rgb": variants[(n, v)].copy(), "t": 10.0 + filler})
                filler += 1
        b_items = b_items[:total]
        res = K.detect(b_items)
        pair = [r for r in res
                if {r["idA"], r["idB"]} == {"A_orig", "A_resave"}]
        if pair:
            log("| %d | 是 | %s | 进入比较，哈希命中 → 判重 |"
                % (total, pair[0]["status"]))
        else:
            log("| %d | **否** | — | 分桶后不配对，重复被漏检 |" % total)
    log("")

    log("对照：同一对图时间差 200 秒、候选 9 张时\n")
    b_items = [{"id": "A_orig", "rgb": variants[(names[0], "orig")].copy(), "t": 0.0},
               {"id": "A_resave", "rgb": variants[(names[0], "resave95")].copy(), "t": 200.0}]
    filler = 0
    for n in names[1:]:
        for v in ["orig", "resave95"]:
            if len(b_items) >= 9:
                break
            b_items.append({"id": "g%d_%s_%s" % (filler, n, v),
                            "rgb": variants[(n, v)].copy(), "t": 10.0 + filler})
            filler += 1
    res = K.detect(b_items[:9])
    pair = [r for r in res if {r["idA"], r["idB"]} == {"A_orig", "A_resave"}]
    if pair:
        log("- dt=200s：状态=%s，召回源=%s（时间窗未命中，靠哈希召回）"
            % (pair[0]["status"], ",".join(pair[0]["recall_sources"])))
    log("")

    # ================= 测试 3b：局部篡改（文档承诺 4x4 分块 SSIM 拦截） =================
    log("## 3b. 局部内容替换（文档 §6.2 承诺由 4×4 分块 SSIM 最小值发现）\n")
    base_a = variants[(names[0], "orig")]
    hh, ww = base_a.shape[:2]
    y0, y1 = int(hh * 0.20), int(hh * 0.78)
    x0, x1 = int(ww * 0.30), int(ww * 0.90)
    patched = base_a.copy()
    patch_src = cv2.resize(variants[(names[1], "orig")], (x1 - x0, y1 - y0))
    patched[y0:y1, x0:x1] = patch_src
    patch_area = (y1 - y0) * (x1 - x0) / float(hh * ww)

    p_items = [{"id": "A_orig", "rgb": base_a.copy(), "t": 0.0},
               {"id": "A_patched35", "rgb": patched.copy(), "t": 2.0}]
    p_res = K.detect(p_items)
    log("替换区域占全图 **%.1f%%**（用 %s 的像素替换 %s 的中央区域）。" % (patch_area * 100, names[1], names[0]))
    log("按文档：局部替换/遮挡应由分块 SSIM 最小值发现，不应判为 hard_excluded。\n")
    log("| 图对 | 状态 | hard_excluded | inliers | coverage | ssim(Kotlin) |")
    log("|---|---|---|---|---|---|")
    for r in p_res:
        log("| %s - %s | %s | %s | %d | %.3f | %s |"
            % (r["idA"], r["idB"], r["status"], r["hard_excluded"], r["orb_inliers"],
               r["orb_coverage"],
               ("%.4f" % r["global_ssim"]) if r["global_ssim"] is not None else "-"))
    log("")

    # ================= 测试 7：同一批数据，仅改分辨率 =================
    log("## 7. 分辨率敏感性：同一批图，只改分辨率，判重结论是否改变\n")
    batch2 = [(bid, cv2.resize(img, (min(img.shape[1], 1280),
                                     int(img.shape[0] * min(1.0, 1280.0 / max(img.shape[:2]))))),
               t) for bid, img, t in batch]
    items2 = [{"id": bid, "rgb": img.copy(), "t": t} for bid, img, t in batch2]
    results2 = K.detect(items2)
    map2 = {tuple(sorted((r["idA"], r["idB"]))): r for r in results2}

    log("| 图对 | 原分辨率状态 | 缩到≤1280 后状态 | 是否改变 |")
    log("|---|---|---|---|")
    changed = 0
    for r in sorted(results, key=lambda x: (x["idA"], x["idB"])):
        key = tuple(sorted((r["idA"], r["idB"])))
        r2 = map2.get(key)
        if r2 is None:
            continue
        if r["status"] != r2["status"]:
            changed += 1
            log("| %s - %s | %s | %s | **改变** |" % (r["idA"], r["idB"], r["status"], r2["status"]))
    log("")
    log("- 状态发生改变的图对：**%d/%d**" % (changed, len(results)))
    log("- 原因：`resizeScale` 变化 → `minCov = 0.25*scale^6` 从 %.4f 变到 0.25"
        % max(0.25 * math.pow(min(1.0, 1280.0 / max(bases[names[0]].shape[:2])), 6.0), 0.0001))
    log("")

    # ================= 拼图 =================
    tiles = []
    labels = []
    for n in names[:2]:
        for v in ["orig", "resave95", "jpeg60", "scale50", "crop70", "bright15", "mblur11", "gauss15"]:
            img = variants[(n, v)]
            tiles.append(cv2.resize(img, (240, 180)))
            labels.append("%s_%s" % (n, v))
    while len(tiles) % 8 != 0:
        tiles.append(np.zeros((180, 240, 3), np.uint8))
        labels.append("")
    rows = []
    for i in range(0, len(tiles), 8):
        row = []
        for t, lb in zip(tiles[i:i + 8], labels[i:i + 8]):
            canv = t.copy()
            cv2.putText(canv, lb, (5, 16), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (0, 0, 0), 3)
            cv2.putText(canv, lb, (5, 16), cv2.FONT_HERSHEY_SIMPLEX, 0.45, (255, 255, 255), 1)
            row.append(canv)
        rows.append(np.hstack(row))
    montage = np.vstack(rows)
    cv2.imwrite(os.path.join(OUT_DIR, "variants.jpg"),
                cv2.cvtColor(montage, cv2.COLOR_RGB2BGR))

    # ---------- 写出报告 ----------
    header = """# 《算法说明》实测验证报告

- 验证对象：`算法说明.pdf` 描述的算法（按其 Kotlin 实现逐行移植为 Python 复刻）
- 数据来源：`photo/` 下 %d 张真实照片 + 派生变体（不依赖对方交付物）
- 环境：Python 3.9.6 / OpenCV %s / numpy %s
- 说明：本报告验证的是**文档描述的算法**在给定数据上的行为，不等价于验证对方编译产物。
  对方 Kotlin 代码另有编译级缺陷（见主对话结论）。

""" % (len(names), cv2.__version__, np.__version__)
    with open(os.path.join(OUT_DIR, "report.md"), "w") as f:
        f.write(header)
        f.write("\n".join(report))
        f.write("\n")

    # 控制台摘要
    print("\n".join(report))
    print("\n[写出] %s/{report.md,pairs.csv,quality.csv,variants.jpg}" % OUT_DIR)

    # JSON 摘要
    summary = {
        "hash_deterministic": det_ok,
        "hash_positive_max": int(max(pos_d)),
        "hash_positive_over_31": int(sum(1 for d in pos_d if d > 31)),
        "hash_positive_total": len(pos_d),
        "hash_negative_min": int(min(neg_hamming)),
        "hash_negative_false_recall": int(sum(1 for d in neg_hamming if d <= 31)),
        "ssim_kotlin_range": [round(min(kotlin_vals), 4), round(max(kotlin_vals), 4)],
        "ssim_standard_range": [round(min(std_vals), 4), round(max(std_vals), 4)],
        "ssim_max_abs_diff": round(max(diff_ident), 4),
        "detect_tp": tp, "detect_fn": fn, "detect_fp": fp, "detect_negatives": negatives,
    }
    with open(os.path.join(OUT_DIR, "summary.json"), "w") as f:
        json.dump(summary, f, indent=2, ensure_ascii=False)


if __name__ == "__main__":
    main()
