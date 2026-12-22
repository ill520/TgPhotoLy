package com.local.tgphotosync

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.Locale
import java.util.zip.CRC32

/**
 * 超限文件分卷（用户 2026-12-16 确认「全部用分卷压缩包」）：
 * 超过机器人 49.5 MiB 上限的照片、视频和录音不改画质，原件以「存储」方式装进一个标准 ZIP，
 * 再按 48 MiB 切成 .zip.001、.zip.002……依次发送，每卷配文标注「分卷 几/几」。
 * 接收方下载全部分卷后，用 7-Zip、ZArchiver 等打开 .001 即可解压出与原件逐字节相同的文件。
 *
 * 采用单文件 ZIP（无 Zip64），所以原件上限为 3.5 GiB，留出离 4 GiB 格式上限足够的余量。
 */
internal object SplitArchive {
    const val VOLUME_BYTES = 48L * 1024 * 1024
    const val MAX_ORIGINAL_BYTES = 3584L * 1024 * 1024

    /** 仅供离线测试用小样片模拟超限文件；正式运行始终等于 Telegram 机器人上限与 48 MiB。 */
    @Volatile internal var threshold = MAX_MEDIA_BYTES
    @Volatile internal var volumeBytes = VOLUME_BYTES

    /** 超过机器人单文件上限时改用分卷。 */
    fun needed(size: Long) = size > threshold

    fun tooLarge(size: Long) = size > MAX_ORIGINAL_BYTES

    /** 同一原件、同一接收方的进度键。原件内容（大小与 CRC）变化时自然换成新键，从第 1 卷重新发送。 */
    fun progressKey(source: String, size: Long, crc: Long, target: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$source|$size|$crc|$target".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }
}

/** 单个原件对应的 ZIP 分卷布局：本地文件头 + 原件字节 + 中央目录 + 目录结尾。 */
internal class SplitArchiveLayout(originalName: String, val size: Long, val crc: Long, time: LocalDateTime) {
    val entryName: String = originalName.replace('/', '_').replace('\\', '_').ifBlank { "media" }
    private val nameBytes = entryName.toByteArray(Charsets.UTF_8)
    private val dosTime: Int
    private val dosDate: Int
    /** 每卷字节数，创建时确定，同一原件的所有卷保持一致。 */
    val volume: Long = SplitArchive.volumeBytes
    val header: ByteArray
    val footer: ByteArray
    val total: Long
    val count: Int

    init {
        require(size in 0..SplitArchive.MAX_ORIGINAL_BYTES)
        val stamp = if (time.year < 1980) LocalDateTime.of(1980, 1, 1, 0, 0) else time
        dosTime = (stamp.hour shl 11) or (stamp.minute shl 5) or (stamp.second / 2)
        dosDate = ((stamp.year - 1980) shl 9) or (stamp.monthValue shl 5) or stamp.dayOfMonth
        header = Bytes().apply {
            int(0x04034b50); short(20); short(UTF8_NAMES); short(0); short(dosTime); short(dosDate)
            int(crc.toInt()); int(size.toInt()); int(size.toInt()); short(nameBytes.size); short(0); raw(nameBytes)
        }.toByteArray()
        val directory = Bytes().apply {
            int(0x02014b50); short(20); short(20); short(UTF8_NAMES); short(0); short(dosTime); short(dosDate)
            int(crc.toInt()); int(size.toInt()); int(size.toInt()); short(nameBytes.size); short(0); short(0)
            short(0); short(0); int(0); int(0); raw(nameBytes)
        }.toByteArray()
        val directoryOffset = header.size + size
        footer = directory + Bytes().apply {
            int(0x06054b50); short(0); short(0); short(1); short(1)
            int(directory.size); int(directoryOffset.toInt()); short(0)
        }.toByteArray()
        total = header.size + size + footer.size
        count = ((total + volume - 1) / volume).toInt()
    }

    fun volumeName(index: Int): String = String.format(Locale.ROOT, "%s.zip.%03d", entryName, index)

    fun volumeLength(index: Int): Long {
        require(index in 1..count)
        val start = (index - 1) * volume
        return minOf(volume, total - start)
    }

