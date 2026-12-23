package com.local.tgphotosync

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.SQLException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

/** 取回任务的界面状态。进程内共享，任务结束后保留最后一次结果。 */
internal data class CloudJobState(
    val running: Boolean = false, val scanning: Boolean = false, val total: Int = 0, val done: Int = 0,
    val failed: Int = 0, val skipped: Int = 0, val name: String? = null, val percent: Int? = null,
    val checkedMessages: Long = 0, val found: Int = 0,
    /** 任务结束后的说明，运行中为空。 */
    val message: String? = null
)

internal object CloudRestoreJob {
    @Volatile var state = CloudJobState()
        private set
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun observe(listener: () -> Unit) { listeners.add(listener) }
    fun stopObserving(listener: () -> Unit) { listeners.remove(listener) }

    internal fun publish(next: CloudJobState) {
        state = next
        main.post { listeners.forEach { it() } }
    }

    /** 只取回指定的一个文件。用户已明确选择，手机里仍有原件时也照样取回。 */
    fun restoreOne(context: Context, id: Long): Boolean = start(context, CloudRestoreService.ACTION_ONE) { putExtra("id", id) }

    /** 取回全部尚未取回的文件，原件还在手机里的跳过。 */
    fun restoreAll(context: Context): Boolean = start(context, CloudRestoreService.ACTION_ALL) {}

    /** 从已设置的接收方读取以前发送的内容，补录取回凭证。 */
    fun scan(context: Context): Boolean = start(context, CloudRestoreService.ACTION_SCAN) {}

    fun cancel(context: Context) {
        if (!state.running) return
        context.startService(Intent(context, CloudRestoreService::class.java).setAction(CloudRestoreService.ACTION_CANCEL))
    }

    private fun start(context: Context, action: String, extras: Intent.() -> Unit): Boolean {
        if (state.running) return false
        val intent = Intent(context, CloudRestoreService::class.java).setAction(action).apply(extras)
        return try { context.startForegroundService(intent) != null } catch (_: IllegalStateException) { false }
    }
}

/** 取回在独立的前台服务里运行，切到其他应用或锁屏后继续，不改动同步服务。 */
class CloudRestoreService : Service() {
    internal companion object {
        const val ACTION_ONE = "restore_one"
        const val ACTION_ALL = "restore_all"
        const val ACTION_SCAN = "scan_history"
        const val ACTION_CANCEL = "cancel_restore"
        private const val NOTIFICATION = 1003
        private const val WAKE_MS = 30L * 60_000
    }

    private var worker: Thread? = null
    @Volatile private var cancelled = false
    @Volatile private var restorer: CloudRestorer? = null
    private var nextNotice = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelWork()
            if (worker == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        SyncContinuity.ensureSyncNotificationChannel(this)
        startForeground(NOTIFICATION, notification())
        if (worker != null) return START_NOT_STICKY
        val action = intent?.action
        val id = intent?.getLongExtra("id", 0L) ?: 0L
        cancelled = false
        CloudRestoreJob.publish(CloudJobState(running = true, scanning = action == ACTION_SCAN))
        worker = Thread({
            val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:restore")
                .apply { setReferenceCounted(false) }
            val message = try {
                lock.acquire(WAKE_MS)
                SyncDbHelper(applicationContext).use { db ->
                    if (action == ACTION_SCAN) scan(db) { lock.acquire(WAKE_MS) } else restore(db, action, id) { lock.acquire(WAKE_MS) }
                }
            } catch (_: InterruptedException) {
                getString(R.string.cloud_job_cancelled)
            } catch (failure: CloudFailure) {
                failure.describe(this)
            } catch (_: SQLException) {
                getString(R.string.cloud_error_database)
            } catch (failure: IOException) {
                RuntimeText.display((failure as? TdlibFailure)?.message ?: getString(R.string.cloud_error_interrupted))
            } finally {
                if (lock.isHeld) lock.release()
            }
            Handler(Looper.getMainLooper()).post { finish(message) }
        }, "TgPhotoLy-restore").apply { start() }
        return START_NOT_STICKY
    }

    private fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun cancelWork() {
        cancelled = true
        restorer?.cancel()
        worker?.interrupt()
    }

    private fun finish(message: String) {
        worker = null
        CloudRestoreJob.publish(CloudRestoreJob.state.copy(running = false, percent = null, name = null, message = message))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun update(force: Boolean = false, change: (CloudJobState) -> CloudJobState) {
        val before = CloudRestoreJob.state
        val next = change(before)
        if (next == before) return
        CloudRestoreJob.publish(next)
        val now = SystemClock.elapsedRealtime()
        if (!force && now < nextNotice) return
        nextNotice = now + 1_000
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION, notification())
    }

