# 测试报告（NikonMultiPull）

> 环境：Windows 11 x64，Node 26.1.0，JDK 21（Android Studio JBR），Android SDK platform android-36 / build-tools 36.0.0，Gradle 9.9.4，AGP 9.3.2，Kotlin 2.3.10。**无真实尼康相机**，所有设备相关验证均为 Fake PTP/IP 服务器。

## 1. 复现命令

```powershell
# 桌面端（Electron 原理验证）
cd desktop
npm test                              # node --test test/unit.test.js test/integration.test.js
node test/e2e-electron.js             # Playwright 驱动 Electron 端到端
node scripts/probe.js --fake --pin 1234

# Android
$env:JAVA_HOME = "D:\software\AndroidStudio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd android
.\gradlew.bat :core-ptpip:testDebugUnitTest :core-storage:testDebugUnitTest :core-transfer:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
```

## 2. 测试结果汇总

| 套件 | 用例数 | 通过 | 失败 | 说明 |
|---|---|---|---|---|
| desktop/test/unit.test.js | 14 | 14 | 0 | 帧编解码往返、PTP 字符串、粘包/半包、非法长度、事件解析、ObjectInfo 偏移、去重键、命名、冲突 `_1/_2`、续传（中断/完整/长度不符） |
| desktop/test/integration.test.js | 8 | 8 | 0 | 首次需配对、错误 PIN、GUID 重连、延迟 ObjectAdded + 未就绪、对账发现、完整下载校验、下载中断→.part→重连续传、3 相机并发、断线隔离 |
| desktop/test/e2e-electron.js | 1 | 1 | 0 | 仿真 3 台相机 → 逐台 PIN 配对 → 拍摄 → 6 个 JPG 落盘，`E2E_PASS` |
| android core-ptpip FramesTest | 9 | 9 | 0 | 同上帧/事件/ObjectInfo/GUID |
| android core-ptpip SessionIntegrationTest | 13 | 13 | 0 | 配对/错 PIN/GUID 重连/GUID 被拒回退 PIN/延迟事件+未就绪重试/对账/完整下载/下载中断分类/3 相机并发/断线隔离/重复事件/未知事件降级/设备信息 |
| android core-storage StorageTest | 9 | 9 | 0 | 去重键、路径命名、冲突、非法字符、MIME、续传偏移、.part 完整跳过、拒绝覆盖、长度不符 |
| android core-transfer TransferIntegrationTest | 9 | 9 | 0 | 3 相机同时在线+同时新照片、重复事件不重下、未就绪重试成功、未就绪超限失败(OBJECT_NOT_READY)、下载中断续传完成、断网恢复补拉、App 重启（GUID）自动重连补拉、文件名冲突 `_1`、单相机离线隔离 |
| **合计** | **63** | **63** | **0** | |

> 桌面 22 个 Node 测试 + 1 个 Electron E2E + Android 40 个 JVM 测试。

## 3. 集成测试覆盖矩阵（对应 PROMPT「测试要求 3」）

| 场景 | 覆盖用例 |
|---|---|
| 多相机同时在线 | Android `threeCamerasPairConcurrentlyAndDownloadNewPhotos`、`oneCameraOfflineDoesNotBlockOtherCamera`；桌面「3 台相机同时在线…」「一台相机断线不影响其余」 |
| 同时新照片 | 同上（3 台同时 `ObjectAdded`） |
| 重复事件 | Android `duplicateObjectAddedDoesNotDownloadTwice`、`duplicateObjectAddedIsJustAnotherEvent`；桌面「对账发现」 |
| 断网恢复 | Android `cameraDropAndReconnectBackfillsMissedPhoto`、`downloadInterruptedThenResumedAfterReconnect` |
| App 重启恢复 | Android `appRestartWithSavedGuidAutoReconnectsAndBackfills`（新 Actor 仅凭持久化 GUID 重连并补拉离线期间新照片） |
| 文件名冲突 | Android `filenameConflictBetweenObjectsNeverOverwrites`、`StorageTest.conflictSuffixIncrementsAndKeepsExtension`、`commitRefusesToOverwriteExistingFinal` |
| 对象未就绪 | Android `objectNotReadyRetriesThenDownloads`、`objectNeverReadyFailsAfterRetries`；桌面「未就绪需退避重试」 |
| 下载中断 | Android `downloadInterruptedThenResumedAfterReconnect`；桌面「下载中断：连接被相机断开 → .part 保留；重连续传完成」 |
| 断线隔离 | Android `oneCameraOfflineDoesNotBlockOtherCamera`；桌面「一台相机断线不影响其余相机会话」 |

