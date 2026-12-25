package com.local.tgphotosync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** 设置页的一次性任务。无开机恢复、无自动补传，不回退到任何其他机器人的凭据。 */
internal object RecordingHistory {
    internal class Batch(val folder: Uri, val target: String, val token: String, val until: Long) {
        var problem: String? = null
    }

    @Volatile private var cancel: (() -> Unit)? = null
    val active get() = cancel != null
    @Volatile var status = ""
        private set

    fun allowed(tree: Uri): Boolean {
        if (tree.scheme != "content" || RecordingAccess.judge(tree) is RecordingAccess.Choice.Rejected) return false
        val path = DocumentsContract.getTreeDocumentId(tree).substringAfter(':', "").trim('/')
        return !path.equals("Android", ignoreCase = true) && path.split('/').none { it in setOf("", ".", "..") }
    }

    fun ready(context: Context): Boolean = RecordingAccess.folder(context)?.let(::allowed) == true &&
        RecordingAccess.state(context) == RecordingAccessState.READY

    @Synchronized
    fun start(context: Context, token: String, target: String): Boolean {
        val app = context.applicationContext
        val folder = RecordingAccess.folder(app) ?: return false
        val id = target.toLongOrNull() ?: return false
        if (active || !ready(app) || id == 0L || id.toString() != target ||
            id !in -(1L shl 52) + 1 until (1L shl 52)) return false
        val valid = try { ForwardingRoutes.usableToken(app, token) } catch (_: IllegalArgumentException) { return false }
        val now = System.currentTimeMillis()
        val live = SyncService.snapshot.recordingStartedAtMs?.takeIf { RecordingAccess.anyEnabled(app) }
        val until = if (live == null) now else minOf(now, maxOf(live, RecordingAccess.since(app)))
        val batch = Batch(folder, target, valid, until)
        val relay = RecordingRelay(app, { TelegramConnectionRetry({ message ->
            if (message != null) status = app.getString(if (UploadNetwork.waitsForWifi(app)) R.string.recording_batch_wifi
                else R.string.recording_batch_network)
        }, hasNetwork = { !UploadNetwork.waitsForWifi(app) }, offlineIssue = { TelegramNetworkIssue.WIFI }) }, batch) { false }
        status = app.getString(R.string.recording_batch_scan)
        val worker = Thread({
            try {
                transfer(app, batch, relay)
            } catch (_: InterruptedException) {
                status = app.getString(R.string.recording_batch_stopped)
            } catch (_: SecurityException) {
                status = app.getString(R.string.recording_history_need_folder)
            } catch (_: IOException) {
                status = app.getString(R.string.recording_batch_unreadable)
            } catch (_: android.database.sqlite.SQLiteException) {
                status = app.getString(R.string.recording_batch_storage)
            } finally {
                synchronized(this) {
                    cancel = null
                }
            }
        }, "TgPhotoLy-recording-history")
        cancel = { relay.stop(); worker.interrupt() }
        worker.start()
        return true
    }

    @Synchronized
    fun stop() {
        cancel?.invoke()
    }

    private fun transfer(app: Context, batch: Batch, relay: RecordingRelay) {
        fun snapshot(): List<RecordingDocument> {
            if (Thread.currentThread().isInterrupted || RecordingAccess.folder(app) != batch.folder) throw InterruptedException()
            if (!ready(app)) throw SecurityException()
            return RecordingAccess.files(app)
        }
        // 两次只读快照排除正在写入或被替换的文件。只处理第一次清单，期间新增文件不入队。
        val first = snapshot()
        // 实时录音正在运行时，两边各管一半：修改时间虽新、其实早就录完的旧录音归这里。
        val now = System.currentTimeMillis()
        val candidates = first.filter { it.size > 0 && (it.modified in 1L until batch.until ||
                it.modified in 1L..now && it.recordedBefore(batch.until) { recordingFacts(app, it) }) }
            .sortedWith(compareBy({ it.recordedAt }, { it.documentId }))
        var skipped = first.count { it.modified <= 0 || it.size <= 0 }
        var sent = 0
        var previous = 0
        if (candidates.isNotEmpty()) {
            val key = telegramChannelKey(batch.target)
            SyncDbHelper(app).use { db ->
                fun delivered(file: RecordingDocument) = db.recordingDelivery(file.documentId, key)?.let {
                    it.state == "sent" && it.size == file.size
                } == true
                val queued = HashMap<RecordingDocument, RecordingFingerprint>()
                for ((index, file) in candidates.withIndex()) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (delivered(file)) continue
                    status = app.getString(R.string.recording_batch_checking, index + 1, candidates.size)
                    try {
                        queued[file] = relay.captureHistory(file)
                    } catch (_: MediaFailure) {
                        // 读取失败的条目没有指纹，下面按单条跳过。
                    } catch (_: IOException) {
                        // 同上。中断、失去授权和数据库错误仍交给任务处理。
                    }
                }
                if (queued.isNotEmpty()) Thread.sleep(RecordingRelay.stableMs)
                val stable = snapshot().toHashSet()
                // 两次快照和所有原件的指纹仍在首个请求前固定。普通录音先发，各队内保持录制顺序。
                val (archives, ordinary) = candidates.partition { SplitArchive.needed(it.size) }
                for ((index, file) in (ordinary + archives).withIndex()) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    status = app.getString(R.string.recording_batch_progress, index + 1, candidates.size)
                    val fingerprint = queued.remove(file)
                    when {
                        delivered(file) -> previous++
                        file !in stable || fingerprint == null -> skipped++
                        else -> {
                            // 只按本次中断原因重试。回执不明时，即使网络恰好切换也不能追加发送。
                            for (attempt in 1..5) {
                                try {
                                    relay.sendHistory(db, file, fingerprint)
                                    break
                                } catch (failure: MediaFailure) {
                                    if (failure.code != TelegramNetworkIssue.WIFI.code) break
                                }
                            }
                            if (delivered(file)) sent++ else skipped++
                            batch.problem?.let { status = it; return }
                        }
                    }
                }
            }
        }
        status = app.getString(R.string.recording_batch_done, sent, previous, skipped)
    }
}
