"""
android-src (com.biai.glasses) 算法的 Python 逐行等价移植。

用途：在桌面端（无 Android 设备/模拟器可用）跑真实算法逻辑。
移植版本严格对齐 android-src 里的 Kotlin 源码（OpenCV 4.10.0，与 AAR 同版本）：

  dedup/HashComputer.kt      -> a_hash_256
  dedup/OrbRansacComparator  -> orb_ransac_compare / preprocess / orb_cache
  dedup/ClipEmbedder.kt      -> FallbackClipEmbedder / cosine_similarity
  dedup/SimpleHdbscan.kt     -> SimpleHdbscan.fit
  dedup/HybridDetector.kt    -> HybridDetector.detect / run_orb_path / run_clip_path / merge_pair
  quality/QualityBackend.kt  -> QualityBackend.score

唯一的差别：Kotlin 用 Mat，这里用 numpy 数组（RGB uint8 / 灰度 uint8）。
"""
import math
import cv2
import numpy as np


# ----------------------------- HashComputer -----------------------------

def a_hash_256(rgb: np.ndarray):
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    small = cv2.resize(gray, (32, 32), interpolation=cv2.INTER_AREA)
    dct = cv2.dct(small.astype(np.float32))
    # Rect(1,1,16,16)
    roi = dct[1:17, 1:17]
    mean = float(roi.mean())
    data = roi.reshape(-1)  # 行优先 256 个元素
    bits = data > np.float32(mean)
    return bits


def hamming(a: np.ndarray, b: np.ndarray) -> int:
    n = min(a.size, b.size)
    return int(np.count_nonzero(a[:n] != b[:n]))


def normalized_hamming(a, b) -> float:
    n = min(a.size, b.size)
    return hamming(a, b) / n


# ----------------------------- ClipEmbedder -----------------------------

def fallback_embed(rgb: np.ndarray) -> np.ndarray:
    gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)
    mean_rgb = [float(rgb[:, :, c].mean()) / 255.0 for c in range(3)]

    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)

    bins = 12
    hist = np.zeros(bins, dtype=np.float64)
    ang = np.arctan2(gy.astype(np.float64), gx.astype(np.float64))
    mag = np.sqrt(gx.astype(np.float64) ** 2 + gy.astype(np.float64) ** 2)
    valid = mag >= 1e-6
    idx = (((ang[valid] + math.pi) / (2.0 * math.pi) * bins).astype(np.int32))
    np.clip(idx, 0, bins - 1, out=idx)
    hist += np.bincount(idx, weights=mag[valid], minlength=bins)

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
    a = a[:n]; b = b[:n]
    dot = float(np.dot(a, b))
    na = float(np.dot(a, a)); nb = float(np.dot(b, b))
    return dot / (math.sqrt(na) * math.sqrt(nb) + 1e-9)


# ----------------------------- SimpleHdbscan -----------------------------

class SimpleHdbscan:
    def __init__(self, min_cluster_size=4, min_samples=2):
        self.min_cluster_size = min_cluster_size
        self.min_samples = min_samples

    def fit(self, embeddings):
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


# ----------------------------- ORB / RANSAC -----------------------------

class ImageItem:
    __slots__ = ("id", "rgb", "time_seconds")

    def __init__(self, id, rgb, time_seconds):
        self.id = id
        self.rgb = rgb
        self.time_seconds = time_seconds


def preprocess(items, max_side=1280):
    resize_scale = 1.0
    for item in items:
        h, w = item.rgb.shape[:2]
        orig_long = max(h, w)
        if resize_scale == 1.0 and orig_long > max_side:
            resize_scale = max_side / orig_long
        new_long = min(orig_long, max_side)
        scale = new_long / orig_long
        if scale < 1.0:
            item.rgb = cv2.resize(item.rgb, (int(round(w * scale)), int(round(h * scale))),
                                  interpolation=cv2.INTER_AREA)
    return resize_scale


def create_orb(nfeatures):
    return cv2.ORB_create(nfeatures=nfeatures)


