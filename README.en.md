<h1 align="center">TgPhotoLy</h1>

<p align="center">
  <b>Back up Android photos, videos and recordings to your own Telegram.</b><br>
  Pick your sources and a destination. New files back up automatically, and older albums can follow whenever you like. Originals stay untouched.
</p>

<p align="center"><a href="README.md">简体中文</a> · <b>English</b></p>

<p align="center">
  <img src="docs/images/readme-banner-en.jpg" width="100%" alt="TgPhotoLy: back up phone photos, videos and recordings to your own Telegram">
</p>

<p align="center">
  <a href="https://github.com/ill520/TgPhotoLy/releases/tag/26.12.25.1"><img src="https://img.shields.io/badge/TgPhotoLy-26.12.25.1-2f80ed" alt="TgPhotoLy 26.12.25.1"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 8.0+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-f5a9b8" alt="License GPL-3.0"></a>
  <img src="https://img.shields.io/badge/Telegram-Bot%20API-26A5E4?logo=telegram&logoColor=white" alt="Telegram Bot API">
</p>

<p align="center">
  <a href="https://github.com/ill520/TgPhotoLy/releases/download/26.12.25.1/TgPhotoLy-26.12.25.1-lite.apk"><img src="https://img.shields.io/badge/Download%20Lite-about%204%20MB-2f80ed?style=for-the-badge&logo=android&logoColor=white" alt="Download Lite, about 4 MB"></a>
  <a href="https://github.com/ill520/TgPhotoLy/releases/download/26.12.25.1/TgPhotoLy-26.12.25.1-pro.apk"><img src="https://img.shields.io/badge/Download%20Pro-about%2037%20MB-7b61ff?style=for-the-badge&logo=android&logoColor=white" alt="Download Pro, about 37 MB"></a>
</p>

<p align="center">
  <a href="#which-package">Which package</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#everyday-use">Everyday use</a> ·
  <a href="#faq">FAQ</a> ·
  <a href="#known-limitations">Known limitations</a> ·
  <a href="#what-could-be-improved">What could be improved</a>
</p>

> [!NOTE]
> `26.12.25.1` is the final version. There will be no further updates. The app keeps working and the source stays here for you to adapt under its license. If Telegram changes its API later, some features may stop working.

## What it does

<table>
  <tr>
    <td width="33%" valign="top">📸 <b>Live sync</b><br>Choose camera, screenshots, downloads and other sources separately. Files are sent only after they finish saving.</td>
    <td width="33%" valign="top">🗂️ <b>Older photos</b><br>Sent from oldest to newest, to one place or split by year. Picks up where it stopped.</td>
    <td width="33%" valign="top">🎙️ <b>Recordings</b><br>Calls, WeChat, QQ and voice recorder files. Live sync sends new recordings only. Older ones have their own page.</td>
  </tr>
  <tr>
    <td width="33%" valign="top">📦 <b>No file size limit</b><br>Large files are split, with several parts per message and no loss of quality.</td>
    <td width="33%" valign="top">📥 <b>Retrieve anytime</b><br>Search, filter and download in batches. Split files are rejoined for you.</td>
    <td width="33%" valign="top">🧾 <b>Clear records</b><br>A file counts as sent only after Telegram's receipt. You can check why something failed and when it was retried.</td>
  </tr>
  <tr>
    <td width="33%" valign="top">🖼️ <b>Photo watermark</b><br>Three styles with a live preview. Off by default, and originals never change.</td>
    <td width="33%" valign="top">🔒 <b>PIN and fingerprint</b><br>Lock the app and the bot token separately. The token is stored encrypted on the phone.</td>
    <td width="33%" valign="top">📱 <b>New phone</b><br>Export encrypted backup records, so the new phone skips most photos already sent.</td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/readme-looks-en.jpg" width="100%" alt="Home in the Starry, Light, Dark and Blue-pink-white looks">
</p>

## Which package

If you're not sure, choose **Lite**.

