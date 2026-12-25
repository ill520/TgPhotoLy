package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentUris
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
import java.io.InputStream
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection

/** 超限文件分卷：普通照片优先、分卷按序续传且整件只算一次、标准解压器能还原原件。全程离线。 */
internal fun checkSplitArchive(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkSplitFormat(ctx)
    // 覆盖 3.5 GiB 以内所有卷数和旧版可能留下的任意断点。更大的卷数另行抽查。
    for (total in 2..225) for (per in listOf(1, 2, 3, 10)) {
        for (confirmed in 0 until total) {
            var first = confirmed + 1
            var groups = 0
            while (first <= total) {
                val range = volumeGroup(first, total, per)
                check(range.first == first && range.last <= total)
                check(range.count() in 1..per && (range.count() > 1 || per < 3 || total - confirmed == 1))
                first = range.last + 1
                groups++
            }
            check(groups == (total - confirmed + per - 1) / per)
        }
    }
    check(volumeGroup(1, 11, 10) == 1..9 && volumeGroup(10, 11, 10) == 10..11)
    check(volumeGroup(1, 4, 3) == 1..2 && volumeGroup(3, 4, 3) == 3..4)
    check(volumeGroupLabel(11..13, 13, 10).contains("2/2") && volumeGroupLabel(3..4, 4, 3).contains("2/2") &&
        volumeGroupLabel(4..5, 7, 3).contains("2/3") && volumeGroupLabel(6..7, 7, 3).contains("3/3"))
    // 官方接口限制整个请求 50 MiB，合成一条的几卷加起来也不能超过。
    for (volume in listOf(SplitArchive.RESTORABLE_VOLUME_BYTES, 19L * 1024 * 1024, SplitArchive.VOLUME_BYTES))
        check(volumesPerMessage(volume) * volume <= MAX_MEDIA_BYTES && MAX_MEDIA_BYTES < 50L * 1024 * 1024)
    check(volumesPerMessage(SplitArchive.RESTORABLE_VOLUME_BYTES) == 3 && volumesPerMessage(19L * 1024 * 1024) == 2 &&
        volumesPerMessage(SplitArchive.VOLUME_BYTES) == 1)
    output.putString("recording_group_layout", "PASS: 2–225 卷及旧版断点，续发无缺卷、无重叠、消息条数最少，每条不超过官方 50 MiB 上限")
    output.putString("split_archive_format", "PASS: stored ZIP volumes reassemble byte-identically with UTF-8 name, CRC guard rejects changed originals, captions")
    checkHugeArchive(output)

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456791"
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val prefix = "tg-split-archive-${UUID.randomUUID()}-"
    val seedName = prefix + "seed.jpg"
    val bigName = prefix + "large.jpg"
    val smallName = prefix + "after.jpg"
    val duringName = prefix + "during.jpg"
    val hiddenName = prefix + "hidden.jpg"
    val big = noiseJpeg(420, seed = 7)
    val small = noiseJpeg(16, seed = 9)
    val photos = mapOf(seedName to noiseJpeg(16, seed = 8), smallName to small, duringName to noiseJpeg(16, seed = 10))
    val releaseSeed = CountDownLatch(1)
    val releaseFirstVolume = CountDownLatch(1)
    // 测试中把数百 KB 的照片当作超限文件、分成 21 卷；正式运行默认为 49.5 MiB 门槛和 16 MiB 每卷。
    SplitArchive.threshold = 200L * 1024
    SplitArchive.volumeBytes = big.size / 20L
    check(big.size > SplitArchive.threshold && small.size < SplitArchive.threshold) { "样片大小不符：${big.size} / ${small.size}" }
    val volumeCount = SplitArchiveLayout(bigName, big.size.toLong(), 0, LocalDateTime.now()).count
    check(volumeCount == 21) { "样片应分成 21 卷：$volumeCount" }
    val names = (1..volumeCount).map { String.format(java.util.Locale.ROOT, "%s.zip.%03d", bigName, it) }
    val groups = listOf(names.subList(0, 10), names.subList(10, 19), names.subList(19, 21))
    val anchors = CopyOnWriteArrayList<Long?>()
    val nextId = java.util.concurrent.atomic.AtomicInteger(8501)
    // 最后一组传到末卷时连续断开两次。Telegram 没有收到，若算进最多两次的发送机会，后面就发不出去了。
    val brokenBodies = java.util.concurrent.atomic.AtomicInteger(2)

    val attempts = CopyOnWriteArrayList<String>()
    val arrived = CopyOnWriteArrayList<String>()
    val captions = ConcurrentHashMap<String, String>()
    val received = ConcurrentHashMap<String, ByteArray>()
    val rateLimited = AtomicBoolean(false)
    val lastRateLimited = AtomicBoolean(false)
    val awakeAtLast = AtomicBoolean(false)
    val firstMessage = java.util.concurrent.atomic.AtomicLong()
    val hiddenSize = small.size + MAX_MEDIA_BYTES + 1_000
    val hiddenGroups = CopyOnWriteArrayList<Int>()
    fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand(command)).use { it.readBytes().toString(Charsets.UTF_8) }
    interceptSplitReceipts("$hiddenName.zip.", { chunk ->
        if (chunk.size < 4096 && chunk.toString(Charsets.UTF_8).contains("filename=\"${names.last()}\"") &&
            brokenBodies.getAndDecrement() > 0) throw IOException("合成的上传中断")
    }) { method, body ->
        if (method == "sendMessage") {
            return@interceptSplitReceipts HttpURLConnection.HTTP_OK to
                """{"ok":true,"result":{"message_id":8500,"chat":{"id":$target,"type":"channel"},"date":1786041800,"text":"日期分割线"}}"""
        }
        val wire = body.toString(Charsets.ISO_8859_1)
        if (method == "sendMediaGroup" && "filename=\"$hiddenName.zip." in wire) {
            // 约 50 MB 的样片只核对卷名和卷数，不保存内容。
            val found = Regex("filename=\"([^\"]+)\"").findAll(wire).map { it.groupValues[1] }.toList()
            arrived.addAll(found)
            hiddenGroups.add(found.size)
            if (found.last().endsWith(".012")) awakeAtLast.set(shell("dumpsys power").contains("TgPhotoLy:live-upload"))
            val layout = SplitArchiveLayout(hiddenName, hiddenSize, 0, LocalDateTime.now())
            return@interceptSplitReceipts HttpURLConnection.HTTP_OK to JSONObject().put("ok", true).put("result",
                volumeGroupReceipt(found.map { it to layout.volumeLength(it.takeLast(3).toInt()) }, "组", target.toLong(),
                    nextId.getAndAdd(found.size))).toString()
        }
        if (method == "sendMediaGroup") {
            val (parts, reply) = parseRecordingGroup(wire, wire.substringBefore("\r\n").removePrefix("--"))
            val group = parts.map { it.name }
            check(group in groups) { "分卷组不符：$group" }
            attempts.add(group.first())
            // 等调度器看见新照片才给回执，不依赖模拟器扫描速度。
            if (group == groups[0]) check(releaseFirstVolume.await(45, TimeUnit.SECONDS))
            // 中间一组和最后一组第一次都模拟限流：恢复后不重发前面的组，也不能误判为原件已变化。
            if ((if (group == groups[1]) rateLimited else lastRateLimited).takeIf { group != groups[0] }?.compareAndSet(false, true) == true) {
                return@interceptSplitReceipts 429 to
                    """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 1","parameters":{"retry_after":1}}"""
            }
            val firstId = nextId.getAndAdd(parts.size)
            anchors.add(reply?.getLong("message_id"))
            if (group == groups[0]) firstMessage.set(firstId.toLong())
            for (part in parts) {
                captions[part.name] = part.caption
                received[part.name] = part.bytes
            }
            arrived.addAll(group)
            return@interceptSplitReceipts HttpURLConnection.HTTP_OK to JSONObject().put("ok", true).put("result",
                volumeGroupReceipt(parts.map { it.name to it.bytes.size.toLong() }, parts.first().caption, target.toLong(), firstId)).toString()
        }
        check(method == "sendDocument") { "收到未预期的请求 $method" }
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        check(wire.contains("name=\"chat_id\"\r\n\r\n$target\r\n"))
        val name = String(wire.substringAfter("filename=\"").substringBefore('"').toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
            .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val document = wire.substringAfter("filename=\"").substringAfter("\r\n\r\n")
            .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
        attempts.add(name)
        if (name == seedName) check(releaseSeed.await(45, TimeUnit.SECONDS))
        check(name in photos) { "分卷不能单独发送，或收到未登记的测试媒体 $name" }
        captions[name] = caption
        received[name] = document
        arrived.add(name)
        HttpURLConnection.HTTP_OK to JSONObject(TelegramReceiptFixtures.document(nextId.getAndIncrement(), target.toLong())).apply {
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
        releaseSeed.countDown()
        releaseFirstVolume.countDown()
        SplitArchive.load(ctx)
        SyncService.wakeWindowMs = 15 * 60_000L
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

        fun publish(name: String, bytes: ByteArray): Long {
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
            return ContentUris.parseId(row)
        }
        SyncDbHelper(ctx).use { store ->
            fun awaitQueued(name: String, row: Long) {
                await("$name 已入队并过写入防抖期", 15_000) {
                    store.readableDatabase.rawQuery("""SELECT discovered FROM live_send_queue
                        WHERE row_id=? AND channel_key=? AND attempts=0 AND skipped=0""",
                        arrayOf(row.toString(), telegramChannelKey(target))).use {
                        it.moveToFirst() && System.currentTimeMillis() - it.getLong(0) >= LIVE_IMAGE_QUIET_MS
                    }
                }
            }
            // 先占住同一目标，让先保存的大图和稍后保存的小图同时具备发送条件。
            publish(seedName, photos.getValue(seedName))
            await("首张照片等待回执") { seedName in attempts }
            awaitQueued(bigName, publish(bigName, big))
            awaitQueued(smallName, publish(smallName, small))
            releaseSeed.countDown()
            await("首组等待回执") { names.first() in attempts }
            check(arrived.toList() == listOf(seedName, smallName)) { "大图挡住了后来的小图：$attempts" }
            // 首组已发送，新的普通照片应先于第 2 组的首次尝试，而非仅在限流后插入。
            awaitQueued(duringName, publish(duringName, photos.getValue(duringName)))
            releaseFirstVolume.countDown()
        }
        await("普通照片与分卷全部送达", 300_000) {
            arrived.size == volumeCount + photos.size && SyncService.snapshot.uploaded == photos.size + 1
        }
        val firstFour = listOf(seedName, smallName, names.first(), duringName)
        check(attempts.take(4) == firstFour) { "分卷未给新照片让行：$attempts" }
        check(arrived.toList() == listOf(seedName, smallName) + groups[0] + duringName + groups[1] + groups[2]) { "送达顺序不符：$arrived" }
        check(anchors.toList() == listOf(null, firstMessage.get(), firstMessage.get())) { "后面的组应引用第一组首条消息：$anchors" }
        check(brokenBodies.get() <= 0) { "没有模拟到上传中断" }
        check(SyncService.snapshot.failed == 0)
        // 原件逐字节还原。
        val joined = ByteArrayOutputStream().apply { names.forEach { write(received.getValue(it)) } }.toByteArray()
        ZipInputStream(ByteArrayInputStream(joined)).use { zip ->
            val entry = checkNotNull(zip.nextEntry)
            check(entry.name == bigName) { "压缩包内文件名不符：${entry.name}" }
            check(zip.readBytes().contentEquals(big)) { "解压内容与原件不同" }
            check(zip.nextEntry == null)
        }
        groups.forEachIndexed { i, group ->
            val caption = captions.getValue(group.first())
            check(caption.contains("第 ${i + 1}/3 组") && caption.contains("共 $volumeCount 卷")) { "分卷组配文缺少标记：$caption" }
            check(caption.contains("7-Zip") == (i == 0)) { "只有第一组说明解压方法：$caption" }
        }
        names.forEach { name ->
            check(received.getValue(name).size <= SplitArchive.volumeBytes)
        }
        photos.forEach { (name, bytes) ->
            check(!captions.getValue(name).contains("分卷") && received.getValue(name).contentEquals(bytes))
        }
        SyncDbHelper(ctx).use { store ->
            // 送达的每一卷和单张照片都留下取回凭证，校验值来自原件。
            val saved = store.restorableCloudFiles().associateBy { it.target.name }
            check(saved.keys == photos.keys + bigName) { "取回凭证不符：${saved.keys}" }
            val volumes = saved.getValue(bigName)
            check(volumes.target.form == CloudForm.VOLUMES && volumes.target.size == big.size.toLong() &&
                volumes.target.crc == CRC32().apply { update(big) }.value)
            check(store.cloudParts(volumes.id).map { it.index } == (1..volumeCount).toList())
            photos.forEach { (name, bytes) ->
                check(saved.getValue(name).target.crc == CRC32().apply { update(bytes) }.value)
            }
            check(store.readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_delivery", null).use {
                it.moveToFirst() && it.getInt(0) == 0
            })
        }
        check(ctx.cacheDir.listFiles().orEmpty().none { it.name.startsWith("split-") }) { "分卷暂存文件未清理" }
        check(ctx.getSharedPreferences("split_archive_progress", Context.MODE_PRIVATE).all.isEmpty()) { "分卷进度未清除" }
        output.putString("split_archive_delivered", "PASS: 同目标小图先于大图，首组途中新增照片先于第 2 组，$volumeCount 卷合成 3 条文件组消息按序送达且仅计一件，后组引用首组，原件逐字节还原，暂存和进度已清理")

        check(attempts.count { it == groups[0].first() } == 1) { "限流恢复后重发了第 1 组：$attempts" }
        check(attempts.count { it == groups[1].first() } == 2) { "第 2 组应在限流后重发一次：$attempts" }
        check(attempts.count { it == groups[2].first() } == 2) { "最后一组应在限流后重发一次：$attempts" }
        SyncDbHelper(ctx).use { store ->
            val actual = java.security.MessageDigest.getInstance("SHA-256").apply { update(big) }.hexDigest()
            check(store.readableDatabase.rawQuery("SELECT COUNT(*) FROM live_send_queue WHERE content_digest=?", arrayOf(actual))
                .use { it.moveToFirst() && it.getInt(0) == 1 }) { "分卷文件登记的校验值不是原件内容的校验值" }
        }
        output.putString("split_archive_resume", "PASS: 第 2 组遇限流后只重发本组，最后一组连续两次中途断开和一次限流后仍送达，校验值来自原件")

        // 登记大小没有触发分卷，实际读取时才发现超过单次上限：应自动改为分卷，而不是跳过。
        SplitArchive.threshold = Long.MAX_VALUE
        SplitArchive.volumeBytes = hiddenSize / 11
        // 每次防休眠缩到 25 秒，两组之间按频道配额至少隔 30 秒：发到最后一组时仍持有，说明途中续了期。
        SyncService.wakeWindowMs = 25_000L
        val hidden = small + ByteArray((MAX_MEDIA_BYTES + 1_000).toInt())
        val before = arrived.size
        Thread.sleep(1_100)
        publish(hiddenName, hidden)
        await("登记大小偏小的文件改为分卷", 120_000) { SyncService.snapshot.uploaded == photos.size + 2 }
        check(arrived.drop(before) == (1..12).map { String.format(java.util.Locale.ROOT, "%s.zip.%03d", hiddenName, it) }) {
            "分卷不符：${arrived.drop(before)}"
        }
        check(hiddenGroups.toList() == listOf(10, 2)) { "分组不符：$hiddenGroups" }
        SyncDbHelper(ctx).use { store ->
            val actual = java.security.MessageDigest.getInstance("SHA-256").apply { update(hidden) }.hexDigest()
            check(store.readableDatabase.rawQuery("SELECT COUNT(*) FROM live_send_queue WHERE content_digest=?", arrayOf(actual))
                .use { it.moveToFirst() && it.getInt(0) == 1 }) { "改为分卷后校验值没有从头计算" }
        }
        check(awakeAtLast.get()) { "发送后面的分卷时防休眠已失效" }
        output.putString("split_archive_fallback", "PASS: 登记大小偏小、实际超过单次上限的文件自动改为分卷，没有跳过，校验值正确，发送期间持续防休眠")
    }
}

