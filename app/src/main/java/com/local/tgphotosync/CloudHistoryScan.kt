package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * 从频道补录取回凭证。用于升级前发送的内容和换新手机后的空记录。
 * 机器人接口不能读取历史消息，这里通过增强通道按消息编号逐段读取，只登记本应用格式的消息。
 */
internal class CloudHistoryScan(
    private val context: Context, private val archive: EnhancedArchive, private val checkActive: () -> Unit,
    /** 已检查到的消息编号与找到的文件数。 */
    private val progress: (Long, Int) -> Unit = { _, _ -> }
) {
    private val prefs = context.getSharedPreferences("cloud_history_scan", Context.MODE_PRIVATE)

    private class Volumes(val base: String, val first: ArchivedMessage) {
        val files = ArrayList<StoredFile>()
        var lastId = first.id
        var total: Int? = null
    }

    fun run(db: SyncDbHelper, chatId: Long, token: String): Int {
        val bot = token.substringBefore(':').toLong()
        val channel = telegramChannelKey(chatId.toString())
        val key = "$bot|$channel"
        var known = db.readableDatabase.rawQuery("""SELECT COALESCE(MAX(p.message_id),0) FROM cloud_parts p
            JOIN cloud_files f ON f.id=p.cloud_id WHERE f.channel_key=? AND f.bot_id=?""", arrayOf(channel, bot.toString()))
            .use { it.moveToFirst(); it.getLong(0) }
        var next = prefs.getLong(key, 0L) + 1
        var found = 0
        var empty = 0
        val open = LinkedHashMap<String, Volumes>()
        fun close(volumes: Volumes) {
            if (save(db, bot, channel, volumes)) found++
        }
        archive.connect(context, token)
        // 频道没有「最后一条编号」可查。越过已知编号后，连续多段都没有消息才算到头。
        while (empty < EMPTY_WINDOWS || next <= known) {
            checkActive()
            var present = 0
            val messages = archive.messages(chatId, next, WINDOW) { present = it }
            for (message in messages) {
                known = maxOf(known, message.id)
                val volume = VOLUME.matchEntire(message.name)
                if (volume == null) {
                    if (saveSingle(db, bot, channel, message)) found++
                    continue
                }
                val base = volume.groupValues[1]
                val index = volume.groupValues[2].toInt()
                // 第一卷的回执丢失后会重发，只剩一卷的旧记录没有保留价值。
                if (index == 1) open.remove(base)?.takeIf { it.files.size > 1 && !sameStart(it, message) }?.let(::close)
                val current = if (index == 1) Volumes(base, message).also { open[base] = it } else open[base] ?: continue
                // 回执丢失后会从某一卷起整组重发，只取较新的一份，缺卷时不拼接。
                when (index) {
                    current.files.size + 1 -> current.files += message.files.single()
                    in 1..current.files.size -> {
                        current.files.subList(index - 1, current.files.size).clear()
                        current.files += message.files.single()
                    }
                    else -> { open.remove(base); continue }
                }
                current.lastId = message.id
                TOTAL.firstNotNullOfOrNull { it.find(message.caption) }?.let { current.total = it.groupValues[1].toInt() }
                if (current.total == current.files.size) { open.remove(base); close(current) }
            }
            empty = if (present == 0) empty + 1 else 0
            next += WINDOW
            // 未收齐的分卷下次要从第一卷重新读。
            if (present > 0) {
                val resume = open.values.minOfOrNull { it.first.id }?.minus(1) ?: (next - 1)
                prefs.edit().putLong(key, resume).apply()
            }
            progress(next - 1, found)
        }
        open.values.toList().forEach(::close)
        return found
    }

    /** 第一组回执丢失后重发：时间和大小都相同，说明是同一份原件，旧的半份不必保留。 */
    private fun sameStart(old: Volumes, message: ArchivedMessage): Boolean =
        savedTime(old.first.caption).let { it != null && it == savedTime(message.caption) } &&
            old.files.first().bytes == message.files.single().bytes

    private fun saveSingle(db: SyncDbHelper, bot: Long, channel: String, message: ArchivedMessage): Boolean {
        val time = savedTime(message.caption) ?: return false
        val live = message.files.size > 1
        val name = message.name.ifBlank {
            "live_" + DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).format(time.atZone(ZoneId.systemDefault())) + ".jpg"
        }
        return save(db, bot, channel, message, name, if (live) 0 else message.files.single().bytes,
            if (live) CloudForm.LIVE else CloudForm.DOCUMENT, message.files, message.files.size, time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
    }

    private fun save(db: SyncDbHelper, bot: Long, channel: String, volumes: Volumes): Boolean {
        val time = savedTime(volumes.first.caption) ?: return false
        // 总卷数未知时，最后一卷必须比前面的短才能确认收齐。取回时还会核对压缩包结尾。
        val total = volumes.total ?: volumes.files.size.takeIf { volumes.files.last().bytes < volumes.files.first().bytes } ?: (volumes.files.size + 1)
        return save(db, bot, channel, volumes.first, volumes.base, 0, CloudForm.VOLUMES, volumes.files, total,
            time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
    }

    private fun save(
        db: SyncDbHelper, bot: Long, channel: String, message: ArchivedMessage, name: String, size: Long,
        form: CloudForm, files: List<StoredFile>, parts: Int, savedAt: Long
    ): Boolean {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            val known = database.rawQuery("""SELECT 1 FROM cloud_parts p JOIN cloud_files f ON f.id=p.cloud_id
                WHERE f.channel_key=? AND f.bot_id=? AND p.message_id=?""",
                arrayOf(channel, bot.toString(), message.id.toString())).use { it.moveToFirst() }
            if (known) { database.setTransactionSuccessful(); return false }
            // 本机还留有同名、同时段的成功记录时挂到那条记录上，否则在「旧版记录」里新建一条。
            val existing = database.rawQuery("""SELECT l.media_id FROM sync_log l WHERE l.status='ok' AND l.file_name=?
                AND ABS(l.updated_at-?)<=? AND (l.alert_target_key IS NULL OR l.alert_target_key=?)
                AND NOT EXISTS (SELECT 1 FROM cloud_files f WHERE f.media_id=l.media_id AND f.channel_key=?)
                ORDER BY ABS(l.updated_at-?) LIMIT 1""", arrayOf(name, message.sentAt.toString(), MATCH_MS.toString(),
                channel, channel, message.sentAt.toString())).use { if (it.moveToFirst()) it.getString(0) else null }
            val id = existing ?: "$FOUND_PREFIX${channel.take(16)}:${message.id}"
            if (existing == null) database.insertOrThrow("sync_log", null, ContentValues().apply {
                put("media_id", id)
                put("file_name", name)
                put("status", "ok")
                put("detail", "")
                put("updated_at", message.sentAt)
                put("log_scope", LogMediaScope.LEGACY.storedValue)
                put("alert_target_key", channel)
            })
            db.saveCloudParts(CloudTarget(id, channel, bot, name, size, null, form, parts, savedAt), 1, files)
            database.setTransactionSuccessful()
            return files.size == parts
        } finally {
            database.endTransaction()
        }
    }

    internal companion object {
        const val FOUND_PREFIX = "tg:"
        private const val WINDOW = 100
        private const val EMPTY_WINDOWS = 50
        private const val MATCH_MS = 15L * 60_000
        private val VOLUME = Regex("(.+)\\.zip\\.(\\d{3,6})")
        private val TOTAL = listOf(Regex("（分卷 \\d+/(\\d+)）"), Regex("\\(part \\d+/(\\d+)\\)"),
            Regex("共 (\\d+) 卷"), Regex("Parts \\d+–\\d+ of (\\d+)"), Regex("已分成 (\\d+) 卷"), Regex("split into (\\d+) parts"))
        private val STAMP = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")
        private val PATTERN = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)

        /** 本应用的配文都以拍摄或保存时间开头，借此跳过频道里其他人的文件。 */
        fun savedTime(caption: String): LocalDateTime? = STAMP.find(caption)?.value?.let {
            try { LocalDateTime.parse(it, PATTERN) } catch (_: DateTimeParseException) { null }
        }
    }
}
