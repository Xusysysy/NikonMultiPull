# NikonMultiPull

同一局域网（STA 模式）内，一台 Android 手机/平板同时连接多台尼康相机，通过 **PTP/IP（TCP 15740）** 自动发现并自动拉取每台相机新拍摄的照片。不使用 USB 有线中转、不依赖相机热点直连、不使用 FTP 推送。

仓库包含两层交付：

| 目录 | 内容 | 状态 |
|---|---|---|
| [`android/`](android/) | **正式交付**：Android 原生 Kotlin 多模块工程（minSdk 26 / targetSdk 35 / Compose / 协程+Flow / Room+DataStore / 原始 TCP Socket PTP/IP / NsdManager） | 构建出 `android/dist/NikonMultiPull-debug.apk`（18.8 MB），40 个 JVM 测试通过 |
| [`desktop/`](desktop/) | **原理验证**：Electron 桌面应用（原生 HTML/JS），同一套 PTP/IP 协议实现 + 多相机管理器 + 仿真 3 台相机界面，已打包 Windows 安装版/便携版 | 22 个 Node 测试 + Electron E2E 通过，`desktop/release/` 有安装包 |

> 真实尼康相机尚未验证（手头无真机）。所有设备相关结论均来自 Fake PTP/IP 服务器与协议规范，真机矩阵见 [docs/TESTING.md](docs/TESTING.md)，未验证项已明确标注。

## 快速开始

### Android（正式交付）

```powershell
$env:JAVA_HOME = "D:\software\AndroidStudio\jbr"          # 本机 JDK 21（Android Studio 自带 JBR）
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"        # 本机 SDK：platforms/android-36, build-tools 36.0.0
cd android
.\gradlew.bat :app:assembleDebug                            # 产出 app/build/outputs/apk/debug/app-debug.apk
.\gradlew.bat :core-ptpip:testDebugUnitTest :core-storage:testDebugUnitTest :core-transfer:testDebugUnitTest
```

安装：`adb install -r android/dist/NikonMultiPull-debug.apk`（APK 已随仓库提供）。

使用步骤：
1. 手机与所有相机连接**同一个路由器/AP**（STA 模式）。
2. 打开 App → 点「扫描局域网」（NsdManager 查询 `_ptp._tcp`）；若相机不广播 mDNS，点「手动添加 IP」填相机 IP（默认端口 15740）。
3. 首次连接点「输入 PIN 配对」，输入相机屏幕上的 PIN；成功后 GUID 持久化到 DataStore，之后启动自动重连。
4. 保持前台服务运行（通知栏显示「在线相机 N 台 · 正在下载 M 个」），相机拍新照片后自动下载到
   `Pictures/NikonMultiPull/<相机名>_<序列号>/<yyyy-MM-dd>/<原文件名>_<cameraId>.<ext>`。

### Electron 原理验证版

```powershell
cd desktop
npm install                 # 已安装 electron 45 / electron-builder 26 / playwright
npm test                    # 22 个测试（帧编解码/事件/去重/命名/续传/多相机/中断重连）
node scripts/probe.js --fake --pin 1234 --size 300000 --download "$env:TEMP\nmp-probe"   # 协议探针 CLI
npm start                   # 打开桌面应用
node test/e2e-electron.js   # Playwright 驱动：仿真 3 台相机 → 逐台 PIN 配对 → 拍摄 → 验证 6 个文件落盘
npm run dist                # electron-builder 打包（release/ 已有 NikonMultiPull Setup 0.1.0.exe / 便携版）
```

桌面应用内点「仿真：3 台相机」→ 逐台输入 PIN（默认 `1234`）→「仿真拍摄」即可看到多相机同时自动拉取。

## 协议验证 Spike（PROMPT 要求的第一步）

`desktop/scripts/probe.js` 与 `android/core-ptpip` 的 `FakePtpCamera` + `PtpIpSession` 就是 spike：

