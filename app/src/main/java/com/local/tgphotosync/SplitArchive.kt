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
 * 照片、视频和录音不改画质，原件以「存储」方式装进一个标准 ZIP，
 * 再切成 .zip.001、.zip.002……依次发送，每卷配文标注「分卷 几/几」。
 *
 * 默认 49.5 MiB 以内整个发送原件（用户 2026-12-23 确认），超过才切卷。
 * 机器人能上传 50 MB，却只能下载 20 MB，所以一律按 19 MiB 切卷，
 * 每卷都能用同一个机器人令牌下载并还原原件（做法参考 Avithegod2010/photogrambot，MIT）。
 * 用户可打开「便于取回」，改为超过 20 MB 就切卷。
 * 接收方下载全部分卷后，用 7-Zip、ZArchiver 等打开 .001 即可解压出与原件逐字节相同的文件。
 *
 * 原件大小不设上限（用户 2026-12-23 确认）。3.5 GiB 以内用普通 ZIP，与旧版逐字节相同，旧断点可以继续；
 * 更大的用 Zip64，7-Zip 等常见解压软件都能打开。
 */
internal object SplitArchive {
    /** 旧版的卷大小，只用于接着发送旧版留下的断点。 */
    const val VOLUME_BYTES = 48L * 1024 * 1024
    /** 普通 ZIP 最多记录 4 GiB，留出余量，超过这里改用 Zip64。 */
    const val ZIP32_BYTES = 3584L * 1024 * 1024
    /** 机器人下载上限为 20 MB。单文件门槛按十进制取整，分卷再留余量。 */
    const val RESTORABLE_SINGLE_BYTES = 20_000_000L
    /** 旧版发送的文件先按二进制 20 MB 尝试直接下载，被拒绝时再改用增强通道。 */
    const val DOWNLOAD_LIMIT_BYTES = 20L * 1024 * 1024
    const val RESTORABLE_VOLUME_BYTES = 19L * 1024 * 1024
    private const val KEY_RESTORABLE = "restorable_volumes"

    /** 由 [load] 按设置写入；离线测试可用小样片模拟超限文件。 */
    @Volatile internal var threshold = MAX_MEDIA_BYTES
    @Volatile internal var volumeBytes = RESTORABLE_VOLUME_BYTES

    private fun prefs(context: Context) =
        context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun restorable(context: Context) = prefs(context).getBoolean(KEY_RESTORABLE, false)

    fun setRestorable(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESTORABLE, enabled).apply()
        apply(enabled)
    }

    /** 进程启动时读取设置。正在发送的文件沿用各自开始时的卷大小。 */
    fun load(context: Context) = apply(restorable(context))

    private fun apply(restorable: Boolean) {
        threshold = if (restorable) RESTORABLE_SINGLE_BYTES else MAX_MEDIA_BYTES
        volumeBytes = RESTORABLE_VOLUME_BYTES
    }

    /** 超过当前单文件门槛时改用分卷。 */
    fun needed(size: Long) = size > threshold

    data class Measurement(val size: Long, val crc: Long)

    /** 第一遍只顺序读一次。传入的摘要可能已有相册版本信息，不在这里重置或取值。 */
    fun measure(
        input: InputStream, readError: String, digest: MessageDigest?, contentDigest: MessageDigest? = null,
        checkActive: () -> Unit
    ): Measurement {
        val crc = CRC32()
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            checkActive()
            val count = try { input.read(buffer) } catch (_: IOException) { throw MediaFailure(readError) }
            if (count < 0) return Measurement(size, crc.value)
            digest?.update(buffer, 0, count)
            contentDigest?.update(buffer, 0, count)
            crc.update(buffer, 0, count)
            size += count
        }
    }

    /** 同一原件、同一接收方的进度键。原件内容（大小与 CRC）变化时自然换成新键，从第 1 卷重新发送。 */
    fun progressKey(source: String, size: Long, crc: Long, target: String, volume: Long = VOLUME_BYTES): String {
        // 旧版固定 48 MiB，键里没有卷大小。其他卷大小单独成键，两种切法的断点不会混用。
        val layout = if (volume == VOLUME_BYTES) "" else "|$volume"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$source|$size|$crc|$target$layout".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    /** 已有断点时沿用当时的卷大小续发，否则按当前设置开始。返回进度键和卷大小。 */
    fun resume(progress: SplitArchiveProgress, source: String, size: Long, crc: Long, target: String): Pair<String, Long> {
        val current = volumeBytes
        val started = listOf(current, RESTORABLE_VOLUME_BYTES, VOLUME_BYTES).distinct()
            .map { progressKey(source, size, crc, target, it) to it }
        return started.firstOrNull { progress.sent(it.first) > 0 } ?: started.first()
    }
}