/** 4.2 GiB 的合成原件：逐卷写出后直接接到解压端，不落盘，核对大小和校验值。 */
private fun checkHugeArchive(output: Bundle) {
    val size = 4_509_715_661L
    val pattern = ByteArray(1024 * 1024).also { Random(11).nextBytes(it) }
    fun source() = object : InputStream() {
        private var position = 0L
        override fun read(): Int = if (position >= size) -1 else pattern[(position++ % pattern.size).toInt()].toInt() and 0xff
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val from = (position % pattern.size).toInt()
            val count = minOf(len.toLong(), size - position, (pattern.size - from).toLong()).toInt()
            System.arraycopy(pattern, from, buffer, off, count)
            position += count
            return count
        }
    }
    fun checksum(input: InputStream): Pair<Long, Long> {
        val crc = CRC32()
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return total to crc.value
            crc.update(buffer, 0, count)
            total += count
        }
    }
    val expected = checksum(source())
    check(expected.first == size)
    val layout = SplitArchiveLayout("超大 视频.mp4", size, expected.second, LocalDateTime.of(2026, 12, 23, 9, 30))
    check(layout.count == 269 && (1..layout.count).sumOf(layout::volumeLength) == layout.total) { "卷数不符：${layout.count}" }
    var failure: Throwable? = null
    java.io.PipedInputStream(1024 * 1024).use { joined ->
        val pipe = java.io.PipedOutputStream(joined)
        val worker = Thread {
            try {
                pipe.use { out ->
                    val writer = SplitArchiveWriter(layout, source()) {}
                    (1..layout.count).forEach { writer.write(it, out) }
                }
            } catch (error: Throwable) { failure = error }
        }.apply { start() }
        ZipInputStream(joined).use { zip ->
            val entry = checkNotNull(zip.nextEntry)
            check(entry.name == "超大 视频.mp4" && entry.size == size) { "超过 4 GiB 的大小没有正确记录：${entry.size}" }
            check(checksum(zip) == expected) { "超过 4 GiB 的原件还原后不一致" }
            check(zip.nextEntry == null)
            while (joined.read() >= 0) Unit
        }
        worker.join()
    }
    failure?.let { throw it }
    // 命名与分组超过 999 卷时仍连续。
    val enormous = SplitArchiveLayout("VID.mp4", 100L * 1024 * 1024 * 1024, 1, LocalDateTime.of(2026, 12, 23, 9, 30))
    check(enormous.count == 6401 && enormous.volumeName(1000) == "VID.mp4.zip.1000")
    var first = 1
    while (first <= enormous.count) first = volumeGroup(first, enormous.count, enormous.perMessage).last + 1
    check(first == enormous.count + 1)
    output.putString("split_archive_unlimited", "PASS: 4.2 GiB 合成原件按 Zip64 分 269 卷，流式还原后大小和校验值一致；100 GiB 的布局、命名和分组连续")
}