- 最小 PTP/IP 连接（InitCommandRequest/Ack、InitEventRequest/Ack）
- PIN 配对（`pin:<PIN>`）与 GUID 持久化重连
- `GetEvent (0x90C7)` 轮询 + 事件通道接收 `ObjectAdded (0x4002)`
- `GetObjectInfo`（未就绪 → 退避重试）与 `GetObject`（StartData/Data/EndData 分块，1MB/512KB）
- 3 台 Fake 相机同时在线、同时新照片、重复事件、下载中断续传、断线重连、一台断线不影响其他

```powershell
# 桌面探针（真实协议 + Fake 相机）
cd desktop; node scripts/probe.js --fake --pin 1234
# 连接真实相机（若有）：node scripts/probe.js --host 192.168.x.x --pin <相机PIN> --download C:\out
```

## 模块结构（Android）

```
android/
├── core-ptpip        帧编解码（Frames.kt）、会话状态机（Session.kt）、Fake 多相机测试服务器（FakePtpCamera.kt）
├── core-storage      Naming（去重键/命名/冲突）、ResumableDownloader（.part 续传）、MediaStoreSink
├── core-data         AppSettings/CameraProfile（DataStore）、TransferRecord（Room）、Repository
├── core-discovery    CameraDiscovery（NsdManager _ptp._tcp + 手动 IP + TCP 探活）
├── core-transfer     CameraActor（每相机协程 Actor）、CameraCoordinator（多相机 + 全局 Semaphore）
├── feature-cameras   Compose：相机列表页（扫描/手动 IP/PIN 配对/自动拉取开关/状态/最近照片/队列/错误）+ 传输记录页
├── feature-settings  Compose：设置页（轮询间隔/并发/保存目录/日志级别/导出日志）
└── app               Application 容器、PullService 前台服务（dataSync + 通知）、MainActivity、MediaStoreStorage
```

详细设计见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 关键设计点

- **每相机一个 Actor**：`CameraActor` 内部串行执行连接/配对/GetEvent/GetObjectInfo/下载命令；事件轮询循环与下载队列分离；一台相机断线不影响其他相机。
- **全局并发**：`CameraCoordinator` 用 `Semaphore(downloadConcurrency)` 限制同时下载数（默认 4，可配置）。
- **事件检测**：不假设相机会主动推照片。默认 500ms 周期调用 Nikon `GetEvent` 轮询；事件通道单独 TCP 连接接收 `ObjectAdded`；**30 秒对账**（`GetObjectHandles`）弥补事件丢失/文件未写完。
- **不盲下载**：收到 `ObjectAdded` 后先 `GetObjectInfo`，返回 `InvalidObjectHandle` 或大小 0 视为未就绪，指数退避重试（默认 6 次）。
- **去重**：`cameraId|objectHandle|filename|size`，Room 持久化；重复事件/对账重复发现都跳过已 DONE 的记录。
- **不覆盖**：`<原文件名>_<cameraId>.<ext>`，重名追加 `_1`、`_2`；`DirectorySink` 与 `MediaStoreSink` 均拒绝覆盖已存在文件。
- **断点续传**：先写 `.part`，完成后原子重命名；中断时保留 `.part`（记录 PAUSED），重连后对账重新入队，`ResumableDownloader` 按已有字节丢弃前缀续写。
- **错误分类**：`PtpErrorCode`（CONNECT_FAILED / CONNECT_TIMEOUT / PAIRING_REQUIRED / PAIRING_FAILED / SESSION_DISCONNECTED / OPERATION_TIMEOUT / OBJECT_NOT_READY / DOWNLOAD_INTERRUPTED / STORAGE_FAILED / PTP_ERROR / PROTOCOL_ERROR …），传输记录 `status` = QUEUED/DOWNLOADING/PAUSED/DONE/FAILED。
- **未知协议降级**：未知 opcode/事件码只记十六进制日志，不猜测字段，会话继续运行（`Session.kt` 的 `命令通道未知帧`/`事件通道未知帧`/`未知事件` 日志）。
- **GUID 稳定持久化**：配对成功即写入 DataStore（`CameraProfileStore`），之后 `connect(guidHex)` 不再生成随机 GUID。
- **前台服务**：`PullService`（`foregroundServiceType="dataSync"`，Android 14+ 合规），通知实时显示在线相机数与正在下载数。

