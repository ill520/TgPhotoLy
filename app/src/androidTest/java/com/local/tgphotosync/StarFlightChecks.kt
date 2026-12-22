package com.local.tgphotosync

import android.app.Instrumentation
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView

/** 复用 home-sync-counts 的离线服务、合成媒体和原始计时断言。 */
internal class StarFlightChecks(private val test: Instrumentation, private val activity: MainActivity) {
    private lateinit var button: Button

    fun visitSettingsAndReturn() {
        val startedAt = checkNotNull(SyncService.snapshot.realtimeStartedAtElapsedMs)
        onMain {
            check(Appearance.current(activity) == Appearance.STARRY)
            button = activity.findViewById(R.id.btnOverviewRealtime)
            checkRunning()
            check(activity.findViewById<View>(R.id.navSettings).performClick())
        }
        onMain {
            check(activity.findViewById<View>(R.id.settingsScreen).isShown && !button.isShown)
            check(activity.findViewById<View>(R.id.navHome).performClick())
        }
        onMain {
            check(activity.findViewById<View>(R.id.homeScreen).isShown)
            checkRunning()
        }
        check(SyncService.snapshot.realtimeStartedAtElapsedMs == startedAt) { "切页重置了同步计时" }
    }

    fun focusBeforePause() = onMain {
        checkRunning()
        // ACTION_FOCUS 是输入焦点。读屏焦点单独核对节点动作，不依赖已安装 TalkBack。
        check(button.isFocused || button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_FOCUS, null))
        check(button.isFocused)
    }

    fun readyAfterPause() = onMain {
        button.isEnabled && button.text.toString() == activity.getString(R.string.overview_realtime_start)
    }

    fun checkPaused() = onMain {
        checkControl("继续")
        check(!button.isActivated)
        check(button.isFocused) { "暂停后主按钮失去输入焦点" }
    }

    fun checkResumed() = onMain { checkRunning() }

    private fun checkRunning() {
        checkControl("暂停")
        check(button.isActivated && button is FlightButton) { "运行中应使用星弧主按钮" }
        check(button.foreground == null) { "星弧主按钮不应叠加普通按钮高光" }
        val clock = activity.findViewById<TextView>(R.id.starFlightClock)
        val elapsed = button.text.toString().substringAfterLast(' ')
        check(clock.isShown && elapsed.matches(Regex("\\d{2}:\\d{2}:\\d{2}")) && clock.text.toString() == elapsed) {
            "星弧计时与主按钮不一致：${clock.text} / ${button.text}"
        }
    }

    private fun checkControl(action: String) {
        check(activity.findViewById<Button>(R.id.btnOverviewRealtime) === button)
        check(button.isShown && button.isEnabled && button.isImportantForAccessibility)
        val node = button.createAccessibilityNodeInfo()
        check(node.className == Button::class.java.name && node.isFocusable && node.isClickable)
        check(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK))
        check(node.isAccessibilityFocused ||
            node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS))
        check(button.contentDescription?.contains(action) == true && node.contentDescription?.contains(action) == true) {
            "星弧主按钮的读屏名称应包含「$action」"
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        test.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }
}
