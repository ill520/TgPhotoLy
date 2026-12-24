package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import java.io.OutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * 同步日志的读取层：同步日志、取回文件、失败重试、待送达四种列表共用一种行，附带每个文件能否从 Telegram 取回。
 * 这里只读本机记录。应用不提供删除 Telegram 消息的功能，任何改动都不得加入。
 * 界面只负责显示，所有数据库读取都在这里，须在后台线程调用。
 */
internal data class FailureRecord(
    val mediaId: String,
    val fileName: String?,
    val detail: String,
    val updatedAt: Long,
    val status: String
)

internal data class SyncLogRecord(
    val mediaId: String,
    val fileName: String?,
    val detail: String,
    val updatedAt: Long,
    val status: String,
    val logId: Long = 0
)

internal data class FailureCounts(val failed: Int, val queued: Int)

internal enum class SyncLogMode { LOG, CLOUD, FAILURES, PENDING }

/** 当前筛选条件下各种结果的条数。 */
internal data class LogCounts(val ok: Int = 0, val failed: Int = 0, val skipped: Int = 0, val total: Int = 0)

internal data class SyncLogRow(
    val fileName: String?,
    val detail: String,
    val time: Long,
    val status: String,
    val mediaId: String,
    val retryAvailable: Boolean = false,
    val pending: SyncDbHelper.PendingDelivery? = null,
    val logId: Long? = null,
    val cloud: CloudFile? = null
) {
    val automatic: Boolean get() = pending != null && pending.numericTarget && pending.scope != LogMediaScope.LEGACY &&
        !pending.mediaId.startsWith("archive:") && isGalleryNetworkRetry(pending.diagnostic)
    /** 相册条目才能在本机相册里核对和预览。 */
    val gallery: Boolean get() = !mediaId.startsWith(RECORDING_LOG_PREFIX) && !mediaId.startsWith(CloudHistoryScan.FOUND_PREFIX)
    /** 记录写入的时间。取回列表显示的是照片保存时间，核对本机文件时要用上传时间。 */
    val loggedAt: Long get() = if (logId == null && cloud != null) cloud.createdAt else time
    val kind: LogKind? get() = LogQuery.kindOf(mediaId, fileName)
    val oversized: Boolean get() = status == "skip" && UploadIssue.fromLegacyDetail(detail).code == "MEDIA-SIZE"
}

internal data class SyncLogPage(
    val offset: Int,
    val rows: List<SyncLogRow>,
    val hasNext: Boolean,
    val failures: FailureCounts? = null,
    /** 需要定位的行，从主页提醒进入时使用。 */
    val focus: Int? = null,
    val counts: LogCounts? = null,
    /** 取回列表中符合筛选条件的全部文件。 */
    val cloud: CloudTotals? = null,
    /** 其中凭证完整且尚未取回的部分。 */
    val waiting: CloudTotals? = null
)

internal class SyncLogStore(private val context: Context) {
    fun page(scope: LogMediaScope, mode: SyncLogMode, filter: String?, requestedOffset: Int, alert: TransferAlert? = null,
        query: LogQuery = LogQuery(), view: CloudView = CloudView.ALL): SyncLogPage =
        SyncDbHelper(context).use { db ->
            val start = alert?.let { db.alertPosition(it) / PAGE_SIZE * PAGE_SIZE } ?: requestedOffset
            val page = when (mode) {
                SyncLogMode.LOG -> log(db, scope, filter, start, query)
                SyncLogMode.CLOUD -> cloud(db, query, view, start)
                SyncLogMode.FAILURES -> failures(db, scope, start)
                SyncLogMode.PENDING -> pending(db, scope, start)
            }
            if (alert == null) page
            else page.copy(focus = page.rows.indexOfFirst { (it.pending?.id ?: it.logId) == alert.id })
        }

