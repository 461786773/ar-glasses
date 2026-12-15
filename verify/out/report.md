# 《算法说明》实测验证报告

- 验证对象：`算法说明.pdf` 描述的算法（按其 Kotlin 实现逐行移植为 Python 复刻）
- 数据来源：`photo/` 下 5 张真实照片 + 派生变体（不依赖对方交付物）
- 环境：Python 3.9.6 / OpenCV 4.13.0 / numpy 2.0.2
- 说明：本报告验证的是**文档描述的算法**在给定数据上的行为，不等价于验证对方编译产物。
  对方 Kotlin 代码另有编译级缺陷（见 `编译问题说明.md` / `编译说明.md`）。

> **来源标注（重要）**
>
> 本报告的被测对象是**必爱提交的《算法说明》及其对应实现**，用于判定该提交能否通过验收。
> 报告中的结论（SSIM 取值范围 0.40–3.57、10 张处时间分桶断裂、判重结论随分辨率翻转等）
> **只说明被测版本的状态，不代表当前仓库中的可用实现**——后者已由我们重做并复测，
> 实测结果见 `verify/dedup-test-20261207/report.md` §6（方案 C：判重 1 对、保留 14/15 张）。
> 后续对外沟通、商务核对引用本报告时，请连同这一句一起引用。

## 0. 底图

| 代号 | 文件 | 分辨率 |
|---|---|---|
| A | 24EC1226-B21E-4313-8097-03982DA45684.jpeg | 1440x1800 |
| B | 2B28BC13-1CAB-4888-86A4-D1A16147DE89_1_105_c.jpeg | 1024x768 |
| C | 6394BB0A-B1CB-4F50-9A8B-32D43E917E2E_1_105_c.jpeg | 768x1024 |
| D | A872FDE5-B67C-40C0-BD28-87E3EF66756F_1_105_c.jpeg | 1024x768 |
| E | C0FF6A69-62A2-467B-AF90-C7E6BB0A9F2D_1_105_c.jpeg | 768x1024 |

## 1. 感知哈希（DCT aHash 256bit）

- 同一图重复计算两次是否逐位一致：**是**
- 位宽：256 bit

**同图变体对的汉明距离**（文档：≤31 视为召回，约 12%）

| 底图 | 变体 | 汉明 | 归一化 | ≤31? |
|---|---|---|---|---|
| A | resave95 | 0 | 0.000 | 是 |
| A | jpeg60 | 0 | 0.000 | 是 |
| A | scale50 | 0 | 0.000 | 是 |
| A | crop70 | 117 | 0.457 | 否 |
| A | bright15 | 10 | 0.039 | 是 |
| A | mblur11 | 2 | 0.008 | 是 |
| A | gauss15 | 1 | 0.004 | 是 |
| B | resave95 | 2 | 0.008 | 是 |
| B | jpeg60 | 7 | 0.027 | 是 |
| B | scale50 | 6 | 0.023 | 是 |
| B | crop70 | 115 | 0.449 | 否 |
| B | bright15 | 21 | 0.082 | 是 |
| B | mblur11 | 4 | 0.016 | 是 |
| B | gauss15 | 4 | 0.016 | 是 |
| C | resave95 | 0 | 0.000 | 是 |
| C | jpeg60 | 0 | 0.000 | 是 |
| C | scale50 | 1 | 0.004 | 是 |
| C | crop70 | 115 | 0.449 | 否 |
| C | bright15 | 0 | 0.000 | 是 |
| C | mblur11 | 0 | 0.000 | 是 |
| C | gauss15 | 0 | 0.000 | 是 |
| D | resave95 | 0 | 0.000 | 是 |
| D | jpeg60 | 2 | 0.008 | 是 |
| D | scale50 | 2 | 0.008 | 是 |
| D | crop70 | 132 | 0.516 | 否 |
| D | bright15 | 2 | 0.008 | 是 |
| D | mblur11 | 2 | 0.008 | 是 |
| D | gauss15 | 0 | 0.000 | 是 |
| E | resave95 | 1 | 0.004 | 是 |
| E | jpeg60 | 4 | 0.016 | 是 |
| E | scale50 | 1 | 0.004 | 是 |
| E | crop70 | 115 | 0.449 | 否 |
| E | bright15 | 2 | 0.008 | 是 |
| E | mblur11 | 3 | 0.012 | 是 |
| E | gauss15 | 2 | 0.008 | 是 |

