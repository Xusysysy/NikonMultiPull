# NikonMultiPull — 实现计划（M0）

本文件对应 PROMPT.md“工作方式 1~2”：先给出计划、技术假设与风险，再开始编码。每个里程碑独立编译、测试通过后提交 git。

## 1. 交付物分层

| 层 | 目录 | 说明 |
|---|---|---|
| 协议验证 spike（Electron 端） | `desktop/` | 纯 Node（无 Electron 依赖）的 `ptpip` 协议库 + Fake 多相机 PTP/IP 服务器 + 探针 CLI；`npm test` 即可验证编解码、配对、GetEvent、ObjectAdded、GetObject、断点续传 |
| Electron 最小应用 | `desktop/` | 原生 HTML/JS + preload，完整界面（相机列表、扫描/手动 IP、PIN 配对、自动拉取、传输记录、设置、日志），electron-builder 打包 Windows |
| Android 多模块工程 | `android/` | `core-ptpip` `core-discovery` `core-storage` `core-data` `core-transfer` `feature-cameras` `feature-settings` `app` |
| Fake 测试服务器（Kotlin） | `android/core-ptpip`（testFixtures/主源集） | 模拟 ≥3 台相机：ObjectAdded 延迟、对象未就绪、下载中断、断线重连 |
| 文档 | `docs/`、`README.md` | 架构说明/图、测试报告、真实设备验证矩阵、已知限制 |

## 2. 里程碑

- **M0**：仓库骨架 + 计划/架构/风险（本文件）。
- **M1 Electron spike**：`ptpip` 库（帧编解码、会话状态机、配对、事件、对象读写）+ Fake 多相机服务器 + 探针 CLI + Node 测试；先在电脑上验证原理。
- **M2 Electron 应用**：主进程服务（多相机 Actor、4 并发 Semaphore、轮询 + 30s 对账、`.part` 续传 + 去重 + 命名）+ 原生 UI + 打包。
- **M3 Android core-ptpip**：帧编解码、命令/事件通道、会话状态机、协议适配层（未知 opcode 只记十六进制日志）、单测。
- **M4 Android core-data / core-discovery / core-storage**：Room/DataStore、NsdManager mDNS（`_ptp._tcp`）+ 手动 IP、MediaStore 写入/去重/续传。
- **M5 Android transfer + UI + 前台服务**：每相机一个协程 Actor，全局 Semaphore，Compose 三页 + 通知。
- **M6 Android 测试服务器 + 集成测试 + APK 构建**。
- **M7 文档与验收**：README、架构图、测试报告、已知限制、真机验证记录（未验证项明确标注）。

## 3. 技术假设（需真机确认的以真机为准）

1. PTP/IP 端口 TCP 15740；帧格式遵循 CIPA PTP-IP 1.0 公开规范：
   - InitCommand (0x00000001)、InitEvent (0x00000002)、InitFail (0x00000003)、ProbeReq/ProbeResp、CmdRequest (0x00000006)、CmdResponse (0x00000007)、Event (0x00000008)、StartData (0x00000009)、Data (0x0000000A)、Cancel (0x0000000B)、EndData (0x0000000C)。
   - 命令/事件/数据通道均为 8 字节大端头（长度 + 4 字节类型）。
