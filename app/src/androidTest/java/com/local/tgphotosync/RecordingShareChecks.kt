package com.local.tgphotosync

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.sin

/** 两段一秒的合成 WAV，文件名与长度相同、音调不同。只在预览包及临时离线 AVD 运行。 */
internal fun checkRecordingShare(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    val name = "memo.wav"
    fun sound(hz: Int, samples: Int = 8000): ByteArray {
        val wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(samples * 2)
        repeat(samples) { wav.putShort((3500 * sin(2.0 * PI * it * hz / 8000)).toInt().toShort()) }
        return wav.array()
    }
    val a = sound(440)
    val b = sound(770)
    check(!a.contentEquals(b) && a.size == b.size)
    val created = ArrayList<Uri>()
    val target = (-10_000_000_000L - SystemClock.uptimeMillis()).toString()
    val other = (target.toLong() - 77L).toString()
    val token = System.currentTimeMillis().toString() + ":" + UUID.randomUUID()
    val intent = Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
    fun queued() = SharedRecordings.files(ctx)
    fun waitFor(label: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < end) { "Share test timeout: $label" }
            Thread.sleep(60)
        }
    }
    fun find(id: Int) = WindowInspector.getGlobalWindowViews().asReversed()
        .mapNotNull { it.findViewById<TextView>(id) }.firstOrNull { it.isShown }
    fun click(stringId: Int, id: Int = android.R.id.button1, requirePreview: Boolean = false) {
        waitFor(ctx.resources.getResourceEntryName(stringId)) {
            var ok = false
            test.runOnMainSync {
                ok = find(id)?.text?.toString() == ctx.getString(stringId) &&
                    (!requirePreview || find(android.R.id.button1)?.text == ctx.getString(R.string.recording_share_confirm))
            }
            ok
        }
        var action = Result.success(Unit)
        test.runOnMainSync {
            action = runCatching {
                if (requirePreview) {
                    val message = requireNotNull(find(android.R.id.message)).text.toString()
                    check(name in message && ctx.savedForwardingTargetLabel(target) in message && target !in message)
                }
                check(requireNotNull(find(id)).performClick())
            }
        }
        action.getOrThrow()
        test.waitForIdleSync()
    }
    fun share(uris: List<Uri>, grant: Boolean = true): Activity {
        val action = Intent(ctx, RecordingShareActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            this.action = Intent.ACTION_SEND_MULTIPLE
            type = "audio/wav"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            clipData = ClipData.newUri(ctx.contentResolver, name, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            if (grant) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return test.startActivitySync(action).also {
            check(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
    }
    val received = CopyOnWriteArrayList<ByteArray>()
    interceptRecordingReceipts { method, body ->
        check(method == "sendDocument")
        val wire = body.toString(Charsets.ISO_8859_1)
        check("name=\"chat_id\"\r\n\r\n$target\r\n" in wire)
        val boundary = wire.substringBefore("\r\n").removePrefix("--")
        val original = wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
            .removeSuffix("\r\n--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
        received.add(original)
        JSONObject(TelegramReceiptFixtures.document(4200 + received.size, target.toLong())).apply {
            getJSONObject("result").getJSONObject("document").put("file_name", name).put("mime_type", "audio/wav")
                .put("file_size", original.size)
        }.toString()
    }
    try {
        val first = insertAudio(ctx, name, a, "audio/wav", created, subdir = "/a")
        val second = insertAudio(ctx, name, b, "audio/wav", created, subdir = "/b")
        val both = listOf(first, second)
        check(SharedRecordings.prepare(ctx, both).items.isEmpty())
        check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
        check(RealtimeSyncSettings.setTarget(ctx, target, token))
        check(RecordingAccess.setEnabled(ctx, LiveRouteSlot.FIRST, true))
        check(SharedRecordings.prepare(ctx, List(51) { first }).error == ctx.getString(R.string.recording_share_limit))
        // 创建时标为写入中，避免关闭已发布文件后的异步扫描覆盖测试设置。
        val pending = insertAudio(ctx, "building.wav", a, "audio/wav", created, subdir = "/pending", pending = true)
        val column = MediaStore.MediaColumns.IS_PENDING
        check(ctx.contentResolver.query(pending, arrayOf(column), null, null, null)?.use {
            it.moveToFirst() && it.getInt(0) == 1
        } == true) { "Synthetic recording was not pending at creation" }
        check(SharedRecordings.prepare(ctx, listOf(pending)).items.isEmpty())
        check(ctx.contentResolver.update(pending, android.content.ContentValues().apply {
            put(column, 0)
        }, null, null) == 1)
        waitFor("published recording accepted") {
            SharedRecordings.prepare(ctx, listOf(pending)).items.singleOrNull()?.size == a.size.toLong()
        }
        val selection = SharedRecordings.prepare(ctx, both)
        check(selection.items.map { it.name } == listOf(name, name))
        val changing = insertAudio(ctx, name, a, "audio/wav", created, subdir = "/in-progress")
        // MediaStore 在关闭写入流后异步刷新大小。先等到明确的旧值，再制造一次大小改变。
        fun knownSize(bytes: Int) = SharedRecordings.prepare(ctx, listOf(changing))
            .items.singleOrNull()?.size == bytes.toLong()
        waitFor("first published size") { knownSize(a.size) }
        val oldSize = SharedRecordings.prepare(ctx, listOf(changing))
        val updated = sound(660, 10_000)
        ctx.contentResolver.openOutputStream(changing, "wt")!!.use { it.write(updated) }
        waitFor("updated size") { knownSize(updated.size) }
        check(SharedRecordings.accept(ctx, oldSize) is SharedRecordings.Result.Rejected)
        check(queued().isEmpty())
        val changed = SharedRecordings.prepare(ctx, listOf(first, changing))
        check(SharedRecordings.accept(ctx, changed) == SharedRecordings.Result.Accepted(2))
        check(queued().size == 2)
        queued().forEach { SharedRecordings.remove(ctx, it) }
        val distinct = insertAudio(ctx, "other.wav", b, "audio/wav", created, subdir = "/control")
        val control = SharedRecordings.prepare(ctx, listOf(first, distinct))
        check(SharedRecordings.accept(ctx, control) == SharedRecordings.Result.Accepted(2))
        check(queued().size == 2)
        queued().forEach { SharedRecordings.remove(ctx, it) }
        output.putString("share_source_changed", "PASS")
        share(both, grant = false)
        click(R.string.recording_share_ok)
        share(both)
        click(R.string.cancel_action, android.R.id.button2, requirePreview = true)
        check(queued().isEmpty() && received.isEmpty())
        output.putString("share_consent", "PASS")
        share(both)
        click(R.string.recording_share_confirm, requirePreview = true)
        click(R.string.recording_share_ok)
        val docs = queued()
        check(docs.size == 2 && docs.map { it.documentId }.distinct().size == 2)
        check(docs.all { it.name == name && it.size == a.size.toLong() })
        check(SharedRecordings.accept(ctx, selection) == SharedRecordings.Result.Accepted(0, 2))
        check(queued().size == 2)
        // 两次导入交错时，清理和扫描不应影响另一条临时文件。
        docs.forEach { SharedRecordings.remove(ctx, it) }
        val imports = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val futures = List(2) { imports.submit<SharedRecordings.Result> { SharedRecordings.accept(ctx, selection) } }
            val results = futures.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) as SharedRecordings.Result.Accepted }
            check(results.sumOf { it.count } == 2 && results.sumOf { it.duplicates } == 2)
            check(queued().size == 2)
        } finally {
            imports.shutdownNow()
        }
        output.putString("share_identity", "PASS")

        // 已确认的来源不能跟着设置改投；旧预览也不能用于确认已变化的配置。
        check(RealtimeSyncSettings.setTarget(ctx, other, token))
        check(SharedRecordings.accept(ctx, selection) is SharedRecordings.Result.Rejected)
        val previous = RealtimePhotoSources.load(ctx)
        check(RealtimePhotoSources.save(ctx, setOf(PhotoOrigin.CAMERA)))
        RecordingRelay.testConnectionRetry = TelegramConnectionRetry({})
        fun start() {
            ctx.startForegroundService(intent)
            waitFor("start") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
            SyncService.requestRecordingScan()
        }
        fun stop() {
            ctx.stopService(intent)
            waitFor("stop") { !SyncService.snapshot.running }
        }
        start()
        waitFor("held") { RecordingRelay.status == ctx.getString(R.string.recording_share_held) }
        check(queued().size == 2 && received.isEmpty())
        stop()
        output.putString("share_destination_bound", "PASS")
        check(RealtimeSyncSettings.setTarget(ctx, target, token))
        start()
        waitFor("two different files") { received.size == 2 && queued().isEmpty() }
        check(received.count { it.contentEquals(a) } == 1 && received.count { it.contentEquals(b) } == 1)
        check(ctx.contentResolver.openInputStream(first)!!.use { it.readBytes() }.contentEquals(a))
        check(ctx.contentResolver.openInputStream(second)!!.use { it.readBytes() }.contentEquals(b))
        // 两个再次分享的副本应通过送达账本去重，不重复发出。
        check(SharedRecordings.accept(ctx, selection) is SharedRecordings.Result.Accepted)
        waitFor("duplicates") { queued().isEmpty() }
        check(received.size == 2)
        stop()
        output.putString("share_delivery", "PASS")
        RealtimePhotoSources.save(ctx, previous)

        val legacy = File(SharedRecordings.dir(ctx), name).apply { writeBytes(sound(330)) }
        check(queued().isEmpty() && SharedRecordings.legacy(ctx) == listOf(legacy))
        val guide = test.startActivitySync(RecordingAccessActivity.intent(ctx, LiveRouteSlot.FIRST)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        click(R.string.recording_share_legacy, R.id.btnReviewSharedRecordings)
        click(R.string.cancel_action, android.R.id.button2, requirePreview = true)
        check(legacy.exists() && queued().isEmpty())
        click(R.string.recording_share_legacy, R.id.btnReviewSharedRecordings)
        click(R.string.recording_share_confirm, requirePreview = true)
        click(R.string.recording_share_ok)
        check(!legacy.exists() && queued().single().name == name)
        test.runOnMainSync { guide.finish() }
        output.putString("share_legacy", "PASS")
    } finally {
        ctx.stopService(intent)
        RecordingRelay.testConnectionRetry = null
        created.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
        SharedRecordings.dir(ctx).deleteRecursively()
    }
}
