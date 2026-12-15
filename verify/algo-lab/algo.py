"""
android-src (com.biai.glasses) 去重 / 质量算法 —— 桌面端等价移植。

与 Kotlin 源码逐行对齐（OpenCV 4.10.0，与 AAR 依赖同版本）：

  dedup/HashComputer.kt        -> a_hash_256 / hamming
  dedup/OrbRansacComparator.kt -> preprocess / orb_cache / geom（含 forced SSIM）
  dedup/ClipEmbedder.kt        -> fallback_embed / cosine_similarity
  dedup/SimpleHdbscan.kt       -> SimpleHdbscan.fit
  dedup/HybridDetector.kt      -> build_pairs / decide（含 mergePair）
  quality/QualityBackend.kt    -> QualityBackend.score

decide() 复刻了原版的判定分支与 mergePair，并额外支持"修复版"规则，
便于在页面上对比 现状 / 修复B / 修复C 三种模式。
"""
from __future__ import annotations

import io
import math
import time

import cv2
import numpy as np
from PIL import Image, ImageOps

# ------------------------------------------------------------------ 感知哈希

def a_hash_256(rgb: np.ndarray) -> np.ndarray:
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    small = cv2.resize(gray, (32, 32), interpolation=cv2.INTER_AREA)
    dct = cv2.dct(small.astype(np.float32))
    roi = dct[1:17, 1:17]
    mean = float(roi.mean())
    return roi.reshape(-1) > np.float32(mean)


def hamming(a: np.ndarray, b: np.ndarray) -> int:
    n = min(a.size, b.size)
    return int(np.count_nonzero(a[:n] != b[:n]))


def normalized_hamming(a, b) -> float:
    n = min(a.size, b.size)
    return hamming(a, b) / n


# ------------------------------------------------------------- CLIP 兜底编码器

def fallback_embed(rgb: np.ndarray) -> np.ndarray:
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    mean_rgb = [float(rgb[:, :, c].mean()) / 255.0 for c in range(3)]

    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)

    bins = 12
    ang = np.arctan2(gy.astype(np.float64), gx.astype(np.float64))
    mag = np.sqrt(gx.astype(np.float64) ** 2 + gy.astype(np.float64) ** 2)
    valid = mag >= 1e-6
    idx = ((ang[valid] + math.pi) / (2.0 * math.pi) * bins).astype(np.int32)
    np.clip(idx, 0, bins - 1, out=idx)
    hist = np.bincount(idx, weights=mag[valid], minlength=bins).astype(np.float64)

    hist_sum = hist.sum() + 1e-6
    v = np.zeros(3 + bins)
    v[0:3] = mean_rgb
    v[3:] = hist / hist_sum
    norm = math.sqrt(float(np.sum(v * v)) + 1e-6)
    return v / norm


def cosine_similarity(a: np.ndarray, b: np.ndarray) -> float:
    n = min(a.size, b.size)
    if n == 0:
        return 0.0
    a, b = a[:n], b[:n]
    return float(np.dot(a, b)) / (math.sqrt(float(np.dot(a, a))) * math.sqrt(float(np.dot(b, b))) + 1e-9)


# ------------------------------------------------------------------- HDBSCAN