def compute_orb_cache(items, budget=500, full=1000, min_kp_fallback=50):
    cache = {}
    for item in items:
        gray = cv2.cvtColor(item.rgb, cv2.COLOR_RGB2GRAY)
        kp, desc = create_orb(budget).detectAndCompute(gray, None)
        if len(kp) < min_kp_fallback and budget < full:
            kp, desc = create_orb(full).detectAndCompute(gray, None)
        cache[item.id] = (kp, desc if desc is not None and len(desc) > 0 else None)
    return cache


def compute_coverage(points, h, w):
    if len(points) < 3:
        return 0.0
    contour = np.array(points, dtype=np.float32).reshape(-1, 1, 2)
    hull = cv2.convexHull(contour)
    return float(cv2.contourArea(hull)) / (h * w)


def ssim_map(a, b):
    ksize, sigma = 11, 1.5
    x = a.astype(np.float32)
    y = b.astype(np.float32)
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2

    mu_x = cv2.GaussianBlur(x, (ksize, ksize), sigma)
    mu_y = cv2.GaussianBlur(y, (ksize, ksize), sigma)
    mu_x2 = mu_x * mu_x
    mu_y2 = mu_y * mu_y
    mu_xy = mu_x * mu_y

    x2 = x * x
    y2 = y * y
    xy = x * y
    var_x = cv2.GaussianBlur(x2, (ksize, ksize), sigma) - mu_x2
    var_y = cv2.GaussianBlur(y2, (ksize, ksize), sigma) - mu_y2
    cov_xy = cv2.GaussianBlur(xy, (ksize, ksize), sigma) - mu_xy

    num = (2 * mu_xy + c1) * (2 * cov_xy + c2)
    den = (mu_x2 + mu_y2 + c1) * (var_x + var_y + c2)
    return num / den


