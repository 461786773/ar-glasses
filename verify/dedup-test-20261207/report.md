# android-src 算法在 `g520-photos-20261204` 上的实测效果

- 被测对象：`android-src`（`com.biai.glasses`，去重 `HybridDetector` + 质量 `QualityBackend`）
- 测试数据：`g520-photos-20261204/`，15 张 4032×3024 JPEG + 同名 meta（同一场景连拍，17:10:36 → 17:10:48，共 12 秒，emotion 均为 95）
- 日期：2026-12-07

> **来源标注（重要）**
>
> 本报告的被测对象是**必爱提交的 `android-src` 版本**，用于判定该提交能否通过验收。
> 报告中的结论（去重精确率 6%、误删 7 张等）**只说明被测版本的状态，不代表当前仓库中的可用实现**——
> 后者已由我们按 §6 方案 C 重做并复测，结果为判重 1 对、保留 14/15 张。
> 后续对外沟通、商务核对引用本报告时，请连同这一句一起引用。

## 0. 方法与限制（先说清楚）

当前环境没有连接 Android 设备、也没有模拟器，OpenCV 官方自 4.6 起不再发布 macOS 的 Java 预编译包，
因此**无法直接在 JVM 上跑 `android-src` 的 class**。本次采用：

1. 把 `android-src` 的 8 个 Kotlin 文件**逐行等价移植**成 Python（`data/algo_port.py`），
   OpenCV 版本锁到 **4.10.0**，与 AAR 依赖的 `org.opencv:opencv:4.10.0` 同版本，
   ORB / BRUTEFORCE_HAMMING / RANSAC 3.0 / GaussianBlur-SSIM / 凸包覆盖率等参数与源码一一对应；
2. 另写一套**独立参照**（`data/ref_check.py`）：SIFT 不限特征数 + 互匹配 + RANSAC + 对齐 SSIM，
   以及 ECC 对齐 SSIM，用来交叉验证移植结果 —— 两者在 17 个关键对上的 SSIM 偏差 < 0.06（见 §4）。

结论中所有数字都可由 `data/` 下的 CSV / JSON 复算。

## 1. 一句话结论

> **被测版本（必爱提交的 `android-src`）：质量分可用；去重在这批高分辨率照片上严重误杀**：15 张里判了 17 对"重复"，
> 按 1 簇留 1 张的常规用法，最终只留下 **8/15 张**，而真正互为重复的只有 **1 对（#022≈#023）**。

## 2. 质量分（QualityBackend，原始 4032×3024）

全部 15 张 `gatePass=True`（无过曝/过暗硬门控），分数区间 **0.760 ~ 0.975**，排序合理：

| 排名 | 照片 | score | 关键指标 |
|---|---|---|---|
| 1 | #027 | **0.975** | blockedLap 79.8 / ten 2994 / motion 0 |
| 2 | #023 | 0.964 | 105.8 / 3370 / 0 |
| 3 | #022 | 0.963 | 121.6 / 3605 / 0 |
| … | … | … | … |
| 14 | #018 | 0.816 | 37.6 / 926 / 0.072（暗部 27%） |
| 15 | #016 | **0.760** | 21.9 / 575 / bright 0.251（25% 像素 >235） |

观察：
- `#016` 的 `brightRatio=0.251`，属于明显高光溢出，但曝光硬门控阈值是 0.85，**不会拦**，只是分数被拉到最低——排序对、门控几乎不触发。
- 15 张 `effectiveFraction` 全为 0.71，`fallback` 全为 False，分块 Laplacian 用的是中位数路，工作正常。
- `motionPenalty` 只在 #019(0.388)、#030(0.363)、#017(0.269) 上明显，方向性拖影判据有区分度。

![quality](../verify/dedup-test-20261207/img/04_quality_scores.png)

## 3. 去重（HybridDetector，105 对全量两两比对）

15 张落在同一个 120 s 时间桶 → `buildPairList` 产生全部 C(15,2)=105 对。

