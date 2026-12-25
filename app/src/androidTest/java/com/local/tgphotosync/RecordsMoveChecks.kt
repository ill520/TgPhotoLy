package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.CRC32

private const val PASSWORD = "correct horse battery"
private val KEY_A = telegramChannelKey("-1000000000001")
private val KEY_B = telegramChannelKey("-1000000000002")
private const val BOT = 123456789L

/** 格式和搬运检查要反复打开文件，只用很少的轮数。页面检查走正式轮数。 */
private fun key(text: String = PASSWORD) = RecordsKey(text.toCharArray(), rounds = 1_000)
private fun crc(data: ByteArray) = CRC32().apply { update(data) }.value
private fun image(color: Int) = ByteArrayOutputStream().also {
    Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.JPEG, 90, it)
}.toByteArray()
private fun item(id: String, name: String, size: Long, modified: Long) =
    MediaItem(id, Uri.parse("content://media/external_primary/images/media/1"), name, size, modified, true)
private fun SyncDbHelper.number(sql: String): Long = readableDatabase.rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }
private fun rejected(block: () -> Unit) = try { block(); false } catch (_: RecordsFileRejected) { true }

/** 换手机带走备份记录：文件防损坏、两台手机之间搬运、认出与不认错、真实补传时跳过、页面。全程离线，只用合成数据。 */
internal fun checkRecordsMove(test: Instrumentation, output: Bundle) {
    val f = OptionFixture(test)
    checkSeal(output)
    val old = RecoveryTestContext(f.ctx)
    val new = RecoveryTestContext(f.ctx)
    try { checkTransfer(old, new, output) } finally { old.cleanUp(); new.cleanUp() }
    val big = RecoveryTestContext(f.ctx)
    val copy = RecoveryTestContext(f.ctx)
    try { checkMany(big, copy, output) } finally { big.cleanUp(); copy.cleanUp() }
    try {
        checkService(f, output)
        checkPage(test, f, output)
    } finally { f.close() }
}

private fun checkSeal(output: Bundle) {
    val segment = 256 * 1024
    for (size in listOf(0, 1, segment - 1, segment, segment + 1, 2 * segment, 700_001)) {
        val plain = ByteArray(size).also { Random(size.toLong()).nextBytes(it) }
        val sealed = ByteArrayOutputStream().also { out -> SealedOutput(out, key()).use { it.write(plain) } }.toByteArray()
        fun open(data: ByteArray, pass: String = PASSWORD) = SealedInput(ByteArrayInputStream(data), key(pass)).use { it.readBytes() }
        check(open(sealed).contentEquals(plain)) { "长度 $size 还原不一致" }
        check(rejected { open(sealed, "$PASSWORD!") })
        check(rejected { open(sealed.copyOf(sealed.size - 1)) } && rejected { open(sealed + 0) })
        // 正好在段边界处截断，也要能发现。
        if (size > segment) check(rejected { open(sealed.copyOf(31 + segment + 16)) }) { "长度 $size 截断后未发现" }
        for (at in listOf(0, 9, 26, 31, sealed.size - 1)) check(rejected {
            open(sealed.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() })
        }) { "长度 $size 第 $at 字节被改动后未发现" }
    }
    check(rejected { SealedInput(ByteArrayInputStream(ByteArray(0)), key()) })
    output.putString("records_file_seal", "PASS: 各种长度可还原，密码错误、截断和改动一个字节都会拒绝")
}

private fun SyncDbHelper.sent(id: String, name: String, size: Long, savedAt: Long, crc: Long?, message: Long,
                              channel: String = KEY_A, parts: Int = 1, form: CloudForm = CloudForm.DOCUMENT) {
    markRecord(id, name, "ok", "", LogMediaScope.HISTORY)
    writableDatabase.execSQL("UPDATE sync_log SET alert_target_key=? WHERE media_id=? AND alert_target_key IS NULL", arrayOf(channel, id))
    saveCloudParts(CloudTarget(id, channel, BOT, name, size, crc, form, parts, savedAt * 1000), 1,
        List(parts) { StoredFile("file-$message-$it", message + it, 10, StoredFile.DOCUMENT) })
}

