# PC 端 BCI UDP 调试接收使用说明

本文说明如何将眼镜端收到的 BCI 数据镜像到 PC，并使用 `bci_udp_receiver.py` 接收和查看。PC 镜像默认关闭，需要通过 ADB 显式开启。

ADB 配置与启停命令要求眼镜安装包含 `PcDebugTargetReceiver` 的新版 BCI 服务 APK。若设备仍运行旧 APK，该组件命令不会生效。

## 1. 配置眼镜要发送到的 PC IP 和端口

确保 PC 与眼镜网络互通。在 Windows 命令提示符运行 `ipconfig`，找到眼镜可访问的 Wi-Fi 或以太网适配器 IPv4 地址。下面以 PC 地址 `192.168.14.167`、UDP 端口 `9000` 为例。

配置眼镜端目标地址和端口：

```bat
adb shell am broadcast -n com.goolton.eegservice/.control.PcDebugTargetReceiver -a com.goolton.eegservice.action.CONFIGURE_PC_DEBUG_TARGET --es ip 192.168.14.167 --ei port 9000
```

IP 和端口会保存在眼镜端，服务重启或设备重启后仍然使用该配置。端口必须在 `1` 到 `65535` 之间。

## 2. 准备 PC UDP 接收端口

接收脚本默认监听 `9000/UDP`。若 Windows 防火墙拦截入站数据，需要允许该 UDP 端口通过。下面命令可用管理员权限的 PowerShell 添加入站规则：

```powershell
New-NetFirewallRule -DisplayName "BCI UDP 9000" -Direction Inbound -Protocol UDP -LocalPort 9000 -Action Allow
```

若选择其他端口，防火墙端口、脚本监听端口、眼镜目标端口必须一致。

## 3. 启动接收脚本并开启眼镜端 PC 镜像

建议先启动接收脚本，再开启眼镜端镜像。UDP 不会缓存接收端尚未监听时发出的数据包。

在 PC 的 CMD 或 PowerShell 运行。这里 `E:\bci_udp\bci_udp_receiver.py` 是接收脚本文件的存放路径，`E:\bci_udp\logs` 是接收数据和汇总文件的保存目录。请确认脚本文件已放在该位置，脚本会在需要时自动创建 `logs` 目录：

```bat
python E:\bci_udp\bci_udp_receiver.py --port 9000 --dir E:\bci_udp\logs
```

脚本启动后会显示监听端口及输出目录。保持该窗口运行。然后在另一个 CMD/PowerShell 窗口通过 ADB 开启眼镜端发往 PC 的镜像：

```bat
adb shell am broadcast -n com.goolton.eegservice/.control.PcDebugTargetReceiver -a com.goolton.eegservice.action.CONFIGURE_PC_DEBUG_TARGET --ez enabled true
```

开启状态会持久化。眼镜 BCI 服务运行并收到驱动数据后，会把 `result` 和 `raw` 数据包发往已配置的 PC 地址。关闭 PC 镜像使用：

```bat
adb shell am broadcast -n com.goolton.eegservice/.control.PcDebugTargetReceiver -a com.goolton.eegservice.action.CONFIGURE_PC_DEBUG_TARGET --ez enabled false
```

修改眼镜目标端口后，也要同步修改脚本 `--port` 参数和防火墙规则。脚本不使用 ADB，在 PC 上运行。

## 4. 查看脚本输出文件

每次启动脚本会在输出目录创建一组带启动时间戳的文件，例如 `bci_raw_frames_20261203_150000.csv`。脚本运行期间会定期刷新数据文件。按 `Ctrl+C` 停止后会生成汇总文本。

