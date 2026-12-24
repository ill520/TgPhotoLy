package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException

/** 回执里的一个文件。[fileId] 只对发送它的机器人有效，Telegram 说明可长期使用。 */
internal data class StoredFile(val fileId: String, val messageId: Long, val bytes: Long, val role: String) {
    companion object {
        const val DOCUMENT = "document"
        /** 实况照片在 Telegram 里拆成静态图和短视频，静态图经过 Telegram 压缩。 */
        const val LIVE_PHOTO = "live_photo"
        const val LIVE_VIDEO = "live_video"
    }
}

internal enum class CloudForm(val stored: String) {
    /** 原件作为一个文件发送。 */
    DOCUMENT("document"),
    /** 原件装进 ZIP 后按顺序切成多卷。 */
    VOLUMES("volumes"),
    /** Telegram 原生实况照片，取回的不是原件。 */
    LIVE("live");

    companion object {
        fun of(value: String) = entries.firstOrNull { it.stored == value } ?: DOCUMENT
    }
}

/** 一个已上传文件的身份。同一文件发给不同接收方各记一份。 */
internal data class CloudTarget(
    val mediaId: String, val channelKey: String, val botId: Long, val name: String,
    /** 原件字节数和 CRC32，用于取回后核对。从频道找回的旧内容可能未知，记为 0 和 null。 */
    val size: Long, val crc: Long?, val form: CloudForm, val parts: Int, val savedAt: Long
)

internal data class CloudFile(
    val id: Long, val target: CloudTarget, val storedParts: Int, val bytes: Long, val largestPart: Long,
    val restoredAt: Long?, val restoredUri: String?,
    /** 凭证写入的时间，即上传或找回的时间。 */
    val createdAt: Long = 0
) {
    /** 列表按照片原来的保存时间排列，未知时用上传时间。 */
    val shownAt: Long get() = target.savedAt.takeIf { it > 0 } ?: createdAt
    val complete: Boolean get() = target.parts > 0 && storedParts == target.parts
    /** 机器人接口能直接下载。不满足时需要增强通道。 */
    val direct: Boolean get() = largestPart <= SplitArchive.DOWNLOAD_LIMIT_BYTES
}

internal data class CloudPart(val index: Int, val file: StoredFile)

/** 数据库 24：只新增两张表。记录每个已送达文件在 Telegram 上的编号，供以后取回。 */
internal fun createCloudLedger(db: SQLiteDatabase) {
    db.execSQL("""CREATE TABLE IF NOT EXISTS cloud_files (
        id INTEGER PRIMARY KEY AUTOINCREMENT, media_id TEXT NOT NULL, channel_key TEXT NOT NULL,
        bot_id INTEGER NOT NULL, file_name TEXT NOT NULL, size INTEGER NOT NULL, crc INTEGER,
        form TEXT NOT NULL CHECK(form IN ('document','volumes','live')), parts INTEGER NOT NULL,
        saved_at INTEGER NOT NULL, created_at INTEGER NOT NULL, restored_at INTEGER, restored_uri TEXT,
        UNIQUE(media_id, channel_key))""")
    db.execSQL("""CREATE TABLE IF NOT EXISTS cloud_parts (
        cloud_id INTEGER NOT NULL, part INTEGER NOT NULL, file_id TEXT NOT NULL, message_id INTEGER NOT NULL,
        size INTEGER NOT NULL, role TEXT NOT NULL, PRIMARY KEY(cloud_id, part))""")
    db.execSQL("CREATE INDEX IF NOT EXISTS cloud_parts_message ON cloud_parts(message_id)")
}

/**
 * 保存从第 [first] 部分开始的取回凭证。分卷逐卷到达，内容或切法变化时丢弃旧凭证重新记录。
 * 返回记录编号。
 */