class SimpleHdbscan:
    """与 SimpleHdbscan.kt 一致的实现（保留其原始行为，便于对照 bug）。"""

    def __init__(self, min_cluster_size: int = 4, min_samples: int = 2):
        self.min_cluster_size = min_cluster_size
        self.min_samples = min_samples

    def fit(self, embeddings) -> list[int]:
        n = len(embeddings)
        if n < 4:
            return [-1] * n

        dist = np.zeros((n, n))
        for i in range(n):
            for j in range(i + 1, n):
                d = 1.0 - cosine_similarity(embeddings[i], embeddings[j])
                dist[i][j] = d
                dist[j][i] = d

        core_dist = np.array([
            float(np.sort(dist[i])[min(self.min_samples - 1, n - 1)]) for i in range(n)
        ])
        reach = np.maximum(np.maximum(core_dist[:, None], core_dist[None, :]), dist)

        labels = [-1] * n
        cluster_id = 0
        visited = [False] * n
        noise = [False] * n

        for p in range(n):
            if visited[p]:
                continue
            visited[p] = True
            neighbors = [j for j in range(n) if reach[p][j] <= core_dist[p]]
            if len(neighbors) < self.min_cluster_size:
                noise[p] = True
                continue
            cluster_id += 1
            labels[p] = cluster_id
            queue = list(neighbors)
            while queue:
                q = queue.pop(0)
                if labels[q] == -1:
                    labels[q] = cluster_id
                if visited[q]:
                    continue
                visited[q] = True
                q_neighbors = [j for j in range(n) if reach[q][j] <= core_dist[q]]
                if len(q_neighbors) >= self.min_cluster_size:
                    for nb in q_neighbors:
                        if labels[nb] == -1:
                            queue.append(nb)
        for i in range(n):
            if noise[i]:
                labels[i] = -1
        return labels


# ---------------------------------------------------------------- 几何 / ORB

class ImageItem:
    __slots__ = ("id", "rgb", "time_seconds", "orig_long")

    def __init__(self, id_, rgb, time_seconds, orig_long=None):
        self.id = id_
        self.rgb = rgb
        self.time_seconds = time_seconds
        # 原图最长边（resizeScale 必须按原图算，否则 minCov 会算错）
        self.orig_long = int(orig_long) if orig_long is not None else max(rgb.shape[:2])


def resize_long_side(rgb: np.ndarray, max_side: int) -> np.ndarray:
    h, w = rgb.shape[:2]
    long_side = max(h, w)
    if long_side <= max_side:
        return rgb
    s = max_side / long_side
    return cv2.resize(rgb, (max(1, int(round(w * s))), max(1, int(round(h * s)))),
                      interpolation=cv2.INTER_AREA)


def preprocess(items, max_side: int = 1280) -> float:
    """与 OrbRansacComparator.preprocess 一致：返回全局 resizeScale。

    注意：resizeScale 必须按**原图**最长边计算（ImageItem.orig_long），
    否则 minCov = 0.25 * resizeScale^6 会算错。
    """
    resize_scale = 1.0
    for item in items:
        orig_long = item.orig_long
        if resize_scale == 1.0 and orig_long > max_side:
            resize_scale = max_side / orig_long
        item.rgb = resize_long_side(item.rgb, max_side)
    return resize_scale


def compute_orb_cache(items, budget=500, full=1000, min_kp_fallback=50):
    cache = {}
    for item in items:
        gray = cv2.cvtColor(item.rgb, cv2.COLOR_RGB2GRAY)
        kp, desc = cv2.ORB_create(nfeatures=budget).detectAndCompute(gray, None)
        if len(kp) < min_kp_fallback and budget < full:
            kp, desc = cv2.ORB_create(nfeatures=full).detectAndCompute(gray, None)
        cache[item.id] = (kp, desc if desc is not None and len(desc) > 0 else None)
    return cache


def _coverage(points, h, w) -> float:
    if len(points) < 3:
        return 0.0
    contour = np.array(points, dtype=np.float32).reshape(-1, 1, 2)
    return float(cv2.contourArea(cv2.convexHull(contour))) / (h * w)


def ssim_map(a, b):
    ksize, sigma = 11, 1.5
    x = a.astype(np.float32)
    y = b.astype(np.float32)
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2
    mu_x = cv2.GaussianBlur(x, (ksize, ksize), sigma)
    mu_y = cv2.GaussianBlur(y, (ksize, ksize), sigma)
    mu_x2, mu_y2, mu_xy = mu_x * mu_x, mu_y * mu_y, mu_x * mu_y
    var_x = cv2.GaussianBlur(x * x, (ksize, ksize), sigma) - mu_x2
    var_y = cv2.GaussianBlur(y * y, (ksize, ksize), sigma) - mu_y2
    cov_xy = cv2.GaussianBlur(x * y, (ksize, ksize), sigma) - mu_xy
    num = (2 * mu_xy + c1) * (2 * cov_xy + c2)
    den = (mu_x2 + mu_y2 + c1) * (var_x + var_y + c2)
    return num / den


