package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLDecoder
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.time.LocalDateTime
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import javax.net.ssl.HttpsURLConnection

private const val CLOUD_TOKEN = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
private const val CLOUD_CHAT = -1000123456791L

/** 从 Telegram 取回：凭证升级、16 MiB 真实分卷还原、断点、限流、超限、校验、补录和日志页。全程离线，服务器为进程内假实现。 */
internal fun checkCloudRestore(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    RecoveryTestContext(ctx).let { isolated ->
        try { checkCloudLedger(isolated) } finally { isolated.cleanUp() }
    }
    RecoveryTestContext(ctx).let { isolated ->
        try { checkLogQuery(isolated, output) } finally { isolated.cleanUp() }
    }
    output.putString("cloud_ledger", "PASS: 23→26 只新增三张表且旧记录保留，凭证逐卷累积，内容变化时重新记录")

    check(ForwardingRoutes.saveBotToken(ctx, CLOUD_TOKEN, history = false))
    val server = FakeFileServer().apply { install() }
    val work = File(ctx.cacheDir, "cloud-fixture").apply { deleteRecursively(); mkdirs() }
    try {
        checkLegacySave(work, output)
        checkVolumes(ctx, server, work, output)
        checkSingles(ctx, server, work, output)
        checkScan(ctx, output)
        checkRestoredNotScanned(ctx, output)
        checkCloudScreen(test, server, output)
    } finally {
        EnhancedArchive.current = EditionFeatures.archive
        work.deleteRecursively()
        removeRestored(ctx)
    }
}

private fun checkLegacySave(work: File, output: Bundle) {
    val folder = File(work, "legacy").apply { check(mkdir()) }
    val hidden = File(folder, ".test.jpg.part").apply { writeText("old") }
    val existing = File(folder, "test.jpg")
    val saved = RestoredMedia.saveLegacyFile(folder, "test.jpg", 0) {
        existing.writeText("existing")
        it.write(42)
    }
    check(saved.name == "test (1).jpg" && saved.readBytes().contentEquals(byteArrayOf(42)))
    val error = failure {
        RestoredMedia.saveLegacyFile(folder, "failed.jpg", 0) { throw CloudFailure(R.string.cloud_error_storage) }
    }
    check(error.text == R.string.cloud_error_storage && folder.listFiles()?.size == 3)
    check(hidden.readText() == "old" && existing.readText() == "existing")
    output.putString("cloud_legacy_save", "PASS: 旧版保存保留已有隐藏文件和写入期间出现的同名文件，失败无残留")
}

private fun checkCloudLedger(isolated: RecoveryTestContext) {
    fun target(crc: Long, parts: Int = 3, id: String = "img_1") =
        CloudTarget(id, "channel-a", 7, "a.mp4", 100, crc, CloudForm.VOLUMES, parts, 1_000)
    SyncDbHelper(isolated).use { db ->
        db.markRecord("img_old", "old.jpg", "ok", "", LogMediaScope.HISTORY)
        db.writableDatabase.apply {
            execSQL("DROP TABLE cloud_parts")
            execSQL("DROP TABLE cloud_files")
            version = 23
        }
    }
    SyncDbHelper(isolated).use { db ->
        check(db.writableDatabase.version == 26)
        check(db.getSyncLog(LogMediaScope.HISTORY).single().fileName == "old.jpg")
        check(db.restorableCloudCount() == 0)
        val id = db.saveCloudParts(target(5), 1, listOf(StoredFile("f1", 11, 40, StoredFile.DOCUMENT)))
        check(!checkNotNull(db.cloudFile(id)).complete && db.restorableCloudCount() == 0)
        check(db.saveCloudParts(target(5), 2, listOf(StoredFile("f2", 12, 40, StoredFile.DOCUMENT),
            StoredFile("f3", 13, 20, StoredFile.DOCUMENT))) == id)
        val full = checkNotNull(db.cloudFile(id))
        check(full.complete && full.bytes == 100L && full.largestPart == 40L && db.restorableCloudCount() == 1)
        db.markCloudRestored(full, "content://x/1")
        check(db.restorableCloudFiles().isEmpty() && db.cloudFilesFor(listOf("img_1")).getValue("img_1").restoredAt != null)
        // 原件内容变化后重新发送：旧卷不能和新卷拼在一起，取回标记也要清除。
        check(db.saveCloudParts(target(6), 1, listOf(StoredFile("n1", 21, 40, StoredFile.DOCUMENT))) == id)
        check(checkNotNull(db.cloudFile(id)).let { it.storedParts == 1 && it.restoredAt == null })
        // 空回执和无效机器人编号不写入，也不抛出异常。
        db.noteCloudParts(target(6), 2, emptyList())
        check(checkNotNull(db.cloudFile(id)).storedParts == 1)
    }
}

