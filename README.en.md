<p align="center">
  <img src="docs/images/icon.png" width="128" height="128" alt="TgPhotoLy icon">
</p>

<h1 align="center">TgPhotoLy</h1>

<p align="center">
  TgPhotoLy backs up photos, videos and recordings from your Android phone to a Telegram channel, group or private chat you choose.<br>
  Back up older files or sync new ones as they appear. Your originals stay on the phone, unchanged.
</p>

<p align="center">
  <a href="../../releases/latest"><img src="https://img.shields.io/github/v/release/ill520/TgPhotoLy?label=latest&color=2f80ed" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 8.0+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-f5a9b8" alt="License GPL-3.0"></a>
  <img src="https://img.shields.io/badge/Telegram-Bot%20API-26A5E4?logo=telegram&logoColor=white" alt="Telegram Bot API">
</p>

<p align="center">
  <a href="../../releases/latest"><b>Download</b></a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#faq">FAQ</a> ·
  <a href="#known-limitations">Known limitations</a> ·
  <a href="README.md">简体中文</a>
</p>

## What's new in 26.12.22

[Download the signed APK](https://github.com/ill520/TgPhotoLy/releases/download/26.12.22/TgPhotoLy-26.12.22.apk) · [Release notes](https://github.com/ill520/TgPhotoLy/releases/tag/26.12.22) · [SHA-256](https://github.com/ill520/TgPhotoLy/releases/download/26.12.22/SHA256SUMS.txt)

Install the update over the previous official app to keep your settings and sync history. Preview builds store their data separately.

<p align="center">
  <img src="docs/images/26.12.22-home.png" width="30%" alt="Starry home with source selection">
  <img src="docs/images/26.12.22-flight.png" width="30%" alt="Active sync with flight animation, timer and counters">
  <img src="docs/images/26.12.22-history-entry.png" width="30%" alt="Recording history in Settings">
</p>
<p align="center"><sub>Choose sources · Watch sync progress · Find recording history in Settings</sub></p>

- **Starry home.** The app switches to Starry once on first install or upgrade. The plane takes off when sync starts. Elapsed time and counts appear during sync. Tap the center of the purple ring to pause.
- **Separate recording history.** Live sync picks up only new recordings created during the current session. To send older recordings, including those saved while paused, open **Settings → Recording history**. Enter a bot token and one destination separately. Verification sends no files. Start the transfer and keep the page open.
- **Grouped recording parts.** Each group contains up to 10 parts. For a 13-part recording, the second group of three replies to the first message of the previous ten. Each caption shows the part range. Progress advances after the entire group is confirmed.
- **File checks.** The app fingerprints queued recordings locally in memory and checks each block before sending. It skips files that change and continues with the remaining recordings.

<details>
<summary>More screenshots and test coverage</summary>

<p align="center">
  <img src="docs/images/26.12.22-welcome.png" width="30%" alt="Welcome screen">
  <img src="docs/images/26.12.22-settings.png" width="30%" alt="Live destination and photo settings">
  <img src="docs/images/26.12.22-records.png" width="30%" alt="Sync records and retry controls">
</p>

These screenshots show the Chinese interface on an isolated Android 14 emulator. The flight scene uses synthetic data in the matching preview build. The other screens show the signed release. Offline tests on a REDMI K80 Pro restored 52 MiB and 600 MiB synthetic files byte for byte. Grouping and replies used simulated receipts. Delivery and reply rendering in a live Telegram channel remain unverified.

</details>

## Languages

The app follows your phone's language: Chinese phones show Simplified Chinese, every other language shows English. To pick one yourself, open **Settings → Language** (on Android 13 and later you can also change it in the system's per-app language settings). Captions and date dividers sent to Telegram follow the app language too.

## Highlights