internal fun SyncDbHelper.saveCloudParts(target: CloudTarget, first: Int, files: List<StoredFile>): Long {
    require(files.isNotEmpty() && files.all { it.fileId.isNotBlank() } && first in 1..target.parts)
    val db = writableDatabase
    db.beginTransaction()
    try {
        val key = arrayOf(target.mediaId, target.channelKey)
        val previous = db.rawQuery("$CLOUD_SELECT WHERE f.media_id=? AND f.channel_key=?", key).use {
            if (it.moveToFirst()) it.cloudFile() else null
        }
        val same = previous != null && previous.target.let {
            it.size == target.size && it.crc == target.crc && it.form == target.form &&
                it.parts == target.parts && it.botId == target.botId
        }
        val id = if (previous != null && same) previous.id else {
            val values = ContentValues().apply {
                put("media_id", target.mediaId)
                put("channel_key", target.channelKey)
                put("bot_id", target.botId)
                put("file_name", target.name)
                put("size", target.size)
                put("crc", target.crc)
                put("form", target.form.stored)
                put("parts", target.parts)
                put("saved_at", target.savedAt)
                put("created_at", System.currentTimeMillis())
                putNull("restored_at")
                putNull("restored_uri")
            }
            if (previous == null) db.insertOrThrow("cloud_files", null, values) else {
                db.delete("cloud_parts", "cloud_id=?", arrayOf(previous.id.toString()))
                db.update("cloud_files", values, "id=?", arrayOf(previous.id.toString()))
                previous.id
            }
        }
        files.forEachIndexed { offset, file ->
            db.insertWithOnConflict("cloud_parts", null, ContentValues().apply {
                put("cloud_id", id)
                put("part", first + offset)
                put("file_id", file.fileId)
                put("message_id", file.messageId)
                put("size", file.bytes)
                put("role", file.role)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
        db.setTransactionSuccessful()
        return id
    } finally {
        db.endTransaction()
    }
}

/** 凭证只影响以后能否取回。写入失败不能让已送达的文件被当成失败重发。 */
internal fun SyncDbHelper.noteCloudParts(target: CloudTarget, first: Int, files: List<StoredFile>) {
    if (files.isEmpty() || target.botId <= 0) return
    try { saveCloudParts(target, first, files) } catch (_: SQLiteException) { }
}

internal fun SyncDbHelper.cloudFile(id: Long): CloudFile? =
    readableDatabase.rawQuery("$CLOUD_SELECT WHERE f.id=?", arrayOf(id.toString())).use {
        if (it.moveToFirst()) it.cloudFile() else null
    }

internal fun SyncDbHelper.cloudParts(id: Long): List<CloudPart> = readableDatabase.rawQuery(
    "SELECT part,file_id,message_id,size,role FROM cloud_parts WHERE cloud_id=? ORDER BY part", arrayOf(id.toString())
).use { rows ->
    buildList {
        while (rows.moveToNext()) add(CloudPart(rows.getInt(0),
            StoredFile(rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getString(4))))
    }
}

/** 每个文件只取一份。优先能直接下载的，再取较新的。 */
internal fun SyncDbHelper.cloudFilesFor(mediaIds: Collection<String>): Map<String, CloudFile> {
    val found = HashMap<String, CloudFile>()
    for (batch in mediaIds.distinct().chunked(400)) {
        readableDatabase.rawQuery("$CLOUD_SELECT WHERE f.media_id IN (${batch.joinToString(",") { "?" }}) ORDER BY f.id",
            batch.toTypedArray()).use { rows ->
            while (rows.moveToNext()) {
                val file = rows.cloudFile()
                val previous = found[file.target.mediaId]
                if (previous == null || cloudPreference.compare(file, previous) >= 0) found[file.target.mediaId] = file
            }
        }
    }
    return found
}

private val cloudPreference = compareBy<CloudFile>({ it.complete }, { it.direct }, { it.restoredAt != null }, { it.id })

/** 取回列表的四种视图。[LARGE] 是机器人接口下载不了、需要增强通道的文件。 */
internal enum class CloudView { ALL, WAITING, RESTORED, LARGE }

/** 同一文件发给多个接收方时只算一个，大小取最小的一份。 */
internal data class CloudTotals(val files: Int = 0, val bytes: Long = 0, val large: Int = 0)

private fun cloudFilter(query: LogQuery, view: CloudView, waitingOnly: Boolean = false): Pair<String, Array<String>> {
    val (where, args) = query.where("f.media_id", "f.file_name", CLOUD_TIME)
    val state = when (view) {
        CloudView.ALL -> "1"
        CloudView.WAITING -> CLOUD_WAITING
        CloudView.RESTORED -> CLOUD_RESTORED
        CloudView.LARGE -> CLOUD_LARGE
    }
    return "$where AND $state${if (waitingOnly) " AND $CLOUD_WAITING" else ""}" to args
}

/** 取回列表的一页，新的在前。 */
internal fun SyncDbHelper.cloudPage(query: LogQuery, view: CloudView, offset: Int, limit: Int): List<CloudFile> {
    val (where, args) = cloudFilter(query, view)
    val ids = readableDatabase.rawQuery("""SELECT f.media_id FROM cloud_files f WHERE $where GROUP BY f.media_id
        ORDER BY MAX($CLOUD_TIME) DESC, MAX(f.id) DESC LIMIT $limit OFFSET $offset""", args)
        .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
    val files = cloudFilesFor(ids)
    return ids.mapNotNull(files::get)
}

internal fun SyncDbHelper.cloudTotals(query: LogQuery, view: CloudView, waitingOnly: Boolean = false): CloudTotals {
    val (where, args) = cloudFilter(query, view, waitingOnly)
    return readableDatabase.rawQuery("""SELECT COUNT(*),COALESCE(SUM(size),0),COALESCE(SUM(large),0) FROM (
        SELECT MIN(MAX(f.size,(SELECT COALESCE(SUM(p.size),0) FROM cloud_parts p WHERE p.cloud_id=f.id))) AS size,
            $CLOUD_LARGE AS large FROM cloud_files f WHERE $where GROUP BY f.media_id)""", args)
        .use { it.moveToFirst(); CloudTotals(it.getInt(0), it.getLong(1), it.getInt(2)) }
}

/** 凭证完整且尚未取回的文件，按上传先后排列。同一文件发给多个接收方时只算一次。 */
internal fun SyncDbHelper.restorableCloudFiles(query: LogQuery = LogQuery(), view: CloudView = CloudView.ALL): List<CloudFile> {
    val (where, args) = cloudFilter(query, view, waitingOnly = true)
    val ids = readableDatabase.rawQuery("SELECT DISTINCT f.media_id FROM cloud_files f WHERE $where", args)
        .use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
    return cloudFilesFor(ids).values.filter { it.complete }.sortedBy { it.id }
}

internal fun SyncDbHelper.restorableCloudCount(): Int = readableDatabase.rawQuery(
    "SELECT COUNT(DISTINCT f.media_id) FROM cloud_files f WHERE $CLOUD_WAITING", null).use { it.moveToFirst(); it.getInt(0) }

internal fun SyncDbHelper.markCloudRestored(file: CloudFile, uri: String, at: Long = System.currentTimeMillis()) {
    writableDatabase.execSQL("UPDATE cloud_files SET restored_at=?,restored_uri=? WHERE id=?",
        arrayOf<Any?>(at, uri, file.id))
}

private const val CLOUD_WAITING = """f.parts=(SELECT COUNT(*) FROM cloud_parts p WHERE p.cloud_id=f.id)
    AND NOT EXISTS (SELECT 1 FROM cloud_files r WHERE r.media_id=f.media_id AND r.restored_at IS NOT NULL)"""

private const val CLOUD_RESTORED = "EXISTS (SELECT 1 FROM cloud_files r WHERE r.media_id=f.media_id AND r.restored_at IS NOT NULL)"

/** 每一份都含有超过机器人下载上限的部分。只要有一份能直接下载就不算。 */
private const val CLOUD_LARGE = """NOT EXISTS (SELECT 1 FROM cloud_files o WHERE o.media_id=f.media_id AND NOT EXISTS (
    SELECT 1 FROM cloud_parts p WHERE p.cloud_id=o.id AND p.size>${SplitArchive.DOWNLOAD_LIMIT_BYTES}))"""

private const val CLOUD_TIME = "(CASE WHEN f.saved_at>0 THEN f.saved_at ELSE f.created_at END)"

private const val CLOUD_SELECT = """SELECT f.id,f.media_id,f.channel_key,f.bot_id,f.file_name,f.size,f.crc,f.form,f.parts,f.saved_at,
    f.restored_at,f.restored_uri,
    (SELECT COUNT(*) FROM cloud_parts p WHERE p.cloud_id=f.id),
    (SELECT COALESCE(SUM(p.size),0) FROM cloud_parts p WHERE p.cloud_id=f.id),
    (SELECT COALESCE(MAX(p.size),0) FROM cloud_parts p WHERE p.cloud_id=f.id),f.created_at FROM cloud_files f"""

private fun Cursor.cloudFile() = CloudFile(getLong(0),
    CloudTarget(getString(1), getString(2), getLong(3), getString(4), getLong(5), if (isNull(6)) null else getLong(6),
        CloudForm.of(getString(7)), getInt(8), getLong(9)),
    getInt(12), getLong(13), getLong(14), if (isNull(10)) null else getLong(10), getString(11), getLong(15))

/** 本机保存的机器人令牌。取回必须使用当初发送的那个机器人。 */
internal object CloudTokens {
    fun find(context: Context, botId: Long): String? = all(context).firstOrNull { it.substringBefore(':').toLongOrNull() == botId }

    fun all(context: Context): List<String> {
        val recording = context.getSharedPreferences("recording_history_route", Context.MODE_PRIVATE)
            .getString("token", null)?.takeIf(BotTokenVault::isSealed)?.let(BotTokenVault::open)
        return listOf(ForwardingRoutes.botToken(context), ForwardingRoutes.historyBotToken(context),
            ForwardingRoutes.secondBotToken(context), recording.orEmpty())
            .filter { it.isNotEmpty() && ForwardingRoutes.credentialRejection(context, it) == null }.distinct()
    }
}