    private class Bytes : java.io.ByteArrayOutputStream() {
        fun short(value: Int) { write(value and 0xff); write((value ushr 8) and 0xff) }
        fun int(value: Int) { short(value and 0xffff); short((value ushr 16) and 0xffff) }
        fun raw(value: ByteArray) = write(value, 0, value.size)
    }

    private companion object {
        // 通用标志第 11 位：文件名按 UTF-8 编码，中文文件名在各解压软件里不会乱码。
        const val UTF8_NAMES = 0x0800
    }
}

/**
 * 顺序读取原件并逐卷写出。必须按 1、2、3……的顺序调用 [write]，已发送过的卷可写入空输出只做校验。
 * 写到中央目录前核对本遍读取的字节数和 CRC 与第一遍一致，原件中途被改动时拒绝发出最后的目录，
 * 已发出的前几卷也就无法被误解压成残缺文件。
 */
internal class SplitArchiveWriter(
    private val layout: SplitArchiveLayout,
    private val input: InputStream,
    private val checkActive: () -> Unit
) {
    private val crc = CRC32()
    private val buffer = ByteArray(64 * 1024)
    private var position = 0L
    private var next = 1

    fun write(index: Int, out: OutputStream) {
        check(index == next) { "分卷必须按顺序写出" }
        next++
        val end = (index - 1) * layout.volume + layout.volumeLength(index)
        val dataStart = layout.header.size.toLong()
        val dataEnd = dataStart + layout.size
        while (position < end) {
            checkActive()
            when {
                position < dataStart -> {
                    val count = (minOf(end, dataStart) - position).toInt()
                    out.write(layout.header, position.toInt(), count)
                    position += count
                }
                position < dataEnd -> {
                    val want = minOf(buffer.size.toLong(), minOf(end, dataEnd) - position).toInt()
                    val read = try { input.read(buffer, 0, want) } catch (_: IOException) {
                        throw MediaFailure("无法读取媒体内容。")
                    }
                    if (read < 0) throw changed()
                    crc.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    position += read
                }
                else -> {
                    if (position == dataEnd) verifyData()
                    val offset = (position - dataEnd).toInt()
                    val count = (end - position).toInt()
                    out.write(layout.footer, offset, count)
                    position += count
                }
            }
        }
    }

    private fun verifyData() {
        val extra = try { input.read() } catch (_: IOException) { throw MediaFailure("无法读取媒体内容。") }
        if (extra >= 0 || crc.value != layout.crc) throw changed()
    }

    private fun changed() = MediaFailure("分卷期间原件发生变化，请等文件保存完成后重试。", code = "MEDIA-CHANGED")
}

/** 记录每个原件对每个接收方已确认送达到第几卷，中断后从下一卷继续，不重复发送前面的卷。 */
internal class SplitArchiveProgress(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun sent(key: String): Int = prefs.getString(key, null)?.substringBefore('|')?.toIntOrNull() ?: 0

    // 兼容旧进度 index|timestamp。卷号和引用编号在同一次写入中提交。
    fun replyTo(key: String): Long? = prefs.getString(key, null)?.split('|')?.getOrNull(2)
        ?.toLongOrNull()?.takeIf { it > 0 }

    fun mark(key: String, index: Int, replyTo: Long? = null) {
        val now = System.currentTimeMillis()
        val editor = prefs.edit()
        // 顺带清理两周前中断且再未继续的记录，避免长期积累。
        prefs.all.forEach { (other, value) ->
            val stamp = (value as? String)?.substringAfter('|', "")?.substringBefore('|')?.toLongOrNull() ?: 0L
            if (other != key && now - stamp > KEEP_MS) editor.remove(other)
        }
        val record = if (replyTo == null) "$index|$now" else "$index|$now|$replyTo"
        if (!editor.putString(key, record).commit())
            throw MediaFailure("无法保存分卷进度，请检查手机剩余空间。", code = "MEDIA-STAGE")
    }

    fun clear(key: String) {
        prefs.edit().remove(key).apply()
    }

    private companion object {
        const val PREFS = "split_archive_progress"
        const val KEEP_MS = 14L * 24 * 60 * 60_000
    }
}
