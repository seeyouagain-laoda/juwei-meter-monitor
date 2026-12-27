# 主流 USB 电流表日志保存机制对照与设计说明

在重新设计本项目的日志功能前，我们对照调研了业内三款主流工程级 USB 功率计（**ChargerLAB POWER-Z KM003C**、**WITRN C5**、**FNIRSI FNB58**）的日志开关、触发规则、采样间隔与导出格式，并结合用户实际使用习惯做了取舍。

## 1. 三款主流参考设备对比

| 维度 | ChargerLAB POWER-Z KM003C | WITRN C5 / PC 上位机 | FNIRSI FNB58 | 本项目（炬为监控 v2.2.0） |
| --- | --- | --- | --- | --- |
| 默认是否自动落盘 | 否（需在上位机/表体显式 Start） | 否（手动开始/按触发录制） | 否（手动开始录制） | **否（默认关闭，手动开启才写入）** |
| 开关形式 | 记录仪 `Start / Stop` + 表体离线记录开关 | `Start / Stop` + 条件触发录制 | 曲线界面录制按钮 | **显式「自动日志: 关/开」主开关 + 「手动录制/封存」** |
| 采样 / 写盘间隔 | 支持 `1 / 10 / 50 / 1000 Hz`（受缓存深度约束） | 支持秒级/毫秒级可调 | 支持多档采样率 | **`1s / 2s / 5s` 可选**（受限于蓝牙 SPP 约 1Hz 推帧） |
| 自动停止触发 | 支持定时停止 / 容量/满电条件 | 支持低电流阈值自动停录 | 支持容量/时长/低流自动停录 | **可选「满电停录」：`IBUS < 0.05A` 持续 `60s`** |
| 异常防丢策略 | 离线缓存/分段写盘 | 周期刷新缓冲区 | 定时分块落盘 | **每写 5 行主动 `flush()`** |
| 导出格式 | CSV（上位机导出）/ `.sqlite` | CSV / Excel | CSV / 图片 | **UTF-8 BOM CSV**（Excel 双击中文不乱码） |
| 手机端保存位置 | 主要依赖 PC 上位机 | 主要依赖 PC 上位机 | 私有或导出分享 | **系统公共目录 `下载/JuweiMeter/`**（文件管理直接可见） |

## 2. 本项目关键设计决策

### 2.1 默认关闭自动保存（不偷建空文件）
很多工具在启动后就默默新建 CSV 并持续写磁盘，导致用户只是“顺便看一眼功率”，文件夹里就堆满大量 `0` 行或无意义文件。本项目严格遵循：
- 程序启动时 `auto_log = false`，**不创建任何 CSV 文件**。
- 只有用户明确点击 **「自动日志: 关 → 开」**（或 **「手动录制」**）后，才开始创建并写入。
- Android 端会记住用户上一次的开关状态、采样间隔与满电停录选项；但首次安装默认保持**关闭**。

### 2.2 公共下载目录而非私有目录
Android 10+ 常见应用习惯把 CSV 写进 `Android/data/<pkg>/files/` 或内部 `filesDir`，用户在微信/QQ 发文件或连电脑拷数据时极难找到。本项目实现：
- **Android 10+（API 29+）**：使用 `MediaStore.Downloads.EXTERNAL_CONTENT_URI`，设置 `RELATIVE_PATH = "Download/JuweiMeter"` 与 `IS_PENDING` 原子标记，**免任何存储权限**直接写入系统公共下载目录。
- **Android 7–9（API 24–28）**：使用 `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/JuweiMeter/`（仅在 `maxSdkVersion="28"` 申请 `WRITE_EXTERNAL_STORAGE`）。
- 文件命名：`Juwei_SPP_YYYYMMDD_HHMMSS.csv` / `Juwei_BLE_YYYYMMDD_HHMMSS.csv` / `Juwei_HID_YYYYMMDD_HHMMSS.csv`。

### 2.3 CSV 统一字段规范（UTF-8 BOM）

Android 端 v2.3.1 起新增 `电流表状态`、`设备电量(%)`、`设备电压(V)`、`设备电流(mA)`、`设备功率(W)` 字段（未连接电流表时表体列置 `0`，持续记录本机充放电）：

```csv
时间,电流表状态,电压(V),电流(A),功率(W),D+(V),D-(V),CC1(V),CC2(V),表体温度(C),设备电量(%),设备电压(V),设备电流(mA),设备功率(W),分段,本段备注,表体累计(mAh),表体累计(Wh),校验
```

设计取舍：
- **界面做减法，CSV 做加法**：虽然主屏已去掉 `D+ / D-` 与原始帧干扰，但 CSV 仍静默保留 `D+ / D-`（T9P USB HID 还会记录 `CC1 / CC2`），方便事后做快充握手复盘或 Excel 绘双轴曲线。
- **带 `分段` 与 `本段备注`**：同一份长时间录制的 CSV 可以跨多个被测设备，事后按 `分段` 列透视汇总即可得到每个设备的总 mAh / Wh 与平均功率。
- **带 `校验` 列（`OK` / `ERR`）**：蓝牙偶发丢字节或干扰帧可在数据分析阶段一键过滤。

## 3. 参数对照表

| 参数键（PC `server.py` / Android `SharedPreferences`） | 默认值 | 可选值 | 作用 |
| --- | --- | --- | --- |
| `auto_log` | `false` | `true` / `false` | 自动日志总开关，仅手动开启后开始落盘 |
| `log_interval_s` / `log_interval_sec` | `1` | `1` / `2` / `5` (秒) | 写盘抽样间隔（画面曲线仍保持实时刷新） |
| `auto_stop_low_a` | `false` | `true` / `false` | 满电低流自动停录（`< 0.05A` 持续 `60s` 后封存并关闭） |
| `price_kwh` | `0.60` | `0.0`–`10.0` (元/度) | 挂路由器/NAS 长期监控时用于估算日/月电费 |
