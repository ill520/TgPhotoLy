package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.time.LocalDateTime
import java.util.Random
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection

/** 超限文件分卷：标准解压器能还原原件、各卷按顺序送达且整件只算一次、限流中断后从下一卷继续。全程离线。 */
internal fun checkSplitArchive(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkSplitFormat(ctx)
    // 覆盖 3.5 GiB 上限内所有卷数和旧版可能留下的任意断点。
    for (total in 2..189) {
        for (confirmed in 0 until total) {
            var first = confirmed + 1
            var groups = 0
            while (first <= total) {
                val range = recordingGroup(first, total)
                check(range.first == first && range.last <= total)
                check(range.count() in 2..10 || total - confirmed == 1)
                first = range.last + 1
                groups++
            }
            check(groups == (total - confirmed + 9) / 10)
        }
    }
    check(recordingGroup(1, 11) == 1..9 && recordingGroup(10, 11) == 10..11)
    check(recordingGroupLabel(11..13, 13).contains("2/2"))
    output.putString("recording_group_layout", "PASS: 2–189 卷及旧版断点，续发无缺卷、无重叠、组数最少")
    output.putString("split_archive_format", "PASS: stored ZIP volumes reassemble byte-identically with UTF-8 name, CRC guard rejects changed originals, 3.5 GiB cap, captions")

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456791"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val prefix = "tg-split-archive-${UUID.randomUUID()}-"
    val bigName = prefix + "large.jpg"
    val smallName = prefix + "after.jpg"
    val big = noiseJpeg(420, seed = 7)
    val small = noiseJpeg(16, seed = 9)
    // 测试中把数百 KB 的照片当作超限文件、每卷 96 KB；正式运行为 20 MB 门槛和 19 MiB 每卷。
    SplitArchive.threshold = 200L * 1024
    SplitArchive.volumeBytes = 96L * 1024
    check(big.size > SplitArchive.threshold && small.size < SplitArchive.threshold) { "样片大小不符：${big.size} / ${small.size}" }
    val volumeCount = SplitArchiveLayout(bigName, big.size.toLong(), 0, LocalDateTime.now()).count
    check(volumeCount >= 3) { "样片应分成至少 3 卷：$volumeCount" }

    val attempts = CopyOnWriteArrayList<String>()
    val arrived = CopyOnWriteArrayList<String>()
    val captions = ConcurrentHashMap<String, String>()
    val received = ConcurrentHashMap<String, ByteArray>()
    val rateLimited = AtomicBoolean(false)
    interceptSplitReceipts { method, body ->
        if (method == "sendMessage") {
            return@interceptSplitReceipts HttpURLConnection.HTTP_OK to
                """{"ok":true,"result":{"message_id":8500,"chat":{"id":$target,"type":"channel"},"date":1786041800,"text":"日期分割线"}}"""
        }
        check(method == "sendDocument") { "收到未预期的请求 $method" }
        val wire = body.toString(Charsets.ISO_8859_1)
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
        val name = String(wire.substringAfter("filename=\"").substringBefore('"').toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
            .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val document = wire.substringAfter("filename=\"").substringAfter("\r\n\r\n")
            .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
        attempts.add(name)
        // 第 2 卷第一次上传时模拟 Telegram 限流 1 秒，核对恢复后不重发第 1 卷。
        if (name == "$bigName.zip.002" && rateLimited.compareAndSet(false, true)) {
            return@interceptSplitReceipts 429 to
                """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 1","parameters":{"retry_after":1}}"""
        }
        check(name == smallName || name.startsWith("$bigName.zip.")) { "收到未登记的测试媒体 $name" }
        captions[name] = caption
        received[name] = document
        arrived.add(name)
        HttpURLConnection.HTTP_OK to JSONObject(TelegramReceiptFixtures.document(8501 + arrived.size, target.toLong())).apply {
            getJSONObject("result").getJSONObject("document")
                .put("file_name", name).put("file_id", "id-$name").put("mime_type", "application/octet-stream").put("file_size", document.size)
        }.toString()
    }

    val rows = mutableListOf<SyntheticPhotoRow>()
    val resolver = ctx.contentResolver
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${SyncService.snapshot.queueHeadReason} / $attempts"
            }
            Thread.sleep(50)
        }
    }
    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    Closeable {
        SplitArchive.load(ctx)
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        try {
            rows.forEach { it.remove(test) }
        } finally {
            RealtimePhotoSources.save(ctx, previousSources)
        }
    }.use {
        ctx.startForegroundService(intent)
        await("实时相册监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
        // 保持系统断网，只给进程内假连接放行。
        SyncService::class.java.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
            .set(service, lazyOf(TelegramConnectionRetry({})))

        fun publish(name: String, bytes: ByteArray) {
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            rows.add(SyntheticPhotoRow(row, name, "DCIM/Camera/"))
            checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes) }
            check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        }
        publish(bigName, big)
        Thread.sleep(1_100)
        publish(smallName, small)
        await("分卷与后续照片全部送达", 120_000) {
            arrived.size == volumeCount + 1 && SyncService.snapshot.uploaded == 2
        }
        val names = (1..volumeCount).map { String.format(java.util.Locale.ROOT, "%s.zip.%03d", bigName, it) }
        check(arrived.toList() == names + smallName) { "送达顺序不符：$arrived" }
        check(SyncService.snapshot.failed == 0)
        // 原件逐字节还原。
        val joined = ByteArrayOutputStream().apply { names.forEach { write(received.getValue(it)) } }.toByteArray()
        ZipInputStream(ByteArrayInputStream(joined)).use { zip ->
            val entry = checkNotNull(zip.nextEntry)
            check(entry.name == bigName) { "压缩包内文件名不符：${entry.name}" }
            check(zip.readBytes().contentEquals(big)) { "解压内容与原件不同" }
            check(zip.nextEntry == null)
        }
        names.forEachIndexed { i, name ->
            val caption = captions.getValue(name)
            check(caption.contains("（分卷 ${i + 1}/$volumeCount）")) { "分卷配文缺少标记：$caption" }
            check(caption.contains("7-Zip") == (i == 0)) { "只有第 1 卷说明解压方法：$caption" }
            check(received.getValue(name).size <= SplitArchive.volumeBytes)
        }
        check(!captions.getValue(smallName).contains("分卷"))
        SyncDbHelper(ctx).use { store ->
            // 送达的每一卷和单张照片都留下取回凭证，校验值来自原件。
            val saved = store.restorableCloudFiles().associateBy { it.target.name }
            check(saved.keys == setOf(bigName, smallName)) { "取回凭证不符：${saved.keys}" }
            val volumes = saved.getValue(bigName)
            check(volumes.target.form == CloudForm.VOLUMES && volumes.target.size == big.size.toLong() &&
                volumes.target.crc == CRC32().apply { update(big) }.value)
            check(store.cloudParts(volumes.id).map { it.file.fileId } == names.map { "id-$it" })
            check(saved.getValue(smallName).target.crc == CRC32().apply { update(small) }.value)
            check(store.readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_delivery", null).use {
                it.moveToFirst() && it.getInt(0) == 0
            })
        }
        check(ctx.cacheDir.listFiles().orEmpty().none { it.name.startsWith("split-") }) { "分卷暂存文件未清理" }
        check(ctx.getSharedPreferences("split_archive_progress", Context.MODE_PRIVATE).all.isEmpty()) { "分卷进度未清除" }
        output.putString("split_archive_delivered", "PASS: $volumeCount volumes delivered in order before the later photo, counted as one upload, reassembled byte-identically, temporary files and progress cleared")

        check(attempts.count { it == names[0] } == 1) { "限流恢复后重发了第 1 卷：$attempts" }
        check(attempts.count { it == names[1] } == 2) { "第 2 卷应在限流后重发一次：$attempts" }
        output.putString("split_archive_resume", "PASS: after a Telegram 429 on volume 2 the upload resumed from volume 2 without resending volume 1")
    }
}

