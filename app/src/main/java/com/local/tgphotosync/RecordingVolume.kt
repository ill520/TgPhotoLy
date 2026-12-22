package com.local.tgphotosync

import java.io.File
import java.io.IOException
import java.io.InputStream

internal const val MAX_RECORDING_GROUP = 10

/** 已确认的卷永不重发。还剩 11 卷时分为 9+2，避免最后一条单独发出。 */
internal fun recordingGroup(first: Int, total: Int): IntRange {
    require(first in 1..total)
    val left = total - first + 1
    val count = if (left == MAX_RECORDING_GROUP + 1) MAX_RECORDING_GROUP - 1
        else minOf(left, MAX_RECORDING_GROUP)
    return first until first + count
}

internal fun recordingGroupLabel(range: IntRange, total: Int): String {
    val groups = (total + MAX_RECORDING_GROUP - 1) / MAX_RECORDING_GROUP
    val number = groups - (total - range.first) / MAX_RECORDING_GROUP
    val start = range.first.toString().padStart(2, '0')
    val end = range.last.toString().padStart(2, '0')
    return if (RuntimeText.prefersChinese()) "第 $number/$groups 组 · $start–$end 卷（共 $total 卷）"
        else "Group $number/$groups · Parts $start–$end of $total"
}

internal class RecordingVolume(val name: String, val size: Long, val file: File) {
    fun open(): InputStream = try {
        if (file.length() != size) throw IOException()
        file.inputStream()
    } catch (_: IOException) {
        throw MediaFailure("分卷暂存文件不可用，请检查剩余空间后重试。", code = "MEDIA-STAGE")
    }
}
