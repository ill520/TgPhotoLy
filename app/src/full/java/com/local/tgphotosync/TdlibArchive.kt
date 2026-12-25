package com.local.tgphotosync

import android.content.Context
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException

/**
 * 官方 TDLib（MTProto）通道，没有 20 MB 下载限制。需要用户在「增强通道」填写自己的应用编号和密钥。
 * 下载方式参考 kuuzeeai/gallery-tdlib（MIT）：用文件编号换取本地文件号，再交给 TDLib 下载。
 */
internal object TdlibArchive : EnhancedArchive {
    private const val POLL_MS = 500L
    private const val STALL_MS = 120_000L

    override fun ready(context: Context) = TdlibSettings.configured(context) && TdlibEngine.available()

    override fun connect(context: Context, token: String) {
        TdlibEngine.connect(context, token = token)
    }

    override fun download(file: StoredFile, target: File, checkActive: () -> Unit, progress: (Long) -> Unit) {
        val id = TdlibEngine.query(TdApi.GetRemoteFile(file.fileId, null)).id
        var finished = false
        try {
            var current = TdlibEngine.query(TdApi.DownloadFile(id, 16, 0, 0, false))
            var last = -1L
            var changedAt = System.nanoTime()
            var restarts = 0
            while (!current.local.isDownloadingCompleted) {
                checkActive()
                if (current.local.downloadedSize != last) {
                    last = current.local.downloadedSize
                    changedAt = System.nanoTime()
                    progress(last)
                } else if ((System.nanoTime() - changedAt) / 1_000_000 > STALL_MS) throw IOException("stalled")
                if (!current.local.isDownloadingActive) {
                    if (++restarts > 3) throw IOException("stopped")
                    TdlibEngine.query(TdApi.DownloadFile(id, 16, 0, 0, false))
                }
                Thread.sleep(POLL_MS)
                current = TdlibEngine.query(TdApi.GetFile(id))
            }
            val source = File(current.local.path)
            if (file.bytes > 0 && source.length() != file.bytes) throw CloudFailure(R.string.cloud_error_mismatch)
            val partial = File(target.path + ".tmp")
            try {
                source.inputStream().use { input -> partial.outputStream().use { input.copyTo(it) } }
                target.delete()
                if (!partial.renameTo(target)) throw IOException()
            } catch (_: IOException) {
                throw CloudFailure(R.string.cloud_error_storage)
            } finally {
                partial.delete()
            }
            finished = true
        } finally {
            // 不在 TDLib 目录里留副本。清理失败不影响已取回的文件。
            try {
                if (!finished) TdlibEngine.query(TdApi.CancelDownloadFile(id, false))
                TdlibEngine.query(TdApi.DeleteFile(id))
            } catch (_: IOException) { }
        }
    }

    override fun messages(chatId: Long, first: Long, count: Int, seen: (Int) -> Unit): List<ArchivedMessage> {
        TdlibEngine.query(TdApi.GetChat(chatId))
        // TDLib 的消息编号是服务器编号左移 20 位。
        val ids = LongArray(count) { (first + it) shl 20 }
        val found = TdlibEngine.query(TdApi.GetMessages(chatId, ids), 60_000L).messages.filterNotNull()
        seen(found.size)
        return found.mapNotNull { message ->
            fun stored(file: TdApi.File, role: String) =
                file.remote.id.takeIf { it.isNotBlank() }?.let { StoredFile(it, message.id ushr 20, file.size, role) }
            val sent = message.date * 1_000L
            when (val content = message.content) {
                is TdApi.MessageDocument -> stored(content.document.document, StoredFile.DOCUMENT)?.let {
                    ArchivedMessage(message.id ushr 20, sent, content.document.fileName, content.caption.text, listOf(it))
                }
                is TdApi.MessageVideo -> stored(content.video.video, StoredFile.DOCUMENT)?.let {
                    ArchivedMessage(message.id ushr 20, sent, content.video.fileName, content.caption.text, listOf(it))
                }
                is TdApi.MessagePhoto -> {
                    val photo = content.photo.sizes.maxByOrNull { it.width.toLong() * it.height }
                        ?.let { stored(it.photo, StoredFile.LIVE_PHOTO) }
                    val video = content.video?.let { stored(it.video, StoredFile.LIVE_VIDEO) }
                    if (photo == null || video == null) null
                    else ArchivedMessage(message.id ushr 20, sent, "", content.caption.text, listOf(photo, video))
                }
                else -> null
            }
        }.sortedBy { it.id }
    }
}
