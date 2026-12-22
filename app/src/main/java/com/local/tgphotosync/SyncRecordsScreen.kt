package com.local.tgphotosync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class SyncRecordsScreen(
    private val activity: MainActivity,
    root: View,
    private val primaryScope: LogMediaScope = LogMediaScope.REALTIME,
    embedded: Boolean = false,
    private val onPendingReviewChanged: () -> Unit
) : AutoCloseable {
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private val store = SyncLogStore(activity.applicationContext)
    private val mediaInspector = RecordMediaInspector(activity.applicationContext)
    private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val list = root.findViewById<ListView>(R.id.syncLogList)
    private val scopeTitle = root.findViewById<TextView>(R.id.recordScopeTitle)
    private val queueStatus = root.findViewById<TextView>(R.id.recordRealtimeQueue)
    private val switchScopeButton = root.findViewById<Button>(R.id.btnRecordLegacyScope)
    private val legacyHint = root.findViewById<TextView>(R.id.recordLegacyScopeHint)
    private val logButton = root.findViewById<Button>(R.id.btnRecordLog)
    private val failureButton = root.findViewById<Button>(R.id.btnRecordFailures)
    private val pendingButton = root.findViewById<Button>(R.id.btnRecordPending)
    private val refreshButton = root.findViewById<View>(R.id.btnRefreshRecords)
    private val pager = root.findViewById<View>(R.id.recordPager)
    private val pageNumber = root.findViewById<TextView>(R.id.recordPageNumber)
    private val previous = root.findViewById<Button>(R.id.btnPreviousSyncLog)
    private val next = root.findViewById<Button>(R.id.btnNextSyncLog)
    private val header = activity.layoutInflater.inflate(R.layout.record_list_header, list, false)
    private val filterGroup = header.findViewById<View>(R.id.recordFilters)
    private val summary = header.findViewById<TextView>(R.id.syncLogPageStatus)
    private val retryAll = header.findViewById<Button>(R.id.btnRetryAllFailures)
    private val retryReads = header.findViewById<Button>(R.id.btnRetryLocalReads)
    private val uncertain = header.findViewById<Button>(R.id.btnUncertainGallery)
    private val restoreButton = header.findViewById<Button>(R.id.btnCloudRestore)
    private val scanButton = header.findViewById<Button>(R.id.btnCloudScan)
    private val galleryReview = GalleryReviewDialog(activity, ::refresh)
    private val filters = listOf(
        null to header.findViewById<Button>(R.id.btnFilterAll),
        "ok" to header.findViewById<Button>(R.id.btnFilterSuccess),
        "fail" to header.findViewById<Button>(R.id.btnFilterFailure),
        "skip" to header.findViewById<Button>(R.id.btnFilterSkip)
    )

    private enum class Resolution { SAVED, NOT_FOUND, SYNC_ACTIVE, ERROR }

    private var mode = SyncLogMode.LOG
    private var scope = primaryScope
    private var currentFilter: String? = null
    private var offset = 0
    private var generation = 0
    private var loaded = false
    private var closed = false
    private var retrying = false
    private var canRetryAll = false
    private var restorable = 0
    private var restoring = CloudRestoreJob.state.running
    private val restoreObserver: () -> Unit = ::onRestoreChanged
    private var prompt: AlertDialog? = null

    init {
        if (embedded) {
            // 两个实例复用布局 ID，嵌入实例不把列表位置写进独立页面的状态。
            root.isSaveFromParentEnabled = false
            root.setPaddingRelative(0, root.paddingTop, 0, root.paddingBottom)
            list.setPaddingRelative(list.paddingStart, list.paddingTop, list.paddingEnd, 0)
            list.isNestedScrollingEnabled = true
        }
        list.addHeaderView(header, null, false)
        list.adapter = RecordsAdapter(emptyList())
        list.setOnItemClickListener { parent, _, position, _ ->
            (parent.getItemAtPosition(position) as? SyncLogRow)?.let(::openRow)
        }
        logButton.setOnClickListener { if (mode != SyncLogMode.LOG) showMode(SyncLogMode.LOG) }
        failureButton.setOnClickListener { if (mode != SyncLogMode.FAILURES) showMode(SyncLogMode.FAILURES) }
        pendingButton.setOnClickListener { if (mode != SyncLogMode.PENDING) showMode(SyncLogMode.PENDING) }
        switchScopeButton.setOnClickListener {
            selectScope(if (scope == LogMediaScope.LEGACY) primaryScope else LogMediaScope.LEGACY)
            load(0)
        }
        refreshButton.setOnClickListener { refresh() }
        previous.setOnClickListener { load((offset - PAGE_SIZE).coerceAtLeast(0)) }
        next.setOnClickListener { load(offset + PAGE_SIZE) }
        retryAll.setOnClickListener { confirmRetry(null) }
        retryReads.setOnClickListener {
            val selected = scope
            showPrompt(AlertDialog.Builder(activity).setTitle(R.string.gallery_retry_reads)
                .setMessage("将本任务中尚未成功且没有待核对回执的原文件读取失败项加入重试队列。")
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(R.string.failure_retry_confirm) { _, _ -> retry(selected, null, localReadsOnly = true) })
        }
        uncertain.setOnClickListener { galleryReview.openUncertain() }
        for ((status, button) in filters) {
            button.setOnClickListener {
                if (currentFilter != status) {
                    currentFilter = status
                    load(0)
                }
            }
        }
        restoreButton.setOnClickListener { if (CloudRestoreJob.state.running) confirmStopRestore() else confirmRestoreAll() }
        scanButton.setOnClickListener { confirmScan() }
        CloudRestoreJob.observe(restoreObserver)
        updateControls()
    }

    fun show(failures: Boolean = false, pending: Boolean = false, scope: LogMediaScope = primaryScope) {
        selectScope(scope)
        showMode(when {
            pending -> SyncLogMode.PENDING
            failures -> SyncLogMode.FAILURES
            else -> SyncLogMode.LOG
        })
    }

    fun showTransferAlert(alert: TransferAlert) {
        selectScope(alert.source.galleryScope)
        currentFilter = alert.status.takeUnless { it == "pending" }
        mode = if (alert.status == "pending") SyncLogMode.PENDING else SyncLogMode.LOG
        load(0, alert)
    }

    private fun selectScope(next: LogMediaScope) {
        require(next == primaryScope || next == LogMediaScope.LEGACY)
        if (scope == next) return
        scope = next
        currentFilter = null
        loaded = false
    }

    private fun showMode(next: SyncLogMode) {
        val modeChanged = mode != next
        mode = next
        if (modeChanged || !loaded) load(0) else refresh()
    }

    fun refresh() {
        load(offset)
    }

    fun renderRealtimeQueue(state: SyncSnapshot) {
        val message = activity.galleryQueueMessage(scope, state)
        queueStatus.isVisible = message != null
        if (queueStatus.text != message.orEmpty()) queueStatus.text = message.orEmpty()
    }

    private fun updateControls() {
        scopeTitle.setText(scopeLabel(scope))
        renderRealtimeQueue(SyncService.snapshot)
        val viewingLegacy = scope == LogMediaScope.LEGACY
        switchScopeButton.setText(if (viewingLegacy) R.string.records_scope_back else R.string.records_scope_legacy)
        legacyHint.isVisible = viewingLegacy
        logButton.isSelected = mode == SyncLogMode.LOG
        failureButton.isSelected = mode == SyncLogMode.FAILURES
        pendingButton.isSelected = mode == SyncLogMode.PENDING
        filterGroup.isVisible = mode == SyncLogMode.LOG
        filters.forEach { (status, button) -> button.isSelected = currentFilter == status }
        retryAll.isVisible = mode == SyncLogMode.FAILURES && canRetryAll
        retryAll.isEnabled = canRetryAll && !retrying
        retryReads.isVisible = mode == SyncLogMode.FAILURES && canRetryAll && scope == LogMediaScope.HISTORY
        retryReads.isEnabled = !retrying
        uncertain.isVisible = scope == LogMediaScope.HISTORY && mode == SyncLogMode.LOG
        renderRestore()
    }

    private fun renderRestore() {
        val job = CloudRestoreJob.state
        restoreButton.isVisible = mode == SyncLogMode.LOG && (job.running || restorable > 0)
        val text = if (job.running) activity.getString(R.string.cloud_job_tap_to_stop, describe(activity, job))
            else activity.getString(R.string.cloud_restore_all, restorable)
        if (restoreButton.text.toString() != text) restoreButton.text = text
        scanButton.isVisible = mode == SyncLogMode.LOG && scope == LogMediaScope.LEGACY && !job.running
    }

    private fun onRestoreChanged() {
        if (closed) return
        val finished = restoring && !CloudRestoreJob.state.running
        restoring = CloudRestoreJob.state.running
        renderRestore()
        // 两个日志页共用一个任务，只有正在显示的那页提示结果。
        if (!finished || !loaded) return
        if (list.isShown) CloudRestoreJob.state.message?.takeIf { it.isNotBlank() }?.let {
            showPrompt(AlertDialog.Builder(activity).setMessage(it).setPositiveButton(R.string.close_dialog, null))
        }
        refresh()
    }

    private fun confirmRestoreAll() {
        if (!canSaveFiles()) return
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_restore_start)
            .setMessage(activity.getString(R.string.cloud_restore_all_confirm, restorable))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.cloud_restore_start) { _, _ -> started(CloudRestoreJob.restoreAll(activity)) })
    }

    private fun confirmStopRestore() {
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_restore_cancel)
            .setMessage(R.string.cloud_restore_cancel_confirm)
            .setNegativeButton(R.string.close_dialog, null)
            .setPositiveButton(R.string.cloud_restore_cancel) { _, _ -> CloudRestoreJob.cancel(activity) })
    }

    private fun confirmScan() {
        val ready = EnhancedArchive.current.ready(activity)
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_scan_action).setMessage(R.string.cloud_scan_confirm)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(if (ready) R.string.cloud_scan_start else R.string.cloud_restore_setup) { _, _ ->
                if (ready) started(CloudRestoreJob.scan(activity)) else openEnhancedChannel()
            })
    }

    private fun openEnhancedChannel() = activity.startActivity(Intent(activity, TdlibActivity::class.java))

    private fun started(accepted: Boolean) {
        Toast.makeText(activity, if (accepted) R.string.cloud_restore_started else R.string.cloud_restore_busy, Toast.LENGTH_LONG).show()
    }

    /** Android 10 起存入自己的相册条目不需要授权，更早的版本需要先允许写入。 */
    private fun canSaveFiles(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || ContextCompat.checkSelfPermission(activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return true
        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), STORAGE_REQUEST)
        Toast.makeText(activity, R.string.cloud_restore_permission, Toast.LENGTH_LONG).show()
        return false
    }

    private fun load(requestedOffset: Int, alert: TransferAlert? = null) {
        if (closed) return
        loaded = true
        offset = requestedOffset
        val requestedMode = mode
        val requestedScope = scope
        val requestedFilter = currentFilter
        val request = ++generation
        canRetryAll = false
        updateControls()
        renderSummary(activity.getString(when (requestedMode) {
            SyncLogMode.FAILURES -> R.string.failure_records_loading
            SyncLogMode.PENDING -> R.string.records_pending_loading
            SyncLogMode.LOG -> R.string.sync_log_loading
        }))
        list.adapter = RecordsAdapter(emptyList())
        previous.isEnabled = false
        next.isEnabled = false
        refreshButton.isEnabled = false
        pager.isVisible = false
        dbExecutor.execute {
            val result = try {
                store.page(requestedScope, requestedMode, requestedFilter, requestedOffset, alert)
            } catch (_: SQLException) {
                null
            }
            activity.runOnUiThread {
                if (closed || request != generation) return@runOnUiThread
                refreshButton.isEnabled = true
                if (result == null) {
                    renderSummary(activity.getString(when (requestedMode) {
                        SyncLogMode.FAILURES -> R.string.failure_records_error
                        SyncLogMode.PENDING -> R.string.records_pending_error
                        SyncLogMode.LOG -> R.string.sync_log_error
                    }), R.drawable.ic_record_refresh)
                } else {
                    render(result)
                }
            }
        }
    }

    private fun render(page: SyncLogPage) {
        offset = page.offset
        canRetryAll = (page.failures?.failed ?: 0) > 0
        restorable = page.restorable
        updateControls()
        val message = when {
            mode == SyncLogMode.PENDING && page.rows.isEmpty() -> activity.getString(R.string.records_pending_empty)
            mode == SyncLogMode.PENDING -> activity.getString(R.string.records_pending_page,
                page.offset + 1, page.offset + page.rows.size)
            page.failures != null && page.failures.failed + page.failures.queued == 0 ->
                activity.getString(R.string.failure_records_empty)
            page.failures != null ->
                activity.getString(R.string.records_failed_summary, page.failures.failed, page.failures.queued)
            page.rows.isEmpty() && currentFilter == null && page.offset == 0 -> activity.getString(R.string.sync_log_none_yet)
            page.rows.isEmpty() -> activity.getString(R.string.sync_log_empty)
            else -> activity.getString(R.string.sync_log_page, page.offset + 1, page.offset + page.rows.size)
        }
        val waiting = SyncService.snapshot.connectionWait?.takeIf { !queueStatus.isVisible && runningTaskHandles(scope) }
        renderSummary(listOfNotNull(waiting, message).joinToString("\n\n"),
            if (page.rows.isEmpty() && waiting == null) R.drawable.ic_records else 0)
        list.adapter = RecordsAdapter(page.rows)
        val selected = page.focus?.takeIf { it in page.rows.indices }
        list.setSelection(selected?.let { list.headerViewsCount + it } ?: 0)
        previous.isEnabled = page.offset > 0
        next.isEnabled = page.hasNext
        pager.isVisible = previous.isEnabled || next.isEnabled
        pageNumber.text = activity.getString(R.string.records_page_number, page.offset / PAGE_SIZE + 1)
    }

    private fun renderSummary(message: CharSequence, icon: Int = 0) {
        summary.text = message
        summary.gravity = if (icon != 0) Gravity.CENTER else Gravity.START
        summary.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
    }

    private inner class RecordsAdapter(rows: List<SyncLogRow>) : ArrayAdapter<SyncLogRow>(activity, R.layout.item_sync_record, rows) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: activity.layoutInflater.inflate(R.layout.item_sync_record, parent, false)
            val row = requireNotNull(getItem(position))
            view.findViewById<TextView>(R.id.failureFileName).text = name(row)
            view.findViewById<TextView>(R.id.recordRowMeta).apply {
                text = metadata(row)
                val color = when (row.status) {
                    "ok" -> R.color.app_success
                    "fail" -> R.color.app_danger
                    "skip", "pending" -> R.color.app_warning
                    "retry" -> R.color.app_ink
                    else -> R.color.app_muted
                }
                setTextColor(ContextCompat.getColor(activity, color))
            }
            val description = view.findViewById<TextView>(R.id.failureDescription).apply {
                isVisible = row.detail.isNotBlank() || row.status == "fail"
                text = reason(row)
            }
            val action = if (row.pending == null || row.automatic) R.string.record_view_details else R.string.records_pending_view
            view.findViewById<TextView>(R.id.recordRowAction).setText(action)
            val content = listOfNotNull(metadata(row), name(row), description.text.takeIf { description.isVisible },
                activity.getString(action))
            view.contentDescription = content.joinToString("\n")
            return view
        }
    }

    private fun openRow(row: SyncLogRow) {
        if (row.pending?.let { it.divider || it.mediaId.startsWith("archive:") } == true) {
            showPrompt(configurePendingButtons(
                AlertDialog.Builder(activity).setTitle(name(row)).setMessage(pendingReason(row)), row
            ))
            return
        }
        val detail = activity.layoutInflater.inflate(R.layout.dialog_record_media, null)
        detail.findViewById<TextView>(R.id.recordDetailStatus).text = metadata(row)
        detail.findViewById<TextView>(R.id.recordDetailReason).text =
            if (row.pending == null) reason(row) else pendingReason(row)
        cloudDetail(row)?.let { detail.findViewById<TextView>(R.id.recordDetailReason).append(it) }
        val builder = AlertDialog.Builder(activity).setTitle(name(row)).setView(detail)
        configureRestore(builder, row)
        if (row.pending != null) {
            configurePendingButtons(builder, row)
        } else if (row.retryAvailable) {
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.failure_retry_one) { _, _ -> confirmRetry(row) }
        } else if (row.oversized) {
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.transfer_oversized_manual) { _, _ ->
                    AdvancedToolsGate.open(activity) { activity.startActivity(LargeFileActivity.intent(activity)) }
                }
        } else if (row.status == "ok" && row.mediaId.startsWith("img_") && scope != LogMediaScope.LEGACY) {
            val selectedScope = scope
            builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.motion_resend) { _, _ ->
                    galleryReview.preview(row.mediaId, selectedScope, row.time)
                }
        } else {
            builder.setPositiveButton(R.string.close_dialog, null)
        }
        val signal = CancellationSignal()
        val traceScope = scope
        var task: Future<*>? = null
        val dialog = showPrompt(builder) {
            task?.cancel(true)
            signal.cancel()
        }
        task = mediaExecutor.submit {
            if (!row.gallery) {
                activity.runOnUiThread {
                    if (!closed && prompt === dialog && dialog.isShowing) detail.findViewById<TextView>(R.id.recordDetailMediaStatus)
                        .setText(if (row.mediaId.startsWith(RECORDING_LOG_PREFIX)) R.string.record_media_recording
                            else R.string.record_media_found)
                }
                return@submit
            }
            val timeline = try {
                store.timeline(row, traceScope)
            } catch (_: SQLException) {
                activity.getString(R.string.trace_unavailable)
            }
            activity.runOnUiThread {
                if (!closed && prompt === dialog && dialog.isShowing) {
                    detail.findViewById<TextView>(R.id.recordDetailReason).append("\n\n$timeline")
                }
            }
            val result = try {
                mediaInspector.inspect(row.mediaId, row.fileName?.takeIf { it.isNotBlank() }, row.time, signal)
            } catch (_: OperationCanceledException) {
                return@submit
            }
            activity.runOnUiThread {
                if (!closed && prompt === dialog && dialog.isShowing) renderMedia(detail, result)
            }
        }
    }

    /** 成功的记录说明能不能取回、取回的是什么。 */
    private fun cloudDetail(row: SyncLogRow): String? {
        if (row.status != "ok") return null
        val file = row.cloud
        val lines = if (file == null) listOf(activity.getString(R.string.cloud_detail_none)) else buildList {
            val size = Formatter.formatShortFileSize(activity, file.target.size.takeIf { it > 0 } ?: file.bytes)
            add(when {
                !file.complete -> activity.getString(R.string.cloud_detail_incomplete, file.storedParts, file.target.parts)
                file.target.form == CloudForm.LIVE -> activity.getString(R.string.cloud_detail_live)
                file.target.form == CloudForm.VOLUMES -> activity.getString(R.string.cloud_detail_volumes, file.target.parts, size)
                else -> activity.getString(R.string.cloud_detail_document, size)
            })
            if (needsSetup(file)) add(activity.getString(R.string.cloud_detail_enhanced))
            file.restoredAt?.let { add(activity.getString(R.string.cloud_detail_restored, dateFormat.format(Date(it)))) }
        }
        return (if (reason(row).isBlank()) "" else "\n\n") + lines.joinToString("\n")
    }

    private fun needsSetup(file: CloudFile) = file.complete && !file.direct && !EnhancedArchive.current.ready(activity)

    private fun configureRestore(builder: AlertDialog.Builder, row: SyncLogRow) {
        val file = row.cloud?.takeIf { row.status == "ok" && it.complete } ?: return
        if (needsSetup(file)) {
            builder.setNeutralButton(R.string.cloud_restore_setup) { _, _ -> openEnhancedChannel() }
            return
        }
        builder.setNeutralButton(if (file.restoredAt == null) R.string.cloud_restore_one else R.string.cloud_restore_again) { _, _ ->
            if (canSaveFiles()) started(CloudRestoreJob.restoreOne(activity, file.id))
        }
    }

    private fun pendingReason(row: SyncLogRow): String = if (row.automatic) {
        row.detail + "\n\n" + activity.getString(R.string.records_auto_retry_hint)
    } else listOfNotNull(
        row.detail,
        activity.getString(R.string.records_pending_pause_first).takeIf { SyncService.snapshot.running },
        pendingResumeHint().takeUnless { SyncService.snapshot.running || scope == LogMediaScope.HISTORY }
    ).joinToString("\n\n")

    private fun pendingResumeHint(): String = activity.getString(
        R.string.records_pending_resume_realtime, activity.getString(R.string.overview_realtime_start)
    )

    private fun configurePendingButtons(builder: AlertDialog.Builder, row: SyncLogRow): AlertDialog.Builder {
        if (retrying || row.automatic) return builder.setPositiveButton(R.string.close_dialog, null)
        if (SyncService.snapshot.running) {
            return builder.setNegativeButton(R.string.close_dialog, null)
                .setPositiveButton(R.string.records_pause_album) { _, _ ->
                    SyncService.pause(activity)
                    Toast.makeText(activity, R.string.records_pause_album_next, Toast.LENGTH_LONG).show()
                    refresh()
                }
        }
        return builder.setNeutralButton(R.string.close_dialog, null)
            .setPositiveButton(R.string.records_pending_delivered) { _, _ -> confirmPendingResult(row, true) }
            .setNegativeButton(R.string.records_pending_retry) { _, _ -> confirmPendingResult(row, false) }
    }

    private fun confirmPendingResult(row: SyncLogRow, delivered: Boolean) {
        val pending = row.pending ?: return
        if (closed || retrying) return
        if (SyncService.snapshot.running) {
            Toast.makeText(activity, R.string.records_pending_pause_first, Toast.LENGTH_LONG).show()
            return
        }
        val action = if (delivered) R.string.records_pending_delivered else R.string.records_pending_retry
        val explanation = if (delivered) R.string.records_pending_delivered_confirm else R.string.records_pending_retry_confirm
        val message = listOf(name(row), row.detail, activity.getString(explanation)).joinToString("\n\n")
        showPrompt(AlertDialog.Builder(activity).setTitle(action).setMessage(message)
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.records_pending_confirm) { _, _ -> resolvePending(pending, delivered) })
    }

    private fun resolvePending(pending: SyncDbHelper.PendingDelivery, delivered: Boolean) {
        if (closed || retrying) return
        retrying = true
        updateControls()
        renderSummary(activity.getString(R.string.records_pending_resolving))
        val context = activity.applicationContext
        dbExecutor.execute {
            val result = try {
                if (SyncService.snapshot.running || !SyncService.awaitStoppedForRules(10_000L)) {
                    Resolution.SYNC_ACTIVE
                } else {
                    val saved = SyncService.withPausedSync {
                        SyncDbHelper(context).use { it.resolvePendingDelivery(pending.id, delivered, pending.scope) }
                    }
                    when (saved) {
                        true -> Resolution.SAVED
                        false -> Resolution.NOT_FOUND
                        null -> Resolution.SYNC_ACTIVE
                    }
                }
            } catch (_: SQLException) {
                Resolution.ERROR
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                Resolution.ERROR
            }
            activity.runOnUiThread {
                if (closed) return@runOnUiThread
                retrying = false
                val message = when (result) {
                    Resolution.SAVED -> if (delivered) R.string.records_pending_marked_received else R.string.records_pending_marked_retry
                    Resolution.NOT_FOUND -> R.string.records_pending_stale
                    Resolution.SYNC_ACTIVE -> R.string.records_pending_pause_first
                    Resolution.ERROR -> R.string.records_pending_save_error
                }
                if (result == Resolution.SAVED || result == Resolution.NOT_FOUND) onPendingReviewChanged()
                val feedback = activity.getString(message)
                Toast.makeText(activity, RuntimeText.display(if (result == Resolution.SAVED && scope == LogMediaScope.REALTIME) "$feedback\n${pendingResumeHint()}" else feedback),
                    Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun renderMedia(detail: View, result: RecordMediaInspector.Inspection) {
        val status = detail.findViewById<TextView>(R.id.recordDetailMediaStatus)
        val media = result.media
        if (media == null) {
            status.setText(result.unavailable ?: R.string.record_media_unavailable)
            return
        }
        val thumbnail = detail.findViewById<ImageView>(R.id.recordDetailThumbnail)
        thumbnail.isVisible = result.thumbnail != null
        thumbnail.setImageBitmap(result.thumbnail)
        thumbnail.contentDescription = activity.getString(
            if (media.isImage) R.string.record_media_photo_preview else R.string.record_media_video_preview
        )
        status.isVisible = result.thumbnail == null
        status.setText(R.string.record_media_preview_unavailable)
        detail.findViewById<TextView>(R.id.recordDetailMediaInfo).apply {
            text = mediaInfo(media)
            isVisible = true
        }
    }

    private fun mediaInfo(media: RecordMediaInspector.Media): String = buildList {
        val kind = activity.getString(if (media.isImage) R.string.record_media_photo else R.string.record_media_video)
        val type = media.mimeType?.let { activity.getString(R.string.record_media_format, kind, it) } ?: kind
        add(activity.getString(R.string.record_media_type, type))
        if (media.bytes > 0) {
            add(activity.getString(R.string.record_media_size, Formatter.formatShortFileSize(activity, media.bytes)))
        }
        if (media.width > 0 && media.height > 0) {
            add(activity.getString(R.string.record_media_dimensions, media.width, media.height))
        }
        if (media.duration > 0) {
            add(activity.getString(R.string.record_media_duration, DateUtils.formatElapsedTime(media.duration / 1_000)))
        }
        if (media.taken > 0) add(activity.getString(R.string.record_media_taken, dateFormat.format(Date(media.taken))))
        if (media.modified in 1..Long.MAX_VALUE / 1_000) {
            add(activity.getString(R.string.record_media_modified, dateFormat.format(Date(media.modified * 1_000))))
        }
    }.joinToString("\n")

    private fun confirmRetry(row: SyncLogRow?) {
        if (retrying) return
        val selectedScope = scope
        showPrompt(
            AlertDialog.Builder(activity)
                .setTitle(if (row == null) activity.getString(R.string.failure_retry_all) else name(row))
                .setMessage(if (row == null) activity.getString(
                    R.string.records_scope_retry_all, activity.getString(scopeLabel(selectedScope))
                ) else reason(row))
                .setNegativeButton(R.string.cancel_action, null)
                .setPositiveButton(if (row == null) R.string.failure_retry_confirm else R.string.failure_retry_one) { _, _ ->
                    retry(selectedScope, row?.mediaId)
                }
        )
    }

    private fun showPrompt(builder: AlertDialog.Builder, onDismiss: () -> Unit = {}): AlertDialog {
        prompt?.dismiss()
        val dialog = builder.create()
        prompt = dialog
        dialog.setOnDismissListener {
            if (prompt === dialog) prompt = null
            onDismiss()
        }
        dialog.show()
        return dialog
    }

    private fun retry(scope: LogMediaScope, mediaId: String?, localReadsOnly: Boolean = false) {
        if (closed || retrying) return
        retrying = true
        updateControls()
        renderSummary(activity.getString(R.string.records_retrying))
        val context = activity.applicationContext
        dbExecutor.execute {
            val changed = try {
                SyncDbHelper(context).use { db ->
                    db.requestRetry(scope, mediaId, localReadsOnly)
                }
            } catch (_: SQLException) {
                null
            }
            if (changed != null && changed > 0 && runningTaskHandles(scope)) SyncService.requestRescan()
            activity.runOnUiThread {
                if (closed) return@runOnUiThread
                retrying = false
                val message = when {
                    changed == null -> activity.getString(R.string.failure_retry_error)
                    changed == 0 -> activity.getString(R.string.failure_no_longer_failed)
                    runningTaskHandles(scope) -> activity.getString(R.string.failure_retry_queued_running, changed)
                    else -> activity.getString(R.string.records_scope_retry_queued, changed)
                }
                Toast.makeText(activity, RuntimeText.display(message), Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    private fun runningTaskHandles(scope: LogMediaScope): Boolean {
        val state = SyncService.snapshot
        return state.running && when (state.mode) {
            SyncMode.HISTORY_ONLY -> scope != LogMediaScope.REALTIME
            SyncMode.REALTIME_ONLY -> scope != LogMediaScope.HISTORY
            SyncMode.COMBINED -> true
            null -> false
        }
    }

    private fun name(row: SyncLogRow): String = galleryLogName(row.fileName)
        ?: activity.getString(R.string.failure_no_name)

    private fun metadata(row: SyncLogRow): String {
        val label = when (row.status) {
            "ok" -> R.string.sync_log_succeeded
            "fail" -> R.string.sync_log_failed
            "skip" -> R.string.sync_log_skipped
            "retry" -> R.string.records_waiting_retry
            "pending" -> if (row.automatic) R.string.records_auto_retry else R.string.records_pending_status
            else -> R.string.sync_log_unknown
        }
        val time = if (row.time > 0) dateFormat.format(Date(row.time)) else activity.getString(R.string.trace_unknown)
        val cloud = row.cloud?.let {
            when {
                it.restoredAt != null -> R.string.cloud_state_restored
                !it.complete -> null
                needsSetup(it) -> R.string.cloud_state_enhanced
                else -> R.string.cloud_state_ready
            }
        }
        return activity.getString(R.string.records_item_meta,
            if (cloud == null) activity.getString(label) else "${activity.getString(label)} · ${activity.getString(cloud)}", time)
    }

    private fun reason(row: SyncLogRow): String = if (row.pending != null) row.detail
        else activity.galleryLogReason(row.status, row.detail)

    private fun scopeLabel(scope: LogMediaScope): Int = when (scope) {
        LogMediaScope.HISTORY -> R.string.records_scope_history
        LogMediaScope.REALTIME -> R.string.records_scope_realtime
        LogMediaScope.LEGACY -> R.string.records_scope_legacy
    }

    override fun close() {
        galleryReview.close()
        closed = true
        CloudRestoreJob.stopObserving(restoreObserver)
        prompt?.dismiss()
        mediaExecutor.shutdownNow()
        dbExecutor.shutdown()
    }

    private companion object {
        const val PAGE_SIZE = SyncLogStore.PAGE_SIZE
        const val STORAGE_REQUEST = 7301
    }
}
