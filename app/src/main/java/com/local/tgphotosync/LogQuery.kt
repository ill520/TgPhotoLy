package com.local.tgphotosync

import android.content.Context
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

internal enum class LogKind(val label: Int, val icon: Int) {
    IMAGE(R.string.log_kind_image, R.drawable.ic_record_image),
    VIDEO(R.string.log_kind_video, R.drawable.ic_record_video),
    AUDIO(R.string.log_kind_audio, R.drawable.ic_record_audio)
}

/** 日志和取回列表共用的搜索与筛选条件。时间为毫秒，[from] 含当刻，[until] 不含。 */
internal data class LogQuery(
    val text: String = "", val kind: LogKind? = null, val from: Long? = null, val until: Long? = null
) {
    val active: Boolean get() = text.isNotBlank() || kind != null || from != null || until != null

    /** 列名只由代码给出，用户输入一律作为绑定参数。没有条件时返回恒真。 */
    fun where(id: String, name: String, time: String): Pair<String, Array<String>> {
        val parts = mutableListOf("1")
        val args = mutableListOf<String>()
        text.trim().takeIf { it.isNotEmpty() }?.let {
            parts += "instr(lower($name),lower(?))>0"
            args += it
        }
        kind?.let { wanted ->
            val prefix = when (wanted) {
                LogKind.IMAGE -> "img_"
                LogKind.VIDEO -> "vid_"
                LogKind.AUDIO -> RECORDING_LOG_PREFIX
            }
            // 从频道找回的记录没有类型前缀，按扩展名判断。
            val names = EXTENSIONS.getValue(wanted).joinToString(" OR ") { "lower($name) GLOB '*.$it'" }
            parts += "($id GLOB '$prefix*' OR ($id GLOB '${CloudHistoryScan.FOUND_PREFIX}*' AND ($names)))"
        }
        from?.let { parts += "$time>=$it" }
        until?.let { parts += "$time<$it" }
        return parts.joinToString(" AND ") to args.toTypedArray()
    }

    companion object {
        private val EXTENSIONS = mapOf(
            LogKind.IMAGE to listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "gif", "bmp", "dng"),
            LogKind.VIDEO to listOf("mp4", "mov", "mkv", "3gp", "webm", "avi", "m4v"),
            LogKind.AUDIO to listOf("mp3", "m4a", "aac", "amr", "wav", "ogg", "opus", "flac")
        )

        fun kindOf(mediaId: String, name: String?): LogKind? = when {
            mediaId.startsWith("img_") -> LogKind.IMAGE
            mediaId.startsWith("vid_") -> LogKind.VIDEO
            mediaId.startsWith(RECORDING_LOG_PREFIX) -> LogKind.AUDIO
            else -> name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)?.let { extension ->
                EXTENSIONS.entries.firstOrNull { extension in it.value }?.key
            }
        }
    }
}

/** 筛选窗口里的几个常用时间段。 */
internal enum class LogTime(val label: Int, private val daysBack: Long?) {
    ALL(R.string.log_time_all, null),
    TODAY(R.string.log_time_today, 0),
    WEEK(R.string.log_time_week, 6),
    MONTH(R.string.log_time_month, 29),
    YEAR(R.string.log_time_year, null);

    fun from(today: LocalDate = LocalDate.now()): Long? = when (this) {
        ALL -> null
        YEAR -> dayStart(today.withDayOfYear(1))
        else -> dayStart(today.minusDays(checkNotNull(daysBack)))
    }

    companion object {
        fun dayStart(day: LocalDate): Long = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        /** 与当前条件一致的常用时间段，手动选择的日期返回空。 */
        fun of(query: LogQuery): LogTime? = if (query.until != null) null else entries.firstOrNull { it.from() == query.from }
    }
}

internal fun LogQuery.describe(context: Context): String = buildList {
    text.trim().takeIf { it.isNotEmpty() }?.let { add(context.getString(R.string.log_filter_text, it)) }
    kind?.let { add(context.getString(it.label)) }
    val time = LogTime.of(this@describe)
    if (time == null) {
        val day = DateFormat.getDateInstance(DateFormat.SHORT)
        add(context.getString(R.string.log_time_range, day.format(Date(from ?: 0)), day.format(Date((until ?: System.currentTimeMillis()) - 1))))
    } else if (time != LogTime.ALL) add(context.getString(time.label))
}.joinToString(" · ")
