package com.local.tgphotosync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.CancellationSignal
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/** 页面上的一句结果。只存文字编号，切换语言或旋转屏幕后按当前语言重新显示。 */
internal class RecordsMoveNote(val text: Int, val failed: Boolean, vararg val args: Any)

/** 导出和导入不依附于页面，旋转屏幕、锁屏或切到其他应用都会继续。同一时间只做一件，期间同步会先等着。 */
internal object RecordsMoveJob {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var step: Int? = null
        private set
    var note: RecordsMoveNote? = null
        private set
    var listener: (() -> Unit)? = null
    val busy get() = step != null

    /** 等待用户选择保存位置期间的密码，只放在内存里。 */
    var secret: CharArray? = null
        set(value) {
            if (field !== value) field?.fill('\u0000')
            field = value
        }

    fun report(result: RecordsMoveNote?) {
        note = result
        listener?.invoke()
    }

    private var lock: PowerManager.WakeLock? = null
    @Volatile private var renewAt = 0L

    /** 读大量文件时持续续期，熄屏后不会停住。异常退出时最多再占用 [WAKE_MS]。 */
    private fun keepAwake() {
        val now = SystemClock.elapsedRealtime()
        if (now < renewAt) return
        renewAt = now + WAKE_MS / 2
        lock?.acquire(WAKE_MS)
    }

    /** 在主线程调用。[abandon] 在没有开始时清理密码和刚建好的空文件。 */
    private fun begin(context: Context, first: Int, abandon: () -> Unit, work: ((Int) -> Unit) -> RecordsMoveNote) {
        if (busy) return abandon()
        // 选文件和输密码期间，可能已经从下拉开关或主页开始了同步。
        if (SyncService.snapshot.running) {
            abandon()
            return report(RecordsMoveNote(R.string.records_move_stop_first, true))
        }
        step = first
        report(null)
        context.getSystemService(NotificationManager::class.java).cancel(RecordsMoveService.RESULT)
        lock = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:records")
            .apply { setReferenceCounted(false) }
        renewAt = 0L
        keepAwake()
        // 前台服务防止系统在切到后台后结束应用。个别情况下系统不允许启动，任务仍会照常进行。
        try { context.startForegroundService(Intent(context, RecordsMoveService::class.java)) } catch (_: IllegalStateException) { }
        worker.execute {
            val result = try {
                work { next -> main.post { step = next; listener?.invoke(); RecordsMoveService.update() } }
            } catch (_: RecordsTooNew) { RecordsMoveNote(R.string.records_move_too_new, true)
            } catch (_: RecordsFileRejected) { RecordsMoveNote(R.string.records_move_rejected, true)
            } catch (_: FileNotFoundException) { RecordsMoveNote(R.string.records_move_file, true)
            } catch (_: SecurityException) { RecordsMoveNote(R.string.records_move_file, true)
            } catch (_: IOException) { RecordsMoveNote(R.string.records_move_file, true)
            } catch (_: SQLiteException) { RecordsMoveNote(R.string.records_move_database, true)
            } catch (_: Exception) { RecordsMoveNote(R.string.records_move_failed, true)
            } catch (_: OutOfMemoryError) { RecordsMoveNote(R.string.records_move_failed, true) }
            main.post {
                step = null
                lock?.release()
                lock = null
                RecordsMoveService.update()
                if (listener == null) RecordsMoveService.announce(context, result)
                report(result)
            }
        }
    }

    fun export(context: Context, target: Uri, password: CharArray) {
        val app = context.applicationContext
        val key = RecordsKey(password)
        password.fill('\u0000')
        fun discard() { try { DocumentsContract.deleteDocument(app.contentResolver, target) } catch (_: Exception) { } }
        begin(app, R.string.records_move_exporting, { key.clear(); discard() }) { show ->
            var kept = false
            try {
                // 只看得到部分照片时，导出的记录会缺一大半，新手机会把它们全部重发。
                if (!MainActivity.hasFullMediaAccess(app)) return@begin RecordsMoveNote(R.string.records_move_need_photos, true)
                val gallery = GalleryScanner(app).scan(CancellationSignal()) { }.items
                val summary = SyncDbHelper(app).use { db ->
                    RecordsMove(db, ::keepAwake).export(gallery, app.contentResolver.openOutputStream(target, "wt") ?: throw FileNotFoundException(), key)
                }
                show(R.string.records_move_checking)
                // 有些网盘会悄悄截断文件，写完立即读回来核对。
                val saved = SyncDbHelper(app).use { db -> RecordsMove(db, ::keepAwake).inspect(open(app, target), key) }
                if (saved != summary) throw RecordsFileRejected("保存的内容不一致")
                if (summary == RecordsSummary()) return@begin RecordsMoveNote(R.string.records_move_nothing, true)
                kept = true
                RecordsMoveNote(R.string.records_move_exported, false, summary.media, summary.cloud, summary.recordings, name(app, target))
            } finally {
                key.clear()
                if (!kept) discard()
            }
        }
    }

