# 架构说明

## 1. 总览

```
┌──────────────────────── Android App（app 模块） ─────────────────────────┐
│  MainActivity (Compose)                                                  │
│    ├─ CameraListScreen    ← coordinator.statuses / discovery.found       │
│    ├─ TransferRecordsScreen ← transferRepo.recordsFlow (Room)            │
│    └─ SettingsScreen      ← settingsRepo.settings (DataStore) + logs     │
│  PullService（前台服务 dataSync）                                          │
│    └─ 通知：在线相机数 / 正在下载数                                        │
│  NmpApp（依赖容器）                                                        │
│    ├─ SettingsRepository (DataStore)                                     │
│    ├─ CameraProfileStore (DataStore，GUID 持久化)                         │
│    ├─ RoomTransferRepository (Room)                                      │
│    ├─ MediaStoreStorage (TransferStorage 实现)                            │
│    └─ CameraCoordinator                                                  │
│          ├─ CameraActor(cam1)  ── PtpIpSession ── TCP 15740 ── 相机1      │
│          ├─ CameraActor(cam2)  ── PtpIpSession ── TCP 15740 ── 相机2      │
│          └─ CameraActor(camN)  ── PtpIpSession ── TCP 15740 ── 相机N      │
└──────────────────────────────────────────────────────────────────────────┘
```

## 2. 并发模型

- **每台相机一个 Actor**：`CameraActor` 持有自己的 `PtpIpSession`（命令通道 socket + 事件通道 socket）。
  - 命令串行：`PtpIpSession.operation()` 用 `Mutex` 串行化（每相机内部一次只发一条命令，等待响应）。
  - 事件轮询循环 `startPolling()` 与下载队列 `drainDownloads()` 分离（两个协程）。
  - 对账循环 `startReconcile()` 独立协程，默认 30s。
- **全局并发限制**：`CameraCoordinator` 持有 `Semaphore(downloadConcurrency)`（默认 4，设置页可改，变更时重建 Semaphore）。
- **互不影响**：Actor 之间不共享状态；一台相机的 socket 断开只触发它自己的重连退避（1s→2s→4s→…≤10s），其余相机继续工作。
- **状态机（Session）**：`DISCONNECTED → CONNECTING → INIT → (PAIRING) → OPENING_SESSION → READY`；读循环异常或 socket 关闭 → `DISCONNECTED` → Actor 观察到后重连。
- **下载状态机（记录）**：`QUEUED → DOWNLOADING → DONE | PAUSED | FAILED`；`PAUSED` 表示中断可续传，对账/重试会重新入队；`FAILED` 需要手动重试（或重新对账）。

## 3. 协议适配层

- 帧编解码集中在 `core-ptpip/Frames.kt`（桌面端 `desktop/src/ptpip/frames.js` 同构实现）。
- `PtpIpSession` 只依赖公开操作码（`Ptp` 常量表）；尼康扩展仅 `GetEvent 0x90C7` 与 `ObjectAddedEx 0xC001`。
- **未知帧/未知事件降级**：`命令通道未知帧 0x... hex=...`、`事件通道未知帧 0x...`、`未知事件 0x... params=...` 只记日志，不猜测字段、不中断会话。
- **握手/配对**：`Session.handshake()` 与 `FakePtpCamera` 共享约定 `friendlyName = "pin:<PIN>"`；`InitFail(0x2005)` 表示需要配对，`InitFail(0x200F)` 表示 PIN 错误。真实机型若使用不同协商（例如 GUID 协商首选项），只需替换 `handshake()` 与 `finishHandshake()` 中的字段布局，其余状态机、Actor、存储、UI 不受影响。
- **GetEvent 语义**：命令通道发 `0x90C7`，事件本身走事件通道（`PtpIp.Event` 帧）。`FakePtpCamera` 与此一致；真机上若事件被相机放在命令通道上（部分固件行为），`commandReadLoop` 的 `PtpIp.Event` 分支可兜底转发到 `_events`（当前只在事件通道读循环处理，验证时留意日志）。

## 4. 数据模型