private fun checkSplitFormat(context: Context) {
    // 门槛与上限。默认按机器人能下载的大小切卷，关闭「便于取回」后恢复旧规则。
    check(SplitArchive.restorable(context) && !SplitArchive.needed(20_000_000) && SplitArchive.needed(20_000_001))
    check(SplitArchiveLayout("VID.mp4", SplitArchive.MAX_ORIGINAL_BYTES, 1, LocalDateTime.of(2026, 12, 16, 9, 30)).count == 189)
    SplitArchive.setRestorable(context, false)
    check(!SplitArchive.needed(MAX_MEDIA_BYTES) && SplitArchive.needed(MAX_MEDIA_BYTES + 1))
    check(!SplitArchive.tooLarge(SplitArchive.MAX_ORIGINAL_BYTES) && SplitArchive.tooLarge(SplitArchive.MAX_ORIGINAL_BYTES + 1))
    val largest = SplitArchiveLayout("VID.mp4", SplitArchive.MAX_ORIGINAL_BYTES, 0xfedcba98L, LocalDateTime.of(2026, 12, 16, 9, 30))
    check(largest.count == 75) { "3.5 GiB 应分成 75 卷：${largest.count}" }
    val sizeField = (18..21).fold(0L) { value, i -> value or ((largest.header[i].toLong() and 0xff) shl (8 * (i - 18))) }
    check(sizeField == SplitArchive.MAX_ORIGINAL_BYTES) { "大文件的 ZIP 大小字段不符" }

    // 中文文件名、按卷写出、拼接后标准解压。
    val name = "测试 照片.jpg"
    val bytes = ByteArray(300_001).also { Random(3).nextBytes(it) }
    val crc = CRC32().apply { update(bytes) }.value
    SplitArchive.volumeBytes = 64L * 1024
    try {
        val layout = SplitArchiveLayout(name, bytes.size.toLong(), crc, LocalDateTime.of(2026, 12, 16, 9, 30, 15))
        check(layout.count == ((layout.total + 65535) / 65536).toInt())
        check(layout.volumeName(1) == "$name.zip.001" && layout.volumeName(layout.count).endsWith(".zip.%03d".format(layout.count)))
        val writer = SplitArchiveWriter(layout, ByteArrayInputStream(bytes)) {}
        val volumes = (1..layout.count).map { index ->
            ByteArrayOutputStream().also { writer.write(index, it) }.toByteArray().also {
                check(it.size.toLong() == layout.volumeLength(index) && it.size <= 65536)
            }
        }
        val joined = ByteArrayOutputStream().apply { volumes.forEach { write(it) } }.toByteArray()
        check(joined.size.toLong() == layout.total)
        ZipInputStream(ByteArrayInputStream(joined)).use { zip ->
            val entry = checkNotNull(zip.nextEntry)
            check(entry.name == name && zip.readBytes().contentEquals(bytes))
        }
        val file = File(context.cacheDir, "split-format-check.zip")
        try {
            file.writeBytes(joined)
            ZipFile(file).use { zip ->
                val entry = checkNotNull(zip.getEntry(name))
                check(entry.crc == crc && entry.size == bytes.size.toLong() && entry.method == java.util.zip.ZipEntry.STORED)
                check(zip.getInputStream(entry).use { it.readBytes() }.contentEquals(bytes))
            }
        } finally {
            file.delete()
        }

        // 原件在两遍读取之间变化：拒绝写出中央目录。
        val changed = bytes.copyOf().also { it[150_000] = (it[150_000] + 1).toByte() }
        fun rejects(input: ByteArray): Boolean = try {
            val again = SplitArchiveWriter(layout, ByteArrayInputStream(input)) {}
            (1..layout.count).forEach { again.write(it, ByteArrayOutputStream()) }
            false
        } catch (failure: MediaFailure) {
            failure.code == "MEDIA-CHANGED"
        }
        check(rejects(changed)) { "内容变化未被拒绝" }
        check(rejects(bytes + byteArrayOf(1))) { "文件变长未被拒绝" }
        check(rejects(bytes.copyOf(bytes.size - 1))) { "文件变短未被拒绝" }
    } finally {
        SplitArchive.setRestorable(context, true)
    }

    // 配文。
    val time = LocalDateTime.of(2026, 12, 16, 9, 30)
    val first = formatMediaCaption(time, volume = SplitVolume(1, 3))
    check(first.startsWith("2026-12-16 09:30:00（分卷 1/3）\n") && first.contains("7-Zip") && first.contains("3 卷")) { first }
    check(formatMediaCaption(time, resend = true, volume = SplitVolume(2, 3)) == "2026-12-16 09:30:00（补）（分卷 2/3）")
    check(formatMediaCaption(time) == "2026-12-16 09:30:00")
}

private fun noiseJpeg(side: Int, seed: Long): ByteArray = ByteArrayOutputStream().use { stream ->
    val random = Random(seed)
    val image = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
    try {
        val pixels = IntArray(side * side) { 0xff000000.toInt() or random.nextInt(0x1000000) }
        image.setPixels(pixels, 0, side, 0, 0, side, side)
        check(image.compress(Bitmap.CompressFormat.JPEG, 100, stream))
        stream.toByteArray()
    } finally {
        image.recycle()
    }
}

private fun interceptSplitReceipts(reply: (String, ByteArrayOutputStream) -> Pair<Int, String>) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()
                    private val response by lazy { reply(url.path.substringAfterLast('/'), request) }

                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): ByteArrayOutputStream = request
                    override fun getResponseCode() = response.first
                    override fun getInputStream() =
                        if (response.first in 200..299) response.second.byteInputStream() else throw IOException("HTTP ${response.first}")
                    override fun getErrorStream() = response.second.byteInputStream()
                }
            }
        }
    }
}
