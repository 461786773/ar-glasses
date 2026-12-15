"""
Kotlin 实现的逐行 Python 移植，仅用于验证《算法说明》中的公式、阈值与判定行为。

原则：
- 严格照抄 Kotlin 的运算顺序与常量，不"顺手修正"（包括疑似 bug 的部分），
  以便如实反映该实现会产生什么结果。
- 单独提供一份标准 SSIM，用于和 Kotlin 版本对比。
- 输入图片统一用 RGB uint8 ndarray（与 Kotlin 侧 Mat RGB 语义一致）。
"""
import cv2
import numpy as np
import math

# ===== 常量（照抄 Kotlin 默认参数）=====
MAX_SIDE = 1280
TIME_WINDOW_S = 120.0
NARRATIVE_WINDOW_S = 1800.0
MIN_INLIERS = 15
HASH_HAMMING_RATIO = 31.0 / 256.0
STABLE_INLIERS = 25
STABLE_MIN_COVERAGE = 0.25
STABLE_MIN_OVERLAP = 0.5
ORB_BUDGET = 500
ORB_FULL = 1000
ORB_KP_FALLBACK = 50
SSIM_DUP = 0.97
SSIM_SIMILAR = 0.80

# 质量分
EXPOSURE_DARK_MAX = 0.85
EXPOSURE_BRIGHT_MAX = 0.85
BLOCKED_LAP_SCALE = 80.0
TENENGRAD_SCALE = 40.0


# ==================== HashComputer.kt ====================
def ahash_256(rgb):
    """256-bit DCT aHash：32x32 灰度 -> DCT -> 取 [1:17,1:17] -> 与均值比较。"""
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    small = cv2.resize(gray, (32, 32), interpolation=cv2.INTER_AREA)
    dct = cv2.dct(small.astype(np.float32))
    low = dct[1:17, 1:17]          # Kotlin: Rect(1, 1, 16, 16)
    mean = float(low.mean())
    return (low > mean).flatten()


def hamming(a, b):
    n = min(len(a), len(b))
    return int(np.count_nonzero(a[:n] != b[:n]))


def normalized_hamming(a, b):
    return hamming(a, b) / float(min(len(a), len(b)))


# ==================== QualityBackend.kt ====================
def _variance(m):
    return float(np.var(m))          # 对应 Core.meanStdDev 的 stddev^2


def _mean_square(m):
    return float(np.mean(np.square(m)))


def quality_score(rgb):
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)

    lap = cv2.Laplacian(gray, cv2.CV_64F)
    laplacian_variance = _variance(lap)

    gx = cv2.Sobel(gray, cv2.CV_64F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_64F, 0, 1, ksize=3)
    tenengrad = _mean_square(gx) + _mean_square(gy)

    dark_ratio = float(np.count_nonzero(gray < 20)) / gray.size
    bright_ratio = float(np.count_nonzero(gray > 235)) / gray.size

    blocked_lap, effective_fraction, fallback = _blocked_laplacian(gray)
    motion_penalty = _motion_direction_penalty(gx, gy)

    gate_reasons = []
    if dark_ratio > EXPOSURE_DARK_MAX:
        gate_reasons.append("severe_dark")
    if bright_ratio > EXPOSURE_BRIGHT_MAX:
        gate_reasons.append("severe_bright")

    fallback_penalty = 0.8 if fallback else 1.0
    clear_norm = min(1.0, math.log1p(blocked_lap) / math.log1p(BLOCKED_LAP_SCALE))
    clear_penalized = clear_norm * fallback_penalty * (1.0 - motion_penalty * 0.6)
    ten_norm = min(1.0, math.log1p(tenengrad) / math.log1p(TENENGRAD_SCALE))
    expos_norm = 1.0 - dark_ratio - bright_ratio

    score = 0.5 * clear_penalized + 0.3 * ten_norm + 0.2 * expos_norm
    if gate_reasons:
        score *= 0.1

    return {
        "score": score,
        "gate_pass": not gate_reasons,
        "gate_reasons": gate_reasons,
        "laplacian_variance": laplacian_variance,
        "blocked_laplacian": blocked_lap,
        "tenengrad": tenengrad,
        "dark_ratio": dark_ratio,
        "bright_ratio": bright_ratio,
        "motion_penalty": motion_penalty,
        "effective_fraction": effective_fraction,
        "fallback": fallback,
        "clear_norm": clear_norm,
        "ten_norm": ten_norm,
        "expos_norm": expos_norm,
        "clear_penalized": clear_penalized,
    }