- `CameraProfile`（DataStore JSON）：`id, displayName, host, port, serial, model, guidHex, paired, lastOnlineAt, autoPull`
- `TransferRecord`（Room `transfer_records`）：`dedupeKey(PK), cameraId, cameraName, objectHandle, originalFilename, size, bytes, status, tempPath, finalPath, sha256, attempts, error, createdAt, updatedAt`
- `AppSettings`（DataStore）：`pollIntervalMs=500, reconcileIntervalMs=30000, downloadConcurrency=4, saveDir, logLevel, cameraPort=15740, objectNotReadyRetries=6, objectNotReadyBackoffMs=400, transferTimeoutMs=120000, autoPullDefault=true`
- 去重键：`cameraId|objectHandle|filename|size`
- 命名：`Pictures/NikonMultiPull/<相机名>_<序列号>/<yyyy-MM-dd>/<原文件名去扩展>_<cameraId>.<ext>`，重名 `_1`、`_2`…

## 5. 存储

- **Android**：`MediaStoreSink` 先把数据写 App 缓存 `cacheDir/nmp-part/*.part`（跨重启可续传），完成后：
  - Android 10+：`ContentResolver.insert`（`RELATIVE_PATH = Pictures/NikonMultiPull/...`，`IS_PENDING=1`）→ 拷贝 → `IS_PENDING=0`；
  - Android 8/9：写 `getExternalFilesDir(Pictures)/...`。
  - 冲突解析：插入前查询 MediaStore 是否已有同名 + 残留 `.part` 检查，重名追加 `_1`、`_2`。
- **桌面/测试**：`DirectorySink`（`<final>.part` → `renameTo` 原子重命名；目标已存在直接抛 `StorageFailedException`，拒绝覆盖）。
- **续传**：`ResumableDownloader.begin(size)` 读取 `.part` 长度；`onChunk` 丢弃前缀并追加；`finish()` 校验累计大小；不符抛 `DownloadInterruptedException`（`.part` 保留）；`commitFinal()` 提交。

## 6. 发现

- `CameraDiscovery`：`NsdManager.discoverServices("_ptp._tcp.", PROTOCOL_DNS_SD)`；`resolveService` 后取 `host/port` 与 TXT（`serial`/`model`）。
- 兜底：UI「手动添加 IP」→ `CameraProfile(id="manual-<host>:<port>")`；`CameraDiscovery.tcpProbe()` 可用于探活。
- 桌面端：`dgram` 自实现 mDNS 查询（`_ptp._tcp.local` PTR→SRV→A→TXT）+ 本机网段 15740 TCP 探活（前 64 个地址）。

## 7. 重连与补拉

1. socket 关闭 → 读循环把状态置 `DISCONNECTED` → Actor 的 state 收集协程置 `OFFLINE` 并 `scheduleConnect(1500ms)`。
2. 重连用持久化 GUID，无需 PIN；若相机拒绝 GUID（`INIT_REJECTED`）→ `PAIRING_REQUIRED`（UI 提示重新配对）。
3. 连接成功立即 `reconcileOnce()`：`GetObjectHandles` → 未见过/未完成的句柄入队 → 已 DONE 的按去重键跳过 → `PAUSED` 记录按原 `finalPath` 续传。
4. App 重启：`NmpApp.onCreate` 读 `CameraProfileStore.all()` → `coordinator.restore(profiles)` → 已配对 Actor 自动连接；Room 中记录保留，DONE 的不会重下。

## 8. 前台服务

- `PullService`：`onCreate` 立即 `startForeground(NOTIFICATION_ID, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)`；收集 `coordinator.statuses` 更新通知文本「在线相机 N 台 · 正在下载 M 个」；`START_STICKY`。
- 权限：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`（Android 13+ 运行时申请）、`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_MULTICAST_STATE`（mDNS 组播）。
- 存储权限：Android 10+ 写 MediaStore 不需要存储权限；Android 8/9 写 App 专用外部目录也不需要。

## 9. 桌面端（原理验证）

`desktop/src/main/manager.js` 的 `CameraManager` + `CameraActor` 与 Android 的 `CameraCoordinator` + `CameraActor` 同构（同样的状态、去重、命名、续传、重连退避），额外提供 `FakeCamera` 仿真 3 台相机、PIN 对话框、传输记录重试、日志导出。`desktop/src/ptpip/*.js` 与 `android/core-ptpip/*.kt` 是同一协议的两份实现，测试用例一一对应。