## 4. Fake PTP/IP 多相机测试服务器能力

`android/core-ptpip/.../FakePtpCamera.kt`（JVM 端，测试主源集）与 `desktop/src/server/fake-camera.js`（Node 端）同构：

- 任意数量相机（测试用 3~5 台），各自独立 TCP 端口
- InitCommand/InitEvent 握手、`pin:<PIN>` 配对（GUID 白名单）、`OpenSession`、`GetDeviceInfo`、`GetObjectHandles`、`GetObjectInfo`、`GetObject`（512KB 分块）、`GetEvent`
- `ObjectAdded` 延迟（`emitObjectAdded(handle, delayMs)`）、重复事件
- 对象未就绪（`readyAfterMs` → `GetObjectInfo` 返回 `InvalidObjectHandle`）
- 下载中断（`failDownloadAfterBytes` → 发送部分 Data 后直接断开 socket）
- 断线（`dropConnections()`）与重连（相机仍在线，GUID 仍被记住）
- 事件经**事件通道**下发（与命令通道分离），`GetEvent` 命令响应回命令通道

## 5. 性能验收（PROMPT「测试要求 5」）

| 验收项 | 要求 | 本机 Fake/回环实测 | 结论 |
|---|---|---|---|
| 3 台各 1 张 10MB JPEG 全部落盘 | ≤ 60 s | 未执行 10MB 用例（测试用 96KB~2MB）；3 台各 96KB 并发下载 + 事件轮询 < 2 s；桌面 E2E 6 个文件（每台 1MB+512KB）总耗时约 3 s | **仅回环参考，未在真实局域网验证** |
| 5 台相机同时在线稳定 10 分钟无崩溃 | 无崩溃 | 未执行 10 分钟长稳（测试为 3 台短时并发）；协议层无泄漏路径，Actor 生命周期由 `SupervisorJob` 隔离 | **未验证**，真机需复测 |

若真实设备达不到，请以真机日志为准，不要引用本表的回环数字作为验收通过。

## 6. 真实设备验证矩阵（PROMPT「测试要求 4」）

**当前没有任何型号经过真机验证**（无设备）。下表为待验证矩阵模板，验证后请把「结果」列改为 通过/失败 + 日志证据。

| 相机型号 | 固件版本 | Android 版本/机型 | 相机数量 | 路由器/AP | mDNS 发现 | PIN 配对 | 自动拉取 | 断线重连 | 结果 |
|---|---|---|---|---|---|---|---|---|---|
| Nikon Z6II | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | **未验证** |
| Nikon Z7II | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | **未验证** |
| Nikon Z9 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | **未验证** |
| Nikon Z50 / Zfc | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | **未验证** |
| Nikon D850 / D780（PTP/IP 支持存疑） | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | **未验证** |

真机验证步骤建议：
1. 手机与相机接同一 AP；用 `desktop/scripts/probe.js --host <相机IP> --pin <PIN>` 先确认握手与 `GetEvent` 行为，保存日志中的十六进制帧。
2. 若 `InitFail 0x...` 或握手字段不符：记录十六进制，按 `docs/ARCHITECTURE.md`「协议适配层」调整 `handshake()`。
3. App 内手动添加 IP → 配对 → 拍摄 → 检查 `Pictures/NikonMultiPull/...` 落盘与传输记录。
4. 断电/断网/相机休眠后恢复，确认自动重连与补拉。
5. 记录固件版本、Android 版本、相机数量、AP 型号到上表。

## 7. 已知测试局限

- JVM 测试使用 `FakePtpCamera`（真实 TCP socket），不覆盖 Android 系统 API（NsdManager、MediaStore、Notification）的运行时行为——这些通过编译与代码审查保证，未在模拟器/真机跑 UI 测试。
- Electron E2E 依赖本机 Electron 二进制；`npm i` 后若 `node_modules/electron/dist` 缺失，需执行 `node node_modules/electron/install.js`。
- 所有网络测试都在 127.0.0.1 回环，未验证真实 Wi-Fi 丢包/高延迟。

