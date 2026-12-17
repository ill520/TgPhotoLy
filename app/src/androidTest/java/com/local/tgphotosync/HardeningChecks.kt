package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.view.WindowManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 安全加固离线检查（思路来自公开库 3 号修改请求）：Telegram 限流等待设上限；
 * 令牌读取区分「读到 / 确实为空 / 暂时不可用」；含密钥的页面禁止截屏。
 */
internal fun checkHardening(test: Instrumentation, output: Bundle) {
    // ---- 限流等待：缺失按 15 秒，最少 1 秒，最多 1 小时 ----
    check(clampRetryAfter(null) == 15 && clampRetryAfter(0) == 1 && clampRetryAfter(-5) == 1)
    check(clampRetryAfter(30) == 30 && clampRetryAfter(3_600) == 3_600)
    check(clampRetryAfter(86_400) == MAX_SERVER_WAIT_SECONDS && clampRetryAfter(Int.MAX_VALUE) == MAX_SERVER_WAIT_SECONDS)
    output.putString("rate_wait_cap", "PASS: retry_after 缺失按 15 秒，限制在 1 秒到 1 小时之间")

    // ---- 令牌读取的三种结果 ----
    val plain = BotTokenVault.OpenResult.Plain("123456:LegacyPlainFixture")
    check(BotTokenVault.openDetailed(null) == BotTokenVault.OpenResult.Empty)
    check(BotTokenVault.openDetailed("") == BotTokenVault.OpenResult.Empty)
    check(BotTokenVault.openDetailed("123456:LegacyPlainFixture") == plain) { "旧版明文应原样读出" }
    val fixture = "123456:VaultStateFixture"
    val sealed = BotTokenVault.seal(fixture)
    check(BotTokenVault.openDetailed(sealed) == BotTokenVault.OpenResult.Plain(fixture))
    check(BotTokenVault.openDetailed("tgv1:AAAA") == BotTokenVault.OpenResult.Empty) { "过短的密文应按未设置处理" }
    check(BotTokenVault.openDetailed("tgv1:@@@@ 非法") == BotTokenVault.OpenResult.Empty) { "无法解码的密文应按未设置处理" }
    val raw = Base64.decode(sealed.removePrefix("tgv1:"), Base64.NO_WRAP)
    raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
    val tampered = "tgv1:" + Base64.encodeToString(raw, Base64.NO_WRAP)
    val tamperedResult = BotTokenVault.openDetailed(tampered)
    check(tamperedResult == BotTokenVault.OpenResult.Empty) { "被改动的密文应判为永久失效，实际：$tamperedResult" }
    check(BotTokenVault.open(tampered) == "" && BotTokenVault.open(sealed) == fixture)
    output.putString("token_vault_states", "PASS: 明文、密文、空值、过短、无法解码、被改动六种情况分类正确")

    // ---- 含密钥的页面禁止截屏：页面创建完成时窗口已带防截屏标记 ----
    val app = test.targetContext.applicationContext as Application
    val screens = listOf(TdlibActivity::class.java, ClashProxyActivity::class.java, SecondRouteActivity::class.java)
    val names = screens.map { it.simpleName }.toSet()
    val seen = ConcurrentHashMap<String, Boolean>()
    val created = CountDownLatch(screens.size)
    val watcher = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
            val name = activity.javaClass.simpleName
            if (name !in names || seen.containsKey(name)) return
            seen[name] = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            activity.finish()
            created.countDown()
        }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
    app.registerActivityLifecycleCallbacks(watcher)
    try {
        for (screen in screens) app.startActivity(Intent(app, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        check(created.await(20, TimeUnit.SECONDS)) { "页面没有全部打开：$seen" }
        test.waitForIdleSync()
    } finally {
        app.unregisterActivityLifecycleCallbacks(watcher)
    }
    check(seen.keys == names && seen.values.all { it }) { "有页面没有禁止截屏：$seen" }
    output.putString("sensitive_screens_secure", "PASS: 增强通道、内置代理、第二转发方向三个页面都禁止截屏")
}