/** 搜索、筛选、统计、取回清单和导出，直接对数据库核对。 */
private fun checkLogQuery(isolated: RecoveryTestContext, output: Bundle) {
    val day = 86_400_000L
    val base = 1_700_000_000_000L
    SyncDbHelper(isolated).use { db ->
        fun log(id: String, name: String?, status: String, at: Long, detail: String = "") =
            db.writableDatabase.insertOrThrow("sync_log", null, ContentValues().apply {
                put("media_id", id); put("file_name", name); put("status", status); put("detail", detail)
                put("updated_at", at); put("log_scope", LogMediaScope.REALTIME.storedValue)
            })
        log("img_1", "海边 100%_a.JPG", "ok", base)
        log("vid_2", "海边.mp4", "ok", base + day)
        log("rec:3", "会议.m4a", "skip", base + 2 * day)
        log("tg:c:4", "找回.MOV", "ok", base + 3 * day)
        log("img_5", "=1+1\"x.png", "fail", base + 4 * day, "[TG-403]")
        log("img_6", null, "fail", base + 5 * day)
        log("img_7", "123456789:SecretSecretSecretSecret.jpg", "ok", base + 5 * day)
        fun ids(query: LogQuery, status: String? = null) =
            db.getSyncLog(LogMediaScope.REALTIME, status, 0, 50, query).map { it.mediaId }
        check(ids(LogQuery("海边")) == listOf("vid_2", "img_1") && ids(LogQuery("100%_A.jpg")) == listOf("img_1"))
        check(ids(LogQuery("' OR 1=1 --")).isEmpty() && ids(LogQuery("%")) == listOf("img_1") && ids(LogQuery("  ")).size == 7)
        check(ids(LogQuery(kind = LogKind.VIDEO)) == listOf("tg:c:4", "vid_2") && ids(LogQuery(kind = LogKind.AUDIO)) == listOf("rec:3"))
        check(ids(LogQuery(from = base + day, until = base + 3 * day)) == listOf("rec:3", "vid_2"))
        check(ids(LogQuery("海", LogKind.IMAGE), "ok") == listOf("img_1") && ids(LogQuery(), "fail").size == 2)
        check(db.logCounts(LogMediaScope.REALTIME) == LogCounts(4, 2, 1, 7))
        check(db.logCounts(LogMediaScope.REALTIME, LogQuery("海边")) == LogCounts(2, 0, 0, 2))
        check(db.logCounts(LogMediaScope.HISTORY) == LogCounts())

        val limit = SplitArchive.DOWNLOAD_LIMIT_BYTES
        fun cloud(id: String, channel: String, savedAt: Long, sizes: List<Long>, parts: Int = sizes.size, name: String = "$id.jpg") =
            db.saveCloudParts(CloudTarget(id, channel, 7, name, 0, null, if (parts == 1) CloudForm.DOCUMENT else CloudForm.VOLUMES,
                parts, savedAt), 1, sizes.mapIndexed { i, size -> StoredFile("$id-$channel-$i", i + 1L, size, StoredFile.DOCUMENT) })
        cloud("img_a", "k1", base, listOf(10))
        cloud("img_a", "k2", base, listOf(limit + 1))
        cloud("vid_b", "k1", base + day, listOf(limit + 1))
        cloud("vid_c", "k1", base + 2 * day, listOf(5, 5), parts = 3)
        val done = cloud("img_d", "k1", base + 3 * day, listOf(20))
        db.markCloudRestored(checkNotNull(db.cloudFile(done)), "content://x/1")
        fun names(view: CloudView, query: LogQuery = LogQuery()) = db.cloudPage(query, view, 0, 50).map { it.target.mediaId }
        check(names(CloudView.ALL) == listOf("img_d", "vid_c", "vid_b", "img_a")) { "${names(CloudView.ALL)}" }
        check(names(CloudView.WAITING) == listOf("vid_b", "img_a") && names(CloudView.RESTORED) == listOf("img_d"))
        // 有一份能直接下载就不算大文件，清单里也采用那一份。
        check(names(CloudView.LARGE) == listOf("vid_b") && db.cloudPage(LogQuery(), CloudView.ALL, 3, 1).single().direct)
        check(names(CloudView.ALL, LogQuery(kind = LogKind.IMAGE, until = base + day)) == listOf("img_a"))
        check(db.cloudTotals(LogQuery(), CloudView.ALL, waitingOnly = true) == CloudTotals(2, limit + 11, 1))
        check(db.restorableCloudFiles(LogQuery(kind = LogKind.VIDEO)).map { it.target.mediaId } == listOf("vid_b"))
        check(db.restorableCloudFiles(view = CloudView.RESTORED).isEmpty())

        val table = java.io.ByteArrayOutputStream().also {
            check(SyncLogStore(isolated).export(LogMediaScope.REALTIME, null, LogQuery(), it) == 7)
        }.toString("UTF-8")
        check(table.startsWith("\uFEFF") && table.trim().lines().size == 8) { table }
        check("\"'=1+1\"\"x.png\"" in table && "SecretSecret" !in table && "TG-403" in table) { table }

        // 两万条记录仍要能及时翻页。
        db.writableDatabase.beginTransaction()
        try {
            repeat(20_000) {
                log("img_9$it", "bulk_$it.jpg", "ok", base - it * 60_000L)
                val row = db.writableDatabase.insertOrThrow("cloud_files", null, ContentValues().apply {
                    put("media_id", "img_9$it"); put("channel_key", "k1"); put("bot_id", 7); put("file_name", "bulk_$it.jpg")
                    put("size", 100); put("form", "document"); put("parts", 1); put("saved_at", base - it * 60_000L); put("created_at", base)
                })
                db.writableDatabase.execSQL("INSERT INTO cloud_parts VALUES($row,1,'f$it',$it,100,'document')")
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally { db.writableDatabase.endTransaction() }
        val store = SyncLogStore(isolated)
        fun timed(block: () -> SyncLogPage): Long {
            val started = SystemClock.elapsedRealtime()
            check(block().rows.isNotEmpty())
            return SystemClock.elapsedRealtime() - started
        }
        val cloudMs = timed { store.page(LogMediaScope.REALTIME, SyncLogMode.CLOUD, null, 10_000) }
        val logMs = timed { store.page(LogMediaScope.REALTIME, SyncLogMode.LOG, null, 0, query = LogQuery("bulk_19999")) }
        check(cloudMs < 3_000 && logMs < 3_000) { "翻页过慢：取回 $cloudMs ms，日志 $logMs ms" }
        val exported = java.io.ByteArrayOutputStream().also { store.export(LogMediaScope.REALTIME, "ok", LogQuery("bulk_1"), it) }.toString("UTF-8")
        val lines = exported.trim().lines()
        check(lines.size == 11_112 && lines.toSet().size == lines.size) { "导出条数 ${lines.size}" }
        output.putString("log_query", "PASS: 搜索、类型、日期、统计、取回清单去重和导出正确，两万条时取回翻页 $cloudMs ms、日志搜索 $logMs ms")
    }
}

private fun checkVolumes(ctx: Context, server: FakeFileServer, work: File, output: Bundle) {
    SplitArchive.setRestorable(ctx, false)
    check(!SplitArchive.needed(MAX_MEDIA_BYTES) && SplitArchive.volumeBytes == SplitArchive.RESTORABLE_VOLUME_BYTES)
    SplitArchive.setRestorable(ctx, true)
    check(!SplitArchive.needed(20_000_000) && SplitArchive.needed(20_000_001))
    val original = File(work, "original.bin")
    val crc = CRC32()
    val random = Random(20261223)
    original.outputStream().buffered().use { out ->
        val block = ByteArray(1024 * 1024)
        repeat(45) { random.nextBytes(block); crc.update(block); out.write(block) }
    }
    // 没有断点时按新卷大小，旧版留下 48 MiB 断点时继续按旧卷大小。
    val progress = SplitArchiveProgress(ctx)
    val source = "gallery:resume"
    check(SplitArchive.resume(progress, source, original.length(), crc.value, "key").second == SplitArchive.RESTORABLE_VOLUME_BYTES)
    val oldKey = SplitArchive.progressKey(source, original.length(), crc.value, "key")
    progress.mark(oldKey, 1)
    check(SplitArchive.resume(progress, source, original.length(), crc.value, "key") == (oldKey to SplitArchive.VOLUME_BYTES))
    progress.clear(oldKey)

    val name = "旅行 视频.mp4"
    val savedAt = 1_700_000_000_000L
    val layout = SplitArchiveLayout(name, original.length(), crc.value, LocalDateTime.of(2026, 12, 1, 9, 0))
    check(layout.count == 3)
    val volumes = original.inputStream().buffered(1024 * 1024).use { input ->
        val writer = SplitArchiveWriter(layout, input) {}
        (1..layout.count).map { index ->
            File(work, "v$index").also { file ->
                file.outputStream().buffered().use { writer.write(index, it) }
                check(file.length() <= SplitArchive.DOWNLOAD_LIMIT_BYTES) { "分卷超过机器人下载上限" }
                server.files["volume-$index"] = file
            }
        }
    }
    SyncDbHelper(ctx).use { db ->
        val id = db.saveCloudParts(CloudTarget("vid_split", "k", 123456789, name, original.length(), crc.value,
            CloudForm.VOLUMES, 3, savedAt), 1, volumes.mapIndexed { i, file ->
            StoredFile("volume-${i + 1}", 100L + i, file.length(), StoredFile.DOCUMENT)
        })
        fun engine() = CloudRestorer(ctx, {}, client = { TelegramFileClient(ctx, it, {}) { 10L } })
        // 第 2 卷一直断在半路：第 1 卷保留，相册里不出现半成品。
        server.cutAfter["volume-2"] = 5_000_000
        val broken = failure { engine().restore(db, checkNotNull(db.cloudFile(id))) }
        check(broken.text == R.string.cloud_error_network) { broken.describe(ctx) }
        check(server.downloads.count { it == "volume-1" } == 1 && server.downloads.count { it == "volume-2" } == 5)
        check(restoredRows(ctx).isEmpty() && db.cloudFile(id)?.restoredAt == null)
        // 恢复后先遇到一次限流，再从第 2 卷继续。
        server.cutAfter.clear()
        server.limitOnce.add("volume-2")
        val uri = engine().restore(db, checkNotNull(db.cloudFile(id)))
        check(server.downloads.count { it == "volume-1" } == 1) { "已完成的分卷被重复下载" }
        check(server.limitOnce.isEmpty())
        check(crcOf(ctx, uri) == (original.length() to crc.value)) { "还原内容与原件不同" }
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING), null, null, null)!!.use {
            check(it.moveToFirst() && it.getString(0) == name && it.getString(1) == "Movies/TgPhotoLy/" && it.getInt(2) == 0)
        }
        check(db.cloudFile(id)?.restoredUri == uri.toString() && CloudRestorer.stillPresent(ctx, uri.toString()))
        check(CloudRestorer.root(ctx).list().orEmpty().isEmpty()) { "取回后缓存未清理" }
    }
    output.putString("cloud_restore_volumes", "PASS: 45 MiB 原件按 16 MiB 分三卷，断网后只续传缺少的分卷，限流后继续，还原内容逐字节一致")
}