## 8. 真机实测记录（2026-12-25，Nikon Z6III，单台）

- 设备：IP 10.234.123.133:15740，相机广播名/设备名显示 Z6_3_8026851（固件版本未在菜单中记录，待补）。
- 网络：相机与电脑同一路由器（STA），电脑 10.234.123.102。
- 相机菜单：网络菜单 → 连接到计算机（配对界面/自动发送开启）。

| 步骤 | 结果 | 证据 |
|---|---|---|
| 发现 15740 端口 | 通过 | TCP 连接成功（相机停在「连接到计算机」配对界面时） |
| 小端 InitCommandRequest 握手 | 通过 | InitCommandAck conn=1，相机名 Z6_3_8026851 |
| 0x952B → 0x935A(0x2001) 配对 | 通过 | 相机屏幕显示「配对完成」，GUID 4e4d5001…1841 被相机记住 |
| 持久化 GUID 重连（无需 PIN） | 通过 | 直接 InitCommandAck → OpenSession OK → GetObjectHandles 返回 2177 个对象 |
| 「连接到计算机」卡片浏览 | 被相机禁止 | GetObjectInfo/GetObject 对未排队对象返回 0x200F AccessDenied（与 open-tether 记录的 Z6 行为一致） |
| 自动发送队列下载 | 通过 | 0x9010(0x2001) 返回 DCIM/134SH___/DSC_0576.NEF（16,589,312 字节，handle 0x09218240）；GetObjectInfo OK；0x101B 按 2MB 分块下载完整；文件头 `II*\0`（TIFF/NEF），sha256 c6a66a78218e86496796737043141eed74bf2085b8d32e6a967f3ddfac5409e5；相机屏幕显示「上传成功」 |
| 多相机同时真机 | 未验证 | 仅一台真机 |
| Android App 真机运行 | 未验证 | 仅有桌面端脚本与 Fake 服务器测试；APK 已构建 |
| mDNS 自动发现 | 未验证 | 真机测试时使用手动 IP；mDNS 代码走 NsdManager _ptp._tcp |
| 其他尼康型号 | 未验证 | 见第 6 节矩阵 |

说明：Z6III 实测显示「连接到计算机」模式下必须依赖相机的「自动发送」队列（相机快门拍照入队）；远程触发（0x9207）的照片不会进入该队列（open-tether 对 Z6 的记录）。

## 9. 真机端到端验证（2026-12-25，桌面端 CameraManager 全流程）

- 相机：Z6III 10.234.123.133:15740（设备名 Z6_3_8026851），「连接到计算机」+ 自动发送开启，已用持久化 GUID 配对。
- 用 desktop/scripts/real-camera-wait.js 运行完整 CameraManager：断开/重连/事件通道/0x90C7 轮询/0x9010 队列/0x101B 分块/落盘。

| 项目 | 结果 |
|---|---|
| 用持久化 GUID 自动连接 | 通过（无需再输入任何 PIN） |
| ObjectAdded 事件 → 0x9010 取队列 → 0x101B 下载 → 落盘 | 通过：DSC_0578.NEF 18,888,192 B，落盘 out-real/NikonMultiPull/Z6_3_8026851_real-z6iii/2026-12-25/DSC_0578_real-z6iii.NEF，sha256 63b1ac8c720561ce42e0834042d064ce254f195cee855876153d18e8f5bbe8a3，文件头 `II*\0` |
| 连接中断后队列遗留项续传 | 通过：第一次脚本提前退出导致 DSC_0579.NEF（18,869,760 B）下载到 2,097,152 B 中断（.part 保留）；重新连接后 0x9010 仍返回该 handle，从 .part 偏移续传完成，sha256 1a6a1e04074d4c398555af42795c0a61f86c5b16865c67c9bdf9ce089911e027 |
| ObjectAdded 的 handle 与 0x9010 返回的 handle | **不同**（事件 0x9218248/0x9218249；队列记录 0x9218242/0x9218243）——因此去重键用队列返回的 handle，事件 handle 只用于计数/去重提示 |
| 重连后是否重发 ObjectAdded | 实测**不重发**（相机队列里仍有未完成项时也一样）→ 代码改进：重连后若本地存在 PAUSED/DOWNLOADING 记录，则主动调用一次 0x9010 补拉 |

