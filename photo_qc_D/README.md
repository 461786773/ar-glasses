# 照片质检 + 事件聚类 两阶段管线

轻量、快速、离线：阶段1 零模型经典指标判废 → 阶段2 MobileNetV3 嵌入聚类成事件 → HTML 功能检测台。

## 快速开始

```powershell
cd "D:\脑电项目\BiAi\summaries_model - v1"
python pipeline.py --src "D:\脑电项目\BiAi\测试数据\拍照测试\jilipic" --quality-algo base
# 浏览器打开 output\photo-qc-report.html
```

常用参数：
1. `--out <目录>`：输出目录（默认当前包的 `output`）。
2. `--quality-algo {base,B,D}`：阶段1.5 质量模型（缺省 base；所选权重未训练时自动回退 base 并在结果中标注）。
3. `--workers 8`：阶段1 并行进程数。
4. `--cos-thr 0.77`：事件聚类余弦阈值，调低组更粗、调高更碎。
5. `--session-gap 1800`：会话切分间隔（秒），超过即断开为新会话。
6. `--copy`：把结果复制分拣到 `output\分拣\`（好图按事件分文件夹、废片单独存放），**原图不动**。
7. `--thumb 480`：缩略图长边像素。

附带测试台：`python app_server.py --port 8767` → http://127.0.0.1:8767/ ，可在页面上选择 base/B/D 并一键跑全部算法对比。

## 文件结构

| 文件 | 职责 |
|---|---|
| `pipeline.py` | 入口：阶段1 → 阶段1.5 → 阶段2 → 缩略图/CSV/JSON/HTML |
| `qc.py` | 阶段1：指标计算 + 判废规则（阈值集中在 `THRESHOLDS`） |
| `classify.py` / `quality_clf.pth` | 阶段1.5：质量模型推理与 base 权重 |
| `fusion.py` | 17 维指标 log1p/z-score 变换与 scaler |
| `train_from_labels.py` | 人工标注 → 质量三分类 base 模型 + 聚类参数标定 |
| `train_fusion.py` | B/D 融合质量模型训练，产出 `quality_clf_{B,D}.pth`（E 代码保留供复现） |
| `app_server.py` / `worker.py` | 测试网页 + 常驻 worker（warm 启动，选择算法跑管线） |
| `eval_algos.py` | 在标注集上对比 base/B/D 的三分类精度、融合一致率与聚类 pair-F1 |
| `keep_list.txt` | 好图白名单（保护暗光清晰图不被模型误伤） |
| `cluster.py` | 阶段2：MobileNetV3-Small 嵌入 + 会话切分 + 平均链接层次聚类 |
| `visualize.py` | HTML 功能检测台模板与生成 |
| `output/qc_results.csv` | 阶段1 全量指标与判定 |
| `output/events.csv` | 每张图的事件归属 |
| `output/results.json` | HTML 数据源 |
| `output/photo-qc-report.html` | 可视化（离线自包含，缩略图相对路径） |

## 判废规则（阶段1）

长边 800 缩放后计算；任一满足即 reject：
1. 模糊：grad95 < 24 或 lap_var < 32
2. 曝光：mean_l < 50 或 > 200；过曝比(≥250) > 1%
3. 遮挡/纯色：edges < 0.005 且 texture < 4
4. 低信息量：entropy < 5 且 std_l < 15
5. 噪声伪清晰：texture/std_l > 0.8 且 std_l < 25（隔织物拍摄、噪点撑高梯度的盲区）

复检（review）：grad95 < 57 或 lap_var < 64。其余 keep。

**阈值与解码方式绑定（重要）**：以上阈值按 1/4 DCT 解码校准（实测偏差 lap_var×0.64、texture×0.78、grad95×0.96，见 `compare_decode.py`）。若改用全尺寸解码，换回 lap=50 / texture=5 / grad95=25 / review 60,100。noise_ratio 规则在两种解码下均适用。

## 事件聚类（阶段2）

1. 仅 keep/review 参与（废片嵌入会互相吸附，必须排除）。
2. MobileNetV3-Small（2.5M 参数）576 维嵌入，L2 归一化。
3. 拍摄时间间隔 > session_gap 切会话；会话内平均链接层次聚类（cosine，阈值 1−cos_thr）。
4. 平均链接避免单链接"链式漂移"；模糊帧会拉低相似度，必要时下调 cos_thr（0.78→0.77 案例见调研报告）。

## 阶段1.5 质量模型：base / B / D

经典指标对四类废片失效：方向性运动模糊（拖影只抹掉一个方向梯度）、遮挡+小清晰区（局部锐利撑高全局指标）、细纹理无主体（地面/天花板）、强光眩光。且**绝对梯度阈值受亮度影响**（暗光清晰好图梯度天然低）——纯手工指标到边界。阶段1.5 用 MobileNetV3-Small 三分类（sharp/mid/blur）串接经典规则，候选架构三种：

| 代号 | 结构 | 权重 |
|---|---|---|
| `base` | MobileNetV3-Small → 576 → 1024 → 3 | `quality_clf.pth` |
| `B` | `concat(576 维 CNN 特征, 17 维指标) → 1024 → 3`（分类头前拼接） | `quality_clf_B.pth` |
| `D` | `CNN logits + gate × MetricMLP(17)`（双分支残差融合） | `quality_clf_D.pth` |

> **E（决策级 stacker）已评估排除**：114 张标注集上三分类 acc 0.904/macro-F1 0.842，为四种方案最低；不再进入选型与发布清单。`classify.py`/`train_fusion.py`/`quality_clf_E.pth` 保留供复现。

共同约定：
- 17 维指标与阶段1 完全同源（`qc.METRIC_KEYS`）；偏态指标先 log1p，再做 z-score。
- scaler 的 `met_mean/met_std` 存进各自 checkpoint，推理时随权重加载，避免训练/推理漂移。
- 训练集增强（翻转 + γ0.8/1.25）时**在增强后的 800 长边图上重算 17 维指标**，保证指标与图像一致。
- B 用旧模型 1024×576 权重填充前 576 列、新增 17 列零初始化，初始输出≈base；D 的指标头末层零初始化且 gate=1，初始输出=base 但梯度可流入指标分支。

训练（依赖 `labels.json`，按事件分组划分训练/验证，避免同事件泄漏）：

```powershell
python train_fusion.py --algo B --epochs 8
python train_fusion.py --algo D --epochs 8
# E 复现（已排除）: python train_fusion.py --algo E --folds 5 --epochs 8
```

推理选择：

```powershell
python pipeline.py --src <目录> --quality-algo B   # 或 D / base
```

结果 `results.json` 写入 `quality_algo`（实际使用）、`quality_algo_requested`（请求值）、`quality_params`（模型文件/类别数/是否用指标）。网页测试台的算法下拉也据此显示/禁用。

**白名单** `keep_list.txt`：视觉确认的暗光好图不受模型判废影响；新增误判样本可追加保护，或加入标注集重训。

**注意**：管线里手写的模型融合阈值（`p_blur>0.4`、`0.24<p_blur≤0.4` 分块二次裁决、`p_mid>0.4` 等）是按 base 标定的。换 B/D 后建议先在测试台对比，再按新模型的概率分布重新标定这些阈值。

## 事件反馈合并（未实现）

同地点换主体/换角度的连拍，appearance 嵌入余弦可低至 0.44–0.52，**调低 cos_thr 无法合并只会全局过并**。规划中的方案是增加 `merges.json`（文件名列表的列表），在自动聚类后强制合并指定文件组；当前管线**尚未接入**该反馈，事件合并仍只由 cos_thr/session_gap 控制。

## 人工标定 → 训练闭环

1. 启动标定服务：`python label_server.py --port 8766`，浏览器开 http://127.0.0.1:8766/label.html。
   （也可直接双击 label.html，但自动落盘需服务；双击模式用导出JSON/CSV。）
2. 标定：每张图选质量三档（清晰/中间/模糊）；事件填数字（同事件填相同数字）。
   大图模式快捷键 1/2/3 质量、←/→ 切换；可"载入算法预标"作起点再修正。
   标注自动保存到 `labels.json`（服务模式）或浏览器本地+导出。
3. 训练：`python train_from_labels.py --epochs 8`
   - 质量三分类 MobileNetV3-Small → `quality_clf.pth`（管线阶段1.5 自动优先用它）。
   - 事件聚类参数标定：以人工事件号为 ground truth 搜索 cos_thr/session_gap 最大化 pair-F1 → `tuned_params.json`（管线自动读取）。
4. 重跑管线即生效：`python pipeline.py --src <目录> --copy`。

标注不足时（质量<12 张 / 事件<8 张）训练脚本会跳过对应部分并提示。

实测（114 张）：用户指定 11 张漏判全部判废，另自动发现 2 张真实废片（0050 运动模糊春联、0065 盲拍地面），共 reject 36；确认好图 0 误伤。

## HTML 功能检测台

四个页签：
1. 质检总览：按判定/原因/文件名过滤，卡片含关键指标，点击看全量指标。
2. 废片复核：reject 清单，核对误判。
3. 事件聚类：事件卡片 + 成员缩略图，按规模/关键词过滤。
4. 阈值实验：客户端实时重算判废阈值，显示与服务端判定的差异样本（不影响服务端结果）。

## 测试台（算法选择 + 对比）

```powershell
python app_server.py --port 8767
# 浏览器 http://127.0.0.1:8767/
```

- 页面下拉选择阶段1.5 质量模型 `base / B / D`；启动时请求 `/api/algorithms`，未训练的权重对应选项自动禁用并标"(未训练)"。
- **Summary**：按所选算法跑一次管线，状态栏显示实际生效算法；若请求的权重缺失，会显示"已回退 base"。
- **对比全部**：依次对可用算法各跑一次，表格并排显示总图数、keep/review/reject、事件数、人工一致数、模型耗时、端到端耗时与报告链接。历史记录按 `目录_算法_时间` 命名，不会互相覆盖。

## 性能参考（114 张 4608×3456，14 核 CPU）

阶段1 约 2.5s（8 进程，22ms/张）；阶段2 嵌入约 2.8s（24ms/张含解码）；缩略图约 1s。
进一步加速：1/8 解码（需重标阈值）、ONNX INT8、C++/NCNN 端侧。

## 依赖

opencv-python、numpy、torch、torchvision、scikit-learn（首次运行自动下载 MobileNetV3 权重 9.8MB 到 torch 缓存）。