private fun checkSingles(ctx: Context, server: FakeFileServer, work: File, output: Bundle) {
    fun engine() = CloudRestorer(ctx, {}, client = { TelegramFileClient(ctx, it, {}) { 10L } })
    fun fixture(id: String, bytes: ByteArray) = File(work, id).apply { writeBytes(bytes) }.also { server.files[id] = it }
    fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value
    val photo = jpeg()
    SyncDbHelper(ctx).use { db ->
        fun save(media: String, name: String, file: File, crc: Long?, bot: Long = 123456789) = checkNotNull(db.cloudFile(
            db.saveCloudParts(CloudTarget(media, "k", bot, name, file.length(), crc, CloudForm.DOCUMENT, 1, 1_700_000_000_000L), 1,
                listOf(StoredFile(file.name, 5, file.length(), StoredFile.DOCUMENT)))))

        val file = fixture("single", photo)
        val before = restoredRows(ctx).size
        val invalid = db.saveCloudParts(CloudTarget("img_invalid", "k", 123456789, "invalid.jpg", 0, null,
            CloudForm.DOCUMENT, 2, 0), 1, List(2) { StoredFile(file.name, 100L + it, file.length(), StoredFile.DOCUMENT) })
        check(failure { engine().restore(db, checkNotNull(db.cloudFile(invalid))) }.text == R.string.cloud_error_incomplete)
        check(restoredRows(ctx).size == before)
        output.putString("cloud_document_parts", "PASS: 已有多段普通文件在下载前拦截，无新增相册条目")
        // 内容不符：不进相册，缓存丢弃，重试时重新下载。
        val wrong = failure { engine().restore(db, save("img_wrong", "wrong.jpg", file, 1)) }
        check(wrong.text == R.string.cloud_error_mismatch && restoredRows(ctx).size == before)
        val good = engine().restore(db, save("img_single", "单张.jpg", file, crc(photo)))
        check(crcOf(ctx, good).second == crc(photo))
        ctx.contentResolver.query(good, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)!!.use {
            check(it.moveToFirst() && it.getString(0) == "Pictures/TgPhotoLy/")
        }
        val audio = fixture("audio", ByteArray(5_000) { 3 })
        val recording = engine().restore(db, save("rec:a", "录音.mp3", audio, null))
        ctx.contentResolver.query(recording, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)!!.use {
            check(it.moveToFirst() && it.getString(0) == "Download/TgPhotoLy/")
        }
        check(failure { engine().restore(db, save("img_bot", "bot.jpg", file, null, bot = 42)) }.text == R.string.cloud_error_no_token)
        server.files.remove("single")
        check(failure { engine().restore(db, save("img_gone", "gone.jpg", file, null)) }.text == R.string.cloud_error_missing)
        output.putString("cloud_restore_single", "PASS: 照片和录音放到对应目录，内容不符、消息已删、机器人不符时给出原因且不留半成品")

        // 21 MiB 单件：机器人接口不能下载，未设置增强通道时提示，设置后改走增强通道。
        val large = fixture("large", ByteArray(21 * 1024 * 1024) { (it % 253).toByte() })
        val entry = save("vid_large", "large.mp4", large, crc(large.readBytes()))
        check(!entry.direct)
        val fake = FakeArchive(server)
        EnhancedArchive.current = fake
        fake.configured = false
        check(failure { engine().restore(db, entry) }.text == R.string.cloud_error_enhanced && "large" !in server.located)
        fake.configured = true
        check(crcOf(ctx, engine().restore(db, entry)).first == large.length() && fake.connected == CLOUD_TOKEN)
        // 登记大小在上限内，但服务器仍答复「文件过大」。
        val edge = fixture("edge", ByteArray(9_000) { 9 })
        server.tooBig.add("edge")
        engine().restore(db, save("vid_edge", "edge.mp4", edge, null))
        check(fake.downloads == listOf("large", "edge"))
        output.putString("cloud_restore_enhanced", "PASS: 超过 20 MB 和服务器答复过大时改走增强通道，未设置时提示去设置（增强通道为假实现）")

        // 原生实况照片拆成一张图和一段视频。
        val still = fixture("still", photo)
        val clip = fixture("clip", ByteArray(7_000) { 4 })
        val live = db.saveCloudParts(CloudTarget("img_live", "k", 123456789, "IMG_LIVE.jpg", 0, null, CloudForm.LIVE, 2, 0), 1,
            listOf(StoredFile("still", 9, still.length(), StoredFile.LIVE_PHOTO), StoredFile("clip", 9, clip.length(), StoredFile.LIVE_VIDEO)))
        engine().restore(db, checkNotNull(db.cloudFile(live)))
        check(restoredRows(ctx).map { it.second }.containsAll(listOf("IMG_LIVE.jpg", "IMG_LIVE.mp4")))
        output.putString("cloud_restore_live", "PASS: 实况照片取回为一张照片和一段视频")
    }
}