/** 单个原件对应的 ZIP 分卷布局：本地文件头 + 原件字节 + 中央目录 + 目录结尾。 */
internal class SplitArchiveLayout(
    originalName: String, val size: Long, val crc: Long, time: LocalDateTime,
    /** 每卷字节数，创建时确定，同一原件的所有卷保持一致。 */
    val volume: Long = SplitArchive.volumeBytes,
    zip64: Boolean = size > SplitArchive.ZIP32_BYTES
) {
    val entryName: String = originalName.replace('/', '_').replace('\\', '_').ifBlank { "media" }
    private val nameBytes = entryName.toByteArray(Charsets.UTF_8)
    private val dosTime: Int
    private val dosDate: Int
    val header: ByteArray
    val footer: ByteArray
    val total: Long
    val count: Int

    init {
        require(size >= 0 && (zip64 || size <= SplitArchive.ZIP32_BYTES))
        val stamp = if (time.year < 1980) LocalDateTime.of(1980, 1, 1, 0, 0) else time
        dosTime = (stamp.hour shl 11) or (stamp.minute shl 5) or (stamp.second / 2)
        dosDate = ((stamp.year - 1980) shl 9) or (stamp.monthValue shl 5) or stamp.dayOfMonth
        // 普通 ZIP 的大小字段只有 32 位。Zip64 把这些字段填满，真实大小写进扩展字段。
        val version = if (zip64) 45 else 20
        val shortSize = if (zip64) -1 else size.toInt()
        val extra = if (zip64) Bytes().apply { short(0x0001); short(16); long(size); long(size) }.toByteArray() else ByteArray(0)
        header = Bytes().apply {
            int(0x04034b50); short(version); short(UTF8_NAMES); short(0); short(dosTime); short(dosDate)
            int(crc.toInt()); int(shortSize); int(shortSize); short(nameBytes.size); short(extra.size); raw(nameBytes); raw(extra)
        }.toByteArray()
        val directory = Bytes().apply {
            int(0x02014b50); short(version); short(version); short(UTF8_NAMES); short(0); short(dosTime); short(dosDate)
            int(crc.toInt()); int(shortSize); int(shortSize); short(nameBytes.size); short(extra.size); short(0)
            short(0); short(0); int(0); int(0); raw(nameBytes); raw(extra)
        }.toByteArray()
        val directoryOffset = header.size + size
        footer = directory + Bytes().apply {
            if (zip64) {
                int(0x06064b50); long(44); short(45); short(45); int(0); int(0); long(1); long(1)
                long(directory.size.toLong()); long(directoryOffset)
                int(0x07064b50); int(0); long(directoryOffset + directory.size); int(1)
            }
            int(0x06054b50); short(0); short(0); short(1); short(1)
            int(directory.size); int(if (zip64) -1 else directoryOffset.toInt()); short(0)
        }.toByteArray()
        total = header.size + size + footer.size
        count = Math.toIntExact((total + volume - 1) / volume)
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
        fun long(value: Long) { int(value.toInt()); int((value ushr 32).toInt()) }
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

    /** 断点之前的卷也必须参与第二遍完整性校验，但无需落盘。 */
    fun verifyConfirmed(index: Int) = write(index, Discard)

    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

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
