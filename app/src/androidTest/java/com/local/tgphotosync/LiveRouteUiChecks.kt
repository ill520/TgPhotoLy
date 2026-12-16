package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.net.URL
import java.net.URLStreamHandler
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

internal fun checkLiveRouteUi(test: Instrumentation, output: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(app.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(!SyncService.snapshot.running)
    check(ForwardingRoutes.botToken(app).isEmpty()) { "请在干净的备用模拟器运行双窗口界面测试" }

    val botId = 700113609
    val token = "$botId:OfflineLiveWindowFixture"
    // 窗口 2（第二转发方向）用独立机器人，机器人编号与主令牌不同。
    val secondBotId = 700113610
    val secondToken = "$secondBotId:OfflineSecondWindowFixture"
    val firstTarget = "-1000000073601"
    val secondTarget = "-1000000073602"
    val first = LiveRouteSlot.FIRST
    val second = LiveRouteSlot.SECOND
    check(ForwardingRoutes.saveBotToken(app, token, history = false))
    val usedBots = installLiveTargetFixture(firstTarget, secondTarget)

    val activity = AtomicReference<Activity>()
    val observer = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { activity.set(a) }
        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    }
    fun onMain(block: () -> Unit) {
        var result = Result.success(Unit)
        test.runOnMainSync { result = runCatching(block) }
        result.getOrThrow()
    }
    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            var passed = false
            onMain { passed = condition() }
            if (passed) return
            Thread.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("等待界面超时 $label")
    }
    fun card(slot: LiveRouteSlot): View = activity.get().findViewById(
        if (slot == first) R.id.realtimeTargetCard else R.id.secondRealtimeTargetCard
    )
    fun input(slot: LiveRouteSlot): EditText = card(slot).findViewById(
        if (slot == first) R.id.etHomeRealtimeTarget else R.id.etSecondRealtimeTarget
    )
    fun click(id: Int, parent: View? = null) =
        check((parent ?: activity.get().window.decorView).findViewById<View>(id).performClick())
    fun visibleText(label: String): List<TextView> = WindowInspector.getGlobalWindowViews().flatMap { root ->
        val nodes = arrayListOf<View>()
        root.findViewsWithText(nodes, label, View.FIND_VIEWS_WITH_TEXT)
        nodes.filterIsInstance<TextView>().filter { it.isShown && it.text.toString() == label }
    }
    fun targetReviewMessage(): String = WindowInspector.getGlobalWindowViews().asSequence()
        .mapNotNull { it.findViewById<TextView>(android.R.id.message) }
        .first { it.isShown }.text.toString()
    fun clickDialog(label: Int) {
        val text = app.getString(label)
        await(text) { visibleText(text).any { it is Button && it.id == android.R.id.button1 } }
        onMain { check(visibleText(text).first { it.id == android.R.id.button1 }.performClick()) }
        test.waitForIdleSync()
    }
    fun verify(slot: LiveRouteSlot, address: String) {
        usedBots.clear()
        onMain {
            input(slot).setText(address)
            click(if (slot == first) R.id.btnHomeRealtimeTarget else R.id.btnSecondRealtimeTarget, card(slot))
        }
        val label = app.getString(if (slot == first) R.string.live_route_first else R.string.live_route_second)
        val heading = app.getString(R.string.live_route_review_title, label)
        await(heading) { visibleText(heading).isNotEmpty() }
        // 每个窗口只能用自己的机器人核验：窗口 1 用主令牌，窗口 2 用独立令牌。
        check(usedBots.isNotEmpty() && usedBots.all { it == if (slot == first) botId else secondBotId })
    }

    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("主页") { activity.get()?.findViewById<View>(R.id.homeScreen)?.isShown == true }
        onMain { click(R.id.btnHomeLiveRouteSettings) }
        verify(first, firstTarget)
        onMain {
            val details = targetReviewMessage()
            check("离线测试窗口" in details && "73601" !in details && "3601" in details && "t.me/" !in details)
            val person = app.forwardingTargetDetails(RealtimeTarget(701234L, RealtimeTargetKind.PERSON, "测试联系人", null))
            check("测试联系人" in person && "701234" !in person && "t.me/" !in person)
        }
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app).target == firstTarget)
        check(RealtimeSyncSettings.load(app).targetTitle == "离线测试窗口")
        check(RealtimeSyncSettings.load(app, second).target == null)
        check(LiveForwardRoutes.photoRoutes(app).targets == setOf(firstTarget))
        // 常规设置页只显示窗口 1：窗口 2 的卡片与名称都不出现。
        onMain {
            check(activity.get().findViewById<View>(R.id.secondRealtimeTargetCard) == null)
            check(visibleText(app.getString(R.string.live_route_second)).isEmpty())
        }
        output.putString("window_a_only", "PASS")

        // 窗口 2 只能经「设置 → 高级功能（确认）→ 第二转发方向」进入。
        onMain { click(R.id.navSettings) }
        await("设置页") { activity.get().findViewById<View>(R.id.settingsScreen)?.isShown == true }
        onMain { click(R.id.btnSettingsAdvanced) }
        clickDialog(R.string.dev_gate_confirm)
        await("高级功能页") { activity.get().findViewById<View>(R.id.advancedSettingsScreen)?.isShown == true }
        onMain { click(R.id.btnAdvancedSecondRoute) }
        await("第二转发方向页") { activity.get() is SecondRouteActivity && activity.get().hasWindowFocus() }

        // 未保存独立令牌前，窗口 2 不能核验频道，也不会发出任何核验请求。
        usedBots.clear()
        onMain {
            check(ForwardingRoutes.secondBotToken(app).isEmpty())
            check(!activity.get().findViewById<View>(R.id.btnSecondTokenClear).isShown)
            activity.get().findViewById<EditText>(R.id.etSecondToken).setText(secondToken)
            input(second).setText(secondTarget)
            click(R.id.btnSecondRealtimeTarget, card(second))
            val status = card(second).findViewById<TextView>(R.id.tvSecondRealtimeTargetStatus)
            check(status.text.toString() == app.getString(R.string.second_route_save_token_first))
            check(usedBots.isEmpty())
            click(R.id.btnSecondTokenSave)
        }
        await("独立令牌已保存") {
            ForwardingRoutes.secondBotToken(app) == secondToken &&
                activity.get().findViewById<EditText>(R.id.etSecondToken).text.isEmpty() &&
                activity.get().findViewById<View>(R.id.btnSecondTokenClear).isShown
        }
        // 主令牌不受影响。
        check(ForwardingRoutes.botToken(app) == token)

        onMain {
            click(R.id.btnLiveRouteSources, card(second))
            click(R.id.cbRealtimeSourceScreenshot, card(second))
            input(second).setText(secondTarget)
        }
        check(LiveForwardRoutes.photoSources(app, second) == setOf(PhotoOrigin.SCREENSHOT))

        val before = activity.get()
        onMain { before.recreate() }
        await("保留第二窗口来源与草稿") {
            activity.get() !== before && activity.get() is SecondRouteActivity && card(second).isShown &&
                input(second).text.toString() == secondTarget &&
                card(second).findViewById<CheckBox>(R.id.cbRealtimeSourceScreenshot).let { it.isShown && it.isChecked }
        }
        verify(second, secondTarget)
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == secondTarget)
        check(LiveForwardRoutes.photoTargets(app, PhotoOrigin.SCREENSHOT, 2026) == listOf(firstTarget, secondTarget))
        check(LiveForwardRoutes.photoRoutes(app).tokenFor(secondTarget) == secondToken)
        output.putString("window_b_sources_recreation_and_draft_guard", "PASS")

        verify(second, "@window_fixture")
        onMain { check("t.me/window_fixture" in targetReviewMessage() && firstTarget !in targetReviewMessage()) }
        check(LiveForwardRoutes.setPhotoSources(app, first, setOf(PhotoOrigin.SCREENSHOT)))
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == secondTarget)
        onMain {
            val status = card(second).findViewById<TextView>(R.id.tvSecondRealtimeTargetStatus)
            check(status.text.toString() == app.getString(R.string.realtime_check_stale))
        }
        verify(second, "@window_fixture")
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == firstTarget)
        check(LiveForwardRoutes.photoTargets(app, PhotoOrigin.SCREENSHOT, 2026) == listOf(firstTarget))
        check(RealtimeSyncSettings.setTarget(app, null, slot = first))
        check(RealtimeSyncSettings.load(app, first).target == null)
        check(LiveForwardRoutes.photoRoutes(app).targets == setOf(firstTarget))
        output.putString("window_b_only_and_numeric_dedup", "PASS")

        // 核验期间独立令牌被更换：保存必须作废（窗口 2 看自己的令牌版本号）。
        verify(second, secondTarget)
        check(ForwardingRoutes.saveSecondBotToken(app, "$secondBotId:OfflineSecondWindowRotated"))
        check(ForwardingRoutes.saveSecondBotToken(app, secondToken))
        clickDialog(R.string.realtime_save_target)
        check(RealtimeSyncSettings.load(app, second).target == firstTarget)
        output.putString("target_review_stale_revision", "PASS")
        output.putString("friendly_target_labels_and_private_id_preserved", "PASS")

        // 退出高级功能后，第二转发方向页面直接拒绝打开。
        onMain { AdvancedToolsGate.lock() }
        val locked = AtomicReference<Activity>()
        val monitor = test.addMonitor(SecondRouteActivity::class.java.name, null, false)
        try {
            app.startActivity(SecondRouteActivity.intent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            locked.set(test.waitForMonitorWithTimeout(monitor, 10_000))
        } finally {
            test.removeMonitor(monitor)
        }
        await("未解锁时第二转发方向页自动关闭") { locked.get()?.let { it.isFinishing || it.isDestroyed } == true }
        output.putString("second_route_hidden_and_gated", "PASS")
    } finally {
        test.finishPreviewTask(activity.get())
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}