private fun checkScan(ctx: Context, output: Bundle) {
    val sent = 1_790_000_000_000L
    fun doc(id: Long, name: String, caption: String, bytes: Long = 500) =
        ArchivedMessage(id, sent + id * 1_000, name, caption, listOf(StoredFile("scan-$id", id, bytes, StoredFile.DOCUMENT)))
    val archive = FakeArchive(null).apply {
        history += listOf(
            doc(3, "别人发的.pdf", "周报"),
            doc(4, "IMG_1.jpg", "2026-12-01 10:00:00"),
            doc(5, "known.jpg", "2026-12-01 10:01:00"),
            doc(120, "V.mp4.zip.001", "2026-12-02 10:00:00（分卷 1/3）\n说明", 900),
            doc(121, "V.mp4.zip.002", "2026-12-02 10:00:00（分卷 2/3）", 900),
            // 回执丢失后重发的第 2 卷，以较新的一份为准。
            doc(122, "V.mp4.zip.002", "2026-12-02 10:00:00（补）（分卷 2/3）", 900),
            doc(123, "V.mp4.zip.003", "2026-12-02 10:00:00（分卷 3/3）", 200),
            // 只剩后半部分的分卷不能取回，不登记。
            doc(130, "W.mp4.zip.002", "2026-12-02 11:00:00（分卷 2/2）", 200),
            ArchivedMessage(2_345, sent, "", "2026-12-03 10:00:00", listOf(StoredFile("s", 2_345, 10, StoredFile.LIVE_PHOTO),
                StoredFile("m", 2_345, 20, StoredFile.LIVE_VIDEO))))
        // 合组发送：第一组和中间一组都因回执丢失整组重发，只有每组第一卷带说明。
        fun group(first: Long, range: IntRange, number: Int) = range.mapIndexed { i, part ->
            doc(first + i, "G.mp4.zip.00$part", if (i == 0) "2026-12-02 12:00:00\n第 $number/3 组 · 0${range.first}–0${range.last} 卷（共 8 卷）" else "",
                if (part == 8) 200 else 900)
        }
        history += group(140, 1..3, 1) + group(143, 1..3, 1) + group(146, 4..6, 2) + group(149, 4..6, 2) + group(152, 7..8, 3)
        history.sortBy { it.id }
    }
    val key = telegramChannelKey(CLOUD_CHAT.toString())
    SyncDbHelper(ctx).use { db ->
        // 本机仍有这条旧记录，应补到原记录上而不是新建一条。
        db.writableDatabase.insertOrThrow("sync_log", null, ContentValues().apply {
            put("media_id", "img_known"); put("file_name", "known.jpg"); put("status", "ok"); put("detail", "")
            put("updated_at", sent + 5_000); put("log_scope", LogMediaScope.HISTORY.storedValue)
        })
        val scan = CloudHistoryScan(ctx, archive, {})
        val found = scan.run(db, CLOUD_CHAT, CLOUD_TOKEN)
        check(found == 5) { "应找到 5 个文件，实际 $found" }
        val rows = db.getSyncLog(LogMediaScope.LEGACY).map { it.fileName }
        check(rows.count { it == "IMG_1.jpg" } == 1 && rows.count { it == "V.mp4" } == 1 && "known.jpg" !in rows) { "$rows" }
        check(rows.none { it!!.contains("别人") || it.startsWith("W.mp4") })
        check(db.cloudFilesFor(listOf("img_known")).getValue("img_known").complete)
        val video = db.cloudFilesFor(listOf("tg:${key.take(16)}:120")).values.single()
        check(video.complete && video.target.form == CloudForm.VOLUMES)
        check(db.cloudParts(video.id).map { it.file.fileId } == listOf("scan-120", "scan-122", "scan-123"))
        val grouped = db.cloudFilesFor(listOf("tg:${key.take(16)}:143")).values.single()
        check(rows.count { it == "G.mp4" } == 1 && grouped.complete)
        check(db.cloudParts(grouped.id).map { it.file.fileId } == listOf(143, 144, 145, 149, 150, 151, 152, 153).map { "scan-$it" })
        val asked = archive.windows
        check(CloudHistoryScan(ctx, archive, {}).run(db, CLOUD_CHAT, CLOUD_TOKEN) == 0)
        check(archive.windows - asked < asked) { "再次查找应从上次位置继续" }
    }
    output.putString("cloud_history_scan", "PASS: 只登记本应用格式的消息，分卷按顺序归组，单卷或整组重发时采用较新的一份，已有记录补到原处，再次查找不重复（增强通道为假实现）")
}