| 最终状态 | 对数 |
|---|---|
| `hard_excluded` | **17** |
| `similar_scene` | **88** |
| `distinct` / 其他 | **0** |

- **没有一对被判 `distinct`**：CLIP 兜底编码器（15 维 = RGB 均值 + Sobel 方向直方图）在这批同场景连拍上，
  余弦相似度 **最小 0.925 / 中位 0.988**，105 对全部 ≥0.82 → 全部 `similar_scene`。该路在此数据上**零区分度**。
- 感知哈希（DCT 256 bit）只有 1 对汉明距离 ≤ 31（阈值 31/256），召回基本靠 `time`，符合预期但意味着
  **一旦超过 120 s 时间窗，靠哈希是召不回来的**（#021-#022 汉明 43、#022-#024 汉明 137）。
- **SSIM 分支在这批数据上一次都没执行**：105 对里 `globalSsim` 全为 `null`。原因见 §5。

## 4. 17 个"重复"判定的对错（用 SIFT/ECC 参照复核）

参照判定：*SIFT 内点 ≥100 且 对齐 SSIM ≥0.80* 才算真重复 → 只有 **#022-#023**（内点 1186、SSIM 0.917、覆盖 73.7%）。

算法把 17 对判成 `hard_excluded`，其中 **16 对是误杀**：

| 判成重复的对 | ORB 内点 | 覆盖率 | 强制算 SSIM | SIFT 参照 SSIM |
|---|---|---|---|---|
| #022-#023 | 284 | 0.449 | **0.903** | 0.917 ✅真重复 |
| #021-#022 | 128 | 0.430 | 0.779 | 0.744 |
| #021-#023 | 101 | 0.328 | 0.767 | 0.760 |
| #020-#022 | 61 | 0.352 | 0.670 | 0.668 |
| #022-#027 | 166 | **0.055** | 0.640 | 0.657 |
| #023-#027 | 178 | 0.173 | 0.663 | 0.660 |
| #020-#024 | 41 | **0.016** | 0.507 | 0.563 |
| #024-#028 | 68 | 0.193 | 0.685 | 0.639 |
| 其余 9 对 | 29~68 | 0.04~0.23 | 0.53~0.62 | 0.57~0.63 |

最刺眼的是 **#020-#024：覆盖率 1.6%（两张图只有极小一块区域重叠）也被判成"同一张"**。

- 精确率（真重复/判重复）= 1/17 ≈ **6%**
- 召回率（真重复被找到）= 1/1 = **100%**
- 按"1 簇留 1 张（留质量最高）"：当前规则会把 `{020,021,022,023,024,027,028}` 合成一簇只留 #027，
  `{018,019}` 合成一簇只留 #018 → **15 张剩 8 张，误删 7 张**。

![散点](../verify/dedup-test-20261207/img/03_coverage_vs_ssim.png)

## 5. 根因（三个可定位的缺陷）

### 5.1 覆盖率门在高分辨率下"自动消失"（主因）

```188:190:/Users/zhangyongjie/Desktop/Ar/android-src/com/biai/glasses/dedup/OrbRansacComparator.kt
        val minCov = if (stable) {
            maxOf(0.25 * Math.pow(resizeScale, 6.0), 0.0001)
        } else 0.40
```

`resizeScale = 1280/4032 = 0.3175`，`0.3175^6 = 1.02e-3` → **minCov = 0.000255**（0.025%）。
覆盖率门等于失效。而 `coverage` 本身是"凸包面积 / 图像面积"，**与缩放无关**，
乘 `resizeScale^6` 在量纲上也不成立。

配合下面这条判定：

```190:190:/Users/zhangyongjie/Desktop/Ar/android-src/com/biai/glasses/dedup/HybridDetector.kt
            geo.inliers >= 25 && inlierRatio >= geo.ratioThr && geo.coverage >= geo.minCov -> {
```