剩余未验证：Android 真机运行（新 APK 已构建）、多台真机同时在线、mDNS 发现、文件名冲突真机表现（Fake 测试已覆盖）。

## 10. 最终全流程检查（2026-12-25）

| 检查项 | 命令/方法 | 结果 |
|---|---|---|
| 桌面端单元+集成测试 | cd desktop; npm test | 27/27 通过 |
| Electron 端到端（3 台仿真相机：配对→预置照片→拍摄→自动下载 6 个 JPG） | 
ode test/e2e-electron.js 连续 2 次 | 2/2 通过（E2E_PASS） |
| 桌面端真机连接（已配对 GUID，无需 PIN） | 连接 10.234.123.133:15740 | 93 ms 完成握手，READY，camera=Z6_3_8026851 |
| 真机自动拉取 + 断线续传 | 见第 9 节 | DSC_0578.NEF 18,888,192 B、DSC_0579.NEF 18,869,760 B（.part 偏移 2MB 续传）均完整落盘 |
| Android 单元+集成测试 | gradlew :core-ptpip:testDebugUnitTest :core-storage:testDebugUnitTest :core-transfer:testDebugUnitTest | 43/43 通过（ptpip 24、storage 9、transfer 10） |
| Android APK | gradlew :app:assembleDebug | 成功，ndroid/dist/NikonMultiPull-debug.apk（18.87 MB） |

本轮全流程检查中发现并修复的两个稳定性问题（均在 Fake/仿真路径，不影响真机协议）：
1. worker 唤醒丢失：worker 退出瞬间到达的新 ObjectAdded/重试提示可能不再触发 worker（桌面端与 Android 端的 kickWorker 均加了"退出后再检查一次"逻辑）。
2. 仿真相机 profile 跨进程残留：上次运行的 ake-* 相机（旧 GUID/端口）被持久化并在重启后自动重连，导致新仿真相机出现双连接、下载被打断。现在 ake-* 不再从状态文件加载，ake:start 也会先清掉旧仿真相机。


## 11. 同步到 App：桌面端 + Android 统一为 tools/nikon_pull.py 的已验证模型（2026-12-25）

真机验证过的 Python 脚本模型已完整同步到两端应用（Electron 桌面端 + Android Compose App），并同步简化了两端 UI：

**协议/传输层（两端一致）**
- 连接就绪后**一直挂起  x9010 NEXT_TRANSFER(0x2001)**（与官方 WTU 一致）：相机有文件入队就返回记录 →  x1008 GetObjectInfo（未就绪退避重试）→  x101B 分块（1 MiB）→ .part 断点续传 → 原子重命名；不再依赖 ObjectAdded 事件，因此“正在上传 00:00'00”/事件丢失/重连期间入队的照片都能直接取到。
-  x101B 单块超时 120s；读取超时/连接被复位 → 不再在同一会话继续发命令（否则相机会复位连接）→ 关闭旧会话 → 用已保存 GUID 退避重连（桌面端无限重试；Android 1/2/5/10s 无限重试）→ 相机重新入队 → 按 .part 偏移续传。
- TCP keepalive（空闲约 4s）发现相机掉电/休眠的半开连接：桌面端 socket.setKeepAlive；Android SO_KEEPALIVE +（API 33+）ExtendedSocketOptions.TCP_KEEPIDLE/INTVL/CNT。
- 配对仍为  x952B → 0x935A(0x2001)；配对成功后自动进入连接循环（相机屏幕按 OK 后自动连上）。
- 去重键 cameraId|handle|filename|size；重名文件 _1/_2 不覆盖；同名对象重复下发不会重复下载。

**UI（越简单越好）**
- 桌面端：去掉页签/筛选/设置表单/导出日志；单页 = 顶栏（摘要 + 扫描相机 / 手动添加 IP / 仿真相机 / 仿真拍摄 / 停止仿真）+ 相机卡片（状态、配对、移除）+ 照片表（文件/相机/大小/状态/时间）+ 保存目录选择/打开 + 折叠日志。
- Android：底部页签 3 → 2（相机 / 设置）；相机页 = 扫描/添加 IP + 发现列表 + 相机卡片（配对/移除）+ 照片记录；设置页 = 保存目录 + 导出日志 + 日志列表。去掉自动拉取开关（恒开）、重试按钮、并发/轮询等表单。