    private fun log(db: SyncDbHelper, scope: LogMediaScope, filter: String?, offset: Int, query: LogQuery): SyncLogPage {
        val records = db.getSyncLog(scope, filter, offset, PAGE_SIZE + 1, query)
        val shown = records.take(PAGE_SIZE)
        val cloud = db.cloudFilesFor(shown.filter { it.status == "ok" }.map { it.mediaId })
        val rows = shown.map {
            SyncLogRow(it.fileName, it.detail, it.updatedAt, it.status, it.mediaId, logId = it.logId,
                cloud = cloud[it.mediaId]?.takeIf { _ -> it.status == "ok" })
        }
        return SyncLogPage(offset, rows, records.size > PAGE_SIZE, counts = db.logCounts(scope, query))
    }

    /** 取回列表不分历史和实时，同一文件只列一次。 */
    private fun cloud(db: SyncDbHelper, query: LogQuery, view: CloudView, requestedOffset: Int): SyncLogPage {
        val totals = db.cloudTotals(query, view)
        // 取回后「未取回」会变少，停留在最后一个仍有内容的页。
        val offset = requestedOffset.coerceAtMost((totals.files - 1).coerceAtLeast(0) / PAGE_SIZE * PAGE_SIZE)
        val rows = db.cloudPage(query, view, offset, PAGE_SIZE).map {
            SyncLogRow(it.target.name, "", it.shownAt, "ok", it.target.mediaId, cloud = it)
        }
        return SyncLogPage(offset, rows, offset + PAGE_SIZE < totals.files, cloud = totals,
            waiting = db.cloudTotals(query, view, waitingOnly = true))
    }

    /** 把符合当前筛选的日志写成表格，用电脑或手机的表格应用打开。只含界面上能看到的内容，返回条数。 */
    fun export(scope: LogMediaScope, filter: String?, query: LogQuery, output: OutputStream): Int = SyncDbHelper(context).use { db ->
        fun cell(value: String): String {
            // 以这些字符开头的单元格会被表格应用当成公式执行。
            val safe = if (value.firstOrNull() in setOf('=', '+', '-', '@')) "'$value" else value
            return "\"" + safe.replace("\"", "\"\"") + "\""
        }
        val writer = output.bufferedWriter(Charsets.UTF_8)
        fun line(vararg cells: String) { writer.write(cells.joinToString(",", postfix = "\r\n", transform = ::cell)) }
        writer.write("\uFEFF")
        line(context.getString(R.string.log_column_time), context.getString(R.string.log_column_status),
            context.getString(R.string.log_column_name), context.getString(R.string.log_column_detail))
        val clock = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        var written = 0
        // 导出期间新增的记录不混入，翻页才不会重复或遗漏。
        var before = Long.MAX_VALUE
        while (true) {
            val records = db.getSyncLog(scope, filter, 0, 101, query, before)
            for (record in records) {
                line(clock.format(Date(record.updatedAt)), context.getString(logStatusLabel(record.status)),
                    galleryLogName(record.fileName) ?: context.getString(R.string.failure_no_name),
                    RuntimeText.display(context.galleryLogReason(record.status, record.detail)))
            }
            written += records.size
            before = records.lastOrNull()?.logId ?: break
        }
        writer.flush()
        written
    }

    /** 能直接打开的 Telegram 消息：(频道编号, 消息编号)。只有数字频道和超级群有消息链接，分卷指向第一卷。 */
    fun telegramMessage(file: CloudFile): Pair<Long, Long>? {
        val message = SyncDbHelper(context).use { it.cloudParts(file.id) }.firstOrNull()?.file?.messageId?.takeIf { it > 0 } ?: return null
        val target = (targets(LogMediaScope.LEGACY) + cloudScanTargets(context).map { it.first.toString() })
            .firstOrNull { telegramChannelKey(it) == file.target.channelKey } ?: return null
        val channel = target.takeIf { it.startsWith("-100") }?.drop(4)?.toLongOrNull() ?: return null
        return channel to message
    }