private fun checkTransfer(old: Context, new: Context, output: Bundle) {
    val time = 1_700_000_000L
    val gallery = listOf(item("img_1", "a.jpg", 100, time), item("img_2", "edited.jpg", 222, time + 9),
        item("img_3", "early.jpg", 300, time + 3), item("img_4", "unsent.jpg", 400, time + 4), item("img_6", "failed.jpg", 600, time + 6),
        item("img_8", "cropped.jpg", 800, System.currentTimeMillis() / 1000 + 600), item("img_9", "touched.jpg", 900, System.currentTimeMillis() / 1000 + 600))
    val file = ByteArrayOutputStream()
    val summary = SyncDbHelper(old).use { db ->
        db.sent("img_1", "a.jpg", 100, time, 11, 50)
        db.sent("img_2", "edited.jpg", 200, time + 2, 22, 51)
        db.markRecord("img_3", "early.jpg", "ok", "", LogMediaScope.HISTORY)
        // 发送后又改过：没有凭证的不带走；大小没变的只带发送当时的时间，让新手机核对内容。
        db.markRecord("img_8", "cropped.jpg", "ok", "", LogMediaScope.HISTORY)
        db.sent("img_9", "touched.jpg", 900, time + 8, 99, 70)
        db.markRecord("img_6", "failed.jpg", "fail", "x", LogMediaScope.HISTORY)
        db.sent("vid_5", "gone.mp4", 500, time + 5, 55, 60, parts = 3, form = CloudForm.VOLUMES)
        // 没有收齐的分卷不能当成能取回，也不能当成已发送的内容特征。
        db.markRecord("vid_7", "half.mp4", "ok", "", LogMediaScope.HISTORY)
        db.saveCloudParts(CloudTarget("vid_7", KEY_A, BOT, "half.mp4", 700, 77, CloudForm.VOLUMES, 3, (time + 7) * 1000), 1,
            listOf(StoredFile("h1", 70, 10, StoredFile.DOCUMENT)))
        db.writableDatabase.execSQL("""INSERT INTO recording_deliveries(document_id,channel_key,file_name,size,modified,state,attempts,detail,updated_at)
            VALUES('doc-1','$KEY_B','call.m4a',9,8,'sent',1,'sha256:abc',7),('doc-2','$KEY_B','wait.m4a',9,8,'unconfirmed',1,NULL,7)""")
        db.writableDatabase.execSQL("INSERT INTO channel_sync_state VALUES('$KEY_A','2023-11-14','2023-11-14')")
        RecordsMove(db).export(gallery, file, key()).also {
            check(RecordsMove(db).inspect(file.toByteArray().inputStream(), key()) == it)
        }
    }
    check(summary == RecordsSummary(media = 4, logs = 7, cloud = 4, recordings = 1)) { "导出统计 $summary" }
    val bytes = file.toByteArray()
    val raw = bytes.toString(Charsets.ISO_8859_1)
    check("a.jpg" !in raw && "file-50" !in raw) { "文件内容没有加密" }

    SyncDbHelper(new).use { db ->
        fun counts() = listOf("carried_media", "sync_log", "cloud_files", "cloud_parts", "recording_deliveries", "channel_sync_state", "media_records")
            .map { db.number("SELECT COUNT(*) FROM $it") }
        // 新手机已有自己的记录：编号恰好相同，不能被覆盖。
        db.sent("img_1", "mine.jpg", 1, time, 1, 900, channel = KEY_B)
        db.writableDatabase.execSQL("INSERT INTO channel_sync_state VALUES('$KEY_A','2026-01-01','2026-01-01')")
        val before = counts()
        check(rejected { RecordsMove(db).inspect(bytes.inputStream(), key("another password")) })
        check(rejected { RecordsMove(db).inspect(bytes.copyOf(bytes.size - 40).inputStream(), key()) } && counts() == before)
        // 文件整体能正常解密，但普通文件被错误登记为多段。拒绝整次导入，不留下部分记录。
        val invalid = ByteArrayOutputStream()
        SyncDbHelper(old).use { source ->
            source.writableDatabase.execSQL("UPDATE cloud_files SET form='document' WHERE media_id='vid_5'")
            RecordsMove(source).export(gallery, invalid, key())
        }
        check(rejected { RecordsMove(db).import(new.cacheDir, { invalid.toByteArray().inputStream() }, key()) })
        check(counts() == before)
        output.putString("records_document_parts", "PASS: 多段普通文件拒绝导入，原有记录不变")
        var opens = 0
        check(RecordsMove(db).import(new.cacheDir, { check(++opens == 1); bytes.inputStream() }, key()) == summary)
        val after = counts()
        check(after == listOf(4L, 8L, 5L, 7L, 1L, 1L, 1L)) { "导入后条数 $after" }
        RecordsMove(db).import(new.cacheDir, { bytes.inputStream() }, key())
        check(counts() == after) { "重复导入后条数变为 ${counts()}" }
        check(db.number("SELECT COUNT(*) FROM sync_log WHERE media_id='img_1' AND file_name='mine.jpg'") == 1L)
        check(db.getChannelState("-1000000000001").lastMediaDate == "2026-01-01")
        val volumes = db.cloudFilesFor(listOf(RecordsMove.movedId("vid_5"))).values.single()
        check(volumes.complete && volumes.target.crc == 55L && volumes.restoredAt == null &&
            db.cloudParts(volumes.id).map { it.file.fileId } == listOf("file-60-0", "file-60-1", "file-60-2"))
        check(db.restorableCloudCount() == 5 && db.recordingDelivery("doc-1", KEY_B)?.state == "sent" && db.recordingDelivery("doc-2", KEY_B) == null)
        output.putString("records_export_import", "PASS: 日志、取回凭证、录音和日期完整带走，重复导入不变，不覆盖新手机已有记录")

        // 认出：时间相同、FAT 的两秒误差、时间变了但内容相同。不认：大小或内容不同、编辑过、旧手机失败或没发过的。
        var reads = 0
        val phone = listOf(item("img_n1", "a.jpg", 100, time + 2), item("img_n2", "gone.mp4", 500, 9), item("img_n3", "a.jpg", 101, time),
            item("img_n4", "a.jpg", 100, time + 90), item("img_n5", "edited.jpg", 222, time + 9), item("img_n6", "early.jpg", 300, time + 60),
            item("img_n7", "failed.jpg", 600, time + 6), item("img_n8", "unsent.jpg", 400, time + 4), item("img_n9", "early.jpg", 300, time + 3),
            item("img_1", "a.jpg", 100, time))
        val wait = CarriedMetadataWait()
        val pending = sequenceOf(phone.first().copy(size = 0, modified = 0))
        check(wait.retryAt(db, sequenceOf(item("other", "other.jpg", 0, 0)), 100) == null)
        check(wait.retryAt(db, pending, 200) == 450L)
        check(wait.retryAt(db, phone.asSequence(), 282) == null)
        check(wait.retryAt(db, pending, 300) == 550L)
        check(wait.retryAt(db, pending, 1790) == 1800L)
        check(wait.retryAt(db, pending, 1800) == null && wait.retryAt(db, pending, 2000) == null)
        check(wait.retryAt(db, phone.asSequence(), 2100) == null)
        check(db.adoptCarried(phone.asSequence()) == setOf("img_n1", "img_n9"))
        output.putString("records_live_metadata", "PASS: 同名零字节首帧等到元数据补齐，不同名不等待，持续异常不续期")
        val adopted = db.adoptCarried(phone.asSequence()) { reads++; if (it.id == "img_n2") 55 else 12345 }
        check(db.number("SELECT COUNT(*) FROM carried_media WHERE name='cropped.jpg'") == 0L)
        check(db.number("SELECT modified FROM carried_media WHERE name='touched.jpg'") == time + 8) { "应带走发送当时的时间" }
        check(adopted == setOf("img_n2") && reads == 2) { "认出 $adopted，读取 $reads 次" }
        check(db.getDoneRecords().filterValues { it == "ok" }.keys == setOf("img_1", "img_n1", "img_n2", "img_n9"))
        check(counts()[1] == after[1]) { "认出文件不应写成今天发送" }
        // 正在等回执的文件不动。
        db.beginPendingDelivery("img_p", "a.jpg", KEY_A, "2023-11-14", false, LogMediaScope.HISTORY)
        check(db.adoptCarried(sequenceOf(item("img_p", "a.jpg", 100, time))).isEmpty())
        output.putString("records_recognised", "PASS: 时间或内容相同才算发过，拿不准的照常发送")

        // 再换一次手机：之前带来的记录也要能继续带走。
        val again = ByteArrayOutputStream()
        val second = RecordsMove(db).export(phone.map { if (it.id == "img_n1") it.copy(modified = time) else it }, again, key())
        check(second.media >= 5 && second.cloud == 5 && second.recordings == 1) { "第二次导出 $second" }
        // 第二台手机的相册保留原时间，第三台手机重写了时间，仍应能依据第一台手机的校验值认出。
        val third = RecoveryTestContext(new)
        try {
            SyncDbHelper(third).use { db3 ->
                RecordsMove(db3).import(third.cacheDir, { again.toByteArray().inputStream() }, key())
                val retimed = item("img_third", "a.jpg", 100, time + 500)
                check(db3.adoptCarried(sequenceOf(retimed)) { 11L } == setOf(retimed.id)) { "再次换机丢失校验值" }
            }
        } finally { third.cleanUp() }
        val same = counts()
        RecordsMove(db).import(new.cacheDir, { again.toByteArray().inputStream() }, key())
        check(counts().drop(1) == same.drop(1)) { "导回同一台手机后条数由 $same 变为 ${counts()}" }
    }
}

