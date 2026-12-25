package com.local.tgphotosync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteConstraintException
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class SyncSnapshot(
    val status: String = "未运行", val detail: String = "等待启动",
    val uploaded: Int = 0, val skipped: Int = 0, val failed: Int = 0, val total: Int = 0,
    val running: Boolean = false, val scanned: Boolean = false,
    val imageCount: Int = 0, val videoCount: Int = 0,
    val volumeSummary: String = "", val scanComplete: Boolean = false, val filtered: Int = 0,
    val mode: SyncMode? = null,
    val realtimeStartedAtElapsedMs: Long? = null,
    // 与文件的修改时间比较须用墙钟。仅在第一方向真正开启时更新。
    val recordingStartedAtMs: Long? = null,
    val realtimeUploadedImages: Int = 0,
    val realtimeUploadedVideos: Int = 0,
    val realtimeScanSummary: String = "",
    val backfillCount: Int = 0,
    val historyWaitingLiveCount: Int = 0,
    val pendingReviewTargets: Int = 0,
    val waitingForReceiptReview: Boolean = false,
    val rejectedTargets: Int = 0,
    val recheckTargets: Int = 0,
    val checkingTargets: Boolean = false,
    val connectionWait: String? = null,
    val queueHead: MediaQueueTrace? = null,
    val targetHeads: Map<String, MediaQueueTrace> = emptyMap()
) {
    val displayStatus: String get() = when {
        connectionWait == null -> status
        waitsForWifi -> "等待 Wi-Fi"
        else -> "等待网络"
    }
    val waitsForWifi: Boolean get() = connectionWait?.startsWith("[${TelegramNetworkIssue.WIFI.code}]") == true
    val displayDetail: String get() = connectionWait ?: detail
    val queueHeadReason: String? get() = queueHead?.description(connectionWait, SystemClock.elapsedRealtime())
    fun targetQueueDetails(context: Context): String? {
        if (targetHeads.size < 2) return null
        val now = SystemClock.elapsedRealtime()
        return targetHeads.entries.joinToString("\n") { (target, head) ->
            "${context.savedForwardingTargetLabel(target)} · ${head.description(connectionWait, now)}"
        }
    }
}

class SyncService : BackupForegroundService() {
    /** Android 12 及以下：服务里的文字跟随应用内选择的语言。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.localized(newBase))
    }

    companion object {
        internal const val CHANNEL = "tg_photo_sync_channel"
        internal const val ACTION_RESUME_AFTER_BOOT = "com.local.tgphotosync.RESUME_AFTER_BOOT"
        internal const val ACTION_START_REALTIME = "com.local.tgphotosync.START_REALTIME"
        private const val ACTION_PAUSE = "com.local.tgphotosync.PAUSE"
        private const val ACTION_END_HISTORY_PRIORITY = "com.local.tgphotosync.END_HISTORY_PRIORITY"
        private const val NOTIFICATION = 1001
        private const val MAX_BROKEN_GROUPS = 6
        private const val FAILURE_NOTIFICATION = 1002
        /** 等待 Wi-Fi 期间的兜底检查间隔，平时靠系统的网络变化通知。 */
        private const val WIFI_RECHECK_MS = 5 * 60_000L
        const val EXTRA_SHOW_LOG = "com.local.tgphotosync.SHOW_LOG"
        const val EXTRA_LOG_SCOPE = "com.local.tgphotosync.LOG_SCOPE"
        const val EXTRA_LOG_PENDING = "com.local.tgphotosync.LOG_PENDING"
        const val EXTRA_REJECTED_TARGET = "com.local.tgphotosync.REJECTED_TARGET"
        const val EXTRA_REJECTED_TOKEN = "com.local.tgphotosync.REJECTED_TOKEN"
        /** 每次防休眠的时长，发送期间持续续期。离线测试可缩短。 */
        @Volatile internal var wakeWindowMs = 15 * 60_000L
        private val queue = Executors.newSingleThreadExecutor()
        private val activeSessions = AtomicInteger()
        private val startLock = Any()
        @Volatile internal var snapshot = SyncSnapshot()
            private set
        @Volatile private var activeService: SyncService? = null

        internal fun pause(context: Context) = synchronized(startLock) {
            val saved = SyncContinuity.recordPaused(context)
            val reason = if (saved) R.string.background_paused else R.string.background_pause_write_failed
            activeService?.let { service ->
                service.finishing = true
                service.stopReason = context.getString(reason)
                service.userPaused = true
            }
            if (!saved) {
                Toast.makeText(context, R.string.background_pause_write_failed, Toast.LENGTH_LONG).show()
            }
            context.stopService(Intent(context, SyncService::class.java))
        }

        internal fun pauseHistory(context: Context) = pauseMode(context, SyncMode.HISTORY_ONLY)

        /** 历史与实时同时运行、实时照片正在等待历史时为真。 */
        internal val realtimeWaitingForHistory: Boolean
            get() = snapshot.running && activeService?.sessionMode == SyncMode.COMBINED

        /** 运行中结束本次历史优先：保留已发送记录、待核对回执和失败记录，随即转入实时同步。 */
        internal fun endHistoryPriority(context: Context) {
            if (activeService == null) return
            context.startService(Intent(context, SyncService::class.java).setAction(ACTION_END_HISTORY_PRIORITY))
        }

        internal fun pauseRealtime(context: Context) {
            // 第二转发方向独立开启时，主页暂停只停窗口 1：服务继续为窗口 2 转发，通知栏照常显示。
            if (activeService != null && RealtimeSyncSettings.secondActive(context)) {
                requestRescan()
                return
            }
            pauseMode(context, SyncMode.REALTIME_ONLY)
        }

        /** 是否有正在运行的实时会话（仅实时或历史+实时）。 */
        internal val realtimeSessionActive: Boolean
            get() = activeService?.let { !it.finishing && it.sessionMode != null && it.sessionMode != SyncMode.HISTORY_ONLY } == true

        /** 运行中的实时会话里，用户改了方向开关或转发设置：刷新开机续传的授权指纹。 */
        internal fun onLiveRoutesEdited(context: Context) {
            if (realtimeSessionActive) SyncContinuity.refreshLiveAuthorization(context)
        }

        private fun pauseMode(context: Context, mode: SyncMode) {
            val service = activeService ?: return
            synchronized(startLock) {
                when (service.sessionMode) {
                    mode -> {
                        if (mode == SyncMode.HISTORY_ONLY && !SyncContinuity.recordHistoryCompleted(context)) {
                            service.change { it.copy(detail = context.getString(R.string.end_history_priority_failed)) }
                            return
                        }
                        pause(context)
                    }
                    SyncMode.COMBINED -> if (mode == SyncMode.HISTORY_ONLY) service.endHistoryPriorityNow()
                        else service.updateMode(SyncMode.HISTORY_ONLY)
                    else -> Unit
                }
            }
        }

        internal fun awaitStoppedForRules(timeoutMs: Long): Boolean {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (snapshot.running || activeSessions.get() != 0) {
                val delay = deadline - SystemClock.elapsedRealtime()
                if (delay <= 0) return false
                Thread.sleep(minOf(delay, 100))
            }
            return true
        }

        internal fun <T> withPausedSync(action: () -> T): T? = synchronized(startLock) {
            if (snapshot.running || activeSessions.get() != 0) null else action()
        }

        /** 「只走 Wi-Fi」开关变化后，正在等待的任务立即重新判断。 */
        internal fun onUploadNetworkChanged() {
            activeService?.let {
                it.resumeAfterWifi()
                it.signalBoth()
                it.recordingRelay?.wake()
            }
        }

        /** 录音设置变化后立即检查一次录音文件夹。 */
        fun requestRecordingScan() {
            activeService?.recordingRelay?.wake()
        }

        fun requestGalleryScan() {
            activeService?.let { service ->
                service.liveFeed?.refresh(inventory = true)
                service.signalBoth()
            }
        }

        internal fun onRealtimeEnabledChanged(enabled: Boolean) {
            activeService?.change {
                if (it.mode == SyncMode.HISTORY_ONLY) it
                else it.copy(
                    realtimeStartedAtElapsedMs = if (enabled) SystemClock.elapsedRealtime() else null,
                    recordingStartedAtMs = if (enabled) System.currentTimeMillis() else null,
                    realtimeUploadedImages = 0, realtimeUploadedVideos = 0
                )
            }
            // 会话仅为第二转发方向运行时，主页重新开启窗口 1 需立即生效。
            requestRecordingScan()
            requestRescan()
        }

        internal fun recheckBlockedChannels() {
            activeService?.let {
                it.history.rechecks?.request(true)
                it.live.rechecks?.request(true)
            }
        }