| | | |
|:--|:--|:--|
| 📸 **Live backup**<br>Pick camera, screenshots, downloads and other sources separately. A new photo is sent as soon as it's fully written — never a half-saved file. | 🗂️ **Back up older photos**<br>Photos and videos already on your phone are sent from oldest to newest, to one place or split by year, and resume where they left off. | 🎙️ **Recordings**<br>Live sync sends new recordings only. Older files require a separate setup in Settings. Read-only, no microphone permission. |
| 🖼️ **Originals, untouched**<br>Sent as files so Telegram doesn't compress them. Captions carry the time taken, plus the city and source app when they can be confirmed. | 📦 **Large files in parts**<br>Files up to 49.5 MiB are sent whole. Larger ones aren't skipped or downscaled: they're packed into ZIP split archives, with no size limit. | 🌐 **Works on tough networks**<br>System VPN, HTTP proxy, or the built-in mihomo proxy core that only carries this app's Telegram traffic. |
| 🔒 **Read-only, kept on your phone**<br>Never edits or deletes your originals. The bot token is stored encrypted on the phone only. | 🧾 **Verifiable receipts**<br>A file only counts as sent when Telegram's receipt arrives. The Records tab shows when each photo was found, requested and confirmed. | 🎨 **Four looks**<br>Light, dark, blue-pink-white and starry. A setup checklist walks you through four steps. |

## How it works

```mermaid
flowchart LR
    A["📷 Phone gallery<br/>camera · screenshots · downloads · recordings"] --> B["TgPhotoLy<br/>find new files · check they're complete · queue"]
    B -->|"Official HTTPS API<br/>api.telegram.org"| C["🤖 Your own<br/>Telegram bot"]
    C --> D["🔒 Your private channel / group / chat"]
```

Create a bot with `@BotFather` and choose a destination. In direct mode your phone sends files to Telegram. If you use a VPN or proxy, the connection goes through that service. TgPhotoLy runs no file relay.

## Install

Download the latest `TgPhotoLy-<version>.apk` from [Releases](../../releases/latest), open it on your phone and allow installation. Check the release version first. New features in this repository may still be awaiting an APK release. To keep your data, install an update with the same package name and signing certificate over your current app.

