# TGuard 协作白板

## TGuard 防护软件外观 + 设置访问密码（26.12.10，基于 v26.12.9）

- 需求（用户已拍板）：1) 全项目旧品牌字符串改为 TGuard；2) 桌面图标改为盾牌；3) 主界面只显示按钮和开始时间，按钮文字为「开始守护」；4) 界面表示同步的字样统一改为「守护」；5) 设置首次使用要创建密码，之后每次进入设置都要输入密码，错误则拒绝；6) 整体呈现为杀毒 / 防护软件，而非照片同步工具。
- 品牌：全仓大小写变体与遗留的旧伪装名称统一为 TGuard；应用名、通知、侧栏、帮助、README / CHANGELOG / qa 文档与 `TGUARD_SIGNING_DIR` 环境变量一并改名。包名与 applicationId 仍为 `com.local.tgphotosync`，保证覆盖安装与数据保留。
- 文案：资源字符串与 Kotlin 源码里的中文「同步」统一替换为「守护」（共 286 处）；`overview_realtime_start` 改为「开始守护」，暂停为「暂停守护」。
- 图标：`ic_launcher` / `ic_launcher_round` 改为盾牌自适应图标（盾牌 + 闪电），应用内 `ic_brand` 改为盾牌，`ic_launcher_foreground` 删除；设置里的「应用图标」经典 / 盾牌切换与 `LauncherIconStyle` 一并移除。清单保留两个指向 MainActivity 的别名，仅为兼容旧版本已启用的桌面入口（两者图形一致）。
- 主界面：`screen_home.xml` 重排为盾牌 + 防护状态 + 主按钮 + 「开始时间」。原来的来源勾选、后台提示卡片、失败提醒卡片移入 `homeHiddenPanels`（`visibility=gone`），ID 与逻辑不动，避免破坏数据绑定；`MainActivity` 新增 `renderGuardStatus` / `guardStartedAtWallClock` / `guardTimeLabel`，按开机时钟与录音开始时间换算出实际开始时间。
- 设置访问密码：新增 `SettingsPasscode`（PBKDF2-HMAC-SHA256，120000 次迭代，16 字节随机盐，只存摘要）与 `SettingsGate`（创建 / 校验 / 修改三种对话框，`dialog_passcode.xml`）。首次进入设置区创建密码，之后每次进入都校验；密码错误保持对话框并提示，连续 5 次错误关闭对话框且不进入。离开设置区、按 Home 切出应用、进程结束都会重新上锁。
- 受保护入口：右下角侧栏按钮（点击后先校验密码，通过才展开侧栏；侧栏平时 `LOCK_MODE_LOCKED_CLOSED`，边缘滑动无效）。密码按会话生效：输过一次后，本次使用期间进入设置内部、再次展开侧栏、打开历史录音等独立页面都不再询问；只有所有界面都退到后台（`TGuardApplication` 的 Activity 计数归零，600ms 去抖）或进程结束才重新上锁。回到受保护页面时由 `SettingsGate.guardOnResume` 重新校验。此外设置页及其子页（机器人令牌、高级功能、权限），以及 `CustomizeActivity`、`RealtimeSettingsActivity`、`RecordingActivity`、`BackgroundHealthActivity`、`TelegramNetworkActivity`、`LargeFileActivity` 也在入口处校验（这些页面都不导出）。
- 通知：常驻通知标题「TGuard 正在实时守护您的设备」，通知频道「设备守护」；恢复提醒改为「TGuard 守护已暂停」。
- 测试适配：仪器测试 `SyncRecoveryInstrumentation` 置 `SettingsPasscode.bypassForTests = true`（只影响离线预览包，正式包不受影响），删除 `launcher-icon` 场景与 `LauncherIconChecks`；`HomeSyncCountChecks` 不再要求统计文案可见（主界面已隐藏），`TransferAlertChecks` 改为按 visibility 校验提醒卡片。
- 状态：仅本机静态改动，未提交、未发布。构建验证与真机核对见下方待办。

## 相册前台通知文案

Codex 已验证：相册前台通知标题改为「正在数据守护中」。预览包资源核对、Debug Lint 和 Android 15 离线模拟器的历史与实时组合通知回归均通过。

## TGuard伪装外观 + 冻结实时录音（26.12.9，基于公开 v26.12.7）