只要 **25 个内点 + 内点比 ≥0.30**（stable 时 `ratioThr = max(0.30, 0.45*sqrt(0.3175)) = 0.30`）就判重复，
哪怕只用 1.6% 的画面重叠。这就是 16 个误杀的直接来源。

> 同一份代码在 1280 以内的输入（眼镜端 1080p、调试用缩放图）上 `resizeScale = 1.0`，
> `minCov = 0.25`、`ratioThr = 0.45`，门是有效的。**这个 bug 只在手机原图（4032×3024）这类高分辨率输入上暴露**——
> 很可能就是"眼镜端测没问题、手机端一接就全被删"的原因。

### 5.2 stable 快路径会跳过 SSIM（放大器）

```174:182:/Users/zhangyongjie/Desktop/Ar/android-src/com/biai/glasses/dedup/HybridDetector.kt
        if (geo.skipSsimDueToStable) {
            return pr.copy(
                orbInliers = geo.inliers,
                orbCoverage = geo.coverage,
                hardExcluded = true, status = "hard_excluded",
                dMmr = 0.95,
            )
        }
```

`skipSsimDueToStable` 只要求 `内点≥25 && 覆盖率≥0.25 && 重叠≥0.5 && 内点比≥0.5`，
一旦命中直接判死、**dMmr 固定 0.95（比任何 SSIM 分支都高）**，SSIM 这道最可靠的闸门被绕过。
本次 17 对里有 4 对走的就是这条（reason=`stable_geometry_skip_ssim`），其余 13 对走 `stable_skip_ssim`
（`coverage < minCov` 未满足 → 跳过 SSIM 直接返回 → 再被 5.1 的判断接住）。
**结果：105 对里 SSIM 一次都没算过。**

### 5.3 SimpleHdbscan 结构性失效（CLIP 簇路是死代码）

```50:56:/Users/zhangyongjie/Desktop/Ar/android-src/com/biai/glasses/dedup/SimpleHdbscan.kt
            val neighbors = ArrayList<Int>()
            for (j in 0 until n) if (reachDist[p][j] <= coreDist[p]) neighbors.add(j)
            if (neighbors.size < minClusterSize) {
                noise[p] = true
                continue
            }
```

`reachDist[p][j] = max(coreDist[p], coreDist[j], dist[p][j])` 恒 ≥ `coreDist[p]`，
所以 `reachDist[p][j] <= coreDist[p]` 几乎只对 `j == p` 成立（且 `coreDist[p]` 取的是第 `minSamples-1=1` 近邻距离，
即最近邻距离）。邻居数必然 < `minClusterSize=4` → **永远输出全 -1**。
本次实测 15 张全部 `label = -1`，`clip_cluster` 召回一次都没触发。

### 5.4 （次要）CLIP 兜底编码器没有判别力

未引入 `onnxruntime-android` 时 `OnnxClipEmbedder` 静默退回 `FallbackClipEmbedder`（15 维：
RGB 均值 + 12 桶梯度方向直方图）。同场景连拍的余弦相似度天然都在 0.92~1.00，
`cos >= 0.82` 的 `similar_scene` 判据在这类数据上必然 100% 命中，`dMmr` 也几乎全是 0.99。
**"相似场景"这一档实际上退化成"同一次外出"，无法承担筛选职责。**

## 6. 修复建议（已用同一批数据验证）

| 方案 | 改动 | 结果 |
|---|---|---|
| A. 现在 | — | 判重复 17 对，保留 **8/15** 张 |
| B. `minCov` 去掉 `resizeScale^6`，固定 0.25（stable 时 `ratioThr` 用 0.45） | 2 行 | 判重复 4 对，保留 **12/15** 张 |
| C. **B + 强制计算 SSIM，`SSIM ≥ 0.90` 才允许 hard_excluded** | 2 行 + 挪分支 | 判重复 **1 对（#022-#023）**，保留 **14/15** 张 ✅ |