| | |
|---|---|
| System | Android 8.0 or later |
| Processor | 64-bit ARM phones only (almost every phone from recent years; a few entry-level phones run 32-bit systems and can't install it) |
| Version number | The release date, e.g. `26.12.16` is 16 December 2026 |
| Checksum | Every release note lists the APK's SHA-256 |
| Updates | The app doesn't check for updates; watch Releases for new versions |

## Quick start

On first launch you'll see a welcome screen. Tap **Start setup** and follow the four-step checklist at the top of Home, or tap **Skip, I'll do it myself** and reopen the checklist later from **User guide**.

1. **Create a bot**: in Telegram open `@BotFather` (look for the verified badge), send `/newbot`, follow the prompts and copy the token it replies with. The token works like a password — keep it to yourself.
2. **Prepare where it sends**:
   - Channel: make the bot an administrator with permission to post messages.
   - Group: add the bot to the group.
   - Private chat: open the bot and tap **Start**.
3. **Enter the token**: open the app, tap **Settings** in the bottom bar, open **Bot token**, paste and save.
4. **Choose the destination**: under **Live forwarding** in Settings, tick the sources to send, enter the destination (`@username`, a `t.me` link or a numeric ID), tap **Confirm**, check the name and save.
5. **Start**: go back to Home and tap **Live sync**. Allow access to photos and videos and turn on the sync notification when asked. The button turns into **Pause sync** while it runs.

Live sync records files added after you first turn it on. For earlier files tap **Back up older photos** on Home, enter the token, verify the destination and start; you can pause and resume at any time.

> [!TIP]
> Use a **private channel only you can see** as the destination: the original files keep details such as where a photo was taken.

## Local PIN locks

Go to **Settings → PIN locks**, choose a lock, select **Set PIN** and enter the same digits twice. Both are optional, independent and off by default.

| Lock | When the app asks for the PIN |
| --- | --- |
| 6-digit app lock | When opening the app, returning from the background or after screen off. Existing sync continues. You can pause all sync from the lock screen. |
| 4-digit bot and destination lock | Before viewing or changing bot tokens, editing live or historical destinations, changing the second bot configuration or importing or exporting a transfer code. Leaving the page ends access. |

Once a PIN is set, you can turn on **Unlock with fingerprint** for that lock. It needs Android 9 or later and a fingerprint enrolled on the phone. The app never receives your fingerprint, only the system's result. The PIN always works, and changing or disabling the lock still needs it. Adding a fingerprint or removing all of them turns this off until you enable it again.

To change or disable a lock, enter its current PIN. After five incorrect entries, wait 30 seconds. Further mistakes extend the wait up to 15 minutes. The app does not erase your data after failed attempts.

**Keep both PINs safe.** These controls are local to this device. They cannot be recovered and are excluded from transfer codes. Clearing app data loses your settings and sync history. Protect the transfer code separately with its own password.

## Offline device transfer

Move the primary bot token and one live destination. A code cannot sign you into a personal Telegram account. Media, sent records, yearly rules, the second bot and proxy settings stay behind.

1. Pause sync on the old phone. Check the main token and live destination. Under **Settings → Bot token**, choose **Create transfer code**. A verified chat uses its stable ID.
2. Keep password protection on and store the password separately. Scan the QR with the new phone or copy the encrypted text. Anyone with an unprotected code can use the bot.
3. On the new phone, choose **Import transfer code**. Scan or enter the code and provide the password if prompted. Check the bot ID and destination before filling both fields. Save the token, verify the destination online and start sync yourself.

Generation and import work offline. Only import your own codes. If a code leaks, revoke the token through the official `@BotFather`. Creating a new code does not revoke old ones.

## Features

- **Live sync**: choose which photos and videos to sync by camera, screenshots, downloads and other sources. Screen recordings count as screenshots; files saved by WeChat and QQ count as downloads. JPEG, PNG, WebP, HEIC and AVIF are debounced for 1.5 seconds, then the file ending is checked and the file is uploaded as soon as it's complete; files still being written are re-read for up to 45 seconds.
- **Network for sending**: choose any network or Wi-Fi only under **Settings → Send over**. The default is any network. With Wi-Fi only, photos, videos and recordings wait and continue once Wi-Fi is back. A transfer interrupted by leaving Wi-Fi stops and doesn't use up a resend. Retrieving files and other manual actions are not limited.
- **Quick Settings tile**: add the sync tile from **Settings** and tap it to start or pause live sync. It works like the button on Home and controls the first route only. If something isn't set up, it opens Home and explains what is missing.
- **Photo watermark**: off by default. Under **Settings → Photo watermark**, pick the bottom bar, on-photo or frame style, then set the text, size, opacity and whether to show the time, with a live preview. The time is when the photo appeared in this phone's gallery. Only camera photos are marked unless you include screenshots and downloads.
  - When on, Telegram stores the marked copy, and that is what you retrieve later. The photo is saved again without HDR brightness data, and HEIC and WebP become JPG. The original on the phone is unchanged. Keep this off to back up originals.
  - Motion photos, animated images, RAW files, photos over 49.5 MiB and photos too large for the phone's free memory are still sent as originals.
- **Older photo backup**: older photos and videos are sent from oldest to newest, either all to one place or split by year.
- **When both are running**, new photos and videos wait for older files going to the same destination. Other destinations can continue. Home shows the waiting count. Pausing live sync leaves history running. Pausing history saves its progress and lets live sync proceed once in-flight requests finish. If you resume history later, older files may appear after newer ones.
  - Pausing live sync on Home affects the first route only. A separately enabled second route keeps running. Both tasks share a concurrency limit. When a username has no verified numeric ID, sending may wait to avoid treating one chat as two destinations.
- **Live recordings** — Select Recordings and grant read access to a folder. Live sync sends only completed recordings added after you start. Files saved while paused stay out of the next live session. The file modification time determines eligibility. A timestamp in the name is used for ordering and captions. Files with unknown modification times are skipped.
- **Older recordings** — Open **Settings → Recording history**, confirm the folder, enter a bot token and one destination, verify the recipient and start the transfer. The app does not reuse live or photo settings. Only existing files in the selected folder and its subfolders are included, oldest first. While live recording sync is active, only files from before that session are eligible. Keep the page open. Leaving stops the transfer. Verify again to resume. Confirmed files are skipped for the same destination.
- **Share from your recorder** — Enable Recordings and verify the destination first. Select up to 50 files, choose Share → TgPhotoLy, unlock if prompted and check each name, size and destination. Tap **Confirm and queue** to copy them. Paused transfers wait until you resume. Changing the destination keeps these copies on hold until you restore the original destination.
- **Pending files after an update** — Tap the recording status on the home screen, then **Review recordings received before this update**. Confirm the destination for old copies. If you already received them in your chat, cancel to avoid sending them twice.
- **Split archives**. Files up to 49.5 MiB are sent whole; larger ones are split into 19 MiB ZIP parts. There is no size limit; originals over 3.5 GiB use the Zip64 format. Retrieving a file needs free space of about twice its size. Bots can upload 50 MB but download only 20 MB, so small parts are what lets the bot retrieve them. Photos and videos are sent one part at a time. You can also download all parts yourself and open `.001` with 7-Zip or ZArchiver. Retrieving files between 20 MB and 49.5 MiB needs the enhanced channel. To avoid that, turn on **Split large files so they can be retrieved** in Settings, and files over 20 MB will be split too.
- **Retrieve from Telegram**. Go to **Records → Retrieve** to see the files in Telegram that can be saved to your phone. Tap the download icon on a file; tap several and they queue up. Long-press or tap **Select** to pick a batch, or search by name, filter by type and date, and tap **Retrieve results**. Saved files can be opened or shared right away. The app downloads all parts, verifies them and restores the original. Photos go to `Pictures/TgPhotoLy`, videos to `Movies/TgPhotoLy`, recordings and other files to `Download/TgPhotoLy`. Retrieved files are not uploaded again.
- **The log never deletes**. The sync log is grouped by day, with search, filters, totals and spreadsheet export. The app has no feature that deletes content from Telegram.
- **Find earlier uploads**. Files sent before this version have no retrieval details, and a new phone starts with empty records. Set up the enhanced channel, then go to **Records → Retrieve** and tap **Find earlier uploads** at the end of the list. It only reads your configured channels or groups.
- **Recording groups**. Up to 10 parts of one recording appear together with one caption. For example, 13 parts arrive in groups of 10 and 3. Each group replies to the first message of the previous group when available. The caption gives the group number and part range even if the previous message was deleted. Transfers resume at the first unconfirmed group. A missing receipt can cause a duplicate group. Allow up to 190 MiB of temporary storage (480 MiB when finishing parts started by an older version).
- **Receipts and resending**: a file counts as sent only when a matching Telegram receipt arrives. In live sync the same file goes to the same destination at most once plus one automatic resend.
- **Built-in proxy**: uses the same core as Clash Verge (mihomo). Under **Telegram network**, choose **Built-in proxy** and paste a subscription link, a node link (ss, vmess, vless, trojan, hysteria2, tuic and more) or scan a QR code. It only carries this app's Telegram traffic and needs no VPN. 64-bit ARM phones only. MTProxy links go under **Enhanced connection**.
- **Appearance** defaults to Starry for new installs. Existing users switch to Starry once when they first open the app after this update. Choose Light, Dark, Blue-pink-white or Starry in **Settings → Appearance**. Restarts and future updates keep that choice. The welcome screen, checklist and guides follow your theme. Tablets and landscape use a centered, two-column home layout.

<details>
<summary><b>Advanced features</b> (under <b>Settings → Advanced features</b>, confirm before entering)</summary>

- **Second destination** uses its own bot, switch and photo or video sources. It does not send recordings. Pausing Home only affects the first route. With both routes running, a separate pause skips new files by default. Opt in to catch up on that pause when resuming the same route. Changing the destination or sources invalidates that choice.
- **Manual selection** binds the file to one verified route and recipient. Paused routes wait until enabled. Preview again if the bot or recipient changes or the old selection is ambiguous.
- **Posting permissions** can be rechecked after a 403 from a verified channel or group. While sync is active, periodic checks query permissions without sending test files. Private chats and invalid credentials require manual attention. Each bot observes its own cooldown. Bots sending to the same chat share its minimum sending interval.
- **Enhanced connection (testing)**: uses Telegram's official TDLib, signed in as your bot, over MTProxy or the route set on the **Telegram network** page. You register your own app ID and key at my.telegram.org; they're stored encrypted on the phone only. Currently provides settings and a connection test; sending media through it is in development.
- **Large file sending**: to open big files directly in Telegram without extracting, hand them to the signed-in official Telegram app and send them manually.
- **Permissions and troubleshooting**: check the permissions background syncing needs; under **Telegram network → Troubleshooting**, check the network, token and destination step by step.

</details>

## Running in the background

Xiaomi, Redmi, OPPO and other brands restrict background apps. We recommend:

- Setting the app's battery usage to "Unrestricted" and allowing auto-start in system settings.
- Checking **Settings → Advanced features → Permissions** and turning on **Resume syncing after reboot and unlock**.

## Network

Your phone needs to reach `api.telegram.org`. If it can't:

- turn on a system VPN; or
- under **Settings → Advanced features → Telegram network**, choose **Node only** or **Node first**, then **Built-in proxy** and import your own subscription or nodes (no VPN needed); or
- enter an HTTP CONNECT proxy you trust on the same page.

## FAQ

<details>
<summary><b>How do I see the progress of a new photo?</b></summary>

Open **Records** in the bottom bar and tap an entry to see when it was found, read, requested and confirmed, and the first send and resend times for each destination. While live sync runs, a sync notification stays in the status bar and can pause syncing.

</details>

<details>
<summary><b>How are large photos or videos sent, and how do I get them back?</b></summary>

Regular photos and videos keep their time order. Split archives are prepared separately and retain the original timestamp. A new photo can go out between two parts of a large video. Recordings yield between groups and keep their reply links. Requests already in progress finish first. Network outages and Telegram rate limits still apply.

Automatically. Files up to 49.5 MiB are sent whole; larger ones are packed into ZIP split archives (19 MiB per part), with no size limit. Go to **Records → Retrieve** and tap the download icon to download all parts and restore the original, or open the `.001` file with 7-Zip or ZArchiver yourself.

Parts can't be played in Telegram. Files between 20 MB and 49.5 MiB are sent whole, but retrieving them needs the enhanced channel. If you'd rather not set it up, turn on **Split large files so they can be retrieved** in Settings, and these files will be split too. To play larger videos directly in Telegram, switch **Large file sending** to hand them to the official Telegram app.

</details>

<details>
<summary><b>Why are some old photos held back?</b></summary>

Phones sometimes re-register old files as new. The app usually holds back re-registered items saved before you first turned on syncing, or at least a day earlier than their index time. The live sync log shows `MEDIA-REINDEX` with a count; send them through **Back up older photos** if you want them. Copies already confirmed at the same destination with the same name, saved time and content are skipped as `MEDIA-DUPLICATE`.

</details>

<details>
<summary><b>How many times is a file resent after a network loss or pause?</b></summary>

At most one first send plus one automatic resend per file and destination. Resent files and files caught up after resuming are marked "(resent)" after the time. If Telegram received a file but its receipt was lost, the chat may show two copies. After two uploads without confirmed delivery the log records `SEND-LIMIT`; if the original changed before resending it records `MEDIA-CHANGED`. Other files keep going.

</details>

<details>
<summary><b>Will my photo locations leak?</b></summary>

Location data inside the original file is sent as is. Send only to a private channel that only you can see.

</details>

## Privacy and security

- **Read-only promise**: the app only reads your gallery and recordings folder. It never edits or deletes any file on your phone, and never deletes or edits messages already sent to Telegram.
- The bot token and the enhanced connection's app ID and key are stored encrypted on the phone; the enhanced connection's local database is encrypted too. Proxy nodes and other settings stay on the phone and are never uploaded.
- Automatic system backups and device transfers exclude the token, proxy settings and database. A manually generated transfer code carries the primary token and one live destination. Transfer dialogs block screenshots.
- Photos only go to Telegram's official API (or a proxy you set up). There's no developer server and no analytics.
- When reporting a problem, hide your bot token, login codes, session identifiers and private files.

### Honestly: can Telegram see my photos?

Yes. Knowing this helps you decide which photos to back up:

- **Bot messages aren't end-to-end encrypted.** Photos are stored on Telegram's servers, like files in your Saved Messages, and Telegram can technically access them.
- **Other members of the destination chat can see them** and save them.
- **Anyone with your bot token can control the bot** and read files in its chats. If the token leaks, regenerate it in `@BotFather` right away.
- **TgPhotoLy itself can't see them.** There's no developer server, no analytics and no ads, and the source code is public for anyone to check.

So we recommend:

1. Use a private channel with **only you and the bot** in it.
2. Never share the token or post screenshots of it.
3. Screenshots often contain chats and login codes; untick **Screenshots** under Live forwarding if you don't need them, and consider skipping ID photos and private pictures.

## Known limitations

| Limitation | Details and workaround |
|---|---|
| Photos are sent as files | So Telegram doesn't compress them. They show as files with thumbnails rather than large in-chat images; tap to view the original. |
| Watermarked photos are not originals | With the watermark on, a re-saved photo is sent. Turn it off to send originals; photos already sent stay as they are. |
| Files over 49.5 MiB can't be previewed in Telegram | Bots can upload at most 50 MB at a time, so larger files are sent as 19 MiB ZIP parts. To play them directly, hand them to the official app under Advanced features. |
| Files between 20 MB and 49.5 MiB need the enhanced channel to be retrieved | They're sent whole, but bots can only download files up to 20 MB. You can also turn on **Split large files so they can be retrieved** in Settings; files sent after that are split and can be retrieved without the enhanced channel. |
| Very large files arrive in many parts | There is no size limit, but each GiB takes about 54 parts, which fills up the channel. Retrieving a file needs free space of about twice its size. |
| Backing up older photos takes time | Telegram limits bot sending speed: about one file every 3 seconds to channels and groups (about 1,200 an hour) and about one per second to private chats. Thousands of photos take hours; pause and resume at any time. |
| Some older files need the enhanced channel to be retrieved | Bots can't download files over 20 MB that earlier versions sent whole, and finding uploads from before this version also uses the enhanced channel. Native live photos come back as a still image and a short video; Telegram compressed the still. |
| Backup records don't move to a new phone | Backing up older photos on a new phone may duplicate ones sent before. Carrying records over is planned. |
| One-way backup | Deleting a photo on the phone doesn't delete it in Telegram, and deleting a message in Telegram doesn't touch the original. This is deliberate, to prevent accidental loss. |
| Telegram isn't a dedicated backup service | Telegram doesn't promise to keep files forever. Keep another copy of photos that really matter. |
| 64-bit ARM phones only | Almost every phone from recent years qualifies; a few entry-level phones run 32-bit systems. |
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
./gradlew assembleDebug      # debug build, package name ends in .preview and installs alongside the release
./gradlew assembleRelease    # release build, needs signing
```

Release signing: set the environment variable `TGPHOTOLY_SIGNING_DIR` to a local folder containing exactly one `.p12` certificate and a `signing.properties` file (with `storePassword`, `keyAlias` and `keyPassword`). Never put signing files in the repository.

Offline automated tests are described in [qa/README.md](qa/README.md) (in Chinese).

## License

TgPhotoLy is licensed under the [GNU General Public License v3.0](LICENSE). Third-party components, icons, fonts and the offline city data keep their own licenses — see the table in the [Chinese README](README.md#许可证), the [font licenses](app/src/main/assets/font-licenses/) and the [offline city data notice](app/src/main/assets/offline_cities_notice.txt). Offline city names come from Natural Earth (public domain).