- Claude 认领，分支 `review/ky-guard-freeze-recording`，基于公开仓库最新版 v26.12.7（versionCode 26120701）。仅本地构建与模拟器自测，按用户指示本轮不提交任何 GitHub 仓库。
- 需求（用户已拍板）：1) 实时守护录音功能冻结并隐藏（代码层）；2) App 显示名、通知图标、状态栏小图标一并改为「TGuard」风格，启动图标改成带闪电的盾牌；3) 软件运行时常驻通知显示「TGuard正在实时守护您的设备」。
- 冻结实现：新增 `RecordingFeature.REALTIME_ENABLED=false`，在唯一咽喉点 `RealtimeSyncSettings.recordingSources()` 返回空集合，使主页/实时设置的录音来源全部失效、实时录音服务不再介入。历史录音守护页保持原样（用户只要求冻结「实时」；如需一并隐藏历史再确认）。
- 隐藏实现：`realtime_route_sources.xml` 中「录音」分组标题与 5 个录音来源勾选框设为 gone（照片来源保留）。
- 通知实现：`SyncService` 常驻通知标题固定为「TGuard正在实时守护您的设备」、副文案「设备防护运行中」，小图标用新增的白色单色盾牌 `ic_notify_guard.xml`；移除会暴露相册/历史的标题与「先发实时照片」动作（该能力仍可在应用内 MainActivity 对话框触发，`SyncService.endHistoryPriority`）。
- 用户二次调整（已拍板）：只改通知栏，**不改**应用名与默认图标；应用名、品牌字样、默认启动图标全部还原成公开版原样（TGuard / 经典）。改为新增「设置 → 应用图标」在「经典 / 盾牌」间切换：两个 activity-alias（ClassicLauncher 默认启用 / ShieldLauncher 默认停用）指向同一 MainActivity，`LauncherIconStyle` 用 PackageManager 切换。盾牌图标资源：`ic_launcher_shield_foreground.xml` + `colors_launcher_shield.xml` + `mipmap-anydpi-v26/ic_launcher_shield(_round).xml`。
- 测试适配：原 `history-wait-notice` 用例依赖等待历史的通知标题与动作；改为验证常驻通知在合并历史期间也只显示守护文案、且结束历史优先改由 `SyncService.endHistoryPriority` 触发，下游断言不变。新增 `live_route_recording_frozen` 验证冻结默认。
- 新增用例 `launcher-icon`（以应用自身 uid 调用 setComponentEnabledSetting，核对经典↔盾牌切换后启动器入口随之变化，最后恢复经典），已登记进 qa/offline_avd.py。
- 版本：versionName 26.12.9 / versionCode 26120901（高于用户手机在用的 26120802，可原位覆盖安装）。签名证书 SHA-256 c9a32190…c06706，验签通过。
- 状态：已验证（Android 15 离线模拟器 emulator-5572，合成媒体与模拟回执）。全部 40 组场景均通过（含新增 launcher-icon）；其中 history-wait-notice 按伪装通知改写后通过，appearance 修复图标 ConstantState 着色冲突后通过，live-route-ui 排除并行占用后通过。home-sync-counts、live-route-ui 等 UI 用例在负载下偶发冷启动超时，单独重跑均通过（环境性）。本轮先仅本地构建，未推送任何 GitHub 仓库；随后的公开发布见下一条。两个安装包在本机 dist/：TGuard-26.12.9.apk（正式签名，含文件 SHA-256）、TGuard-26.12.9-调试版.apk。
- 待真机核对：红米上「设置 → 应用图标」切换经典/盾牌的实际显示与「图标短暂消失再出现」表现；常驻通知在真机的显示。
- 发布（2026-12-10）：用户指示提交并推送到公开仓库。本次提交推送 `main`（由 477939f 快进），附 tag `v26.12.9` 与发行版 `TGuard-26.12.9.apk`（3662457 字节，SHA-256 ff8531aa…e613535）＋ `SHA256SUMS.txt`。

## 相册单条媒体异常后的续发

| 负责人 | 范围 | 状态 |
|---|---|---|
| 队列 | SyncService、SyncDbHelper | 已验证。两项待核对时，同目标后续媒体照常送达。恢复后倒序选两项补发，收到的仍是原顺序。旧件确认不会覆盖新的日期记录。 |
| 传输 | TelegramSender、MotionPhotoDelivery 与对应测试 | 已验证。相册请求体确未写完时最多尝试三次。若收到 HTTP 200 但回执不匹配，只发一次。录音仍使用原策略。 |
| 回归 | 相册服务 Android 测试、qa 场景注册 | 已验证。历史补传可越过单条异常，补传时仍可从通知手动结束历史优先。双目标时只补尚未收到的目标。 |
| 选择器验收 | AdvancedToolsHandoffChecks | 首轮发现测试依赖固定目录名称。修正后在 Android 14、15 的系统文件选择器实际执行取消、选择文件和只读交接，均通过。 |
| 集成 | 主页、日志文案、构建和升级 | 已验证。主页可正常启动和暂停，旧回执仍在日志。Android 15 预览包从 26.12.6 原位更新，旧成功记录和待核对项均保留。 |

全部设备场景采用合成媒体和模拟回执，真实频道、运营商网络与厂商相机仍需真机核对。两个接收窗口中一个无发帖权限、另一个成功时，主页错误提示的保留情况另行维护。