        fun requestRescan() {
            activeService?.let { service ->
                service.live.rebuild.set(true)
                service.history.rebuild.set(true)
                service.liveFeed?.refresh()
                service.signalBoth()
            }
        }
    }

    private class Phase(val mode: SyncMode) {
        val events = ArrayBlockingQueue<Unit>(1)
        val rebuild = AtomicBoolean()
        var queue = MediaQueueTraceIndex()
        val senders = ConcurrentHashMap.newKeySet<TelegramSender>()
        @Volatile var epoch = 0L
        @Volatile var rechecks: ChannelRechecks? = null
        fun wake() { events.offer(Unit) }
    }
    private val live = Phase(SyncMode.REALTIME_ONLY)
    private val history = Phase(SyncMode.HISTORY_ONLY)
    private val checkExecutor = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private fun refreshRechecks() {
        change { state ->
            val groups = listOfNotNull(live.rechecks, history.rechecks)
            state.copy(recheckTargets = groups.sumOf { it.count }, checkingTargets = groups.any { it.checking })
        }
    }
    private val control = ArrayBlockingQueue<Unit>(1)
    private val targetLocks = ConcurrentHashMap<String, ReentrantLock>()
    // 有些提供方低报大小。只记住这一版媒体，下一轮重新按分卷调度。
    private val underestimated = ConcurrentHashMap<String, MediaItem>()
    @Volatile private var regularLiveTargets = emptySet<String>()
    private lateinit var permits: Semaphore
    @Volatile private var liveFeed: RealtimeGalleryFeed? = null
    @Volatile private var sessionMode: SyncMode? = null
    // null 指历史首轮盘点未结束，此时不能假设任何频道没有旧文件。
    @Volatile private var priority: Set<String>? = emptySet()
    // 历史凭据失效时只保留原目标的优先权，等待用户明确暂停，不允许同目标自动越过它。
    private var historyFailure: String? = null
    private fun waitsForHistory(target: String?): Boolean {
        val targets = priority ?: return true
        return target in targets || (targets.isNotEmpty() && (target?.startsWith('@') == true || targets.any { it.startsWith('@') }))
    }
    private fun enabled(phase: Phase) = sessionMode == phase.mode || sessionMode == SyncMode.COMBINED
    private fun signalBoth() {
        live.wake()
        history.wake()
    }
    private fun setMode(mode: SyncMode, startingHistory: SyncConfig?) {
        if (mode == SyncMode.REALTIME_ONLY) {
            history.epoch++
            priority = emptySet()
            historyFailure = null
        } else if (sessionMode == null || sessionMode == SyncMode.REALTIME_ONLY) {
            priority = startingHistory?.channels?.values?.toSet()
        }
        if (mode == SyncMode.HISTORY_ONLY) live.epoch++
        sessionMode = mode
    }
    private fun updateMode(mode: SyncMode, historyBinding: String? = null, startingHistory: SyncConfig? = null): Boolean {
        if (finishing || stopped) return false
        if (!SyncContinuity.recordStarted(this, mode, historyBinding, releaseHistory = mode == SyncMode.REALTIME_ONLY)) {
            finishWith("无法保存同步模式，请检查设备存储后重试")
            return false
        }
        setMode(mode, startingHistory)
        val firstEnabled = mode != SyncMode.HISTORY_ONLY && RealtimeSyncSettings.load(this).enabled
        change { state ->
            val switched = mode == SyncMode.REALTIME_ONLY || state.mode == SyncMode.REALTIME_ONLY
            val stats = if (switched) state.copy(scanned = false, scanComplete = false, uploaded = 0,
                skipped = 0, failed = 0, total = 0, filtered = 0, rejectedTargets = 0) else state
            stats.copy(mode = mode, historyWaitingLiveCount = if (mode == SyncMode.COMBINED) -1 else 0,
                recordingStartedAtMs = if (firstEnabled) state.recordingStartedAtMs ?: System.currentTimeMillis() else null,
                realtimeStartedAtElapsedMs = if (firstEnabled) state.realtimeStartedAtElapsedMs ?: SystemClock.elapsedRealtime() else null)
        }
        signalBoth()
        recordingRelay?.wake()
        control.offer(Unit)
        return true
    }
    private fun endHistoryPriorityNow() = synchronized(startLock) {
        if (finishing || stopped || sessionMode != SyncMode.COMBINED) return@synchronized
        if (updateMode(SyncMode.REALTIME_ONLY)) {
            change { it.copy(detail = getString(R.string.end_history_priority_done)) }
            notifyStatus(force = true)
        }
    }
    private fun galleryChanged() {
        liveFeed?.refresh()
        history.wake()
    }
    private val rejectedTextDividers = ConcurrentHashMap.newKeySet<Pair<String, String>>()
    private val stateLock = Any()
    private val workerStages = HashMap<String, MediaQueueTrace>()

    private fun publishQueueHead() {
        if (stopped) return
        val all = live.queue.targetHeads(workerStages, 0L, true) +
            history.queue.targetHeads(workerStages, 0L, true)
        snapshot = snapshot.copy(queueHead = history.queue.head(workerStages, 0L)
            ?: live.queue.head(workerStages, 0L), targetHeads = if (all.size > 1) all else emptyMap())
    }

    private fun stage(entry: RoutedItem, reason: String, connecting: Boolean = false, until: Long = 0L) = synchronized(stateLock) {
        workerStages[entry.queueId] = MediaQueueTrace(entry.item.name, reason, connecting, until)
        publishQueueHead()
    }

    private fun leaveQueue(id: String, completed: Boolean) = synchronized(stateLock) {
        workerStages.remove(id)
        if (completed) {
            live.queue.remove(id)
            history.queue.remove(id)
        }
        publishQueueHead()
    }
    private val cancelScan = CancellationSignal()
    @Volatile private var stopped = false
    @Volatile private var finishing = false
    private var task: Future<*>? = null
    private fun cancelAllTransfers() {
        history.senders.forEach { it.cancel() }
        live.senders.forEach { it.cancel() }
    }
    private val recentFailureNotices = HashMap<Pair<LogMediaScope, String>, Long>()
    private var nextProgressNotification = 0L
    private var lastNoticeRealtime = false
    private var registered = false
    private var networkRegistered = false
    @Volatile private var stopReason = "已停止"
    @Volatile private var userPaused = false
    private val main = Handler(Looper.getMainLooper())
    private val checkBackgroundAccess = object : Runnable {
        override fun run() {
            if (stopped) return
            BackgroundAccessReminder.check(this@SyncService)
            if (!SyncContinuity.canShowSyncNotification(this@SyncService)) {
                finishSync(getString(R.string.sync_notice_required))
                return
            }
            main.postDelayed(this, 15_000L)
        }
    }
    // 回调只向线程安全队列投递；主界面的绘制不应推迟相册事件。
    private val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) {
            galleryChanged()
        }
    }
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val connectionRetry by lazy {
        TelegramConnectionRetry(onWaitChanged = { detail ->
            if (snapshot.connectionWait != detail) {
                change { it.copy(connectionWait = detail) }
                notifyStatus(force = true)
            }
        }, hasNetwork = { UploadNetwork.issue(this) == null },
            offlineIssue = {
                (UploadNetwork.issue(this) ?: TelegramNetworkIssue.OFFLINE).also {
                    if (it == TelegramNetworkIssue.WIFI) heldForWifi = true
                }
            })
    }
    @Volatile private var heldForWifi = false

    /** 设为只走 Wi-Fi 而当前不是 Wi-Fi 时返回真，并在界面说明原因。此时不读文件、不占补发次数。 */
    private fun holdForWifi(): Boolean {
        if (!UploadNetwork.waitsForWifi(this)) return false
        heldForWifi = true
        connectionRetry.holdForWifi()
        // 登记等待前恰好连上 Wi-Fi 时，系统通知已经错过，这里再看一次。
        resumeAfterWifi()
        return heldForWifi
    }

    private fun resumeAfterWifi() {
        if (!heldForWifi || stopped || UploadNetwork.waitsForWifi(this)) return
        heldForWifi = false
        catchUpBefore = System.currentTimeMillis() / 1000L + 1
        connectionGeneration.incrementAndGet()
        connectionRetry.retryNow()
        signalBoth()
        recordingRelay?.wake()
    }
    @Volatile private var catchUpBefore = System.currentTimeMillis() / 1000L
    private val connectionGeneration = AtomicLong()
    private val networkObserver = object : ConnectivityManager.NetworkCallback() {
        @Volatile var wasOffline = false

        override fun onLost(network: Network) { wasOffline = true }

        override fun onAvailable(network: Network) {
            if (!stopped) {
                // DATE_ADDED 仅精确到秒，恢复连接当秒也包含断网期间入库的文件。
                if (wasOffline) {
                    catchUpBefore = System.currentTimeMillis() / 1000L + 1
                    connectionGeneration.incrementAndGet()
                }
                wasOffline = false
                // 只走 Wi-Fi 时，换到流量不算恢复，由下面的能力变化通知放行。
                if (!heldForWifi) connectionRetry.retryNow()
                signalBoth()
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = resumeAfterWifi()
    }
    private val mediaReader by lazy { StableMediaReader(applicationContext) }

    // 实时录音发送，与相册队列分开运行。
    @Volatile private var recordingRelay: RecordingRelay? = null
    /** 本次运行期间，各文件的分卷组中途断开或回执不明的次数。 */
    private val brokenGroups = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val mediaAnnotations by lazy { MediaAnnotations(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        SyncContinuity.ensureSyncNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            userPaused = true
            return finishSync(getString(R.string.background_paused))
        }
        if (intent?.action == ACTION_END_HISTORY_PRIORITY) {
            if (task == null) {
                // 服务已结束时，通知按钮不再有效；不新建同步任务。
                stopSelf(startId)
                return START_NOT_STICKY
            }
            endHistoryPriorityNow()
            return START_STICKY
        }
        if (task != null) {
            val requested = when {
                intent == null -> return START_STICKY
                intent.action == ACTION_START_REALTIME -> SyncMode.REALTIME_ONLY
                intent.action == null -> SyncMode.HISTORY_ONLY
                else -> return START_STICKY
            }
            synchronized(startLock) {
                val current = sessionMode
                if (!finishing && current != null && current != requested && current != SyncMode.COMBINED) {
                    val config = try {
                        requested.startupConfig(this, restoring = false)
                    } catch (error: IllegalArgumentException) {
                        change { it.copy(detail = error.message.orEmpty()) }
                        return START_STICKY
                    }
                    val historyBinding = if (requested == SyncMode.HISTORY_ONLY) {
                        val rules = try { SyncRulesStore.load(this) } catch (_: IllegalStateException) {
                            change { it.copy(detail = getString(R.string.dashboard_rules_invalid)) }
                            return START_STICKY
                        }
                        SyncContinuity.historyPassBinding(config, rules)
                    } else null
                    // 任务可能仍在长时间等待上一个文件的回执；模式入口不能等工作线程下一轮才出现。
                    if (updateMode(SyncMode.COMBINED, historyBinding, config.takeIf { requested == SyncMode.HISTORY_ONLY }))
                        notifyStatus(force = true)
                }
            }
            return START_STICKY
        }
        val afterBoot = intent?.action == ACTION_RESUME_AFTER_BOOT
        try {
            startForeground(NOTIFICATION, notification("正在检查同步条件"))
        } catch (_: IllegalStateException) {
            return finishSync(getString(R.string.sync_start_unavailable), deferBoot = afterBoot)
        } catch (_: SecurityException) {
            return finishSync(getString(R.string.sync_start_unavailable), deferBoot = afterBoot)
        }
        val restoring = afterBoot || intent == null
        if (!SyncContinuity.canShowSyncNotification(this)) {
            return finishSync(getString(R.string.sync_notice_required), deferBoot = afterBoot)
        }
        if (afterBoot && (!SyncContinuity.mayResumeAfterBoot(this) || !SyncContinuity.noticeRequirementMet(this) ||
                SyncContinuity.isBackgroundRestricted(this) == true)
        ) {
            BackgroundAccessReminder.check(this)
            return finishSync(getString(R.string.background_paused), deferBoot = true)
        }
        val requestedMode = when {
            afterBoot -> SyncContinuity.restoreMode(this, legacyBoot = true)
            intent == null -> SyncContinuity.restoreMode(this)
            intent.action == ACTION_START_REALTIME -> SyncMode.REALTIME_ONLY
            intent.action == null -> SyncMode.HISTORY_ONLY
            else -> return finishSync("无法识别同步请求，请从应用内重新开始")
        } ?: return finishSync("无法确认上次同步模式，请手动重新启动")
        if (restoring && requestedMode != SyncMode.HISTORY_ONLY && !SyncContinuity.mayRestoreLiveAuthorization(this)) {
            return finishSync("实时接收方或来源已改变，请在主页确认后重新开启。")
        }
        if (!MainActivity.hasFullMediaAccess(this)) {
            BackgroundAccessReminder.check(this)
            return finishSync("需要完整相册读取权限", deferBoot = afterBoot)
        }
        val rules = synchronized(startLock) {
            val config = try {
                requestedMode.startupConfig(this, restoring = restoring)
            } catch (error: IllegalArgumentException) {
                return finishSync(error.message ?: "请核验并保存转发方向")
            }
            val rules = try { SyncRulesStore.load(this) } catch (_: IllegalStateException) {
                return finishSync(getString(R.string.dashboard_rules_invalid))
            }
            val unfinished = SyncContinuity.unfinishedHistory(this)
            val resumeHistory = requestedMode == SyncMode.REALTIME_ONLY && unfinished != null
            val mode = if (resumeHistory) SyncMode.COMBINED else requestedMode
            val historyConfig = if (resumeHistory) {
                SyncContinuity.historyResumeIssue(this)?.let { return finishSync(it) }
                try { SyncMode.HISTORY_ONLY.startupConfig(this, restoring = true) }
                catch (_: IllegalArgumentException) {
                    return finishSync("上次历史相册同步尚未完成，请先核验历史转发方向。")
                }
            } else config.takeUnless { mode == SyncMode.REALTIME_ONLY }
            val historyBinding = historyConfig?.let { SyncContinuity.historyPassBinding(it, rules) }
            if (restoring && unfinished != null && historyBinding != null && historyBinding != unfinished) {
                return finishSync("上次历史相册同步尚未完成，配置已变化。请从历史相册页面重新开始。")
            }
            // 窗口 1 开启，或窗口 2 已独立开启并配置好，实时会话都应运行。
            val realtimeEnabled = mode != SyncMode.HISTORY_ONLY &&
                (RealtimeSyncSettings.load(this).enabled || RealtimeSyncSettings.secondActive(this))
            if (mode == SyncMode.REALTIME_ONLY && !realtimeEnabled) {
                return finishSync(getString(R.string.realtime_sync_paused))
            }
            // 只为已通过启动检查的任务订阅相册，先订阅再扫描以免漏掉新增项。
            try {
                contentResolver.registerContentObserver(Uri.parse("content://media"), true, observer)
            } catch (_: SecurityException) {
                return finishSync("需要完整相册读取权限", deferBoot = afterBoot)
            }
            registered = true
            if (!SyncContinuity.recordStarted(this, mode, historyBinding)) {
                return finishSync("无法保存同步模式，请检查设备存储后重试")
            }
            setMode(mode, historyConfig)
            val firstEnabled = realtimeEnabled && RealtimeSyncSettings.load(this).enabled
            snapshot = SyncSnapshot(historyWaitingLiveCount = if (mode == SyncMode.COMBINED) -1 else 0, status = "正在扫描相册",
                detail = if (mode == SyncMode.REALTIME_ONLY) "正在检查相册新增" else "按保存时间从旧到新同步",
                running = true, mode = mode,
                // 主页计时只代表窗口 1；会话仅为第二转发方向运行时主页仍显示未开启。
                recordingStartedAtMs = if (firstEnabled) System.currentTimeMillis() else null,
                realtimeStartedAtElapsedMs = if (firstEnabled) SystemClock.elapsedRealtime() else null)
            rules
        }
        try {
            networkObserver.wasOffline = connectivity.activeNetwork == null
            connectivity.registerDefaultNetworkCallback(networkObserver)
            networkRegistered = true
        } catch (_: RuntimeException) {
            // 系统回调不可用时保留发送队列自身的重试。
        }
        activeService = this
        if (recordingRelay == null) recordingRelay = RecordingRelay(this, { connectionRetry }) {
            !stopped && !finishing && !RecordsMoveJob.busy && snapshot.running && sessionMode != SyncMode.HISTORY_ONLY &&
                RealtimeSyncSettings.load(this).enabled
        }.also { it.start() }
        manager.notify(NOTIFICATION, notification(snapshot.status))
        lastNoticeRealtime = sessionMode == SyncMode.REALTIME_ONLY
        main.post(checkBackgroundAccess)
        signalBoth()
        task = queue.submit {
            activeSessions.incrementAndGet()
            try {
                checkActive()
                awaitRecordsMove()
                SyncDbHelper(this).use { db -> runSession(db, rules, restoring) }
            } catch (_: InterruptedException) {
                // 正常停止，尚未确认的媒体留到下次处理。
            } catch (_: SecurityException) {
                finishWith("[MEDIA-PERMISSION] 相册读取权限已变化，请重新授权", remindAboutAccess = true)
            } catch (_: SQLiteException) {
                finishWith("[SYNC-DB] 同步已暂停。无法读取或保存本地进度，请检查手机存储空间后重试。")
            } catch (_: Exception) {
                finishWith("[SYNC-INTERNAL] 同步遇到内部错误并已暂停。请重开应用后重试。")
            } finally {
                activeSessions.decrementAndGet()
            }
        }
        return START_STICKY
    }

    private fun finishWith(reason: String, remindAboutAccess: Boolean = false) {
        finishing = true
        main.post {
            if (!stopped) {
                if (remindAboutAccess) BackgroundAccessReminder.check(this)
                finishSync(reason)
            }
        }
    }

    private fun finishSync(reason: String, deferBoot: Boolean = false): Int {
        finishing = true
        stopReason = if (deferBoot) {
            SyncContinuity.deferBootResume(this)
            reason
        } else if (SyncContinuity.recordPaused(this)) reason else getString(R.string.background_pause_write_failed)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDataSyncTimeout() {
        finishing = true
        cancelAllTransfers()
        stopForeground(STOP_FOREGROUND_REMOVE)
        finishSync(getString(R.string.sync_system_timeout))
    }

    private data class RoutedItem(
        val item: MediaItem, val local: LocalDateTime, val target: String?, val channelKey: String?,
        val realtimeRevision: Long?,
        val logScope: LogMediaScope, val historyObservation: Long?, val review: GalleryReviewRequest? = null,
        val targetScoped: Boolean = false, val queuedAtResume: Boolean = false,
        val liveSlot: LiveQueueSlot? = null,
        // 该目标发送时使用的独立令牌：窗口 2 专属目标为其独立令牌，其余为 null（用主令牌）。
        val routeToken: String? = null,
        val archive: Boolean = SplitArchive.needed(item.size)
    ) {
        val queueId: String get() = if (targetScoped) "${item.id}:$channelKey" else item.id
    }

    private val liveOrder = compareBy<RoutedItem> { it.archive }.thenBy { checkNotNull(it.liveSlot).modified }
        .thenBy { checkNotNull(it.liveSlot).rowId }.thenBy { it.item.id }
    // 队首发布与第一字节记次共用一把锁。一个快照中的同目标工作本来就按顺序执行。
    private val liveOrderLock = Object()
    private class LiveOrderSnapshot(sorted: List<RoutedItem>, holds: DeliveryHolds, val liveVersion: Long) {
        private val lanes = HashMap<String, LinkedHashMap<String, RoutedItem>>()
        private val held = HashMap<Pair<String, String>, MediaItem>()
        init {
            for (e in sorted) {
                val key = checkNotNull(e.channelKey)
                // 写首块前本次请求已建立检查点。仍在扫描结果中的原件并未因此离队。
                if (holds.hasHold(e.item.id, key)) held[key to e.item.id] = e.item
                else lanes.getOrPut(key) { LinkedHashMap() }[e.item.id] = e
            }
        }

        fun stillIncludes(entry: RoutedItem): Boolean {
            val key = checkNotNull(entry.channelKey)
            return (lanes[key]?.get(entry.item.id)?.item ?: held[key to entry.item.id]) == entry.item
        }

        fun hasNewPredecessor(entry: RoutedItem, previous: LiveOrderSnapshot, order: Comparator<RoutedItem>): Boolean {
            val key = checkNotNull(entry.channelKey)
            val original = previous.lanes[key]
            for ((id, candidate) in lanes[key].orEmpty()) {
                if (order.compare(candidate, entry) >= 0) break
                // 此工作批次原本就排在前面的项已经处理过，旧快照可能暂时还显示它们。
                val earlier = original?.get(id) ?: return true
                if (order.compare(earlier, entry) >= 0) return true
            }
            return false
        }
    }
    private var liveOrderSnapshot: LiveOrderSnapshot? = null
    private class EarlierLiveItemQueued : InterruptedException()
    private class NeedsArchive : Exception()

    // 扫描线程已发现新件时，等调度线程把这一批按来源和目标排好。超时即让位，不占用发送次数。
    private fun awaitLiveOrder() = synchronized(liveOrderLock) {
        val required = liveFeed?.latest?.liveVersion ?: throw SyncPhaseChanged()
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (checkNotNull(liveOrderSnapshot).liveVersion < required) {
            checkActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) throw EarlierLiveItemQueued()
            live.wake()
            liveOrderLock.wait(remaining)
        }
    }

    private class DividerTargetRejected(val failure: MediaFailure) : Exception(failure)
    private class RetryGalleryConnection(val issue: UploadIssue, val stage: UploadLogStage = UploadLogStage.CONNECT) : Exception()

    private class RealtimeRouteChanged : InterruptedException()
    private class GalleryReviewChanged : InterruptedException()
    private class SyncPhaseChanged : InterruptedException()
    private enum class PhaseResult { CHANGED, HISTORY_FINISHED, HISTORY_WAITING }

    // 只有调度线程维护此表。已结束的任务在下一次读取账本之前回收，避免重复发送。
    private data class ActiveUpload(val target: String?, val exclusive: Boolean, val archive: Boolean,
        val ids: Set<String>, val task: FutureTask<Unit>)

    internal class DeliveryHolds(
        attempts: List<SyncDbHelper.HeldMedia>, activeChannels: Set<String>, hasAliases: Boolean
    ) {
        // 不明确的回执只保留本件。别名和旧版归档成员不能辨别两个接收方时，
        // 对这同一件跨目标防重；不影响任何其他照片或视频。
        private val pairs = ConcurrentHashMap.newKeySet<Pair<String, String>>()
        private val retries = mutableMapOf<Pair<String, String>, Long>()
        private val legacyMedia = ConcurrentHashMap<String, String>()
        private val relevant = ConcurrentHashMap.newKeySet<String>()
        init {
            for (attempt in attempts) {
                if (attempt.retryId != null && attempt.channelKey in activeChannels) {
                    retries[attempt.mediaId to attempt.channelKey] = attempt.retryId
                    if (!attempt.targetScoped) legacyMedia[attempt.mediaId] = attempt.channelKey
                    continue
                }
                pairs.add(attempt.mediaId to attempt.channelKey)
                if (!attempt.targetScoped || !attempt.numericTarget || hasAliases) {
                    legacyMedia[attempt.mediaId] = attempt.channelKey
                }
                if (hasAliases || !attempt.numericTarget || attempt.channelKey in activeChannels)
                    relevant.add(attempt.channelKey)
            }
        }
        val count: Int get() = relevant.size

        fun blocks(mediaId: String, channelKey: String?): Boolean {
            if (retryId(mediaId, channelKey) != null) return false
            legacyMedia[mediaId]?.let { relevant.add(it) }
            return hasHold(mediaId, channelKey)
        }

        fun retryId(mediaId: String, channelKey: String?): Long? = channelKey?.let { retries[mediaId to it] }

        fun hasHold(mediaId: String, channelKey: String?): Boolean = retryId(mediaId, channelKey) == null &&
            (hasLegacyAttempt(mediaId) || (channelKey != null && (mediaId to channelKey) in pairs))

        fun hasLegacyAttempt(mediaId: String): Boolean = legacyMedia.containsKey(mediaId)

        fun hold(mediaId: String, channelKey: String, targetScoped: Boolean = false) {
            pairs.add(mediaId to channelKey)
            relevant.add(channelKey)
            if (!targetScoped) legacyMedia[mediaId] = channelKey
        }
    }

    internal data class ChangingFile(val attempts: Int, val retryAt: Long, val target: String? = null,
        val waitingForNetwork: Long? = null, val archive: Boolean = false) {
        fun onConnectionChange(generation: Long): ChangingFile =
            if (waitingForNetwork != null && generation > waitingForNetwork) copy(retryAt = 0L, waitingForNetwork = null)
            else this

        companion object {
            private val delaysMs = longArrayOf(2_000L, 6_000L, 18_000L)
            /** 仍在写入的新文件：先密后疏地重读，合计约 45 秒；写完的那一次读取立即发送。 */
            private val arrivalDelaysMs = longArrayOf(1_000L, 2_000L, 3_000L, 5_000L, 8_000L, 12_000L, 14_000L)

            fun canWaitForChange(failureCode: String) =
                failureCode == "MEDIA-CHANGED" || failureCode == "MEDIA-EMPTY" || failureCode == "MEDIA-READ"

            fun next(previous: ChangingFile?, failureCode: String, now: Long, arriving: Boolean = false): ChangingFile? {
                if (failureCode == "MEDIA-INCOMPLETE" && arriving) {
                    // 刚发现的文件内容不完整：多半还在下载或保存，等它写完，而不是重读一次就放弃。
                    val attempts = previous?.attempts ?: 0
                    val delay = arrivalDelaysMs.getOrNull(attempts) ?: return null
                    return ChangingFile(attempts + 1, now + delay)
                }
                if (failureCode == "MEDIA-CORRUPT" || failureCode == "MEDIA-INCOMPLETE") {
                    // 只重新读取一次，尚未发送到网络，不消耗上传次数。
                    return if (previous == null) ChangingFile(1, now + 2_000L) else null
                }
                if (!canWaitForChange(failureCode)) return null
                val attempts = previous?.attempts ?: 0
                val delay = delaysMs.getOrNull(attempts) ?: return null
                return ChangingFile(attempts + 1, now + delay)
            }

            fun afterNetworkError(previous: ChangingFile?, now: Long): ChangingFile {
                val attempts = (previous?.attempts ?: 0).coerceAtMost(4)
                return ChangingFile(attempts + 1, now + (5_000L shl attempts).coerceAtMost(60_000L))
            }
        }
    }

    private fun runSession(db: SyncDbHelper, rules: SyncRules, restoring: Boolean) {
        persist { db.describeInterruptedDeliveries() }
        OriginalMediaStage.prune(cacheDir)
        val boundary = try { RealtimeMediaBoundary.loadOrCapture(this) } catch (_: IllegalStateException) { null }
        if (boundary == null) {
            finishWith(getString(R.string.sync_boundary_error))
            return
        }
        permits = Semaphore(rules.maxChannels, true)
        val pool = Executors.newFixedThreadPool(2)
        val running = mutableMapOf<Phase, FutureTask<Unit>>()
        val initial = listOf(history, live).filterTo(mutableSetOf()) { restoring && enabled(it) }
        try {
            while (true) {
                checkActive()
                for (phase in listOf(history, live)) {
                    val previous = running[phase]
                    if (previous != null) {
                        if (!previous.isDone) continue
                        try { previous.get() } catch (e: ExecutionException) { throw e.cause ?: e }
                        running.remove(phase)
                    }
                    synchronized(startLock) {
                        val failed = historyFailure
                        if (phase === history && failed != null) {
                            if (sessionMode == SyncMode.HISTORY_ONLY) finishWith(failed)
                            return@synchronized
                        }
                        if (enabled(phase) && !finishing && !stopped) {
                            val epoch = phase.epoch
                            val resume = initial.remove(phase)
                            val job = object : FutureTask<Unit>({
                                runPhase(db, rules, phase, epoch, boundary, resume)
                            }, Unit) {
                                override fun done() { control.offer(Unit) }
                            }
                            running[phase] = job
                            pool.execute(job)
                        }
                    }
                }
                if (finishing || stopped) return
                control.take()
            }
        } finally {
            pool.shutdownNow()
            awaitWorkers(pool)
        }
    }

    private fun awaitWorkers(workers: java.util.concurrent.ExecutorService) {
        var interrupted = Thread.interrupted()
        while (!workers.isTerminated) {
            try { workers.awaitTermination(1, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun runPhase(db: SyncDbHelper, rules: SyncRules, phase: Phase, epoch: Long,
                         boundary: RealtimeMediaBoundary, restoring: Boolean) {
        val config = synchronized(startLock) {
            if (!enabled(phase) || phase.epoch != epoch || finishing) return
            val value = try { phase.mode.startupConfig(this, restoring) }
            catch (error: IllegalArgumentException) {
                failPhase(phase, error.message ?: getString(R.string.realtime_target_required))
                return
            }
            if (phase === history && SyncContinuity.unfinishedHistory(this) != SyncContinuity.historyPassBinding(value, rules)) {
                failPhase(phase, "历史转发方向或规则已变化，请从历史相册页面重新开始。")
                return
            }
            value
        }
        phase.wake()
        val result = try {
            sync(db, config, rules, phase, epoch, boundary, restoring)
        } finally {
            synchronized(stateLock) {
                phase.queue.ids.forEach(workerStages::remove)
                phase.queue = MediaQueueTraceIndex()
                publishQueueHead()
            }
        }
        synchronized(startLock) {
            if (finishing || stopped || phase.epoch != epoch || !enabled(phase)) return
            if (result == PhaseResult.HISTORY_FINISHED && sessionMode == SyncMode.COMBINED) {
                updateMode(SyncMode.REALTIME_ONLY)
                notifyStatus(force = true)
            } else if (result != PhaseResult.CHANGED && sessionMode != SyncMode.COMBINED) {
                if (result == PhaseResult.HISTORY_FINISHED && !SyncContinuity.recordHistoryCompleted(this)) {
                    finishWith(getString(R.string.background_pause_write_failed))
                } else finishWith(snapshot.status)
            }
        }
    }

    private fun failPhase(phase: Phase, reason: String) {
        if (sessionMode != SyncMode.COMBINED) {
            finishWith(reason)
            return
        }
        if (phase === history) {
            historyFailure = reason
            change { it.copy(detail = reason, status = getString(R.string.history_pass_unfinished)) }
            notifyStatus(force = true)
        } else if (updateMode(SyncMode.HISTORY_ONLY)) {
            change { it.copy(detail = reason) }
            notifyStatus(force = true)
        }
    }

    private fun sync(db: SyncDbHelper, config: SyncConfig, rules: SyncRules, phase: Phase, epoch: Long,
                     boundary: RealtimeMediaBoundary, restoring: Boolean): PhaseResult {
        val mode = phase.mode
        val events = phase.events
        val rebuildQueue = phase.rebuild
        val historyOnly = mode == SyncMode.HISTORY_ONLY
        val realtimeOnly = mode == SyncMode.REALTIME_ONLY
        val scanner = GalleryScanner(this)
        val changing = ConcurrentHashMap<String, ChangingFile>()
        val networkRetries = ConcurrentHashMap<String, ChangingFile>()
        var observedConnection = connectionGeneration.get()
        val checks = ChannelRechecks(checkExecutor,
            { !stopped && !finishing && phase.epoch == epoch && enabled(phase) }, ::refreshRechecks, phase::wake)
        phase.rechecks = checks
        val blocked = checks.blocked
        val authProblem = AtomicReference<String?>(null)
        // 给分卷留独立的准备线程；真正发请求仍受全局 permits 和目标互斥锁约束。
        val workers = Executors.newFixedThreadPool(rules.maxChannels + if (realtimeOnly) 1 else 0)
        val completion = ExecutorCompletionService<Unit>(workers)
        val activeUploads = mutableListOf<ActiveUpload>()
        val rate = TelegramRateGate(this, config.token)
        val discovery = MediaTraceDiscovery(db)
        val historyObservations = HashMap<String, Long>()
        val settleDeadlines = HashMap<String, Long>()
        fun settleRemaining(entry: RoutedItem): Long {
            if (!entry.item.image) return 0
            val firstSeen = entry.liveSlot?.discovered ?: return 0
            val now = SystemClock.elapsedRealtime()
            val deadline = settleDeadlines.getOrPut(entry.item.id) {
                val window = liveImageQuietMs(entry.item)
                val age = (System.currentTimeMillis() - firstSeen).coerceIn(0L, window)
                now + window - age
            }
            return (deadline - now).coerceAtLeast(0L)
        }
        var resumeBacklog: Set<String>? = null
        val historicalKeys = config.channels.filterKeys { config.unified || it != "default" }
            .values.associateWith(::telegramChannelKey)
        var lastRealtimeTargets = emptySet<String>()
        var lastScanAt = 0L
        var retryAt = Long.MAX_VALUE
        var nextReadRecovery = 0L
        var checkedFinalHistoryChange = false
        var checkedHistoryReads = false
        // 同名同大小、但内容不同的文件，每轮扫描不再重复读取。
        val carriedDifferent = HashSet<String>()
        val carriedMetadata = CarriedMetadataWait()
        val feed = if (!historyOnly) RealtimeGalleryFeed(this, db, boundary, includeHistory = false, { frame ->
            discovery.observeLive(frame.live)
            val images = frame.live.count { it.image }
            val zone = ZoneId.systemDefault()
            val routes = LiveForwardRoutes.photoRoutes(this, restoring)
            val excluded = frame.live.count {
                val year = Instant.ofEpochSecond(it.savedSecondOr(System.currentTimeMillis() / 1000)).atZone(zone).year
                !rules.allows(year, it.image, screenshot = false) || routes.targetsFor(it.origin, year).isEmpty()
            }
            val summary = getString(R.string.realtime_scan_summary, images, frame.live.size - images, excluded, frame.uncertain)
            change { it.copy(scanned = it.scanned || it.mode == SyncMode.REALTIME_ONLY,
                total = if (it.mode == SyncMode.REALTIME_ONLY) frame.live.size else it.total, realtimeScanSummary = summary,
                backfillCount = frame.backfillCount,
                imageCount = frame.gallery.volumes.sumOf { v -> v.images },
                videoCount = frame.gallery.volumes.sumOf { v -> v.videos }) }
            notifyStatus(force = true)
            events.offer(Unit)
        }, { message -> change { it.copy(detail = message) }; notifyStatus(force = true) }, { error ->
            synchronized(startLock) {
                if (!stopped && !finishing && phase.epoch == epoch && enabled(phase)) {
                    if (error is SecurityException || !MainActivity.hasFullMediaAccess(this)) {
                        finishWith("[MEDIA-PERMISSION] 请检查完整相册权限。", remindAboutAccess = true)
                    } else {
                        failPhase(phase, "[MEDIA-INDEX] 实时检测中断，请重新开启实时同步。")
                    }
                }
            }
        }, publicationLock = liveOrderLock) else null
        if (feed != null) liveFeed = feed
        try {
            feed?.start()
            while (true) {
                val signaled = if (historyOnly && retryAt == Long.MAX_VALUE && sessionMode != SyncMode.COMBINED) {
                    events.take()
                    true
                } else {
                    val untilRetry = (retryAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                    val waitMs = minOf(untilRetry, 10_000L)
                    events.poll(waitMs, TimeUnit.MILLISECONDS) != null
                }
                checkActive()
                val finished = activeUploads.filter { it.task.isDone }
                finished.forEach {
                    try { it.task.get() } catch (e: ExecutionException) { throw e.cause ?: e }
                }
                activeUploads.removeAll(finished.toSet())
                if (phase.epoch != epoch || !enabled(phase)) {
                    if (activeUploads.isEmpty()) return PhaseResult.CHANGED
                    retryAt = Long.MAX_VALUE
                    continue
                }
                val frame = feed?.latest
                if (feed != null && frame == null) continue
                if (historyOnly && !signaled && SystemClock.elapsedRealtime() < retryAt) continue
                if (feed != null && !signaled && SystemClock.elapsedRealtime() < retryAt &&
                    SystemClock.elapsedRealtime() - lastScanAt < 60_000L) continue
                if (authProblem.get() != null) {
                    synchronized(startLock) { if (phase.epoch == epoch) failPhase(phase, authProblem.get().orEmpty()) }
                    return PhaseResult.CHANGED
                }
                if (rebuildQueue.getAndSet(false)) {
                    changing.clear()
                    networkRetries.clear()
                    rejectedTextDividers.clear()
                }
                val currentConnection = connectionGeneration.get()
                if (currentConnection != observedConnection) {
                    // 连接恢复只提前唤醒断网前等待建连的项目，保留补发标识及服务端限流时间。
                    observedConnection = currentConnection
                    networkRetries.replaceAll { _, retry -> retry.onConnectionChange(currentConnection) }
                }
                val lock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:upload")
                lock.setReferenceCounted(false)
                lock.acquire(wakeWindowMs)
                var renewAt = SystemClock.elapsedRealtime() + wakeWindowMs / 2
                val renewWakeLock = {
                    synchronized(lock) {
                        val now = SystemClock.elapsedRealtime()
                        if (now >= renewAt) {
                            lock.acquire(wakeWindowMs)
                            renewAt = now + wakeWindowMs / 2
                        }
                    }
                }
                try {
                    if (!MainActivity.hasFullMediaAccess(this)) throw SecurityException()
                    val (realtime, liveRoutes, windows) = synchronized(RealtimeSyncSettings) {
                        val settings = RealtimeSyncSettings.load(this)
                        val routes = if (realtimeOnly && config.token == ForwardingRoutes.botToken(this))
                            LiveForwardRoutes.photoRoutes(this, restoring) else null
                        val windows = if (routes == null) emptyMap() else LiveRouteSlot.values().associateWith {
                            RealtimeSyncSettings.windowOnSince(this, it) to RealtimeSyncSettings.catchUpWindow(this, it)
                        }
                        Triple(settings, routes, windows)
                    }
                    val liveTargets = liveRoutes?.targets.orEmpty()
                    if (lastRealtimeTargets != liveTargets) {
                        (lastRealtimeTargets - liveTargets).forEach(checks::discard)
                        refreshRechecks()
                        lastRealtimeTargets = liveTargets
                    }
                    val liveBlockedNoRoute = realtimeOnly && liveRoutes?.hasConfiguredRoute != true
                    val liveKeys = liveTargets.associateWith(::telegramChannelKey)
                    val gallery = frame?.gallery ?: try { scanner.scan(cancelScan, ::checkActive) } catch (_: SQLiteException) {
                        change { it.copy(detail = "[MEDIA-INDEX] 读取系统相册索引失败，5 秒后重试。", scanComplete = false) }
                        Thread.sleep(5000)
                        events.offer(Unit)
                        continue
                    }
                    val historyObserved = if (realtimeOnly) null else System.currentTimeMillis()
                    lastScanAt = SystemClock.elapsedRealtime()
                    val scanScope = frame?.scope ?: boundary.snapshot(this)
                    val ambiguousIds = frame?.ambiguous ?: db.reconcileGalleryKeys(gallery, scanScope)
                    val zone = ZoneId.systemDefault()
                    val eligibleItems = if (realtimeOnly || config.unified) gallery.items else gallery.items.filter { item ->
                        checkActive()
                        config.historyTarget(Instant.ofEpochSecond(item.modified).atZone(zone).year) != null
                    }
                    val waitingForChange = db.requeueChangedFiles(eligibleItems)
                    if (historyOnly && ((!restoring && !checkedHistoryReads) ||
                            (sessionMode == SyncMode.COMBINED && lastScanAt >= nextReadRecovery))) {
                        val immediate = !restoring && !checkedHistoryReads
                        db.retryLocalReads(eligibleItems.filter { it.id !in ambiguousIds &&
                            scanScope.classify(it) == RealtimeMediaScope.HISTORY },
                            now = System.currentTimeMillis() - if (immediate) 0L else 60_000L, history = true)
                        nextReadRecovery = lastScanAt + 60_000L
                        checkedHistoryReads = true
                    }
                    val recorded = db.getDoneRecords(items = if (realtimeOnly) frame?.gallery?.items else null)
                    // 在建计划前核对。已有计划可能有部分目标送达，不能在事后直接改成全都已发送。
                    if (feed != null) {
                        val retry = carriedMetadata.retryAt(db, eligibleItems.asSequence().filter {
                            it.id !in recorded && it.id !in ambiguousIds
                        }, SystemClock.elapsedRealtime())
                        if (retry != null) {
                            retryAt = retry
                            feed.refresh()
                            continue
                        }
                    }
                    // 实时只比对文件名、大小和时间，不读内容。
                    val carried = db.adoptCarried(eligibleItems.asSequence().filter {
                        it.id !in recorded && it.id !in ambiguousIds && it.id !in carriedDifferent && scanScope.classify(it) ==
                            if (realtimeOnly) RealtimeMediaScope.LIVE else RealtimeMediaScope.HISTORY
                    }, ::checkActive, if (realtimeOnly) null else { item ->
                        if (carriedDifferent.isEmpty()) {
                            change { it.copy(detail = getString(R.string.records_move_sync_checking)) }
                            notifyStatus(force = true)
                        }
                        carriedDifferent += item.id
                        // 大量文件要读很久，熄屏后也不能停住。
                        carriedCrc(this, item) { checkActive(); renewWakeLock() }
                    })
                    val done = if (carried.isEmpty()) recorded else recorded + carried.associateWith { "ok" }
                    val previouslyUnrouted = db.getUnroutedMedia()
                    val activeRoutes = if (historyOnly) historicalKeys else liveKeys
                    val savedTargets = ForwardingRoutes.load(this)
                    val knownNumericChannels = buildSet {
                        (historicalKeys + liveKeys).forEach { (target, key) -> if (target.toLongOrNull() != null) add(key) }
                        realtime.target?.takeIf { it.toLongOrNull() != null }?.let { add(telegramChannelKey(it)) }
                        savedTargets?.years?.values?.forEach { add(telegramChannelKey(it.chatId.toString())) }
                        savedTargets?.unified?.let { add(telegramChannelKey(it.chatId.toString())) }
                    }
                    val activeScope = if (historyOnly) LogMediaScope.HISTORY else LogMediaScope.REALTIME
                    val holds = DeliveryHolds(db.getPendingDeliveryHolds(knownNumericChannels, activeScope), activeRoutes.values.toSet(),
                        activeRoutes.keys.any { it.startsWith('@') })
                    val oversizeLive = hashSetOf<String>()
                    val retryScopes = db.getRetryScopes(oversizeLive)
                    val pending = ArrayList<RoutedItem>()
                    val reviewRequests = db.galleryRequests()
                    val deliveryPlans = if (realtimeOnly) db.galleryDeliveryPlans(eligibleItems) else emptyMap()
                    val oldNetworkFailures = mutableSetOf<Pair<String, String>>()
                    val targetFailures = if (realtimeOnly) db.galleryTargetFailures(oldNetworkFailures) else emptyMap()
                    val newDeliveryPlans = LinkedHashMap<String, Set<String>>()
                    var total = 0
                    var uploaded = 0
                    var skipped = 0
                    var failed = 0
                    var filtered = 0
                    var liveWaiting = 0
                    var unverified = 0
                    var livePhotos = 0
                    var liveVideos = 0
                    var liveFiltered = 0
                    val waitingCount = AtomicInteger()
                    fun unresolvedInScope(item: MediaItem): Boolean {
                        if (!historyOnly) return !done.containsKey(item.id)
                        when (done[item.id]) { "ok", "skip" -> return false }
                        val year = Instant.ofEpochSecond(item.modified).atZone(zone).year
                        return config.historyTarget(year) != null && rules.allows(year, item.image, item.screenshot)
                    }
                    // 首次扫描只记已获授权、尚未发完的实时项，覆盖同秒暂停恢复和缺少 DATE_ADDED 的设备。
                    if (frame != null && resumeBacklog == null) {
                        resumeBacklog = frame.live.filter { done[it.id] == null || it.id in deliveryPlans }
                            .mapTo(HashSet()) { it.id }
                    }
                    for (item in eligibleItems) {
                        checkActive()
                        if (item.id in reviewRequests) continue
                        if (item.id in ambiguousIds) {
                            if (unresolvedInScope(item)) unverified++
                            continue
                        }
                        val scope = scanScope.classify(item)
                        if (!historyOnly && scope == RealtimeMediaScope.LIVE) {
                            if (item.image) livePhotos++ else liveVideos++
                        }
                        if (scope == RealtimeMediaScope.UNVERIFIED ||
                            (historyOnly && scope != RealtimeMediaScope.HISTORY) ||
                            (realtimeOnly && scope != RealtimeMediaScope.LIVE)
                        ) {
                            if (scope == RealtimeMediaScope.UNVERIFIED && unresolvedInScope(item)) unverified++
                            continue
                        }
                        total++
                        val logScope = when (scope) {
                            RealtimeMediaScope.HISTORY -> LogMediaScope.HISTORY
                            RealtimeMediaScope.LIVE -> LogMediaScope.REALTIME
                            RealtimeMediaScope.UNVERIFIED -> LogMediaScope.LEGACY
                        }
                        val retryScope = retryScopes[item.id]
                        if (retryScope != null && retryScope != LogMediaScope.LEGACY && retryScope != logScope) {
                            filtered++
                            if (scope == RealtimeMediaScope.LIVE) liveFiltered++
                            continue
                        }
                        val savedTime = if (realtimeOnly) item.savedSecondOr(System.currentTimeMillis() / 1000) else item.modified
                        val local = Instant.ofEpochSecond(savedTime).atZone(zone).toLocalDateTime()
                        val status = done[item.id]
                        val plan = deliveryPlans[item.id]
                        val failedKeys = targetFailures[item.id].orEmpty()
                        val partialFailure = status == "fail" && failedKeys.isNotEmpty() && plan != null
                        if (status == "ok" && plan == null) {
                            uploaded++
                            continue
                        }
                        if (historyOnly && !rules.allows(local.year, item.image, item.screenshot)) {
                            filtered++
                            continue
                        }
                        if (historyOnly && status == "fail" && config.historyTarget(local.year) == null) {
                            skipped++
                            continue
                        }
                        if (partialFailure) failed++
                        when (if (partialFailure) null else status) {
                            "skip" -> skipped++
                            "fail" -> {
                                failed++
                                if (item.id in waitingForChange) waitingCount.incrementAndGet()
                            }
                            else -> {
                                if (scope == RealtimeMediaScope.LIVE) {
                                    // 两个窗口分别门控：窗口 1 用主开关，窗口 2 用独立开关。两者都关才整体等待。
                                    val window1On = liveRoutes?.firstEnabled == true
                                    val window2On = liveRoutes?.secondEnabled == true
                                    if ((!window1On && !window2On) || liveBlockedNoRoute) {
                                        liveWaiting++
                                        continue
                                    }
                                    // 逐个方向判断：开关已开；且照片保存于该方向本次打开之后，或此前已为它登记过待发。
                                    // 两个方向同一频道时只发一次，优先用主方向的机器人。
                                    val chosen = LinkedHashMap<String, String?>()
                                    val catchUp = mutableSetOf<String>()
                                    liveRoutes?.let { routesNow ->
                                        routesNow.windowTargetsFor(item.origin, local.year).forEach { (target, slot) ->
                                            val first = slot == LiveRouteSlot.FIRST
                                            val (since, window) = windows.getValue(slot)
                                            val key = liveKeys.getValue(target)
                                            val plannedBefore = plan?.get(key) == false
                                            // 旧超限重试只属于原计划，不能因新增方向、补发窗口而转交。
                                            if (item.id in oversizeLive && !plannedBefore) return@forEach
                                            val optedIn = window != null && item.added != null && item.added in window
                                            if ((if (first) window1On else window2On) && target !in chosen &&
                                                (since == 0L || (item.added ?: savedTime) >= since || plannedBefore || optedIn)) {
                                                chosen[target] = routesNow.tokenFor(slot)
                                                if (optedIn && plan?.get(key) == null && key !in failedKeys) catchUp.add(key)
                                            }
                                        }
                                    }
                                    val targets = chosen.keys.toList()
                                    if (targets.isEmpty() || !rules.allows(local.year, item.image, screenshot = false)) {
                                        filtered++
                                        liveFiltered++
                                        continue
                                    }
                                    val targetKeys = targets.mapNotNull(liveKeys::get)
                                    val scoped = targets.all { it.toLongOrNull() != null } &&
                                        !holds.hasLegacyAttempt(item.id)
                                    if (plan == null && scoped) newDeliveryPlans[item.id] = targetKeys.toSet()
                                    if (plan != null && scoped && catchUp.isNotEmpty()) newDeliveryPlans[item.id] = catchUp
                                    val undelivered = targets.filter {
                                        val key = liveKeys.getValue(it)
                                        (plan == null || plan[key] == false || (scoped && key in catchUp)) && (key !in failedKeys ||
                                            (plan?.get(key) == false && (item.id to key) in oldNetworkFailures))
                                    }
                                    if (undelivered.isEmpty()) {
                                        if (!partialFailure) {
                                            if (plan?.containsValue(true) == true) uploaded++ else skipped++
                                        }
                                        continue
                                    }
                                    for (target in undelivered) {
                                        pending.add(RoutedItem(item, local, target, liveKeys.getValue(target),
                                            liveRoutes?.revision, logScope, null, targetScoped = scoped,
                                            queuedAtResume = liveKeys.getValue(target) in catchUp || resumeBacklog?.contains(item.id) == true ||
                                                (item.id to liveKeys.getValue(target)) in oldNetworkFailures,
                                            routeToken = chosen[target]))
                                    }
                                    continue
                                }
                                val target = config.historyTarget(local.year)
                                if (target == null && item.id in previouslyUnrouted) {
                                    skipped++
                                    continue
                                }
                                val observation = historyObserved?.let { historyObservations.getOrPut(item.id) { it } }
                                pending.add(RoutedItem(item, local, target, historicalKeys[target], null, logScope, observation))
                            }
                        }
                    }
                    if (realtimeOnly && oversizeLive.isNotEmpty()) {
                        // 先核实旧计划和原有队列位置，不能将本轮刚补建的记录当成旧发送凭据。
                        db.recoverOversizeArchives(pending.filter { it.archive && it.item.id in oversizeLive }
                            .map { it.item to checkNotNull(it.channelKey) })
                    }
                    if (newDeliveryPlans.isNotEmpty()) {
                        val saved = persist {
                            synchronized(RealtimeSyncSettings) {
                                if (RealtimeSyncSettings.currentRevision(this) != liveRoutes?.revision) false
                                else {
                                    db.saveGalleryDeliveryPlans(newDeliveryPlans)
                                    true
                                }
                            }
                        }
                        if (!saved) { phase.wake(); continue }
                    }
                    for (request in reviewRequests.values) {
                        if ((historyOnly && request.scope != LogMediaScope.HISTORY) ||
                            (realtimeOnly && request.scope != LogMediaScope.REALTIME)) continue
                        val item = scanner.findExact(request.mediaId, cancelScan)
                        val destination = item?.let { galleryDestination(this, it, request.scope, request.recipient) }
                        val second = destination?.slot == LiveRouteSlot.SECOND
                        val reviewToken = if (second) ForwardingRoutes.secondBotToken(this) else config.token
                        if (item == null || destination == null || destination.binding != request.recipient ||
                            !destination.matchesToken(reviewToken)) {
                            db.endGalleryRequest(request, "补选已取消：文件已移除、存储卷离线、规则或接收目标已变化。请重新预览。")
                            continue
                        }
                        if (!destination.enabled) continue
                        val local = Instant.ofEpochSecond(item.modified).atZone(zone).toLocalDateTime()
                        total++
                        pending.add(RoutedItem(item, local, destination.target, telegramChannelKey(destination.target),
                            realtime.revision.takeIf { request.scope == LogMediaScope.REALTIME }, request.scope, null, request,
                            routeToken = reviewToken.takeIf { second }))
                    }
                    if (underestimated.isNotEmpty()) pending.replaceAll {
                        if (underestimated[it.item.id] == it.item) it.copy(archive = true) else it
                    }
                    // 补写中的照片可能暂时离开某个接收方的可发送列表，重新发布时修改时间还会改变。
                    val dispatchedOrder = if (realtimeOnly) synchronized(liveOrderLock) {
                        val entries = pending.map { it.item to checkNotNull(it.channelKey) }
                        val slots = db.liveQueueSlots(entries, System.currentTimeMillis(), scanScope::confirmedNewDownload)
                        val inFlight = activeUploads.flatMapTo(HashSet()) { it.ids }
                        val terminal = db.liveQueueSkips(entries, inFlight)
                        for (i in pending.indices) {
                            val e = pending[i]
                            val key = checkNotNull(e.channelKey)
                            val id = e.item.id to key
                            var slot = slots.getValue(id)
                            val skip = terminal[id]
                            if (skip != null && (!holds.hasHold(e.item.id, key) || skip.issue == "SEND-LIMIT")) {
                                db.skipLiveTurn(e.item, key, skip)
                                changing.remove(e.queueId)
                                networkRetries.remove(e.queueId)
                                slot = slot.copy(skipped = true)
                            }
                            pending[i] = e.copy(liveSlot = slot, local = Instant.ofEpochSecond(slot.modified).atZone(zone).toLocalDateTime())
                            if (slot.skipped) {
                                skipped++
                                e.review?.let { db.endGalleryRequest(it, "此件已在原目标结束自动发送，请查看已有跳过日志。", "skip") }
                            }
                        }
                        pending.removeAll { it.liveSlot?.skipped == true }
                        db.deferLiveArchives(pending.filter { it.archive && it.liveSlot?.deferred == false }
                            .map { it.item.id to checkNotNull(it.channelKey) })
                        pending.sortWith(liveOrder)
                        LiveOrderSnapshot(pending, holds, checkNotNull(frame).liveVersion).also {
                            liveOrderSnapshot = it
                            liveOrderLock.notifyAll()
                        }
                    } else null
                    val missingHeads = mutableMapOf<String, Long>()
                    if (!realtimeOnly && reviewRequests.isNotEmpty()) pending.sortWith { a, b -> galleryOrder.compare(a.item, b.item) }
                    if (changing.isNotEmpty() || networkRetries.isNotEmpty()) {
                        val present = pending.mapTo(HashSet()) { it.queueId }
                        val heads = HashSet<String>()
                        for (waiting in listOf(changing, networkRetries)) {
                            for ((id, retry) in waiting) {
                                if (id in present) {
                                    heads.add(id)
                                    continue
                                }
                                val target = retry.target ?: continue
                                val until = retry.retryAt + 15_000L
                                if (until <= lastScanAt) waiting.remove(id, retry)
                                else if (!retry.archive) missingHeads[target] = until
                            }
                        }
                        // 已尝试的队首先于后来发现的文件。稳定排序保留其余项目的保存时间和同秒顺序。
                        if (!realtimeOnly && heads.isNotEmpty()) pending.sortBy { it.queueId !in heads }
                    }
                    if (settleDeadlines.isNotEmpty()) settleDeadlines.keys.retainAll(pending.mapTo(HashSet()) { it.item.id })
                    // 先按原策略排好时间、断点和重试，再稳定分流，不改变普通文件之间的次序。
                    if (historyOnly) pending.sortBy { it.archive }
                    val lanes = if (historyOnly) planChannelLanes(pending) { it.target }
                        else pending.groupBy { it.archive }.values.flatMap { planChannelLanes(it) { e -> e.target } }
                    val partialScan = !gallery.complete || gallery.volumes.isEmpty() ||
                        gallery.unavailable.isNotEmpty() || scanScope.unavailableVolumes.isNotEmpty()
                    if (historyOnly) {
                        val reserved = pending.filterNot { it.archive }.mapNotNullTo(mutableSetOf()) { it.target }
                        reserved.addAll(blocked.keys)
                        reserved.addAll(missingHeads.keys)
                        if (partialScan) reserved.addAll(historicalKeys.keys)
                        synchronized(startLock) {
                            if (phase.epoch == epoch && priority != reserved) {
                                priority = reserved
                                live.wake()
                            }
                        }
                    }
                    val waitingForHistory = if (!realtimeOnly) emptySet() else pending.asSequence()
                        .filter { waitsForHistory(it.target) && !holds.hasHold(it.item.id, it.channelKey) }
                        .map { it.item.id }.toSet()
                    // A scheduler wake can race the live feed's publication callback.
                    if (frame != null) discovery.observeLive(frame.live)
                    val now = SystemClock.elapsedRealtime()
                    if (realtimeOnly) regularLiveTargets = pending.asSequence()
                        .filter { !it.archive && !holds.hasHold(it.item.id, it.channelKey) &&
                            it.target !in blocked.keys && !waitsForHistory(it.target) &&
                            (networkRetries[it.queueId]?.retryAt ?: 0L) <= now &&
                            (changing[it.queueId]?.retryAt ?: 0L) <= now }
                        .mapNotNull { it.target }.toSet()
                    val deadlines = mutableMapOf<String?, Long>()
                    fun deadline(entry: RoutedItem) = deadlines.getOrPut(entry.routeToken) {
                        now + (entry.routeToken?.let(rate::forToken) ?: rate).serverWaitRemainingMs()
                    }
                    val nextQueue = MediaQueueTraceIndex(pending.size)
                    val ahead = mutableMapOf<String?, Int>()
                    for (entry in pending) {
                        val item = entry.item
                        if (holds.hasHold(item.id, entry.channelKey)) continue
                        val prior = ahead[entry.channelKey] ?: 0
                        ahead[entry.channelKey] = prior + 1
                        val reason = when {
                            realtimeOnly && waitsForHistory(entry.target) -> "此接收方正在补传历史，完成后按序发送"
                            entry.target != null && blocked.containsKey(entry.target) -> blocked[entry.target].orEmpty()
                            settleRemaining(entry) > 0L -> if (liveImageQuietMs(item) < LIVE_IMAGE_SETTLE_MS)
                                "新图片刚保存，确认写入完成后发送" else "此格式无法核对文件结尾，等待满 10 秒确认写完"
                            (changing[entry.queueId]?.retryAt ?: 0) > now -> "本机文件尚未稳定可读，等待重新读取"
                            (networkRetries[entry.queueId]?.retryAt ?: 0) > now ->
                                if (entry.archive) "分卷等待重试，普通文件可继续发送" else "等待自动补发，此接收方后续文件按序排队"
                            entry.archive -> "等待分卷补发，普通文件优先"
                            prior > 0 -> "已排队，同一接收方前面还有 ${prior} 项"
                            else -> "已排入发送队列"
                        }
                        val until = deadline(entry)
                        nextQueue.add(entry.queueId, entry.target, MediaQueueTrace(item.name, reason,
                            mayWaitForConnection = prior == 0 && until > now && entry.target !in blocked.keys, rateUntil = until))
                    }
                    historyObservations.keys.retainAll(nextQueue.ids)
                    synchronized(stateLock) {
                        phase.queue = nextQueue
                        workerStages.keys.removeAll { it !in live.queue.ids && it !in history.queue.ids }
                        publishQueueHead()
                    }
                    val channels = lanes.count { lane -> lane.first().target != null }
                        .coerceAtMost(rules.maxChannels)
                    val status = if (channels > 1) "$channels 个频道并行同步" else if (historyOnly) "历史补传" else "实时同步"
                    if (frame != null) unverified = maxOf(unverified, frame.uncertain)
                    val realtimeSummary = if (historyOnly) "" else getString(
                        R.string.realtime_scan_summary, livePhotos, liveVideos, liveFiltered, unverified
                    )
                    change {
                        if (phase.epoch != epoch) return@change it
                        if (realtimeOnly && it.mode == SyncMode.COMBINED) return@change it.copy(
                            historyWaitingLiveCount = waitingForHistory.size, realtimeScanSummary = realtimeSummary)
                        it.copy(status = status, uploaded = uploaded, skipped = skipped, failed = failed,
                            total = total, scanned = true, scanComplete = true, filtered = filtered,
                            imageCount = gallery.volumes.sumOf { volume -> volume.images },
                            videoCount = gallery.volumes.sumOf { volume -> volume.videos },
                            realtimeScanSummary = if (historyOnly) it.realtimeScanSummary else realtimeSummary,
                            backfillCount = frame?.backfillCount ?: it.backfillCount,
                            pendingReviewTargets = holds.count,
                            waitingForReceiptReview = false,
                            rejectedTargets = blocked.size,
                            volumeSummary = gallery.volumes.joinToString("\n") { volume ->
                                "${galleryVolumeLabel(volume.name)}：图片 ${volume.images} · 视频 ${volume.videos}"
                            })
                    }
                    notifyStatus(force = true)
                    val nextRetry = AtomicLong(Long.MAX_VALUE)
                    missingHeads.values.minOrNull()?.let { nextRetry.set(it) }
                    val sendable = lanes.any { lane -> lane.any { entry ->
                        (entry.target == null || entry.target !in blocked.keys) && !holds.blocks(entry.item.id, entry.channelKey)
                    } }
                    if (sendable && holdForWifi()) {
                        nextRetry.accumulateAndGet(now + WIFI_RECHECK_MS, ::minOf)
                    } else if (feed != null) {
                        val reserved = activeUploads.flatMapTo(HashSet()) { it.ids }
                        val exclusive = pending.any { it.target?.startsWith('@') == true }
                        for (lane in lanes) {
                            val archive = lane.first().archive
                            if (activeUploads.count { it.archive == archive } >= (if (archive) 1 else rules.maxChannels)) continue
                            val target = lane.first().target
                            if (activeUploads.any { it.archive == archive && (it.exclusive || exclusive || it.target == target) ||
                                    it.archive != archive && (it.exclusive || exclusive) && it.target != target }) continue
                            if (target in missingHeads || waitsForHistory(target)) continue
                            val candidates = lane.asSequence()
                                .filter { !holds.blocks(it.item.id, it.channelKey) && (it.target == null || it.target !in blocked.keys) }
                            val first = candidates.firstOrNull() ?: continue
                            if (deadline(first) > now) {
                                nextRetry.accumulateAndGet(deadline(first), ::minOf)
                                continue
                            }
                            val ready = candidates
                                .takeWhile { entry ->
                                    val retry = maxOf(changing[entry.queueId]?.retryAt ?: 0L,
                                        networkRetries[entry.queueId]?.retryAt ?: 0L, now + settleRemaining(entry))
                                    if (retry > now) nextRetry.accumulateAndGet(retry, ::minOf)
                                    retry <= now
                                }
                                .takeWhile { it.item.id !in reserved }
                                .takeWhile { it.routeToken == first.routeToken }
                                .take(if (archive) 1 else 16).toList()
                            if (ready.isEmpty()) continue
                            val task = object : FutureTask<Unit>({
                                val uploadLock = getSystemService(PowerManager::class.java)
                                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:live-upload")
                                uploadLock.setReferenceCounted(false)
                                uploadLock.acquire(wakeWindowMs)
                                try {
                                    sendLane(phase, epoch, db, config, rules, rate, ready, changing, networkRetries, AtomicLong(Long.MAX_VALUE),
                                        waitingCount, blocked, holds, authProblem, { uploadLock.acquire(wakeWindowMs) }, dispatchedOrder)
                                } finally { if (uploadLock.isHeld) uploadLock.release() }
                            }, Unit) {
                                override fun done() { events.offer(Unit) }
                            }
                            activeUploads.add(ActiveUpload(target, exclusive, archive, ready.mapTo(HashSet()) { it.item.id }, task))
                            ready.mapTo(reserved) { it.item.id }
                            workers.execute(task)
                        }
                    } else {
                        val readyLanes = lanes.filterNot { it.first().target in missingHeads }
                        for (lane in readyLanes) {
                            completion.submit {
                                val (archives, regular) = lane.partition { it.archive }
                                if (regular.isNotEmpty()) sendLane(phase, epoch, db, config, rules, rate, regular, changing,
                                    networkRetries, nextRetry, waitingCount, blocked, holds, authProblem, renewWakeLock)
                                // 本目标完成就放行，不等其他历史目标的慢回执。未完成、重试、拒绝及残缺盘点保留屏障。
                                val target = lane.first().target
                                val clear = regular.all { it.queueId !in changing.keys && it.queueId !in networkRetries.keys } &&
                                    synchronized(stateLock) { regular.none { it.queueId in phase.queue.ids } }
                                if (!partialScan && target != null && target !in blocked.keys && clear &&
                                    lane.all { it.target == target }) {
                                    synchronized(startLock) {
                                        if (phase.epoch == epoch) {
                                            priority = priority?.minus(target)
                                            live.wake()
                                        }
                                    }
                                }
                                if (clear && archives.isNotEmpty()) sendLane(phase, epoch, db, config, rules, rate, archives,
                                    changing, networkRetries, nextRetry, waitingCount, blocked, holds, authProblem, renewWakeLock)
                            }
                        }
                        repeat(readyLanes.size) {
                            try { completion.take().get() } catch (e: ExecutionException) { throw e.cause ?: e }
                        }
                    }
                    retryAt = nextRetry.get()
                    if (activeUploads.isNotEmpty()) continue
                    authProblem.get()?.let { reason ->
                        synchronized(startLock) { if (phase.epoch == epoch) failPhase(phase, reason) }
                        return PhaseResult.CHANGED
                    }
                    if (rebuildQueue.get() || retryAt != Long.MAX_VALUE) continue
                    // 未变化的旧失败件只在没有可立即投递的实时任务时补查，避免
                    // 周期性重排把一长串坏文件再次插到刚拍的照片前面。
                    if (frame != null && lastScanAt >= nextReadRecovery && frame.live.isNotEmpty()) {
                        nextReadRecovery = lastScanAt + 60_000L
                        if (db.retryLocalReads(frame.live, limit = 1) > 0) {
                            events.offer(Unit)
                            continue
                        }
                    }
                    val waiting = waitingCount.get()
                    if (historyOnly && !checkedFinalHistoryChange && waiting > 0 && events.peek() != null) {
                        checkedFinalHistoryChange = true
                        continue
                    }
                    val problemCount = blocked.size
                    val missingVolumes = (gallery.unavailable + scanScope.unavailableVolumes).distinct().size
                    val incompleteHistoryScan = !gallery.complete || missingVolumes != 0 || gallery.volumes.isEmpty()
                    change { state ->
                        if (phase.epoch != epoch || (realtimeOnly && state.mode == SyncMode.COMBINED)) state
                        else if (problemCount > 0) state.copy(
                            status = "$problemCount 个接收目标待修复",
                            rejectedTargets = problemCount,
                            detail = blocked.values.sorted().joinToString("\n") +
                                "\n" + getString(when {
                                    historyOnly || realtime.useHistory -> R.string.rejected_history_target_help
                                    realtimeOnly -> R.string.rejected_realtime_target_help
                                    else -> R.string.rejected_combined_target_help
                                })
                        ) else if (historyOnly && incompleteHistoryScan) state.copy(
                            status = getString(R.string.history_pass_unfinished),
                            detail = getString(if (sessionMode == SyncMode.COMBINED)
                                R.string.history_pass_unfinished_detail_combined
                                else R.string.history_pass_unfinished_detail, state.failed, unverified,
                                waiting, missingVolumes)
                        ) else if (holds.count != 0) state.copy(
                            pendingReviewTargets = holds.count,
                            waitingForReceiptReview = false,
                            status = getString(R.string.delivery_holds_status, holds.count),
                            detail = getString(R.string.delivery_holds_help)
                        ) else if (historyOnly) state.copy(
                            status = getString(R.string.history_pass_finished),
                            detail = (if (unverified == 0) getString(R.string.history_pass_summary,
                                state.uploaded, state.skipped, state.failed)
                            else getString(R.string.history_unverified_count, unverified)) +
                                if (waiting == 0) "" else "\n有 $waiting 个文件等待写入完成，下次历史补传会检查变化。"
                        ) else if (!realtime.enabled && liveRoutes?.secondEnabled == true) state.copy(
                            status = getString(R.string.second_route_only_status),
                            detail = getString(R.string.realtime_waiting_count, liveWaiting + unverified)
                        ) else if (!realtime.enabled) state.copy(
                            status = getString(R.string.realtime_sync_paused),
                            detail = getString(R.string.realtime_waiting_count, liveWaiting + unverified)
                        ) else if (liveBlockedNoRoute) state.copy(
                            status = getString(R.string.realtime_target_required),
                            detail = getString(R.string.realtime_waiting_count, liveWaiting + unverified)
                        ) else if (gallery.unavailable.isNotEmpty()) state.copy(status = "实时监听中",
                            detail = "[MEDIA-INDEX] 部分存储暂不可读，其余相册继续同步，稍后自动补扫。"
                        ) else if (unverified != 0) state.copy(
                            status = "实时监听中", detail = getString(R.string.realtime_index_unverified_count, unverified)
                        ) else state.copy(status = "实时监听中", detail =
                            if (waiting > 0) "有 $waiting 个文件仍在写入，检测到文件变化后会自动重试。"
                            else if (realtimeOnly && pending.isEmpty()) "等待相册新增照片或视频" else state.detail)
                    }
                    notifyStatus(force = true)
                    if (historyOnly) {
                        // 本轮能明确处置的文件已走完。逐项失败或回执待核对继续保存在账本中，
                        // 不能让一个历史文件无限占住实时同步；卷未就绪或目标无权限仍须等待。
                        val complete = !incompleteHistoryScan && problemCount == 0
                        if (complete) return PhaseResult.HISTORY_FINISHED
                        if (sessionMode != SyncMode.COMBINED && checks.count == 0) return PhaseResult.HISTORY_WAITING
                        retryAt = SystemClock.elapsedRealtime() + 60_000L
                    }
                } finally {
                    if (lock.isHeld) lock.release()
                }
            }
        } finally {
            checks.close()
            phase.rechecks = null
            refreshRechecks()
            if (feed != null) {
                regularLiveTargets = emptySet()
                liveFeed = null
                feed.close()
            }
            workers.shutdownNow()
            phase.senders.forEach { it.cancel() }
            awaitWorkers(workers)
        }
    }

    /** 普通文件占一个发送轮次。分卷只在单卷发送期间持有锁和并发名额。 */
    private inner class TransferTurn(private val target: String?) {
        private val mutex = targetLocks.computeIfAbsent(target.orEmpty()) { ReentrantLock(true) }
        private var held = false

        fun acquire() {
            mutex.lockInterruptibly()
            try {
                permits.acquire()
                held = true
            } finally {
                if (!held) mutex.unlock()
            }
        }

        fun release() {
            if (!held) return
            held = false
            permits.release()
            mutex.unlock()
        }
    }

    private fun sendLane(
        phase: Phase, epoch: Long, db: SyncDbHelper,
        config: SyncConfig,
        rules: SyncRules,
        baseRate: TelegramRateGate,
        lane: List<RoutedItem>,
        changing: MutableMap<String, ChangingFile>,
        networkRetries: MutableMap<String, ChangingFile>,
        nextRetry: AtomicLong,
        waitingCount: AtomicInteger,
        blocked: MutableMap<String, String>,
        holds: DeliveryHolds,
        authProblem: AtomicReference<String?>,
        renewWakeLock: () -> Unit,
        dispatchedOrder: LiveOrderSnapshot? = null
    ) {
        var waitingRevision: Long? = null
        var transmitting = false
        var activeAttachment: GalleryAttachmentAccess? = null
        var currentEntry: RoutedItem? = null
        var nextConsentCheck = 0L
        val events = phase.events
        fun allowed(target: String?) = phase.epoch == epoch && enabled(phase) &&
            (phase !== live || !waitsForHistory(target))
        fun checkRealtimeRevision() {
            val expected = waitingRevision
            if (expected != null && RealtimeSyncSettings.currentRevision(this) != expected) throw RealtimeRouteChanged()
        }
        fun checkTransferActive() {
            checkActive()
            if (authProblem.get() != null) throw InterruptedException()
        }
        val checkRoute = {
            if (!transmitting && !allowed(currentEntry?.target)) throw SyncPhaseChanged()
            if (!SyncContinuity.canShowSyncNotification(this) || !MainActivity.hasFullMediaAccess(this) ||
                manager.activeNotifications.none { it.id == NOTIFICATION }) {
                finishWith(getString(R.string.sync_upload_permission_changed), remindAboutAccess = true)
                throw InterruptedException()
            }
            checkRealtimeRevision()
        }
        // 一条通道只对应一个接收目标：窗口 2 的专属目标用它的独立令牌发送，其余用主令牌。
        val laneToken = lane.first().routeToken ?: config.token
        val rate = baseRate.forToken(laneToken)
        val transport = TelegramSender(this, laneToken, {
            checkTransferActive()
            val now = SystemClock.elapsedRealtime()
            if (!transmitting || now >= nextConsentCheck) {
                checkRoute()
                nextConsentCheck = now + 250L
            }
        }, { detail ->
            if (detail.startsWith("[TG-429]")) {
                val until = SystemClock.elapsedRealtime() + rate.serverWaitRemainingMs()
                currentEntry?.let { stage(it, "等待发送下一次请求", connecting = true, until = until) }
            }
            change { it.copy(detail = detail) }
        }, rate, connectionRetry, beforeBodyWrite = {
            checkTransferActive()
            checkRealtimeRevision()
            if (!MainActivity.hasFullMediaAccess(this) || activeAttachment != GalleryAttachmentAccess.current(this)) {
                finishWith(getString(R.string.attachment_access_changed))
                throw InterruptedException()
            }
            if (UploadNetwork.waitsForWifi(this)) throw UploadNetwork.leftWifi()
        },
            checkReceiptActive = ::checkTransferActive,
            onGalleryAwaitingReceipt = { currentEntry?.let { stage(it, "请求体已写完，等待 Telegram 回执") } })
        fun progress(entry: RoutedItem, status: String, realtimeStartedAt: Long? = null) {
            val item = entry.item
            change { state ->
                val contributesToTotal = phase.epoch == epoch &&
                    (if (state.mode == SyncMode.COMBINED) phase === history else state.mode == phase.mode)
                when (status) {
                    "ok" -> {
                        val countedLive = realtimeStartedAt != null && realtimeStartedAt == state.realtimeStartedAtElapsedMs
                        state.copy(
                            uploaded = state.uploaded + if (contributesToTotal) 1 else 0,
                            realtimeUploadedImages = state.realtimeUploadedImages + if (countedLive && item.image) 1 else 0,
                            realtimeUploadedVideos = state.realtimeUploadedVideos + if (countedLive && !item.image) 1 else 0,
                            detail = if (contributesToTotal && authProblem.get() == null && blocked.isEmpty())
                                "已同步 ${item.name}" else state.detail
                        )
                    }
                    "skip" -> if (contributesToTotal) state.copy(skipped = state.skipped + 1) else state
                    else -> if (contributesToTotal) state.copy(failed = state.failed + 1) else state
                }
            }
            notifyStatus()
        }
        fun blockTarget(target: String, reason: String, code: String? = null) {
            val entry = currentEntry
            val checkable = code == "TG-403" && (target.toLongOrNull() ?: 0) < 0 && entry != null
            phase.rechecks?.block(target, reason, if (!checkable) null else { cancelled ->
                fun stillAllowed(): Boolean {
                    if (cancelled() || !MainActivity.hasFullMediaAccess(this) ||
                        ForwardingRoutes.credentialRejection(this, laneToken) != null) return false
                    if (phase === history) return ForwardingRoutes.historyBotToken(this) == laneToken
                    val routes = LiveForwardRoutes.photoRoutes(this)
                    val slot = if (entry!!.routeToken == null) LiveRouteSlot.FIRST else LiveRouteSlot.SECOND
                    val on = if (slot == LiveRouteSlot.FIRST) routes.firstEnabled else routes.secondEnabled
                    return on && (routes.tokenFor(slot) ?: ForwardingRoutes.botToken(this)) == laneToken &&
                        (target to slot) in routes.windowTargetsFor(entry.item.origin, entry.local.year)
                }
                if (!stillAllowed()) false else {
                    val revision = RealtimeSyncSettings.currentRevision(this)
                    val result = checkForwardingTarget(this, laneToken, target, cancelled = {
                        cancelled() || (phase === live && revision != RealtimeSyncSettings.currentRevision(this))
                    })
                    result is RealtimeTargetCheckResult.Verified && result.target.chatId.toString() == target &&
                        result.target.kind != RealtimeTargetKind.PERSON && stillAllowed() &&
                        (phase === history || revision == RealtimeSyncSettings.currentRevision(this))
                }
            })
            refreshRechecks()
            synchronized(stateLock) { phase.queue.blockTarget(target, reason) }
        }
        fun finishSkipped(entry: RoutedItem, failure: LiveQueueSkip) {
            persist { db.skipLiveTurn(entry.item, checkNotNull(entry.channelKey), failure) }
            networkRetries.remove(entry.queueId)
            changing.remove(entry.queueId)
            progress(entry, "skip")
            leaveQueue(entry.queueId, completed = true)
            events.offer(Unit)
        }

        fun retryInOrder(entry: RoutedItem, stage: UploadLogStage, issue: UploadIssue) {
            val code = issue.network ?: issue.code ?: "SEND-UNKNOWN"
            if (entry.liveSlot != null) {
                db.writableDatabase.execSQL("UPDATE live_send_queue SET last_issue=? WHERE media_id=? AND channel_key=?",
                    arrayOf(code, entry.item.id, checkNotNull(entry.channelKey)))
                try {
                    db.checkLiveTurn(entry.item.id, entry.channelKey)
                } catch (limit: LiveQueueSkip) {
                    finishSkipped(entry, limit)
                    return
                }
            }
            val retry = ChangingFile.afterNetworkError(networkRetries[entry.queueId], SystemClock.elapsedRealtime())
            networkRetries[entry.queueId] = retry.copy(target = entry.target, archive = entry.archive,
                waitingForNetwork = if (stage == UploadLogStage.CONNECT) connectionGeneration.get() else null)
            nextRetry.accumulateAndGet(retry.retryAt, ::minOf)
            db.noteUploadEvent(entry.item.id, entry.logScope, "retry", stage, issue)
            val waitMs = maxOf(retry.retryAt - SystemClock.elapsedRealtime(), rate.serverWaitRemainingMs(), 0L)
            val waitSeconds = (waitMs + 999L) / 1000L
            change { it.copy(detail = "[$code] ${entry.item.name} 等待自动补发，约 ${waitSeconds} 秒后重试。后续文件按序排队。") }
            leaveQueue(entry.queueId, completed = false)
        }

        phase.senders.add(transport)
        try {
            for (entry in lane) {
                checkActive()
                if (!allowed(entry.target) || phase.rebuild.get() || authProblem.get() != null) return
                // 大批历史文件可持续数小时；某个补试到期时，在两份文件之间重新按时间排队。
                if (SystemClock.elapsedRealtime() >= nextRetry.get()) return
                if (holdForWifi()) {
                    nextRetry.accumulateAndGet(SystemClock.elapsedRealtime() + WIFI_RECHECK_MS, ::minOf)
                    return
                }
                val item = entry.item
                val target = entry.target
                if (holds.blocks(item.id, entry.channelKey)) continue
                if (target != null && blocked.containsKey(target)) continue
                val previousChange = changing[entry.queueId]
                val wait = rate.serverWaitRemainingMs()
                val deferredUntil = maxOf(previousChange?.retryAt ?: 0L, networkRetries[entry.queueId]?.retryAt ?: 0L,
                    if (wait > 0L) SystemClock.elapsedRealtime() + wait else 0L)
                if (SystemClock.elapsedRealtime() < deferredUntil) {
                    nextRetry.accumulateAndGet(deferredUntil, ::minOf)
                    return
                }
                renewWakeLock()
                waitingRevision = entry.realtimeRevision
                val realtimeStartedAt = if (waitingRevision != null) snapshot.realtimeStartedAtElapsedMs else null
                // 两个调度循环共用全局并发预算和目标互斥锁。暂停时已经写入的请求须先落回执。
                val turn = TransferTurn(target)
                try {
                    if (!entry.archive) turn.acquire()
                    if (!allowed(target)) return
                    currentEntry = entry
                    stage(entry, "正在核对和读取本机原文件")
                    checkRoute()
                    val retryId = holds.retryId(item.id, entry.channelKey)
                    val catchUp = entry.logScope == LogMediaScope.REALTIME &&
                        (entry.queuedAtResume || (item.added ?: Long.MAX_VALUE) < catchUpBefore)
                    if (entry.liveSlot != null) db.checkLiveTurn(item.id, checkNotNull(entry.channelKey))
                    val resend = entry.archive || entry.liveSlot?.deferred == true ||
                        retryId != null || entry.queueId in networkRetries.keys || catchUp ||
                        entry.liveSlot?.originalModified != null ||
                        (entry.liveSlot?.attempts ?: 0) > 0
                    val access = GalleryAttachmentAccess.current(this)
                    activeAttachment = access
                    upload(db, entry, transport, rules, checkRoute, retryId, resend, access, dispatchedOrder,
                        renewWakeLock, turn, { target != null && target in blocked.keys }) { transmitting = it }
                    underestimated.remove(item.id, item)
                    changing.remove(entry.queueId)
                    networkRetries.remove(entry.queueId)
                    progress(entry, "ok", realtimeStartedAt)
                    leaveQueue(entry.queueId, completed = true)
                } catch (_: NeedsArchive) {
                    // 尚未发请求。释放本轮名额，让后面的普通文件先走，不消耗补发次数。
                    underestimated[item.id] = item
                    if (entry.liveSlot != null) db.deferLiveArchives(listOf(item.id to checkNotNull(entry.channelKey)))
                    stage(entry, "实际大小超过整发门槛，改为分卷补发")
                    nextRetry.set(0L)
                    events.offer(Unit)
                    return
                } catch (limit: LiveQueueSkip) {
                    finishSkipped(entry, limit)
                } catch (_: EarlierLiveItemQueued) {
                    leaveQueue(entry.queueId, completed = false)
                    return
                } catch (_: SyncPhaseChanged) {
                    leaveQueue(entry.queueId, completed = false)
                    return
                } catch (_: GalleryReviewChanged) {
                    db.endGalleryRequest(checkNotNull(entry.review), "补选已取消：原件、授权或接收目标已变化。请重新预览。")
                    leaveQueue(entry.queueId, completed = false)
                } catch (_: RealtimeRouteChanged) {
                    leaveQueue(entry.queueId, completed = false)
                    events.offer(Unit)
                } catch (held: SyncDbHelper.MediaAlreadyPending) {
                    // 旧请求已经持有检查点；本次未发出请求体，下一轮重新从账本取其范围。
                    if (held is SyncDbHelper.MediaRevisionChanged && entry.liveSlot != null) {
                        finishSkipped(entry, LiveQueueSkip("MEDIA-CHANGED", "上次发送未获回执，原件已变化，已跳过。"))
                        continue
                    }
                    changing.remove(entry.queueId)
                    networkRetries.remove(entry.queueId)
                    leaveQueue(entry.queueId, completed = true)
                    events.offer(Unit)
                } catch (retry: RetryGalleryConnection) {
                    retryInOrder(entry, retry.stage, retry.issue)
                    return
                } catch (uncertain: DeliveryUnconfirmed) {
                    if (isGalleryNetworkRetry(uncertain.diagnostic) && target?.toLongOrNull() != null) {
                        retryInOrder(entry, UploadLogStage.RESPONSE, UploadIssue.fromLegacyDetail(uncertain.diagnostic))
                        return
                    }
                    if (entry.liveSlot != null) {
                        try {
                            db.checkLiveTurn(item.id, checkNotNull(entry.channelKey))
                        } catch (limit: LiveQueueSkip) {
                            finishSkipped(entry, limit)
                            continue
                        }
                    }
                    holds.hold(item.id, checkNotNull(entry.channelKey), entry.targetScoped)
                    leaveQueue(entry.queueId, completed = true)
                    change { it.copy(detail = "${item.name}：${uncertain.diagnostic}", pendingReviewTargets = holds.count) }
                    notifyFailure(uncertain.diagnostic, entry.logScope, needsVerification = true)
                } catch (rejection: DividerTargetRejected) {
                    val diagnostic = rejection.failure.diagnostic
                    db.noteUploadEvent(item.id, entry.logScope, "fail", UploadLogStage.DIVIDER,
                        UploadIssue.fromLegacyDetail(diagnostic))
                    db.noteGalleryTransferFailure(item, entry.logScope, diagnostic, entry.channelKey)
                    changing.remove(entry.queueId)
                    blockTarget(checkNotNull(target), "$diagnostic（${entry.local.year} 年）", rejection.failure.code)
                    leaveQueue(entry.queueId, completed = false)
                    notifyFailure(diagnostic, entry.logScope, targetRejected = true)
                    return
                } catch (failure: MediaFailure) {
                    val oversized = failure.status == "skip" && failure.code == "MEDIA-SIZE"
                    val affected = if (target != null && failure.scope != FailureScope.ITEM) {
                        "${failure.diagnostic}（${entry.local.year} 年）"
                    } else if (oversized) getString(R.string.transfer_oversized_reason) else failure.diagnostic
                    if (failure.scope == FailureScope.BOT_AUTH && target != null && phase === live &&
                        (laneToken != config.token || (RealtimeSyncSettings.secondActive(this) &&
                            ForwardingRoutes.secondBotToken(this) != laneToken))) {
                        // 只撤销失败凭据。重算已核验路由，不向另一目标转交原队列。
                        val reason = if (laneToken != config.token) getString(R.string.second_route_token_rejected) else affected
                        val issue = UploadIssue.fromLegacyDetail(failure.diagnostic)
                        db.noteUploadEvent(item.id, entry.logScope, "fail", issue.failureStage(failure.diagnostic), issue)
                        db.noteGalleryTransferFailure(item, entry.logScope, reason, entry.channelKey)
                        if (!ForwardingRoutes.recordRejectedCredential(this, laneToken)) {
                            finishWith("无法保存令牌状态，请检查手机剩余空间。")
                            return
                        }
                        changing.remove(entry.queueId)
                        blockTarget(target, reason)
                        leaveQueue(entry.queueId, completed = false)
                        notifyFailure(reason, entry.logScope, rejectedToken = laneToken == config.token)
                        requestRescan()
                        return
                    }
                    if (failure.scope == FailureScope.BOT_AUTH) {
                        val issue = UploadIssue.fromLegacyDetail(failure.diagnostic)
                        db.noteUploadEvent(item.id, entry.logScope, "fail", issue.failureStage(failure.diagnostic), issue)
                        stage(entry, "机器人令牌已被 Telegram 拒绝")
                        if (authProblem.compareAndSet(null, affected)) {
                            db.noteGalleryTransferFailure(item, entry.logScope, affected, entry.channelKey)
                            if (!ForwardingRoutes.recordRejectedCredential(this, laneToken)) {
                                authProblem.set("$affected；无法保存令牌状态，请检查手机剩余空间。")
                            }
                            phase.senders.forEach { if (it !== transport) it.cancel() }
                            notifyFailure(failure.diagnostic, entry.logScope, rejectedToken = true)
                        }
                        return
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (failure.code == TelegramNetworkIssue.WIFI.code) {
                        retryInOrder(entry, UploadLogStage.CONNECT, UploadIssue.of(failure.code))
                        return
                    }
                    if (failure.code == "NET-BODY" && failure.scope == FailureScope.ITEM) {
                        retryInOrder(entry, UploadLogStage.BODY, UploadIssue.of(failure.code))
                        return
                    }
                    networkRetries.remove(entry.queueId)
                    if (entry.review != null) {
                        if (oversized) db.endGalleryRequest(entry.review, affected, status = "skip")
                        else db.endGalleryRequest(entry.review, "此次补选未完成：$affected")
                        if (target != null && failure.scope == FailureScope.CHANNEL) blockTarget(target, affected, failure.code)
                        notifyFailure(affected, entry.logScope)
                        progress(entry, failure.status)
                        leaveQueue(entry.queueId, completed = false)
                        continue
                    }
                    if (failure.scope == FailureScope.CHANNEL && target != null) {
                        db.noteUploadEvent(item.id, entry.logScope, "fail", UploadLogStage.CHECKPOINT,
                            UploadIssue.fromLegacyDetail(affected))
                        db.noteGalleryTransferFailure(item, entry.logScope, affected, entry.channelKey)
                        blockTarget(target, affected, failure.code)
                        notifyFailure(affected, entry.logScope, targetRejected = true)
                        leaveQueue(entry.queueId, completed = false)
                        return
                    }
                    val retry = ChangingFile.next(previousChange, failure.code, now, arriving = stillArriving(entry.liveSlot))
                    if (retry != null) {
                        db.noteUploadEvent(item.id, entry.logScope, "retry", UploadLogStage.READ_RETRY,
                            UploadIssue.of(failure.code))
                        changing[entry.queueId] = retry.copy(target = target, archive = entry.archive)
                        stage(entry, if (failure.code == "MEDIA-INCOMPLETE") "文件还在写入，写完后自动发送"
                            else "本机文件尚未稳定可读，等待重新读取")
                        liveFeed?.refresh()
                        nextRetry.accumulateAndGet(retry.retryAt, ::minOf)
                        change { it.copy(detail = "${item.name} 暂不可读，稍后按序重试。") }
                        leaveQueue(entry.queueId, completed = true)
                        return
                    }
                    changing.remove(entry.queueId)
                    if (entry.liveSlot != null && failure.code in setOf("MEDIA-CORRUPT", "MEDIA-INCOMPLETE")) {
                        finishSkipped(entry, LiveQueueSkip(failure.code, "重新读取后原件仍不完整或无法解码，未上传。"))
                        continue
                    }
                    val watch = item.takeIf { ChangingFile.canWaitForChange(failure.code) }
                    if (watch != null && entry.liveSlot != null) {
                        finishSkipped(entry, LiveQueueSkip(failure.code, "多次读取仍未取得稳定原件，已跳过。"))
                        continue
                    }
                    val detail = if (watch == null) affected else
                        "$affected 下次历史补传或实时恢复时会重新打开。"
                    val remoteItemFailure = failure.status == "fail" &&
                        (failure.code == "NET-BODY" || failure.code == "SEND-UNKNOWN" || failure.code.startsWith("TG-"))
                    val firstNotice = if (entry.targetScoped && remoteItemFailure) {
                        persist { db.markGalleryTargetFailure(item.id, item.name, checkNotNull(entry.channelKey), detail, entry.logScope) }
                        true
                    } else persist { db.markRecord(item.id, item.name, failure.status, detail, entry.logScope, watch) }
                    if (watch != null) waitingCount.incrementAndGet()
                    change { it.copy(detail = "${item.name}：$detail") }
                    if (failure.status == "fail" && firstNotice) notifyFailure(detail, entry.logScope)
                    progress(entry, failure.status)
                    leaveQueue(entry.queueId, completed = true)
                } finally {
                    turn.release()
                    currentEntry = null
                    activeAttachment = null
                    waitingRevision = null
                    transmitting = false
                }
            }
        } catch (e: InterruptedException) {
            if (authProblem.get() == null) throw e
        } finally {
            phase.senders.remove(transport)
        }
    }

    private fun upload(
        db: SyncDbHelper, entry: RoutedItem, transport: TelegramSender, rules: SyncRules,
        checkRoute: () -> Unit, retryId: Long?, resend: Boolean, access: GalleryAttachmentAccess,
        dispatchedOrder: LiveOrderSnapshot?, keepAwake: () -> Unit,
        turn: TransferTurn, targetBlocked: () -> Boolean,
        onTransmit: (Boolean) -> Unit
    ) {
        val (item, local, channel) = entry
        // A large historical scan only retains observation stamps in memory. Persist a row when it reaches a lane.
        entry.historyObservation?.let { observation ->
            try { db.recordTraceDiscovery(listOf(item), entry.logScope, observation) }
            catch (_: SQLiteException) { /* Delivery progress has its own mandatory checkpoint. */ }
        }
        val target = channel ?: throw MediaFailure("未配置 ${local.year} 年转发目标", "skip", code = "TARGET-MISSING")
        val targetKey = checkNotNull(entry.channelKey)
        val digest = galleryRevisionDigest(item, access)
        // 原件复核摘要含相册行号，不能用于辨认同一文件重新登记。复用同一遍读取计算内容摘要。
        val bytesHash = if (entry.liveSlot != null) java.security.MessageDigest.getInstance("SHA-256") else null
        fun checkAttachmentAccess() {
            if (access.original && !access.locationGranted || access != GalleryAttachmentAccess.current(this)) {
                finishWith(getString(R.string.attachment_access_changed))
                throw InterruptedException()
            }
        }
        checkAttachmentAccess()
        val checkApprovedRoute = {
            checkRoute()
            checkAttachmentAccess()
            entry.review?.let { review ->
                val current = GalleryScanner(this).findExact(item.id, cancelScan)
                val destination = galleryDestination(this, item, review.scope, review.recipient)
                if (current != item || destination?.enabled != true || destination.binding != review.recipient ||
                    destination.target != target ||
                    db.galleryRequests()[item.id] != review) throw GalleryReviewChanged()
            }
            Unit
        }
        lateinit var annotation: MediaAnnotation
        fun captionTime() = entry.liveSlot?.originalModified?.let {
            Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
        } ?: local
        // 发送前复核：仍轮到本件、补选未变、此接收方没有收到过相同原件。
        fun checkStillWanted(revision: String, contentDigest: String?) {
            if (entry.liveSlot != null) db.checkLiveTurn(item.id, targetKey, revision = revision)
            if (entry.review != null && revision != entry.review.revision) throw GalleryReviewChanged()
            if (contentDigest != null && db.alreadyDeliveredCopy(item, targetKey, contentDigest))
                throw LiveQueueSkip("MEDIA-DUPLICATE", "此接收方已确认收到相同原件，未重复发送。")
        }
        // 实时队列：调度后若出现更早的新件，让它先发。
        fun checkLiveOrder() {
            if (entry.liveSlot != null) synchronized(liveOrderLock) {
                val latest = checkNotNull(liveOrderSnapshot)
                if (latest.liveVersion != liveFeed?.latest?.liveVersion) throw EarlierLiveItemQueued()
                if (latest !== dispatchedOrder && (!latest.stillIncludes(entry) ||
                        !entry.archive && latest.hasNewPredecessor(entry, checkNotNull(dispatchedOrder), liveOrder)))
                    throw EarlierLiveItemQueued()
            }
        }
        fun cloudTarget(form: CloudForm, size: Long, crc: Long?, parts: Int, name: String = item.name) = CloudTarget(item.id, targetKey, transport.botId,
            name, size, crc, form, parts, item.savedSecondOr(0L) * 1_000L)
        // 回执确认后、登记送达前保存取回凭证。这一步失败只影响以后取回，不影响送达结果。
        fun rememberVolumes(volumes: VolumeGroup) = db.noteCloudParts(cloudTarget(CloudForm.VOLUMES, volumes.layout.size,
            volumes.layout.crc, volumes.layout.count), volumes.range.first, transport.stored)
        fun rememberCloudCopy(staged: File, marked: String?) {
            val files = transport.stored
            val live = files.any { it.role != StoredFile.DOCUMENT }
            val crc = if (live) null else try { crc32Of(staged) } catch (_: IOException) { null }
            // 水印版与相册原件大小不同，大小记为未知，免得以后误以为手机里没有原件；内容仍按 CRC 核对。
            db.noteCloudParts(cloudTarget(if (live) CloudForm.LIVE else CloudForm.DOCUMENT,
                if (live || marked != null) 0 else staged.length(), crc, files.size, marked ?: item.name), 1, files)
        }
        fun noteRetry(phase: UploadLogStage, issue: UploadIssue) {
            if (phase == UploadLogStage.CONNECT && (entry.liveSlot != null || !resend)) throw RetryGalleryConnection(issue)
            if (phase == UploadLogStage.RESPONSE && issue.code == "TG-429") throw RetryGalleryConnection(issue, phase)
            db.noteUploadEvent(item.id, entry.logScope, "retry", phase, issue)
        }
        // 后面的组引用第一组的首条消息，在 Telegram 里点一下就能跳到开头。
        var groupAnchor: Long? = null
        fun sendVolumes(volumes: VolumeGroup, arm: () -> Unit, clear: () -> Unit, onStart: () -> Unit,
                        beforeAttempt: () -> Unit, onRetry: (UploadLogStage, UploadIssue) -> Unit) {
            val total = volumes.layout.count
            if (volumes.parts.size == 1) {
                // 旧版 48 MiB 的卷一条只装得下一卷，或断点只剩一卷。Telegram 不接受单文件组。
                val part = volumes.parts.single()
                val volume = SplitVolume(volumes.range.first, total)
                sendStagedPhotoOrDocument(transport, target, part.name, annotation.telegramCaption(resend, volume), part.file, null, false,
                    arm, clear, onStart, fallbackCaption = annotation.telegramCaption(true, volume),
                    beforeGalleryAttempt = beforeAttempt, onRetry = onRetry)
                return
            }
            fun send(caption: String, html: Boolean) {
                // 一组要传很久，每卷续一次防休眠。
                val anchor = transport.sendVolumeGroup(target, volumes.parts, caption, groupAnchor,
                    beforePart = { keepAwake(); checkActive(); checkApprovedRoute() }, definitelyNotDelivered = clear,
                    onRequestStart = onStart, beforeTransmit = arm, beforeAttempt = beforeAttempt, onRetry = onRetry, htmlCaption = html)
                groupAnchor = groupAnchor ?: anchor
            }
            try {
                send(volumeGroupCaption(annotation.telegramCaption(resend), volumes.range, total, volumes.layout.perMessage), true)
            } catch (failure: MediaFailure) {
                if (!failure.captionRejected) throw failure
                onRetry(UploadLogStage.RESPONSE, UploadIssue.fromLegacyDetail(failure.diagnostic))
                send(plainCaption(volumeGroupCaption(annotation.telegramCaption(true), volumes.range, total, volumes.layout.perMessage)), false)
            }
        }
        // 原件与最后一组分卷共用同一套检查点、去重与发送流程，校验值始终来自原件。
        // 摘要对象取值后会清空，只能由调用方取一次再传进来。
        fun deliverPrepared(staged: File, revision: String, contentDigest: String?, volumes: VolumeGroup?, derived: File?) {
            checkStillWanted(revision, contentDigest)
            // 分卷是 ZIP 片段：原件的完整性由 ZIP 校验值和两遍读取的一致性核对保证。
            val motion = if (volumes == null) inspectMotionPhoto(staged, item) else null
            val tailVerified = volumes != null || checkGalleryIntegrity(staged, item) { checkActive() }
            // 按扩展名走了快速通道、实际格式却无法核对结尾（如扩展名写错）：仍等满 10 秒再发。
            if (!tailVerified && item.image && entry.liveSlot != null &&
                System.currentTimeMillis() - entry.liveSlot.discovered < LIVE_IMAGE_SETTLE_MS) {
                throw MediaFailure("无法核对此图片是否写完，等保存满 10 秒后再发送。", code = "MEDIA-CHANGED")
            }
            checkRoute()
            // 核对始终针对原件，之后才加工要发送的副本。实况照片拆开后无法合成，仍发原件。
            val marked = if (derived == null || motion != null) null else {
                stage(entry, "正在加水印")
                WatermarkFile.render(this, staged, item.name, Watermark.load(this),
                    Watermark.timeLabel(Watermark.albumSecond(item)), derived) { checkActive(); checkRoute() }
                    ?.takeUnless { SplitArchive.needed(it.file.length()) }
            }
            if (derived != null && marked == null)
                db.noteUploadEvent(item.id, entry.logScope, "skip", UploadLogStage.READABLE, UploadIssue.of("MEDIA-MARK"))
            val outgoing = marked?.file ?: staged
            // MIME 只作回执核对的附加证据，提供方缺少类型时仍可以按文档发送原件。
            val videoMime = if (volumes != null || item.image) null else try {
                contentResolver.getType(item.uri)?.lowercase(java.util.Locale.ROOT)?.takeIf { it.startsWith("video/") }
            } catch (_: RuntimeException) { null }
            recordObservedStage(db, entry, MediaTraceStage.READABLE)
            stage(entry, "准备按频道顺序投递", connecting = true)
            // 分割线回执丢失时直接续发该日原件，避免重复发送装饰消息。
            if (retryId == null) sendDividerIfNeeded(db, entry, transport, checkApprovedRoute, onTransmit)
            stage(entry, "正在准备媒体请求", connecting = true)
            var replaceAttempt = retryId
            withDeliveryCheckpoint(db, checkApprovedRoute, onTransmit, {
                db.beginPendingDelivery(item.id, item.name, targetKey, local.toLocalDate().toString(), false,
                    entry.logScope, numericTarget = target.toLongOrNull() != null, mediaRevision = revision,
                    targetScoped = entry.targetScoped, replaceAttempt = replaceAttempt).also { replaceAttempt = null }
            }) { arm, clear ->
                var reserved = false
                fun beforeGalleryAttempt() {
                    if (entry.liveSlot == null) return
                    if (reserved || entry.liveSlot.attempts > 0) {
                        verifyGalleryRetryOriginal(item, access, revision, mediaReader::read) {
                            checkActive()
                            checkAttachmentAccess()
                        }
                    }
                    awaitLiveOrder()
                }
                fun reserveMediaAttempt() {
                    checkActive()
                    checkRoute()
                    checkAttachmentAccess()
                    if (entry.liveSlot != null) synchronized(liveOrderLock) {
                        checkLiveOrder()
                        db.checkLiveTurn(item.id, targetKey, reserve = true, revision = revision, contentDigest = contentDigest)
                    }
                    reserved = true
                }
                val onStart = {
                    reserveMediaAttempt()
                    recordObservedStage(db, entry, MediaTraceStage.REQUEST)
                    stage(entry, if (volumes == null) "正在上传媒体" else volumes.uploading)
                }
                try {
                    if (volumes != null) {
                        sendVolumes(volumes, arm, clear, onStart, ::beforeGalleryAttempt, ::noteRetry)
                        rememberVolumes(volumes)
                    } else {
                        sendStagedPhotoOrDocument(transport, target, marked?.name ?: item.name, annotation.telegramCaption(resend), outgoing,
                            motion, MotionPhotoDelivery.nativeEnabled(this), arm, clear, onStart,
                            beforeGalleryAttempt = ::beforeGalleryAttempt, onRetry = ::noteRetry, videoMime = videoMime,
                            fallbackCaption = annotation.telegramCaption(true).takeIf { entry.liveSlot != null })
                        rememberCloudCopy(outgoing, marked?.name)
                    }
                } catch (limited: RetryGalleryConnection) {
                    // 限流时 Telegram 明确没有收下这组分卷，不占补发机会。
                    if (volumes != null && entry.liveSlot != null && reserved) db.refundLiveTurn(item.id, targetKey)
                    throw limited
                } catch (failure: MediaFailure) {
                    // An established connection can repeatedly fail while opening its output stream.
                    // Count that failed media operation once; an offline, cancelled or rerouted wait is free.
                    if (entry.liveSlot != null && !reserved && failure.code == "NET-BODY" && connectionRetry.networkAvailable())
                        reserveMediaAttempt()
                    // 一组分卷体积大，弱网下容易中途断开，此时 Telegram 必定没有收到。前几次不占补发机会，避免大文件被过早跳过。
                    if (entry.liveSlot != null && reserved && (failure.code == TelegramNetworkIssue.WIFI.code ||
                            volumes != null && failure.code == "NET-BODY" &&
                            (brokenGroups.merge(entry.queueId.toString(), 1) { a, b -> a + b } ?: 1) <= MAX_BROKEN_GROUPS))
                        db.refundLiveTurn(item.id, targetKey)
                    throw failure
                }
            }
        }
        fun deliver(staged: File, revision: String, contentDigest: String?) {
            val watermark = Watermark.load(this)
            if (!item.image || !watermark.active || !watermark.allImages && item.origin != PhotoOrigin.CAMERA)
                return deliverPrepared(staged, revision, contentDigest, null, null)
            OriginalMediaStage.withDerived(cacheDir) { deliverPrepared(staged, revision, contentDigest, null, it) }
        }
        fun acquireGroup() {
            // 不打断已在发送的请求。组间礼让普通队列，持续拍摄时也给大文件保留进度。
            if (entry.liveSlot != null) awaitLiveOrder()
            val until = SystemClock.elapsedRealtime() + 15_000L
            while (true) {
                checkActive()
                checkRoute()
                turn.acquire()
                // 等待上一条回执期间，调度器可能又登记了普通照片。拿到锁后必须重查。
                if (target !in regularLiveTargets || SystemClock.elapsedRealtime() >= until) break
                turn.release()
                Thread.sleep(100)
            }
            if (targetBlocked()) throw SyncPhaseChanged()
            checkActive()
            checkApprovedRoute()
            if (entry.liveSlot != null) awaitLiveOrder()
            checkLiveOrder()
        }
        fun deliverVolumes() {
            stage(entry, "正在准备分卷，普通文件可继续发送")
            // 超限文件分卷发送原件。第一遍完整读取：得到与原件发送时相同的校验值（检查点、去重、改动核对）和 ZIP 所需的 CRC。
            val crc = java.util.zip.CRC32()
            var length = 0L
            mediaReader.read(item, access) { input ->
                val original = java.security.DigestInputStream(input, digest)
                val counted = if (bytesHash == null) original else java.security.DigestInputStream(original, bytesHash)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    checkRoute()
                    val count = try { counted.read(buffer) } catch (_: IOException) {
                        throw MediaFailure("无法读取媒体内容。")
                    }
                    if (count < 0) break
                    crc.update(buffer, 0, count)
                    length += count
                }
                annotation = mediaAnnotations.describe(item, captionTime(), rules)
            }
            val revision = digest.galleryHex()
            val contentDigest = bytesHash?.galleryHex()
            val progress = SplitArchiveProgress(this)
            // 已有断点时沿用当时的卷大小，升级或改设置后不会把两种切法拼在一起。
            val (progressKey, volumeSize) = SplitArchive.resume(progress, "gallery:${item.id}", length, crc.value, targetKey)
            val layout = SplitArchiveLayout(item.name, length, crc.value, captionTime(), volumeSize)
            val confirmed = progress.sent(progressKey).coerceAtMost(layout.count - 1)
            if (confirmed > 0) groupAnchor = progress.replyTo(progressKey)
            fun prepare(range: IntRange, writer: SplitArchiveWriter): VolumeGroup {
                val parts = ArrayList<ArchiveVolume>()
                try {
                    for (index in range) {
                        // 超大文件会读很久，每卷续一次防休眠，熄屏后也不会中途停住。
                        keepAwake()
                        val staged = File.createTempFile("split-", ".part", cacheDir)
                        parts += ArchiveVolume(layout.volumeName(index), layout.volumeLength(index), staged)
                        staged.outputStream().buffered().use { writer.write(index, it) }
                    }
                    return VolumeGroup(layout, range, parts)
                } catch (failure: Exception) {
                    parts.forEach { it.file.delete() }
                    throw if (failure is IOException) MediaFailure("无法暂存分卷，请检查手机剩余空间。", code = "MEDIA-STAGE") else failure
                }
            }
            var last: VolumeGroup? = null
            try {
                // 第二遍：每次暂存一组，合成一条消息发送并记下进度。最后一组读完后走送达检查点，确认后整件才算送达。
                mediaReader.read(item, access) { input ->
                    val writer = SplitArchiveWriter(layout, input) { checkActive(); checkRoute() }
                    for (index in 1..confirmed) {
                        keepAwake()
                        writer.write(index, DiscardingOutput)
                    }
                    var first = confirmed + 1
                    while (first <= layout.count) {
                        val volumes = prepare(volumeGroup(first, layout.count, layout.perMessage), writer)
                        if (volumes.range.last == layout.count) {
                            last = volumes
                            break
                        }
                        try {
                            acquireGroup()
                            checkStillWanted(revision, contentDigest)
                            if (first == 1 && retryId == null) sendDividerIfNeeded(db, entry, transport, checkApprovedRoute, onTransmit)
                            stage(entry, volumes.uploading)
                            try {
                                sendVolumes(volumes, {}, {}, { checkActive(); checkApprovedRoute() }, {}, ::noteRetry)
                            } catch (unconfirmed: DeliveryUnconfirmed) {
                                // 前面的组没有单独的送达检查点。回执不明时稍后重发一次，仍不明就停下，免得频道里反复出现同一组。
                                if ((brokenGroups.merge("$progressKey:$first", 1) { a, b -> a + b } ?: 1) > 1) {
                                    brokenGroups.remove("$progressKey:$first")
                                    throw MediaFailure("分卷组两次都没有收到完整回执。请先到目标会话核对，再重试。", code = "SEND-UNKNOWN")
                                }
                                throw MediaFailure(unconfirmed.reason, code = "NET-BODY")
                            }
                            rememberVolumes(volumes)
                            progress.mark(progressKey, volumes.range.last, groupAnchor)
                        } finally {
                            turn.release()
                            volumes.parts.forEach { it.file.delete() }
                        }
                        first = volumes.range.last + 1
                    }
                }
                val final = checkNotNull(last)
                acquireGroup()
                deliverPrepared(final.parts.last().file, revision, contentDigest, final, null)
            } finally {
                last?.parts?.forEach { it.file.delete() }
            }
            brokenGroups.remove(entry.queueId.toString())
            progress.clear(progressKey)
        }
        if (entry.archive) return deliverVolumes()
        var delivering = false
        try {
            OriginalMediaStage.withStaged(cacheDir, {
                checkActive()
                checkRoute()
            }, { copy ->
                mediaReader.read(item, access) { input ->
                    val original = java.security.DigestInputStream(input, digest)
                    copy(if (bytesHash == null) original else java.security.DigestInputStream(original, bytesHash))
                    annotation = mediaAnnotations.describe(item, captionTime(), rules)
                }
            }) { staged, _ ->
                if (SplitArchive.needed(staged.length())) throw NeedsArchive()
                delivering = true
                deliver(staged, digest.galleryHex(), bytesHash?.galleryHex())
            }
        } catch (failure: MediaFailure) {
            // 相册登记的大小可能比实际小。改进分卷队列重新核对，不在普通队列内直接发送。
            if (delivering || failure.code != "MEDIA-SIZE") throw failure
            throw NeedsArchive()
        }
    }

    /** 一条消息里的连续分卷，总大小不超过官方上限。 */
    private class VolumeGroup(val layout: SplitArchiveLayout, val range: IntRange, val parts: List<ArchiveVolume>) {
        val uploading get() = "正在上传分卷 ${if (range.first == range.last) "${range.first}" else "${range.first}–${range.last}"}/${layout.count}"
    }

    private fun recordObservedStage(db: SyncDbHelper, entry: RoutedItem, mark: MediaTraceStage) {
        try {
            db.recordTraceStage(entry.item.id, entry.logScope, mark, System.currentTimeMillis())
        } catch (_: SQLiteException) {
            // Auxiliary timestamps may remain unknown. The existing delivery checkpoint is authoritative.
        }
    }

    private fun sendDividerIfNeeded(
        db: SyncDbHelper, entry: RoutedItem, transport: TelegramSender, checkRoute: () -> Unit, onTransmit: (Boolean) -> Unit
    ) {
        val target = checkNotNull(entry.target)
        val date = entry.local.toLocalDate()
        val dividerKey = checkNotNull(entry.channelKey) to date.toString()
        if (dividerKey in rejectedTextDividers) return
        val state = db.getChannelState(target)
        val previous = state.lastDividerDate ?: state.lastMediaDate
        // 较早的大文件在新日期之后补发时，不再插一条旧日期分割线。
        if (entry.archive && previous != null && date.toString() < previous) return
        val divider = dividerFor(date, previous) ?: return
        if (db.hasPendingDivider(dividerKey.first, dividerKey.second)) return
        try {
            withDeliveryCheckpoint(db, checkRoute, onTransmit, {
                db.beginPendingDelivery(entry.item.id, entry.item.name, dividerKey.first, dividerKey.second,
                    true, entry.logScope, numericTarget = target.toLongOrNull() != null, targetScoped = entry.targetScoped)
            }) { arm, clear ->
                transport.sendDivider(target, divider, arm, clear, onRetry = { phase, issue ->
                    if (phase == UploadLogStage.CONNECT) throw RetryGalleryConnection(issue)
                    if (issue.code == "TG-429") {
                        // 服务端已明确拒绝文字且检查点已释放。限流期间让出并发名额。
                        if (entry.liveSlot != null) rejectedTextDividers.add(dividerKey)
                        throw RetryGalleryConnection(issue, UploadLogStage.DIVIDER)
                    }
                    db.noteUploadEvent(entry.item.id, entry.logScope, "retry", UploadLogStage.DIVIDER, issue)
                })
            }
        } catch (rejection: OptionalDividerRejected) {
            // 仅 Telegram 明确拒绝文字本身，并已清除其发送检查点时，才能略过该装饰消息。
            rejectedTextDividers.add(dividerKey)
            db.noteUploadEvent(entry.item.id, entry.logScope, "skip", UploadLogStage.DIVIDER,
                UploadIssue.fromLegacyDetail(rejection.failure.diagnostic))
        } catch (failure: MediaFailure) {
            if (failure.scope == FailureScope.CHANNEL) throw DividerTargetRejected(failure)
            if (entry.liveSlot != null && failure.code == "NET-BODY") {
                rejectedTextDividers.add(dividerKey)
                db.noteUploadEvent(entry.item.id, entry.logScope, "skip", UploadLogStage.DIVIDER, UploadIssue.of(failure.code))
                return
            }
            throw failure
        }
    }

    private fun withDeliveryCheckpoint(
        db: SyncDbHelper, checkRoute: () -> Unit, onTransmit: (Boolean) -> Unit, begin: () -> Long,
        send: (beforeTransmit: () -> Unit, definitelyNotDelivered: () -> Unit) -> Unit
    ) {
        var attempt: Long? = null
        try {
            send(
                {
                    checkActive()
                    check(attempt == null)
                    checkRoute()
                    attempt = persist(begin)
                    try {
                        synchronized(startLock) {
                            checkActive()
                            checkRoute()
                            onTransmit(true)
                        }
                    } catch (changed: InterruptedException) {
                        val id = checkNotNull(attempt)
                        persist { db.resolvePendingDelivery(id, delivered = false) }
                        throw changed
                    }
                },
                {
                    attempt?.let { id -> persist { db.resolvePendingDelivery(id, delivered = false) } }
                    attempt = null
                    onTransmit(false)
                }
            )
        } catch (uncertain: DeliveryUnconfirmed) {
            val id = checkNotNull(attempt)
            persist { db.savePendingDiagnostic(id, uncertain.diagnostic) }
            throw uncertain
        }
        val confirmed = checkNotNull(attempt)
        val receivedAt = System.currentTimeMillis()
        check(persist { db.resolvePendingDelivery(confirmed, delivered = true, officialReceiptMs = receivedAt) })
        onTransmit(false)
    }

    private fun <T> persist(write: () -> T): T {
        while (true) {
            try { return write() } catch (invalid: SQLiteConstraintException) {
                // 数据约束错误不是临时空间不足，重复相同写入永远不会成功。
                throw invalid
            } catch (_: SQLiteException) {
                change { it.copy(detail = "[SYNC-DB] 等待写入本地进度，请检查剩余空间。") }
                checkActive()
                Thread.sleep(5000)
            }
        }
    }

    /** 正在导入或导出备份记录时先等它完成。记录没到齐就开始，会把发过的照片再发一遍。 */
    private fun awaitRecordsMove() {
        if (!RecordsMoveJob.busy) return
        val before = snapshot
        change { it.copy(detail = getString(R.string.records_move_sync_waiting)) }
        notifyStatus(force = true)
        while (RecordsMoveJob.busy) {
            checkActive()
            Thread.sleep(300)
        }
        change { it.copy(detail = before.detail) }
    }

    private fun checkActive() {
        if (stopped || finishing || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun change(transform: (SyncSnapshot) -> SyncSnapshot) {
        synchronized(stateLock) { if (!stopped) snapshot = transform(snapshot) }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(
            this, 2, Intent(this, SyncService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE
        )
        // 只有同一接收方等待。锁屏公开版本不显示积压数或文件信息。
        val waitingForHistory = sessionMode == SyncMode.COMBINED && !finishing
        val realtimeOnly = sessionMode == SyncMode.REALTIME_ONLY && !finishing
        val endHistory = PendingIntent.getService(
            this, 3, Intent(this, SyncService::class.java).setAction(ACTION_END_HISTORY_PRIORITY), PendingIntent.FLAG_IMMUTABLE
        )
        fun base() = NotificationCompat.Builder(this, CHANNEL)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle(when {
                realtimeOnly -> getString(R.string.sync_notice_realtime_active)
                waitingForHistory -> getString(R.string.sync_notice_waiting_history_title)
                else -> getString(R.string.sync_notification_title, getString(R.string.app_name))
            })
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true)
            .setOnlyAlertOnce(true).setContentIntent(open)
            .apply { if (waitingForHistory) addAction(0, getString(R.string.sync_notice_end_history_action), endHistory) }
            .addAction(0, getString(R.string.dashboard_pause), pause)
        if (realtimeOnly) {
            val publicNotice = base().build()
            return base().setPublicVersion(publicNotice).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        }
        val publicNotice = base().setContentText(getString(if (waitingForHistory)
            R.string.sync_notice_waiting_history else R.string.sync_notice_active)).build()
        val count = snapshot.historyWaitingLiveCount
        val shown = RuntimeText.display(if (waitingForHistory) {
            val summary = if (count < 0) getString(R.string.overview_history_live_checking)
                else getString(R.string.overview_history_live_waiting, count)
            summary + "\n" + text
        } else text)
        return base().setContentText(shown).setStyle(NotificationCompat.BigTextStyle().bigText(shown))
            .setPublicVersion(publicNotice).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
    }

    private fun notifyStatus(force: Boolean = false) {
        synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            if (stopped || finishing || (!force && now < nextProgressNotification)) return
            val realtime = sessionMode == SyncMode.REALTIME_ONLY
            if (realtime && lastNoticeRealtime) return
            lastNoticeRealtime = realtime
            nextProgressNotification = now + 1500
            val state = snapshot
            val progress = "${state.displayStatus} · 已同步 ${state.uploaded} / ${state.total}"
            manager.notify(NOTIFICATION, notification(progress))
        }
    }

    private fun notifyFailure(reason: String, scope: LogMediaScope, needsVerification: Boolean = false,
        rejectedToken: Boolean = false, targetRejected: Boolean = false) {
        synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            if (stopped || !manager.areNotificationsEnabled()) return
            recentFailureNotices.entries.removeAll { it.value <= now }
            if (recentFailureNotices.putIfAbsent(scope to reason, now + 60_000L) != null) return
            val intent = Intent(this, MainActivity::class.java)
                .putExtra(EXTRA_REJECTED_TARGET, targetRejected)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_SHOW_LOG, true)
                .putExtra(EXTRA_LOG_SCOPE, scope.name)
                .putExtra(EXTRA_LOG_PENDING, needsVerification)
                .putExtra(EXTRA_REJECTED_TOKEN, rejectedToken)
            val request = when {
                targetRejected -> 40 + scope.ordinal
                rejectedToken -> 30 + scope.ordinal
                else -> 10 + 2 * scope.ordinal + if (needsVerification) 1 else 0
            }
            val open = PendingIntent.getActivity(this, request, intent, PendingIntent.FLAG_IMMUTABLE)
            val title = when {
                targetRejected -> R.string.divider_target_rejected_title
                needsVerification -> R.string.sync_verification_title
                else -> R.string.sync_failure_title
            }
            fun base() = NotificationCompat.Builder(this, CHANNEL)
                .setSilent(true)
                .setContentTitle(getString(title, getString(R.string.app_name)))
                .setContentText(getString(if (targetRejected) R.string.divider_target_rejected_notice
                    else R.string.trace_notification_check_log))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(open)
            val notice = base().setVisibility(NotificationCompat.VISIBILITY_SECRET).build()
            manager.notify(FAILURE_NOTIFICATION, notice)
        }
    }

    override fun onDestroy() {
        checkExecutor.shutdownNow()
        synchronized(stateLock) {
            stopped = true
            if (activeService === this) activeService = null
            val detail = if (userPaused) getString(R.string.background_paused_detail) else snapshot.displayDetail
            snapshot = snapshot.copy(
                running = false, status = stopReason, detail = detail, realtimeStartedAtElapsedMs = null, recordingStartedAtMs = null,
                connectionWait = null, queueHead = null, targetHeads = emptyMap(), pendingReviewTargets = 0,
                historyWaitingLiveCount = 0,
                waitingForReceiptReview = false
            )
        }
        main.removeCallbacks(checkBackgroundAccess)
        recordingRelay?.stop()
        // 同步结束后关闭内置代理核心，下次连接时按需启动。等待核心退出可能要一两秒，不占用主线程。
        Thread(EditionFeatures::stopProxy, "TgPhotoLy-clash-stop").start()
        if (registered) contentResolver.unregisterContentObserver(observer)
        if (networkRegistered) connectivity.unregisterNetworkCallback(networkObserver)
        task?.cancel(true)
        cancelAllTransfers()
        cancelScan.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        manager.cancel(NOTIFICATION)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** 实时同步：年份和照片 / 视频规则照旧，截屏与否只由实时来源勾选决定。 */
internal fun allowsLive(rules: SyncRules, sources: Set<PhotoOrigin>, year: Int, item: MediaItem): Boolean =
    item.origin in sources && rules.allows(year, item.image, screenshot = false)

/** 已确认送达的分卷只需重新读一遍做校验，写入这里直接丢弃。 */
private object DiscardingOutput : java.io.OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}
