package com.local.tgphotosync

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import java.io.File
import java.io.IOException

internal val editionSecretScreens: List<Class<out Activity>> = emptyList()

/** 简洁版专用场景：不带代理和增强通道，从专业版换过来时设置不丢，也不会悄悄改成直连。 */
internal fun checkEdition(scenario: String?, test: Instrumentation, output: Bundle): Boolean {
    if (scenario != "lite-edition") return false
    val app = test.targetContext
    val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_ACTIVITIES)
    check(info.activities.orEmpty().none { it.name.endsWith("ClashProxyActivity") || it.name.endsWith("TdlibActivity") })
    check(File(app.applicationInfo.nativeLibraryDir).list().orEmpty().isEmpty()) { "简洁版不应带原生库" }
    check(!EnhancedArchive.current.ready(app))
    output.putString("lite_contents", "PASS: 没有原生库和两个专业版页面")

    // 模拟从专业版换过来：之前选了只走内置代理。
    val settings = TelegramRouteSettings(app)
    settings.saveBuiltin(TelegramRouteMode.NODE_ONLY)
    val failure = try {
        TelegramRouteTransport(app).connect("123456:LiteFixture", "getMe")
        null
    } catch (error: TelegramRouteFailure) { error }
    check(failure?.attempts == listOf(TelegramRoute.NODE)) { "只走节点时不能改走直连：${failure?.attempts}" }
    check(failure?.underlying is IOException && "简洁版" in failure.underlying.message.orEmpty())
    check(settings.nodeKind() == TelegramNodeKind.BUILTIN && settings.read().mode == TelegramRouteMode.NODE_ONLY)
    output.putString("lite_keeps_route_choice", "PASS: 保留原来的选择并报告失败，不会改成直连")

    AdvancedToolsGate::class.java.getDeclaredField("enabled").apply { isAccessible = true }.setBoolean(AdvancedToolsGate, true)
    val page = test.startActivitySync(Intent(app, TelegramNetworkActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as TelegramNetworkActivity
    try {
        test.runOnMainSync {
            fun view(id: Int) = page.findViewById<View>(id)
            check(view(R.id.networkNodeKind).visibility == View.GONE && view(R.id.btnNetworkTdlib).visibility == View.GONE)
            check(!view(R.id.networkBuiltinFields).isShown && view(R.id.networkHttpFields).visibility == View.VISIBLE)
            val notice = page.findViewById<TextView>(R.id.networkSaveFeedback)
            check(notice.visibility == View.VISIBLE && notice.text.contains(page.getString(R.string.network_builtin_not_included)))
            page.findViewById<RadioGroup>(R.id.networkModes).check(R.id.networkNodeFirst)
            page.findViewById<EditText>(R.id.networkNodeHost).setText("192.0.2.8")
            page.findViewById<EditText>(R.id.networkNodePort).setText("8080")
            view(R.id.btnNetworkSave).performClick()
        }
        check(settings.nodeKind() == TelegramNodeKind.HTTP)
        check(settings.read() == TelegramRouteConfig(TelegramRouteMode.NODE_FIRST, "192.0.2.8", 8080))
    } finally {
        test.runOnMainSync {
            AdvancedToolsGate.lock()
            page.finish()
        }
    }
    output.putString("lite_network_page", "PASS: 只显示 HTTP 代理，说明原设置不可用，可以改用 HTTP 代理")
    return true
}