/** 大量文件的耗时和正确性。两万个的耗时已单独测过，日常回归用五千个。 */
private fun checkMany(big: Context, copy: Context, output: Bundle) {
    val total = 5_000
    val gallery = List(total) { item("img_$it", "IMG_$it.jpg", 1000L + it, 1_600_000_000L + it) }
    val file = File(big.cacheDir, "records-many.tgrecords")
    try {
        val began = SystemClock.elapsedRealtime()
        val summary = SyncDbHelper(big).use { db ->
            val w = db.writableDatabase
            w.beginTransaction()
            try {
                for (item in gallery) {
                    w.execSQL("INSERT INTO media_records(media_id,file_name,status,detail,updated_at,log_scope) VALUES(?,?,'ok','',?,'history')",
                        arrayOf<Any>(item.id, item.name, item.modified))
                    w.execSQL("INSERT INTO sync_log(media_id,file_name,status,detail,updated_at,log_scope,alert_target_key) VALUES(?,?,'ok','',?,'history',?)",
                        arrayOf<Any>(item.id, item.name, item.modified, KEY_A))
                }
                w.execSQL("""INSERT INTO cloud_files(media_id,channel_key,bot_id,file_name,size,crc,form,parts,saved_at,created_at)
                    SELECT media_id,'$KEY_A',$BOT,file_name,updated_at-1600000000+1000,5,'document',1,updated_at*1000,updated_at FROM media_records""")
                w.execSQL("INSERT INTO cloud_parts SELECT id,1,'file-'||hex(randomblob(35)),id,10,'document' FROM cloud_files")
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
            val start = SystemClock.elapsedRealtime()
            file.outputStream().use { RecordsMove(db).export(gallery, it, key()) }.also {
                output.putString("records_export_ms", "${SystemClock.elapsedRealtime() - start}，准备 ${start - began}，文件 ${file.length() / 1024} KB")
            }
        }
        check(summary == RecordsSummary(total, total, total, 0)) { "$summary" }
        SyncDbHelper(copy).use { db ->
            val secret = key()
            var writing = false
            val stopped = runCatching {
                RecordsMove(db) {
                    if (writing && db.number("SELECT COUNT(*) FROM carried_media") > 300)
                        throw java.util.concurrent.CancellationException()
                }.import(copy.cacheDir, { file.inputStream() }, secret) { writing = true }
            }
            check(stopped.exceptionOrNull() is java.util.concurrent.CancellationException)
            check(db.number("SELECT COUNT(*) FROM carried_media") == 0L) { "中断后留下了部分已发送记录" }
            val start = SystemClock.elapsedRealtime()
            var inspected = start
            RecordsMove(db).import(copy.cacheDir, { file.inputStream() }, secret) { inspected = SystemClock.elapsedRealtime() }
            val imported = SystemClock.elapsedRealtime()
            check(db.adoptCarried(gallery.asSequence().map { it.copy(id = "new_${it.id}") }).size == total)
            val matched = SystemClock.elapsedRealtime()
            check(db.adoptCarried(gallery.asSequence().map { it.copy(id = "none_${it.id}", size = it.size + 1) }).isEmpty())
            output.putString("records_import_ms", "检查 ${inspected - start}，写入 ${imported - inspected}，认出 ${matched - imported}，不匹配时 ${SystemClock.elapsedRealtime() - matched}")
        }
        output.putString("records_many", "PASS: $total 个文件导出、导入、认出全部正确")
    } finally { file.delete() }
}

private fun checkService(f: OptionFixture, output: Bundle) {
    val ctx = f.ctx
    f.configure()
    check(ForwardingRoutes.saveBotToken(ctx, ForwardingRoutes.botToken(ctx), history = true))
    UploadNetwork.testLink = UploadNetwork.Link.WIFI
    val stamp = System.nanoTime()
    val target = RealtimeTarget(-1000123456797, RealtimeTargetKind.CHANNEL, "离线测试", null)
    check(ForwardingRoutes.save(ctx, ForwardingOptions(ForwardingMode.UNIFIED, emptyMap(), target), ForwardingRoutes.historyBotToken(ctx)))
    val names = listOf("same", "retimed", "changed", "fresh").map { "move-$it-$stamp.jpg" }
    val data = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).map(::image)
    val ids = names.indices.map { ContentUris.parseId(f.insert(names[it], data[it])) }
    val scanned = GalleryScanner(ctx).scan(CancellationSignal()) { }.items.associateBy { ContentUris.parseId(it.uri) }
    SyncDbHelper(ctx).use { db ->
        fun carry(index: Int, modified: Long, sum: Long) = scanned.getValue(ids[index]).let {
            db.writableDatabase.execSQL("INSERT INTO carried_media VALUES(?,?,?,?)", arrayOf<Any>(it.name, it.size, it.modified + modified, sum))
        }
        carry(0, 0, 1)
        carry(1, -5_000, crc(data[1]))
        carry(2, -5_000, crc(data[2]) xor 1)
    }
    ctx.startForegroundService(Intent(ctx, SyncService::class.java))
    f.await("补传没发过的照片", 60) { f.sent.map { it.first }.containsAll(names.drop(2)) }
    f.await("历史补传结束", 60) { SyncService.awaitStoppedForRules(0) }
    val mine = f.sent.map { it.first }.filter { it in names }
    check(mine.sorted() == names.drop(2).sorted()) { "实际发送 $mine" }

    // 实时：搬家工具还在往里复制旧照片。时间相同的跳过，不读内容；新拍的照常发送。
    f.start()
    val copied = image(Color.CYAN)
    val name = "move-copied-$stamp.jpg"
    val now = System.currentTimeMillis() / 1000
    SyncDbHelper(ctx).use { db ->
        for (second in now - 2..now + 40 step 2) db.writableDatabase.execSQL("INSERT INTO carried_media VALUES(?,?,?,NULL)",
            arrayOf<Any>(name, copied.size, second))
    }
    val copiedUri = f.insert(name, copied)
    val live = "move-live-$stamp.jpg"
    f.insert(live, image(Color.MAGENTA))
    f.await("新照片照常发送") { f.sent.any { it.first == live } }
    Thread.sleep(2_000)
    check(f.sent.none { it.first == name }) {
        val row = GalleryScanner(ctx).scan(CancellationSignal()) { }.items.firstOrNull { it.uri == copiedUri }
        "带来的记录没有拦住已发过的照片，大小 ${row?.size}/${copied.size}，修改时间偏移 ${row?.modified?.minus(now)} 秒，入库偏移 ${row?.added?.minus(now)} 秒"
    }
    SyncService.pause(ctx)
    f.await("停止同步") { SyncService.awaitStoppedForRules(0) }
    output.putString("records_service_skip", "PASS: 补传和实时都会跳过已发过的照片，内容不同的照常发送")
}

