# TgPhotoLy 代码导航与回归清单

在[应用源码](../app/src/main/java/com/local/tgphotosync)按下表找入口。先看相关模块及[对应测试](../app/src/androidTest/java/com/local/tgphotosync)，不用从头阅读整个项目。界面布局在 [res/layout](../app/src/main/res/layout)，文案在同级的 `values` 和 `values-en`。

## 从现象定位

| 要改什么 | 先读哪处 | 离线场景 |
| --- | --- | --- |
| 启动、暂停、补传提示 | `MainActivity` 处理用户操作，`HomeSyncViews` 渲染按钮和提示，`HomeSessionCounts` 提供计数，`StarFlightScene` 控制星空动效 | `home-sync-counts`、`history-wait-notice`、`language-english` |
| 同步状态和通知 | `SyncSnapshot` 提供界面状态，`SyncNotifications` 创建通知，`SyncService` 控制发布时机和去重 | `gallery-locked`、`home-transfer-alerts`、`notice-denied` |
| 看不到新文件 | `RealtimeGalleryFeed` 监听，`GalleryScanner` 查询，`RealtimeMediaBoundary` 识别新旧，`LiveForwardRoutes` 判断目标 | `realtime-sources-all`、`live-forward-routes` |
| 已发现但等待发送 | `LiveGalleryQueue` 记录顺序和等待，`SyncService.sync` 调度，`sendLane` 处理目标与异常，`SyncContinuity` 保存恢复条件 | `dual-gallery-history`、`gallery-history-resume`、`second-route-pause` |
| 文件不完整或重复 | `StableMediaReader` 核对读取前后状态，`OriginalMediaStage` 暂存原件，`GalleryRetryOriginal` 复核重发内容 | `gallery-integrity-flow`、`photo-attachment-privacy` |
| 大文件、分卷与断点 | `SplitArchive` 负责门槛、校验、布局和进度键。相册在 `SyncService.upload` 按卷发送，录音在 `RecordingRelay.sendVolumes` 按组发送 | `split-archive`、`recording-sync` |
| 限流、网络、重试 | `TelegramSender` 处理回执，`TelegramRateGate` 限速，`TelegramConnectionRetry` 管连接等待，`SyncService.upload` 的 `onMediaRetry` 决定相册何时交还队列 | `telegram-routes`、`bounded-live-retry`、`realtime-receipt-recovery` |
| 数据库和记录 | `SyncSchema` 建表与升级，`SyncDbHelper` 持有打开锁和读写事务，`UploadLogEvents` 定义错误及阶段，`SyncLogStore` 读取列表 | `default`、`developer-upload-log`、`receipt-diagnostics` |
| 从 Telegram 取回 | `CloudLedger` 记录已确认的文件，`CloudRestore` 还原，`CloudRestoreService` 管理任务 | `cloud-restore` |

## 容易误改的边界

- 主页只展示第一方向的实时状态。仅第二方向运行时，不能用整个服务的运行标记点亮主页暂停键。计时使用系统经过时间，媒体修改时间使用实际日期时间。
- 分卷第一遍按实际读到的字节计量。相册版本摘要可含前缀，纯内容摘要不能含前缀。第二遍重读已确认的卷参与校验，不重新发送。旧卷大小、进度键和录音组引用必须兼容。
- 大文件准备不占相册发送锁。已在途的请求不打断，相册卷间、录音组间才给普通文件让行。录音组末卷与相册最后一卷的确认边界不同。
- 分割线失败与媒体发送失败分开处理。动重试规则时同时核对 `realtime-divider-rejected`。不要把未知回执直接算成功。
- 改表时同时核对新装和原库升级。历史 SQL、旧状态名和兼容字段不能只凭当前写入路径判断无用。保留成功记录、待核对记录及分卷进度。

## 提交前

1. 记录变更前对应场景的结果。复现问题时只用合成文件和模拟回执。
2. 按[离线验收说明](../qa/README.md)构建预览及配套测试包，在空白临时模拟器运行表中场景。测试会清空预览数据。跨模块改动跑完整套件。新增场景须同步登记在 `qa/offline_avd.py` 和 `qa/ci_avd.py`。
3. 跑 `python3 -B -m unittest discover -s qa` 和 `./gradlew :app:lintDebug :app:lintRelease`。记录首次失败和复测结果，区分离线模拟与真实投递。
