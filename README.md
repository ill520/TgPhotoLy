<p align="center">
  <img src="docs/images/icon.png" width="128" height="128" alt="TgPhotoLy 图标">
</p>

<h1 align="center">TgPhotoLy</h1>

<p align="center">
  给 Android 用户的 Telegram 云相册：新拍的照片、截屏、下载的图片和录音，自动原样备份到你自己的 Telegram 频道、群或私聊。<br>
  不压缩、不改原图、不经过第三方服务器，换手机或手机丢了，照片还在 Telegram 里。
</p>

<p align="center">
  <a href="../../releases/latest"><img src="https://img.shields.io/github/v/release/ill520/TgPhotoLy?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=2f80ed" alt="最新版本"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 8.0 及以上">
  <a href="LICENSE"><img src="https://img.shields.io/badge/%E8%AE%B8%E5%8F%AF%E8%AF%81-GPL--3.0-f5a9b8" alt="许可证 GPL-3.0"></a>
  <img src="https://img.shields.io/badge/Telegram-Bot%20API-26A5E4?logo=telegram&logoColor=white" alt="Telegram Bot API">
</p>

<p align="center">
  <a href="../../releases/latest"><b>下载最新版</b></a> ·
  <a href="#快速上手">快速上手</a> ·
  <a href="#常见问题">常见问题</a> ·
  <a href="CHANGELOG.md">更新记录</a>
</p>

<p align="center">
  <img src="docs/images/screen-home.jpg" width="30%" alt="主页（蓝粉白主题）">
  <img src="docs/images/screen-home-starry.jpg" width="30%" alt="主页（星空主题）">
  <img src="docs/images/screen-settings.jpg" width="30%" alt="设置页">
</p>
<p align="center">
  <img src="docs/images/screen-welcome.jpg" width="30%" alt="新手欢迎页">
  <img src="docs/images/screen-home-dark.jpg" width="30%" alt="主页（深色主题）">
  <img src="docs/images/screen-records.jpg" width="30%" alt="同步记录">
</p>

## 亮点

| | | |
|:--|:--|:--|
| 📸 **实时备份**<br>拍照、截屏、下载、其他四类来源分别勾选，新图确认写完就发，不发半截文件。 | 🗂️ **补传旧照片**<br>相册里以前的照片和视频从旧到新补传，可全部发到一处，也可按年份分开，断点续传。 | 🎙️ **录音同步**<br>通话录音和微信、QQ 录音录完即发，旧录音自动补传。只读不改，不申请录音权限。 |
| 🖼️ **原图原样**<br>以文件形式发送，不被 Telegram 压缩；配文附拍摄时间，能确认时附城市和来源应用。 | 📦 **大文件分卷**<br>超过 50 MB 的视频不跳过、不降画质，自动打成 ZIP 分卷发送原件，单个最大 3.5 GiB。 | 🌐 **网络无忧**<br>支持系统 VPN、HTTP 代理，也内置 mihomo 代理核心，只代理本软件连 Telegram 的流量。 |
| 🔒 **只读、本机保存**<br>不修改、不删除相册原文件；机器人令牌只加密保存在手机上。 | 🧾 **回执可查**<br>收到 Telegram 回执才算成功，「记录」页可查每张照片的发现、请求、回执时间。 | 🎨 **四套外观**<br>浅色、深色、蓝粉白、星空，新手向导带你四步完成设置。 |

## 工作原理

```mermaid
flowchart LR
    A["📷 手机相册<br/>拍照 · 截屏 · 下载 · 录音"] --> B["TgPhotoLy<br/>发现新文件 · 核对写完 · 排队"]
    B -->|"HTTPS 官方接口<br/>api.telegram.org"| C["🤖 你自己创建的<br/>Telegram 机器人"]
    C --> D["🔒 你的私有频道 / 群 / 私聊"]
```

照片只在你的手机和 Telegram 官方服务器之间传输，中间没有任何第三方服务器。机器人由你自己在 `@BotFather` 创建，接收的频道也由你自己决定。

## 下载安装

到 [Releases](../../releases/latest) 下载最新的 `TgPhotoLy-版本号.apk`，在手机上打开并允许安装。新版本直接覆盖安装，数据保留。

