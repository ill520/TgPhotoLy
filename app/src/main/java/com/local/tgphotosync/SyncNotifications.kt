package com.local.tgphotosync

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** 只构造通知。生命周期、发布时机和错误去重由服务控制。 */
internal fun Context.syncProgressNotice(text: String, mode: SyncMode?, count: Int): Notification {
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val pause = PendingIntent.getService(
        this, 2, Intent(this, SyncService::class.java).setAction(SyncService.ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE
    )
    // 只有同一接收方等待。锁屏公开版本不显示积压数或文件信息。
    val waitingForHistory = mode == SyncMode.COMBINED
    val realtimeOnly = mode == SyncMode.REALTIME_ONLY
    val endHistory = PendingIntent.getService(
        this, 3, Intent(this, SyncService::class.java).setAction(SyncService.ACTION_END_HISTORY_PRIORITY), PendingIntent.FLAG_IMMUTABLE
    )
    fun base() = NotificationCompat.Builder(this, SyncService.CHANNEL)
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
    val shown = RuntimeText.display(if (waitingForHistory) {
        val summary = if (count < 0) getString(R.string.overview_history_live_checking)
            else getString(R.string.overview_history_live_waiting, count)
        summary + "\n" + text
    } else text)
    return base().setContentText(shown).setStyle(NotificationCompat.BigTextStyle().bigText(shown))
        .setPublicVersion(publicNotice).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
}

internal fun Context.syncFailureNotice(
    scope: LogMediaScope, needsVerification: Boolean, rejectedToken: Boolean, targetRejected: Boolean
): Notification {
    val intent = Intent(this, MainActivity::class.java)
        .putExtra(SyncService.EXTRA_REJECTED_TARGET, targetRejected)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(SyncService.EXTRA_SHOW_LOG, true)
        .putExtra(SyncService.EXTRA_LOG_SCOPE, scope.name)
        .putExtra(SyncService.EXTRA_LOG_PENDING, needsVerification)
        .putExtra(SyncService.EXTRA_REJECTED_TOKEN, rejectedToken)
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
    fun base() = NotificationCompat.Builder(this, SyncService.CHANNEL)
        .setSilent(true)
        .setContentTitle(getString(title, getString(R.string.app_name)))
        .setContentText(getString(if (targetRejected) R.string.divider_target_rejected_notice
            else R.string.trace_notification_check_log))
        .setSmallIcon(android.R.drawable.stat_notify_error)
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .setContentIntent(open)
    return base().setVisibility(NotificationCompat.VISIBILITY_SECRET).build()
}