    fun import(context: Context, source: Uri, password: CharArray) {
        val app = context.applicationContext
        val key = RecordsKey(password)
        password.fill('\u0000')
        begin(app, R.string.records_move_checking, key::clear) { show ->
            try {
                SyncDbHelper(app).use { db ->
                    val move = RecordsMove(db, ::keepAwake)
                    val summary = move.import(app.cacheDir, { open(app, source) }, key) {
                        show(R.string.records_move_importing)
                    }
                    if (!MainActivity.hasFullMediaAccess(app))
                        return@begin RecordsMoveNote(R.string.records_move_imported_only, false, summary.media, summary.cloud)
                    show(R.string.records_move_matching)
                    val matched = try {
                        val items = GalleryScanner(app).scan(CancellationSignal()) { }.items
                        db.adoptCarried(items.asSequence()) { carriedCrc(app, it, ::keepAwake) }
                        // 显示总数而不是这次新认出的数量，重复导入时才不会误以为没有认出来。
                        val done = db.getDoneRecords()
                        items.count { done[it.id] == "ok" }
                    } catch (_: RuntimeException) {
                        // 相册暂时读不了也不影响已导入的记录，补传时会再认一次。
                        return@begin RecordsMoveNote(R.string.records_move_imported_only, false, summary.media, summary.cloud)
                    }
                    RecordsMoveNote(R.string.records_move_imported, false, summary.media, matched, summary.cloud)
                }
            } finally { key.clear() }
        }
    }

    /** 完整读取相册要用的权限，和主页开始同步时申请的一致。 */
    val photoPermissions: Array<String> get() = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private const val WAKE_MS = 20 * 60_000L

    private fun open(context: Context, uri: Uri) = context.contentResolver.openInputStream(uri)?.buffered(64 * 1024) ?: throw FileNotFoundException()

    private fun name(context: Context, uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: RuntimeException) { null } ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')
}

/** 只负责在导出、导入期间保持应用运行并显示进度，工作由 [RecordsMoveJob] 完成。 */
class RecordsMoveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        SyncContinuity.ensureSyncNotificationChannel(this)
        // 任务可能在服务启动前就已完成，也要先登记为前台再停止，否则系统会判为异常。
        startForeground(PROGRESS, notice(this, RecordsMoveJob.step ?: R.string.records_move_checking, true))
        if (!RecordsMoveJob.busy) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    internal companion object {
        private const val PROGRESS = 1004
        const val RESULT = 1005
        private var current: RecordsMoveService? = null

        private fun notice(context: Context, text: Int, ongoing: Boolean, vararg args: Any): Notification {
            val localized = AppLanguage.localized(context)
            val message = localized.getString(text, *args)
            return NotificationCompat.Builder(context, SyncService.CHANNEL).setSilent(true).setOngoing(ongoing).setAutoCancel(!ongoing)
                .setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(localized.getString(R.string.records_move_title))
                .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(PendingIntent.getActivity(context, 8, Intent(context, RecordsMoveActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE)).build()
        }

        /** 主线程调用：刷新进度，任务结束时停止服务。 */
        fun update() {
            val service = current ?: return
            val step = RecordsMoveJob.step ?: return service.stopSelf()
            service.getSystemService(NotificationManager::class.java).notify(PROGRESS, notice(service, step, true))
        }

        /** 用户已经离开页面时，用通知告诉结果。 */
        fun announce(context: Context, result: RecordsMoveNote) {
            SyncContinuity.ensureSyncNotificationChannel(context)
            context.getSystemService(NotificationManager::class.java).notify(RESULT, notice(context, result.text, false, *result.args))
        }
    }
}