| 文件 | 内容 |
| --- | --- |
| `bci_<时间戳>.jsonl` | 每个收到的 UDP 数据报一行 JSON，保留原包字段，并附加接收时间和发送端 IP。 |
| `bci_result_<时间戳>.csv` | 每个 `result` 包一行，便于表格查看情绪、质量等结果字段。 |
| `bci_raw_<时间戳>.csv` | 原始波形逐采样点展开，一行一个样本，适合导入工具分析，行数较多。 |
| `bci_raw_frames_<时间戳>.csv` | 原始波形逐帧记录，一行一个 UDP `raw` 包，整帧 `samples` 数组保存在一个单元格。 |
| `bci_summary_<时间戳>.txt` | 本次运行的接收包数、序号缺口估算、质量分布、有效情绪统计、采样值范围和发送端地址汇总。停止脚本后写出。 |

### JSONL 字段

脚本将收到的包字段原样写入，并添加：

| 字段 | 含义 |
| --- | --- |
| `recv` | PC 收到该 UDP 包时的 Unix 时间戳，单位为秒。 |
| `from` | UDP 发送端的 IP 地址。 |
| `type` | 包类型，`result` 表示结果数据，`raw` 表示原始波形数据。 |

其余字段按 `type` 对应下表。

### Result CSV 与 JSON 字段

`bci_result` 的字段如下：

| 字段 | 含义 |
| --- | --- |
| `recv_time` | PC 接收时间的 Unix 时间戳，单位为秒。 |
| `seq` | 固件结果包序号，可用于观察序号是否跳变。 |
| `tick` | 固件提供的时间计数，编码器按毫秒计。 |
| `quality` | 驱动输出的信号质量码，具体码值含义以驱动协议为准。 |
| `emotion` | 驱动输出的情绪值。无效结果时为空或 JSON `null`。 |
| `confidence` | 情绪结果置信度。无效结果时为空或 JSON `null`。 |
| `artifact` | 驱动输出的伪迹结果。无效结果时为空或 JSON `null`。 |
| `valid` | 当前情绪结果是否有效。 |

CSV 中布尔值显示为 `True` / `False`，空值单元格表示该字段未提供。

### Raw 波形字段

`bci_raw_frames` 的字段如下：

| 字段 | 含义 |
| --- | --- |
| `recv_time` | PC 接收该 UDP 包的 Unix 时间戳，单位为秒。 |
| `seq` | 原始波形帧序号。 |
| `tick` | 帧起始时间计数，来自固件，编码器按毫秒计。 |
| `rate` | 采样率，当前协议为 `512` 点/秒。 |
| `sample_count` | 本帧 `samples` 中的采样点个数，当前每帧最多 256 点。 |
| `samples` | JSON 数组形式的整帧采样值。 |

`bci_raw` 将相同数据拆成每点一行，字段如下：

| 字段 | 含义 |
| --- | --- |
| `recv_time` | 接收该帧时的 PC 时间，同一帧中的采样点共享该值。 |
| `seq` | 该采样点所属的原始波形帧序号。 |
| `t_ms` | 采样点时间估算值，按 `tick + 点在帧内的索引 × 1000 / rate` 计算。 |
| `value` | 原始采样点值。物理单位和换算方式以驱动协议为准。 |

### Summary 汇总字段

- `result`、`raw` 和合计接收包数按包类型统计。
- 序号缺口依据同类型连续收到的 `seq` 跳号估算。网络重排、重复包或设备序号重置可能影响该估算。
- `quality` 统计每种质量码对应的 `result` 包数。
- 有效情绪统计只纳入 `valid=true` 且 `emotion` 为数字的结果，包含数量、最小值、最大值和平均值。
- 原始采样值范围统计全部收到的数值型 `samples`，包含点数、最小值和最大值。
- 发送端列出脚本实际观察到的源 IP 和 UDP 源端口。

## 常用参数

```bat
python E:\bci_udp\bci_udp_receiver.py --port 9000 --dir E:\bci_udp\logs
```

- `--port`：PC 本地监听端口，默认 `9000`。
- `--dir`：输出目录，默认当前目录。
- `--quiet`：不逐包打印到命令行，但仍写入文件。
- 按 `Ctrl+C` 停止接收并写出 `bci_summary`。
