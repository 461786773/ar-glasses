"""独立参照：用 SIFT（不限特征数）+ RANSAC + aligned SSIM 作为"天花板"参照，
以及 ORB 关键点/纹理统计，用于判断这些照片之间到底有多像。"""
import glob, json, os
import cv2, numpy as np

SRC = "/Users/zhangyongjie/Desktop/Ar/g520-photos-20261204"
files = sorted(glob.glob(os.path.join(SRC, "*.jpg")))
ids = [os.path.splitext(os.path.basename(f))[0] for f in files]

MAX_SIDE = 1280
grays = {}
rgbs = {}
for f, i in zip(files, ids):
    bgr = cv2.imread(f)
    h, w = bgr.shape[:2]
    s = MAX_SIDE / max(h, w)
    bgr = cv2.resize(bgr, (int(round(w * s)), int(round(h * s))), interpolation=cv2.INTER_AREA)
    rgbs[i] = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    grays[i] = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)

orb = cv2.ORB_create(500)
sift = cv2.SIFT_create()
kp_orb, des_orb, kp_sift, des_sift = {}, {}, {}, {}
for i in ids:
    k1, d1 = orb.detectAndCompute(grays[i], None)
    k2, d2 = sift.detectAndCompute(grays[i], None)
    kp_orb[i], des_orb[i] = k1, d1
    kp_sift[i], des_sift[i] = k2, d2

print("=== 每图特征统计 (1280x960 灰度) ===")
print(f"{'id':6s} {'ORB500':>7s} {'SIFT':>6s} {'lapVar':>8s} {'gradMean':>9s} {'mean':>6s} {'std':>6s}")
stats = {}
for i in ids:
    g = grays[i].astype(np.float64)
    gx = cv2.Sobel(g, cv2.CV_64F, 1, 0, 3); gy = cv2.Sobel(g, cv2.CV_64F, 0, 1, 3)
    lap = cv2.Laplacian(grays[i], cv2.CV_64F)
    gradmean = float(np.sqrt(gx * gx + gy * gy).mean())
    stats[i] = dict(orb=len(kp_orb[i]), sift=len(kp_sift[i]), lapvar=float(lap.var()),
                    grad=gradmean, mean=float(g.mean()), std=float(g.std()))
    print(f"{i[-3:]:6s} {len(kp_orb[i]):7d} {len(kp_sift[i]):6d} {lap.var():8.1f} "
          f"{gradmean:9.2f} {g.mean():6.1f} {g.std():6.1f}")


def ssim_map(a, b):
    x = a.astype(np.float32); y = b.astype(np.float32)
    c1 = (0.01 * 255) ** 2; c2 = (0.03 * 255) ** 2
    mu_x = cv2.GaussianBlur(x, (11, 11), 1.5); mu_y = cv2.GaussianBlur(y, (11, 11), 1.5)
    mx2 = mu_x * mu_x; my2 = mu_y * mu_y; mxy = mu_x * mu_y
    vx = cv2.GaussianBlur(x * x, (11, 11), 1.5) - mx2
    vy = cv2.GaussianBlur(y * y, (11, 11), 1.5) - my2
    vxy = cv2.GaussianBlur(x * y, (11, 11), 1.5) - mxy
    return ((2 * mxy + c1) * (2 * vxy + c2)) / ((mx2 + my2 + c1) * (vx + vy + c2))


def compare(i, j, ratio=0.75, ransac=3.0):
    d1, d2 = des_sift[i], des_sift[j]
    if d1 is None or d2 is None:
        return None
    bf = cv2.BFMatcher(cv2.NORM_L2)
    ab = bf.knnMatch(d1, d2, k=2)
    ba = bf.knnMatch(d2, d1, k=2)
    k_ab = {m.queryIdx: m.trainIdx for m, n in ab if len((m, n)) == 2 and m.distance < ratio * n.distance}
    k_ba = {m.queryIdx: m.trainIdx for m, n in ba if m.distance < ratio * n.distance}
    mutual = [(a, b) for a, b in k_ab.items() if k_ba.get(b) == a]
    if len(mutual) < 8:
        return dict(mutual=len(mutual), inliers=0, ssim=None, cov=0.0)
    pa = np.array([kp_sift[i][a].pt for a, _ in mutual], np.float32)
    pb = np.array([kp_sift[j][b].pt for _, b in mutual], np.float32)
    H, mask = cv2.findHomography(pa, pb, cv2.RANSAC, ransac)
    if H is None:
        return dict(mutual=len(mutual), inliers=0, ssim=None, cov=0.0)
    inl = int(mask.sum())
    ipa = pa[mask.reshape(-1) != 0]
    cov = 0.0
    if len(ipa) >= 3:
        cov = cv2.contourArea(cv2.convexHull(ipa)) / (grays[i].shape[0] * grays[i].shape[1])
    hb, wb = grays[j].shape
    w = cv2.warpPerspective(grays[i], H, (wb, hb), flags=cv2.INTER_LINEAR)
    m = cv2.warpPerspective(np.ones_like(grays[i], np.uint8), H, (wb, hb), flags=cv2.INTER_LINEAR)
    v = cv2.erode(m, np.ones((13, 13), np.uint8))
    if int(np.count_nonzero(v)) < 400:
        s = None
    else:
        sm = ssim_map(w, grays[j])
        vf = v.astype(np.float32)
        s = float((sm * vf).sum() / max(vf.sum(), 1))
    return dict(mutual=len(mutual), inliers=inl, ssim=s, cov=cov)


print("\n=== SIFT 天花板参照（不限特征数）===")
print(f"{'pair':10s} {'mut':>4s} {'inl':>5s} {'cov':>7s} {'ssim':>7s}")
ref = {}
for x in range(len(ids)):
    for y in range(x + 1, len(ids)):
        r = compare(ids[x], ids[y])
        key = (ids[x], ids[y])
        ref[key] = r
        print(f"{ids[x][-3:]}-{ids[y][-3:]:6s} {r['mutual']:4d} {r['inliers']:5d} "
              f"{r['cov']:7.3f} {('%.4f' % r['ssim']) if r['ssim'] is not None else '   None'}")

json.dump({"stats": stats,
           "ref": [dict(a=k[0], b=k[1], **v) for k, v in ref.items()]},
          open("/tmp/g520test/out/sift_ref.json", "w"), indent=2)
print("\nwrote /tmp/g520test/out/sift_ref.json")
