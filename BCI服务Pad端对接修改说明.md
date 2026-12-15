# BCI 服务 Pad 端对接修改说明

> 适用对象：Pad App 开发
> 眼镜端模块：`bci_service`（`com.goolton.eegservice`）
> 日期：2026-12-02
> 结论：**Pad 端唯一必须改的是 UDP 数据解析**。控制指令、蓝牙 SDK 媒体拉取、`photo_received` 删除流程都不变。

---

## 1. 改动总览

| 项目 | 是否需要 Pad 改动 | 说明 |
|---|---|---|
| UDP 数据格式 | **必须改** | 旧的 Mock 格式 `{"eeg":..,"es":..}` 已删除，改为 `result` / `raw` 两类 JSON |
| 控制指令（`eeg_start` / `eeg_stop` / `query_status` / `photo_received`） | 不需要 | 字段和含义不变 |
| 眼镜上报事件（`eeg_status` / `eeg_first_packet` / `error`） | 不需要 | 不变，没有新增事件 |
| 测试字段 `test_mode` / `test_capture` / `simulated` | 建议清理 | 眼镜端已删除，Pad 继续发也会被忽略；不要再依赖 `simulated` |
| 照片拉取、删除 | 不需要 | 照片 id 从 EXIF JSON 里读、原样回传即可 |
| 照片目录 / 文件名 | 仅当 Pad 按目录名过滤时需要改 | 目录由 `batch_NNN` 改为 `eeg_yyyyMMdd` |

---

## 2. 整体链路（与原来一致）

```
脑机芯片 --串口--> 固件 bci_emotion --@bci_stream--> 眼镜 bci_service
                                                     ├─ 本地判断拍照，照片存本地（不通知 Pad）
                                                     └─ UDP 转发 result/raw ──> Pad（仅在 eeg_start 之后）

Pad --蓝牙 SDK(原有)--> 媒体服务拉取照片
Pad --photo_received--> 眼镜 bci_service 删除本地照片
```

**行为变化（Pad 需知晓，代码一般不用改）：**

- 眼镜服务一启动就开始接收脑电数据并判断拍照，**和 Pad 是否连接、是否开启 UDP 无关**。
- `eeg_start` 只负责开始 UDP 转发；`eeg_stop` 只停止 UDP 转发，**不会停止拍照**。
- 拍照成功/失败都**不会**通知 Pad。

---

## 3. 控制指令（不变）

通过原有 `Action.APP_DATA` 通道下发，`data` 为以下 JSON 字符串。

### 3.1 eeg_start — 开始 UDP 转发

```json
{
  "cmd": "eeg_start",
  "request_id": "req-001",
  "session_id": "s-20261202-01",
  "ip": "192.168.1.20",
  "port": 9000,
  "protocol_version": 1
}
```

- `session_id`、`ip`、`port`(1~65535) 必填；`protocol_version` 可省略，填写时必须为 `1`。
- 重复发送 `eeg_start` 会替换旧会话（先对旧会话回 `eeg_status IDLE`，再对新会话回 `eeg_status STREAMING`）。

### 3.2 eeg_stop — 停止 UDP 转发

```json
{ "cmd": "eeg_stop", "request_id": "req-002" }
```

### 3.3 query_status — 查询转发状态

```json
{ "cmd": "query_status", "request_id": "req-003" }
```

### 3.4 photo_received — 拉取完成后删除眼镜本地照片

```json
{ "cmd": "photo_received", "request_id": "req-004", "photo_ids": ["20261202_001", "20261202_002"] }
```

- `photo_ids` 填从照片 EXIF JSON 中读出的 `id`，原样回传。
- 该指令眼镜端不回事件，删除结果只记日志。

---

## 4. 眼镜上报事件（不变）

| event | 触发时机 | 主要字段 |
|---|---|---|
| `eeg_status` | `eeg_start` 成功、`eeg_stop`、会话被替换、UDP 发送失败、`query_status` | `state`: `STREAMING` / `IDLE`，`session_id`，`request_id` |
| `eeg_first_packet` | 本次会话第一包 UDP 发出后 | `session_id`，`state=STREAMING` |
| `error` | 指令不合法等 | `code`，`message`，`request_id` |

错误码：

| code | 含义 |
|---|---|
| `BCI_4001` | 不支持的指令 |
| `BCI_4002` | `session_id` / `ip` / `port` 不合法，或 IP 无法解析 |
| `BCI_4003` | `protocol_version` 不支持 |
| `BCI_4502` | 眼镜端无法创建 UDP socket |

> 注意：UDP 发送过程中失败，眼镜会自动停止转发并上报 `eeg_status` `state=IDLE`，Pad 收到后可重新发 `eeg_start`。

---

## 5. UDP 数据格式（**必须改**）

- 传输：UDP，眼镜 → `eeg_start` 中的 `ip:port`。
- 每个 UDP 包是一个完整的 UTF-8 JSON 对象，用 `type` 区分。
- 两种包交替到达，Pad 需按 `type` 分发，不要假设顺序。

