package com.local.tgphotosync

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.EditText
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection

/**
 * 录音同步：实时只发启动后新增的录音，历史录音单独启动、使用独立配置，写完才发、不重复；
 * 回执丢失时补发一次并标「（补）」；授权失效后暂停。全程离线，合成录音文件，不读取真实录音。
 */
internal fun checkRecordingSync(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    checkRecordingRules()
    // 发送次数只在大小变化时清零：修改时间被系统改写不能让失败次数归零，否则同一条录音会无限重发。
    SyncDbHelper(ctx).use { db ->
        val id = "ledger-check:" + System.nanoTime()
        val doc = RecordingDocument(Uri.parse("content://offline/ledger"), id, "a.m4a", 100, 1_000)
        try {
            check(db.beginRecordingDelivery(doc, "k") == 1)
            db.finishRecordingDelivery(id, "k", "unconfirmed", "离线")
            check(db.beginRecordingDelivery(doc.copy(modified = 9_000), "k") == 2) { "修改时间变化后次数被清零" }
            check(db.beginRecordingDelivery(doc.copy(size = 200), "k") == 1) { "大小变化应视为新版本" }
        } finally {
            db.writableDatabase.delete("recording_deliveries", "document_id=?", arrayOf(id))
        }
    }
    output.putString("recording_rules", "PASS: 文件夹选择判断正确，红米通话、微信、QQ 录音分类正确，通话时间识别正确，发送次数只在内容变化时清零")

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    val target = "-1000123456791"
    val historyToken = "2:offlineHistory"
    val historyTarget = "-1000123456793"
    val manualHistory = AtomicBoolean(false)
    check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
    val laterYear = java.time.Year.now().value + 1
    val laterTarget = RealtimeTarget(target.toLong(), RealtimeTargetKind.CHANNEL, "来年录音", null)
    check(ForwardingRoutes.saveBotToken(ctx, token, history = true))
    check(ForwardingRoutes.save(ctx, ForwardingOptions(ForwardingMode.BY_YEAR,
        mapOf(laterYear.toString() to laterTarget), null), token))
    check(RealtimeSyncSettings.setTarget(ctx, target, token))
    val previousSources = RealtimePhotoSources.load(ctx)
    val folder = File(ctx.cacheDir, "recording-fixture").apply { deleteRecursively(); mkdirs() }
    val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMIUI%2Fsound_recorder")
    val granted = AtomicBoolean(true)
    val files = CopyOnWriteArrayList<RecordingDocument>()
    // 模拟两分钟前已授权。授权后、点击实时同步前产生的文件同样属于历史。
    val since = System.currentTimeMillis() - 120_000L
    fun put(relative: String, name: String, bytes: ByteArray, modified: Long = System.currentTimeMillis()): RecordingDocument {
        val file = File(folder, name).apply { writeBytes(bytes); setLastModified(modified) }
        val doc = RecordingDocument(Uri.fromFile(file), "primary:MIUI/sound_recorder/$relative$name", name,
            bytes.size.toLong(), modified)
        // 模拟写入线程与主线程会同时更新清单：Kotlin 的 removeAll 在并发下不是原子操作，可能挤掉别的条目，必须加锁。
        synchronized(files) {
            files.removeAll { it.documentId == doc.documentId }
            files.add(doc)
        }
        return doc
    }
    val oldName = "张三(13800000000)_20261201090000.mp3"
    // 实时录音的文件名带当前时间，否则会按录音时间归为历史。
    val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
    // 样本读不出时长，电脑繁忙时服务可能晚几秒才启动。留出一分钟，确保名字里的时间在开启之后。
    val callTime = LocalDateTime.now().withNano(0).plusMinutes(1)
    fun fresh(prefix: String, seconds: Long) = "${prefix}_${callTime.plusSeconds(seconds).format(stamp)}"
    val callName = fresh("张三(13800000000)", 0) + ".mp3"
    val wechatName = fresh("微信录音 李四", 1) + ".aac"
    val qqName = fresh("QQ录音 王五", 2) + ".aac"
    val lateName = fresh("微信录音 赵六", 3) + ".aac"
    val callBytes = ByteArray(6000) { (it % 251).toByte() }
    val wechatBytes = ByteArray(3000) { (it % 13).toByte() }
    val qqBytes = ByteArray(2000) { (it % 7).toByte() }
    val old = put("call_rec/", oldName, ByteArray(500), since - 3_600_000L)
    val olderName = "微信录音 历史_20261130080000.aac"
    val older = put("app_rec/", olderName, ByteArray(400) { 5 }, since - 7_200_000L)
    val beforeStart = put("app_rec/", "微信录音 启动之前_20261202103000.aac", ByteArray(450) { 4 }, since + 60_000L)

    val arrived = CopyOnWriteArrayList<String>()
    val captions = ConcurrentHashMap<String, MutableList<String>>()
    val bodies = ConcurrentHashMap<String, ByteArray>()
    val loseFirstQqReceipt = AtomicBoolean(true)
    val splitName = "微信录音 分卷_${laterYear}0601120000.aac"
    val legacyName = "微信录音 旧进度_${laterYear}0601120100.aac"
    val multiName = "微信录音 多组_${laterYear}0601120200.aac"
    val ordinaryName = "微信录音 普通_${laterYear}0601120300.aac"
    val sharedName = "微信录音 组间分享_${laterYear}0601120400.aac"
    val sharedBytes = ByteArray(510) { 23 }
    val sharedHash = SharedRecordings.matchingId(sharedBytes.inputStream()) {}.substringAfterLast(':')
    val multiBytes = ByteArray(12 * 1_024 + 200) { (it % 241).toByte() }
    val firstGroupMessage = AtomicInteger()
    val historyName = "微信录音 历史分卷_20261201123000.aac"
    val key = telegramChannelKey(target)
    val sharedFolder = File(SharedRecordings.dir(ctx), "$key-$sharedHash")
    check(!sharedFolder.exists())
    fun progressKey(doc: RecordingDocument, bytes: ByteArray): String {
        val crc = CRC32().apply { update(bytes) }.value
        return SplitArchive.progressKey("recording:${doc.documentId}", doc.size, crc, key, SplitArchive.volumeBytes)
    }
    val groups = CopyOnWriteArrayList<List<String>>()
    val nextId = AtomicInteger(8600)
    val rescanned = AtomicBoolean(false)
    val swappedName = "甲(13800000000)_20261201120000.mp3"
    val renamedName = "乙(13800000000)_20261201121000.mp3"
    val changedVolume = "丙(13800000000)_20261201122000.mp3"
    val block = 1024 * 1024
    val recoveredName = "微信录音 断线恢复_20261130070000.aac"
    val uncertainName = "微信录音 回执不明_20261130071000.aac"
    val wifiRequests = AtomicInteger(-1)
    interceptRecordingReceipts(expectedToken = { if (manualHistory.get()) historyToken else token }, onDisconnect = {
        // 首次请求写入被拦截，连接关闭时 Wi-Fi 已恢复，早于上层任务判断是否补发。
        if (wifiRequests.get() >= 0 && wifiRequests.getAndIncrement() == 0) UploadNetwork.testLink = UploadNetwork.Link.WIFI
    }) { method, body ->
        if (manualHistory.get() && method != "sendDocument" && method != "sendMediaGroup") {
            val bot = JSONObject().put("id", 2).put("is_bot", true)
            val info = when (method) {
                "getChat" -> JSONObject().put("id", historyTarget.toLong()).put("type", "channel").put("title", "离线历史")
                "getMe" -> bot
                "getChatMember" -> JSONObject().put("user", bot).put("status", "administrator").put("can_post_messages", true)
                else -> error("意外的核验操作 $method")
            }
            return@interceptRecordingReceipts JSONObject().put("ok", true).put("result", info).toString()
        }
        val wire = body.toString(Charsets.ISO_8859_1)
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        val destination = if (manualHistory.get()) historyTarget else target
        check(wire.contains("name=\"chat_id\"\r\n\r\n$destination\r\n"))
        if (method == "sendMediaGroup") {
            val (parts, reply) = parseRecordingGroup(wire, boundary)
            val names = parts.map { it.name }
            groups.add(names)
            val firstId = nextId.get() + 1
            if (names.first() == "$multiName.zip.011") {
                val anchor = firstGroupMessage.get().toLong()
                check(anchor > 0 && reply?.getLong("message_id") == anchor) { "后组未引用前组首条消息" }
                val saved = SplitArchiveProgress(ctx)
                val savedKey = progressKey(files.single { it.name == multiName }, multiBytes)
                check(saved.sent(savedKey) == 10 && saved.replyTo(savedKey) == anchor) { "卷号与引用编号未一起保存" }
            } else {
                check(reply == null) { "首组或无引用编号的旧进度不应引用其他消息" }
                if (names.first() == "$multiName.zip.001") {
                    firstGroupMessage.set(firstId)
                    // 第一组已发出，模拟刚刚确认并写完的分享副本。下一组应主动重查，无需手动唤醒。
                    check(sharedFolder.mkdirs())
                    File(sharedFolder, sharedName).writeBytes(sharedBytes)
                }
            }
            for (part in parts) {
                captions.getOrPut(part.name) { CopyOnWriteArrayList() }.add(part.caption)
                bodies[part.name] = part.bytes
            }
            val result = volumeGroupReceipt(parts.map { it.name to it.bytes.size.toLong() }, parts.first().caption,
                destination.toLong(), firstId)
            nextId.addAndGet(parts.size)
            if (groups.size == 1) {
                // 整组已写完，但回执缺最后一项。关闭再勾选并移出文件，撤权期间不得重试。
                result.remove(result.length() - 1)
                check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, false))
                files.removeAll { it.name == splitName }
                check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
                granted.set(false)
            } else {
                arrived.addAll(names)
            }
            return@interceptRecordingReceipts JSONObject().put("ok", true).put("result", result).toString()
        }
        check(method == "sendDocument") { "收到未预期的请求 $method" }
        val rawName = wire.substringAfter("filename=\"").substringBefore('"')
        val name = String(rawName.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val caption = String(wire.substringAfter("name=\"caption\"\r\n\r\n").substringBefore("\r\n--$boundary")
            .toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        val document = wire.substringAfter("filename=\"$rawName\"").substringAfter("\r\n\r\n")
            .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
        captions.getOrPut(name) { CopyOnWriteArrayList() }.add(caption)
        bodies[name] = document
        // QQ 录音的第一次回执内容不完整，模拟回执丢失。
        if (name == qqName && loseFirstQqReceipt.getAndSet(false)) return@interceptRecordingReceipts "{\"ok\":true}"
        if (name == uncertainName) {
            UploadNetwork.testLink = UploadNetwork.Link.OTHER
            return@interceptRecordingReceipts "{\"ok\":true}"
        }
        arrived.add(name)
        if (manualHistory.get() && name == olderName) {
            // 第一个回执返回期间，替换一个同名、等长、时间戳也相同的排队文件。
            put("call_rec/", swappedName, ByteArray(400) { 99 }, old.modified)
            put("call_rec/", renamedName, ByteArray(401) { 4 }, old.modified + 1)
            // 历史队列已完成指纹采集。改写第二个块，整组都不能发出。
            java.io.RandomAccessFile(File(folder, changedVolume), "rw").use {
                it.seek(block + 100L)
                it.write(66)
            }
        }
        if (name == "stop-first.aac") check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, false))
        JSONObject(TelegramReceiptFixtures.document(nextId.incrementAndGet(), destination.toLong())).apply {
            getJSONObject("result").getJSONObject("document")
                .put("file_name", name).put("mime_type", "audio/mpeg").put("file_size", document.size)
        }.toString()
    }

    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun await(label: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${RecordingRelay.status} / ${RecordingHistory.status} / " +
                    "${RecordingRelay.trace} / 发送尝试 ${captions.mapValues { it.value.size }.values} / ${arrived.size}"
            }
            Thread.sleep(50)
        }
    }

    check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
    val previousSource = RecordingAccess.source
    RecordingAccess.source = object : RecordingAccess.Source {
        override fun granted(context: Context, tree: Uri) = granted.get()
        override fun list(context: Context, tree: Uri) = synchronized(files) {
            if (groups.isNotEmpty() && files.none { it.name == splitName }) rescanned.set(true)
            files.toList()
        }
    }
    check(RecordingAccess.prefs(ctx).edit().putString("folder", tree.toString()).putLong("since", since).commit())
    RecordingRelay.stableMs = 600L
    // 保持系统断网，只给进程内假连接放行；在服务启动前设好。
    RecordingRelay.testConnectionRetry = TelegramConnectionRetry({})
    Closeable {
        RecordingHistory.stop()
        await("结束历史录音任务") { !RecordingHistory.active }
        ctx.stopService(intent)
        await("结束测试服务") { !SyncService.snapshot.running }
        RecordingRelay.stableMs = RecordingRelay.STABLE_MS
        RecordingRelay.testConnectionRetry = null
        RecordingAccess.source = previousSource
        SplitArchive.load(ctx)
        RecordingAccess.prefs(ctx).edit().clear().commit()
        RealtimePhotoSources.save(ctx, previousSources)
        sharedFolder.deleteRecursively()
        folder.deleteRecursively()
    }.use {
        ctx.startForegroundService(intent)
        await("实时监听启动") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
        check(RecordingAccess.state(ctx) == RecordingAccessState.READY)
        check(RealtimeSyncSettings.recordingTargets(ctx).isEmpty()) { "未勾选录音时不应有录音接收方" }
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
        check(RealtimeSyncSettings.recordingTargets(ctx) == listOf(target))

        // 通话录音持续写入（大小和修改时间不断变化），确认未写完时不发送。
        val writing = AtomicBoolean(true)
        val writer = Thread {
            var length = 1000
            while (writing.get()) {
                put("call_rec/", callName, callBytes.copyOf(length))
                length = (length + 100).coerceAtMost(callBytes.size - 1)
                Thread.sleep(150)
            }
        }.apply { start() }
        put("app_rec/", wechatName, wechatBytes)
        await("微信录音送达") { wechatName in arrived }
        Thread.sleep(1_500)
        check(!captions.containsKey(callName)) { "通话录音仍在写入时就被发送" }
        writing.set(false)
        writer.join()
        put("call_rec/", callName, callBytes)
        SyncService.requestRecordingScan()
        await("通话录音写完后送达") { callName in arrived }
        check(bodies[callName]!!.contentEquals(callBytes)) { "通话录音发送的不是写完后的完整内容" }
        check(bodies[wechatName]!!.contentEquals(wechatBytes))
        val callCaption = captions.getValue(callName).single()
        check(callTime.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) in callCaption && "通话录音" in callCaption) { "通话录音配文不符：$callCaption" }
        check("微信录音" in captions.getValue(wechatName).single())

        // 回执丢失：自动补发一次，配文标「（补）」。
        put("app_rec/", qqName, qqBytes)
        await("QQ 录音补发后确认") { qqName in arrived }
        val qqCaptions = captions.getValue(qqName)
        check(qqCaptions.size == 2 && "（补）" !in qqCaptions[0] && "（补）" in qqCaptions[1] && "QQ录音" in qqCaptions[1]) {
            "回执丢失后的补发不符：$qqCaptions"
        }

        // 系统重新登记已知旧文件时，只刷新修改时间也不能让它变成实时新增。
        files.remove(beforeStart)
        files.add(beforeStart.copy(modified = System.currentTimeMillis()))
        // 云端重新下载或复制出来的旧录音：编号和修改时间都是新的，只有文件名或文件内部留着真实录音时间。
        val redownloaded = listOf("李四(13800000000)_20261130080000.mp3", "2026年08月25日 14点09分.m4a", "2026-11-30 08-00-00.m4a")
        redownloaded.forEach { put("cloud/", it, ByteArray(430) { 8 }) }
        // 开启前就录完的也算历史。开启时正在录、之后才录完的算新录音。
        fun wav(seconds: Int): ByteArray = java.nio.ByteBuffer.allocate(44 + seconds * 8_000).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + seconds * 8_000); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8_000); putInt(8_000); putShort(1); putShort(8)
            put("data".toByteArray()); putInt(seconds * 8_000)
        }.array()
        fun before(seconds: Long) = LocalDateTime.now().minusSeconds(seconds).format(stamp)
        val finishedName = "赵六(13800000000)_${before(900)}.wav"
        val ongoingName = "钱七(13800000000)_${before(900)}.wav"
        put("call_rec/", finishedName, wav(60))
        put("call_rec/", ongoingName, wav(900))
        // 已发过的录音换到别的文件夹，编号和修改时间都变了，也不能再发一次。
        put("moved/", callName, callBytes)
        // 多轮检查后不重复发送。
        repeat(3) {
            SyncService.requestRecordingScan()
            Thread.sleep(1_000)
        }
        check(!RecordingHistory.active)
        // 收到请求时回执还没落盘，要等发送记录确认后再核对。
        await("开启时正在录的通话送达") {
            ongoingName in arrived && SyncDbHelper(ctx).use { it.recordingSummary().sent == 4 }
        }
        check((listOf(oldName, olderName, beforeStart.name, finishedName) + redownloaded).none { captions.containsKey(it) }) {
            "实时同步发送了启动前的录音：${captions.keys}"
        }
        check(arrived.toList().sorted() == listOf(callName, ongoingName, qqName, wechatName).sorted()) { "实时录音清单不符：$arrived" }
        SyncDbHelper(ctx).use { helper ->
            val rows = helper.readableDatabase.rawQuery(
                "SELECT file_name, state, attempts FROM recording_deliveries ORDER BY file_name", null
            ).use { c -> buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getString(1), c.getInt(2))) } }
            check(rows.size == 4 && rows.all { it.second == "sent" }) { "录音发送记录不符：$rows" }
            check(rows.single { it.first == qqName }.third == 2 && rows.filter { it.first != qqName }.all { it.third == 1 })
            check(helper.recordingSummary().sent == 4)
        }
        output.putString("recording_realtime_delivery",
            "PASS: 只发启动后写完的新录音，排除启动前的文件和重新下载、修改时间变新的旧录音，配文正确，回执丢失后补发一次")

        // 授权失效：暂停发送并提示重新授权。
        granted.set(false)
        check(RecordingAccess.state(ctx) == RecordingAccessState.LOST)
        put("app_rec/", lateName, ByteArray(1500) { 3 })
        SyncService.requestRecordingScan()
        await("授权失效提示") { RecordingRelay.status?.contains("授权已失效") == true }
        Thread.sleep(2_000)
        check(!captions.containsKey(lateName)) { "授权失效后仍在发送录音" }
        // 重新授权后继续发送。
        granted.set(true)
        SyncService.requestRecordingScan()
        await("重新授权后继续发送") { lateName in arrived }
        val now = System.currentTimeMillis() - 5_000
        val first = synchronized(files) {
            put("app_rec/", "stop-second.aac", ByteArray(601) { 7 }, now + 1)
            put("app_rec/", "stop-first.aac", ByteArray(600) { 6 }, now)
        }
        SyncService.requestRecordingScan()
        await("收到首份后关闭录音来源") { !RecordingAccess.anyEnabled(ctx) && RecordingRelay.trace == "未运行或未勾选" }
        check("stop-second.aac" !in arrived) { "撤销后同批录音仍在发送" }
        SyncDbHelper(ctx).use { db ->
            check(db.recordingDelivery(first.documentId, key)?.state == "sent") { "撤销时丢失已写完请求的有效回执" }
        }

        // 文件名中的录音年份决定转发方向。缺项回执不能确认整组，也不能推进部分进度。
        check(RealtimeSyncSettings.useHistory(ctx))
        SplitArchive.threshold = 1_024L
        SplitArchive.volumeBytes = 1_024L
        files.clear()
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
        put("app_rec/", "no-target.aac", ByteArray(300))
        val splitBytes = ByteArray(2_200) { (it % 251).toByte() }
        val split = put("app_rec/", splitName, splitBytes)
        val splitParts = (1..3).map { "$splitName.zip.00$it" }
        val progress = SplitArchiveProgress(ctx)
        val splitKey = progressKey(split, splitBytes)
        check(RealtimeSyncSettings.recordingTargets(ctx).isEmpty())
        check(RealtimeSyncSettings.recordingTargets(ctx, laterYear) == listOf(target))
        await("分卷组回执不完整且授权失效") { !granted.get() && RecordingRelay.status?.contains("授权已失效") == true }
        check(groups == listOf(splitParts) && "no-target.aac" !in arrived)
        check(progress.sent(splitKey) == 0)
        checkRecordingZip(splitName, splitParts, bodies, splitBytes)
        SyncDbHelper(ctx).use { db ->
            check(db.recordingDelivery(split.documentId, key)?.state == "unconfirmed")
            granted.set(true)
            SyncService.requestRecordingScan()
            await("重新授权后扫描已移出目录的录音") { rescanned.get() }
            check(groups.size == 1 && splitParts.none { it in arrived })
            put("app_rec/", splitName, splitBytes)
            SyncService.requestRecordingScan()
            await("重新加入后整组补发") {
                db.recordingDelivery(split.documentId, key)?.state == "sent" && progress.sent(splitKey) == 0
            }
            check(groups == listOf(splitParts, splitParts))
            check(arrived.takeLast(3) == splitParts)
            checkRecordingZip(splitName, splitParts, bodies, splitBytes)
            val firstCaptions = captions.getValue(splitParts.first())
            check(firstCaptions.size == 2 && firstCaptions.none { "历史补传" in it })
            check("（补）" !in firstCaptions.first() && "（补）" in firstCaptions.last())

            // 模拟旧版已单卷确认 .001。只把剩余两卷组成一组，确认后清除进度。
            val legacy = synchronized(files) {
                put("app_rec/", legacyName, splitBytes).also { progress.mark(progressKey(it, splitBytes), 1) }
            }
            val legacyKey = progressKey(legacy, splitBytes)
            SyncService.requestRecordingScan()
            await("旧版断点续传剩余两卷") {
                db.recordingDelivery(legacy.documentId, key)?.state == "sent" && progress.sent(legacyKey) == 0
            }
            val remaining = listOf("$legacyName.zip.002", "$legacyName.zip.003")
            check(groups.size == 3 && groups.last() == remaining && "$legacyName.zip.001" !in captions.keys)

            val multi = synchronized(files) {
                val archive = put("app_rec/", multiName, multiBytes)
                put("app_rec/", ordinaryName, ByteArray(520) { 22 })
                archive
            }
            val multiKey = progressKey(multi, multiBytes)
            SyncService.requestRecordingScan()
            await("十三卷分两组引用发送", 120_000L) {
                db.recordingDelivery(multi.documentId, key)?.state == "sent" && progress.sent(multiKey) == 0
            }
            val allParts = (1..13).map { "$multiName.zip.${it.toString().padStart(3, '0')}" }
            check(groups.size == 5 && groups.takeLast(2) == allParts.chunked(10))
            val expected = listOf(ordinaryName) + allParts.take(10) + sharedName + allParts.drop(10)
            check(arrived.takeLast(expected.size) == expected && progress.replyTo(multiKey) == null)
            check(bodies.getValue(sharedName).contentEquals(sharedBytes) && !sharedFolder.exists())
            check("（补）" !in captions.getValue(allParts[10]).single())
            checkRecordingZip(multiName, allParts, bodies, multiBytes)
            // 每组确认后都要留下取回凭证，编号与收到的分卷逐一对应，并写入同步日志。
            val cloud = db.cloudFilesFor(listOf(RECORDING_LOG_PREFIX + multi.documentId)).values.single()
            check(cloud.complete && cloud.target.form == CloudForm.VOLUMES && db.cloudParts(cloud.id).size == 13)
            check(db.cloudParts(cloud.id).map { it.file.messageId }.let { it == it.sorted() && it.distinct().size == 13 })
            check(!checkNotNull(db.cloudFilesFor(listOf(RECORDING_LOG_PREFIX + legacy.documentId)).values.singleOrNull()).complete) {
                "旧版已发的第 1 卷没有凭证，不能显示为可取回"
            }
            check(db.getSyncLog(LogMediaScope.REALTIME, "ok").any { it.fileName == multiName })
        }
        output.putString("recording_group_reply", "PASS: 十三卷按 10+3 发送，第二组引用首组第一条，卷号与引用编号一同保存，合并解压原件一致")
        output.putString("recording_archive_yield", "PASS: 同批普通录音先发，首组后新到的已确认分享先于第二组发出，分卷继续且无补发标记")
        output.putString("recording_consent_and_year", "PASS: 按录音年份分流的三卷合组可还原，缺项回执撤权后暂停，重新授权整组补发，旧版断点只续传剩余两卷")
        output.putString("recording_access_lost", "PASS: 授权失效时暂停发送并提示重新授权，恢复授权后继续发送")

        // 独立历史任务：关闭实时和录音勾选，仅保留此前授权的合成目录，清单按乱序提供。
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, false))
        ctx.stopService(intent)
        await("实时停止") { !SyncService.snapshot.running }
        files.clear()
        files.addAll(listOf(beforeStart, old, older))
        SplitArchive.volumeBytes = block.toLong()
        put("call_rec/", swappedName, ByteArray(400) { 1 }, old.modified)
        put("call_rec/", renamedName, ByteArray(401) { 4 }, old.modified)
        put("call_rec/", changedVolume, ByteArray(2 * block + 4096) { 2 }, old.modified)
        val historyBytes = ByteArray(2 * block + 4096) { (it % 239).toByte() }
        put("app_rec/", historyName, historyBytes, old.modified)
        val historyParts = (1..3).map { "$historyName.zip.00$it" }
        put("app_rec/", "时间未知.aac", ByteArray(240), 0L)
        put("app_rec/", "启动之后.aac", ByteArray(245), System.currentTimeMillis() + 3_600_000L)
        val realtimeCount = arrived.size
        manualHistory.set(true)
        check(!RecordingHistory.start(ctx, "", historyTarget))
        check(!RecordingHistory.start(ctx, historyToken, ""))
        val screen = test.startActivitySync(Intent(ctx, RecordingHistoryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RecordingHistoryActivity
        val begin = screen.findViewById<View>(R.id.btnHistoryRecordingStart)
        test.runOnMainSync {
            check(!begin.isShown)
            screen.findViewById<EditText>(R.id.etHistoryRecordingToken).setText(historyToken)
            screen.findViewById<EditText>(R.id.etHistoryRecordingTarget).setText(historyTarget)
            screen.findViewById<View>(R.id.btnHistoryRecordingVerify).performClick()
        }
        await("独立核验完成") {
            var verified = false
            test.runOnMainSync { verified = begin.isShown }
            verified
        }
        check(arrived.size == realtimeCount && !RecordingHistory.active)
        val saved = ctx.getSharedPreferences("recording_history_route", Context.MODE_PRIVATE)
        check(BotTokenVault.isSealed(saved.getString("token", null).orEmpty()))
        check(saved.getString("target", null) == historyTarget && ForwardingRoutes.botToken(ctx) == token)
        test.runOnMainSync { begin.performClick() }
        check(RecordingHistory.active) { RecordingHistory.status }
        check(!RecordingHistory.start(ctx, historyToken, historyTarget))
        await("历史录音单次运行完成") { !RecordingHistory.active }
        val expectedHistory = listOf(olderName, oldName, beforeStart.name) + historyParts
        check(arrived.drop(realtimeCount) == expectedHistory) {
            "历史录音范围或顺序不符：${RecordingHistory.status}"
        }
        check(bodies.getValue(olderName).contentEquals(ByteArray(400) { 5 }))
        check("历史补传" in captions.getValue(olderName).single())
        check(groups.size == 6 && groups.last() == historyParts)
        checkRecordingZip(historyName, historyParts, bodies, historyBytes)
        check("历史补传" in captions.getValue(historyParts.first()).single())
        check(captions.keys.none { it == swappedName || it == renamedName || it.startsWith("$changedVolume.zip.") })
        check(File(ctx.cacheDir, "tgphotosync-media-stage").listFiles().isNullOrEmpty())
        files.removeAll { it.name in setOf(swappedName, renamedName, changedVolume) }
        output.putString("recording_history_changed", "PASS: 同名等长等时间替换、时间变化和排队后第二块改写均被拦截，后续三卷合组可还原")
        test.runOnMainSync { screen.finish() }
        test.waitForIdleSync()
        check(RecordingHistory.start(ctx, historyToken, historyTarget))
        RecordingHistory.stop()
        await("取消历史录音") { !RecordingHistory.active }
        check(RecordingHistory.start(ctx, historyToken, historyTarget))
        await("已确认录音去重") { !RecordingHistory.active }
        check(arrived.drop(realtimeCount) == expectedHistory && groups.size == 6)
        check(!SyncService.snapshot.running && !RecordingAccess.anyEnabled(ctx))
        output.putString("recording_history_manual", "PASS: 历史录音单独启动、独立令牌和目标，仅发启动前的有效录音，普通优先、队内按时序")

        files.clear()
        val recovered = put("app_rec/", recoveredName, ByteArray(400) { 9 }, old.modified)
        val uncertain = put("app_rec/", uncertainName, ByteArray(410) { 7 }, old.modified + 1)
        val previousWifi = UploadNetwork.wifiOnly(ctx)
        val previousLink = UploadNetwork.testLink
        try {
            // 假连接放行建连，首块由实际写入检查拦截。第二条则在完整交出请求后丢失回执并断网。
            UploadNetwork.setWifiOnly(ctx, true)
            UploadNetwork.testLink = UploadNetwork.Link.OTHER
            wifiRequests.set(0)
            check(RecordingHistory.start(ctx, historyToken, historyTarget))
            await("历史录音切换网络") { !RecordingHistory.active }
            check(wifiRequests.get() == 3) { "预计拦截一次、成功一次、回执不明一次，实际 ${wifiRequests.get()} 次" }
            SyncDbHelper(ctx).use { db ->
                val route = telegramChannelKey(historyTarget)
                val sent = checkNotNull(db.recordingDelivery(recovered.documentId, route))
                val unknown = checkNotNull(db.recordingDelivery(uncertain.documentId, route))
                check(sent.state == "sent" && sent.attempts == 1)
                check(unknown.state == "unconfirmed" && unknown.attempts == 1)
            }
            output.putString("recording_history_wifi", "PASS: 写入前断线并立即恢复可继续，回执不明遇断网未追加发送")
        } finally {
            wifiRequests.set(-1)
            UploadNetwork.testLink = previousLink
            UploadNetwork.setWifiOnly(ctx, previousWifi)
        }
    }
}

