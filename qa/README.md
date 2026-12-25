# TgPhotoLy 离线验收

**只用空白临时模拟器。** 脚本会开启飞行模式、关闭 Wi-Fi、核对默认路由，并在每个场景前清空预览应用的数据。测试使用合成媒体和模拟回执，部分场景还会使用剪贴板和共享媒体库。不要使用真机或存有私人资料的设备。

## 本机运行

1. 准备 JDK 17、Android SDK 34、Build Tools、Platform Tools 和 Python 3.9 或更高版本。将 `ANDROID_HOME` 指向本机 SDK，确保终端能找到 `adb`。首次准备 SDK、模拟器镜像和 Gradle 依赖需要主机联网。专业版还要下载并校验 mihomo，已有对应压缩包时可用 `TGPHOTOLY_MIHOMO_GZ` 指定。单独构建简洁版无需下载该核心。
2. 在 Android Studio 的设备管理器启动一台未设锁屏密码的 Android 14 或 15 **Google APIs** 虚拟设备。专业版完整验收请用原生 ARM64 模拟器。执行 `adb devices`，把下文的 `emulator-5554` 换成实际编号。
3. 在仓库根目录选一版执行下面两条命令。第一条构建对应的调试预览包和测试包，第二条安装并运行该版全部场景。Windows 可将 `./gradlew` 换成 `.\gradlew.bat`，将 `python3` 换成 `py -3 -X utf8`。

### 专业版（Full，默认）

```sh
./gradlew :app:assembleFullDebug :app:assembleFullDebugAndroidTest
python3 -B qa/offline_avd.py --serial emulator-5554 --edition full --suite
```

### 简洁版（Lite）

```sh
./gradlew :app:assembleLiteDebug :app:assembleLiteDebugAndroidTest
python3 -B qa/offline_avd.py --serial emulator-5554 --edition lite --suite
```

两个版本共用预览包名 `com.local.tgphotosync.preview`。换版或重跑时默认会拒绝已有预览包的设备。请换空白模拟器，或在确认可以清空测试数据后给第二条命令追加 `--reuse-preview`。这种重跑无法验证覆盖升级后原有数据是否保留。

只跑部分场景时，把 `--suite` 换成一个或多个 `--case` 参数，例如 `--case language-english --case security-boundaries`。用 `python3 -B qa/offline_avd.py --help` 查看全部名称。选错版本专属场景、缺少预期的 PASS、测试进程崩溃或超时都会导致命令失败。

| 适用版本 | 场景 | 核对内容 |
|---|---|---|
| 两版共用 | 51 项 | 包括语言切换、密码锁、双方向同步、取回、水印和离线换机 |
| 仅专业版 | `clash-proxy` | 导入识别、保存失败后的临时文件清理、清除失败与重试。仅原生 ARM64 继续验证 mihomo 节点、转发和重启 |
| 仅专业版 | `tdlib-engine` | 加载 TDLib、解析 MTProxy、检查旧缓存清理失败重试及密钥迁移中断恢复。设备须能加载 ARM64 库 |
| 仅简洁版 | `lite-edition` | 确认没有原生库和专业版页面，模拟保留「仅节点」设置，验证内置代理不可用时不会改走直连，还可改用 HTTP 代理 |

## GitHub 云端测试

打开 Actions → Android verification，选择对应提交。[工作流](../.github/workflows/build.yml) 分别在 API 34、35 上运行 [9 组任务](ci_avd.py)。每个系统的前 8 组覆盖专业版全部 53 项，`lite` 组只跑简洁版的 `lite-edition`、`telegram-routes`、`offline-bot-transfer`、`security-boundaries`、`cloud-restore` 和 `language-english`。要验收简洁版全部 52 项，请在本机执行上面的简洁版命令。

CI 使用 x86_64 模拟器。`clash-proxy` 中标记为「跳过」的核心检查即使带有 PASS 前缀，也未执行 ARM64 核心。每组使用独立的临时模拟器，只安装一次预览包，逐项核对断网、清空预览数据并等待媒体库就绪。普通断言失败后同组仍继续，任务保持失败。

在 Summary 查看系统版本、分组、场景、耗时和结果。日志中的 `AVD_LOST` 表示模拟器失联，若没有崩溃或断言失败的证据，备用模拟器从中断项接手一次。有明确失败时保留红灯，备用机只跑后续项。`NOT_RUN` 表示未执行。每组必须明确报完所有场景才能通过。

排查时查看失败项附近的 ADB 操作、退出码、可用内存和磁盘、系统内存不足终止计数（如可读）、异常类型及项目源码行号。仅提取诊断标记，不归档原始系统日志、截图或 APK。云端只校验离线预览环境，无法证明真机上 Telegram 实际收件。