## 真机实测（Nikon Z6III，2026-12-25）

在真实设备（`10.234.123.133:15740`，相机名 `Z6_3_8026851`，网络菜单 → 连接到计算机 + 自动发送）上已跑通的链路，并把桌面端与 Android 端协议层改为同一套实测协议：

- **帧格式**：该固件 PTP/IP 为**小端**（帧头 length/type、opcode u16、transactionId u32 全为 little-endian），与 CIPA 标准大端不同。
- **配对**：相机处于「连接到计算机」配对界面时接受新 GUID；`OpenSession` 后调厂商操作码 **0x952B**（相机屏幕显示 PIN）→ **0x935A(0x2001)**，相机屏幕显示「配对完成」，记住该 GUID。PIN 只在相机屏幕显示，不经网络传输。
- **重连**：用持久化 GUID 直接 `InitCommandRequest → InitCommandAck → 事件通道 → OpenSession`，无需再配对。
- **自动发送下载**：「连接到计算机」模式下对卡片对象的 `GetObjectInfo`/`GetObject` 返回 **0x200F AccessDenied**（与官方 WTU 行为一致）。开启相机「自动发送」并用相机快门拍照后，相机把文件放入发送队列：
  `ObjectAdded(0x4002) 事件 → 0x9010(NEXT_TRANSFER, 0x2001) 取队首记录(handle/路径/大小) → 0x1008 GetObjectInfo → 0x101B(GetPartialObject, 偏移+长度) 分块读取`。
- **实测结果**：`0x9010` 取到 `DCIM/134SH___/DSC_0576.NEF`（16,589,312 字节），`0x101B` 分块下载完整，文件头 `II*\0`（TIFF/NEF）校验通过，sha256 `c6a66a78218e86496796737043141eed74bf2085b8d32e6a967f3ddfac5409e5`，相机屏幕显示「上传成功」。
- **事件通道保活**：相机在事件通道会发 `ProbeRequest(13)`，需回 `ProbeResponse(14)`；客户端每 8s 也发一次 ProbeRequest。

复现脚本（`desktop/scripts/`）：
- `pair-probe.js`：0x952B/0x935A 配对探针
- `verify-reconnect.js`：GUID 重连 + 句柄/设备信息验证
- `queue-download.js`：0x9010 → 0x101B 真实下载
- `real-camera-wait.js`：桌面端 CameraManager 全流程（等相机快门拍照并自动拉取）

> 真机验证后，Android 端 `core-ptpip` / `core-transfer` 与桌面端同步改为小端 + 0x952B/0x935A + 0x9010/0x101B 流程；新 APK 已重新构建（`android/dist/NikonMultiPull-debug.apk`）。多相机同时真机、mDNS 扫描与 Android 端真机运行仍待在真机上补测。

## 与 PROMPT 的差异（如实说明）

1. **targetSdk 35**：`app/build.gradle.kts` 显式设置 `targetSdk = 35`；本机仅装 `android-36` 平台，`compileSdk = 36`（AGP 9 要求 compileSdk ≥ targetSdk 即可）。构建成功。
2. **AGP 9.3.2 + Gradle 9.9.4 + Kotlin 2.3.10**：AGP 9 内置 Kotlin 支持，模块不再应用 `org.jetbrains.kotlin.android` 插件。
3. **协议以实测为准**：最初按 CIPA 大端 + `pin:` 握手实现；真机（Z6III）实测后改为**小端 PTP/IP**，配对为 `0x952B → 0x935A(0x2001)`，下载为「自动发送队列」`0x9010 → 0x101B`（"连接到计算机" 模式下相机禁止卡片浏览，GetObjectInfo/GetObject 返回 0x200F）。该行为与开源项目 open-tether 对 Z6（固件 3.80）的记录一致（`docs`/参考来源见下）。
4. **MediaStore 写入**：Android 10+ 用 `RELATIVE_PATH + IS_PENDING` 写 `Pictures/NikonMultiPull/...`；Android 8/9 写 App 专用外部目录 `Android/data/dev.nikonmultipull.app/files/Pictures/...`。
5. **真机覆盖范围**：仅 Z6III 单台验证了配对、GUID 重连、0x9010/0x101B 下载；多相机同时在线、Android 端运行、mDNS 发现与文件名/去重等仍以 Fake 服务器测试为准，真机矩阵中标「未验证」。