private fun checkRestoredNotScanned(ctx: Context, output: Bundle) {
    val restored = restoredRows(ctx).map { it.second }.toSet()
    check("旅行 视频.mp4" in restored && "单张.jpg" in restored)
    check(RestoredMedia.isRestored("Pictures/tgphotoly/a/") && !RestoredMedia.isRestored("DCIM/TgPhotoLy/") &&
        !RestoredMedia.isRestored("Movies/TgPhotoLyQA/") && !RestoredMedia.isRestored(null))
    val scanned = GalleryScanner(ctx).scan(CancellationSignal()) {}.items.map { it.name }.toSet()
    check(scanned.none { it in restored }) { "取回的文件会被再次上传：${scanned.intersect(restored)}" }
    checkLocalOriginals(ctx)
    output.putString("cloud_originals_skipped", "PASS: 批量取回时按编号、文件名和大小、录音清单识别仍在手机里的原件")
    output.putString("cloud_restored_not_uploaded", "PASS: 取回的照片和视频在系统相册中可见，但不进入上传扫描")
}

private fun checkCloudScreen(test: Instrumentation, server: FakeFileServer, output: Bundle) {
    val app = test.targetContext
    val photo = File(app.cacheDir, "cloud-fixture/ui").apply { writeBytes(jpeg()) }
    server.files["ui"] = photo
    server.files["ui-2"] = photo
    for (index in 3..6) server.files["ui-$index"] = photo
    val fake = FakeArchive(server).apply { configured = false }
    EnhancedArchive.current = fake
    SyncDbHelper(app).use { db ->
        // 前面用例的记录不计入界面上的数量。
        db.writableDatabase.execSQL("DELETE FROM cloud_parts")
        db.writableDatabase.execSQL("DELETE FROM cloud_files")
        fun row(media: String, name: String, parts: List<StoredFile>?, form: CloudForm = CloudForm.DOCUMENT) {
            db.markRecord(media, name, "ok", "", LogMediaScope.REALTIME)
            if (parts != null) db.saveCloudParts(CloudTarget(media, "k", 123456789, name, 0, null, form, parts.size, 0), 1, parts)
        }
        // Telegram 原消息链接：只对得上现有设置的数字频道，分卷指向第一卷，对不上时没有链接。
        check(RealtimeSyncSettings.setTarget(app, CLOUD_CHAT.toString(), CLOUD_TOKEN))
        fun link(channel: String) = checkNotNull(db.cloudFile(db.saveCloudParts(CloudTarget("vid_link", channel, 123456789, "link.mp4", 0, null,
            CloudForm.VOLUMES, 2, 5), 1, listOf(StoredFile("l1", 41, 9, StoredFile.DOCUMENT), StoredFile("l2", 42, 9, StoredFile.DOCUMENT)))))
        check(SyncLogStore(app).telegramMessage(link(telegramChannelKey(CLOUD_CHAT.toString()))) == 123456791L to 41L)
        check(SyncLogStore(app).telegramMessage(link(telegramChannelKey("-1009999999999"))) == null)
        db.writableDatabase.execSQL("DELETE FROM cloud_parts")
        db.writableDatabase.execSQL("DELETE FROM cloud_files")
        row("img_ui_old", "ui-old.jpg", null)
        row("img_ui_big", "ui-big.mp4", listOf(StoredFile("ui-big", 1, 30L * 1024 * 1024, StoredFile.DOCUMENT)))
        row("img_ui_1", "ui-first.jpg", listOf(StoredFile("ui", 1, photo.length(), StoredFile.DOCUMENT)))
        row("img_ui_2", "ui-second.jpg", listOf(StoredFile("ui-2", 1, photo.length(), StoredFile.DOCUMENT)))
        db.logRecording(RecordingDocument(Uri.EMPTY, "doc-ui", "ui-录音.mp3", 10, 0), "k", LogMediaScope.REALTIME, "ok", "")
    }
    val activity = test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun <T> onMain(block: () -> T): T {
        var outcome: Result<T>? = null
        test.runOnMainSync { outcome = runCatching(block) }
        return outcome!!.getOrThrow()
    }
    fun await(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        while (!onMain(predicate)) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                val page = activity.findViewById<ViewGroup>(R.id.recordsScreen)
                val seen = onMain { listOf(R.id.btnCloudRestore, R.id.syncLogPageStatus, R.id.recordSelectText).map { id ->
                    page.findViewById<TextView>(id)?.let { "${it.text}(${it.isShown})" } } }
                test.uiAutomation.takeScreenshot()?.let { image -> File(checkNotNull(app.getExternalFilesDir("qa")), "failure.png")
                    .outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                error("等待超时：$label / $seen / ${CloudRestoreJob.state}")
            }
            Thread.sleep(80)
        }
    }
    fun page() = activity.findViewById<ViewGroup>(R.id.recordsScreen)
    fun windows() = WindowInspector.getGlobalWindowViews()
    fun shot(name: String) {
        test.waitForIdleSync()
        Thread.sleep(400)
        val image = test.uiAutomation.takeScreenshot() ?: return
        File(checkNotNull(app.getExternalFilesDir("qa")), "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    fun press(text: String) {
        await("出现按钮 $text") { windows().any { it.button(text) != null } }
        onMain { check(windows().firstNotNullOf { it.button(text) }.performClick()) }
    }
    fun open(name: String) = onMain {
        val list = checkNotNull(page().list())
        val position = (0 until list.adapter.count).first { (list.adapter.getItem(it) as? SyncLogRow)?.fileName == name }
        check(list.performItemClick(null, position, list.adapter.getItemId(position)))
    }
    /** 滚到这条记录，核对这一行自己的状态。 */
    fun shows(name: String, state: Int) {
        await("记录 $name 显示 ${app.getString(state)}") {
            val list = checkNotNull(page().list())
            val position = (0 until list.adapter.count).firstOrNull { (list.adapter.getItem(it) as? SyncLogRow)?.fileName == name }
                ?: return@await false
            val row = list.getChildAt(position - list.firstVisiblePosition)
            if (row == null) list.setSelection(position)
            row != null && row.hasText(name) && row.hasText(app.getString(state))
        }
    }
    try {
        onMain { activity.findViewById<View>(R.id.navRecords).performClick() }
        // 小屏上表头较高，先滚到第一条记录再核对文字。
        await("日志载入") { page().isShown && (page().list()?.adapter?.count ?: 0) >= 6 }
        shot("records-top")
        // 主页内嵌的历史日志有同名按钮，这里只取当前页的。
        val all = onMain { checkNotNull(page().findViewById<Button>(R.id.btnCloudRestore)) }
        // 小屏上表头会滚出屏幕，先回到顶部再核对。
        fun waiting(): Int? {
            if (!all.isShown) checkNotNull(page().list()).setSelection(0)
            return if (all.isShown) Regex("\\d+").find(all.text)?.value?.toInt() else null
        }
        fun tap(id: Int) = await("可点 ${app.resources.getResourceEntryName(id)}") {
            val view = page().findViewById<View>(id)
            if (view?.isShown != true) checkNotNull(page().list()).setSelection(0)
            view != null && view.isShown && view.isEnabled && view.performClick()
        }
        fun names() = checkNotNull(page().list()).adapter.let { rows ->
            (0 until rows.count).mapNotNull { (rows.getItem(it) as? SyncLogRow)?.fileName }.toSet()
        }
        /** 点这一行右侧的一键操作。 */
        fun act(name: String) {
            await("$name 可见") {
                val list = checkNotNull(page().list())
                val position = (0 until list.adapter.count).first { (list.adapter.getItem(it) as? SyncLogRow)?.fileName == name }
                val row = list.getChildAt(position - list.firstVisiblePosition)
                if (row == null) list.setSelection(position)
                row?.findViewById<View>(R.id.recordRowAction)?.let { it.isShown && it.performClick() } == true
            }
        }
        shows("ui-first.jpg", R.string.cloud_state_ready)
        shows("ui-big.mp4", R.string.cloud_state_enhanced)
        shows("ui-录音.mp3", R.string.sync_log_succeeded)
        onMain { checkNotNull(page().list()).setSelection(0) }
        await("日志统计") { !all.isShown && page().hasText(app.getString(R.string.log_counts, 5, 5, 0, 0)) }

        // 日志页：搜索、清除和导出。
        onMain { page().findViewById<TextView>(R.id.recordSearch).text = "SECOND" }
        await("搜索结果") { names() == setOf("ui-second.jpg") }
        shot("log-search")
        tap(R.id.btnClearQuery)
        await("清除筛选") { names().size == 5 && page().findViewById<TextView>(R.id.recordSearch).text.isEmpty() }
        tap(R.id.btnRecordFilter)
        await("筛选窗口") { windows().any { it.findViewById<View>(R.id.logKindVideo)?.isShown == true } }
        shot("log-filter")
        onMain { windows().firstNotNullOf { it.findViewById<View>(R.id.logKindAudio) }.performClick() }
        press(app.getString(R.string.log_filter_apply))
        await("只看录音") { names() == setOf("ui-录音.mp3") }
        tap(R.id.btnClearQuery)
        await("再次清除") { names().size == 5 }
        tap(R.id.btnRecordExport)
        press(app.getString(R.string.log_export_start))
        await("导出完成") { windows().any { it.hasText(app.getString(R.string.log_export_done, 5)) } }
        press(app.getString(R.string.close_dialog))
        check(restoredRows(app).any { it.second.startsWith("TgPhotoLy-") && it.second.endsWith(".csv") }) { "没有导出文件" }

        open("ui-old.jpg")
        await("没有凭证的说明") { windows().any { it.hasText(app.getString(R.string.cloud_detail_none)) } }
        press(app.getString(R.string.close_dialog))
        open("ui-录音.mp3")
        await("录音没有相册预览") { windows().any { it.hasText(app.getString(R.string.record_media_recording)) } }
        press(app.getString(R.string.close_dialog))
        open("ui-big.mp4")
        await("大文件说明") { windows().any { it.hasText(app.getString(R.string.cloud_detail_enhanced)) &&
            (it.button(app.getString(R.string.cloud_restore_setup)) != null) == EditionFeatures.ADVANCED_NETWORK } }
        press(app.getString(R.string.close_dialog))

        // 取回分页：只列 Telegram 里有凭证的文件，大文件给出两条出路。
        tap(R.id.btnRecordCloud)
        await("取回列表") { waiting() == 3 && names() == setOf("ui-first.jpg", "ui-second.jpg", "ui-big.mp4") }
        shot("cloud")
        act("ui-big.mp4")
        await("大文件的两条出路") { windows().any { it.button(app.getString(R.string.cloud_open_telegram)) != null &&
            (it.button(app.getString(R.string.cloud_restore_setup)) != null) == EditionFeatures.ADVANCED_NETWORK } }
        shot("cloud-large")
        press(app.getString(R.string.close_dialog))

        // 单个取回，用真实的前台服务。
        open("ui-first.jpg")
        await("详情出现取回按钮") { windows().any { it.button(app.getString(R.string.cloud_restore_one)) != null } }
        shot("detail")
        press(app.getString(R.string.cloud_restore_one))
        await("单个取回完成") { !CloudRestoreJob.state.running && CloudRestoreJob.state.message == app.getString(R.string.cloud_job_one_done) }
        await("可以直接打开") { windows().any { it.button(app.getString(R.string.cloud_open_file)) != null } }
        shot("one-done")
        press(app.getString(R.string.close_dialog))
        await("可取回数量减少") { waiting() == 2 }
        shows("ui-first.jpg", R.string.cloud_state_restored)
        onMain { checkNotNull(page().list()).setSelection(0) }

        // 批量取回：一个成功，一个缺增强通道，运行中按钮显示进度并可停止。
        server.delayMs = 1_500
        await("可点全部取回") { waiting() != null && all.performClick() }
        press(app.getString(R.string.cloud_restore_start))
        await("底部显示进度") { CloudRestoreJob.state.running && !all.isShown && page().findViewById<View>(R.id.recordJobBar).isShown }
        shot("running")
        await("批量取回结束") { !CloudRestoreJob.state.running && CloudRestoreJob.state.done == 1 && CloudRestoreJob.state.failed == 1 }
        await("说明没取回的文件") { windows().any { it.hasText("ui-big.mp4：") } }
        shot("result")
        press(app.getString(R.string.close_dialog))
        onMain { checkNotNull(page().list()).setSelection(0) }
        await("批量后只剩一个") { waiting() == 1 }
        tap(R.id.btnFilterSuccess)
        await("只看未取回") { names() == setOf("ui-big.mp4") }
        tap(R.id.btnFilterFailure)
        await("只看已取回") { names() == setOf("ui-first.jpg", "ui-second.jpg") }
        tap(R.id.btnFilterAll)
        await("看全部") { names().size == 3 }

        // 连续点两个文件：第二个排队，两个都要完成。
        SyncDbHelper(app).use { db ->
            for (index in 3..6) db.saveCloudParts(CloudTarget("img_ui_$index", "k", 123456789, "ui-$index.jpg", 0, null, CloudForm.DOCUMENT, 1, 0),
                1, listOf(StoredFile("ui-$index", index.toLong(), photo.length(), StoredFile.DOCUMENT)))
        }
        tap(R.id.btnRefreshRecords)
        await("新文件出现") { names().size == 7 }
        act("ui-3.jpg")
        act("ui-4.jpg")
        await("排队的两个都完成") { !CloudRestoreJob.state.running && CloudRestoreJob.state.let { it.done == 2 && it.total == 2 } }
        press(app.getString(R.string.close_dialog))
        await("排队后剩余") { waiting() == 3 }

        // 多选：返回键退出勾选，勾选两个后一起取回。
        tap(R.id.btnRecordSelect)
        await("勾选栏") { page().findViewById<View>(R.id.recordSelectBar).isShown }
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("返回键只退出勾选") { page().isShown && !page().findViewById<View>(R.id.recordSelectBar).isShown }
        tap(R.id.btnRecordSelect)
        open("ui-5.jpg")
        open("ui-6.jpg")
        await("已选两个") { page().findViewById<TextView>(R.id.recordSelectText).text.contains("2") }
        shot("select")
        tap(R.id.btnSelectRestore)
        press(app.getString(R.string.cloud_restore_start))
        await("多选取回完成") { !CloudRestoreJob.state.running && CloudRestoreJob.state.let { it.done == 2 && it.failed == 0 } }
        press(app.getString(R.string.close_dialog))
        await("多选后剩余") { waiting() == 1 && !page().findViewById<View>(R.id.recordSelectBar).isShown }

        // 运行中停止。
        server.delayMs = 15_000
        SyncDbHelper(app).use { db ->
            val id = db.saveCloudParts(CloudTarget("img_ui_1", "k", 123456789, "ui-first.jpg", 0, null, CloudForm.DOCUMENT, 1, 5), 1,
                listOf(StoredFile("ui", 1, photo.length(), StoredFile.DOCUMENT)))
            check(CloudRestoreJob.restoreOne(app, id))
        }
        await("任务已开始") { CloudRestoreJob.state.name != null && page().findViewById<View>(R.id.btnRecordJobStop).isShown }
        val started = SystemClock.elapsedRealtime()
        tap(R.id.btnRecordJobStop)
        press(app.getString(R.string.cloud_restore_cancel))
        await("停止取回") { !CloudRestoreJob.state.running && CloudRestoreJob.state.message == app.getString(R.string.cloud_job_cancelled) }
        check(SystemClock.elapsedRealtime() - started < 12_000) { "停止不及时" }
        press(app.getString(R.string.close_dialog))
        output.putString("log_tools", "PASS: 日志搜索、类型筛选、统计和导出可用，点两个文件会排队，多选可一起取回，返回键只退出勾选")
        output.putString("cloud_records_screen", "PASS: 日志页显示可取回状态，单个和批量取回经前台服务完成，可中途停止，录音和旧记录有说明")
    } finally {
        server.delayMs = 0
        CloudRestoreJob.cancel(app)
        test.finishPreviewTask(activity)
    }
}