def _blocked_laplacian(gray, grid_h=6, grid_w=8, lo_q=0.15, hi_q=0.85,
                       min_effective_fraction=0.3):
    h, w = gray.shape
    bh, bw = h // grid_h, w // grid_w
    block_vars = []
    for r in range(grid_h):
        for c in range(grid_w):
            tile = gray[r * bh:(r + 1) * bh, c * bw:(c + 1) * bw]
            if tile.size == 0 or tile.shape[0] < 2 or tile.shape[1] < 2:
                continue
            block_vars.append(_variance(cv2.Laplacian(tile, cv2.CV_64F)))

    if not block_vars:
        return 0.0, 0.0, True

    arr = np.sort(np.array(block_vars))
    lo_idx = int(lo_q * len(arr))
    hi_idx = min(int(hi_q * len(arr)), len(arr) - 1)
    lo, hi = arr[lo_idx], arr[hi_idx]

    in_range = (arr >= lo) & (arr <= hi)
    effective = float(np.count_nonzero(in_range)) / len(arr)

    if effective < min_effective_fraction:
        global_lap = cv2.Laplacian(gray, cv2.CV_64F)
        return _variance(global_lap), effective, True

    kept = arr[in_range]
    return float(np.median(kept)), effective, False


def _motion_direction_penalty(gx, gy):
    s = 1.0 / math.sqrt(2.0)
    g_diag = gx * s + gy * s
    g_adiag = gx * s - gy * s
    energies = [_mean_square(gx), _mean_square(gy),
                _mean_square(g_diag), _mean_square(g_adiag)]
    mean_e = sum(energies) / 4.0
    if mean_e < 1e-3:
        return 0.0
    ratio = min(energies) / max(max(energies), 1e-9)
    return min(1.0, max(0.0, 1.0 - ratio / 0.7))


# ==================== OrbRansacComparator.kt ====================
class OrbCache:
    def __init__(self, keypoints, descriptors):
        self.keypoints = keypoints
        self.descriptors = descriptors


def preprocess(images):
    """Kotlin 版把缩放结果丢掉并 release 原图；这里按'修复后'的语义返回缩放图。"""
    resize_scale = 1.0
    out = []
    for img in images:
        orig_long = max(img.shape[0], img.shape[1])
        if resize_scale == 1.0 and orig_long > MAX_SIDE:
            resize_scale = MAX_SIDE / float(orig_long)
        new_long = min(orig_long, MAX_SIDE)
        scale = new_long / float(orig_long)
        resized = cv2.resize(img, (int(img.shape[1] * scale), int(img.shape[0] * scale)),
                             interpolation=cv2.INTER_AREA)
        out.append(resized)
    return resize_scale, out


def compute_orb_cache(rgb):
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    orb = cv2.ORB_create(nfeatures=ORB_BUDGET)
    kp, desc = orb.detectAndCompute(gray, None)
    if kp is not None and len(kp) < ORB_KP_FALLBACK and ORB_BUDGET < ORB_FULL:
        orb = cv2.ORB_create(nfeatures=ORB_FULL)
        kp, desc = orb.detectAndCompute(gray, None)
    if kp is None or desc is None or len(desc) == 0:
        return OrbCache([], None)
    return OrbCache(kp, desc)


def _coverage(points, h, w):
    if len(points) < 3:
        return 0.0
    pts = np.array(points, dtype=np.float32).reshape(-1, 1, 2)
    hull = cv2.convexHull(pts)
    return abs(cv2.contourArea(hull)) / float(h * w)