| | Lite | Pro |
|---|---|---|
| For | Phones that can reach Telegram directly, or already use a VPN or HTTP proxy | Importing proxy nodes in the app, or retrieving whole files over 20 MB in one tap |
| Package | [About 4 MB](https://github.com/ill520/TgPhotoLy/releases/download/26.12.25.1/TgPhotoLy-26.12.25.1-lite.apk) | [About 37 MB](https://github.com/ill520/TgPhotoLy/releases/download/26.12.25.1/TgPhotoLy-26.12.25.1-pro.apk) |
| Backup, older photos, recordings, watermark, log, retrieval, new-phone transfer, four looks | ✅ | ✅ |
| Built-in proxy: subscription links, node links, QR codes | — | ✅ |
| Enhanced channel: MTProxy, retrieving whole files over 20 MB, finding earlier uploads | — | ✅ |
| Phone | Android 8.0 or later | Android 8.0 or later, 64-bit ARM |

Both packages are the same app, so your phone keeps one of them. Install the other over it to switch; your settings and records stay. If you use the built-in proxy, have a VPN or HTTP proxy ready before you switch to Lite.

> [!IMPORTANT]
> **Choose Update. Keep the existing installation and its data.** Either edition can replace the official 26.12.22 APK. Both editions use the same application ID, signing certificate and database. If Android reports a signature conflict, cancel and check where you obtained the app. Preview builds and third-party signatures cannot transfer data this way.

Compare the APK's SHA-256 with [SHA256SUMS.txt](https://github.com/ill520/TgPhotoLy/releases/download/26.12.25.1/SHA256SUMS.txt) to check a download. The app doesn't check for updates.

## Languages

The app follows your phone's language: Chinese phones show Simplified Chinese, every other language shows English. To pick one yourself, open **Settings → Language / 语言** (on Android 13 and later you can also change it in the system's per-app language settings). Captions and date dividers sent to Telegram follow the app language too.

## How it works

<p align="center">
  <img src="docs/images/readme-flow-en.jpg" width="100%" alt="Gallery and recordings go through TgPhotoLy and your own bot to your private channel">
</p>

Create a bot with `@BotFather` and choose a destination. In direct mode your phone sends files to Telegram. If you use a VPN or proxy, the connection goes through that service. TgPhotoLy runs no file relay.

## Quick start

Tap **Start setup** on first launch. To change languages, open **Settings → Language / 语言** and choose **Follow system**, **简体中文** or **English**. New captions and date dividers use the selected language too.

1. **Create a bot.** In Telegram, open the verified `@BotFather`, send `/newbot` and follow the prompts. Copy the token and keep it as private as a password.
2. **Prepare a destination.** A private channel with just you and your bot is a good place to start. Make the bot an administrator and allow it to post messages. Find the address to enter in the table below.
3. **Save the token.** In TgPhotoLy, open **Settings → Bot token**, paste the token and tap **Save bot token**.
4. **Check the destination.** Under **Settings → Live forwarding**, enter the address and tap **Confirm**. Check the name and numeric ID before tapping **Save live destination**. For your first test, open **Choose sources** and select only **Camera**.
5. **Test with one photo.** Tap **Live sync** on Home. Grant full photo and video access and allow notifications when prompted. Once sync starts, take a new photo with no sensitive details. Check its receipt in **Records**, then open the destination in Telegram and check that the photo arrived.

| Destination | What to enter |
|:--|:--|
| Private channel or group | Use the full numeric chat ID supplied by an administrator, including the leading minus sign. Invite links and links to individual messages won't work. |
| Public channel or group | Enter the public `@username` or `t.me/username` profile link. In groups, allow the bot to send messages and files. |
| Your private chat with the bot | In Telegram, open the bot, tap **Start** and send a message. Then enter **your own** `@username`. The bot's username won't work. |

If you only have an invite link and don't know the channel ID yet, try a private chat first. Pause live sync on Home before changing the destination or sources. Use **Back up older photos** for files already on your phone before you first enabled live sync.