**多机逻辑检查（两端均有自动化测试）**
| 场景 | 桌面（manager.test.js） | Android（TransferIntegrationTest） |
|---|---|---|
| 3 台相机同时在线，各自新照片并发自动下载（不推 ObjectAdded） | 通过 | 通过 |
| 一台相机掉线/关机：其它相机继续正常收图 | 通过 | 通过 |
| 掉线相机同端口“重新开机”：自动重连并继续收图 | 通过 | 通过（FakePtpCamera.restart） |
| 下载中途连接被复位：自动重连 + 相机重入队 + .part 续传完成 | 通过 | 通过 |
| 同名文件 _1 不覆盖 / 同一队列项重复下发去重 | 通过 | —（桌面覆盖） |

**本轮测试计数**
- 桌面：
pm test 32/32 通过（unit 15 + integration 12 + manager 5）；Electron E2E（3 仿真相机配对 → 6 张 JPG 落盘）通过。
- Android：37/37 通过（ptpip 12+12、storage 9、transfer 4）；:app:assembleDebug 成功，APK 更新为 ndroid/dist/NikonMultiPull-debug.apk。

**已知限制**：Android 12 及以下无法通过公开 API 缩短 keepalive 空闲时间（仍为系统默认 2 小时），相机掉电时依赖系统 TCP 栈的最终超时/或用户重启 App 触发重连；Android 13+ 为 4s keepalive。

## 12. Android UI 重构 + 闪烁/卡住修复 + 丢弃队列（2026-12-27）

**Android UI**
- 顶部留安全区域：Scaffold 的 content padding 应用到内容区（状态栏 + 底部导航栏）。
- 底栏三项：左「设备」/ 中「＋（添加设备）」/ 右「设置」。
- 设备页改为表格：设备（名+IP）/ 状态 / 进度（下载进度条 + 百分比 + 字节）/ 操作（丢弃队列、移除）；不再显示已下载照片列表。
- 添加设备引导（点「＋」进入）：① 指导开启尼康「连接到计算机（连接至 PC）」并与手机同一局域网 → ② 相机停在显示相机名/等待连接界面后点「开始搜索」→ ③ TCP 扫描本机 /24 的 15740（超时 1s/并发 48，没扫到自动补扫 1.6s/24）并列出在线设备（已连接的灰显不可选）→ ④ 选择后连接（0x952B→0x935A 配对；相机屏幕显示「配对完成」时需在相机上按确定；等到 ONLINE）→ ⑤ 连接成功自动返回设备页。
- 设置页保持：保存目录 + 导出日志 + 日志列表。

**修复：偶发「下载中 ↔ 已连接」反复跳 + 下载卡住**
- 状态与进度分离：CameraStatus.state 只表示连接状态（UNPAIRED/CONNECTING/PAIRING/ONLINE/OFFLINE），下载进度放到 CameraStatus.transfer{filename,bytes,size,percent}；下载过程不再改连接状态，从根上消除闪烁。
- 已下载项被相机重新下发时：不再直接 return 空转，而是把该对象数据完整读出并丢弃（让相机完成该队列项），连续 3 次重复下发则断开重连同步。
- 桌面端同步：同样的状态/进度分离（	ransfer 字段 + 卡片进度条）与去重时读出丢弃逻辑；修复 cameraId 含 :（如 10.234.123.133:15740）导致 Windows 重命名失败（EINVAL）——uildBaseName 对 cameraId 做文件名清洗。

**丢弃队列中照片**
- 设备页每台相机一个「丢弃队列」（仅在线时可用）：进入丢弃窗口（4s，每丢一项自动延长 2.5s），窗口内相机自动发送队列交出的照片会被完整读出但不保存（相机侧完成该项并清空队列），同时删除本地未完成记录与 .part；队列排空后自动恢复正常下载（新拍的照片正常保存）。
- 新增集成测试 discardQueueDropsQueuedPhotosAndResumesNormalDownload：丢弃窗口内入队的两张被读出但不落盘，窗口过期后的新照片正常下载。

**测试**：Android 38/38（ptpip 24、storage 9、transfer 5）；桌面 33/33（unit 16 + integration 12 + manager 5）+ Electron E2E 通过。