## 两版共用场景

用 `--case language-english` 检查英文界面的 6 个页面、记录页各标签、设置中的中文、英文和跟随系统切换，以及取回进度等动态文字。另行加载实际主页布局，在 320dp 宽度下放大文字检查录音选项和后台状态是否完整显示，不改动设备字号。脚本为此场景预设英文，其余场景预设简体中文。

双方向回归使用离线预览包及合成数据。先跑 `live-forward-routes`、`recording-sync` 核对手动补选的机器人和撤回授权后的分卷边界。再跑 `second-route-pause` 验证默认跳过、单次授权补发、换目标失效。用 `history-wait-notice` 触发实际索引失败回调，核对历史任务保留。用 `realtime-divider-rejected` 验证普通重扫不会越过 403，权限复核后原队列按序恢复。`telegram-routes` 核对机器人之间的限流隔离及同一接收方间隔。

用 `--case recording-share` 检查手动分享。测试生成同名、同长度、不同音调的录音，核对确认与取消、写入中拒收、完成后可用、内容去重、并发接收、原接收方约束和旧版副本复核。模拟回执还会核对实际发出的音频字节。

双密码锁使用 `--case password-locks`。限空白、断网的临时模拟器。使用合成令牌与运行时产生的数字，覆盖重复输入、错误密码、改密、关闭、离页、后台、熄屏、强退重启、通知跳转和第二机器人独立入口。限速测试要等实际倒计时结束。不会写出密码或令牌。

离线换机使用 `--case offline-bot-transfer`，在未设置锁屏密码的空白临时模拟器运行。脚本临时生成合成令牌，核对两种格式、错误密码和篡改、二维码位图往返、弹窗安全标志、预览和取消、仅填入草稿、原有安全保存、后台关闭和零 HTTP(S) 请求。测试会使用模拟器剪贴板。不得在有私人资料的设备上运行。真机扫码和锁屏确认是独立验收项。

`offline_bot_qr_masks` 用固定种子重现普通解码器曾无法读回的短码、加密码和长码图案。每次使用应用实际生成的位图，独立解码并逐字比对。不要开启跳过定位的纯条码模式。云端只报告预先列出的扫码异常类型，不输出二维码、恢复码或异常正文。

相册重点回归可选以下场景。默认检查包含 281 条旧记录和 100 条同秒新增混排、原件去重、迟到补发与双目标日志。gallery-integrity 检查文件结构及取消，gallery-integrity-flow 核对坏图零上传和通知暂停。gallery-locked 在临时模拟器熄屏后创建三份合成原件并检查通知隐私，结束时唤醒模拟器。不要在真机或有私人资料的模拟器运行。

历史与实时并行时，按数字频道分别核对原件、顺序和次数。以下场景都用模拟接收端暂扣 A 的历史回执。

同时核对主页的实际等待数和实时暂停入口，以及实时成功后历史计数保持不变。模拟主机器人返回 401 时，已独立核验的第二个机器人应在当前会话和服务重启后继续发送。模拟历史频道返回 403 时，仅该频道的实时文件继续等待。

- `--case dual-gallery-history` 检查同一张相机照片先送达 B，随后 B 还能收到截图。A 等待两份实时原件，历史完成后依次收件。另查相同数字频道去重和切换频道不补发旧照片。
- `--case gallery-history-resume` 检查两路实时都暂停时历史继续，恢复实时后 B 独立收件。模拟 A 的历史回执超时重试，再暂停历史，确认在途回执保留、A 继续实时发送。重启实时不带起历史，手动恢复历史只发剩余一张。
- `--case history-wait-notice` 检查实际等待数从 0 增至 1。通过通知解除历史优先，核对等待数归零、超时记录保留、A 收到实时照片且 B 不重复收件。

可运行 `--case security-boundaries` 核对安装包权限和组件、旧目录授权释放以及日志容量。`--case home-sync-counts` 验证一张照片和两个视频的本次计数、计时及重新开始。其中 `star_flight` 还检查星空主页切到设置再返回时的计时、暂停与继续操作的无障碍名称，以及暂停后保留输入焦点。此项不替代真机 TalkBack 体验。

用 `--case realtime-sources-all` 在 Android 共享媒体库发布三份合成文件，核对原始字节、顺序和回执。队列、断点和旧库迁移使用 `--case default`。

`--case retired-provider-cleanup` 在两个独立的应用进程中先写入旧插件的合成设置和测试密钥，再核对启动时清理旧文件和密钥，同时保留本机同步规则、机器人令牌和附件授权设置。