@Suppress("DEPRECATION")
private fun serviceRunning(ctx: Context) = ctx.getSystemService(android.app.ActivityManager::class.java)
    .getRunningServices(100).any { it.service.className == RecordsMoveService::class.java.name }

private fun checkPage(test: Instrumentation, f: OptionFixture, output: Bundle) {
    val ctx = f.ctx
    val file = File(ctx.cacheDir, "records-page.tgrecords")
    val page = test.startActivitySync(Intent(ctx, RecordsMoveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RecordsMoveActivity
    try {
        val status = page.findViewById<TextView>(R.id.recordsMoveStatus)
        fun shown(what: String, text: String) = f.await(what, 60) { !RecordsMoveJob.busy && status.visibility == View.VISIBLE && text in status.text }
        f.picture("records-move")
        test.runOnMainSync { page.findViewById<Button>(R.id.btnRecordsExport).performClick() }
        fun fields(): List<EditText> = WindowInspector.getGlobalWindowViews().flatMap { root ->
            fun walk(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { walk(view.getChildAt(it)) } else emptyList()
            walk(root)
        }.filterIsInstance<EditText>().filter { it.isShown }
        f.await("密码对话框") { fields().size == 2 }
        test.runOnMainSync {
            val field = fields().first()
            val positive = field.rootView.findViewById<Button>(android.R.id.button1)
            val problem = field.rootView.findViewById<TextView>(R.id.recordsPasswordError)
            field.setText("short")
            positive.performClick()
            check(problem.text == ctx.getString(R.string.transfer_bad_pw))
            field.setText(PASSWORD)
            positive.performClick()
            check(problem.text == ctx.getString(R.string.transfer_mismatch) && RecordsMoveJob.secret == null)
            field.rootView.findViewById<Button>(android.R.id.button2).performClick()
        }
        val began = SystemClock.elapsedRealtime()
        test.runOnMainSync { RecordsMoveJob.export(page, Uri.fromFile(file), PASSWORD.toCharArray()) }
        shown("导出完成", file.name)
        output.putString("records_key_ms", "正式轮数下导出并核对共 ${SystemClock.elapsedRealtime() - began} 毫秒")
        f.picture("records-exported")
        check(file.length() > 100)
        test.runOnMainSync { RecordsMoveJob.import(page, Uri.fromFile(file), "wrong password".toCharArray()) }
        shown("密码错误", ctx.getString(R.string.records_move_rejected))
        test.runOnMainSync { RecordsMoveJob.import(page, Uri.fromFile(file), PASSWORD.toCharArray()) }
        shown("导入完成", ctx.getString(R.string.records_move_imported).substringBefore('，'))
        // 上一步补传过的照片都在相册里，数量不能显示为 0。
        val counted = checkNotNull(RecordsMoveJob.note).args
        check(counted.size == 3 && counted[1] as Int >= 4) { "认出数量 ${counted.toList()}" }
        f.picture("records-imported")
        output.putString("records_page", "PASS: 密码校验、导出后核对、密码错误提示和导入结果")
        f.await("保持运行的服务已停止") { !serviceRunning(ctx) }

        // 导入期间开始同步：先等导入完成，再照常运行；同步运行时不能开始导出。
        test.runOnMainSync {
            RecordsMoveJob.import(page, Uri.fromFile(file), PASSWORD.toCharArray())
            check(RecordsMoveJob.busy)
        }
        f.start()
        var overlapped = false
        while (RecordsMoveJob.busy) {
            overlapped = overlapped || SyncService.snapshot.scanComplete
            Thread.sleep(20)
        }
        check(!overlapped) { "导入没完成就开始扫描" }
        f.await("导入后继续同步") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        val other = File(ctx.cacheDir, "records-blocked.tgrecords")
        test.runOnMainSync { RecordsMoveJob.export(page, Uri.fromFile(other), PASSWORD.toCharArray()) }
        check(!RecordsMoveJob.busy && RecordsMoveJob.note?.text == R.string.records_move_stop_first && !other.exists())
        SyncService.pause(ctx)
        f.await("停止同步") { SyncService.awaitStoppedForRules(0) }

        // 要求完整原件但没有地点权限时，读不了内容只算没认出来，不能让整个同步停下。
        val picture = GalleryScanner(ctx).scan(CancellationSignal()) { }.items.first()
        val prefs = ctx.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("gallery_require_original_attachment", true).commit()
        try {
            if (!MainActivity.hasPhotoLocationAccess(ctx)) check(carriedCrc(ctx, picture) { } == null)
            val stopped = runCatching { carriedCrc(ctx, picture.copy(uri = picture.uri)) { throw java.util.concurrent.CancellationException() } }
            check(MainActivity.hasPhotoLocationAccess(ctx).not() || stopped.exceptionOrNull() is java.util.concurrent.CancellationException)
        } finally { prefs.edit().remove("gallery_require_original_attachment").commit() }
        check(carriedCrc(ctx, picture.copy(uri = Uri.parse("content://media/external/images/media/999999999"))) { } == null)
        output.putString("records_safeguards", "PASS: 导入与同步互相等待，读不了的文件不影响同步，结束后服务停止")
    } finally {
        file.delete()
        test.runOnMainSync { page.finish() }
    }
}