    private fun failures(db: SyncDbHelper, scope: LogMediaScope, offset: Int): SyncLogPage {
        val counts = db.getFailureCounts(scope)
        val total = counts.failed + counts.queued
        // 重试后总数会变少，停留在最后一个仍有内容的页。
        val position = offset.coerceAtMost((total - 1).coerceAtLeast(0) / PAGE_SIZE * PAGE_SIZE)
        val rows = db.getFailureRecords(scope, position, PAGE_SIZE).map {
            SyncLogRow(it.fileName, it.detail, it.updatedAt, it.status, it.mediaId, it.status == "fail")
        }
        return SyncLogPage(position, rows, position + PAGE_SIZE < total, counts)
    }

    private fun pending(db: SyncDbHelper, scope: LogMediaScope, requestedOffset: Int): SyncLogPage {
        val requested = db.getPendingDeliveries(scope, requestedOffset, PAGE_SIZE + 1)
        val offset = if (requested.isEmpty()) 0 else requestedOffset
        val records = if (offset == requestedOffset) requested else db.getPendingDeliveries(scope, 0, PAGE_SIZE + 1)
        if (records.isEmpty()) return SyncLogPage(offset, emptyList(), false)
        val labels = channelLabels(scope, records.map { it.channelKey })
        val unknown = context.getString(R.string.trace_unknown)
        val clock = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
        val rows = records.take(PAGE_SIZE).map { record ->
            val place = context.getString(R.string.records_pending_destination,
                record.date.takeIf { it.matches(ISO_DATE) } ?: unknown,
                record.updatedAt.takeIf { it > 0 }?.let { clock.format(Date(it)) } ?: unknown,
                labels[record.channelKey] ?: context.getString(R.string.records_pending_unknown_channel))
            SyncLogRow(if (record.divider) context.getString(R.string.records_pending_divider) else record.fileName,
                context.galleryLogReason("pending", record.diagnostic) + "\n" + place,
                record.updatedAt, "pending", record.mediaId, pending = record)
        }
        return SyncLogPage(offset, rows, records.size > PAGE_SIZE)
    }

    /** 数据库只存接收方的摘要，用当前配置里的会话逐个比对出名称。 */
    private fun channelLabels(scope: LogMediaScope, keys: List<String>): Map<String, String> {
        val channels = targets(scope).associateByTo(mutableMapOf(), ::telegramChannelKey)
        if (scope != LogMediaScope.LEGACY && keys.any { it !in channels }) {
            // 原映射可能已经删除。另一项任务已配置的相同数字会话仍能与原回执的摘要精确匹配。
            val other = if (scope == LogMediaScope.HISTORY) LogMediaScope.REALTIME else LogMediaScope.HISTORY
            targets(other).filter { it.toLongOrNull() != null }.associateByTo(channels, ::telegramChannelKey)
        }
        return channels.filterKeys { it in keys }.mapValues { context.forwardingTargetLabel(null, it.value) }
    }

    private fun targets(scope: LogMediaScope): Collection<String> = when (scope) {
        LogMediaScope.HISTORY -> historyTargets()
        LogMediaScope.REALTIME -> realtimeTargets()
        LogMediaScope.LEGACY -> historyTargets() + realtimeTargets() + ForwardingRoutes.legacyDraft(context).values
    }

    private fun historyTargets(): List<String> {
        val config = runCatching { ForwardingRoutes.activeConfig(context) }.getOrNull() ?: return emptyList()
        val saved = ForwardingRoutes.load(context)
        return config.channels.values + (saved?.years?.values.orEmpty() + listOfNotNull(saved?.unified)).map { it.chatId.toString() }
    }

    // 来源或机器人授权变化后，摘要仍要能认出原来的会话。
    private fun realtimeTargets(): List<String> {
        val config = runCatching { RealtimeSyncSettings.activeConfig(context, restoring = true) }.getOrNull()
        val saved = LiveRouteSlot.entries.mapNotNull { RealtimeSyncSettings.load(context, it).target?.toLongOrNull()?.toString() }
        return saved + config?.channels?.values.orEmpty() + LiveForwardRoutes.photoRoutes(context, restoring = true).targets
    }