private fun View.hasText(value: String): Boolean = when (this) {
    is TextView -> text.contains(value)
    is ViewGroup -> (0 until childCount).any { getChildAt(it).hasText(value) }
    else -> false
}

private fun View.button(value: String): Button? = when (this) {
    is Button -> takeIf { text.toString() == value && isShown }
    is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).button(value) }
    else -> null
}

private fun View.list(): android.widget.ListView? = when (this) {
    is android.widget.ListView -> this
    is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).list() }
    else -> null
}

private fun failure(block: () -> Unit): CloudFailure = try {
    block()
    error("应当失败")
} catch (failure: CloudFailure) { failure }

private fun jpeg(): ByteArray = ByteArrayOutputStream().use { stream ->
    val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    try { check(image.compress(Bitmap.CompressFormat.JPEG, 90, stream)) } finally { image.recycle() }
    stream.toByteArray()
}

private fun crcOf(ctx: Context, uri: Uri): Pair<Long, Long> = checkNotNull(ctx.contentResolver.openInputStream(uri)).use { input ->
    val crc = CRC32()
    val buffer = ByteArray(256 * 1024)
    var size = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        crc.update(buffer, 0, count)
        size += count
    }
    size to crc.value
}

private fun restoredRows(ctx: Context): List<Pair<Uri, String>> {
    val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val options = Bundle().apply {
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "relative_path LIKE '%/TgPhotoLy/'")
    }
    return listOf(MediaStore.Images.Media.getContentUri(volume), MediaStore.Video.Media.getContentUri(volume),
        MediaStore.Downloads.getContentUri(volume)).flatMap { collection ->
        checkNotNull(ctx.contentResolver.query(collection, arrayOf("_id", "_display_name"), options, null)).use { rows ->
            buildList { while (rows.moveToNext()) add(android.content.ContentUris.withAppendedId(collection, rows.getLong(0)) to rows.getString(1)) }
        }
    }
}