/** 离线核验替身：记录每次请求使用的机器人编号，以便确认两个窗口各用各的令牌。 */
private fun installLiveTargetFixture(firstTarget: String, secondTarget: String): MutableList<Int> {
    val usedBots = java.util.Collections.synchronizedList(mutableListOf<Int>())
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL) = error("目标核验需要显式指定线路")
            override fun openConnection(url: URL, proxy: Proxy): HttpsURLConnection {
                check(url.host == "api.telegram.org" && proxy == Proxy.NO_PROXY)
                val method = url.path.substringAfterLast('/')
                val botId = url.path.substringAfter("/bot").substringBefore(':').toInt()
                usedBots += botId
                return object : HttpsURLConnection(url) {
                    private val body = ByteArrayOutputStream()
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "offline-test"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream() = body
                    override fun getResponseCode() = HTTP_OK
                    override fun getInputStream() = when (method) {
                        "getChat" -> {
                            val requested = JSONObject(body.toString("UTF-8")).getString("chat_id")
                            val id = if (requested == "@window_fixture") firstTarget else requested
                            check(id in listOf(firstTarget, secondTarget))
                            val chat = JSONObject().put("id", id.toLong()).put("type", "channel")
                                .put("title", "离线测试窗口")
                            if (requested == "@window_fixture") chat.put("username", "window_fixture")
                            JSONObject().put("ok", true).put("result", chat).toString()
                        }
                        "getMe" -> """{"ok":true,"result":{"id":$botId,"is_bot":true}}"""
                        "getChatMember" ->
                            """{"ok":true,"result":{"status":"administrator","can_post_messages":true,"user":{"id":$botId,"is_bot":true}}}"""
                        else -> error("收到非核验请求 $method")
                    }.byteInputStream()
                }
            }
        }
    }
    return usedBots
}