**不同底图之间的汉明距离**（应当远大于 31，否则误召回）

| 图A | 图B | 汉明 | 归一化 | >31? |
|---|---|---|---|---|
| A | B | 141 | 0.551 | 是 |
| A | C | 136 | 0.531 | 是 |
| A | D | 129 | 0.504 | 是 |
| A | E | 124 | 0.484 | 是 |
| B | C | 117 | 0.457 | 是 |
| B | D | 124 | 0.484 | 是 |
| B | E | 123 | 0.480 | 是 |
| C | D | 139 | 0.543 | 是 |
| C | E | 142 | 0.555 | 是 |
| D | E | 111 | 0.434 | 是 |

- 同图变体：min=0, median=2, max=132；超过 31 的有 **5/35**
- 不同图：min=111, median=126；被误召回（≤31）的有 **0/10**

## 2. 全局 SSIM 公式核对

Kotlin 实际计算的是：`num=(2+c1)*muX*muY`，`den=(2+c2)*covXY+muX²+muY²`；
标准 SSIM 应为：`num=(2*muX*muY+c1)*(2*covXY+c2)`，`den=(muX²+muY²+c1)*(varX+varY+c2)`。

| 图对 | Kotlin 版 SSIM | 标准 SSIM | 有效像素 | 文档判据(Kotlin值) |
|---|---|---|---|---|
| 同图（自身） | 3.4221 | 1.0000 | 2592000 | hard_excluded（判重） |
| resave95 | 3.4223 | 0.9997 | 2592000 | hard_excluded（判重） |
| jpeg60 | 3.4191 | 0.9962 | 2592000 | hard_excluded（判重） |
| scale50 | 3.5234 | 0.9725 | 2592000 | hard_excluded（判重） |
| bright15 | 3.2860 | 0.8886 | 2592000 | hard_excluded（判重） |
| gauss15 | 3.5650 | 0.9564 | 2592000 | hard_excluded（判重） |
| 不同图 B | 3.0948 | 0.4822 | 2592000 | hard_excluded（判重） |
| 不同图 C | 3.2513 | 0.3987 | 2592000 | hard_excluded（判重） |
| 不同图 D | 0.4003 | 0.0622 | 2592000 | distinct |
| 不同图 E | 3.1936 | 0.4676 | 2592000 | hard_excluded（判重） |

- Kotlin 版取值范围：[0.4003, 3.5650]
- 标准 SSIM 取值范围：[0.0622, 1.0000]
- 两者最大偏差：**2.8525**
- Kotlin 版下 ≥0.97（会被判重）的图对：**9/10**，其中包含 3 组不同底图

## 3. 端到端判定（9 张一批，模拟 HybridDetector.detect）

| 图对 | 真值 | 状态 | inliers | coverage | ssim(Kotlin) | 哈希 | CLIP cos |
|---|---|---|---|---|---|---|---|
| A_bright15 - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 143 | 0.944 |
| A_bright15 - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 132 | 0.942 |
| A_bright15 - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 131 | 0.431 |
| A_crop70 - A_bright15 | 重复 | hard_excluded | 77 | 0.082 | - | 115 | 0.999 |
| A_crop70 - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 130 | 0.940 |
| A_crop70 - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 123 | 0.950 |
| A_crop70 - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 132 | 0.461 |
| A_jpeg60 - A_bright15 | 重复 | hard_excluded | 320 | 0.213 | - | 10 | 0.990 |
| A_jpeg60 - A_crop70 | 重复 | hard_excluded | 105 | 0.066 | - | 117 | 0.994 |
| A_jpeg60 - A_scale50 | 重复 | hard_excluded | 241 | 0.203 | - | 0 | 1.000 |
| A_jpeg60 - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 141 | 0.901 |
| A_jpeg60 - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 136 | 0.932 |
| A_jpeg60 - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 129 | 0.508 |
| A_orig - A_bright15 | 重复 | hard_excluded | 317 | 0.213 | - | 9 | 0.989 |
| A_orig - A_crop70 | 重复 | hard_excluded | 104 | 0.057 | - | 116 | 0.993 |
| A_orig - A_jpeg60 | 重复 | hard_excluded | 477 | 0.238 | - | 1 | 1.000 |
| A_orig - A_resave95 | 重复 | hard_excluded | 486 | 0.238 | - | 1 | 1.000 |
| A_orig - A_scale50 | 重复 | hard_excluded | 237 | 0.203 | - | 1 | 1.000 |
| A_orig - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 142 | 0.898 |
| A_orig - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 135 | 0.930 |
| A_orig - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 130 | 0.507 |
| A_resave95 - A_bright15 | 重复 | hard_excluded | 321 | 0.213 | - | 10 | 0.989 |
| A_resave95 - A_crop70 | 重复 | hard_excluded | 102 | 0.066 | - | 117 | 0.993 |
| A_resave95 - A_jpeg60 | 重复 | hard_excluded | 474 | 0.238 | - | 0 | 1.000 |
| A_resave95 - A_scale50 | 重复 | hard_excluded | 236 | 0.203 | - | 0 | 1.000 |
| A_resave95 - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 141 | 0.898 |
| A_resave95 - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 136 | 0.930 |
| A_resave95 - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 129 | 0.507 |
| A_scale50 - A_bright15 | 重复 | hard_excluded | 178 | 0.193 | - | 10 | 0.989 |
| A_scale50 - A_crop70 | 重复 | hard_excluded | 71 | 0.057 | - | 117 | 0.993 |
| A_scale50 - B_orig | 不同 | similar_scene | 0 | 0.000 | - | 141 | 0.899 |
| A_scale50 - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 136 | 0.931 |
| A_scale50 - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 129 | 0.506 |
| B_orig - C_orig | 不同 | similar_scene | 0 | 0.000 | - | 117 | 0.955 |
| B_orig - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 124 | 0.401 |
| C_orig - D_orig | 不同 | unknown_low_confidence | 0 | 0.000 | - | 139 | 0.546 |