| 项目 | 说明 |
|---|---|
| 系统要求 | Android 8.0 及以上 |
| 内置代理 | 仅 64 位 ARM 手机（近几年的手机基本都是） |
| 版本号 | 发布日期，如 `26.12.16` 即 2026 年 12 月 16 日 |
| 文件核对 | 每个版本的发布说明附有安装包 SHA-256 |
| 自动更新 | 不会自动检查更新，请到 Releases 查看新版本 |

## 快速上手

第一次打开会看到欢迎页，点「开始设置」后主页顶部出现「开始前 4 步」清单，跟着清单点下去即可；不需要引导可以直接点「跳过」，之后在「使用说明 → 新手设置清单」重新打开。下面是每一步的详细说明：

1. **创建机器人**：在 Telegram 打开 `@BotFather`（认准官方认证标记），发送 `/newbot`，按提示起名，复制它回复的令牌。令牌相当于密码，不要外传。
2. **准备接收的地方**：
   - 频道：把机器人设为管理员，并开启「发布消息」权限。
   - 群：把机器人拉进群。
   - 私聊：打开机器人，点「开始」。
3. **填令牌**：打开应用，点底部导航的「设置」，进入「机器人令牌」，粘贴后保存。
4. **选接收方**：在「设置」页的「实时转发」里，勾选要发的来源，填写接收目标（`@用户名`、`t.me` 链接或数字 ID），点「确认」，核对名称后保存。
5. **开始**：回到主页点「实时同步」，按提示允许访问照片和视频，并开启同步通知。按钮变成「暂停同步」即表示已运行。

实时同步从首次开启时开始记录新增的文件。补传更早的文件请点主页的「补传以前的照片」，填写令牌、核验目标后开始，可随时暂停、断点续传。

> [!TIP]
> 建议接收方用**只有自己能看到的私有频道**：原文件里的拍摄地点等信息会原样发出。

## 功能详解

- **实时同步**：按拍照、截屏、下载和其他来源选择要同步的照片和视频。录屏归入截屏，微信和 QQ 保存到相册的内容归入下载。JPEG、PNG、WebP、HEIC、AVIF 发现后只留 1.5 秒防抖，核对文件结尾确认写完立即上传；还没写完的文件在 45 秒内反复重读，写完再发。
- **历史补传**：旧照片和视频从旧到新补传，可全部发到一处，也可按年份分开。
- **实时录音**：在「实时转发」勾选「录音」后，按引导授权一次录音文件夹（小米、红米为 MIUI/sound_recorder），之后新的通话录音和微信、QQ 录音录完即发，以前的录音从最早的开始自动补传（配文注明「历史补传」，新录音优先）。配文含录音类型和开始时间。不申请录音或音频权限，只读不改。录音机里直接录的录音在系统受保护目录：可按引导安装并启动免费的 Shizuku 后自动读取（手机重启后需在 Shizuku 里重新启动），也可以在录音机里「分享」到本软件发送。
- **大文件分卷**：超过 Telegram 机器人 49.5 MiB 上限的照片、视频和录音不改画质，自动打成标准 ZIP 分卷（每卷 48 MiB）依次发送，配文标「（分卷 1/3）」；下载全部分卷后用 7-Zip 或 ZArchiver 打开 `.001` 即可解压出原件。发送中断后从下一卷继续，单个文件最大 3.5 GiB。
- **回执与补发**：相册收到匹配的 Telegram 回执后记为成功。实时相册的同一文件发往同一接收方时，最多首发一次、自动补发一次。
- **内置代理**：和 Clash Verge 使用同一个核心（mihomo），在「Telegram 网络」页选择「内置代理」后，粘贴订阅链接、节点链接（ss、vmess、vless、trojan、hysteria2、tuic 等）或扫描二维码即可导入，可选择节点并测速。只代理本软件连接 Telegram 的流量，不需要 VPN。仅支持 64 位 ARM 手机。MTProxy 链接请在「增强通道」里导入。
- **外观**：浅色、深色、蓝粉白、星空四套主题，在「设置 → 外观」切换；平板和横屏会自动限宽居中、主页分两栏。
- **只读相册**：应用不会修改或删除原文件。令牌保存在本机。默认通过 HTTPS 连接 Telegram 官方接口，可自行配置代理。发送成功后，接收会话中的成员可查看和保存文件。

<details>
<summary><b>高级功能</b>（在「设置 → 高级功能」，进入前需确认）</summary>

