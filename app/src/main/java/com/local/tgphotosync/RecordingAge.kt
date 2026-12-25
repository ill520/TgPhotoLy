package com.local.tgphotosync

import android.content.Context
import android.media.MediaMetadataRetriever
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** 录音文件自带的信息。读不出的项为 null。 */
internal data class RecordingFacts(val durationMs: Long?, val createdAt: Long?)

// 20261201123000、20261201_1230、20261201
private val compactTime = Regex("""(?<!\d)(20\d{2})(\d{2})(\d{2})(?:[ _T-]?(\d{2})[-_.:]?(\d{2})(?:[-_.:]?(\d{2}))?)?(?!\d)""")
// 2026-12-01 12-30-00、2026年12月01日 12点30分
private val spacedTime = Regex("""(?<!\d)(20\d{2})[-_.年](\d{1,2})[-_.月](\d{1,2})日?(?:[ _T-]*(\d{1,2})[-_.:点时](\d{1,2})(?:[-_.:分](\d{1,2}))?)?(?!\d)""")
// 部分手机省略年份前两位并写在最后：张三-2612141030、录音_261214_103000
private val shortTime = Regex("""[-_ ](\d{2})(\d{2})(\d{2})[-_ ]?(\d{2})(\d{2})(\d{2})?(?:\(\d+\))?$""")
private val halfDay = Regex("""上午|中午|下午|晚上|凌晨|(?<![A-Za-z])[AaPp][Mm](?![A-Za-z])""")

/**
 * 文件名里的录音时间可能的最晚时刻，只用来区分新旧。写到分钟的算到这一分钟末尾，只有日期的算到当天结束。
 * 十二小时制分不清上下午时也只看日期。认不出时返回 null。
 */
internal fun recordingNameLatest(name: String): Long? {
    val stem = name.substringBeforeLast('.', name)
    // 联系人名或号码可能也含数字，录音时间写在最后。
    val part = (compactTime.findAll(stem) + spacedTime.findAll(stem)).maxByOrNull { it.range.last }?.groupValues?.drop(1)
        // 早于 2015 年的多半是座机号码，不当成时间。
        ?: shortTime.find(stem)?.groupValues?.drop(1)?.takeIf { it[0].toInt() >= 15 }?.let { listOf("20" + it[0]) + it.drop(1) }
        ?: return null
    fun number(index: Int) = part[index].toIntOrNull()
    val dayOnly = number(3) == null || halfDay.containsMatchIn(stem)
    return try {
        val day = LocalDateTime.of(number(0)!!, number(1)!!, number(2)!!, 0, 0)
        val end = when {
            dayOnly -> day.plusDays(1)
            number(5) == null -> day.withHour(number(3)!!).withMinute(number(4)!!).plusMinutes(1)
            else -> day.withHour(number(3)!!).withMinute(number(4)!!).withSecond(number(5)!!).plusSeconds(1)
        }
        end.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() - 1
    } catch (_: DateTimeException) {
        null
    }
}

private const val HOUR_MS = 60 * 60_000L

/**
 * 这条录音在 [since] 之前就已经录完。
 * 云端重新下载、复制或搬动旧录音时，系统会把修改时间写成现在，不能只凭修改时间当成新录音。
 * 开启时正在录的那条，按开始时间加时长算出结束时间，仍算新录音。
 */
internal fun RecordingDocument.recordedBefore(since: Long, facts: () -> RecordingFacts?): Boolean {
    val latest = recordingNameLatest(name)
    if (latest != null) {
        if (latest >= since) return false
        val known = facts()
        // 名字里的日期可能是用户自己写的。文件内部的创建时间在开启之后，就是刚录的。
        if (known?.createdAt != null && known.createdAt in since..System.currentTimeMillis()) return false
        if (since - latest > 12 * HOUR_MS) return true
        // 录音机私有目录不会被其他应用写入，读不出时长时按正在录处理，免得漏发。
        val length = known?.durationMs ?: return uri.scheme != LockedRecordings.SCHEME
        return latest + length + 5_000L < since
    }
    // 少数录音软件把本地时间当成标准时间写入，留出一天余量，避免误伤新录音。
    val created = facts()?.createdAt ?: return false
    return created < since - 24 * HOUR_MS
}

private val containerTime = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss[.SSS]X", Locale.ROOT)

/** 只读文件头里的时长和创建时间，不解码。读不出时返回 null。 */
internal fun recordingFacts(context: Context, file: RecordingDocument): RecordingFacts? {
    val reader = MediaMetadataRetriever()
    var input: java.io.InputStream? = null
    return try {
        if (file.uri.scheme == LockedRecordings.SCHEME) {
            input = LockedRecordings.open(context, file.uri)
            reader.setDataSource((input as? java.io.FileInputStream ?: return null).fd)
        } else reader.setDataSource(context, file.uri)
        RecordingFacts(
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 },
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let {
                // 没有写创建时间的文件会得到 1904 或 1970 年。
                try { OffsetDateTime.parse(it, containerTime).takeIf { time -> time.year >= 2000 }?.toInstant()?.toEpochMilli() }
                catch (_: DateTimeParseException) { null }
            })
    } catch (_: RuntimeException) {
        null
    } catch (_: java.io.IOException) {
        null
    } finally {
        try { input?.close() } catch (_: java.io.IOException) { }
        try { reader.release() } catch (_: Exception) { }
    }
}