### 5.1 result — 情绪结果包（约 1 包/秒）

有结果时：

```json
{"type":"result","seq":12,"tick":12000,"quality":2,"emotion":75,"confidence":80,"artifact":0,"valid":true}
```

固件暂未给出情绪结果时（**字段不减少，值为 null**）：

```json
{"type":"result","seq":13,"tick":13000,"quality":2,"emotion":null,"confidence":null,"artifact":null,"valid":false}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `type` | string | 固定 `"result"` |
| `seq` | long | 包序号，无符号 32 位，可能回绕 |
| `tick` | long | 固件时间戳(ms)，无符号 32 位，可能回绕；不是日期时间 |
| `quality` | int | 信号质量（取值含义待驱动/算法确认） |
| `emotion` | int / null | 情绪值，`valid=false` 时为 null |
| `confidence` | int / null | 置信度，`valid=false` 时为 null |
| `artifact` | int / null | 伪迹检测，0 表示无伪迹；`valid=false` 时为 null |
| `valid` | boolean | 本包是否有有效情绪结果 |

**Pad 必须做：** `emotion` / `confidence` / `artifact` 按可空解析；以 `valid` 判断是否展示情绪数据。

### 5.2 raw — 原始脑电波形包（约 2 包/秒）

```json
{"type":"raw","seq":100,"tick":12500,"rate":512,"samples":[12,-8,35,  ...]}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `type` | string | 固定 `"raw"` |
| `seq` | long | 包序号，无符号 32 位 |
| `tick` | long | 固件时间戳(ms)，无符号 32 位 |
| `rate` | int | 采样率，当前固定 512 Hz |
| `samples` | int[] | 原始采样点，按时间顺序，每包最多 256 个（16 位有符号原始值，物理单位待驱动确认） |

### 5.3 旧格式 → 新格式对照

| 旧（已删除） | 新 |
|---|---|
| `{"eeg":[...],"es":..}` 单一包 | 拆成 `type=result` 和 `type=raw` 两种包 |
| `simulated` 字段 | 删除，数据均来自真实芯片 |

### 5.4 Pad 解析参考（Kotlin）

```kotlin
val obj = JsonParser.parseString(String(packet.data, 0, packet.length, Charsets.UTF_8)).asJsonObject
when (obj.get("type")?.asString) {
    "result" -> {
        val valid = obj.get("valid").asBoolean
        val emotion = obj.get("emotion")?.takeUnless { it.isJsonNull }?.asInt
        val confidence = obj.get("confidence")?.takeUnless { it.isJsonNull }?.asInt
        val artifact = obj.get("artifact")?.takeUnless { it.isJsonNull }?.asInt
        // valid=false 时三者均为 null
    }
    "raw" -> {
        val rate = obj.get("rate").asInt
        val samples = obj.getAsJsonArray("samples").map { it.asInt }
    }
    else -> { /* 未知类型忽略，便于以后扩展 */ }
}
```

---

## 6. 照片相关（Pad 一般不用改）

- 拍照规则（眼镜本地判断）：情绪值 ≥ 60、伪迹 = 0、置信度 ≥ 60，**连续 10 个 result 包**都满足即拍一张。
- 保存目录：`Pictures/EEG/eeg_yyyyMMdd/`，同一天的照片在同一个目录（原来是 `Pictures/EEG/batch_NNN/`）。
- 文件名：`EEG_yyyyMMdd_NNN.jpg`，NNN 每天从 001 开始。
- EXIF `ImageDescription` 中的 JSON 字段不变：

```json
{"id":"20261202_001","path":"eeg_20261202/EEG_20261202_001.jpg","emotion":75,"timestamp":"2026-12-02 17:00:00","gps":{"lat":null,"lon":null}}
```

  - `emotion`：触发拍照那一包的实际情绪值。
  - `path`：已与实际文件路径一致（旧版 `path` 与文件名不一致）。
  - `gps`：暂无数据源，为 null。
- 如果 Pad 的媒体拉取逻辑是**按目录名 `batch_` 过滤**，需改为匹配 `eeg_` 前缀或直接遍历 `Pictures/EEG/` 下全部子目录。

---

## 7. Pad 端改动清单

1. **[必须]** UDP 接收改为按 `type` 解析 `result` / `raw`，删除旧 `eeg` / `es` 解析。
2. **[必须]** `result` 包的 `emotion` / `confidence` / `artifact` 按可空处理，用 `valid` 判断有效性。
3. **[建议]** `seq`、`tick` 用 long 接收，并允许回绕。
4. **[建议]** 下发指令中去掉 `test_mode`、`test_capture`；不再读取 `simulated`。
5. **[视情况]** 媒体拉取若依赖 `batch_` 目录名，改为 `eeg_yyyyMMdd`。
6. **[知晓]** `eeg_stop` 后眼镜仍会继续拍照存本地，照片随下次媒体拉取一并获取。

---

## 8. 待联调确认

- `quality` 取值范围及含义。
- `emotion` / `confidence` 取值范围（按 0~100 理解，待算法确认）。
- `samples` 的物理单位/换算系数。