- **第二转发方向**：另设一个机器人和接收频道，作为照片和视频的第二个备份目的地。单独开关，并按拍照、截屏、下载、其他选择要转发的内容（不转发录音，只转发开启之后新保存的照片和视频）；主页暂停不影响它，发送情况在通知栏和记录页照常显示。需要同时保存主机器人令牌。
- **增强通道（测试中）**：使用 Telegram 官方 TDLib，以机器人身份登录，可以走 MTProxy（粘贴链接、扫码或手动填写），也可以跟随「Telegram 网络」页的直连、HTTP 代理或内置代理。需要用户自己在 my.telegram.org 申请应用编号和密钥并在 App 里填写，只加密保存在手机上。目前提供设置与连接测试，用增强通道发送媒体的功能开发中。入口：设置 → 高级功能 → Telegram 网络 → 增强通道。
- **超限文件发送方式**：想让大文件不用解压、在 Telegram 里直接打开，可改为交给已登录的官方 Telegram 客户端手动发送。
- **权限与错误排查**：检查后台运行所需的各项权限；在「Telegram 网络 → 排查目标」逐项检查网络、令牌和接收目标。

</details>

## 后台运行

小米、红米、OPPO 等手机会限制后台。建议：

- 在系统设置里把本应用的电池策略设为「无限制」，并允许「自启动」。
- 在「设置 → 高级功能 → 权限」检查各项状态，可开启「重启解锁后恢复同步」。

## 网络

手机需要能访问 `api.telegram.org`。连不上时，可以：

- 开启系统 VPN；或
- 在「设置 → 高级功能 → Telegram 网络」选「仅节点」或「节点优先」，再选「内置代理」导入自己的订阅或节点（不需要 VPN）；或
- 在同一页填写自己信任的 HTTP CONNECT 代理。

同一页面的「错误排查」可逐项检查网络、令牌和接收目标。

## 常见问题

<details>
<summary><b>手机发现了新照片，怎样查看发送进度？</b></summary>

打开底部导航的「记录」，点具体记录可查看发现、读取、请求、回执及接收方对应的首发和补发时间。没有记录的时间会明确标出。实时相册运行时，通知栏常驻一条同步通知，可以从通知栏暂停。

新照片不再固定等 10 秒：JPEG、PNG、WebP、HEIC、AVIF 发现后只留 1.5 秒防抖，随后核对文件结尾，确认写完立即上传；还没写完的文件会在 45 秒内反复重读，写完再发，不会发出半截文件。GIF、BMP、RAW 等无法核对结尾的格式仍等满 10 秒。队列、文件写入和网络都会影响到达时间。每个接收方独立按保存时间排队，同一秒按相册记录编号等信息排定先后。

</details>

<details>
<summary><b>超过 50 MB 的照片或视频怎么发？</b></summary>

自动处理，不需要设置。超过 Telegram 机器人 49.5 MiB 上限的文件会原样打成 ZIP 分卷（每卷 48 MiB）依次发送，下载全部分卷后用 7-Zip 或 ZArchiver 打开 `.001` 即可解压出原件，单个文件最大 3.5 GiB。想在 Telegram 里直接播放，可在「设置 → 高级功能 → 超限文件发送方式」改为交给官方 Telegram 客户端手动发送。

</details>

<details>
<summary><b>为什么旧照片会被隔离？</b></summary>

手机有时会把旧文件重新登记为新记录。从 `26.12.14` 起，应用通常会隔离保存时间早于首次开启同步，或比入库时间早至少一天的重新登记项。实时同步日志显示 `MEDIA-REINDEX` 和数量，想补传时可到「补传以前的照片」核对。系统能确认由支持的下载应用新保存的文件，允许保留原时间并按入库时间排队。系统不提供保存应用时，可能需要手动核对。

如果原位置已经过去，且系统能确认保存应用、保存到入库相差不超过 120 秒，近期新文件可在后面补发，时间保留原值并标「（补）」。已发消息无法插队重排。其他不能安全补发的迟到文件会跳过，记为 `MEDIA-LATE`。同一接收方已有相同文件名、保存时间、内容摘要和成功回执的原件，再次登记时跳过，记为 `MEDIA-DUPLICATE`。旧版本没有保存内容摘要的记录无法补做这项比对。

</details>

<details>
<summary><b>照片打不开怎么办？</b></summary>