    /** 详情里的过程说明：时间线，加上期间每次重试的原因。 */
    fun timeline(shown: SyncLogRow, shownScope: LogMediaScope): String = SyncDbHelper(context).use { db ->
        // 取回列表的行不带日志编号，先找到当初那条成功记录。
        val origin = if (shown.logId == null && shown.cloud != null) db.lastSuccess(shown.mediaId) else null
        val row = if (origin == null) shown else shown.copy(logId = origin.second.logId, time = origin.second.updatedAt)
        val scope = origin?.first ?: shownScope
        val times = db.galleryTimeline(context, row.mediaId, scope, row.status, row.time, row.logId, row.pending?.id,
            UploadIssue.fromLegacyDetail(row.detail))
        val clock = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val retries = db.retryEvents(row.mediaId, scope, if (row.pending == null) row.time else System.currentTimeMillis())
            .map { (at, code) -> context.getString(R.string.trace_retry_line, clock.format(Date(at)),
                context.galleryLogReason("fail", "[$code]")) }
        (listOf(times) + if (retries.isEmpty()) emptyList() else listOf("", context.getString(R.string.trace_retry_title)) + retries)
            .joinToString("\n")
    }

    companion object {
        const val PAGE_SIZE = 50
        private val ISO_DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}

/** 这次记录之前最近几次重试的时间和错误码。排队等无错误码的事件不显示。 */
internal fun SyncDbHelper.retryEvents(mediaId: String, scope: LogMediaScope, until: Long, limit: Int = 5): List<Pair<Long, String>> =
    readableDatabase.rawQuery("""SELECT event_at,COALESCE(network_code,error_code) FROM developer_upload_events
        WHERE media_id=? AND scope=? AND status='retry' AND event_at BETWEEN 1 AND ? AND COALESCE(network_code,error_code) IS NOT NULL
        ORDER BY id DESC LIMIT ?""", arrayOf(mediaId, scope.storedValue, until.toString(), limit.toString())).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getLong(0) to rows.getString(1)) }.asReversed()
    }

internal fun SyncDbHelper.getFailureCounts(scope: LogMediaScope): FailureCounts = readableDatabase.rawQuery(
    """
    SELECT COUNT(CASE WHEN status = 'fail' THEN 1 END),
           COUNT(CASE WHEN status = 'retry' THEN 1 END)
    FROM media_records
    WHERE log_scope = ? AND status IN ('fail', 'retry')
      AND NOT (status = 'fail' AND detail IS '手动停止')
    """.trimIndent(), arrayOf(scope.storedValue)
).use { cursor ->
    cursor.moveToFirst()
    FailureCounts(cursor.getInt(0), cursor.getInt(1))
}

internal fun SyncDbHelper.getFailureRecords(scope: LogMediaScope, offset: Int = 0, limit: Int = 100): List<FailureRecord> =
    readableDatabase.rawQuery(
        """
        SELECT media_id, file_name, detail, updated_at, status
        FROM media_records
        WHERE log_scope = ? AND status IN ('fail', 'retry')
          AND NOT (status = 'fail' AND detail IS '手动停止')
        ORDER BY CASE status WHEN 'fail' THEN 0 ELSE 1 END, updated_at DESC, media_id
        LIMIT ? OFFSET ?
        """.trimIndent(),
        arrayOf(scope.storedValue, limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                add(FailureRecord(id, cursor.getString(1), cursor.getString(2).orEmpty(),
                    cursor.getLong(3), cursor.getString(4)))
            }
        }
    }

internal fun SyncDbHelper.requestRetry(scope: LogMediaScope, mediaId: String? = null, localReadsOnly: Boolean = false): Int {
    val values = ContentValues().apply {
        put("status", "retry")
        put("updated_at", System.currentTimeMillis())
    }
    val failed = """log_scope = ? AND status = 'fail' AND detail IS NOT '手动停止'
        AND (NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
             OR EXISTS (SELECT 1 FROM gallery_target_failure f WHERE f.media_id=media_records.media_id))
        AND NOT EXISTS (SELECT 1 FROM pending_archive_members a WHERE a.media_id=media_records.media_id)""" +
        if (localReadsOnly) " AND (${SyncDbHelper.LOCAL_READ_ERRORS})" else ""
    return writableDatabase.update(
        "media_records", values,
        if (mediaId == null) failed else "$failed AND media_id = ?",
        if (mediaId == null) arrayOf(scope.storedValue) else arrayOf(scope.storedValue, mediaId)
    )
}

