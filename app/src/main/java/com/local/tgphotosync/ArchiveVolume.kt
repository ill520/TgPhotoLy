package com.local.tgphotosync

import java.io.File
import java.io.IOException
import java.io.InputStream

/** Telegram 一条文件组消息最多放 10 个文件。照片、视频和录音的分卷都按此合并发送。 */
internal const val MAX_VOLUME_GROUP = 10

/**
 * 一条消息装几卷。官方接口限制的是整个请求不超过 50 MiB（2026-12-25 实测：52.3 MB 接受，52.5 MB 返回 413），
 * 几个文件合在一条里发送也一样，所以按总大小装满为止。
 */
internal fun volumesPerMessage(volume: Long): Int = (MAX_MEDIA_BYTES / volume).coerceIn(1L, MAX_VOLUME_GROUP.toLong()).toInt()

/** 已确认的卷永不重发。快发完时匀一卷给最后一条，避免只剩一卷单独发出。 */
internal fun volumeGroup(first: Int, total: Int, perMessage: Int): IntRange {
    require(first in 1..total && perMessage in 1..MAX_VOLUME_GROUP)
    val left = total - first + 1
    val count = if (perMessage > 2 && left == perMessage + 1) perMessage - 1 else minOf(left, perMessage)
    return first until first + count
}

internal fun volumeGroupLabel(range: IntRange, total: Int, perMessage: Int): String {
    val groups = (total + perMessage - 1) / perMessage
    val number = groups - (total - range.first) / perMessage
    val start = range.first.toString().padStart(2, '0')
    val end = range.last.toString().padStart(2, '0')
    return if (RuntimeText.prefersChinese()) "第 $number/$groups 组 · $start–$end 卷（共 $total 卷）"
        else "Group $number/$groups · Parts $start–$end of $total"
}

/** 整组只写一份说明，第一组另附还原方法。 */
internal fun volumeGroupCaption(base: String, range: IntRange, total: Int, perMessage: Int): String = buildString {
    append(base).append('\n').append(volumeGroupLabel(range, total, perMessage))
    if (range.first == 1) append('\n').append(RuntimeText.outgoing(
        "原件已分成 $total 卷发送，内容不变。下载全部分卷后，用 7-Zip 或 ZArchiver 打开 .001 解压即可得到原件。"))
}

internal class ArchiveVolume(val name: String, val size: Long, val file: File) {
    fun open(): InputStream = try {
        if (file.length() != size) throw IOException()
        file.inputStream()
    } catch (_: IOException) {
        throw MediaFailure("分卷暂存文件不可用，请检查剩余空间后重试。", code = "MEDIA-STAGE")
    }
}