def aligned_ssim(gray_a, gray_b, H):
    """与 OrbRansacComparator.alignedGlobalSsim 一致，返回 (ssim, validPixels)。"""
    hb, wb = gray_b.shape[:2]
    warped = cv2.warpPerspective(gray_a, H, (wb, hb), flags=cv2.INTER_LINEAR,
                                borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    ones = np.ones(gray_a.shape[:2], dtype=np.uint8)
    mask = cv2.warpPerspective(ones, H, (wb, hb), flags=cv2.INTER_LINEAR,
                               borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    valid = cv2.erode(mask, cv2.getStructuringElement(cv2.MORPH_RECT, (13, 13)))
    valid_count = int(np.count_nonzero(valid))
    if valid_count < 400:
        return None, valid_count
    smap = ssim_map(warped, gray_b)
    vf = valid.astype(np.float32)
    total = float(vf.sum())
    ssim = float((smap * vf).sum() / total) if total > 0 else 0.0
    return ssim, valid_count


def geom(a: ImageItem, b: ImageItem, cache_a, cache_b, resize_scale: float,
         min_inliers: int = 15, want_ssim: bool = True,
         stable_inliers_skip_ssim: int = 25,
         stable_min_coverage: float = 0.25, stable_min_overlap: float = 0.5) -> dict:
    """复刻 OrbRansacComparator.compare，但**总是**把 H / SSIM 一起算出来。

    原版会因 stable 快路径或 low_coverage 提前 return（SSIM 不计算）；
    这里把 SSIM 一并算出，交给 decide() 决定"原版是否会用到它"。
    """
    kp_a, des_a = cache_a
    kp_b, des_b = cache_b
    out = {
        "orbA": len(kp_a), "orbB": len(kp_b), "mutual": 0, "inliers": 0,
        "inlierRatio": 0.0, "coverage": 0.0, "overlap": 0.0,
        "minCov": 0.40, "minCovCur": 0.40, "ratioThr": 0.45, "ratioThrCur": 0.45,
        "stable": False, "skipSsim": False, "ssim": None, "validPixels": 0,
        "reason": None,
    }
    if des_a is None or des_b is None:
        out["reason"] = "no_features"
        return out

    matcher = cv2.BFMatcher(cv2.NORM_HAMMING)
    ab = matcher.knnMatch(des_a, des_b, k=2)
    ba = matcher.knnMatch(des_b, des_a, k=2)

    keep_ab, keep_ba = {}, {}
    for pair in ab:
        if len(pair) < 2:
            continue
        m, n = pair[0], pair[1]
        if m.distance < 0.75 * n.distance:
            keep_ab[m.queryIdx] = m.trainIdx
    for pair in ba:
        if len(pair) < 2:
            continue
        m, n = pair[0], pair[1]
        if m.distance < 0.75 * n.distance:
            keep_ba[m.queryIdx] = m.trainIdx

    mutual = [(qa, tb) for qa, tb in keep_ab.items() if keep_ba.get(tb) == qa]
    out["mutual"] = len(mutual)
    if len(mutual) < 8:
        out["reason"] = "insufficient_matches"
        return out

    pts_a = np.array([kp_a[qa].pt for qa, _ in mutual], dtype=np.float32)
    pts_b = np.array([kp_b[tb].pt for _, tb in mutual], dtype=np.float32)
    H, mask = cv2.findHomography(pts_a, pts_b, cv2.RANSAC, 3.0)
    if H is None or H.size == 0:
        out["reason"] = "ransac_failed"
        return out

    inliers = int(np.count_nonzero(mask))
    out["inliers"] = inliers
    if inliers < min_inliers:
        out["reason"] = "insufficient_inliers"
        out["inlierRatio"] = inliers / max(1, len(mutual))
        return out

    flat = mask.reshape(-1)
    in_pts_a = [kp_a[qa].pt for i, (qa, _) in enumerate(mutual) if flat[i] != 0]
    in_pts_b = [kp_b[tb].pt for i, (_, tb) in enumerate(mutual) if flat[i] != 0]
    ha, wa = a.rgb.shape[:2]
    hb, wb = b.rgb.shape[:2]
    coverage = min(_coverage(in_pts_a, ha, wa), _coverage(in_pts_b, hb, wb))

    warped_a = cv2.warpPerspective(np.ones((ha, wa), np.uint8), H, (wb, hb),
                                   flags=cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_a = np.count_nonzero(warped_a) / (hb * wb)
    warped_b = cv2.warpPerspective(np.ones((hb, wb), np.uint8), np.linalg.inv(H), (wa, ha),
                                   flags=cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_b = np.count_nonzero(warped_b) / (ha * wa)
    overlap = min(overlap_a, overlap_b)

    stable = inliers >= 25
    min_cov = max(0.25 * (resize_scale ** 6.0), 0.0001) if stable else 0.40
    ratio_thr = max(0.30, 0.45 * math.sqrt(resize_scale)) if stable else 0.45
    inlier_ratio = inliers / max(1, len(mutual))

    out.update(coverage=coverage, overlap=overlap, inlierRatio=inlier_ratio,
               minCov=min_cov, minCovCur=min_cov, ratioThr=ratio_thr,
               ratioThrCur=ratio_thr, stable=stable)

    skip = (inliers >= stable_inliers_skip_ssim and coverage >= stable_min_coverage
            and overlap >= stable_min_overlap and inlier_ratio >= 0.5)
    out["skipSsim"] = skip
    if skip:
        out["reason"] = "stable_geometry_skip_ssim"

    if want_ssim:
        gray_a = cv2.cvtColor(a.rgb, cv2.COLOR_RGB2GRAY)
        gray_b = cv2.cvtColor(b.rgb, cv2.COLOR_RGB2GRAY)
        ssim, valid = aligned_ssim(gray_a, gray_b, H)
        out["ssim"] = ssim
        out["validPixels"] = valid
    return out


# ------------------------------------------------------------- 配对列表

def sorted_pair(a: str, b: str):
    return (a, b) if a <= b else (b, a)


def build_pairs(items, time_window_s: float, use_time_bucket: bool = True):
    """与 HybridDetector.buildPairList 一致。"""
    if not use_time_bucket or len(items) < 10:
        return [(items[i], items[j]) for i in range(len(items)) for j in range(i + 1, len(items))]

    buckets = {}
    for item in items:
        buckets.setdefault(int(item.time_seconds / time_window_s), []).append(item)

    result, seen = [], set()
    for bucket_idx, bucket_items in buckets.items():
        for i in range(len(bucket_items)):
            for j in range(i + 1, len(bucket_items)):
                pair = sorted_pair(bucket_items[i].id, bucket_items[j].id)
                if pair not in seen:
                    seen.add(pair)
                    result.append((bucket_items[i], bucket_items[j]))
        for adj_idx in (bucket_idx - 1, bucket_idx + 1):
            adj_items = buckets.get(adj_idx)
            if not adj_items:
                continue
            for a in bucket_items:
                for b in adj_items:
                    pair = sorted_pair(a.id, b.id)
                    if pair in seen:
                        continue
                    seen.add(pair)
                    if abs(a.time_seconds - b.time_seconds) <= time_window_s * 2:
                        result.append((a, b))
    return result


# ------------------------------------------------------------- 判定（核心）

def decide(pair: dict, rules: dict) -> dict:
    """复刻 HybridDetector.runOrbPath + runClipPath + mergePair。

    rules.mode:
      current  现状（含 minCov 乘 resizeScale^6、stable 跳过 SSIM 的 bug）
      fixedB   修掉覆盖率门，仍不强制 SSIM
      fixedC   fixedB + 要求 SSIM >= ssimHard 才允许判重复
    """
    g = pair.get("orb") or {}
    cov = g.get("coverage") or 0.0
    overlap = g.get("overlap") or 0.0
    inl = g.get("inliers") or 0
    ratio = g.get("inlierRatio") or 0.0
    stable = bool(g.get("stable"))
    ssim = pair.get("ssim")
    cos = pair.get("cos") or 0.0
    scene_clip = bool(pair.get("sameCluster")) or cos >= 0.82
    mode = rules.get("mode", "current")

    def clip_d():
        if pair.get("sameCluster"):
            return 0.5 + 0.5 * min(1.0, cos)
        if cos >= 0.90:
            return 0.4 + 0.6 * cos
        if cos >= 0.82:
            return 0.25
        return 0.0

    hard, orb_d, orb_status, stage = False, 0.0, "distinct", ""
    has_recall = bool(pair.get("sources"))

    if not has_recall:
        stage = "无召回（时间/哈希都未命中）"
    elif mode == "current":
        min_cov = g.get("minCovCur", 0.40)
        ratio_thr = g.get("ratioThrCur", 0.45)
        ssim_eff = ssim if (inl < 25 and cov >= min_cov) else None
        if g.get("skipSsim"):
            hard, orb_d, stage = True, 0.95, "现状：stable 几何快路径（跳过 SSIM）"
        elif inl >= 25 and ratio >= ratio_thr and cov >= min_cov:
            hard = True
            orb_d = min(1.0, ssim_eff if ssim_eff is not None else 0.7)
            stage = "现状：内点 + 覆盖率（SSIM 未参与）"
        elif ssim_eff is not None and ssim_eff >= 0.97 and cov >= min_cov:
            hard, orb_d, stage = True, min(1.0, ssim_eff), "现状：SSIM≥0.97"
        elif ssim_eff is not None:
            if ssim_eff >= 0.80:
                orb_d, orb_status = 0.2 + 0.8 * ssim_eff, "soft_similar"
                stage = "现状：SSIM 软相似"
            else:
                stage = "现状：SSIM 判独立"
        else:
            orb_d, orb_status = 0.3, "unknown_low_confidence"
            stage = "现状：未算 SSIM，低置信度"
    else:
        min_cov = float(rules.get("minCov", 0.25))
        ratio_thr = float(rules.get("ratioThr", 0.45))
        req_ssim = bool(rules.get("requireSsim"))
        ssim_hard = float(rules.get("ssimHard", 0.90))
        soft_ssim = float(rules.get("softSsim", 0.80))
        if rules.get("allowStableSkip") and g.get("skipSsim"):
            hard, orb_d, stage = True, 0.95, "自定义：stable 快路径"
        elif (inl >= 25 and ratio >= ratio_thr and cov >= min_cov
              and (not req_ssim or (ssim is not None and ssim >= ssim_hard))):
            hard, orb_d = True, min(1.0, ssim if ssim is not None else 0.7)
            stage = (f"内点 + 覆盖 ≥{min_cov:.2f} + SSIM≥{ssim_hard:.2f}"
                     if req_ssim else f"内点 + 覆盖 ≥{min_cov:.2f}")
        elif ssim is not None and ssim >= soft_ssim:
            orb_d, orb_status, stage = 0.2 + 0.8 * ssim, "soft_similar", f"SSIM≥{soft_ssim:.2f} 软相似"
        else:
            stage = f"不满足硬门（内点 {inl} / 覆盖 {cov:.2f}）"

    if hard:
        return {"status": "hard_excluded", "dMmr": max(orb_d, clip_d()),
                "hard": True, "scene": False, "stage": stage}
    if orb_status == "unknown_low_confidence" and scene_clip:
        return {"status": "similar_scene", "dMmr": max(orb_d, clip_d()),
                "hard": False, "scene": True, "stage": stage + " → CLIP 相似场景兜底"}
    if orb_status == "unknown_low_confidence":
        return {"status": "unknown_low_confidence", "dMmr": orb_d,
                "hard": False, "scene": scene_clip, "stage": stage}
    if scene_clip:
        return {"status": "similar_scene", "dMmr": max(orb_d, clip_d()),
                "hard": False, "scene": True, "stage": stage + " → 相似场景"}
    d = max(orb_d, clip_d())
    status = orb_status if orb_status != "distinct" else "distinct"
    return {"status": status, "dMmr": d, "hard": False, "scene": False, "stage": stage}


# ------------------------------------------------------------ 质量分

class QualityBackend:
    def __init__(self, exposure_dark_max=0.85, exposure_bright_max=0.85,
                 blocked_lap_scale=80.0, tenengrad_scale=40.0):
        self.exposure_dark_max = exposure_dark_max
        self.exposure_bright_max = exposure_bright_max
        self.blocked_lap_scale = blocked_lap_scale
        self.tenengrad_scale = tenengrad_scale

    def score(self, rgb: np.ndarray) -> dict:
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)

        laplacian_variance = float(cv2.Laplacian(gray, cv2.CV_64F).var())
        gx = cv2.Sobel(gray, cv2.CV_64F, 1, 0, 3)
        gy = cv2.Sobel(gray, cv2.CV_64F, 0, 1, 3)
        tenengrad = float(np.mean(gx * gx) + np.mean(gy * gy))

        total = float(gray.size)
        dark_ratio = float(np.count_nonzero(gray < 20)) / total
        bright_ratio = float(np.count_nonzero(gray > 235)) / total

        blocked_lap, effective_fraction, fallback = self._blocked_laplacian(gray)
        motion_penalty = self._motion_penalty(gx, gy)

        gate_reasons = []
        if dark_ratio > self.exposure_dark_max:
            gate_reasons.append("severe_dark")
        if bright_ratio > self.exposure_bright_max:
            gate_reasons.append("severe_bright")

        fallback_penalty = 0.8 if fallback else 1.0
        clear_norm = min(1.0, math.log1p(blocked_lap) / math.log1p(self.blocked_lap_scale))
        clear_penalized = clear_norm * fallback_penalty * (1.0 - motion_penalty * 0.6)
        ten_norm = min(1.0, math.log1p(tenengrad) / math.log1p(self.tenengrad_scale))
        expos_norm = 1.0 - dark_ratio - bright_ratio
        score = 0.5 * clear_penalized + 0.3 * ten_norm + 0.2 * expos_norm
        if gate_reasons:
            score *= 0.1

        return {
            "score": score, "gatePass": not gate_reasons, "gateReasons": gate_reasons,
            "laplacianVariance": laplacian_variance, "blockedLaplacian": blocked_lap,
            "tenengrad": tenengrad, "darkRatio": dark_ratio, "brightRatio": bright_ratio,
            "motionPenalty": motion_penalty, "effectiveFraction": effective_fraction,
            "fallback": fallback,
        }

    def _blocked_laplacian(self, gray, grid_h=6, grid_w=8, lo_q=0.15, hi_q=0.85,
                           min_effective_fraction=0.3):
        h, w = gray.shape[:2]
        bh, bw = h // grid_h, w // grid_w
        if bh < 2 or bw < 2:
            return float(cv2.Laplacian(gray, cv2.CV_64F).var()), 0.0, True

        block_vars = []
        for r in range(grid_h):
            for c in range(grid_w):
                tile = gray[r * bh:(r + 1) * bh, c * bw:(c + 1) * bw]
                if tile.size == 0 or tile.shape[0] < 2 or tile.shape[1] < 2:
                    continue
                block_vars.append(float(cv2.Laplacian(tile, cv2.CV_64F).var()))

        if not block_vars:
            return 0.0, 0.0, True

        arr = np.sort(np.array(block_vars))
        lo = arr[max(0, int(lo_q * arr.size))]
        hi = arr[min(arr.size - 1, int(hi_q * arr.size))]
        mask = (arr >= lo) & (arr <= hi)
        effective = float(np.count_nonzero(mask)) / arr.size
        if effective < min_effective_fraction:
            return float(cv2.Laplacian(gray, cv2.CV_64F).var()), effective, True
        return float(np.median(arr[mask])), effective, False

    def _motion_penalty(self, gx, gy) -> float:
        # 与 QualityBackend.kt 的 computeMotionDirectionPenalty 一致：
        # gDiag = (gx+gy)/√2, gADiag = (gx-gy)/√2，四个方向各取 meanSquare
        s = 1.0 / math.sqrt(2.0)
        g_diag = gx * s + gy * s
        g_adiag = gx * s - gy * s
        energies = [float(np.mean(gx * gx)), float(np.mean(gy * gy)),
                    float(np.mean(g_diag * g_diag)), float(np.mean(g_adiag * g_adiag))]
        mean_e = sum(energies) / 4.0
        if mean_e < 1e-3:
            return 0.0
        return min(1.0, max(0.0, 1.0 - (min(energies) / max(energies)) / 0.7))


# ------------------------------------------------------------- 执行一条任务

IMG_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp", ".tif", ".tiff"}


def decode_image(data: bytes):
    """返回 (RGB ndarray, EXIF 时间戳秒 或 None)。"""
    img = Image.open(io.BytesIO(data))
    img = ImageOps.exif_transpose(img)
    exif_ts = None
    try:
        exif = img.getexif()
        raw = None
        if exif:
            # 36867 DateTimeOriginal / 306 DateTime
            raw = exif.get(36867) or exif.get(306)
        if raw:
            exif_ts = time.mktime(time.strptime(str(raw).strip(), "%Y:%m:%d %H:%M:%S"))
    except Exception:  # noqa: BLE001
        exif_ts = None
    if img.mode != "RGB":
        img = img.convert("RGB")
    return np.asarray(img, dtype=np.uint8), exif_ts


def jpeg_b64(rgb: np.ndarray, max_side: int, quality: int = 82) -> str:
    import base64
    small = resize_long_side(rgb, max_side)
    ok, buf = cv2.imencode(".jpg", cv2.cvtColor(small, cv2.COLOR_RGB2BGR),
                           [int(cv2.IMWRITE_JPEG_QUALITY), quality])
    if not ok:
        return ""
    return base64.b64encode(buf.tobytes()).decode("ascii")


def run_job(raw_images, params: dict) -> dict:
    """raw_images: [(name, bytes, fallback_ts, ts_source)]"""
    t_start = time.time()
    max_side = int(params.get("maxSide", 1280))
    quality_scale = float(params.get("qualityScale", 1.0))
    time_window = float(params.get("timeWindowS", 120.0))
    narrative_window = float(params.get("narrativeWindowS", 1800.0))
    min_inliers = int(params.get("minInliers", 15))
    nfeatures = int(params.get("orbNfeatures", 500))
    nfeatures_full = int(params.get("orbNfeaturesFull", 1000))
    hk = int(params.get("hdbscanK", 4))
    hs = int(params.get("hdbscanSamples", 2))
    use_bucket = bool(params.get("useTimeBucket", True))

    quality_backend = QualityBackend()
    images, items, skipped = [], [], []
    warnings = []
    t_decode = t_quality = 0.0

    for idx, (name, data, ts_fallback, ts_source) in enumerate(raw_images):
        t0 = time.time()
        try:
            rgb, exif_ts = decode_image(data)
        except Exception as exc:  # noqa: BLE001
            skipped.append({"name": name, "reason": f"解码失败: {exc}"})
            continue
        if rgb.shape[0] < 64 or rgb.shape[1] < 64:
            skipped.append({"name": name, "reason": f"尺寸过小 {rgb.shape[1]}×{rgb.shape[0]}"})
            continue
        h, w = rgb.shape[:2]

        if ts_fallback is not None:
            ts, ts_src = float(ts_fallback), ts_source
        elif exif_ts is not None:
            ts, ts_src = float(exif_ts), "exif"
        else:
            ts, ts_src = float(idx), "order"
            warnings.append(f"{name}: 无时间戳（无 meta/EXIF），按文件顺序推算")

        q_in = rgb if quality_scale >= 1.0 else resize_long_side(rgb, int(max(h, w) * quality_scale))
        quality = quality_backend.score(q_in)

        thumb = jpeg_b64(rgb, 320, 78)
        preview = jpeg_b64(rgb, 1000, 84)
        small = resize_long_side(rgb, max_side)
        iid = name
        if any(x["id"] == iid for x in images):
            iid = f"{name}#{len(images)}"
        images.append({
            "id": iid, "name": name, "w": w, "h": h, "bytes": len(data),
            "ts": ts, "tsSource": ts_src,
            "thumb": thumb, "preview": preview, "quality": quality,
        })
        # orig_long 传原图最长边：preprocess 里据此算 resizeScale
        items.append(ImageItem(iid, small, ts, max(h, w)))
        t_decode += time.time() - t0
        del rgb, q_in

    if len(items) < 2:
        return {
            "ok": False,
            "error": "有效图片少于 2 张，无法做两两比对",
            "skipped": skipped,
            "warnings": warnings,
        }

    # ---- 去重 ----
    t0 = time.time()
    resize_scale = preprocess(items, max_side)
    cache = compute_orb_cache(items, nfeatures, nfeatures_full)
    hashes = {it.id: a_hash_256(it.rgb) for it in items}
    embeddings = {it.id: fallback_embed(it.rgb) for it in items}
    labels = SimpleHdbscan(hk, hs).fit([embeddings[it.id] for it in items]) if len(items) >= 4 else [-1] * len(items)
    label_of = {it.id: int(labels[i]) for i, it in enumerate(items)}

    pairs = build_pairs(items, time_window, use_bucket)
    total_pairs = len(pairs)
    ssim_scope = params.get("ssimScope", "all")
    if ssim_scope == "auto":
        ssim_scope = "all" if total_pairs <= 2000 else "candidates"

    out_pairs = []
    for a, b in pairs:
        dt = abs(a.time_seconds - b.time_seconds)
        sources = []
        if dt <= time_window:
            sources.append("time")
        ham = hamming(hashes[a.id], hashes[b.id])
        if normalized_hamming(hashes[a.id], hashes[b.id]) <= 31.0 / 256.0:
            sources.append("pdq")

        g = geom(a, b, cache[a.id], cache[b.id], resize_scale, min_inliers,
                 want_ssim=(ssim_scope == "all"))
        if ssim_scope == "candidates" and g["ssim"] is None and g["inliers"] >= min_inliers:
            gg = geom(a, b, cache[a.id], cache[b.id], resize_scale, min_inliers, want_ssim=True)
            g["ssim"], g["validPixels"] = gg["ssim"], gg["validPixels"]

        cos = cosine_similarity(embeddings[a.id], embeddings[b.id])
        same_cluster = label_of[a.id] != -1 and label_of[a.id] == label_of[b.id]
        if same_cluster:
            sources = sources + ["clip_cluster"]
        elif cos >= 0.90:
            sources = sources + ["clip_cosine_high"]
        elif cos >= 0.82:
            sources = sources + ["clip_cosine_low"]

        pair = {
            "a": a.id, "b": b.id, "dt": dt, "hamming": ham,
            "sources": sources, "sameCluster": same_cluster, "cos": cos,
            "ssim": g["ssim"], "orb": g,
            "aLabels": label_of[a.id], "bLabels": label_of[b.id],
        }
        pair["current"] = decide(pair, {"mode": "current"})
        out_pairs.append(pair)

    t_dedup = time.time() - t0

    # 缩略图尺寸（页面展示用）
    return {
        "ok": True,
        "params": params,
        "resizeScale": resize_scale,
        "ssimScope": ssim_scope,
        "counts": {"images": len(images), "pairs": total_pairs},
        "durationMs": {
            "decode": round(t_decode * 1000),
            "dedup": round(t_dedup * 1000),
            "total": round((time.time() - t_start) * 1000),
        },
        "images": images,
        "pairs": out_pairs,
        "skipped": skipped,
        "warnings": warnings,
    }