    private fun restore(db: SyncDbHelper, action: String?, id: Long, keepAwake: () -> Unit): String {
        val files = if (action == ACTION_ONE) listOfNotNull(db.cloudFile(id)) else db.restorableCloudFiles()
        if (files.isEmpty()) return getString(R.string.cloud_job_nothing)
        update(force = true) { it.copy(total = files.size) }
        var renewAt = 0L
        val engine = CloudRestorer(applicationContext, ::checkActive, { done, total ->
            // 大文件下载时间可能超过一次防休眠的时长，下载期间每隔几分钟续一次。
            val now = SystemClock.elapsedRealtime()
            if (now >= renewAt) {
                keepAwake()
                renewAt = now + WAKE_MS / 6
            }
            val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else null
            update { it.copy(percent = percent) }
        })
        restorer = engine
        val originals = LocalOriginals(this)
        var problem: String? = null
        for (file in files) {
            checkActive()
            keepAwake()
            update(force = true) { it.copy(name = galleryLogName(file.target.name), percent = null) }
            // 批量取回只补手机里缺少的文件。
            if (action != ACTION_ONE && originals.present(file.target)) {
                update { it.copy(skipped = it.skipped + 1) }
                continue
            }
            try {
                engine.restore(db, file)
                update { it.copy(done = it.done + 1) }
            } catch (failure: CloudFailure) {
                problem = failure.describe(this)
                update { it.copy(failed = it.failed + 1) }
                // 空间、权限和网络问题会影响后面所有文件，继续只会重复失败。
                if (failure.text in setOf(R.string.cloud_error_space, R.string.cloud_error_storage, R.string.cloud_error_permission,
                        R.string.cloud_error_network)) break
            }
        }
        val result = CloudRestoreJob.state
        val summary = if (action == ACTION_ONE && problem == null) getString(R.string.cloud_job_one_done)
            else if (action == ACTION_ONE) return checkNotNull(problem)
            else getString(R.string.cloud_job_done, result.done, result.skipped, result.failed)
        return listOfNotNull(summary, problem).joinToString("\n")
    }

    private fun scan(db: SyncDbHelper, keepAwake: () -> Unit): String {
        val archive = EnhancedArchive.current
        if (!archive.ready(this)) throw CloudFailure(R.string.cloud_scan_needs_channel)
        val targets = cloudScanTargets(this)
        if (targets.isEmpty()) throw CloudFailure(R.string.cloud_scan_no_target)
        update(force = true) { it.copy(total = targets.size) }
        var found = 0
        for ((chat, token) in targets) {
            checkActive()
            val before = found
            CloudHistoryScan(this, archive, ::checkActive) { checked, count ->
                keepAwake()
                found = before + count
                update { it.copy(checkedMessages = checked, found = found) }
            }.run(db, chat, token)
            update(force = true) { it.copy(done = it.done + 1) }
        }
        return getString(R.string.cloud_scan_done, found)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 7, Intent(this, CloudRestoreService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val state = CloudRestoreJob.state
        fun base() = NotificationCompat.Builder(this, SyncService.CHANNEL).setSilent(true).setOngoing(true).setOnlyAlertOnce(true)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentIntent(open)
            .setContentTitle(getString(if (state.scanning) R.string.cloud_scan_title else R.string.cloud_job_title))
            .addAction(0, getString(R.string.cancel_action), cancel)
        // 锁屏上不显示文件名。
        return base().setContentText(describe(this, state)).setPublicVersion(base().build())
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .apply { state.percent?.let { setProgress(100, it, false) } }.build()
    }

    override fun onDestroy() {
        cancelWork()
        if (CloudRestoreJob.state.running) CloudRestoreJob.publish(CloudRestoreJob.state.copy(running = false,
            message = getString(R.string.cloud_job_cancelled)))
        super.onDestroy()
    }
}

/** 运行中的一行进度说明，通知和日志页共用。 */
internal fun describe(context: Context, state: CloudJobState): String = when {
    !state.running -> state.message.orEmpty()
    state.scanning -> context.getString(R.string.cloud_scan_progress, state.checkedMessages, state.found)
    state.name == null -> context.getString(R.string.cloud_job_preparing)
    else -> context.getString(R.string.cloud_job_progress, (state.done + state.failed + state.skipped + 1).coerceAtMost(state.total),
        state.total, state.name, state.percent ?: 0)
}

/** 当前保存的数字接收方和各自的机器人。公开用户名须先在转发方向里核实为数字 ID。 */
internal fun cloudScanTargets(context: Context): List<Pair<Long, String>> {
    val found = LinkedHashSet<Pair<Long, String>>()
    fun add(target: String?, token: String) {
        val chat = target?.toLongOrNull()?.takeIf { it != 0L } ?: return
        if (token.isNotEmpty() && ForwardingRoutes.credentialRejection(context, token) == null) found.add(chat to token)
    }
    val main = ForwardingRoutes.botToken(context)
    val second = ForwardingRoutes.secondBotToken(context)
    add(RealtimeSyncSettings.load(context, LiveRouteSlot.FIRST).target, main)
    add(RealtimeSyncSettings.load(context, LiveRouteSlot.SECOND).target, second)
    ForwardingRoutes.load(context)?.let { saved ->
        val history = ForwardingRoutes.historyBotToken(context)
        (saved.years.values + listOfNotNull(saved.unified)).forEach { add(it.chatId.toString(), history) }
    }
    val recording = context.getSharedPreferences("recording_history_route", Context.MODE_PRIVATE)
    recording.getString("token", null)?.takeIf(BotTokenVault::isSealed)?.let(BotTokenVault::open)
        ?.let { add(recording.getString("target", null), it) }
    return found.toList()
}