## 测试与验收

| 项目 | 命令 | 结果 |
|---|---|---|
| 桌面 Node 测试 | `cd desktop; npm test` | 22/22 通过（帧编解码、事件解析、去重键、命名冲突、续传、配对/重连、延迟 ObjectAdded、未就绪重试、下载中断续传、3 相机并发、断线隔离） |
| Electron E2E | `cd desktop; node test/e2e-electron.js` | 通过：仿真 3 台相机 → PIN 配对 → 拍摄 → 6 个 JPG 落盘（`E2E_PASS`） |
| Android core-ptpip | `gradlew :core-ptpip:testDebugUnitTest` | 22/22 通过（9 帧编解码 + 13 集成：配对/重连/事件/未就绪/中断/3 相机/断线隔离/重复事件/未知事件/设备信息） |
| Android core-storage | `gradlew :core-storage:testDebugUnitTest` | 9/9 通过（去重键、命名、冲突、续传、拒绝覆盖） |
| Android core-transfer | `gradlew :core-transfer:testDebugUnitTest` | 9/9 通过（3 相机同时新照片、重复事件、未就绪重试/失败、下载中断续传、断网恢复补拉、重启恢复、文件名冲突、单相机离线隔离） |
| APK 构建 | `gradlew :app:assembleDebug` | 成功：`android/dist/NikonMultiPull-debug.apk` |
| Windows 打包 | `cd desktop; npm run dist` | 成功：`desktop/release/NikonMultiPull Setup 0.1.0.exe`、`NikonMultiPull 0.1.0.exe` |

详细测试报告：[docs/TESTING.md](docs/TESTING.md)。性能验收（3 台各 1 张 10MB < 60s、5 台在线 10 分钟无崩溃）**未在真实局域网/真机上执行**；本机回环 Fake 环境下 3 台各 96KB 并发下载 < 2s（见测试报告），不能代表 Wi-Fi 实测。

## 已知限制

- 真机未验证：PIN 配对握手字段、`GetEvent` 在具体机型上的超时行为、mDNS `_ptp._tcp` 实际 TXT 字段名（当前读 `serial`/`model` 的常见写法）均需真机确认。
- 真实尼康机型对 PTP/IP 的实现差异（部分老机型只支持相机热点/仅 USB）需逐一验证；不支持 PTP/IP 的机型会表现为连接被拒或握手失败（日志中会有 `InitFail 0x...`）。
- 下载续传依赖“相机 GetObject 总是从对象开头返回”，PTP 标准无 Range；续传时丢弃前缀会多耗一些流量。
- 未做多网卡/多网段路由、IPv6 扫描、相机热点直连、FTP、远程控制/实时取景/视频直播/云同步（PROMPT 非目标）。
- `android/app` 的 `MediaStoreStorage` 冲突解析依赖 MediaStore 查询，仅在 Android 10+ 生效；8/9 走 App 外部目录。
- 未在 Android 模拟器/真机上跑 UI 冒烟（本机有模拟器二进制但无系统镜像运行），APK 已构建、JVM 层测试全部通过。

## 参考与致谢

按 PROMPT 要求列出参考过的开源项目（仅参考协议/架构思路，未复制不兼容许可证代码）：

- [ccAzy/nikon-tether-android-plus](https://github.com/ccAzy/nikon-tether-android-plus)
- [Chocosawse/OhMy](https://github.com/Chocosawse/OhMy)
- [nugamus/open-tether](https://github.com/nugamus/open-tether)

协议依据：CIPA PTP-IP 1.0 规范、PTP 1.1 规范（公开部分）。

## 文档

- [docs/PLAN.md](docs/PLAN.md) — 实现计划、技术假设、风险清单
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — 架构图、并发模型、协议适配层、数据模型
- [docs/TESTING.md](docs/TESTING.md) — 测试报告、复现命令、真机验证矩阵（含未验证项）、性能记录
