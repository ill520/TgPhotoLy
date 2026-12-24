package com.local.tgphotosync

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/** 主页「实时同步」按钮对应的开关，供下拉快捷开关共用。没有界面可以提示时，条件不齐就交给主页处理。 */
internal object LiveSyncSwitch {
    /** 与主页按钮一致：只看第一转发方向，历史补传和第二方向单独运行时不算开启。 */
    fun running(context: Context): Boolean = SyncService.snapshot.let {
        it.running && it.mode != SyncMode.HISTORY_ONLY && RealtimeSyncSettings.load(context).enabled
    }

    /** 主页点开始前会逐项核对，任何一项不满足都需要用户到应用里处理。会读取密钥和文件，须在后台调用。 */
    fun ready(context: Context): Boolean {
        if (!MainActivity.hasFullMediaAccess(context) || !SyncContinuity.canShowSyncNotification(context)) return false
        val access = GalleryAttachmentAccess.current(context)
        if (access.original && !access.locationGranted) return false
        return try {
            SyncRulesStore.load(context)
            ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
            // 已有方向核验过期时不能借第二方向放行，这里只认第一方向自己的结果。
            LiveForwardRoutes.photoRoutes(context).hasFirstRoute &&
                LiveForwardRoutes.photoSources(context, LiveRouteSlot.FIRST).isNotEmpty() &&
                SyncContinuity.historyResumeIssue(context) == null &&
                RealtimeSyncSettings.activeConfig(context).token.isNotEmpty()
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    /** 后台部分：核对条件，并为主页的「本次已同步」重新计数。 */
    fun prepare(context: Context): Boolean =
        ready(context) && runCatching { HomeSessionCounts(context).begin() }.isSuccess

    /** 主线程部分：开始同步。系统不允许此刻启动后台服务，或设置保存失败时返回假。 */
    fun launch(context: Context): Boolean {
        if (running(context)) return true
        val before = RealtimeSyncSettings.load(context).enabled
        if (!RealtimeSyncSettings.setEnabled(context, true)) return false
        // 第二方向正在单独运行时，保存开关后服务会自行接上第一方向。
        if (SyncService.realtimeSessionActive) return true
        return try {
            ContextCompat.startForegroundService(context,
                Intent(context, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME))
            true
        } catch (error: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= 31 && error !is ForegroundServiceStartNotAllowedException) throw error
            if (!before) RealtimeSyncSettings.setEnabled(context, false)
            false
        }
    }

    fun stop(context: Context): Boolean {
        if (!RealtimeSyncSettings.setEnabled(context, false)) return false
        SyncService.pauseRealtime(context)
        return true
    }

    @Volatile private var askedAt = 0L

    /** 快捷开关没能直接开始，打开主页后接着走主页的开始流程，由主页说明缺什么。只在本进程内传递，其他应用无法触发。 */
    fun continueAtHome() { askedAt = SystemClock.elapsedRealtime() }

    fun takeHomeRequest(): Boolean {
        val asked = askedAt
        askedAt = 0L
        return asked != 0L && SystemClock.elapsedRealtime() - asked < 2 * 60_000L
    }
}

/** 系统下拉栏里的快捷开关。点一下开始或暂停实时同步，不显示令牌、接收方和文件名。 */
class SyncTileService : TileService() {
    private val main = Handler(Looper.getMainLooper())
    private var busy = false
    // 服务从收到指令到真正运行有短暂间隔，期间显示「正在切换」，免得看起来像没点上。
    private var startingUntil = 0L
    // 面板展开期间每秒核对一次，服务启动、断网或等待 Wi-Fi 都能及时反映。
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 1_000L)
        }
    }

    override fun onStartListening() {
        main.removeCallbacks(refresh)
        refresh.run()
    }

    override fun onStopListening() = main.removeCallbacks(refresh)

    override fun onDestroy() {
        main.removeCallbacks(refresh)
        super.onDestroy()
    }

    override fun onClick() {
        // 手机锁着时先解锁，免得别人拿到手机就能停掉备份。
        if (isLocked) unlockAndRun(::toggle) else toggle()
    }

    private fun toggle() {
        if (busy) return
        busy = true
        render()
        val app = applicationContext
        if (LiveSyncSwitch.running(app)) {
            val stopped = LiveSyncSwitch.stop(app)
            startingUntil = 0L
            busy = false
            render()
            if (!stopped) openHome()
            return
        }
        worker.execute {
            // 核对要读取密钥和同步记录，放在后台；启动服务和界面操作回到主线程。
            val prepared = try { LiveSyncSwitch.prepare(app) } catch (_: RuntimeException) { false }
            main.post {
                val started = prepared && LiveSyncSwitch.launch(app)
                busy = false
                if (started) startingUntil = SystemClock.elapsedRealtime() + 3_000L
                render()
                if (!started) {
                    LiveSyncSwitch.continueAtHome()
                    openHome()
                }
            }
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val text = AppLanguage.localized(this)
        val on = LiveSyncSwitch.running(applicationContext)
        val snapshot = SyncService.snapshot
        val state = when {
            busy || !on && SystemClock.elapsedRealtime() < startingUntil -> R.string.tile_working
            !on -> R.string.tile_off
            snapshot.waitsForWifi -> R.string.tile_wait_wifi
            snapshot.connectionWait != null -> R.string.tile_wait_network
            else -> R.string.tile_on
        }
        tile.label = text.getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_starry_send)
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val status = text.getString(state)
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = status
        tile.contentDescription = "${tile.label}，$status"
        tile.updateTile()
    }

    /** 缺少权限、令牌或接收方时打开主页，由主页说明缺什么。 */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openHome() {
        val home = Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_HOME, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 60, home,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else startActivityAndCollapse(home)
    }

    internal companion object {
        private val worker = Executors.newSingleThreadExecutor()

        /** 引导用户把开关放进下拉栏。Android 13 起由系统弹窗一键添加，更早的版本只能手动拖。 */
        fun offer(activity: Activity) {
            fun manual() {
                AlertDialog.Builder(activity).setTitle(R.string.tile_add).setMessage(R.string.tile_add_manual)
                    .setPositiveButton(R.string.start_guard_understood, null).show()
            }
            if (Build.VERSION.SDK_INT < 33) return manual()
            activity.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(activity, SyncTileService::class.java), activity.getString(R.string.tile_label),
                Icon.createWithResource(activity, R.drawable.ic_starry_send), activity.mainExecutor
            ) { result ->
                if (activity.isFinishing || activity.isDestroyed) return@requestAddTileService
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        android.widget.Toast.makeText(activity, R.string.tile_added, android.widget.Toast.LENGTH_LONG).show()
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                    // 部分手机系统不支持一键添加，改为说明手动步骤。
                    else -> manual()
                }
            }
        }
    }
}
