<p align="center">
  <img src="docs/images/banner.png" alt="炬为监控 Juwei Meter Monitor Banner" width="100%">
</p>

# 炬为监控（Juwei Meter Monitor）

面向 **炬为 / ATorch** 系列 USB 充电流表的开源上位机套件，包含 **PC 网页监控版（零依赖 Python）** 与 **Android 竖屏监控 App（Kotlin + Jetpack Compose）**，同时公开实测逆向整理的完整通信协议文档、专业仪表的日志录制机制对照以及官方原版软件参考包。

## 界面预览

### PC 端桌面 EXE / 网页工作台
![PC 端桌面 EXE / 网页监控工作台](docs/images/pc-monitor.png)

### Android 竖屏监控 App（记录仪主屏 & 公共下载目录日志页）
![Android 竖屏监控 App 预览](docs/images/android-preview.png)

### 协议帧结构速览
![蓝牙 SPP / BLE 通信协议帧结构](docs/images/protocol-frame.png)

> **实测设备声明**
> - 本项目实机联调与协议校验基于：**炬为 Type-C / USB 安全充电多功能测检侧移十字表板**（经典蓝牙 SPP 36 字节 `FF 55 01 03` 帧）。
> - 不同型号与批次的蓝牙广播名称各不相同，本工具界面统一显示为「**蓝牙连接**」，不将特定设备的蓝牙名称作为默认名称。
> - 炬为 / ATorch 其他型号（T9P、T3P、UD18、UD24、DL24 等）未做实机测试；根据官方软件与协议家族推断**理论上通用**，如需适配具体字段请对照 [docs/PROTOCOL.md](docs/PROTOCOL.md)。

## 仓库目录

| 路径 | 说明 |
| --- | --- |
| `pc-web-monitor/` | PC 端网页监控工作台（Python 标准库，无 `pyserial` / `bleak` 依赖，双击 `start.bat` 启动） |
| `android-app/` | Android 竖屏监控 App 完整源码（Kotlin + Jetpack Compose，v2.3.1） |
| `releases/` | 已签名可直接安装的 `Juwei_Monitor_v2.3.1.apk`（保留 `v2.2.0.apk`）与免安装单文件 `Juwei_Monitor_v2.2.0.exe` |
| `docs/PROTOCOL.md` | 蓝牙 SPP / BLE 36B 帧、校验算法、`0x11` 远控指令、USB HID 64B 帧与字段读取/修改全解 |
| `docs/LOGGING_REFERENCE.md` | 参考 POWER-Z KM003C / WITRN C5 / FNIRSI FNB58 的日志保存、开关、采样率与停录触发对照 |
| `reference-official/` | 官方原版资料参考归档（APK、PC EXE、T9P PC 安装包、联机说明 PDF/TXT） |

## 核心特性

1. **纯真实硬件数据**：不内置虚拟/演示模式，直连真实蓝牙 SPP / BLE / USB OTG HID 数据流。
2. **界面极简克制**：主屏聚焦 4 个核心物理量——`VBUS 电压 (V)`、`IBUS 电流 (A)`、`POWER 功率 (W)`、`表体温度 (°C)`（明确标注为电流表内部温度，非被测设备温度）；`D+ / D-` 仅静默写入 CSV 留档，不干扰主屏阅读。
3. **默认关闭自动日志（手动开启才保存）**：
   - PC 与 Android 启动后**默认 `auto_log = false`**，不会在未确认的情况下自动创建或写入 CSV 文件。
   - 仅当用户手动点击「**自动日志: 关 → 开**」或「**手动录制**」按钮后，才开始创建并写入 UTF-8 BOM CSV 文件（Excel 打开中文不乱码）。
   - 支持 **记录间隔（1s / 2s / 5s）** 与可选 **满电自动停录（电流 `< 0.05A` 持续 `60s`）**。
4. **手机公共下载目录直存**：Android 端 CSV 直接保存到系统公共目录 **`下载/JuweiMeter/Juwei_SPP_YYYYMMDD_HHMMSS.csv`**（Android 10+ 走 `MediaStore.Downloads` 免存储权限，Android 7–9 走 `DIRECTORY_DOWNLOADS`），文件管理器立即可见，不再藏在 App 私有目录。
5. **换设备自动分段归档**：无供电（`< 2.0V`）或轻载（`< 0.03A`）持续 `>= 2s` 后重新带载（`>= 0.05A`），自动归档上一段统计（时长、均/峰 V/A/W、mAh、Wh）并开启新段，避开快充重新握手（通常 `< 1s`）造成的误切段。
6. **防误触远控**：表屏翻页、背光时长、清零 Wh / mAh 等指令默认折叠，清零操作带二次确认弹窗。

## 快速开始

### 1. PC 端桌面 EXE / 网页监控版（Windows）

- **方式 A（推荐，免安装单文件 EXE）**：直接下载运行 `releases/Juwei_Monitor_v2.2.0.exe`。启动后自动在本地起后端服务并拉起系统 Edge / Chrome 的 `--app=` 独立桌面窗口（无地址栏、无标签页，关闭窗口即自动退出后台进程）；如需改用默认浏览器打开，可运行 `Juwei_Monitor_v2.2.0.exe --browser`。CSV 日志保存在 EXE 同级 `logs/` 目录，默认不创建文件。
- **方式 B（源码运行，零依赖）**：
  1. 在 Windows 系统蓝牙设置中配对你的电流表（不同型号蓝牙名称不同，常见配对码 `1234`），系统会自动分配一个传出 COM 口。
  2. 确保已安装 Python 3.10+（无需 `pip install` 任何第三方包）。
  3. 双击 `pc-web-monitor/start.bat`（或运行 `python pc-web-monitor/server.py`）。
  4. 浏览器打开 `http://127.0.0.1:18960`。
  5. 程序会自动枚举本机蓝牙传出串口（排除空的传入占位口），也可在页面手动指定 COM 口或切换波特率。

