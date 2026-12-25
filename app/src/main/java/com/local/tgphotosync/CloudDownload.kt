package com.local.tgphotosync

import android.content.Context
import androidx.annotation.StringRes
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

/** 取回失败。文字使用界面资源，中英文各有一份。 */
internal class CloudFailure(@StringRes val text: Int, vararg val args: Any) : Exception() {
    fun describe(context: Context): String = RuntimeText.display(context.getString(text, *args))
    override val message: String get() = "cloud-$text"
}

/**
 * 通过机器人接口下载单个文件（官方上限 20 MB）。下载到临时文件，字节数核对无误后才改名，
 * 中断后已完成的分卷可以直接复用。
 * 逐卷下载再拼接的流程参考 Avithegod2010/photogrambot（MIT）的 restore.ts。
 */
internal class TelegramFileClient(
    context: Context, private val token: String, private val checkActive: () -> Unit,
    private val backoffMs: (Int) -> Long = { attempt -> 2_000L shl (attempt - 1).coerceAtMost(4) }
) {
    private val transport = TelegramRouteTransport(context)
    private val rate = TelegramRateGate(context, token)
    @Volatile private var connection: HttpsURLConnection? = null

    fun cancel() {
        val active = connection ?: return
        Thread { active.disconnect() }.start()
    }

    /** 文件超过机器人下载上限时返回 false，其余失败抛出异常。 */
    fun download(file: StoredFile, target: File, progress: (Long) -> Unit): Boolean {
        var failures = 0
        while (true) {
            checkActive()
            try {
                val path = locate(file.fileId) ?: return false
                if (fetch(path, file.bytes, target, progress)) return true
                // 下载地址可能刚好过期，重新获取一次。
                if (++failures >= MAX_ATTEMPTS) throw CloudFailure(R.string.cloud_error_missing)
            } catch (error: IOException) {
                checkActive()
                if (++failures >= MAX_ATTEMPTS)
                    throw CloudFailure(R.string.cloud_error_network, TelegramNetworkIssue.describe(error))
            }
            pause(backoffMs(failures))
        }
    }

    private fun pause(milliseconds: Long) {
        var left = milliseconds
        while (left > 0) {
            checkActive()
            Thread.sleep(left.coerceAtMost(RATE_WAIT_SLICE_MS))
            left -= RATE_WAIT_SLICE_MS
        }
    }

    private fun awaitRate() {
        while (true) {
            checkActive()
            val wait = rate.serverWaitRemainingMs()
            if (wait <= 0) return
            Thread.sleep(wait.coerceAtMost(RATE_WAIT_SLICE_MS))
        }
    }

    private fun locate(fileId: String): String? {
        while (true) {
            awaitRate()
            val body = "file_id=${URLEncoder.encode(fileId, "UTF-8")}".toByteArray()
            val (status, raw) = exchange({ configure -> transport.connect(token, "getFile", configure) }, body) { conn, code ->
                code to ((if (code in 200..299) conn.inputStream else conn.errorStream)?.use(::readText) ?: "")
            }
            val reply = try { JSONObject(raw) } catch (_: JSONException) { throw IOException("getFile") }
            if (reply.optBoolean("ok")) {
                return reply.optJSONObject("result")?.optString("file_path")?.takeIf { it.isNotBlank() }
                    ?: throw IOException("getFile")
            }
            val code = reply.optInt("error_code", status)
            val description = reply.optString("description").lowercase()
            when {
                code == 429 -> rate.deferAll(clampRetryAfter(reply.optJSONObject("parameters")?.optInt("retry_after")))
                "too big" in description -> return null
                code == 401 || code == 404 -> throw CloudFailure(R.string.cloud_error_token)
                code in 400..499 && "temporarily" !in description -> throw CloudFailure(R.string.cloud_error_missing)
                else -> throw IOException("getFile $code")
            }
        }
    }

    /** 返回 false 表示地址失效，需要重新获取。 */
    private fun fetch(path: String, expected: Long, target: File, progress: (Long) -> Unit): Boolean {
        awaitRate()
        val partial = File(target.path + ".tmp")
        try {
            val complete = exchange({ configure -> transport.connectFile(token, path, configure) }, null) { conn, code ->
                when (code) {
                    200 -> Unit
                    429 -> { rate.deferAll(clampRetryAfter(conn.getHeaderFieldInt("Retry-After", 0))); throw IOException("429") }
                    in 400..499 -> return@exchange false
                    else -> throw IOException("HTTP $code")
                }
                val announced = conn.contentLengthLong
                val limit = maxOf(expected, announced, SplitArchive.RESTORABLE_SINGLE_BYTES + 1_048_576L)
                val size = conn.inputStream.use { copyTo(it, partial, limit, progress) }
                if (size == 0L || (announced >= 0 && size != announced)) throw IOException("length")
                if (expected > 0 && size != expected) throw CloudFailure(R.string.cloud_error_mismatch)
                true
            }
            if (!complete) return false
            if (target.exists() && !target.delete() || !partial.renameTo(target)) throw CloudFailure(R.string.cloud_error_storage)
            return true
        } finally {
            partial.delete()
        }
    }

    private fun copyTo(input: InputStream, partial: File, limit: Long, progress: (Long) -> Unit): Long {
        val output = try { FileOutputStream(partial) } catch (_: IOException) { throw CloudFailure(R.string.cloud_error_storage) }
        output.use { out ->
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                if (size > limit) throw CloudFailure(R.string.cloud_error_mismatch)
                // 写入失败是手机空间问题，不能按网络故障反复重下。
                try { out.write(buffer, 0, count) } catch (_: IOException) { throw CloudFailure(R.string.cloud_error_storage) }
                progress(size)
            }
            return size
        }
    }

    private fun <T> exchange(
        open: ((HttpsURLConnection) -> Unit) -> TelegramRoutedConnection, body: ByteArray?,
        read: (HttpsURLConnection, Int) -> T
    ): T {
        try {
            val routed = open { conn ->
                connection = conn
                conn.readTimeout = 60_000
                if (body != null) {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    conn.setFixedLengthStreamingMode(body.size)
                }
            }
            checkActive()
            val conn = routed.connection
            if (body != null) conn.outputStream.use { it.write(body) }
            return read(conn, conn.responseCode)
        } finally {
            connection?.disconnect()
            connection = null
        }
    }

    private fun readText(input: InputStream): String {
        val bytes = ByteArray(64 * 1024)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) return String(bytes, 0, size, Charsets.UTF_8)
            size += count
        }
        throw IOException("reply")
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
    }
}

/** 从频道读到的一条带文件的消息。 */
internal data class ArchivedMessage(
    val id: Long, val sentAt: Long, val name: String, val caption: String, val files: List<StoredFile>
)

/** 增强通道报告的错误，message 已转成给用户看的中文。 */
internal open class EnhancedFailure(message: String) : IOException(message)

/** 增强通道的两项取回能力，只有专业版提供。离线测试替换为假实现。 */
internal interface EnhancedArchive {
    fun ready(context: Context): Boolean
    fun connect(context: Context, token: String)
    fun download(file: StoredFile, target: File, checkActive: () -> Unit, progress: (Long) -> Unit)
    /** 读取编号 [first] 起连续 [count] 条消息，不存在或不含文件的不返回。[seen] 报告实际存在的消息数。 */
    fun messages(chatId: Long, first: Long, count: Int, seen: (Int) -> Unit): List<ArchivedMessage>

    companion object {
        @Volatile var current: EnhancedArchive = EditionFeatures.archive
    }
}
