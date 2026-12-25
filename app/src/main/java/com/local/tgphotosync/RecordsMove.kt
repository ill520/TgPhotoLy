package com.local.tgphotosync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONException
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException

/** 数据库 26：只新增一张表。旧手机发过的文件特征，供新手机认出同一个文件。 */
internal fun createCarriedMedia(db: SQLiteDatabase) = db.execSQL("""CREATE TABLE IF NOT EXISTS carried_media (
    name TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, crc INTEGER,
    PRIMARY KEY(name, size, modified))""")

/** 一份记录文件里各类内容的条数。 */
internal data class RecordsSummary(
    /** 能在新手机上认出来的照片和视频。 */
    val media: Int = 0,
    /** 日志里的成功记录。 */
    val logs: Int = 0,
    /** 能从 Telegram 取回的文件。 */
    val cloud: Int = 0,
    val recordings: Int = 0
)

internal class RecordsTooNew : IOException("记录文件来自更新的版本")

/**
 * 换手机时带走备份记录。文件每行一条：文件特征、日志与取回凭证、录音、频道日期。
 * 不含机器人令牌、会话编号和任何设置。导入只补充没有的内容，不覆盖、不删除已有记录，重复导入结果不变。
 */
internal class RecordsMove(private val db: SyncDbHelper, private val checkActive: () -> Unit = {}) {