CSV 日志默认输出到 `logs/`，仅在点击页面「自动日志」开关开启后才创建文件。

> **关于 EXE 架构选型**：选用 **「内置轻量 Python 后端 + 系统 Edge/Chrome `--app=` 独立窗口」** 而非 Electron 或重写 WinForms UI。体积极小（单文件约十几 MB，而非 Electron 150 MB+），PC 网页版与桌面 EXE 共用同一套高分辨率 Canvas 双 Y 轴 UI，零重复维护。

### 2. Android 竖屏监控 App

1. 直接安装 `releases/Juwei_Monitor_v2.3.1.apk`（Android 7.0+，API 24+，目标 API 35）。
2. 在手机系统蓝牙设置中先配对你的电流表（常见配对码 `1234`），打开 App 点击顶部设备条选择「蓝牙连接 / SPP」连接（也支持 `BLE` 和 `USB OTG HID`）。
3. **后台/息屏保活与时间戳校准**：v2.3.1 起内置 `connectedDevice | dataSync` 前台服务与 `PARTIAL_WAKE_LOCK`，独立后台单线程处理采样与 CSV 写入，并对唤醒后的突发积压帧按表体计时器回推校准时间戳；国产 ROM 建议在「统计」页点击「忽略电池优化（后台保活）」设为无限制。
4. **离线本机电池监控**：未连接电流表时仍每秒采集本机电量（`%`）、电池电压（`V`）、电池电流（`mA`）与功率（`W`），电流表侧显示 `0.00` 与「未连接」，曲线自动切换为本机电压/电流；CSV 使用 `Juwei_BAT_` 前缀并同步标注 `电流表状态=未连接`。
5. 需要保存测量数据时，在顶部工具条或「记录」页点击「**自动日志: 关 → 开**」（或点「**手动录制**」），并按需选择 `1s / 2s / 5s` 记录间隔与「满电停录」。
6. 录制文件可在系统文件管理器 **`下载/JuweiMeter/`** 中直接查看，或在 App 内一键分享导出。

### 3. 本地编译 Android 源码

```bash
cd android-app
# 在 local.properties 中配置 sdk.dir=<你的 Android SDK 路径>
gradle assembleRelease
```

环境参考：JDK 17、Gradle 8.14、AGP 8.13.2、Kotlin 2.3.10、Android SDK 36（`build-tools 35.0.0`）、Compose BOM `2026.06.00`。

## 协议与日志文档

- 协议逆向、字节偏移、校验和与二次修改方法：[docs/PROTOCOL.md](docs/PROTOCOL.md)
- 主流专业电表日志机制与参数对照：[docs/LOGGING_REFERENCE.md](docs/LOGGING_REFERENCE.md)

## 官方下载链接与 `reference-official/` 参考包

根据开源研究与归档需要，本仓库在 `reference-official/` 中附带了实测时使用的官方配套原版软件与说明书（仅用于协议对照与兼容性参考，原软件版权归炬为 / ATorch 官方所有）。

### 官方渠道链接
- **官方中文站（重庆欢琪科技 / ATorch）**：http://www.atorch.cn/ （进入「说明书/软件」栏目查找对应型号资料包，如 `T9P手机和电脑软件以及说明书下载`）
- **官方英文站软件下载页**：http://en.atorch.cn/Download.aspx?ClassID=4
- **官方详细飞书说明书 / 固件 / 视频**（源自官方资料包内说明文件）：https://s4p03c7n5e.feishu.cn/wiki/DuP7wYTeFiSLgLk4a24cTdxcnod
- **手机端官方 App**：iOS 在 App Store 搜索 `E_test`；Android 可使用下方归档 APK 或在 Google Play 搜索 `E-test`

### 仓库内已归档的官方文件
| 文件 | 说明 |
| --- | --- |
| [`reference-official/T9P_PC_Application_V1.1.0.rar`](reference-official/T9P_PC_Application_V1.1.0.rar) | 官方 HID 接口 PC 上位机安装包（含 `DcTester.exe`） |
| [`reference-official/蓝牙SPP协议串口电脑版电能表测试程序.exe`](reference-official/蓝牙SPP协议串口电脑版电能表测试程序.exe) | 官方蓝牙 SPP 串口 PC 端测试程序 |
| [`reference-official/Android phone Bluetooth APP.apk`](reference-official/Android%20phone%20Bluetooth%20APP.apk) | 官方 Android 蓝牙联机 App（`E_test`） |
| [`reference-official/电脑端蓝牙联机方式.pdf`](reference-official/电脑端蓝牙联机方式.pdf) | 官方电脑端蓝牙联机步骤 PDF |
| [`reference-official/联机软件对应说明 - 必看！！！.txt`](reference-official/联机软件对应说明%20-%20必看！！！.txt) | 官方各平台软件对应说明 |
| [`reference-official/更详细说明书复制里面链接到浏览器打开.txt`](reference-official/更详细说明书复制里面链接到浏览器打开.txt) | 官方飞书文档地址 |

## 许可证

本仓库自研源码与文档（`pc-web-monitor/`、`android-app/`、`docs/`）基于 [MIT License](LICENSE) 开源；`reference-official/` 中官方二进制与文档归原版权方所有。