private fun checkSplitFormat(context: Context) {
    // 门槛与上限。没有设置过时，49.5 MiB 以内整个发送；打开「便于取回」后超过 20 MB 就切卷。
    context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE).edit().remove("restorable_volumes").commit()
    SplitArchive.load(context)
    check(!SplitArchive.restorable(context) && !SplitArchive.needed(20_000_001))
    check(!SplitArchive.needed(MAX_MEDIA_BYTES) && SplitArchive.needed(MAX_MEDIA_BYTES + 1))
    check(SplitArchive.volumeBytes == SplitArchive.RESTORABLE_VOLUME_BYTES)
    SplitArchive.setRestorable(context, true)
    check(SplitArchive.restorable(context) && !SplitArchive.needed(20_000_000) && SplitArchive.needed(20_000_001))
    check(SplitArchiveLayout("VID.mp4", SplitArchive.ZIP32_BYTES, 1, LocalDateTime.of(2026, 12, 16, 9, 30)).count == 225)
    SplitArchive.setRestorable(context, false)
    check(!SplitArchive.needed(MAX_MEDIA_BYTES) && SplitArchive.needed(MAX_MEDIA_BYTES + 1))
    val largest = SplitArchiveLayout("VID.mp4", SplitArchive.ZIP32_BYTES, 0xfedcba98L, LocalDateTime.of(2026, 12, 16, 9, 30))
    check(largest.count == 225) { "3.5 GiB 应分成 225 卷：${largest.count}" }
    val legacy = SplitArchiveLayout("VID.mp4", SplitArchive.ZIP32_BYTES, 1, LocalDateTime.of(2026, 12, 16, 9, 30), SplitArchive.VOLUME_BYTES)
    check(legacy.count == 75) { "旧版断点应按 75 卷续发：${legacy.count}" }
    val sizeField = (18..21).fold(0L) { value, i -> value or ((largest.header[i].toLong() and 0xff) shl (8 * (i - 18))) }
    check(sizeField == SplitArchive.ZIP32_BYTES) { "大文件的 ZIP 大小字段不符" }

    // 中文文件名、按卷写出、拼接后标准解压。
    val name = "测试 照片.jpg"
    val bytes = ByteArray(300_001).also { Random(3).nextBytes(it) }
    val crc = CRC32().apply { update(bytes) }.value
    SplitArchive.volumeBytes = 64L * 1024
    try {
        // 小文件强制使用 Zip64，用系统解压器核对目录部分也能读。
        val wide = SplitArchiveLayout(name, bytes.size.toLong(), crc, LocalDateTime.of(2026, 12, 16, 9, 30, 15), zip64 = true)
        val wideFile = File(context.cacheDir, "split-zip64-check.zip")
        try {
            wideFile.outputStream().use { out ->
                val writer = SplitArchiveWriter(wide, ByteArrayInputStream(bytes)) {}
                (1..wide.count).forEach { writer.write(it, out) }
            }
            check(wideFile.length() == wide.total)
            ZipFile(wideFile).use { zip ->
                val entry = checkNotNull(zip.getEntry(name))
                check(zip.size() == 1 && entry.crc == crc && entry.size == bytes.size.toLong())
                check(zip.getInputStream(entry).use { it.readBytes() }.contentEquals(bytes))
            }
        } finally {
            wideFile.delete()
        }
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
        SplitArchive.setRestorable(context, false)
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

private fun interceptSplitReceipts(skipBody: String, onWrite: (ByteArray) -> Unit, reply: (String, ByteArrayOutputStream) -> Pair<Int, String>) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = object : ByteArrayOutputStream() {
                        private var skipping = false
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            onWrite(if (off == 0 && len == b.size) b else ByteArray(len.coerceAtMost(4096)))
                            // 一组有几十 MB，全放进内存会超过模拟器的上限。这份样片只留文件头。
                            if (len < 4096 && !skipping) skipping = String(b, off, len, Charsets.UTF_8).contains(skipBody)
                            if (!skipping || len < 4096) super.write(b, off, len)
                        }
                    }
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