上传前会检查暂存的常见图片和视频。怀疑文件损坏或不完整时会再读，仍有问题就记下 `MEDIA-CORRUPT` 或 `MEDIA-INCOMPLETE` 并继续。先在手机相册打开原件，必要时重新保存完整文件。特殊格式只做有限检查，成功回执也无法保证每台设备都能解码。

</details>

<details>
<summary><b>断网或点了暂停，恢复后会重发几次？</b></summary>

实时相册断网时会等待，恢复联网后继续。手动暂停后，重新开启「实时同步」即可接着处理已排队的文件和暂停期间符合原规则的新文件。等待联网不消耗上传次数。相册传输连续 45 秒没有进展，或单次传输达到 5 分钟时，应用会请求断开连接。

对同一文件和接收方，最多首发一次、自动补发一次。补发和恢复后追赶的照片会在时间后标「（补）」。如果 Telegram 已收件但回执丢失，频道里可能出现两份，实际收到几份请到原会话核对。

两次上传后仍未确认送达，日志会记下 `SEND-LIMIT`。如果补发前发现原件已变，日志会记下 `MEDIA-CHANGED`。这两种情况都只留跳过记录，后面的文件继续发送。历史相册沿用原有的发送规则。

</details>

<details>
<summary><b>照片里的位置会泄露吗？</b></summary>

原文件里的位置信息会原样发出。建议只发到仅自己可见的私有频道。

</details>

## 隐私与安全

- 应用只读相册和录音文件夹，不修改、不删除任何原文件。
- 机器人令牌和增强通道的应用编号、密钥加密保存在手机上；代理节点等其他设置也只保存在本机，不上传到任何地方。
- 照片只发往 Telegram 官方接口（或你自己配置的代理），没有开发者服务器，也不收集统计数据。
- 反馈问题时请遮住机器人令牌、验证码、会话标识和私人文件。

## 自行构建

需要 JDK 17 和 Android SDK 34。

```sh
./gradlew assembleDebug      # 调试包，包名带 .preview，可与正式版共存
./gradlew assembleRelease    # 正式包，需要签名
```

正式包签名：设置环境变量 `TGPHOTOLY_SIGNING_DIR`，指向一个只放一个 `.p12` 证书和 `signing.properties`（含 `storePassword`、`keyAlias`、`keyPassword`）的本机目录。签名文件不要放进仓库。

离线自动测试见 [qa/README.md](qa/README.md)。

## 许可证

TgPhotoLy 当前版本采用 [GNU 通用公共许可证第 3 版（GPL-3.0）](LICENSE)。应用内可在「免责声明」查看许可说明。构建时将根目录的 `LICENSE` 原文随 APK 分发，文件位置为 `assets/licenses/LICENSE`。

项目从内置 mihomo 的版本起改用 GPL-3.0。历史版本的许可请查阅对应版本的 `LICENSE`。

第三方组件、图标、字体和离线城市数据保留各自的许可条款。详见下表、[字体许可](app/src/main/assets/font-licenses/)和[离线城市数据说明](app/src/main/assets/offline_cities_notice.txt)。

| 组件 | 用途 | 许可证 | 来源 |
|---|---|---|---|
| mihomo v1.19.35（安卓 arm64 官方发布版） | 内置代理核心 | GPL-3.0 | 源码：https://github.com/MetaCubeX/mihomo/tree/v1.19.35 ，构建时下载并核对 SHA-256 |
| ZXing Android Embedded 4.3.0 | 扫码导入节点 | Apache-2.0 | https://github.com/journeyapps/zxing-android-embedded |
| TDLib v1.8.71（自行编译的安卓 arm64 版） | 增强通道（MTProxy、大文件） | BSL-1.0 | https://github.com/tdlib/td ，编译脚本见 `tools/tdlib/` |
| OpenSSL 3.5.10（静态编入 TDLib） | TDLib 的加密库 | Apache-2.0 | https://github.com/openssl/openssl |
| Shizuku API 13.1.5 | 读取录音机受保护目录（需用户自行安装 Shizuku） | MIT | https://github.com/RikkaApps/Shizuku-API |
| Material Symbols（部分图标） | 设置页、高级功能页的列表图标与返回箭头，星空主题的来源卡片图标 | Apache-2.0 | https://github.com/google/material-design-icons |
