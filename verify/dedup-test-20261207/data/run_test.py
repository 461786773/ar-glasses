import glob, json, os, sys, time
import numpy as np
import cv2

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from algo_port import (HybridDetector, ImageItem, QualityBackend, a_hash_256,
                       fallback_embed, cosine_similarity, hamming, SimpleHdbscan)

SRC = "/Users/zhangyongjie/Desktop/Ar/g520-photos-20261204"
OUT = "/tmp/g520test/out"

files = sorted(glob.glob(os.path.join(SRC, "*.jpg")))

items = []
meta = {}
for f in files:
    name = os.path.basename(f)
    stem = os.path.splitext(name)[0]
    m = json.load(open(os.path.join(SRC, "meta", stem + ".json")))
    bgr = cv2.imread(f, cv2.IMREAD_COLOR)
    rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    t = m["timestamp_ms"] / 1000.0
    items.append(ImageItem(stem, rgb.copy(), t))
    meta[stem] = dict(file=name, ts=m["timestamp_ms"], emotion=m.get("emotion"),
                      w=rgb.shape[1], h=rgb.shape[0], bytes=m.get("size"))

print("loaded", len(items))

# ---------- quality on full resolution ----------
q = QualityBackend()
t0 = time.time()
quality = {}
for it in items:
    quality[it.id] = q.score(it.rgb)
print("quality done in %.1fs" % (time.time() - t0))

# ---------- dedup ----------
det = HybridDetector()
t0 = time.time()
pairs = det.detect(items)
print("dedup done in %.1fs, %d pairs" % (time.time() - t0, len(pairs)))

# ---------- embeddings / hash matrices (for diagnostics) ----------
ids = [it.id for it in items]
emb = {it.id: fallback_embed(it.rgb) for it in items}
hashes = {it.id: a_hash_256(it.rgb) for it in items}
labels = SimpleHdbscan(4, 2).fit([emb[i] for i in ids])

def geo_of(p):
    g = p.get("_geo")
    if g is None:
        return {}
    return dict(orbA=g.orb_a, orbB=g.orb_b, mutual=g.mutual_matches, inliers=g.inliers,
                inlierRatio=round(g.inlier_ratio, 3), ratioThr=round(g.ratio_thr, 3),
                coverage=round(g.coverage, 4), minCov=round(g.min_cov, 5),
                overlap=round(g.overlap, 4), stable=g.stable,
                skipSsim=g.skip_ssim_due_to_stable, reason=g.reason)

rows = []
for p in pairs:
    g = geo_of(p)
    rows.append(dict(
        a=p["idA"], b=p["idB"], dt=round(p["timeDeltaS"], 1),
        hamming=p.get("pdqHamming"),
        inliers=p.get("orbInliers", 0),
        coverage=round(p.get("orbCoverage", 0.0), 4),
        ssim=None if p.get("globalSsim") is None else round(p["globalSsim"], 4),
        cos=round(p.get("clipCosine") or 0.0, 4),
        status=p["status"], dMmr=round(p["dMmr"], 3),
        hard=p.get("hardExcluded", False), scene=p.get("similarScene", False),
        sources=",".join(p["recallSources"]),
        **{k: v for k, v in g.items() if k not in ("coverage", "inliers")},
    ))

status_count = {}
for r in rows:
    status_count[r["status"]] = status_count.get(r["status"], 0) + 1

# ---------- clusters from hard_excluded edges ----------
parent = {i: i for i in ids}
def find(x):
    while parent[x] != x:
        parent[x] = parent[parent[x]]
        x = parent[x]
    return x
def union(a, b):
    ra, rb = find(a), find(b)
    if ra != rb:
        parent[rb] = ra

for r in rows:
    if r["hard"]:
        union(r["a"], r["b"])
groups = {}
for i in ids:
    groups.setdefault(find(i), []).append(i)

print("\n=== 状态分布 ===")
for k, v in sorted(status_count.items(), key=lambda x: -x[1]):
    print(f"{k:24s} {v:3d} / {len(rows)}")

print("\n=== hard_excluded 连通簇 ===")
for g in sorted(groups.values(), key=lambda g: -len(g)):
    print(len(g), sorted(x.replace("EEG_20261204_", "#") for x in g))

print("\n=== 质量分（原始 4032x3024）===")
qrows = []
for i in ids:
    s = quality[i]
    qrows.append(dict(id=i, **{k: (round(v, 4) if isinstance(v, float) else v)
                               for k, v in s.items()}))
    print(f"{i.replace('EEG_20261204_','#'):6s} score={s['score']:.3f} gate={s['gatePass']} "
          f"lapVar={s['laplacianVariance']:8.1f} blockedLap={s['blockedLaplacian']:7.2f} "
          f"ten={s['tenengrad']:8.1f} dark={s['darkRatio']:.3f} bright={s['brightRatio']:.3f} "
          f"motion={s['motionPenalty']:.3f} eff={s['effectiveFraction']:.2f} fb={s['fallback']}")

print("\n=== HDBSCAN 簇 ===")
print({i.replace('EEG_20261204_', '#'): int(l) for i, l in zip(ids, labels)})

json.dump(dict(items=[dict(id=i, **meta[i]) for i in ids],
               quality=qrows, pairs=rows, clusters=list(groups.values()),
               hdbscan=[int(x) for x in labels],
               status_count=status_count,
               params=dict(timeWindowS=120, narrativeWindowS=1800, maxSide=1280,
                           minInliers=15, hdbscanMinClusterSize=4, hdbscanMinSamples=2)),
          open(os.path.join(OUT, "result.json"), "w"), ensure_ascii=False, indent=2)

# ---------- csv ----------
import csv
with open(os.path.join(OUT, "pairs.csv"), "w", newline="") as fh:
    w = csv.DictWriter(fh, fieldnames=list(rows[0].keys()))
    w.writeheader()
    for r in rows:
        w.writerow(r)
with open(os.path.join(OUT, "quality.csv"), "w", newline="") as fh:
    w = csv.DictWriter(fh, fieldnames=list(qrows[0].keys()))
    w.writeheader()
    for r in qrows:
        w.writerow(r)
print("\nwrote", OUT)