internal fun SyncDbHelper.lastSuccess(mediaId: String): Pair<LogMediaScope, SyncLogRecord>? = readableDatabase.rawQuery(
    "SELECT log_scope,file_name,updated_at,log_id FROM sync_log WHERE media_id=? AND status='ok' ORDER BY log_id DESC LIMIT 1",
    arrayOf(mediaId)).use {
    if (!it.moveToFirst()) null else LogMediaScope.fromStored(it.getString(0)) to
        SyncLogRecord(mediaId, it.getString(1), "", it.getLong(2), "ok", it.getLong(3))
}

internal fun SyncDbHelper.logCounts(scope: LogMediaScope, query: LogQuery = LogQuery()): LogCounts {
    val (matching, args) = query.where("media_id", "file_name", "updated_at")
    return readableDatabase.rawQuery("SELECT status,COUNT(*) FROM sync_log WHERE log_scope=? AND $matching GROUP BY status",
        arrayOf(scope.storedValue, *args)).use { rows ->
        val found = buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getInt(1)) }
        LogCounts(found["ok"] ?: 0, (found["fail"] ?: 0) + (found[GALLERY_TRANSFER_BLOCKED] ?: 0), found["skip"] ?: 0, found.values.sum())
    }
}

/** 日志状态对应的文字，列表和导出共用。 */
internal fun logStatusLabel(status: String): Int = when (status) {
    "ok" -> R.string.sync_log_succeeded
    "fail" -> R.string.sync_log_failed
    "skip" -> R.string.sync_log_skipped
    "retry" -> R.string.records_waiting_retry
    else -> R.string.sync_log_unknown
}

/** [before] 只取编号更小的记录，用于稳定翻页。 */
internal fun SyncDbHelper.getSyncLog(scope: LogMediaScope, status: String? = null, offset: Int = 0, limit: Int = 100,
    query: LogQuery = LogQuery(), before: Long = Long.MAX_VALUE): List<SyncLogRecord> {
    val bounds = arrayOf(limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
    val (matching, args) = query.where("media_id", "file_name", "updated_at")
    val where = when (status) {
        null -> "log_scope = ?"
        "fail" -> "log_scope = ? AND status IN (?, '$GALLERY_TRANSFER_BLOCKED')"
        else -> "log_scope = ? AND status = ?"
    }
    return readableDatabase.rawQuery(
        "SELECT media_id, file_name, status, detail, updated_at, log_id FROM sync_log WHERE $where AND log_id<$before AND $matching ORDER BY log_id DESC LIMIT ? OFFSET ?",
        if (status == null) arrayOf(scope.storedValue, *args, *bounds) else arrayOf(scope.storedValue, status, *args, *bounds)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val state = cursor.getString(2)
                add(SyncLogRecord(cursor.getString(0), cursor.getString(1), cursor.getString(3).orEmpty(),
                    cursor.getLong(4), if (state == GALLERY_TRANSFER_BLOCKED) "fail" else state, cursor.getLong(5)))
            }
        }
    }
}

internal fun SyncDbHelper.getPendingDeliveries(scope: LogMediaScope, offset: Int = 0, limit: Int = 100): List<SyncDbHelper.PendingDelivery> = readableDatabase.rawQuery(
    "SELECT ${SyncDbHelper.pendingColumns} FROM pending_delivery WHERE log_scope = ? ORDER BY id DESC LIMIT ? OFFSET ?",
    arrayOf(scope.storedValue, limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
).use { cursor ->
    buildList { while (cursor.moveToNext()) add(with(this@getPendingDeliveries) { cursor.pendingDelivery() }) }
}