2. 配对采用 8 字节 GUID（首选项数据包）与 4 字节 Nimble/“friendly name” PIN 的摘要：`CmdRequest 0x920008`（配对）在 InitCommand 后发送，`CmdResponse` 返回配对结果；失败返回 0x200F 后 InitCommand 阶段返回 GUID 要求确认（InitFail → InitCommand 带 GUID）。具体到达顺序以日志为准，适配层允许两种顺序。
3. 标准 PTP 操作码：OpenSession 0x1002、CloseSession 0x1003、GetObjectHandles 0x1007、GetObjectInfo 0x1008、GetObject 0x1009、GetThumb 0x100A、GetDeviceInfo 0x1001、GetStorageIDs 0x1004、GetEvent 0x90C7（尼康 GetEvent 扩展）、SetRemoteMode 0x9201 等。
4. 事件码：ObjectAdded 0x4002、DevicePropChanged 0xC189、StoreAdded 0x400D、ObjectRemoved 0x4006；未知事件仅记录日志。
5. 相机在 STA 模式下由 mDNS `_ptp._tcp` 广播（NSD 服务解析 TXT 记录可得序列号/型号则存），无广播时手动 IP 兜底。
6. 对象未就绪：GetObjectInfo 返回 0x2019（InvalidObjectHandle）或 0x5001/对象信息大小为 0 时退避重试，最多 N 次（默认 5 次）。
7. 下载：OpenSession 后 GetObject 以 1MB 分块拉取（StartData/Data/EndData），写 `.part`，完成后原子重命名 + 写库去重键 `cameraUniqueId|handle|filename|size`。
8. 相机可能对同一 socket 同时下发事件与命令响应：事件通道单独 TCP 连接，轮询 GetEvent（默认 500ms）。
9. Android 端前台服务类型：`dataSync`（Android 14+ 声明 `FOREGROUND_SERVICE_DATA_SYNC` + `NOTIFICATION` 权限）。
10. 所有设备相关参数（IP、GUID、PIN）不硬编码；GUID 首次配对后持久化到 DataStore，之后直接带 GUID 初始化。

## 4. 风险清单

| # | 风险 | 影响 | 缓解 |
|---|---|---|---|
| R1 | 各尼康机型 PTP/IP 握手细节差异（InitCommand 顺序、GUID/PIN 协商） | 无法配对 | 协议适配层 + 十六进制日志；InitFail 后按 GUID 重试；Fake 服务器覆盖两种顺序；真机日志迭代 |
| R2 | GetEvent 轮询耗时与超时 | 事件漏收 | 可配置轮询间隔（500ms），独立接收协程；30s 对账兜底 |
| R3 | 相机只允许单会话/单连接 | 多相机冲突 | 每相机独立 socket 对；同一相机命令串行化 |
| R4 | 大文件下载中断 | 文件损坏/重复 | `.part` + 续传（Range 偏移/重新定位到偏移）+ 大小校验 + 去重键 |
| R5 | 文件名冲突 | 覆盖 | `<originalName>_<cameraId>.<ext>`，冲突追加 `_1`、`_2` |
| R6 | MediaStore 在 Android 11+ 的写入与路径 | 找不到文件 | App 专用外部目录 + MediaStore 导出；`RELATIVE_PATH` 与 `Pictures/NikonMultiPull/...` 一致 |
| R7 | 前台服务被系统杀死 | 断连 | START_STICKY + 通知保活 + 息屏时 WakeLock 可选 |
| R8 | 本机无真实尼康相机 | 真机矩阵空白 | 全部用 Fake 服务器验证；真机测试矩阵中均标“未验证”，给出测试步骤与日志采集命令 |
| R9 | Android SDK/AGP 版本新（本机仅有 android-36 平台） | 构建失败 | 以本机 SDK 实际平台版本编译；`targetSdk 35` 约定如与 AGP 冲突则记录说明 |
| R10 | 断网后 GUID 重放被相机拒绝 | 无法自动重连 | 重新 InitCommand 带持久化 GUID；失败降级为重新配对并提示用户 |
| R11 | 多相机并发下载带宽饱和 | 超时 | 全局并发默认 4 可配置；超时与重试分类明确 |

## 5. 验收判定方式（无真机条件下）

- 单元测试：帧编解码、事件解析、去重键、文件名、续传、命名冲突。
- 集成测试：Fake 服务器 3~5 台相机 + 客户端的“多相机同时在线 / 同时新照片 / 重复事件 / 断网恢复 / 应用重启恢复 / 文件名冲突 / 下载中断续传”。
- 性能：本机 3 台各 1 张 10MB 写入校验，报告实测秒数（仅本机回环，不代表真实 Wi-Fi）。
- 真实设备：未验证，README 留矩阵与步骤。