- 同图变体对（真值=重复，共 15 对）：判重命中 **15/15**，漏检 0
- 跨底图对（真值=不同，共 21 对）：被硬判重 **0 对**（误删率 0.0%）
- 跨底图对中仍被标为相似场景（similar_scene/soft）的有 **13/21**，文档称这类会「降低同时入选概率」，即不同场景之间也会互相压制

## 4. 质量分（QualityBackend）

| 图像 | score | gate | 原因 | 分块Lap | Tenengrad | 暗比 | 亮比 | 拖影 | fallback |
|---|---|---|---|---|---|---|---|---|---|
| A_orig | 0.7492 | True | - | 52.2 | 6475.4 | 0.070 | 0.035 | 0.671 | False |
| B_orig | 0.7692 | True | - | 15.9 | 503.7 | 0.010 | 0.073 | 0.185 | False |
| C_orig | 0.9896 | True | - | 335.1 | 5832.2 | 0.052 | 0.000 | 0.000 | False |
| D_orig | 0.0807 | False | severe_dark | 225.4 | 4359.9 | 0.962 | 0.001 | 0.000 | False |
| E_orig | 0.6419 | True | - | 2.6 | 3281.6 | 0.005 | 0.000 | 0.024 | False |
| synthetic_white | 0.0000 | False | severe_bright | 0.0 | 0.0 | 0.000 | 1.000 | 0.000 | False |
| synthetic_black | 0.0000 | False | severe_dark | 0.0 | 0.0 | 1.000 | 0.000 | 0.000 | False |
| synthetic_gray | 0.2000 | True | - | 0.0 | 0.0 | 0.000 | 0.000 | 0.000 | False |
| synthetic_checker | 0.5003 | True | - | 65312.8 | 324800.1 | 0.500 | 0.500 | 0.999 | False |
| A_overexposed | 0.8101 | True | - | 69.4 | 3662.8 | 0.000 | 0.317 | 0.381 | False |
| A_underexposed | 0.0237 | False | severe_dark | 0.5 | 12.0 | 1.000 | 0.000 | 0.587 | False |

- A_overexposed：gate_pass=True，score=0.8101，还原未惩罚分数=N/A（未触发门控）
- A_underexposed：gate_pass=False，score=0.0237，还原未惩罚分数=0.2370

## 5. `minCov = max(0.25 * resizeScale^6, 1e-4)` 的实际效果