def aligned_global_ssim(gray_a, gray_b, H):
    hb, wb = gray_b.shape[:2]
    warped = cv2.warpPerspective(gray_a, H, (wb, hb), flags=cv2.INTER_LINEAR,
                                 borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    ones = np.ones(gray_a.shape[:2], dtype=np.uint8)
    mask = cv2.warpPerspective(ones, H, (wb, hb), flags=cv2.INTER_LINEAR,
                               borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (13, 13))
    valid = cv2.erode(mask, kernel)

    valid_count = int(np.count_nonzero(valid))
    if valid_count < 400:
        return None, valid_count

    smap = ssim_map(warped, gray_b)
    valid_f = valid.astype(np.float32)
    masked = smap * valid_f
    sum_val = float(masked.sum())
    valid_total = float(valid_f.sum())
    ssim = sum_val / valid_total if valid_total > 0 else 0.0
    return ssim, valid_count


class GeoResult:
    def __init__(self, **kw):
        self.orb_a = 0
        self.orb_b = 0
        self.mutual_matches = 0
        self.inliers = 0
        self.inlier_ratio = 0.0
        self.ratio_thr = 0.45
        self.coverage = 0.0
        self.min_cov = 0.25
        self.overlap = 0.0
        self.stable = False
        self.skip_ssim_due_to_stable = False
        self.global_ssim = None
        self.valid_pixels = 0
        self.reason = None
        for k, v in kw.items():
            setattr(self, k, v)


def orb_ransac_compare(a: ImageItem, b: ImageItem, cache_a, cache_b, resize_scale,
                       min_inliers=15, stable_inliers_skip_ssim=25,
                       stable_min_coverage=0.25, stable_min_overlap=0.5):
    kp_a, des_a = cache_a
    kp_b, des_b = cache_b
    if des_a is None or len(des_a) == 0 or des_b is None or len(des_b) == 0:
        return GeoResult(reason="no_features")

    matcher = cv2.BFMatcher(cv2.NORM_HAMMING)
    ab = matcher.knnMatch(des_a, des_b, k=2)
    ba = matcher.knnMatch(des_b, des_a, k=2)

    keep_ab = {}
    for pair in ab:
        if len(pair) < 2:
            continue
        m, n = pair[0], pair[1]
        if m.distance < 0.75 * n.distance:
            keep_ab[m.queryIdx] = m.trainIdx
    keep_ba = {}
    for pair in ba:
        if len(pair) < 2:
            continue
        m, n = pair[0], pair[1]
        if m.distance < 0.75 * n.distance:
            keep_ba[m.queryIdx] = m.trainIdx

    mutual = [(qa, tb) for qa, tb in keep_ab.items() if keep_ba.get(tb) == qa]
    if len(mutual) < 8:
        return GeoResult(reason="insufficient_matches", mutual_matches=len(mutual))

    pts_a = np.array([kp_a[qa].pt for qa, _ in mutual], dtype=np.float32)
    pts_b = np.array([kp_b[tb].pt for _, tb in mutual], dtype=np.float32)

    H, mask = cv2.findHomography(pts_a, pts_b, cv2.RANSAC, 3.0)
    if H is None or H.size == 0:
        return GeoResult(reason="ransac_failed", mutual_matches=len(mutual))

    inlier_count = int(np.count_nonzero(mask))
    if inlier_count < min_inliers:
        return GeoResult(reason="insufficient_inliers", inliers=inlier_count,
                         mutual_matches=len(mutual))

    mask_flat = mask.reshape(-1)
    in_pts_a = [kp_a[qa].pt for i, (qa, _) in enumerate(mutual) if mask_flat[i] != 0]
    in_pts_b = [kp_b[tb].pt for i, (_, tb) in enumerate(mutual) if mask_flat[i] != 0]

    ha, wa = a.rgb.shape[:2]
    hb, wb = b.rgb.shape[:2]
    cov_a = compute_coverage(in_pts_a, ha, wa)
    cov_b = compute_coverage(in_pts_b, hb, wb)
    coverage = min(cov_a, cov_b)

    mask_a = np.ones((ha, wa), dtype=np.uint8)
    warped_a = cv2.warpPerspective(mask_a, H, (wb, hb), flags=cv2.INTER_NEAREST,
                                   borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_a = np.count_nonzero(warped_a) / (hb * wb)
    Hinv = np.linalg.inv(H)
    mask_b = np.ones((hb, wb), dtype=np.uint8)
    warped_b = cv2.warpPerspective(mask_b, Hinv, (wa, ha), flags=cv2.INTER_NEAREST,
                                   borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    overlap_b = np.count_nonzero(warped_b) / (ha * wa)
    overlap = min(overlap_a, overlap_b)

    stable = inlier_count >= 25
    min_cov = max(0.25 * (resize_scale ** 6.0), 0.0001) if stable else 0.40
    ratio_thr = max(0.30, 0.45 * math.sqrt(resize_scale)) if stable else 0.45
    inlier_ratio = inlier_count / max(1, len(mutual))

    if (inlier_count >= stable_inliers_skip_ssim and coverage >= stable_min_coverage
            and overlap >= stable_min_overlap and inlier_ratio >= 0.5):
        return GeoResult(orb_a=len(kp_a), orb_b=len(kp_b), mutual_matches=len(mutual),
                         inliers=inlier_count, coverage=coverage, min_cov=min_cov,
                         overlap=overlap, inlier_ratio=inlier_ratio, ratio_thr=ratio_thr,
                         stable=True, skip_ssim_due_to_stable=True,
                         reason="stable_geometry_skip_ssim")

    result = GeoResult(orb_a=len(kp_a), orb_b=len(kp_b), mutual_matches=len(mutual),
                       inliers=inlier_count, coverage=coverage, min_cov=min_cov,
                       overlap=overlap, inlier_ratio=inlier_ratio, ratio_thr=ratio_thr,
                       stable=stable)

    if coverage < min_cov:
        result.reason = "low_coverage"
        return result
    if stable:
        result.reason = "stable_skip_ssim"
        return result

    gray_a = cv2.cvtColor(a.rgb, cv2.COLOR_RGB2GRAY)
    gray_b = cv2.cvtColor(b.rgb, cv2.COLOR_RGB2GRAY)
    ssim, valid_px = aligned_global_ssim(gray_a, gray_b, H)
    result.global_ssim = ssim
    result.valid_pixels = valid_px
    return result


# ----------------------------- HybridDetector -----------------------------

class PairResult(dict):
    pass


def sorted_pair(a, b):
    return (a, b) if a <= b else (b, a)


class HybridDetector:
    def __init__(self, time_window_s=120.0, narrative_window_s=1800.0, max_side=1280,
                 min_inliers=15, hdbscan_min_cluster_size=4, hdbscan_min_samples=2,
                 use_time_bucket=True, stable_inliers_skip_ssim=25,
                 stable_min_coverage=0.25, stable_min_overlap=0.5,
                 orb_nfeatures_budget=500, orb_nfeatures_full=1000,
                 orb_min_keypoints_fallback=50):
        self.time_window_s = time_window_s
        self.narrative_window_s = narrative_window_s
        self.max_side = max_side
        self.min_inliers = min_inliers
        self.hdbscan = SimpleHdbscan(hdbscan_min_cluster_size, hdbscan_min_samples)
        self.use_time_bucket = use_time_bucket
        self.stable_inliers_skip_ssim = stable_inliers_skip_ssim
        self.stable_min_coverage = stable_min_coverage
        self.stable_min_overlap = stable_min_overlap
        self.orb_budget = orb_nfeatures_budget
        self.orb_full = orb_nfeatures_full
        self.orb_kp_fallback = orb_min_keypoints_fallback

    def detect(self, items):
        if len(items) < 2:
            return []

        resize_scale = preprocess(items, self.max_side)
        orb_cache = compute_orb_cache(items, self.orb_budget, self.orb_full, self.orb_kp_fallback)

        hashes = {}
        embeddings = {}
        embedding_list = []
        for item in items:
            hashes[item.id] = a_hash_256(item.rgb)
            emb = fallback_embed(item.rgb)
            embeddings[item.id] = emb
            embedding_list.append(emb)

        if len(items) >= 4:
            labels = self.hdbscan.fit(embedding_list)
        else:
            labels = [-1] * len(items)
        item_to_cluster = {item.id: labels[i] for i, item in enumerate(items)}

        pairs = self._build_pair_list(items)

        merged = []
        for a, b in pairs:
            dt = abs(a.time_seconds - b.time_seconds)
            orb_pr = self._run_orb_path(a, b, dt, hashes[a.id], hashes[b.id], resize_scale, orb_cache)
            clip_pr = self._run_clip_path(a, b, dt, embeddings[a.id], embeddings[b.id],
                                          item_to_cluster.get(a.id, -2),
                                          item_to_cluster.get(b.id, -2))
            merged.append(self._merge_pair(orb_pr, clip_pr))
        return merged

    def _build_pair_list(self, items):
        if not self.use_time_bucket or len(items) < 10:
            return [(items[i], items[j]) for i in range(len(items))
                    for j in range(i + 1, len(items))]

        buckets = {}
        for item in items:
            idx = int(item.time_seconds / self.time_window_s)
            buckets.setdefault(idx, []).append(item)

        result = []
        seen = set()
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
                        if abs(a.time_seconds - b.time_seconds) <= self.time_window_s * 2:
                            result.append((a, b))
        return result

    def _run_orb_path(self, a, b, dt, hash_a, hash_b, resize_scale, orb_cache):
        pdq_recall = normalized_hamming(hash_a, hash_b) <= 31.0 / 256.0
        time_recall = dt <= self.time_window_s
        sources = []
        if time_recall:
            sources.append("time")
        if pdq_recall:
            sources.append("pdq")

        pr = PairResult(idA=a.id, idB=b.id, timeDeltaS=dt,
                        pdqHamming=hamming(hash_a, hash_b), recallSources=list(sources))

        if not sources:
            pr.update(status="distinct", dMmr=0.0)
            return pr

        geo = orb_ransac_compare(a, b, orb_cache[a.id], orb_cache[b.id], resize_scale,
                                 min_inliers=self.min_inliers,
                                 stable_inliers_skip_ssim=self.stable_inliers_skip_ssim,
                                 stable_min_coverage=self.stable_min_coverage,
                                 stable_min_overlap=self.stable_min_overlap)

        inlier_ratio = geo.inliers / geo.mutual_matches if geo.mutual_matches > 0 else 0.0

        pr.update(orbInliers=geo.inliers, orbCoverage=geo.coverage)
        pr["_geo"] = geo

        if geo.skip_ssim_due_to_stable:
            pr.update(orbInliers=geo.inliers, orbCoverage=geo.coverage,
                      hardExcluded=True, status="hard_excluded", dMmr=0.95)
            return pr

        pr.update(orbInliers=geo.inliers, orbCoverage=geo.coverage,
                  globalSsim=geo.global_ssim)

        if geo.inliers >= 25 and inlier_ratio >= geo.ratio_thr and geo.coverage >= geo.min_cov:
            pr.update(hardExcluded=True, status="hard_excluded",
                      dMmr=min(1.0, geo.global_ssim if geo.global_ssim is not None else 0.7))
        elif geo.global_ssim is not None and geo.global_ssim >= 0.97 and geo.coverage >= geo.min_cov:
            pr.update(hardExcluded=True, status="hard_excluded",
                      dMmr=min(1.0, geo.global_ssim))
        elif geo.global_ssim is not None:
            if geo.global_ssim >= 0.80:
                pr.update(status="soft_similar", dMmr=0.2 + 0.8 * geo.global_ssim)
            else:
                pr.update(status="distinct", dMmr=0.0)
        else:
            pr.update(status="unknown_low_confidence", dMmr=0.3)
        return pr

    def _run_clip_path(self, a, b, dt, emb_a, emb_b, cluster_a, cluster_b):
        pr = PairResult(idA=a.id, idB=b.id, timeDeltaS=dt)
        if dt > self.narrative_window_s:
            pr.update(status="distinct", dMmr=0.0)
            return pr

        cos = cosine_similarity(emb_a, emb_b)
        same_cluster = (cluster_a != -1 and cluster_b != -1 and cluster_a == cluster_b)
        sources = []
        if same_cluster:
            sources.append("clip_cluster")
        elif cos >= 0.90:
            sources.append("clip_cosine_high")
        elif cos >= 0.82:
            sources.append("clip_cosine_low")

        pr.update(clipCosine=cos, hdbscanSameCluster=same_cluster,
                  recallSources=sources, similarScene=same_cluster or cos >= 0.82)
        if same_cluster:
            pr.update(status="soft_similar", dMmr=0.5 + 0.5 * min(1.0, cos))
        elif cos >= 0.90:
            pr.update(status="soft_similar", dMmr=0.4 + 0.6 * cos)
        elif cos >= 0.82:
            pr.update(status="soft_similar_low", dMmr=0.25)
        else:
            pr.update(status="distinct", dMmr=0.0)
        return pr

    def _merge_pair(self, orb_pr, clip_pr):
        sources = list(dict.fromkeys(orb_pr["recallSources"] + clip_pr["recallSources"]))
        max_d = max(orb_pr["dMmr"], clip_pr["dMmr"])

        base = PairResult(
            idA=orb_pr["idA"], idB=orb_pr["idB"],
            timeDeltaS=orb_pr["timeDeltaS"],
            pdqHamming=orb_pr.get("pdqHamming"),
            orbInliers=orb_pr.get("orbInliers", 0),
            orbCoverage=orb_pr.get("orbCoverage", 0.0),
            globalSsim=orb_pr.get("globalSsim"),
            clipCosine=clip_pr.get("clipCosine"),
            hdbscanSameCluster=clip_pr.get("similarScene", False),
            recallSources=sources,
        )
        geo = orb_pr.get("_geo")

        if orb_pr.get("hardExcluded"):
            base.update(hardExcluded=True, status="hard_excluded", dMmr=max_d)
        elif orb_pr["status"] == "unknown_low_confidence" and clip_pr.get("similarScene"):
            base.update(similarScene=True, status="similar_scene", dMmr=max_d)
        elif orb_pr["status"] == "unknown_low_confidence":
            base.update(status="unknown_low_confidence", dMmr=orb_pr["dMmr"])
        elif clip_pr.get("similarScene"):
            base.update(similarScene=True, status="similar_scene", dMmr=max_d)
        else:
            base.update(status=orb_pr["status"] if orb_pr["status"] != "distinct"
                        else clip_pr["status"], dMmr=max_d)
        if geo is not None:
            base["_geo"] = geo
        return base


# ----------------------------- QualityBackend -----------------------------

class QualityBackend:
    def __init__(self, exposure_dark_max=0.85, exposure_bright_max=0.85,
                 blocked_lap_scale=80.0, tenengrad_scale=40.0):
        self.exposure_dark_max = exposure_dark_max
        self.exposure_bright_max = exposure_bright_max
        self.blocked_lap_scale = blocked_lap_scale
        self.tenengrad_scale = tenengrad_scale

    def score(self, rgb):
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)

        lap = cv2.Laplacian(gray, cv2.CV_64F)
        laplacian_variance = float(lap.var())

        gx = cv2.Sobel(gray, cv2.CV_64F, 1, 0, 3)
        gy = cv2.Sobel(gray, cv2.CV_64F, 0, 1, 3)
        tenengrad = float(np.mean(gx * gx) + np.mean(gy * gy))

        total = gray.size
        dark_ratio = float(np.count_nonzero(gray < 20) / total)
        bright_ratio = float(np.count_nonzero(gray > 235) / total)

        blocked_lap, effective_fraction, fallback = self._blocked_laplacian(gray)
        motion_penalty = self._motion_direction_penalty(gx, gy)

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

        return dict(score=score, gatePass=not gate_reasons, gateReasons=gate_reasons,
                    laplacianVariance=laplacian_variance, blockedLaplacian=blocked_lap,
                    tenengrad=tenengrad, darkRatio=dark_ratio, brightRatio=bright_ratio,
                    motionPenalty=motion_penalty, effectiveFraction=effective_fraction,
                    fallback=fallback)

    def _blocked_laplacian(self, gray, grid_h=6, grid_w=8, lo_q=0.15, hi_q=0.85,
                           min_effective_fraction=0.3):
        h, w = gray.shape[:2]
        bh, bw = h // grid_h, w // grid_w
        block_vars = []
        high_edge_blocks = []
        for r in range(grid_h):
            for c in range(grid_w):
                tile = gray[r * bh:(r + 1) * bh, c * bw:(c + 1) * bw]
                if tile.size == 0 or tile.shape[0] < 2 or tile.shape[1] < 2:
                    continue
                block_vars.append(float(cv2.Laplacian(tile, cv2.CV_64F).var()))
                edge = cv2.Sobel(tile, cv2.CV_64F, 1, 0, 3)
                if float(edge.var()) > 200.0:
                    high_edge_blocks.append(len(block_vars) - 1)

        if not block_vars:
            return 0.0, 0.0, True

        arr = np.sort(np.array(block_vars))
        lo_idx = max(0, int(lo_q * arr.size))
        hi_idx = min(arr.size - 1, int(hi_q * arr.size))
        lo, hi = arr[lo_idx], arr[hi_idx]
        mask = (arr >= lo) & (arr <= hi)
        effective = float(np.count_nonzero(mask) / arr.size)

        if effective < min_effective_fraction:
            return float(cv2.Laplacian(gray, cv2.CV_64F).var()), effective, True

        eff = arr[mask]
        median = float(np.median(eff))
        return median, effective, False

    def _motion_direction_penalty(self, gx, gy):
        g_diag = gx * (1.0 / math.sqrt(2.0)) + gy * (1.0 / math.sqrt(2.0))
        g_adiag = gx * (1.0 / math.sqrt(2.0)) - gy * (1.0 / math.sqrt(2.0))
        energies = [float(np.mean(gx * gx)), float(np.mean(gy * gy)),
                    float(np.mean(g_diag * g_diag)), float(np.mean(g_adiag * g_adiag))]
        mean_e = sum(energies) / len(energies)
        if mean_e < 1e-3:
            return 0.0
        ratio = min(energies) / max(energies)
        penalty = max(0.0, 1.0 - ratio / 0.7)
        return min(1.0, penalty)