    fun export(gallery: List<MediaItem>, target: OutputStream, key: RecordsKey, now: Long = System.currentTimeMillis()): RecordsSummary {
        var summary = RecordsSummary()
        var lines = 0L
        GZIPOutputStream(SealedOutput(target, key), 64 * 1024).use { out ->
            fun line(vararg values: Any?) {
                if (lines++ % 200 == 0L) checkActive()
                out.write(JSONArray(values.toList()).toString().toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
            }
            line(HEAD, FORMAT, now)
            summary = summary.copy(media = exportMedia(gallery, ::line))
            val (logs, cloud) = exportRecords(::line)
            summary = summary.copy(logs = logs, cloud = cloud, recordings = exportRecordings(::line))
            rows("SELECT channel_key,last_media_date,last_divider_date FROM channel_sync_state") {
                line(CHANNEL, getString(0), getString(1), getString(2))
            }
            line(END, lines)
        }
        return summary
    }

    private fun rows(sql: String, vararg args: String, each: android.database.Cursor.() -> Unit) =
        db.readableDatabase.rawQuery(sql, args).use { while (it.moveToNext()) it.each() }

    /** 只收确认发送成功、且能说出大小和日期的文件。说不全的宁可在新手机上重发。 */
    private fun exportMedia(gallery: List<MediaItem>, line: (Array<out Any?>) -> Unit): Int {
        val sent = HashMap<String, Long>()
        rows("SELECT media_id,updated_at FROM media_records WHERE status='ok'") { sent[getString(0)] = getLong(1) }
        class Copy(val name: String, val size: Long, val crc: Long?, val modified: Long)
        val copies = HashMap<String, Copy>()
        rows("""SELECT f.media_id,f.file_name,f.size,f.crc,f.saved_at FROM cloud_files f
            WHERE f.size>0 AND f.form<>'live' AND f.media_id NOT GLOB '$RECORDING_LOG_PREFIX*'
              AND f.parts=(SELECT COUNT(*) FROM cloud_parts p WHERE p.cloud_id=f.id)
              AND EXISTS (SELECT 1 FROM sync_log l WHERE l.media_id=f.media_id AND l.status='ok')""") {
            copies[getString(0)] = Copy(getString(1), getLong(2), if (isNull(3)) null else getLong(3), getLong(4) / 1000)
        }
        val seen = LinkedHashMap<Triple<String, Long, Long>, Long?>()
        fun add(name: String, size: Long, modified: Long, crc: Long?) {
            if (name.isEmpty() || size <= 0 || modified <= 0) return
            // 再次换机时，本机认出的记录没有云凭证，保留旧手机带来的非空校验值。
            val key = Triple(name, size, modified)
            if (seen[key] == null) seen[key] = crc
        }
        for (item in gallery) {
            val copy = copies.remove(item.id)
            val sentAt = sent[item.id] ?: continue
            // 发送后又编辑过的照片，Telegram 里没有现在这个版本。
            if (copy != null && copy.size != item.size) continue
            if (item.modified * 1000 > sentAt) {
                // 大小没变时带上发送当时的时间和校验值，新手机会读内容核对。早期记录没有这些，照常重发。
                if (copy != null) add(item.name, item.size, copy.modified, copy.crc)
                continue
            }
            add(item.name, item.size, item.modified, copy?.crc)
        }
        // 旧手机上已经删掉、但新手机可能还有的文件。
        for (copy in copies.values) add(copy.name, copy.size, copy.modified, copy.crc)
        rows("SELECT name,size,modified,crc FROM carried_media") {
            add(getString(0), getLong(1), getLong(2), if (isNull(3)) null else getLong(3))
        }
        for ((key, crc) in seen) line(arrayOf(MEDIA, key.first, key.second, key.third, crc))
        return seen.size
    }

    private fun exportRecords(line: (Array<out Any?>) -> Unit): Pair<Int, Int> {
        var logs = 0
        var cloud = 0
        var id: String? = null
        var sent = JSONArray()
        fun flush() {
            val current = id ?: return
            val copies = JSONArray()
            rows("""SELECT f.id,f.channel_key,f.bot_id,f.file_name,f.size,f.crc,f.form,f.parts,f.saved_at,f.created_at
                FROM cloud_files f WHERE f.media_id=? AND f.parts=(SELECT COUNT(*) FROM cloud_parts p WHERE p.cloud_id=f.id)""", current) {
                val parts = JSONArray()
                for (part in db.cloudParts(getLong(0)))
                    parts.put(JSONArray(listOf(part.index, part.file.fileId, part.file.messageId, part.file.bytes, part.file.role)))
                copies.put(JSONArray(listOf(getString(1), getLong(2), getString(3), getLong(4), if (isNull(5)) null else getLong(5),
                    getString(6), getInt(7), getLong(8), getLong(9), parts)))
            }
            logs += sent.length()
            if (copies.length() > 0) cloud++
            line(arrayOf(FILE, current, sent, copies))
        }
        rows("""SELECT media_id,file_name,alert_target_key,log_scope,MAX(updated_at) FROM sync_log WHERE status='ok'
            GROUP BY media_id,alert_target_key ORDER BY media_id""") {
            if (getString(0) != id) {
                flush()
                id = getString(0)
                sent = JSONArray()
            }
            sent.put(JSONArray(listOf(getString(1).orEmpty(), getLong(4), getString(2), getString(3))))
        }
        flush()
        return logs to cloud
    }

    private fun exportRecordings(line: (Array<out Any?>) -> Unit): Int {
        var count = 0
        rows("""SELECT document_id,channel_key,file_name,size,modified,detail,updated_at FROM recording_deliveries
            WHERE state='sent'""") {
            count++
            line(arrayOf(RECORDING, getString(0), getString(1), getString(2), getLong(3), getLong(4), getString(5), getLong(6)))
        }
        return count
    }

    /** 从头读到尾，确认密码、完整性和每一条的格式，不写入任何内容。 */
    fun inspect(source: InputStream, key: RecordsKey): RecordsSummary = read(source, key) { }

    /** 只打开一次外部文件。检查和入库共用应用私有的密文快照，不在磁盘上保存明文。 */
    fun import(cacheDir: File, open: () -> InputStream, key: RecordsKey, onChecked: () -> Unit = {}): RecordsSummary {
        val snapshot = File.createTempFile("records-import-", ".tmp", cacheDir)
        try {
            // 给数据库和回滚日志留下空间，避免异常的输入流填满磁盘。
            var remaining = cacheDir.usableSpace / 2
            open().use { source ->
                snapshot.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0 || count > remaining) throw IOException("无法暂存记录文件")
                        out.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
            val expected = inspect(snapshot.inputStream(), key)
            onChecked()
            // 逐条解析和写入，直到文件尾通过校验才提交。中断或空间不足时整次回滚，可重新导入。
            val target = db.writableDatabase
            target.beginTransaction()
            try {
                val summary = read(snapshot.inputStream(), key) { it.store(target) }
                if (summary != expected) throw RecordsFileRejected("记录文件发生变化")
                checkActive()
                target.setTransactionSuccessful()
                return summary
            } finally { target.endTransaction() }
        } finally {
            snapshot.delete()
        }
    }

    private fun read(source: InputStream, key: RecordsKey, each: (Entry) -> Unit): RecordsSummary = source.use {
        val sealed = SealedInput(source, key)
        try {
            val lines = BoundedLines(GZIPInputStream(sealed, 64 * 1024))
            val head = JSONArray(lines.next() ?: throw EOFException())
            if (head.getString(0) != HEAD) throw RecordsFileRejected("不是备份记录文件")
            if (head.getInt(1) > FORMAT) throw RecordsTooNew()
            var summary = RecordsSummary()
            var count = 1L
            while (true) {
                if (count % 200 == 0L) checkActive()
                val line = JSONArray(lines.next() ?: throw EOFException("缺少结尾"))
                if (line.getString(0) == END) {
                    if (line.getLong(1) != count || lines.next() != null) throw RecordsFileRejected("记录条数不符")
                    sealed.requireEnd()
                    return@use summary
                }
                count++
                val entry = parse(line)
                summary = when (entry) {
                    is MediaEntry -> summary.copy(media = summary.media + 1)
                    is FileEntry -> summary.copy(logs = summary.logs + entry.logs.size, cloud = summary.cloud + if (entry.copies.isEmpty()) 0 else 1)
                    is RecordingEntry -> summary.copy(recordings = summary.recordings + 1)
                    is ChannelEntry -> summary
                }
                each(entry)
            }
            @Suppress("UNREACHABLE_CODE") summary
        } catch (_: JSONException) {
            throw RecordsFileRejected("记录格式不对")
        } catch (_: IllegalArgumentException) {
            throw RecordsFileRejected("记录内容不对")
        } catch (_: ZipException) {
            throw RecordsFileRejected("压缩内容损坏")
        } catch (_: EOFException) {
            throw RecordsFileRejected("文件不完整")
        }
    }

    private fun parse(line: JSONArray): Entry = when (line.getString(0)) {
        MEDIA -> MediaEntry(line.getString(1), line.positive(2), line.positive(3), line.longOrNull(4))
        FILE -> FileEntry(line.getString(1).also { require(it.isNotEmpty()) },
            line.getJSONArray(2).map { SentLog(it.getString(0), it.positive(1), it.textOrNull(2)?.also(::requireChannel),
                it.getString(3).also { scope -> require(LogMediaScope.entries.any { known -> known.storedValue == scope }) }) },
            line.getJSONArray(3).map { copy ->
                requireChannel(copy.getString(0))
                val form = copy.getString(5).also { form -> require(CloudForm.entries.any { it.stored == form }) }
                val parts = copy.getJSONArray(9).map { CloudPart(it.getInt(0), StoredFile(it.getString(1).also { id -> require(id.isNotBlank()) },
                    it.positive(2), it.getLong(3), it.getString(4))) }
                require(parts.isNotEmpty() && parts.size == copy.getInt(6) && parts.map { it.index } == (1..parts.size).toList())
                require(form != CloudForm.DOCUMENT.stored || parts.size == 1)
                Copy(copy.getString(0), copy.positive(1), copy.getString(2), copy.getLong(3), copy.longOrNull(4), form,
                    copy.getLong(7), copy.positive(8), parts)
            })
        RECORDING -> RecordingEntry(line.getString(1), line.getString(2).also(::requireChannel), line.getString(3), line.getLong(4),
            line.getLong(5), line.textOrNull(6), line.positive(7))
        CHANNEL -> ChannelEntry(line.getString(1).also(::requireChannel), line.textOrNull(2)?.also(::requireDate),
            line.textOrNull(3)?.also(::requireDate))
        else -> throw IllegalArgumentException()
    }

    private sealed class Entry { abstract fun store(db: SQLiteDatabase) }

    private class MediaEntry(val name: String, val size: Long, val modified: Long, val crc: Long?) : Entry() {
        override fun store(db: SQLiteDatabase) {
            db.execSQL("INSERT OR IGNORE INTO carried_media(name,size,modified,crc) VALUES(?,?,?,?)", arrayOf<Any?>(name, size, modified, crc))
            if (crc != null) db.execSQL("UPDATE carried_media SET crc=? WHERE name=? AND size=? AND modified=? AND crc IS NULL",
                arrayOf<Any?>(crc, name, size, modified))
        }
    }

    private class SentLog(val name: String, val time: Long, val channel: String?, val scope: String)
    private class Copy(val channel: String, val bot: Long, val name: String, val size: Long, val crc: Long?, val form: String,
                       val savedAt: Long, val createdAt: Long, val parts: List<CloudPart>)

    private class FileEntry(val id: String, val logs: List<SentLog>, val copies: List<Copy>) : Entry() {
        override fun store(db: SQLiteDatabase) {
            // 导回同一台手机时原记录还在，不再重复添加。
            if (logs.any { db.has("SELECT 1 FROM sync_log WHERE media_id=? AND status='ok' AND file_name=? AND updated_at=?",
                    id, it.name, it.time.toString()) } && !id.startsWith(RECORDING_LOG_PREFIX)) return
            val moved = movedId(id)
            // 「查找以前发过的内容」可能已经登记了同一条消息。
            val found = copies.filter { copy -> db.has("""SELECT 1 FROM cloud_parts p JOIN cloud_files f ON f.id=p.cloud_id
                WHERE f.channel_key=? AND f.bot_id=? AND p.message_id=? AND f.media_id<>?""",
                copy.channel, copy.bot.toString(), copy.parts.first().file.messageId.toString(), moved) }
            val known = found.mapTo(HashSet()) { it.channel }
            for (log in logs) {
                if (log.channel in known) continue
                if (db.has("SELECT 1 FROM sync_log WHERE media_id=? AND status='ok' AND COALESCE(alert_target_key,'')=?",
                        moved, log.channel.orEmpty())) continue
                db.insertOrThrow("sync_log", null, ContentValues().apply {
                    put("media_id", moved)
                    put("file_name", log.name)
                    put("status", "ok")
                    put("detail", "")
                    put("updated_at", log.time)
                    put("log_scope", log.scope)
                    put("alert_target_key", log.channel)
                    put("alert_dismissed", 1)
                })
            }
            for (copy in copies - found.toSet()) {
                if (db.has("SELECT 1 FROM cloud_files WHERE media_id=? AND channel_key=?", moved, copy.channel)) continue
                val row = db.insertOrThrow("cloud_files", null, ContentValues().apply {
                    put("media_id", moved)
                    put("channel_key", copy.channel)
                    put("bot_id", copy.bot)
                    put("file_name", copy.name)
                    put("size", copy.size)
                    put("crc", copy.crc)
                    put("form", copy.form)
                    put("parts", copy.parts.size)
                    put("saved_at", copy.savedAt)
                    put("created_at", copy.createdAt)
                })
                for (part in copy.parts) db.insertOrThrow("cloud_parts", null, ContentValues().apply {
                    put("cloud_id", row)
                    put("part", part.index)
                    put("file_id", part.file.fileId)
                    put("message_id", part.file.messageId)
                    put("size", part.file.bytes)
                    put("role", part.file.role)
                })
            }
        }
    }

    private class RecordingEntry(val document: String, val channel: String, val name: String, val size: Long, val modified: Long,
                                 val detail: String?, val time: Long) : Entry() {
        override fun store(db: SQLiteDatabase) = db.execSQL("""INSERT OR IGNORE INTO recording_deliveries
            (document_id,channel_key,file_name,size,modified,state,attempts,detail,updated_at) VALUES(?,?,?,?,?,'sent',1,?,?)""",
            arrayOf<Any?>(document, channel, name, size, modified, detail, time))
    }

    private class ChannelEntry(val channel: String, val media: String?, val divider: String?) : Entry() {
        override fun store(db: SQLiteDatabase) = db.execSQL("""INSERT OR IGNORE INTO channel_sync_state
            (channel_key,last_media_date,last_divider_date) VALUES(?,?,?)""", arrayOf<Any?>(channel, media, divider))
    }

    internal companion object {
        private const val HEAD = "TgPhotoLy"
        private const val FORMAT = 1
        private const val MEDIA = "m"
        private const val FILE = "f"
        private const val RECORDING = "r"
        private const val CHANNEL = "d"
        private const val END = "end"
        /** 沿用「频道里找到、手机里没有对应原件」的编号前缀，日志筛选、取回和重试都按同一类处理。 */
        const val MOVED_PREFIX = CloudHistoryScan.FOUND_PREFIX + "old:"
        private val CHANNEL_KEY = Regex("[0-9a-f]{64}")
        private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")

        /** 相册编号只在原来那台手机上有意义，换成不会与本机相册相撞的编号。录音编号和频道消息编号两台手机通用。 */
        fun movedId(id: String): String =
            if (id.startsWith(RECORDING_LOG_PREFIX) || id.startsWith(CloudHistoryScan.FOUND_PREFIX)) id
            else MOVED_PREFIX + MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).take(16)
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

        private fun requireChannel(value: String) = require(CHANNEL_KEY.matches(value))
        private fun requireDate(value: String) = require(DATE.matches(value))
        private fun JSONArray.longOrNull(index: Int): Long? = if (isNull(index)) null else getLong(index)
        private fun JSONArray.textOrNull(index: Int): String? = if (isNull(index)) null else getString(index)
        private fun JSONArray.positive(index: Int): Long = getLong(index).also { require(it > 0) }
        private fun <T> JSONArray.map(each: (JSONArray) -> T): List<T> = List(length()) { each(getJSONArray(it)) }
        private fun SQLiteDatabase.has(sql: String, vararg args: String) = rawQuery("$sql LIMIT 1", args).use { it.moveToFirst() }
    }
}