C 方案正是这批数据的正确答案：只合并 #022/#023（保留质量更高的 #023，0.964 vs 0.963），其余 13 张全部保留。

补丁示意（`HybridDetector.kt` 的 `runOrbPath`）：

```kotlin
// 1) 先看 SSIM（不再被 stable 快路径短路）
val ssim = geo.globalSsim ?: orbComparator.ssimOnly(a, b, orbCache[a.id], orbCache[b.id])

return when {
    ssim != null && ssim >= 0.90 && geo.coverage >= 0.25 -> updated.copy(
        hardExcluded = true, status = "hard_excluded", dMmr = min(1.0, ssim),
    )
    ssim != null && ssim >= 0.80 -> updated.copy(status = "soft_similar", dMmr = 0.2 + 0.8 * ssim)
    else -> updated.copy(status = "distinct", dMmr = 0.0)
}
```

且 `minCov` 必须改回真实覆盖率门（建议 0.25，或至少 0.10），不要乘 `resizeScale^6`。

## 7. 其它顺手发现（非本次结论，供原始实现参考）

1. `preprocess` 只在**第一张超过 maxSide 的图**上设置 `resizeScale`，混合分辨率输入（眼镜 1080p + 手机 4032）时该值会偏。
2. `GeoResult.orbA/orbB` 在 `no_features` / `insufficient_matches` 早退路径上没有赋值（恒 0），排障时看不到关键点数。
3. `HashComputer.computeAHash` 里 `dctLowFreq.get(0, 0, FloatArray(256))` 对 16×16 的非连续 ROI 取 256 个元素，
   实际读的是父矩阵的连续内存（会跨出 ROI）——本次按"ROI 行优先 256 bit"的语义移植。建议改成 `dctLowFreq.clone().get(...)` 或逐行读。
4. `consumer-rules.pro` 已保留 `com.biai.glasses.**`，但 `OnnxClipEmbedder` 用 `Class.forName` 反射，
   release 开 minify 时还需保证 `ai.onnxruntime.**` 不被裁剪（现有 `-dontwarn` 只解决了告警，不是保留）。
5. `merged.hdbscanSameCluster = clipPr.similarScene`（`HybridDetector.kt:268`）字段语义与名字不符，
   下游若据此判断"同簇"会误读。

## 8. 附件

| 文件 | 说明 |
|---|---|
| `img/01_contact_sheet_quality.jpg` | 15 张缩略图 + 质量分/指标 |
| `img/02_hard_excluded_pairs.jpg` | 17 个被判"重复"的对，并排展示（肉眼即可判断误杀） |
| `img/03_coverage_vs_ssim.png` | 105 对：覆盖率 vs 对齐 SSIM，红点=判重复 |
| `img/04_quality_scores.png` | 质量分柱状图 |
| `data/pairs.csv` | 105 对完整判定（内点/覆盖率/重叠/SSIM/余弦/状态/原因） |
| `data/quality.csv` | 15 张质量分明细 |
| `data/result.json` | 全量结构化结果 + 参数快照 |
| `data/sift_ref.json` | SIFT 独立参照结果 |
| `data/forced_ssim.json` | 17 对强制 SSIM 复算 |
| `data/algo_port.py` `data/run_test.py` `data/ref_check.py` | 可复现的移植与跑测脚本 |

---

## 9. 适用范围

1. 本报告只回答一个问题——**必爱提交的 `android-src` 版本能否通过验收**。答案是：**质量分可以用，去重不能**（精确率 6%、误删 7/15）。
2. 本报告**不评价**当前仓库中我们重做后的实现。重做依据即 §6 方案 C，
   参数为 `minCov` 固定 0.25 + 强制计算 SSIM 且 `SSIM ≥ 0.90` 才允许判重；
   在这批数据上的结果为判重 1 对、保留 **14/15**。
3. 若后续必爱提交新版本，需用 `data/run_test.py` 重跑，通过后才可替换现有实现。
