package com.local.tgphotosync

import android.app.Activity
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.widget.Button
import android.widget.TextView
import androidx.core.view.isVisible
import java.text.NumberFormat

internal fun TextView.updateText(value: String) {
    if (text.toString() != value) text = value
}

/** 主页同步控件与补传提示。会话控制、计数读取和星空场景的生命周期仍由页面负责。 */
internal class HomeSyncViews(private val activity: Activity, private val numberFormat: NumberFormat) {
    val realtimeButton = activity.findViewById<Button>(R.id.btnOverviewRealtime)
    val sessionCounts = activity.findViewById<TextView>(R.id.tvHomeSessionCounts)
    private val indicator = activity.findViewById<SyncStatusIndicator>(R.id.homeSyncIndicator)
    private val homeSchedule = activity.findViewById<TextView>(R.id.homeGallerySchedule)
    private val historySchedule = activity.findViewById<TextView>(R.id.historyGallerySchedule)

    init {
        // 首次收到会话状态前不显示共用指示器默认的暂停图标，也不占用计数行。
        indicator.isVisible = false
        sessionCounts.isVisible = false
    }

    fun renderButton(elapsed: Long?, mode: SyncMode?, enabled: Boolean, starry: Boolean) {
        realtimeButton.isEnabled = enabled
        realtimeButton.isActivated = elapsed != null
        val showSpinner = elapsed != null && !starry
        indicator.isVisible = showSpinner
        indicator.setRunning(showSpinner)
        if (elapsed == null) {
            realtimeButton.updateText(activity.getString(R.string.overview_realtime_start))
            return
        }
        // 第二行用小一号字显示本次已开启时长，星空时钟也从这行读取时间。
        val label = activity.getString(if (mode == SyncMode.COMBINED) R.string.overview_pause_live
            else R.string.overview_realtime_pause)
        val text = label + "\n" + activity.getString(R.string.overview_realtime_elapsed,
            elapsed / 3_600, elapsed / 60 % 60, elapsed % 60)
        if (!text.contentEquals(realtimeButton.text)) {
            realtimeButton.text = SpannableString(text).apply {
                setSpan(RelativeSizeSpan(0.8f), label.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    fun renderCounts(value: HomeSessionCounts.Totals, previous: Boolean) {
        val label = if (previous) R.string.flight_previous else R.string.home_session_counts
        val text = activity.getString(label, numberFormat.format(value.photos), numberFormat.format(value.videos))
        if (sessionCounts.text.toString() != text) sessionCounts.text = StarryDecor.highlightNumbers(activity, text)
    }

    fun renderSchedule(state: SyncSnapshot, historySession: Boolean, onHome: Boolean) {
        val schedule = if (onHome) homeSchedule else historySchedule
        schedule.isVisible = historySession
        if (!historySession) return
        // 主页只代表窗口 1，不能把窗口 2 单独运行显示成主页实时同步已开启。
        val combined = state.mode == SyncMode.COMBINED && (!onHome || state.realtimeStartedAtElapsedMs != null)
        schedule.updateText(buildList {
            add(activity.getString(R.string.overview_history_running))
            if (combined) {
                val count = state.historyWaitingLiveCount
                add(if (count < 0) activity.getString(R.string.overview_history_live_checking)
                    else activity.getString(R.string.overview_history_live_waiting, count))
                add(activity.getString(R.string.sync_notice_waiting_history))
                if (onHome) add(activity.getString(R.string.overview_pause_live_hint))
            }
            if (!onHome) add(activity.getString(R.string.overview_pause_history_hint))
        }.joinToString("\n"))
    }
}
