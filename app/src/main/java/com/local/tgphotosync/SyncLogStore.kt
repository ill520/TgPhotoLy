package com.local.tgphotosync

import android.content.ContentValues
import android.content.Context
import java.text.DateFormat
import java.util.Date

/**
 * 同步日志的读取层：成功、失败、待送达三种列表共用一种行，附带每个文件能否从 Telegram 取回。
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

internal enum class SyncLogMode { LOG, FAILURES, PENDING }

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
    val oversized: Boolean get() = status == "skip" && UploadIssue.fromLegacyDetail(detail).code == "MEDIA-SIZE"
}

internal data class SyncLogPage(
    val offset: Int,
    val rows: List<SyncLogRow>,
    val hasNext: Boolean,
    val failures: FailureCounts? = null,
    /** 需要定位的行，从主页提醒进入时使用。 */
    val focus: Int? = null,
    /** 凭证完整且尚未取回的文件数。 */
    val restorable: Int = 0
)

internal class SyncLogStore(private val context: Context) {
    fun page(scope: LogMediaScope, mode: SyncLogMode, filter: String?, requestedOffset: Int, alert: TransferAlert? = null): SyncLogPage =
        SyncDbHelper(context).use { db ->
            val start = alert?.let { db.alertPosition(it) / PAGE_SIZE * PAGE_SIZE } ?: requestedOffset
            val page = when (mode) {
                SyncLogMode.LOG -> log(db, scope, filter, start)
                SyncLogMode.FAILURES -> failures(db, scope, start)
                SyncLogMode.PENDING -> pending(db, scope, start)
            }
            if (alert == null) page
            else page.copy(focus = page.rows.indexOfFirst { (it.pending?.id ?: it.logId) == alert.id })
        }

    private fun log(db: SyncDbHelper, scope: LogMediaScope, filter: String?, offset: Int): SyncLogPage {
        val records = db.getSyncLog(scope, filter, offset, PAGE_SIZE + 1)
        val shown = records.take(PAGE_SIZE)
        val cloud = db.cloudFilesFor(shown.filter { it.status == "ok" }.map { it.mediaId })
        val rows = shown.map {
            SyncLogRow(it.fileName, it.detail, it.updatedAt, it.status, it.mediaId, logId = it.logId,
                cloud = cloud[it.mediaId]?.takeIf { _ -> it.status == "ok" })
        }
        return SyncLogPage(offset, rows, records.size > PAGE_SIZE, restorable = db.restorableCloudCount())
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
    fun timeline(row: SyncLogRow, scope: LogMediaScope): String = SyncDbHelper(context).use { db ->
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

internal fun SyncDbHelper.getSyncLog(scope: LogMediaScope, status: String? = null, offset: Int = 0, limit: Int = 100): List<SyncLogRecord> {
    val bounds = arrayOf(limit.coerceIn(1, 101).toString(), offset.coerceAtLeast(0).toString())
    val where = when (status) {
        null -> "log_scope = ?"
        "fail" -> "log_scope = ? AND status IN (?, '$GALLERY_TRANSFER_BLOCKED')"
        else -> "log_scope = ? AND status = ?"
    }
    return readableDatabase.rawQuery(
        "SELECT media_id, file_name, status, detail, updated_at, log_id FROM sync_log WHERE $where ORDER BY log_id DESC LIMIT ? OFFSET ?",
        if (status == null) arrayOf(scope.storedValue, *bounds) else arrayOf(scope.storedValue, status, *bounds)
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
