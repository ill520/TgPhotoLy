package com.local.tgphotosync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import java.io.IOException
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
) : AutoCloseable, RecordRowHost {
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private val mediaExecutor = Executors.newSingleThreadExecutor()
    private val store = SyncLogStore(activity.applicationContext)
    private val mediaInspector = RecordMediaInspector(activity.applicationContext)
    private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT)
    private val thumbnails = RecordThumbnails(activity.applicationContext)
    private val filterDialog = LogFilterDialog(activity, ::applyQuery)
    private val list = root.findViewById<ListView>(R.id.syncLogList)
    private val scopeTitle = root.findViewById<TextView>(R.id.recordScopeTitle)
    private val queueStatus = root.findViewById<TextView>(R.id.recordRealtimeQueue)
    private val switchScopeButton = root.findViewById<Button>(R.id.btnRecordLegacyScope)
    private val legacyHint = root.findViewById<TextView>(R.id.recordLegacyScopeHint)
    private val logButton = root.findViewById<Button>(R.id.btnRecordLog)
    private val cloudButton = root.findViewById<Button>(R.id.btnRecordCloud)
    private val searchRow = root.findViewById<View>(R.id.recordSearchRow)
    private val search = root.findViewById<EditText>(R.id.recordSearch)
    private val filterButton = root.findViewById<View>(R.id.btnRecordFilter)
    private val exportButton = root.findViewById<View>(R.id.btnRecordExport)
    private val selectButton = root.findViewById<View>(R.id.btnRecordSelect)
    private val jobBar = root.findViewById<View>(R.id.recordJobBar)
    private val jobText = root.findViewById<TextView>(R.id.recordJobText)
    private val jobProgress = root.findViewById<ProgressBar>(R.id.recordJobProgress)
    private val selectBar = root.findViewById<View>(R.id.recordSelectBar)
    private val selectText = root.findViewById<TextView>(R.id.recordSelectText)
    private val selectGo = root.findViewById<Button>(R.id.btnSelectRestore)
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
    private val clearQuery = header.findViewById<Button>(R.id.btnClearQuery)
    private val footer = activity.layoutInflater.inflate(R.layout.record_list_footer, list, false)
    private val scanButton = footer.findViewById<Button>(R.id.btnCloudScan)
    private val galleryReview = GalleryReviewDialog(activity, ::refresh)
    private val filters = listOf(
        null to header.findViewById<Button>(R.id.btnFilterAll),
        "ok" to header.findViewById<Button>(R.id.btnFilterSuccess),
        "fail" to header.findViewById<Button>(R.id.btnFilterFailure),
        "skip" to header.findViewById<Button>(R.id.btnFilterSkip)
    )
    /** 同一排按钮在取回列表里换成另外四种视图，顺序与 [filters] 对应。 */
    private val views = listOf(CloudView.ALL to R.string.records_filter_all, CloudView.WAITING to R.string.cloud_view_waiting,
        CloudView.RESTORED to R.string.cloud_view_restored, CloudView.LARGE to R.string.cloud_view_large)
    private val statusLabels = listOf(R.string.records_filter_all, R.string.sync_log_succeeded, R.string.sync_log_failed,
        R.string.sync_log_skipped)

    private enum class Resolution { SAVED, NOT_FOUND, SYNC_ACTIVE, ERROR }

    private var mode = SyncLogMode.LOG
    private var scope = primaryScope
    private var currentFilter: String? = null
    private var offset = 0
    private var generation = 0
    private var shownQuery = LogQuery()
    private var rowsAdapter: RecordRowsAdapter? = null
    private var loaded = false
    private var closed = false
    private var retrying = false
    private var canRetryAll = false
    private var query = LogQuery()
    private var view = CloudView.ALL
    private var counts = LogCounts()
    private var waiting = CloudTotals()
    private var rows = emptyList<SyncLogRow>()
    private val picked = LinkedHashMap<Long, CloudFile>()
    override var selecting = false
        private set
    private var refreshedDone = 0
    private var refreshAfter = 0L
    private val searchTask = Runnable { if (loaded) load(0, soft = true) }
    private val leaveSelection = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val visible = list.isShown
            stopSelecting()
            // 已经切到别的页面时，这次返回交还给原来的处理。
            if (!visible) activity.onBackPressedDispatcher.onBackPressed()
        }
    }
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
        list.addFooterView(footer, null, false)
        showRows(emptyList())
        list.setOnItemClickListener { parent, _, position, _ ->
            (parent.getItemAtPosition(position) as? SyncLogRow)?.let { if (selecting) toggle(it) else openRow(it) }
        }
        list.setOnItemLongClickListener { parent, _, position, _ ->
            val row = parent.getItemAtPosition(position) as? SyncLogRow
            if (row == null || !selectable(row)) false else {
                startSelecting()
                toggle(row)
                true
            }
        }
        logButton.setOnClickListener { if (mode != SyncLogMode.LOG) showMode(SyncLogMode.LOG) }
        cloudButton.setOnClickListener { if (mode != SyncLogMode.CLOUD) showMode(SyncLogMode.CLOUD) }
        failureButton.setOnClickListener { if (mode != SyncLogMode.FAILURES) showMode(SyncLogMode.FAILURES) }
        pendingButton.setOnClickListener { if (mode != SyncLogMode.PENDING) showMode(SyncLogMode.PENDING) }
        switchScopeButton.setOnClickListener {
            selectScope(if (scope == LogMediaScope.LEGACY) primaryScope else LogMediaScope.LEGACY)
            load(0)
        }
        refreshButton.setOnClickListener {
            thumbnails.retryMissing()
            refresh()
        }
        search.doAfterTextChanged {
            query = query.copy(text = it?.toString().orEmpty())
            search.removeCallbacks(searchTask)
            // 停止输入片刻再查，避免每个字都读一遍数据库。
            search.postDelayed(searchTask, 300)
        }
        search.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) hideKeyboard()
            action == EditorInfo.IME_ACTION_SEARCH
        }
        filterButton.setOnClickListener {
            hideKeyboard()
            filterDialog.open(query)
        }
        clearQuery.setOnClickListener { applyQuery(LogQuery()) }
        exportButton.setOnClickListener { confirmExport() }
        selectButton.setOnClickListener { startSelecting() }
        root.findViewById<View>(R.id.btnRecordJobStop).setOnClickListener { confirmStopRestore() }
        root.findViewById<View>(R.id.btnSelectCancel).setOnClickListener { stopSelecting() }
        root.findViewById<View>(R.id.btnSelectPage).setOnClickListener {
            rows.filter(::selectable).forEach { row -> row.cloud?.let { picked[it.id] = it } }
            renderSelection()
        }
        selectGo.setOnClickListener { confirmPicked() }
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
        filters.forEachIndexed { index, (status, button) ->
            button.setOnClickListener {
                if (mode == SyncLogMode.CLOUD) {
                    if (view == views[index].first) return@setOnClickListener
                    view = views[index].first
                } else {
                    if (currentFilter == status) return@setOnClickListener
                    currentFilter = status
                }
                load(0)
            }
        }
        restoreButton.setOnClickListener { confirmRestoreAll() }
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
        clearQuery()
        stopSelecting()
        currentFilter = alert.status.takeUnless { it == "pending" }
        mode = if (alert.status == "pending") SyncLogMode.PENDING else SyncLogMode.LOG
        load(0, alert)
    }

    /** 只清条件，不读取。改搜索框会安排一次读取，这里一并取消。 */
    private fun clearQuery() {
        search.setText("")
        search.removeCallbacks(searchTask)
        query = LogQuery()
    }

    private fun applyQuery(next: LogQuery) {
        if (search.text.toString() != next.text) search.setText(next.text)
        search.removeCallbacks(searchTask)
        query = next
        load(0)
    }

    private fun hideKeyboard() {
        search.clearFocus()
        activity.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0)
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
        if (modeChanged) {
            stopSelecting()
            hideKeyboard()
        }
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
        val cloud = mode == SyncLogMode.CLOUD
        scopeTitle.setText(if (cloud) R.string.cloud_page_title else scopeLabel(scope))
        renderRealtimeQueue(SyncService.snapshot)
        val viewingLegacy = scope == LogMediaScope.LEGACY
        switchScopeButton.setText(if (viewingLegacy) R.string.records_scope_back else R.string.records_scope_legacy)
        // 取回列表不分历史和实时，切换范围没有意义。
        switchScopeButton.isVisible = !cloud
        legacyHint.isVisible = viewingLegacy && !cloud
        logButton.isSelected = mode == SyncLogMode.LOG
        cloudButton.isSelected = cloud
        failureButton.isSelected = mode == SyncLogMode.FAILURES
        pendingButton.isSelected = mode == SyncLogMode.PENDING
        val listing = mode == SyncLogMode.LOG || cloud
        searchRow.isVisible = listing && !selecting
        exportButton.isVisible = !cloud
        exportButton.isEnabled = exportCount() > 0
        selectButton.isVisible = cloud
        clearQuery.isVisible = listing && query.active
        filterGroup.isVisible = listing
        filters.forEachIndexed { index, (status, button) ->
            button.setText(if (cloud) views[index].second else statusLabels[index])
            button.isSelected = if (cloud) view == views[index].first else currentFilter == status
        }
        retryAll.isVisible = mode == SyncLogMode.FAILURES && canRetryAll
        retryAll.isEnabled = canRetryAll && !retrying
        retryReads.isVisible = mode == SyncLogMode.FAILURES && canRetryAll && scope == LogMediaScope.HISTORY
        retryReads.isEnabled = !retrying
        uncertain.isVisible = scope == LogMediaScope.HISTORY && mode == SyncLogMode.LOG
        renderRestore()
    }

    private fun renderRestore() {
        val job = CloudRestoreJob.state
        jobBar.isVisible = job.running
        if (job.running) {
            val text = describe(activity, job)
            if (jobText.text.toString() != text) jobText.text = text
            jobProgress.isVisible = !job.scanning
            jobProgress.progress = job.percent ?: 0
        }
        restoreButton.isVisible = mode == SyncLogMode.CLOUD && !job.running && !selecting && waiting.files > 0
        restoreButton.text = activity.getString(if (query.active || view != CloudView.ALL) R.string.cloud_restore_matching
            else R.string.cloud_restore_all, waiting.files, size(waiting.bytes))
        // 查找旧消息只能走增强通道，简洁版不显示。
        scanButton.isVisible = EditionFeatures.ADVANCED_NETWORK && !job.running && !selecting &&
            (mode == SyncLogMode.CLOUD || mode == SyncLogMode.LOG && scope == LogMediaScope.LEGACY)
    }

    private fun onRestoreChanged() {
        if (closed) return
        val job = CloudRestoreJob.state
        val finished = restoring && !job.running
        if (!restoring && job.running) refreshedDone = 0
        restoring = job.running
        renderRestore()
        if (!loaded) return
        if (!finished) {
            // 批量取回时隔一会儿更新一次状态，不打断翻看和勾选。
            val now = SystemClock.elapsedRealtime()
            if (job.done != refreshedDone && now >= refreshAfter && list.isShown && !selecting) {
                refreshedDone = job.done
                refreshAfter = now + 2_000
                load(offset, soft = true)
            }
            return
        }
        // 两个日志页共用一个任务，只有正在显示的那页提示结果。
        if (list.isShown) job.message?.takeIf { it.isNotBlank() }?.let { message ->
            // 正在看别的详情或勾选文件时，不用结果窗口打断。
            if (selecting || prompt?.isShowing == true) {
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                return@let
            }
            val builder = AlertDialog.Builder(activity).setMessage(message).setPositiveButton(R.string.close_dialog, null)
            if (job.savedUri != null) builder.setNeutralButton(R.string.cloud_open_file) { _, _ -> openSaved(job.savedUri) }
            else if (job.done > 0 && !job.scanning) builder.setNeutralButton(R.string.cloud_show_restored) { _, _ ->
                clearQuery()
                view = CloudView.RESTORED
                loaded = false
                showMode(SyncLogMode.CLOUD)
            }
            showPrompt(builder)
        }
        load(offset, soft = true)
    }

    /** 开始下载前说明大小、剩余空间、网络和取不回来的文件。 */
    private fun restoreNotes(files: CloudTotals): String = listOfNotNull(
        activity.getString(R.string.cloud_restore_space, size(files.bytes), size(activity.cacheDir.usableSpace)),
        activity.getString(R.string.cloud_restore_metered).takeIf { RecordFiles.metered(activity) },
        activity.getString(R.string.cloud_restore_large_note, files.large).takeIf { files.large > 0 && !EnhancedArchive.current.ready(activity) }
    ).joinToString("\n")

    private fun size(bytes: Long): String = Formatter.formatShortFileSize(activity, bytes)

    private fun size(file: CloudFile): Long = file.target.size.takeIf { it > 0 } ?: file.bytes

    /** 取回一个文件。能直接下载就立即开始，只在需要用户决定时才询问。 */
    private fun requestRestore(file: CloudFile) {
        if (needsSetup(file)) return offerLarge(file)
        if (!canSaveFiles()) return
        if (size(file) <= SplitArchive.DOWNLOAD_LIMIT_BYTES || !RecordFiles.metered(activity)) return startOne(file)
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_restore_one)
            .setMessage(restoreNotes(CloudTotals(1, size(file))))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.cloud_restore_start) { _, _ -> startOne(file) })
    }

    private fun startOne(file: CloudFile) {
        val queued = CloudRestoreJob.state.running
        val accepted = CloudRestoreJob.restoreOne(activity, file.id)
        // 正常开始时底部已有进度，不再弹提示挡住它。
        if (!accepted) started(false)
        else if (queued) Toast.makeText(activity, R.string.cloud_restore_queued, Toast.LENGTH_SHORT).show()
    }

    /** 机器人下载不了的大文件，给出两条能走通的路。 */
    private fun offerLarge(file: CloudFile) {
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_large_title).setMessage(R.string.cloud_large_message)
            .setNegativeButton(R.string.close_dialog, null)
            .apply {
                if (EditionFeatures.ADVANCED_NETWORK) setNeutralButton(R.string.cloud_restore_setup) { _, _ -> openEnhancedChannel() }
            }
            .setPositiveButton(R.string.cloud_open_telegram) { _, _ -> openInTelegram(file) })
    }

    private fun openInTelegram(file: CloudFile) = inBackground({ store.telegramMessage(file) }) { message ->
        if (message == null) Toast.makeText(activity, R.string.cloud_open_telegram_none, Toast.LENGTH_LONG).show()
        else RecordFiles.openMessage(activity, message)
    }

    private fun openSaved(saved: String) = inBackground({ RecordFiles.existing(activity, saved) }) { uri ->
        if (uri == null) Toast.makeText(activity, R.string.cloud_open_gone, Toast.LENGTH_LONG).show()
        else RecordFiles.open(activity, uri)
    }

    /** 读取失败按没有结果处理。 */
    private fun <T> inBackground(read: () -> T?, show: (T?) -> Unit) {
        if (closed) return
        dbExecutor.execute {
            val value = try { read() } catch (_: SQLException) { null }
            activity.runOnUiThread { if (!closed) show(value) }
        }
    }

    private fun exportCount(): Int = when (currentFilter) {
        null -> counts.total
        "ok" -> counts.ok
        "fail" -> counts.failed
        else -> counts.skipped
    }

    private fun confirmExport() {
        hideKeyboard()
        if (!canSaveFiles()) return
        val selectedScope = scope
        val filter = currentFilter
        val selectedQuery = query
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.log_export)
            .setMessage(activity.getString(R.string.log_export_confirm, exportCount()))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.log_export_start) { _, _ ->
                inBackground({
                    try { RecordFiles.exportLog(activity, store, selectedScope, filter, selectedQuery) }
                    catch (_: IOException) { null } catch (_: RuntimeException) { null }
                }) { saved ->
                    val builder = AlertDialog.Builder(activity).setPositiveButton(R.string.close_dialog, null)
                    if (saved == null) builder.setMessage(R.string.log_export_failed) else builder
                        .setMessage(activity.getString(R.string.log_export_done, saved.second))
                        .setNeutralButton(R.string.cloud_share_file) { _, _ -> shareSaved(saved.first) }
                    showPrompt(builder)
                }
            })
    }

    private fun shareSaved(uri: Uri) = inBackground({ RecordFiles.existing(activity, uri.toString()) }) {
        if (it == null) Toast.makeText(activity, R.string.cloud_open_gone, Toast.LENGTH_LONG).show()
        else RecordFiles.share(activity, it)
    }

    private fun startSelecting() {
        if (selecting) return
        hideKeyboard()
        selecting = true
        activity.onBackPressedDispatcher.addCallback(leaveSelection)
        renderSelection()
    }

    private fun stopSelecting() {
        if (!selecting) return
        selecting = false
        picked.clear()
        leaveSelection.remove()
        renderSelection()
    }

    private fun toggle(row: SyncLogRow) {
        val file = row.cloud?.takeIf { selectable(row) } ?: return
        if (picked.remove(file.id) == null) picked[file.id] = file
        renderSelection()
    }

    private fun renderSelection() {
        selectBar.isVisible = selecting
        searchRow.isVisible = !selecting && (mode == SyncLogMode.LOG || mode == SyncLogMode.CLOUD)
        selectText.text = if (picked.isEmpty()) activity.getString(R.string.cloud_select_hint)
            else activity.getString(R.string.cloud_selected, picked.size, size(picked.values.sumOf(::size)))
        selectGo.isEnabled = picked.isNotEmpty()
        renderRestore()
        rowsAdapter?.notifyDataSetChanged()
    }

    private fun confirmPicked() {
        if (!canSaveFiles()) return
        val files = picked.values.toList()
        val totals = CloudTotals(files.size, files.sumOf(::size), files.count { !it.direct })
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_restore_start)
            .setMessage(activity.getString(R.string.cloud_picked_confirm, files.size) + "\n\n" + restoreNotes(totals))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.cloud_restore_start) { _, _ ->
                val accepted = CloudRestoreJob.restorePicked(activity, files.map { it.id })
                if (accepted) stopSelecting()
                started(accepted)
            })
    }

    override fun selectable(row: SyncLogRow): Boolean = row.status == "ok" && row.cloud?.complete == true
    override fun selected(row: SyncLogRow): Boolean = row.cloud?.id in picked

    private fun confirmRestoreAll() {
        if (!canSaveFiles()) return
        val range = query
        val selectedView = view
        showPrompt(AlertDialog.Builder(activity).setTitle(R.string.cloud_restore_start)
            .setMessage(activity.getString(R.string.cloud_restore_all_confirm, waiting.files) + "\n\n" + restoreNotes(waiting))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(R.string.cloud_restore_start) { _, _ -> started(CloudRestoreJob.restoreAll(activity, range, selectedView)) })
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

    private fun openEnhancedChannel() = EditionFeatures.openEnhanced(activity)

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

    /** [soft] 时保留现有内容直到新结果读出，用于搜索和后台更新，避免闪烁。 */
    private fun load(requestedOffset: Int, alert: TransferAlert? = null, soft: Boolean = false) {
        if (closed) return
        loaded = true
        val samePage = soft && offset == requestedOffset && query == shownQuery
        offset = requestedOffset
        shownQuery = query
        val requestedMode = mode
        val requestedScope = scope
        val requestedFilter = currentFilter
        val requestedQuery = query
        val requestedView = view
        val request = ++generation
        canRetryAll = false
        updateControls()
        if (!soft) renderSummary(activity.getString(when (requestedMode) {
            SyncLogMode.CLOUD -> R.string.cloud_loading
            SyncLogMode.FAILURES -> R.string.failure_records_loading
            SyncLogMode.PENDING -> R.string.records_pending_loading
            SyncLogMode.LOG -> R.string.sync_log_loading
        }))
        if (!soft) showRows(emptyList())
        previous.isEnabled = false
        next.isEnabled = false
        refreshButton.isEnabled = false
        if (!soft) pager.isVisible = false
        dbExecutor.execute {
            val result = try {
                store.page(requestedScope, requestedMode, requestedFilter, requestedOffset, alert, requestedQuery, requestedView)
            } catch (_: SQLException) {
                null
            }
            activity.runOnUiThread {
                if (closed || request != generation) return@runOnUiThread
                refreshButton.isEnabled = true
                if (result == null) {
                    showRows(emptyList())
                    renderSummary(activity.getString(when (requestedMode) {
                        SyncLogMode.CLOUD -> R.string.cloud_error
                        SyncLogMode.FAILURES -> R.string.failure_records_error
                        SyncLogMode.PENDING -> R.string.records_pending_error
                        SyncLogMode.LOG -> R.string.sync_log_error
                    }), R.drawable.ic_record_refresh)
                } else {
                    render(result, keepPosition = samePage)
                }
            }
        }
    }

    private fun showRows(next: List<SyncLogRow>): List<Any> {
        rows = next
        val grouped = mode == SyncLogMode.LOG || mode == SyncLogMode.CLOUD
        val items = if (grouped) RecordRowsAdapter.byDay(activity, next) else next
        rowsAdapter = RecordRowsAdapter(activity, items, this, thumbnails).also { list.adapter = it }
        return items
    }

    private fun render(page: SyncLogPage, keepPosition: Boolean) {
        offset = page.offset
        canRetryAll = (page.failures?.failed ?: 0) > 0
        counts = page.counts ?: LogCounts()
        waiting = page.waiting ?: CloudTotals()
        updateControls()
        // 只有一页时不写第几条，给列表多留一行。
        val paged = page.offset > 0 || page.hasNext
        val range = "\n" + activity.getString(R.string.sync_log_page, page.offset + 1, page.offset + page.rows.size)
        val message = when {
            mode == SyncLogMode.PENDING && page.rows.isEmpty() -> activity.getString(R.string.records_pending_empty)
            mode == SyncLogMode.PENDING -> activity.getString(R.string.records_pending_page,
                page.offset + 1, page.offset + page.rows.size)
            page.failures != null && page.failures.failed + page.failures.queued == 0 ->
                activity.getString(R.string.failure_records_empty)
            page.failures != null ->
                activity.getString(R.string.records_failed_summary, page.failures.failed, page.failures.queued)
            mode == SyncLogMode.CLOUD && page.rows.isEmpty() -> activity.getString(
                if (query.active || view != CloudView.ALL) R.string.cloud_empty_filter else R.string.cloud_empty)
            mode == SyncLogMode.CLOUD -> activity.getString(R.string.cloud_summary, page.cloud?.files ?: 0, size(page.cloud?.bytes ?: 0)) +
                range.takeIf { paged }.orEmpty()
            page.rows.isEmpty() && query.active -> activity.getString(R.string.cloud_empty_filter)
            page.rows.isEmpty() && currentFilter == null && page.offset == 0 -> activity.getString(R.string.sync_log_none_yet)
            page.rows.isEmpty() -> activity.getString(R.string.sync_log_empty)
            else -> activity.getString(R.string.log_counts, counts.total, counts.ok, counts.failed, counts.skipped) +
                range.takeIf { paged }.orEmpty()
        }
        val filtered = activity.getString(R.string.log_filter_active, query.describe(activity)).takeIf { clearQuery.isVisible }
        val connection = SyncService.snapshot.connectionWait?.takeIf { !queueStatus.isVisible && runningTaskHandles(scope) }
        renderSummary(listOfNotNull(connection, filtered, message).joinToString("\n\n"),
            if (page.rows.isEmpty() && connection == null) R.drawable.ic_records else 0)
        val position = list.onSaveInstanceState()
        val items = showRows(page.rows)
        val selected = page.focus?.let(page.rows::getOrNull)?.let(items::indexOf)
        if (keepPosition && selected == null) list.onRestoreInstanceState(position)
        else list.setSelection(selected?.let { list.headerViewsCount + it } ?: 0)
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

    override fun text(row: SyncLogRow): RecordRowText {
        val color = when {
            row.cloud?.let { it.complete && it.restoredAt == null && needsSetup(it) } == true -> R.color.app_warning
            row.status == "ok" -> R.color.app_success
            row.status == "fail" -> R.color.app_danger
            row.status == "skip" || row.status == "pending" -> R.color.app_warning
            row.status == "retry" -> R.color.app_ink
            else -> R.color.app_muted
        }
        val reason = reason(row).takeIf { row.status != "ok" && (row.detail.isNotBlank() || row.status == "fail") }
        return RecordRowText(name(row), rowMeta(row), color, reason, activity.getString(
            if (row.pending == null || row.automatic) R.string.record_view_details else R.string.records_pending_view))
    }

    /** 列表里的一行说明。有日期小标题时只写钟点，成功的文件补上大小和卷数。 */
    private fun rowMeta(row: SyncLogRow): String {
        val grouped = mode == SyncLogMode.LOG || mode == SyncLogMode.CLOUD
        return buildList {
            if (mode != SyncLogMode.CLOUD) add(statusLabel(row))
            val file = row.cloud
            if (file != null) cloudLabel(file)?.let(::add)
            else if (mode == SyncLogMode.CLOUD) add(statusLabel(row))
            if (row.time > 0) add((if (grouped) timeFormat else dateFormat).format(Date(row.time)))
            else if (!grouped) add(activity.getString(R.string.trace_unknown))
            if (file != null) {
                add(size(size(file)))
                if (file.target.parts > 1 && file.target.form == CloudForm.VOLUMES) add(activity.getString(R.string.cloud_state_parts, file.target.parts))
            }
        }.joinToString(" · ")
    }

    override fun action(row: SyncLogRow): RecordAction? = when {
        row.retryAvailable -> RecordAction.RETRY
        !selectable(row) -> null
        row.cloud?.restoredAt != null -> RecordAction.OPEN
        else -> RecordAction.DOWNLOAD
    }

    override fun run(action: RecordAction, row: SyncLogRow) {
        when (action) {
            RecordAction.RETRY -> confirmRetry(row)
            RecordAction.DOWNLOAD -> row.cloud?.let(::requestRestore)
            RecordAction.OPEN -> row.cloud?.restoredUri?.let(::openSaved)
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
        } else if (row.status == "ok" && row.mediaId.startsWith("img_") && mode == SyncLogMode.LOG && scope != LogMediaScope.LEGACY) {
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
        detail.findViewById<View>(R.id.btnDetailCopy).setOnClickListener {
            val text = listOf(R.id.recordDetailStatus, R.id.recordDetailReason, R.id.recordDetailMediaInfo)
                .map { detail.findViewById<TextView>(it) }.filter { it.isVisible }.joinToString("\n\n", prefix = name(row) + "\n") { it.text }
            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
            Toast.makeText(activity, R.string.log_copied, Toast.LENGTH_SHORT).show()
        }
        val saved = row.cloud?.restoredUri
        task = mediaExecutor.submit {
            // 取回过的文件和 Telegram 里的原消息与相册无关，先显示这两个入口。
            val message = try { row.cloud?.let(store::telegramMessage) } catch (_: SQLException) { null }
            val file = saved?.let { RecordFiles.existing(activity, it) }
            activity.runOnUiThread {
                if (closed || prompt !== dialog || !dialog.isShowing) return@runOnUiThread
                if (file != null) offerFile(detail, file)
                if (message != null) detail.findViewById<View>(R.id.btnDetailTelegram).apply {
                    isVisible = true
                    setOnClickListener { RecordFiles.openMessage(activity, message) }
                }
            }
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
                mediaInspector.inspect(row.mediaId, row.fileName?.takeIf { it.isNotBlank() }, row.loggedAt, signal)
            } catch (_: OperationCanceledException) {
                return@submit
            }
            activity.runOnUiThread {
                if (!closed && prompt === dialog && dialog.isShowing) {
                    renderMedia(detail, result)
                    if (file == null) result.media?.let { offerFile(detail, it.uri) }
                }
            }
        }
    }

    /** 手机里有这个文件时，详情里可以直接打开或分享。 */
    private fun offerFile(detail: View, uri: Uri) {
        for ((id, run) in listOf<Pair<Int, (Uri) -> Unit>>(R.id.btnDetailOpen to { RecordFiles.open(activity, it) },
            R.id.btnDetailShare to { RecordFiles.share(activity, it) })) detail.findViewById<View>(id).apply {
            isVisible = true
            setOnClickListener { run(uri) }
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
            if (EditionFeatures.ADVANCED_NETWORK) {
                builder.setNeutralButton(R.string.cloud_restore_setup) { _, _ -> openEnhancedChannel() }
            }
            return
        }
        builder.setNeutralButton(if (file.restoredAt == null) R.string.cloud_restore_one else R.string.cloud_restore_again) { _, _ ->
            requestRestore(file)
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

    private fun statusLabel(row: SyncLogRow): String = activity.getString(when {
        row.status == "pending" -> if (row.automatic) R.string.records_auto_retry else R.string.records_pending_status
        else -> logStatusLabel(row.status)
    })

    private fun cloudLabel(file: CloudFile): String? = when {
        file.restoredAt != null -> R.string.cloud_state_restored
        !file.complete -> R.string.cloud_state_incomplete
        needsSetup(file) -> R.string.cloud_state_enhanced
        else -> R.string.cloud_state_ready
    }.let(activity::getString)

    /** 详情页顶部的完整说明。 */
    private fun metadata(row: SyncLogRow): String {
        val time = if (row.time > 0) dateFormat.format(Date(row.time)) else activity.getString(R.string.trace_unknown)
        return activity.getString(R.string.records_item_meta,
            listOfNotNull(statusLabel(row), row.cloud?.let(::cloudLabel)).joinToString(" · "), time)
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
        filterDialog.close()
        search.removeCallbacks(searchTask)
        thumbnails.close()
        if (selecting) leaveSelection.remove()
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