private fun removeRestored(ctx: Context) = restoredRows(ctx).forEach { ctx.contentResolver.delete(it.first, null, null) }

/** 假的增强通道。[history] 模拟频道里的消息。 */
private class FakeArchive(private val server: FakeFileServer?) : EnhancedArchive {
    var configured = true
    var connected: String? = null
    var windows = 0
    val downloads = mutableListOf<String>()
    val history = mutableListOf<ArchivedMessage>()

    override fun ready(context: Context) = configured
    override fun connect(context: Context, token: String) { connected = token }
    override fun download(file: StoredFile, target: File, checkActive: () -> Unit, progress: (Long) -> Unit) {
        downloads += file.fileId
        checkNotNull(server).files.getValue(file.fileId).copyTo(target, overwrite = true)
    }
    override fun messages(chatId: Long, first: Long, count: Int, seen: (Int) -> Unit): List<ArchivedMessage> {
        check(connected == CLOUD_TOKEN && chatId == CLOUD_CHAT)
        windows++
        return history.filter { it.id in first until first + count }.also { seen(it.size) }
    }
}

/** 进程内假服务器：getFile 返回地址，再按地址给出内容。可模拟断线、限流、过大和延迟。 */
private class FakeFileServer {
    val files = ConcurrentHashMap<String, File>()
    val cutAfter = ConcurrentHashMap<String, Int>()
    val limitOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val tooBig: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val downloads = CopyOnWriteArrayList<String>()
    val located = CopyOnWriteArrayList<String>()
    @Volatile var delayMs = 0L