| 原图长边 | resizeScale | minCov | ratioThr | 含义 |
|---|---|---|---|---|
| 1280 | 1.000 | 0.250000 | 0.450 | 覆盖率只需 25.000% 即可过判重 |
| 1920 | 0.667 | 0.021948 | 0.367 | 覆盖率只需 2.195% 即可过判重 |
| 2560 | 0.500 | 0.003906 | 0.318 | 覆盖率只需 0.391% 即可过判重 |
| 3024 | 0.423 | 0.001438 | 0.300 | 覆盖率只需 0.144% 即可过判重 |
| 4000 | 0.320 | 0.000268 | 0.300 | 覆盖率只需 0.027% 即可过判重 |
| 4608 | 0.278 | 0.000115 | 0.300 | 覆盖率只需 0.011% 即可过判重 |

## 6. 时间分桶在 10 张处行为突变

构造：同一张图与其 JPEG 重存版，拍摄时间相差 600 秒（远超 120s 窗口）。

| 候选数 | 该图对是否进入比较 | 状态 | 说明 |
|---|---|---|---|
| 9 | 是 | hard_excluded | 进入比较，哈希命中 → 判重 |
| 10 | **否** | — | 分桶后不配对，重复被漏检 |

对照：同一对图时间差 200 秒、候选 9 张时

- dt=200s：状态=hard_excluded，召回源=pdq,clip_cosine_high（时间窗未命中，靠哈希召回）

## 3b. 局部内容替换（文档 §6.2 承诺由 4×4 分块 SSIM 最小值发现）

替换区域占全图 **34.8%**（用 B 的像素替换 A 的中央区域）。
按文档：局部替换/遮挡应由分块 SSIM 最小值发现，不应判为 hard_excluded。

| 图对 | 状态 | hard_excluded | inliers | coverage | ssim(Kotlin) |
|---|---|---|---|---|---|
| A_orig - A_patched35 | hard_excluded | True | 256 | 0.091 | - |

## 7. 分辨率敏感性：同一批图，只改分辨率，判重结论是否改变

| 图对 | 原分辨率状态 | 缩到≤1280 后状态 | 是否改变 |
|---|---|---|---|
| A_crop70 - A_bright15 | hard_excluded | similar_scene | **改变** |
| A_jpeg60 - A_bright15 | hard_excluded | similar_scene | **改变** |
| A_jpeg60 - A_crop70 | hard_excluded | similar_scene | **改变** |
| A_jpeg60 - A_scale50 | hard_excluded | similar_scene | **改变** |
| A_orig - A_bright15 | hard_excluded | similar_scene | **改变** |
| A_orig - A_crop70 | hard_excluded | similar_scene | **改变** |
| A_orig - A_jpeg60 | hard_excluded | similar_scene | **改变** |
| A_orig - A_resave95 | hard_excluded | similar_scene | **改变** |
| A_orig - A_scale50 | hard_excluded | similar_scene | **改变** |
| A_resave95 - A_bright15 | hard_excluded | similar_scene | **改变** |
| A_resave95 - A_crop70 | hard_excluded | similar_scene | **改变** |
| A_resave95 - A_jpeg60 | hard_excluded | similar_scene | **改变** |
| A_resave95 - A_scale50 | hard_excluded | similar_scene | **改变** |
| A_scale50 - A_bright15 | hard_excluded | similar_scene | **改变** |
| A_scale50 - A_crop70 | hard_excluded | similar_scene | **改变** |

- 状态发生改变的图对：**15/36**
- 原因：`resizeScale` 变化 → `minCov = 0.25*scale^6` 从 0.0323 变到 0.25

---

## 8. 结论与适用范围

**对被测版本（必爱提交的《算法说明》+ 对应实现）的验收判定：不通过。** 依据：

| # | 问题 | 证据 |
|---|---|---|
| 1 | SSIM 公式写错，取值可达 3.57（标准应在 [0,1]） | §2，最大偏差 2.8525 |
| 2 | 判重结论随分辨率翻转，15/36 对状态改变 | §7 |
| 3 | 时间分桶在第 10 张处断裂，重复直接漏检 | §6 |
| 4 | `minCov` 随 `resizeScale^6` 塌陷，覆盖率门形同失效 | §5 |
| 5 | 局部替换 34.8% 的画面仍判 hard_excluded | §3b |

**适用范围（请勿扩大解读）：**

1. 本报告只回答一个问题——**必爱该版本能否通过验收**。答案是 **不能**。
2. 本报告**不评价**当前仓库中我们重做后的实现；那部分的效果数据在
   `verify/dedup-test-20261207/report.md`（15 张真实照片，方案 C 保留 14/15）。
3. 若后续必爱提交新版本，需用同一套脚本重跑本报告，通过后才可替换现有实现。

