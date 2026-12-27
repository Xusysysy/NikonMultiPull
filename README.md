# NikonMultiPull

> **多台尼康相机，一台手机，免 PIN 直连，18 MB RAW 约 2 秒回传。**
> 同一局域网内通过 PTP/IP（TCP 15740）同时连接多台尼康相机，拍完即自动回传 —— 不用 USB，不用读卡器，不用装尼康官方软件。

[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)](#-快速开始)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose%20%2B%20Coroutines-7F52FF?logo=kotlin&logoColor=white)](#-技术栈)
[![Desktop](https://img.shields.io/badge/Desktop-Windows%20(Electron)-47848F?logo=electron&logoColor=white)](#-快速开始)
[![Protocol](https://img.shields.io/badge/PTP%2FIP-Z6III%20实测%20小端-FF6F00)](#-实测数据尼康-z6iii)
[![License](https://img.shields.io/badge/License-NonCommercial%20%C2%B7%20Derivatives%20OK-blueviolet)](LICENSE)

---

## ✨ 为什么是 NikonMultiPull

| 亮点 | 说明 |
|---|---|
| 🔗 **多机并发** | 每台相机一个独立会话 / 队列 / 重连循环，同时在线、同时回传、互不阻塞；一台掉线或关机不影响其它相机 |
| 🔓 **免 PIN 配对** | 真机协议是 `0x952B → 0x935A(0x2001)`：相机屏幕显示 PIN 仅用于人工核对，**PIN 不经网络传输**；配对一次后 GUID 持久化，以后开机自动重连 |
| ⚡ **极速回传** | 直读相机「自动发送」队列：`0x9010` 取队首 → `0x101B` 1 MiB 分块直读；实测 18 MB NEF 约 **2.1~2.5 秒/张（≈8 MB/s）**，25 张连拍 RAW 一口气拉完 |
| 📥 **永不漏拍** | 连接就绪后一直挂起 `0x9010 NEXT_TRANSFER`（与官方 WTU 同模型）：相机有队列项就取，不依赖事件，正在上传/事件丢失/重连期间入队的照片都能拿到 |
| 🧩 **断点续传** | 写入 `.part` 完成后原子提交；断线 / 超时 / 相机休眠后自动重连，相机重新入队，按已有字节数续传 |
| 🔁 **掉线自愈** | TCP keepalive + 无限退避重连；相机掉电、重启、退出界面后重新进入「连接到计算机」即自动恢复 |
| 🗑️ **丢弃队列** | 相机队列堆积时一键丢弃：照片被读出但不保存，让相机完成并清空队列，随后恢复正常下载 |
| 🧭 **分步引导** | 手机端点「＋」一步步指导开启尼康「连接到计算机」→ 自动扫描在线设备 → 选择连接 → 相机按确定 → 已连接 |
| 🖥️ **双端交付** | Android 原生 App（Compose + Room + DataStore + MediaStore）＋ Windows 桌面端（Electron）＋ Python 验证脚本（`tools/nikon_pull.py`） |

---

## 📱 界面

- **底部导航**：`设备` · `＋ 添加设备` · `设置`
- **设备页（表格）**：`设备 | 状态 | 下载 | 操作`
  - 状态：`已连接 / 连接中… / 配对中… / 离线·重连中 / 未配对`
  - 下载：正在回传时显示 `下载中` + 实时速度（如 `8.4 MB/s`）
  - 操作：`丢弃队列`（仅在线可用）、`移除`（二次确认）
- **添加设备引导**：
  1. 指导开启相机 `MENU → 网络菜单 → 连接到计算机（连接至 PC）`，并连到与手机相同的 Wi-Fi；
  2. 相机屏幕显示相机名 / 等待连接界面后点「开始搜索」；
  3. 自动扫描本机 /24 网段 15740 端口，列出在线设备（**已连接的灰色不可选**）；
  4. 选择后自动配对连接，相机屏幕出现「配对完成」时在相机上按【确定】；
  5. 连接成功自动返回设备页。
- **保存位置**：`Pictures/NikonMultiPull/<相机名>_<序列号>/<yyyy-MM-dd>/<原文件名>_<相机ID>.<ext>`（设置里可开「多机照片传到同一个文件夹」平铺保存）
- **桌面端（Windows / Electron）与手机端同款布局**：顶栏 `设备` · `＋ 添加设备` · `设置`；同样的设备表格（设备 | 状态 | 下载[下载中+实时速度] | 操作[丢弃队列/移除(二次确认)]）、添加设备分步引导（指导开启「连接到计算机」→ 自动扫描 → 选择在线设备，已连接灰显 → 配对 → 相机按确定 → 已连接）、设置（保存目录 + 多机同文件夹开关 + 日志）。**无仿真入口**，只连接真实相机。

---

## 🚀 快速开始

### 1. 下载安装包（Release）

| 平台 | 文件 | 说明 |
|---|---|---|
| Android | `NikonMultiPull-debug.apk` | 直接安装（Android 8.0+） |
| Windows | `NikonMultiPull Setup 0.1.0.exe` | 安装版 |
| Windows | `NikonMultiPull 0.1.0.exe` | 便携版（免安装） |

- GitHub Releases：<https://github.com/Xusysysy/NikonMultiPull/releases>
- Gitee Releases：<https://gitee.com/lin-xiaochuan/nikon-multi-pull/releases>

### 2. 相机设置（尼康 Z6III 实测，其它 Z 系列同菜单）

1. 相机连到与手机/电脑**相同的 Wi-Fi 路由器**（STA 模式）；
2. `MENU → 网络菜单 → 连接到计算机（连接至 PC）` → 连接到网络；
3. 建议开启 `选项 → 自动发送`：之后用**相机快门**拍照即自动入队回传；
4. 首次连接时保持相机停在显示相机名 / 等待连接界面（此时 15740 端口开放）。

### 3. 手机端

安装 APK → 打开 → 点底栏 **＋** → 按引导操作 → 选择搜索到的相机 → 相机屏幕出现「配对完成」按【确定】 → 回到设备页看到「已连接」→ 相机快门拍照，自动出现在相册 `Pictures/NikonMultiPull/...`。

### 4. 桌面端 / 命令行

```powershell
# 桌面端：直接打开 release 里的安装包或便携版；也可从源码运行
cd desktop
npm install
npm start      # 打开后点顶栏「＋ 添加设备」，按引导操作（与手机端一致）

# Python 单文件验证脚本（仅标准库，自动扫描/连接/下载到「下载」文件夹）
python tools/nikon_pull.py                 # 自动扫描 + 连接 + 一直等待拍照回传
python tools/nikon_pull.py --pair          # 相机停在配对界面时使用
python tools/nikon_pull.py --host 10.234.123.133 --watch 300
```

---

## 📊 实测数据（尼康 Z6III）

测试设备：Nikon Z6III（相机名 `Z6_3_8026851`），相机 Wi-Fi 与手机/电脑同一局域网（`10.234.123.x`），「连接到计算机」+「自动发送」开启。

| 项目 | 实测结果 |
|---|---|
| 配对 | `0x952B → 0x935A(0x2001)` → 相机屏幕「配对完成」；GUID 掉电保留 |
| 重连 | 持久化 GUID 直接握手成功（~100–200 ms）；掉电重启后仍免配对 |
| 单张 RAW 回传 | `DSC_0580.NEF` **18,852,864 B / 2.2 s ≈ 8.6 MB/s** |
| 连续回传 | 25 张 NEF（DSC_0580–0604，约 460 MB）连续拉取无残留 `.part` |
| 断点续传 | 下载中途断开 → 自动重连 → 从 `.part`（17 MiB）续传完成 18,719,744 B |
| 手机端 | 配对 → 已连接 → 自动拉取 26 张 NEF 至 MediaStore，零崩溃 |
| 多机 | 3 台测试用 Fake 相机同时在线并发下载；一台关机不影响其它，重新上线自动重连（自动化测试） |

> 协议细节（小端帧格式、`0x9010` 记录结构、`0x101B` 分块、`ObjectAdded` 与队列 handle 不同、重连不重发 `ObjectAdded`、`0x9010` 挂起注意事项）见 [docs/TESTING.md](docs/TESTING.md) 第 8–11 节。

---

## 🧠 协议要点（实测得出，非 CIPA 标准）

| 环节 | 做法 |
|---|---|
| 帧格式 | **小端** PTP/IP：`u32le len + u32le type + payload`；opcode `u16le`、transactionId `u32le` |
| 连接 | `InitCommandRequest(GUID)` → `InitCommandAck` → 事件通道 `InitEventRequest` → `OpenSession(1)` |
| 保活 | 事件通道应答相机 `ProbeRequest(13)` → `ProbeResponse(14)`；每 8 s 发 ProbeRequest；TCP keepalive（空闲 4 s） |
| 配对 | `0x952B`（相机显示 PIN）→ `0x935A(0x2001)`（记住 GUID）→ `CloseSession` |
| 下载 | `0x9010(0x2001) NEXT_TRANSFER`（常驻挂起，有文件才回复）→ `0x1008 GetObjectInfo` → `0x101B GetPartialObject(handle, offset, size)` 1 MiB 分块 |
| 为什么不能浏览卡片 | 「连接到计算机」模式下 `GetObjectInfo/GetObject` 对非队列对象返回 `0x200F AccessDenied`；只有「自动发送」队列里的照片可读（与官方 WTU 一致） |
| 远程触发 | 相机远程拍（0x9207）不进自动发送队列，需用相机快门 |

---

## 🏗️ 项目结构

```
NikonMultiPull/
├── android/                    Android App（Kotlin / Compose，多模块）
│   ├── core-ptpip              小端 PTP/IP 帧编解码、会话状态机、Fake 相机（JVM 测试用）
│   ├── core-storage            命名/去重、.part 续传、MediaStore 写入
│   ├── core-data               DataStore（设置/设备）、Room（传输记录）
│   ├── core-discovery          mDNS + TCP /24 端口扫描（15740）
│   ├── core-transfer           CameraActor（每相机一个协程：连接/0x9010/下载/重连/丢弃队列）、CameraCoordinator
│   ├── feature-cameras         Compose：设备表格页、添加设备引导
│   ├── feature-settings        Compose：设置页
│   ├── app                     MainActivity、PullService 前台服务、MediaStoreStorage
│   └── dist/NikonMultiPull-debug.apk
├── desktop/                    Windows 桌面端（Electron，与手机端同款 UI 与逻辑：设备表格 / 添加设备引导 / 丢弃队列 / 设置；无仿真入口）
├── tools/nikon_pull.py         单文件 Python 验证脚本（标准库）
├── docs/                       架构说明 / 测试报告 / 计划
└── README.md
```

**技术栈**：Kotlin 2.3 · Jetpack Compose (Material3) · Coroutines/Flow · Room · DataStore · 原始 Socket PTP/IP；Electron + Node.js；Python 3 标准库。

---

## ✅ 测试

| 套件 | 数量 | 覆盖 |
|---|---|---|
| Android `core-ptpip` | 24 | 帧编解码、握手、配对、0x9010/0x101B、断线重连、续传、多相机并发、重复事件 |
| Android `core-storage` | 9 | 命名/去重/冲突、`.part` 续传、MediaStore 逻辑 |
| Android `core-transfer` | 5 | 配对自动下载、3 相机并发、掉线/重启重连、下载中断续传、丢弃队列 |
| 桌面端 Node | 35 | 帧/解析/命名/续传 + Fake 会话集成 + CameraManager 多机/中断/去重/冲突/单文件夹/丢弃队列 |
| Electron E2E | 1 | 测试进程内 Fake 相机：添加设备引导（扫描→选择）→ 配对连接 → 自动回传 → 单文件夹 → 丢弃队列 → 移除二次确认 |

```powershell
# Android
cd android; .\gradlew.bat :core-ptpip:testDebugUnitTest :core-storage:testDebugUnitTest :core-transfer:testDebugUnitTest :app:assembleDebug

# 桌面端
cd desktop; npm test; node test/e2e-electron.js; npm run dist
```

---

## ⚠️ 已知限制

- 仅实测 **Nikon Z6III**；协议与 open-tether 对 Z6 的记录一致，其它尼康机型请以实测为准；
- Android需要选择不限制后台进程并放宽省电策略，否则后台下载会中断；
- 相机必须停在「连接到计算机」界面，退出/休眠后 15740 关闭（重新进入即自动重连）；
- 相机同一时间只接受一个客户端（不要同时开两个 App/脚本连接同一台相机）；
- 只有相机快门拍摄且开启「自动发送」的照片会入队；远程触发（0x9207）不进队列；
- Android 12 及以下无法缩短 TCP keepalive 空闲时间（系统默认 2 小时），相机掉电时可能需要重启 App 触发重连；Android 13+ 为 4 s；
- 桌面端安装包未签名（Windows SmartScreen 可能提示）。

---

## 📄 License

**非商业许可（可二次开发）** — 详见 [LICENSE](LICENSE)：

- ✅ 个人 / 学习 / 研究等**非商业用途**自由使用、复制、修改、**二次开发**与再分发
- ✅ 二次开发须保留本许可全文、原作者署名与项目名，注明修改，且衍生作品同样遵循非商业许可
- ❌ **禁止任何商业用途**（出售、租赁、收费分发、集成进商业产品/服务等），商业授权请联系作者
- ⚠️ 软件按「现状」提供，不提供担保；本项目为独立非官方实现，与尼康公司无关

© 2026 linxc
