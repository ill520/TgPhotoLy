package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * 新手向导：欢迎页（开始设置 / 一键跳过 / 返回键）、主页四步清单、跳过后从「使用说明」重新打开、老用户升级不弹欢迎页。
 * 只用离线模拟器和假令牌，不连网。
 */
internal fun checkOnboarding(test: Instrumentation, result: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(ForwardingRoutes.botToken(app).isEmpty()) { "请在清空数据的预览包上运行新手向导测试" }
    val resumed = AtomicReference<Activity?>()
    val observer = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { resumed.set(a) }
        override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    }
    fun onMain(block: () -> Unit) {
        var failure: Throwable? = null
        test.runOnMainSync { runCatching(block).onFailure { failure = it } }
        failure?.let { throw it }
    }
    fun await(label: String, condition: (Activity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15000
        do {
            var passed = false
            onMain { resumed.get()?.let { passed = !it.isDestroyed && condition(it) } }
            if (passed) return
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        error("等待界面超时：$label")
    }
    fun click(id: Int) = onMain {
        val view = checkNotNull(resumed.get()).findViewById<View>(id)
        check(view != null && view.isShown && view.isEnabled && view.performClick()) {
            "控件不可用：${app.resources.getResourceEntryName(id)}"
        }
    }
    fun clickRow(row: Int) = onMain {
        val view = checkNotNull(resumed.get()).findViewById<View>(row)
        check(view.isShown && view.performClick()) { "清单行不可点：${app.resources.getResourceEntryName(row)}" }
    }
    fun shown(activity: Activity, id: Int) = activity.findViewById<View>(id)?.isShown == true
    fun launchFresh() {
        resumed.get()?.let { old -> onMain { old.finish() } }
        test.waitForIdleSync()
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }
    fun awaitWelcome() = await("欢迎页") {
        it is MainActivity && shown(it, R.id.onboardingWelcome) && shown(it, R.id.btnWelcomeStart) &&
            shown(it, R.id.btnWelcomeSkip) && !shown(it, R.id.homeScreen) && !shown(it, R.id.mainBottomNav)
    }
    fun awaitChecklist() = await("主页新手清单") {
        it is MainActivity && !shown(it, R.id.onboardingWelcome) && shown(it, R.id.homeScreen) &&
            shown(it, R.id.homeSetupChecklist) && !shown(it, R.id.homeBackgroundWarning) &&
            !shown(it, R.id.homeBackgroundAccessCard) && shown(it, R.id.mainBottomNav)
    }
    fun awaitFirstScreenButton() = await("新手清单下的同步按钮完整可见") { activity ->
        val hero = activity.findViewById<View>(R.id.homeHeroArt) ?: return@await true
        val home = activity.findViewById<View>(R.id.homeScreen)
        val button = activity.findViewById<View>(R.id.btnOverviewRealtime)
        if (!hero.isLaidOut || home.scrollY != 0 || button.height == 0) return@await false
        val frame = Rect()
        val visible = Rect()
        if (!home.getGlobalVisibleRect(frame)) return@await false
        val buttonTop = IntArray(2)
        button.getLocationOnScreen(buttonTop)
        val remaining = frame.bottom - home.verticalFadingEdgeLength - buttonTop[1] - button.height
        val complete = button.getGlobalVisibleRect(visible) && visible.height() == button.height
        // 主页会在按钮下方多留 4dp。剩余空间不超过这段留白时插画应收起，按钮仍须完整可见。
        val reserve = (4 * activity.resources.displayMetrics.density).roundToInt()
        // 清单本身过高的小窗允许滚动；空间足够则必须同时看到插画与完整按钮。
        if (hero.height == 0) return@await remaining < 0 || (remaining <= reserve && complete)
        remaining >= 0 && complete
    }

    app.registerActivityLifecycleCallbacks(observer)
    try {
        // 1. 第一次打开：欢迎页盖住主页和底部导航；「开始设置」进入主页清单。
        Onboarding.set(app, Onboarding.State.NEW)
        launchFresh()
        awaitWelcome()
        onMain {
            val activity = checkNotNull(resumed.get())
            check(Appearance.current(activity) == Appearance.STARRY)
            val logo = activity.findViewById<android.widget.ImageView>(R.id.welcomeLogo)
            check(logo.isShown && logo.drawable != null && logo.width > logo.height)
        }
        click(R.id.btnWelcomeStart)
        awaitChecklist()
        awaitFirstScreenButton()
        check(Onboarding.state(app) == Onboarding.State.CHECKLIST) { "开始设置后状态应为清单" }
        onMain {
            val activity = checkNotNull(resumed.get())
            val tokenRow = activity.findViewById<View>(R.id.setupStepToken)
            val badge = tokenRow.findViewById<TextView>(R.id.setupStepBadge)
            check(tokenRow.isActivated && badge.text.toString() == "1") { "第一步（令牌）应标为下一步" }
            val progress = activity.findViewById<TextView>(R.id.setupProgressText).text.toString()
            check(progress.contains("/ 4")) { "清单进度文字异常：$progress" }
            check(activity.findViewById<View>(R.id.homeSetupChecklist).findViewById<TextView>(R.id.setupTitle)
                .text.toString() == app.getString(R.string.setup_title))
        }
        result.putString("onboarding_welcome", "PASS: 首次打开显示欢迎页、底部导航隐藏，点「开始设置」后主页显示四步清单并标出第一步")

        // 2. 点第一步跳到令牌页，返回后清单还在。
        clickRow(R.id.setupStepToken)
        await("令牌页") { it is MainActivity && shown(it, R.id.botTokenScreen) }
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitChecklist()
        result.putString("onboarding_checklist", "PASS: 点清单第一步打开机器人令牌页，返回主页后清单保留")

        // 3. 一键跳过：清单消失，主页恢复原有的状态卡；再从「使用说明」重新打开。
        click(R.id.btnSetupSkip)
        await("跳过清单") {
            it is MainActivity && !shown(it, R.id.homeSetupChecklist) &&
                (shown(it, R.id.homeBackgroundWarning) || shown(it, R.id.homeBackgroundAccessCard))
        }
        check(Onboarding.state(app) == Onboarding.State.SKIPPED) { "跳过后状态应为已跳过" }
        onMain {
            val home = checkNotNull(resumed.get()).findViewById<View>(R.id.homeScreen)
            home.scrollTo(0, home.height / 2)
        }
        click(R.id.navSettings)
        await("设置页") { it is MainActivity && shown(it, R.id.settingsScreen) }
        click(R.id.navHelp)
        await("使用说明入口") { it is MainActivity && shown(it, R.id.btnReopenSetup) }
        onMain { check(shown(checkNotNull(resumed.get()), R.id.guideHeroArt)) }
        click(R.id.btnUserGuide)
        await("星空令牌教程") {
            shown(it, R.id.starryTokenExample) && !shown(it, R.id.guideSaveIllustration)
        }
        click(R.id.btnNavigateUp)
        await("返回教程目录") { shown(it, R.id.btnDeveloperGuide) }
        click(R.id.btnDeveloperGuide)
        await("星空开发者说明") {
            shown(it, R.id.developerManualText) && it.findViewById<View>(R.id.developerGuideScreen).background == null
        }
        click(R.id.btnNavigateUp)
        await("返回新手清单入口") { shown(it, R.id.btnReopenSetup) }
        result.putString("starry_first_run_guides", "PASS: first launch, guides, token example and developer manual")
        click(R.id.btnReopenSetup)
        awaitChecklist()
        awaitFirstScreenButton()
        check(Onboarding.state(app) == Onboarding.State.CHECKLIST) { "重新打开后状态应为清单" }
        result.putString("onboarding_skip_reopen", "PASS: 清单一键跳过后主页恢复状态卡，可从「设置 → 使用说明 → 新手设置清单」重新打开")

        // 4. 欢迎页的「跳过」和返回键。
        Onboarding.set(app, Onboarding.State.NEW)
        launchFresh()
        awaitWelcome()
        click(R.id.btnWelcomeSkip)
        await("欢迎页跳过") {
            it is MainActivity && !shown(it, R.id.onboardingWelcome) && shown(it, R.id.homeScreen) &&
                !shown(it, R.id.homeSetupChecklist) && shown(it, R.id.mainBottomNav)
        }
        check(Onboarding.state(app) == Onboarding.State.SKIPPED)
        Onboarding.set(app, Onboarding.State.NEW)
        launchFresh()
        awaitWelcome()
        test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        awaitChecklist()
        check(Onboarding.state(app) == Onboarding.State.CHECKLIST) { "欢迎页按返回键应进入清单" }
        result.putString("onboarding_welcome_skip_back", "PASS: 欢迎页「跳过」直接进主页且不显示清单；按返回键进入清单而不是困在欢迎页")

        // 5. 老用户升级：已有令牌时不弹欢迎页，令牌那一步显示已完成。
        check(ForwardingRoutes.saveBotToken(app, "700113611:OfflineOnboardingFixture", history = false))
        Onboarding.set(app, Onboarding.State.NEW)
        launchFresh()
        awaitChecklist()
        check(Onboarding.state(app) == Onboarding.State.CHECKLIST) { "已有令牌、未设接收目标的老用户应直接看到清单" }
        onMain {
            val activity = checkNotNull(resumed.get())
            val tokenRow = activity.findViewById<View>(R.id.setupStepToken)
            val targetRow = activity.findViewById<View>(R.id.setupStepTarget)
            check(!tokenRow.isActivated && tokenRow.findViewById<TextView>(R.id.setupStepBadge).text.isEmpty()) {
                "已保存令牌时第一步应显示已完成"
            }
            check(targetRow.isActivated) { "已保存令牌时下一步应为接收目标" }
        }
        result.putString("onboarding_existing_user", "PASS: 已填令牌的老用户升级后不弹欢迎页，清单第一步显示已完成、下一步为接收目标")
    } finally {
        Onboarding.set(app, Onboarding.State.DONE)
        resumed.get()?.let { activity -> test.runOnMainSync { activity.finish() } }
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}