/** 文件组的正常回执，消息编号从 [firstId] 起连续。 */
internal fun volumeGroupReceipt(parts: List<Pair<String, Long>>, caption: String, chat: Long, firstId: Int): JSONArray {
    val result = JSONArray()
    parts.forEachIndexed { index, (name, size) ->
        val id = firstId + index
        val message = JSONObject(TelegramReceiptFixtures.document(id, chat, size)).getJSONObject("result")
            .put("media_group_id", "9000000$firstId")
        message.getJSONObject("document").put("file_name", name).put("file_id", "part-$id")
            .put("file_unique_id", "unique-$id").put("mime_type", "application/octet-stream")
        message.remove("caption_entities")
        if (index > 0) message.remove("caption") else message.put("caption", caption)
        result.put(message)
    }
    return result
}

internal data class RecordingGroupPart(val name: String, val caption: String, val bytes: ByteArray)

internal data class RecordingGroupRequest(val parts: List<RecordingGroupPart>, val reply: JSONObject?)

internal fun parseRecordingGroup(wire: String, boundary: String): RecordingGroupRequest {
    // ISO-8859-1 逐字节保留二进制附件，仅对 JSON 和文件名解码 UTF-8。
    fun utf8(value: String) = value.toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
    val raw = wire.split("--$boundary")
    check(raw.first().isEmpty() && raw.last() == "--\r\n")
    val fields = linkedMapOf<String, String>()
    for (part in raw.subList(1, raw.lastIndex)) {
        check(part.startsWith("\r\n") && part.endsWith("\r\n") && "\r\n\r\n" in part)
        val field = part.substringBefore("\r\n\r\n").substringAfter("name=\"").substringBefore('"')
        check(fields.put(field, part.dropLast(2)) == null) { "重复的文件组字段 $field" }
    }
    check("caption" !in fields)
    val reply = fields["reply_parameters"]?.let { JSONObject(utf8(it.substringAfter("\r\n\r\n"))) }
    val media = JSONArray(utf8(fields.getValue("media").substringAfter("\r\n\r\n")))
    check(media.length() in 2..10)
    val files = fields.filterValues { "filename=\"" in it.substringBefore("\r\n\r\n") }
    check(files.size == media.length())
    val parts = List(media.length()) { index ->
        val item = media.getJSONObject(index)
        val field = "part$index"
        check(item.getString("type") == "document" && item.getString("media") == "attach://$field")
        val caption = item.optString("caption")
        if (index == 0) {
            check(caption.isNotBlank() && item.getString("parse_mode") == "HTML")
        } else {
            check(!item.has("caption") && !item.has("parse_mode"))
        }
        val file = files.getValue(field)
        val name = utf8(file.substringBefore("\r\n\r\n").substringAfter("filename=\"").substringBefore('"'))
        RecordingGroupPart(name, caption, file.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
    }
    return RecordingGroupRequest(parts, reply)
}

private fun checkRecordingZip(name: String, parts: List<String>, bodies: Map<String, ByteArray>, expected: ByteArray) {
    val joined = ByteArrayOutputStream()
    parts.forEach { joined.write(bodies.getValue(it)) }
    ZipInputStream(joined.toByteArray().inputStream()).use { zip ->
        check(zip.nextEntry?.name == name)
        check(zip.readBytes().contentEquals(expected)) { "分卷解压后与合成录音不符" }
        check(zip.nextEntry == null)
    }
}

private fun checkRecordingRules() {
    fun tree(path: String, authority: String = RecordingAccess.AUTHORITY) =
        Uri.parse("content://$authority/tree/" + Uri.encode("primary:$path"))
    check(RecordingAccess.judge(tree("MIUI/sound_recorder")) == RecordingAccess.Choice.Recommended)
    for (path in listOf("", "Android", "Android/data", "Android/obb", "Music/../Android/data")) {
        check(!RecordingHistory.allowed(tree(path)))
    }
    check((RecordingAccess.judge(tree("MIUI/sound_recorder/call_rec")) as RecordingAccess.Choice.Partial).missing.contains("微信"))
    check((RecordingAccess.judge(tree("MIUI/sound_recorder/app_rec")) as RecordingAccess.Choice.Partial).missing.contains("通话"))
    check(RecordingAccess.judge(tree("Recordings")) == RecordingAccess.Choice.Unusual)
    for (bad in listOf("", "MIUI", "Android/data/com.android.soundrecorder/files")) {
        check(RecordingAccess.judge(tree(bad)) is RecordingAccess.Choice.Rejected) { "应拒绝：$bad" }
    }
    check(RecordingAccess.judge(tree("MIUI/sound_recorder", "invalid.example")) is RecordingAccess.Choice.Rejected)

    check(classifyRecording("张三(13800000000)_20261214103000.mp3", "MIUI/sound_recorder/call_rec/") == RecordingKind.CALL)
    check(classifyRecording("微信录音 李四_20261214110000.aac", "MIUI/sound_recorder/app_rec/") == RecordingKind.WECHAT)
    check(classifyRecording("QQ录音 王五_20261214120000.aac", "MIUI/sound_recorder/app_rec/") == RecordingKind.QQ)
    check(classifyRecording("2026年08月25日 14点09分.m4a", "MIUI/sound_recorder/") == RecordingKind.OTHER)
    val expected = LocalDateTime.of(2026, 12, 14, 10, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    check(recordingNameTime("张三(13800000000)_20261214103000.mp3") == expected)
    check(recordingNameTime("微信录音 李四_20261214103000.aac") == expected)
    check(recordingNameTime("随便.m4a") == null)
    fun latest(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() + 999
    for ((name, time) in mapOf(
        "张三(13800000000)_20261214103000.mp3" to latest(2026, 12, 14, 10, 30, 0),
        "20261214_1030.m4a" to latest(2026, 12, 14, 10, 30, 59), "张三-2612141030.mp3" to latest(2026, 12, 14, 10, 30, 59),
        "录音 张三_261214_103000.amr" to latest(2026, 12, 14, 10, 30, 0), "录音_20261214.m4a" to latest(2026, 12, 14, 23, 59, 59),
        "2026年08月25日 14点09分.m4a" to latest(2026, 8, 25, 14, 9, 59), "2026-12-01 03-04-05.m4a" to latest(2026, 12, 1, 3, 4, 5),
        // 分不清上下午时只看日期，不能把下午的新录音当成凌晨的旧录音。
        "2026-12-01 03.04.05 PM.m4a" to latest(2026, 12, 1, 23, 59, 59), "2026年12月1日 下午3点04分.m4a" to latest(2026, 12, 1, 23, 59, 59)))
        check(recordingNameLatest(name) == time) { "$name 识别为 ${recordingNameLatest(name)}，应为 $time" }
    for (name in listOf("标准录音 001.m4a", "13800000000.mp3", "20261399.m4a", "会议2026.m4a", "张三-13800000000.mp3", "座机-1010101010.mp3", "20261214103000123.mp3"))
        check(recordingNameLatest(name) == null) { "$name 不应识别出时间" }
    val start = latest(2026, 12, 14, 12, 0, 0)
    fun recording(name: String) = RecordingDocument(Uri.EMPTY, name, name, 1, start + 60_000)
    fun old(name: String, facts: RecordingFacts?) = recording(name).recordedBefore(start) { facts }
    check(old("a_20261214113000.mp3", null) && old("a_20261214113000.mp3", RecordingFacts(600_000, null)))
    check(!old("a_20261214113000.mp3", RecordingFacts(1_900_000, null)) && !old("a_20261214120001.mp3", null))
    // 名字里写着旧日期，文件内部却是开启之后才创建的，仍是新录音。私有目录读不出时长时不漏发。
    check(!recording("20261201项目例会.m4a").let { it.recordedBefore(start) { RecordingFacts(1, start + 1) } })
    check(!RecordingDocument(Uri.parse("${LockedRecordings.SCHEME}://a/b"), "b", "a_20261214113000.mp3", 1, start + 60_000).recordedBefore(start) { null })
    val day = 24 * 60 * 60_000L
    check(!old("标准录音 001.m4a", null) && !old("标准录音 001.m4a", RecordingFacts(1, start - day / 2)))
    check(old("标准录音 001.m4a", RecordingFacts(1, start - 3 * day)))
    check(acceptsRecording("a.mp3") && acceptsRecording("b.AAC") && !acceptsRecording(".a.mp3") && !acceptsRecording("c.txt"))
}

internal fun interceptRecordingReceipts(expectedToken: (() -> String)? = null, onDisconnect: () -> Unit = {},
                                        reply: (String, ByteArrayOutputStream) -> String) {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = error("应显式指定直连")

            override fun openConnection(url: URL, proxy: Proxy): URLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                expectedToken?.let { check(url.path.startsWith("/bot${it()}/")) { "使用了错误的录音令牌" } }
                return object : HttpsURLConnection(url) {
                    private val request = ByteArrayOutputStream()

                    override fun connect() {}
                    override fun disconnect() = onDisconnect()
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream(): ByteArrayOutputStream = request
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() =
                        reply(url.path.substringAfterLast('/'), request).byteInputStream()
                }
            }
        }
    }
}