/** MediaStore 有时先发布一行大小和时间为零的媒体。先等同名旧记录能参与比对，再登记转发计划。 */
internal class CarriedMetadataWait {
    private var deadline = 0L

    fun retryAt(db: SyncDbHelper, items: Sequence<MediaItem>, now: Long): Long? {
        val pending = items.filter { it.size <= 0 || it.modified <= 0 }
            .map { it.name }.chunked(400).any { names ->
                val args = names.joinToString(",") { "?" }
                db.readableDatabase.rawQuery("SELECT 1 FROM carried_media WHERE name IN ($args) LIMIT 1",
                    names.toTypedArray()).use { it.moveToFirst() }
            }
        if (!pending) {
            deadline = 0
            return null
        }
        // 全批次共用上限，新的系统通知不能续期。一直缺字段的文件交回原有读取和重试逻辑。
        if (deadline == 0L) deadline = now + 1_500
        return if (now < deadline) minOf(deadline, now + 250) else null
    }
}

/**
 * 从旧手机带来的记录里认出已经发过的文件，登记为已发送，返回认出的编号。
 * 文件名和大小必须完全相同，并且修改时间相同，或内容校验值相同。拿不准时照常发送，宁可重复也不漏掉。
 * 已有任何发送记录、待核对回执或发送计划的文件不动。[contentCrc] 为空时不读取文件内容。
 */