def compare(rgb_a, rgb_b, cache_a, cache_b, resize_scale=1.0):
    if cache_a is None or cache_b is None or cache_a.descriptors is None or cache_b.descriptors is None:
        return {"reason": "no_features"}

    matcher = cv2.BFMatcher(cv2.NORM_HAMMING, crossCheck=False)
    ab = matcher.knnMatch(cache_a.descriptors, cache_b.descriptors, k=2)
    ba = matcher.knnMatch(cache_b.descriptors, cache_a.descriptors, k=2)

    def lowe(pairs):
        keep = {}
        for p in pairs:
            if len(p) < 2:
                continue
            m, n = p[0], p[1]
            if m.distance < 0.75 * n.distance:
                keep[m.queryIdx] = m.trainIdx
        return keep

    keep_ab, keep_ba = lowe(ab), lowe(ba)
    mutual = [(qa, tb) for qa, tb in keep_ab.items() if keep_ba.get(tb) == qa]

    if len(mutual) < 8:
        return {"reason": "insufficient_matches", "mutual_matches": len(mutual)}

    pts_a = np.array([cache_a.keypoints[qa].pt for qa, _ in mutual], dtype=np.float32)
    pts_b = np.array([cache_b.keypoints[tb].pt for _, tb in mutual], dtype=np.float32)

    H, mask = cv2.findHomography(pts_a.reshape(-1, 1, 2), pts_b.reshape(-1, 1, 2),
                                 cv2.RANSAC, 3.0)
    if H is None:
        return {"reason": "ransac_failed", "mutual_matches": len(mutual)}

    inlier_mask = mask.ravel().astype(bool)
    inlier_count = int(np.count_nonzero(inlier_mask))
    if inlier_count < MIN_INLIERS:
        return {"reason": "insufficient_inliers", "inliers": inlier_count,
                "mutual_matches": len(mutual)}

    inl_a = pts_a[inlier_mask]
    inl_b = pts_b[inlier_mask]
    hA, wA = rgb_a.shape[:2]
    hB, wB = rgb_b.shape[:2]

    cov_a = _coverage(inl_a, hA, wA)
    cov_b = _coverage(inl_b, hB, wB)
    coverage = min(cov_a, cov_b)

    ones_a = np.ones((hA, wA), np.uint8)
    warped_a = cv2.warpPerspective(ones_a, H, (wB, hB), flags=cv2.INTER_NEAREST,
                                  borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_a = np.count_nonzero(warped_a) / float(hB * wB)

    Hinv = np.linalg.inv(H)
    ones_b = np.ones((hB, wB), np.uint8)
    warped_b = cv2.warpPerspective(ones_b, Hinv, (wA, hA), flags=cv2.INTER_NEAREST,
                                   borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_b = np.count_nonzero(warped_b) / float(hA * wA)
    overlap = min(overlap_a, overlap_b)

    stable = inlier_count >= STABLE_INLIERS
    min_cov = max(0.25 * math.pow(resize_scale, 6.0), 0.0001) if stable else 0.40
    ratio_thr = max(0.30, 0.45 * math.pow(resize_scale, 0.5)) if stable else 0.45
    inlier_ratio = inlier_count / float(max(1, len(mutual)))

    result = {
        "orb_a": len(cache_a.keypoints),
        "orb_b": len(cache_b.keypoints),
        "mutual_matches": len(mutual),
        "inliers": inlier_count,
        "coverage": coverage,
        "min_cov": min_cov,
        "overlap": overlap,
        "inlier_ratio": inlier_ratio,
        "ratio_thr": ratio_thr,
        "stable": stable,
        "skip_ssim_due_to_stable": False,
        "global_ssim": None,
        "global_ssim_standard": None,
        "reason": None,
    }

    if (inlier_count >= STABLE_INLIERS and coverage >= STABLE_MIN_COVERAGE
            and overlap >= STABLE_MIN_OVERLAP and inlier_ratio >= 0.5):
        result["skip_ssim_due_to_stable"] = True
        result["reason"] = "stable_geometry_skip_ssim"
        return result

    if coverage < min_cov:
        result["reason"] = "low_coverage"
        return result
    if stable:
        result["reason"] = "stable_skip_ssim"
        return result

    gray_a = cv2.cvtColor(rgb_a, cv2.COLOR_RGB2GRAY)
    gray_b = cv2.cvtColor(rgb_b, cv2.COLOR_RGB2GRAY)
    kotlin_ssim, valid_px, std_ssim = aligned_ssim(gray_a, gray_b, H)
    result["global_ssim"] = kotlin_ssim
    result["global_ssim_standard"] = std_ssim
    result["valid_pixels"] = valid_px
    return result


def _warp_and_mask(gray_a, gray_b, H):
    hB, wB = gray_b.shape
    warped = cv2.warpPerspective(gray_a, H, (wB, hB), flags=cv2.INTER_LINEAR,
                                 borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    ones = np.ones(gray_a.shape, np.uint8)
    mask = cv2.warpPerspective(ones, H, (wB, hB), flags=cv2.INTER_LINEAR,
                               borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    kernel = np.ones((13, 13), np.uint8)
    valid = cv2.erode(mask, kernel)
    return warped, valid


def aligned_ssim(gray_a, gray_b, H):
    """返回 (Kotlin 版 ssim, 有效像素, 标准 ssim)。两者用同一 warp 与同一 valid mask。"""
    warped, valid = _warp_and_mask(gray_a, gray_b, H)
    valid_count = int(np.count_nonzero(valid))
    if valid_count < 400:
        return None, valid_count, None

    kotlin_map = _ssim_map_kotlin(warped, gray_b)
    std_map = _ssim_map_standard(warped, gray_b)

    vf = valid.astype(np.float64)
    total = vf.sum()
    kotlin_val = float((kotlin_map * vf).sum() / total) if total > 0 else 0.0
    std_val = float((std_map * vf).sum() / total) if total > 0 else 0.0
    return kotlin_val, valid_count, std_val


def _ssim_map_kotlin(a, b):
    """照抄 Kotlin：num=(2+c1)*muX*muY, den=(2+c2)*covXY+muX^2+muY^2。"""
    ksize, sigma = 11, 1.5
    x = a.astype(np.float64)
    y = b.astype(np.float64)
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2

    mu_x = cv2.GaussianBlur(x, (ksize, ksize), sigma)
    mu_y = cv2.GaussianBlur(y, (ksize, ksize), sigma)
    mu_xy = mu_x * mu_y

    var_x = cv2.GaussianBlur(x * x, (ksize, ksize), sigma) - mu_x * mu_x
    var_y = cv2.GaussianBlur(y * y, (ksize, ksize), sigma) - mu_y * mu_y
    cov_xy = cv2.GaussianBlur(x * y, (ksize, ksize), sigma) - mu_xy

    num = (2.0 + c1) * mu_xy
    den = (2.0 + c2) * cov_xy + mu_x * mu_x + mu_y * mu_y
    return num / np.where(den == 0, 1e-9, den)


def _ssim_map_standard(a, b):
    """标准 SSIM（Wang et al. 2004）。"""
    ksize, sigma = 11, 1.5
    x = a.astype(np.float64)
    y = b.astype(np.float64)
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2

    mu_x = cv2.GaussianBlur(x, (ksize, ksize), sigma)
    mu_y = cv2.GaussianBlur(y, (ksize, ksize), sigma)
    mu_xy = mu_x * mu_y

    var_x = cv2.GaussianBlur(x * x, (ksize, ksize), sigma) - mu_x * mu_x
    var_y = cv2.GaussianBlur(y * y, (ksize, ksize), sigma) - mu_y * mu_y
    cov_xy = cv2.GaussianBlur(x * y, (ksize, ksize), sigma) - mu_xy

    num = (2 * mu_xy + c1) * (2 * cov_xy + c2)
    den = (mu_x * mu_x + mu_y * mu_y + c1) * (var_x + var_y + c2)
    return num / np.where(den == 0, 1e-9, den)


# ==================== ClipEmbedder.kt (Fallback) ====================
def fallback_embed(rgb):
    """颜色均值(3) + Sobel 方向梯度直方图(12)，L2 归一化，共 15 维。"""
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    mean_rgb = [float(rgb[:, :, i].mean()) / 255.0 for i in range(3)]

    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)

    mag = np.sqrt(gx * gx + gy * gy)
    ang = np.arctan2(gy, gx)
    bins = 12
    idx = ((ang.ravel() + np.pi) / (2 * np.pi) * bins).astype(np.int32)
    idx = np.clip(idx, 0, bins - 1)
    weights = mag.ravel()
    hist = np.zeros(bins, np.float64)
    np.add.at(hist, idx, weights)
    hist /= (hist.sum() + 1e-6)

    v = np.concatenate([np.array(mean_rgb, np.float64), hist])
    v /= (np.sqrt((v * v).sum()) + 1e-6)
    return v


def cosine_similarity(a, b):
    n = min(len(a), len(b))
    if n == 0:
        return 0.0
    a, b = a[:n], b[:n]
    return float(np.dot(a, b) / (math.sqrt((a * a).sum()) * math.sqrt((b * b).sum()) + 1e-9))


# ==================== SimpleHdbscan.kt ====================
def hdbscan_fit(embeddings, min_cluster_size=4, min_samples=2):
    n = len(embeddings)
    if n < 4:
        return [-1] * n

    dist = np.zeros((n, n))
    for i in range(n):
        for j in range(i + 1, n):
            d = 1.0 - cosine_similarity(embeddings[i], embeddings[j])
            dist[i, j] = dist[j, i] = d

    core_dist = np.array([np.sort(dist[i])[min(min_samples - 1, n - 1)] for i in range(n)])
    reach = np.maximum(np.maximum(core_dist[:, None], core_dist[None, :]), dist)

    labels = [-1] * n
    visited = [False] * n
    noise = [False] * n
    cluster_id = 0

    for p in range(n):
        if visited[p]:
            continue
        visited[p] = True
        neighbors = [j for j in range(n) if reach[p][j] <= core_dist[p]]
        if len(neighbors) < min_cluster_size:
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
            qn = [j for j in range(n) if reach[q][j] <= core_dist[q]]
            if len(qn) >= min_cluster_size:
                for nb in qn:
                    if labels[nb] == -1:
                        queue.append(nb)

    return [-1 if noise[i] else labels[i] for i in range(n)]


# ==================== HybridDetector.kt ====================
def detect(items):
    """items: [{'id','rgb','t'}]，返回 pair 判定列表（照抄 Kotlin 判定逻辑）。"""
    if len(items) < 2:
        return []

    resize_scale, resized = preprocess([it["rgb"] for it in items])
    for it, r in zip(items, resized):
        it["rgb_r"] = r

    cache = {it["id"]: compute_orb_cache(it["rgb_r"]) for it in items}
    hashes = {it["id"]: ahash_256(it["rgb_r"]) for it in items}
    embs = {it["id"]: fallback_embed(it["rgb_r"]) for it in items}

    emb_list = [embs[it["id"]] for it in items]
    labels = hdbscan_fit(emb_list) if len(items) >= 4 else [-1] * len(items)
    item_cluster = {it["id"]: labels[i] for i, it in enumerate(items)}

    pairs = _build_pair_list(items)
    out = []
    for a, b in pairs:
        dt = abs(a["t"] - b["t"])
        orb_pr = _run_orb_path(a, b, dt, hashes[a["id"]], hashes[b["id"]], resize_scale, cache)
        clip_pr = _run_clip_path(dt, embs[a["id"]], embs[b["id"]],
                                 item_cluster[a["id"]], item_cluster[b["id"]])
        out.append(_merge_pair(a["id"], b["id"], orb_pr, clip_pr))
    return out


def _build_pair_list(items):
    if len(items) < 10:
        return [(items[i], items[j]) for i in range(len(items)) for j in range(i + 1, len(items))]

    buckets = {}
    for it in items:
        idx = int(it["t"] / TIME_WINDOW_S)
        buckets.setdefault(idx, []).append(it)

    result, seen = [], set()
    for bucket_idx, bucket_items in buckets.items():
        for i in range(len(bucket_items)):
            for j in range(i + 1, len(bucket_items)):
                key = tuple(sorted((bucket_items[i]["id"], bucket_items[j]["id"])))
                if key not in seen:
                    seen.add(key)
                    result.append((bucket_items[i], bucket_items[j]))
        for adj in (bucket_idx - 1, bucket_idx + 1):
            adj_items = buckets.get(adj)
            if not adj_items:
                continue
            for a in bucket_items:
                for b in adj_items:
                    key = tuple(sorted((a["id"], b["id"])))
                    if key in seen:
                        continue
                    seen.add(key)
                    if abs(a["t"] - b["t"]) <= TIME_WINDOW_S * 2:
                        result.append((a, b))
    return result


def _run_orb_path(a, b, dt, hash_a, hash_b, resize_scale, cache):
    pdq_recall = normalized_hamming(hash_a, hash_b) <= HASH_HAMMING_RATIO
    time_recall = dt <= TIME_WINDOW_S
    sources = []
    if time_recall:
        sources.append("time")
    if pdq_recall:
        sources.append("pdq")

    pr = {"idA": a["id"], "idB": b["id"], "time_delta_s": dt,
          "pdq_hamming": hamming(hash_a, hash_b),
          "recall_sources": sources, "orb_inliers": 0, "orb_coverage": 0.0,
          "global_ssim": None, "hard_excluded": False, "similar_scene": False,
          "d_mmr": 0.0, "status": "distinct"}

    if not sources:
        return pr

    geo = compare(a["rgb_r"], b["rgb_r"], cache[a["id"]], cache[b["id"]], resize_scale)
    # GeoResult 的默认值全为 0/None，与 Kotlin data class 默认参数一致
    pr["orb_inliers"] = geo.get("inliers", 0)
    pr["orb_coverage"] = geo.get("coverage", 0.0)
    pr["global_ssim"] = geo.get("global_ssim")

    mutual = geo.get("mutual_matches", 0)
    inlier_ratio = (geo.get("inliers", 0) / mutual) if mutual else 0.0

    if geo.get("skip_ssim_due_to_stable"):
        pr.update(hard_excluded=True, status="hard_excluded", d_mmr=0.95)
        return pr

    if (geo.get("inliers", 0) >= 25 and inlier_ratio >= geo.get("ratio_thr", 0.45)
            and geo.get("coverage", 0.0) >= geo.get("min_cov", 0.25)):
        pr.update(hard_excluded=True, status="hard_excluded",
                  d_mmr=min(1.0, geo.get("global_ssim") or 0.7))
        return pr

    ssim = geo.get("global_ssim")
    if ssim is not None and ssim >= SSIM_DUP and geo.get("coverage", 0.0) >= geo.get("min_cov", 0.25):
        pr.update(hard_excluded=True, status="hard_excluded", d_mmr=min(1.0, ssim))
    elif ssim is not None:
        if ssim >= SSIM_SIMILAR:
            pr.update(status="soft_similar", d_mmr=0.2 + 0.8 * ssim)
        else:
            pr.update(status="distinct", d_mmr=0.0)
    elif geo.get("inliers", 0) >= MIN_INLIERS:
        pr.update(status="unknown_low_confidence", d_mmr=0.3)
    else:
        pr.update(status="unknown_low_confidence", d_mmr=0.3)
    return pr


def _run_clip_path(dt, emb_a, emb_b, cluster_a, cluster_b):
    pr = {"clip_cosine": None, "hdbscan_same_cluster": False,
          "recall_sources": [], "similar_scene": False, "status": "distinct", "d_mmr": 0.0}
    if dt > NARRATIVE_WINDOW_S:
        return pr

    cos = cosine_similarity(emb_a, emb_b)
    same_cluster = cluster_a != -1 and cluster_b != -1 and cluster_a == cluster_b
    sources = []
    if same_cluster:
        sources.append("clip_cluster")
    elif cos >= 0.90:
        sources.append("clip_cosine_high")
    elif cos >= 0.82:
        sources.append("clip_cosine_low")

    pr.update(clip_cosine=cos, hdbscan_same_cluster=same_cluster,
              recall_sources=sources, similar_scene=same_cluster or cos >= 0.82)

    if same_cluster:
        pr.update(status="soft_similar", d_mmr=0.5 + 0.5 * min(1.0, cos))
    elif cos >= 0.90:
        pr.update(status="soft_similar", d_mmr=0.4 + 0.6 * cos)
    elif cos >= 0.82:
        pr.update(status="soft_similar_low", d_mmr=0.25)
    else:
        pr.update(status="distinct", d_mmr=0.0)
    return pr


def _merge_pair(id_a, id_b, orb_pr, clip_pr):
    sources = list(dict.fromkeys(orb_pr["recall_sources"] + clip_pr["recall_sources"]))
    max_d = max(orb_pr["d_mmr"], clip_pr["d_mmr"])

    base = {"idA": id_a, "idB": id_b, "time_delta_s": orb_pr["time_delta_s"],
            "pdq_hamming": orb_pr["pdq_hamming"], "orb_inliers": orb_pr["orb_inliers"],
            "orb_coverage": orb_pr["orb_coverage"], "global_ssim": orb_pr["global_ssim"],
            "clip_cosine": clip_pr["clip_cosine"],
            # 照抄 Kotlin：把"语义相似"写进"同簇"字段
            "hdbscan_same_cluster": clip_pr["similar_scene"],
            "recall_sources": sources, "hard_excluded": False, "similar_scene": False,
            "status": "distinct", "d_mmr": max_d}

    if orb_pr["hard_excluded"]:
        base.update(hard_excluded=True, status="hard_excluded")
    elif orb_pr["status"] == "unknown_low_confidence" and clip_pr["similar_scene"]:
        base.update(similar_scene=True, status="similar_scene")
    elif orb_pr["status"] == "unknown_low_confidence":
        base.update(status="unknown_low_confidence", d_mmr=orb_pr["d_mmr"])
    elif clip_pr["similar_scene"]:
        base.update(similar_scene=True, status="similar_scene")
    else:
        status = orb_pr["status"] if orb_pr["status"] != "distinct" else clip_pr["status"]
        base.update(status=status)
    return base