    private class Reply(val status: Int, val length: Long, val body: () -> InputStream)

    private fun json(status: Int, text: String) = text.toByteArray().let { Reply(status, it.size.toLong(), it::inputStream) }

    private fun answer(url: URL, request: ByteArrayOutputStream): Reply {
        if (url.path == "/bot$CLOUD_TOKEN/getFile") {
            val id = URLDecoder.decode(request.toString("UTF-8").removePrefix("file_id="), "UTF-8")
            located += id
            return when {
                limitOnce.remove(id) -> json(429, """{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 1","parameters":{"retry_after":1}}""")
                id in tooBig -> json(400, """{"ok":false,"error_code":400,"description":"Bad Request: file is too big"}""")
                !files.containsKey(id) -> json(400, """{"ok":false,"error_code":400,"description":"Bad Request: invalid file_id"}""")
                else -> json(200, JSONObject().put("ok", true).put("result",
                    JSONObject().put("file_id", id).put("file_path", "documents/$id")).toString())
            }
        }
        val prefix = "/file/bot$CLOUD_TOKEN/documents/"
        check(url.path.startsWith(prefix)) { "收到未预期的请求" }
        val id = url.path.removePrefix(prefix)
        downloads += id
        var waited = 0L
        while (waited < delayMs) { Thread.sleep(50); waited += 50 }
        val file = files.getValue(id)
        val cut = cutAfter[id]
        return Reply(200, file.length()) {
            val source = file.inputStream()
            if (cut == null) source else object : InputStream() {
                private var left: Int = cut
                override fun read(): Int = error("只按块读取")
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) throw IOException("connection reset")
                    return source.read(buffer, off, minOf(len, left)).also { left -= it }
                }
                override fun close() = source.close()
            }
        }
    }

    fun install() = URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")
            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()
                    private val reply by lazy { answer(url, request) }
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream() = request
                    override fun getResponseCode() = reply.status
                    override fun getContentLengthLong() = reply.length
                    override fun getHeaderField(name: String?): String? = null
                    override fun getInputStream(): InputStream =
                        if (reply.status == HttpURLConnection.HTTP_OK) reply.body() else throw IOException("HTTP ${reply.status}")
                    override fun getErrorStream(): InputStream = reply.body()
                }
            }
        }
    }
}

private fun checkLocalOriginals(ctx: Context) {
    val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    val collection = MediaStore.Images.Media.getContentUri(volume)
    val name = "cloud-original-${System.nanoTime()}.jpg"
    val bytes = jpeg()
    val row = checkNotNull(ctx.contentResolver.insert(collection, ContentValues().apply {
        put(MediaStore.MediaColumns.IS_PENDING, 1)
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
    }))
    val previous = RecordingAccess.source
    try {
        checkNotNull(ctx.contentResolver.openOutputStream(row)).use { it.write(bytes) }
        // 明确发布合成原件，避免媒体库尚未登记写入后的长度就开始核对。
        check(ctx.contentResolver.update(row, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        fun target(id: String, file: String = name, size: Long = bytes.size.toLong(), savedAt: Long = 0) =
            CloudTarget(id, "k", 7, file, size, null, CloudForm.DOCUMENT, 1, savedAt)
        val number = android.content.ContentUris.parseId(row)
        val epoch = mediaIndexEpoch(checkNotNull(mediaIndexVersion(ctx, volume)))
        val originals = LocalOriginals(ctx)
        check(originals.present(target("img_$number@$volume!$epoch")))
        // 索引重建后的旧编号、从频道找回的记录：靠文件名和大小识别。
        check(originals.present(target("img_999999@$volume!${"0".repeat(64)}")) && originals.present(target("tg:abc:1")))
        check(!originals.present(target("tg:abc:1", size = 5)) && !originals.present(target("tg:abc:1", file = "no-$name")))
        check(originals.present(target("tg:abc:1", size = 0, savedAt = System.currentTimeMillis())))
        check(!originals.present(target("tg:abc:1", size = 0, savedAt = 1_000_000_000_000)))
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMIUI%2Fsound_recorder")
        RecordingAccess.prefs(ctx).edit().putString("folder", tree.toString()).commit()
        RecordingAccess.source = object : RecordingAccess.Source {
            override fun granted(context: Context, tree: Uri) = true
            override fun list(context: Context, tree: Uri) = listOf(RecordingDocument(Uri.EMPTY, "doc-1", "a.mp3", 9, 1))
        }
        val recordings = LocalOriginals(ctx)
        check(recordings.present(target("rec:doc-1", "a.mp3", 9)) && !recordings.present(target("rec:doc-2", "a.mp3", 9)))
        check(!recordings.present(target("rec:doc-1", "a.mp3", 10)))
    } finally {
        RecordingAccess.source = previous
        RecordingAccess.prefs(ctx).edit().remove("folder").commit()
        ctx.contentResolver.delete(row, null, null)
    }
}