internal fun SyncDbHelper.adoptCarried(
    items: Sequence<MediaItem>, checkActive: () -> Unit = {}, contentCrc: ((MediaItem) -> Long?)? = null
): Set<String> {
    if (!readableDatabase.rawQuery("SELECT 1 FROM carried_media LIMIT 1", null).use { it.moveToFirst() }) return emptySet()
    class Known(val size: Long, val modified: Long, val crc: Long?)
    val adopted = HashSet<String>()
    for (batch in items.filter { it.size > 0 }.chunked(400)) {
        checkActive()
        val names = batch.map { it.name }.distinct()
        val known = HashMap<String, MutableList<Known>>()
        readableDatabase.rawQuery("SELECT name,size,modified,crc FROM carried_media WHERE name IN (${names.joinToString(",") { "?" }})",
            names.toTypedArray()).use {
            while (it.moveToNext()) known.getOrPut(it.getString(0)) { ArrayList() } +=
                Known(it.getLong(1), it.getLong(2), if (it.isNull(3)) null else it.getLong(3))
        }
        if (known.isEmpty()) continue
        val matched = ArrayList<MediaItem>()
        fun save() {
            if (matched.isEmpty()) return
            val db = writableDatabase
            // 逐条写盘很慢，合并成一次。读文件核对内容期间不占住数据库。
            db.beginTransaction()
            try {
                db.compileStatement(ADOPT_SQL).use { insert ->
                    for (item in matched) {
                        insert.bindString(1, item.id)
                        insert.bindString(2, item.name)
                        insert.bindLong(3, System.currentTimeMillis())
                        for (index in 4..7) insert.bindString(index, item.id)
                        if (insert.executeUpdateDelete() > 0) adopted += item.id
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            matched.clear()
        }
        try {
            for (item in batch) {
                val same = known[item.name]?.filter { it.size == item.size }.orEmpty()
                if (same.isEmpty()) continue
                // 部分存储格式的时间只精确到两秒。
                val matches = same.any { kotlin.math.abs(it.modified - item.modified) <= 2 } || contentCrc != null &&
                    same.mapNotNull { it.crc }.let { sums -> sums.isNotEmpty() && run { checkActive(); contentCrc(item) in sums } }
                if (matches) matched += item
            }
        } finally {
            // 中途停止时，已经核对出来的也要留下，下次不用再读一遍文件。
            save()
        }
    }
    return adopted
}

private const val ADOPT_SQL = """INSERT INTO media_records(media_id,file_name,status,detail,updated_at,log_scope)
    SELECT ?,?,'ok','',?,'history' WHERE NOT EXISTS(SELECT 1 FROM media_records WHERE media_id=?)
    AND NOT EXISTS(SELECT 1 FROM pending_delivery WHERE media_id=?)
    AND NOT EXISTS(SELECT 1 FROM pending_archive_members WHERE media_id=?)
    AND NOT EXISTS(SELECT 1 FROM gallery_target_delivery WHERE media_id=?)"""

/** 读一遍相册文件算出校验值。读不出来时返回空，按没发过处理。 */
internal fun carriedCrc(context: android.content.Context, item: MediaItem, checkActive: () -> Unit): Long? = try {
    context.contentResolver.openInputStream(GalleryAttachmentAccess.current(context).source(item.uri))?.use { input ->
        val crc = CRC32()
        val buffer = ByteArray(256 * 1024)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            crc.update(buffer, 0, count)
        }
        crc.value
    }
} catch (stopped: CancellationException) { throw stopped
} catch (_: MediaFailure) { null } catch (_: IOException) { null } catch (_: RuntimeException) { null }