## Everyday use

| I want to… | How |
|:--|:--|
| Back up older photos and videos | Tap **Back up older photos** on Home. Save the backfill bot token separately and verify the destination. Send to one place or split by year. |
| Upload on Wi-Fi only | **Settings → Send over → Wi-Fi only**. Phone hotspots count as Wi-Fi. |
| Switch sync from Quick Settings | **Settings → Add Quick Settings tile**. This controls the first destination only. |
| Get files back | Open **Records → Retrieve**. Tap a download icon or filter the list and retrieve a batch. |
| Add a watermark | Under **Settings → Photo watermark**, preview the result and enable **Add a watermark when sending**. Leave it off to back up originals. |
| Back up recordings | Select **Recordings** on Home and grant folder access. For older files use **Settings → Recording history**. |
| Move to a new phone | A transfer code carries the token and one live destination. Export backup records separately. [See the steps](#offline-device-transfer) |
| Set a PIN or use a fingerprint | **Settings → PIN locks**. The app and bot settings have independent locks. |
| Change the look | **Settings → Appearance**. Each tap switches to the next look. |
| Switch languages | **Settings → Language / 语言**. In Chinese, choose **设置 → 语言 / Language**. |

<p align="center">
  <img src="docs/images/readme-records-en.jpg" width="100%" alt="Sync log, Retrieve and Settings">
</p>

## Local PIN locks

<details>
<summary>What each lock protects, and what happens if you forget a PIN</summary>

Go to **Settings → PIN locks**, choose a lock, select **Set PIN** and enter the same digits twice. Both are optional, independent and off by default.

| Lock | When the app asks for the PIN |
| --- | --- |
| 6-digit app lock | When opening the app, returning from the background or after screen off. Existing sync continues. You can pause all sync from the lock screen. |
| 4-digit bot and destination lock | Before viewing or changing bot tokens, editing live or historical destinations, changing the second bot configuration or importing or exporting a transfer code. Leaving the page ends access. |

Once a PIN is set, you can turn on **Unlock with fingerprint** for that lock. It needs Android 9 or later and a fingerprint enrolled on the phone. The app never receives your fingerprint, only the system's result. The PIN always works, and changing or disabling the lock still needs it. Adding a fingerprint or removing all of them turns this off until you enable it again.

To change or disable a lock, enter its current PIN. After five incorrect entries, wait 30 seconds. Further mistakes extend the wait up to 15 minutes. The app does not erase your data after failed attempts.

**Keep both PINs safe.** These controls are local to this device. They cannot be recovered and are excluded from transfer codes. Clearing app data loses your settings and sync history. Protect the transfer code separately with its own password.

</details>

## Offline device transfer

<details>
<summary>Move the token with a transfer code, then bring your backup records</summary>

Move the primary bot token and one live destination. A code cannot sign you into a personal Telegram account. Media, sent records, yearly rules, the second bot and proxy settings stay behind. Sent records move separately, as described below.

1. Pause sync on the old phone. Check the main token and live destination. Under **Settings → Bot token**, choose **Create transfer code**. A verified chat uses its stable ID.
2. Keep password protection on and store the password separately. Scan the QR with the new phone or copy the encrypted text. Anyone with an unprotected code can use the bot.
3. On the new phone, choose **Import transfer code**. Scan or enter the code and provide the password if prompted. Check the bot ID and destination before filling both fields. Save the token, verify the destination online and start sync yourself.

Generation and import work offline. Only import your own codes. If a code leaks, revoke the token through the official `@BotFather`. Creating a new code does not revoke old ones.

### Move backup records

Move your photos and videos first. Import the records before starting backfill. Keep the transfer code and the records file separately.

1. **Old phone.** Pause sync. Under **Settings → New phone: move backup records**, tap **Export backup records**. Allow gallery access if prompted. Choose a password of 12–128 characters and a save location. Wait for the app to read the file back and confirm the export.
2. **Copy the files.** Move the photos, videos and exported `.tgrecords` file to the new phone. Preserve filenames and modification times if possible. The records file excludes originals, tokens and settings. A lost password cannot be recovered.
3. **New phone.** Save the original bot token and keep sync paused. On the same page, tap **Import backup records**, select the file and enter its password. Check the result. If gallery access is still pending, matching takes place when backup starts.

Import adds missing records and can be repeated. Matching checks names, sizes and modification times or content checksums. Uncertain matches may be sent again. Use the original bot to retrieve earlier files. If retrieval details are missing, see **Find earlier uploads** below.

</details>

## Features

### Photos, videos and watermarks

<p align="center">
  <img src="docs/images/readme-watermark-en.jpg" width="100%" alt="Bottom bar, On photo and Frame watermark styles">
</p>

- **Choose sources.** Under **Settings → Live forwarding**, select camera, screenshots, downloads or other files. Screen recordings count as screenshots. Files saved to the gallery by WeChat and QQ count as downloads.
- **Photo watermark** is off by default. In **Settings → Photo watermark**, choose Bottom bar, On photo or Frame. Adjust the text, size and opacity. The time shows when the photo appeared in this phone's gallery. Leave the text blank and turn off **Show time** to send the original.
- **Retrieval returns the version sent.** By default only camera photos receive a watermark. You can include screenshots and downloads. Marked copies are re-encoded and may lose HDR data. HEIC and WebP may become JPG. Motion photos, animations, RAW files and very large photos may go through as originals.
- **Older photo backup**: older photos and videos are sent from oldest to newest, either all to one place or split by year.
- **When both are running**, new photos and videos wait for older files going to the same destination. Other destinations can continue. Home shows the waiting count. Pausing live sync leaves history running. Pausing history saves its progress and lets live sync proceed once in-flight requests finish. If you resume history later, older files may appear after newer ones.
  - Pausing live sync on Home affects the first route only. A separately enabled second route keeps running. Both tasks share a concurrency limit. When a username has no verified numeric ID, sending may wait to avoid treating one chat as two destinations.

### Recordings

- **Grant folder access.** On Home, select **Recordings** and tap **Grant access**. Choose the folder where your recorder saves files, such as `MIUI/sound_recorder` or `Recordings`. Tap **Use this folder** and allow access. The app reads the folder without using the microphone. If the system hides the folder, try sharing from your recorder.
- **Live recordings** include only completed files added after the current session starts. Besides the modification time, the app checks the recording time in the file name and the creation time inside the file, so old recordings that were downloaded again or copied are not sent. Files with an unknown modification time are skipped. Use recording history for files created while paused. If the app restarts, the session starts again from that moment.
- **Older recordings** — Open **Settings → Recording history**, confirm the folder, enter a bot token and one destination, verify the recipient and start the transfer. The app does not reuse live or photo settings. Only existing files in the selected folder and its subfolders are included, oldest first. While live recording sync is active, only recordings finished before that session are eligible, including old files with a newer modification time. Keep the page open. Leaving stops the transfer. Verify again to resume. Confirmed files are skipped for the same destination.
- **Share from your recorder** — Enable Recordings and verify the destination first. Select up to 50 files, choose Share → TgPhotoLy, unlock if prompted and check each name, size and destination. Tap **Confirm and queue** to copy them. Paused transfers wait until you resume. Changing the destination keeps these copies on hold until you restore the original destination.
- **Pending files after an update** — Tap the recording status on the home screen, then **Review recordings received before this update**. Confirm the destination for old copies. If you already received them in your chat, cancel to avoid sending them twice.

### Split large files and retrieval

<p align="center">
  <img src="docs/images/readme-volumes-en.jpg" width="100%" alt="A 420 MiB video becomes 23 parts in three messages and is rejoined on retrieval">
</p>

Open **Records → Retrieve** to see files with retrieval details on this phone. Tap the download icon to save a single file, even if the original is still on the phone. Batch retrieval skips originals already on the phone. Filter by name, type or date, then tap **Retrieve results**.

| How the file was sent | How to get it back |
|:--|:--|
| One file, up to 20 MB | Retrieve it directly in either edition. |
| One file, over 20 MB | Open the original message in Telegram and save it. Pro can also retrieve it in the app after you set up the enhanced connection. |
| Split ZIP archive | Both editions download all parts and restore the file. Allow about twice the file size in free space. To do it manually, download every part and open `.001` with 7-Zip or ZArchiver. |

By default, files over 49.5 MiB are split into 16 MiB parts. Turn on **Split large files so they can be retrieved** in Settings to split future files over 20 MB. Files already sent stay as they are. Parts of the same file are sent three to a message. When a message is full, the next one replies to the first. Telegram limits bots to 50 MB of files per message, which is why each holds three parts.

- **Save locations.** Photos go to `Pictures/TgPhotoLy`, videos to `Movies/TgPhotoLy` and recordings, other files and formats the gallery rejects to `Download/TgPhotoLy`. The app skips retrieved files to avoid uploading them again.
- **Find earlier uploads.** On a new phone, import the old records first. If retrieval details are still missing, in Pro set up **Settings → Advanced features → Telegram network → Enhanced connection**. Under **Records → Retrieve**, tap **Find earlier uploads**. The bot needs access to the configured channels or groups. Scanning reads messages without resending files.

### Appearance and language

- Tap **Settings → Appearance** to cycle through Light, Dark, Blue-pink-white and Starry. Your choice survives restarts. Home scenes stay still when battery saver is on or system animations are off.
- By default, Chinese systems display Simplified Chinese and other systems display English. On Android 13 and later, you can also use the system's per-app language settings.

<details>
<summary><b>Advanced features</b> (under <b>Settings → Advanced features</b>, confirm before entering)</summary>

- **Second destination** uses its own bot, switch and photo or video sources. It does not send recordings. Pausing Home only affects the first route. With both routes running, a separate pause skips new files by default. Opt in to catch up on that pause when resuming the same route. Changing the destination or sources invalidates that choice.
- **Manual selection** binds the file to one verified route and recipient. Paused routes wait until enabled. Preview again if the bot or recipient changes or the old selection is ambiguous.
- **Posting permissions** can be rechecked after a 403 from a verified channel or group. While sync is active, periodic checks query permissions without sending test files. Private chats and invalid credentials require manual attention. Each bot observes its own cooldown. Bots sending to the same chat share its minimum sending interval.
- **Enhanced connection** (Pro) uses Telegram's TDLib to retrieve large files and find older messages as your bot. Register your own app ID and key at `my.telegram.org`. Use MTProxy or follow **Telegram network** settings. Regular backups still use the Bot API.
- **Large file sending**: to open big files directly in Telegram without extracting, hand them to the signed-in official Telegram app and send them manually.
- **Permissions and troubleshooting**: check the permissions background syncing needs; under **Telegram network → Troubleshooting**, check the network, token and destination step by step.

</details>

## Running in the background

- If uploads stop when the screen locks, check system battery restrictions and allow auto-start. Review background permissions and the option to resume after reboot and unlock under **Settings → Advanced features → Permissions**.
- **Send over** defaults to any network. With **Wi-Fi only**, photos, videos and recordings wait for Wi-Fi. Manual retrieval and destination checks can still use mobile data.

## Network

The phone needs to reach `api.telegram.org`. Use a system VPN or set an HTTP CONNECT proxy under **Settings → Advanced features → Telegram network**. Pro also offers **Built-in proxy**. Import a subscription or node for this app's Telegram traffic only.

Choose **Node only** if direct connections must be avoided. **Node first** can fall back to a direct connection. Tap **Save connection mode**, choose a **Destination to check** and tap **Start check** to check the network, token and destination.

## FAQ

**Why didn't my test photo arrive?** Check live sync on Home, the Camera source and gallery access. Find the photo in **Records** and check its destination and progress. With Wi-Fi only, check your connection. If a request went out without a receipt, check Telegram before resending.

**Why were older photos skipped?** Live sync can hold back old files newly indexed by the system. Look for `MEDIA-REINDEX` and review them under **Back up older photos**. Files already confirmed at the same destination with matching names, times and contents may show `MEDIA-DUPLICATE`. Files indexed too late for safe catch-up show `MEDIA-LATE`.

**Why did a new photo arrive before a large video?** Large files are sent as messages of three split parts each. New photos can go out between two messages, and the one in progress finishes first. To play large videos directly in Telegram, use **Settings → Advanced features → Large file sending** to send them manually through the official client.

**Can an outage or pause cause duplicates?** Live gallery sync sends each file to each destination once with at most one automatic resend. A lost receipt can leave two copies in Telegram. Two unconfirmed attempts produce `SEND-LIMIT`. If the original changed before retry, the log shows `MEDIA-CHANGED`.

**What if a file appears damaged?** For `MEDIA-CORRUPT` or `MEDIA-INCOMPLETE`, check that the original opens or plays fully in the gallery before saving it again and retrying.

## Privacy and security

- **Who can see my photos?** Bot messages are stored on Telegram servers without end-to-end encryption. Telegram can technically access the files. Other members of the destination chat can view and save them. Originals may contain precise location data. Consider a private channel with just you and your bot.
- **Which files go out?** Check your selected sources, especially screenshots that may contain chats or login codes. The app never edits or deletes gallery or recording originals, and it never deletes Telegram messages.
- **How do I protect my token?** The token is stored encrypted on your phone. A transfer code contains the primary token. Protect it with a password and store the password separately. If the token leaks, revoke and replace it through the verified `@BotFather`. Hide tokens, login codes, chat details and private files when reporting issues.

## Known limitations

| Limitation | Details and workaround |
|---|---|
| Photos are sent as files | So Telegram doesn't compress them. They show as files with thumbnails rather than large in-chat images; tap to view the original. |
| Watermarked photos are not originals | With the watermark on, a re-saved photo is sent. Turn it off to send originals; photos already sent stay as they are. |
| Files over 49.5 MiB can't be previewed in Telegram | Bots can upload at most 50 MB at a time, so larger files are sent as 16 MiB ZIP parts. To play them directly, hand them to the official app under Advanced features. |
| Files between 20 MB and 49.5 MiB need the enhanced channel to be retrieved | They're sent whole, but bots can only download files up to 20 MB. You can also turn on **Split large files so they can be retrieved** in Settings; files sent after that are split and can be retrieved without the enhanced channel. |
| Very large files arrive in many parts | There is no size limit, but each GiB takes about 65 parts, sent as 22 messages. Sending needs about 50 MB of temporary space. Retrieving a file needs free space of about twice its size. |
| Backing up older photos takes time | Telegram limits bot sending speed: about one file every 3 seconds to channels and groups (about 1,200 an hour) and about one per second to private chats. Thousands of photos take hours; pause and resume at any time. |
| Some older files need the enhanced channel to be retrieved | Bots can't download files over 20 MB that earlier versions sent whole, and finding uploads from before this version also uses the enhanced channel. Native live photos come back as a still image and a short video; Telegram compressed the still. |
| Some photos may be sent again on a new phone | **Settings → New phone: move backup records** prevents most duplicates. Photos compressed, renamed or edited during the move cannot be recognised and are sent again. Records cannot be exported from a lost or broken phone. |
| One-way backup | Deleting a photo on the phone doesn't delete it in Telegram, and deleting a message in Telegram doesn't touch the original. This is deliberate, to prevent accidental loss. |
| Telegram isn't a dedicated backup service | Telegram doesn't promise to keep files forever. Keep another copy of photos that really matter. |
| Pro runs only on 64-bit ARM phones | Use Lite on other phones. Almost every phone from recent years qualifies; a few entry-level phones run 32-bit systems. |
| Some phone brands kill background apps | Follow [Running in the background](#running-in-the-background). |
| Telegram must be reachable | Some networks need a proxy; see [Network](#network). |
| Interface languages: Simplified Chinese and English | English wording for some rare error details may be less polished; reports are welcome. |

## Who it's for

**Good fit:**

- You want original-quality copies of your phone photos in Telegram without relying on cloud drives or Google Photos;
- You already use Telegram and want a backup seconds after you take a photo;
- You need to back up call recordings and WeChat / QQ voice recordings.

**Not a good fit:**

- You need end-to-end encryption that even Telegram can't read (use a dedicated encrypted backup tool);
- You want to share and organize albums online with other people;
- You don't want to or can't use Telegram;
- You want two-way sync where deleting on the phone also deletes in the cloud.

## Build it yourself

Requires JDK 17 and Android SDK 34.

```sh
./gradlew assembleLiteDebug      # Lite debug build, package name ends in .preview and installs alongside the release
./gradlew assembleFullDebug      # Pro debug build
./gradlew assembleRelease        # both release builds, need signing
```

Release signing: set the environment variable `TGPHOTOLY_SIGNING_DIR` to a local folder containing exactly one `.p12` certificate and a `signing.properties` file (with `storePassword`, `keyAlias` and `keyPassword`). Never put signing files in the repository.

Offline automated tests are described in [qa/README.md](qa/README.md) (in Chinese).

## About the screenshots

Taken on an Android 14 emulator. The photos, file names and records shown are made-up demo content.

## License

TgPhotoLy is licensed under the [GNU General Public License v3.0](LICENSE). Third-party components, icons, fonts and the offline city data keep their own licenses — see the table in the [Chinese README](README.md#许可证), the [font licenses](app/src/main/assets/font-licenses/) and the [offline city data notice](app/src/main/assets/offline_cities_notice.txt). Offline city names come from Natural Earth (public domain).

## What could be improved

There will be no updates after this version. These are the parts that could still be better. If you'd like to carry on, start here; forks are welcome under the license.

**Sending and retrieving**

1. **Send large files whole.** Bots are limited to 50 MB per message, so large files have to be split. A self-hosted Bot API server, or uploading through the enhanced channel, would allow larger whole files that play directly in Telegram.
2. **Resend less on weak networks.** If a message is cut off halfway, it starts again from the beginning. The app could put fewer parts in each message when the connection is poor.
3. **Automatic topics.** Sort camera photos, screenshots, recordings or months into separate topics in a group.
4. **More destinations.** Live sync supports up to two routes. It could allow any number, each with its own rules.
5. **Optional previews.** Photos are sent as files, so chats don't show a large image. A compressed preview could be sent alongside.

**Recordings and new phones**

6. **Pick up recordings after a restart.** Live recording sync starts from the moment the app restarts, and anything in between must be sent by hand. It could remember where it stopped.
7. **Recognize compressed or renamed photos.** These are sent again after moving to a new phone. Comparing image content would reduce duplicates.
8. **Export backup records on a schedule.** Export is manual today, so records can't be recovered from a lost or broken phone.

**Interface and compatibility**

9. **A lighter Starry animation.** It is the most demanding of the four looks and sometimes misses frames on high refresh rate screens.
10. **Newer Android versions.** The app is built for Android 14. It could target newer versions and be tested in the background on more phone brands.
11. **More processors for Pro.** Pro supports only 64-bit ARM. 32-bit ARM and x86 could be added.
12. **More languages.** Only Simplified Chinese and English are available, and some rare error messages could read more naturally.
13. **Update reminders.** The app doesn't check for new versions. A "Check for updates" button could be added.

**Code**

14. **Split up large files.** `SyncService.kt` and `MainActivity.kt` are both over 2,000 lines. Smaller files would be easier to read and change.
