package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.util.TypedValue
import android.widget.CompoundButton
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources

/** 在无账号的预览模拟器检查真实窗口的重建、底部导航与每个应用内入口。 */
internal fun checkAppearance(test: Instrumentation, result: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(app.packageName == "com.local.tgphotosync.preview")
    // 仅在临时预览环境模拟老版本的外观文件，测试后恢复测试前的外观。
    val prefs = app.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE)
    val previous = Appearance.current(app)
    try {
        for (old in listOf(null, "LIGHT", "DARK", "FLAG", "STARRY")) {
            prefs.edit().remove("starry_initialized").putString("palette", old).apply()
            Appearance.initialize(app)
            check(Appearance.current(app) == Appearance.STARRY) { "从 $old 首次启动应使用星空" }
            prefs.edit().putString("palette", "LIGHT").apply()
            Appearance.initialize(app)
            check(Appearance.current(app) == Appearance.LIGHT) { "再次启动不应重置主题" }
        }
    } finally {
        prefs.edit().putString("palette", previous.name).putBoolean("starry_initialized", true).apply()
    }
    result.putString("starry_default", "PASS: fresh, four legacy palettes and manual selection after upgrade")
    val resumed = java.util.concurrent.atomic.AtomicReference<Activity>()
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
        var outcome = Result.success(Unit)
        test.runOnMainSync { outcome = runCatching(block) }
        outcome.getOrThrow()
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
        val view = resumed.get().findViewById<View>(id)
        check(view != null && view.isShown && view.isEnabled && view.performClick()) {
            "控件不可用：${app.resources.getResourceEntryName(id)}"
        }
    }
    fun selectedTab(activity: Activity) = listOf(R.id.navHome, R.id.navRecords, R.id.navSettings)
        .filter { activity.findViewById<View>(it).isSelected }
    fun awaitHome() = await("主页及底部导航") {
        it is MainActivity && it.findViewById<View>(R.id.homeScreen).isShown &&
            !it.findViewById<View>(R.id.realtimeTargetCard).isShown &&
            it.findViewById<View>(R.id.mainBottomNav).isShown && selectedTab(it) == listOf(R.id.navHome) &&
            !it.findViewById<View>(R.id.btnNavigateUp).isShown
    }
    // 底部导航的首页（记录、设置）不显示「返回」，下级页面显示。
    fun awaitTab(page: Int, tab: Int) = await(app.resources.getResourceEntryName(page)) {
        it is MainActivity && it.findViewById<View>(page).isShown && selectedTab(it) == listOf(tab) &&
            !it.findViewById<View>(R.id.btnNavigateUp).isShown
    }
    fun awaitPage(page: Int) = await(app.resources.getResourceEntryName(page)) {
        it is MainActivity && it.findViewById<View>(page).isShown &&
            it.findViewById<View>(R.id.btnNavigateUp).isShown && it.findViewById<View>(R.id.mainBottomNav).isShown
    }
    fun awaitWindow(page: Class<out Activity>, control: Int) = await(page.simpleName) {
        page.isInstance(it) && it.hasWindowFocus() && it.findViewById<View>(control).isShown
    }
    fun systemBack() = test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    fun checkTheme(state: Appearance, next: Appearance) = onMain {
        val activity = resumed.get()
        val icon = activity.findViewById<Button>(R.id.btnCycleTheme)
        check(icon.isShown && activity.findViewById<View>(R.id.settingsScreen).isShown) { "主题行应在设置页" }
        check(icon.text.toString() == activity.getString(R.string.settings_appearance_row, activity.getString(state.label))) {
            "主题行文字与当前主题不符：${icon.text}"
        }
        check(icon.contentDescription == activity.getString(R.string.theme_switch_description,
            activity.getString(state.label), activity.getString(next.label))) { "主题图标读屏提示与当前主题不符：$state" }
        // 设置行里的图标经过着色和缩放，逐像素会有细微差异：取轮廓最接近的那个主题图标，必须是当前主题。
        val icons = mapOf(
            Appearance.LIGHT to R.drawable.ic_theme_light,
            Appearance.DARK to R.drawable.ic_theme_dark,
            Appearance.FLAG to R.drawable.ic_theme_palette,
            Appearance.STARRY to R.drawable.ic_theme_starry
        )
        val shown = drawableMask(checkNotNull(icon.compoundDrawablesRelative[0]))
        val distance = icons.mapValues { (_, id) ->
            val mask = drawableMask(checkNotNull(AppCompatResources.getDrawable(activity, id)))
            mask.indices.count { kotlin.math.abs((shown[it].toInt() and 0xff) - (mask[it].toInt() and 0xff)) > 96 }
        }
        check(distance.minByOrNull { it.value }?.key == state && distance.getValue(state) < shown.size / 20) {
            "显示的主题图标与当前主题不符：$state / $distance"
        }
    }
    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitHome()
        val original = Appearance.current(app)
        val cycle = listOf(Appearance.LIGHT, Appearance.DARK, Appearance.FLAG, Appearance.STARRY)
        check(cycle == Appearance.entries) { "主题循环顺序应为 浅色 → 深色 → 蓝粉白 → 星空" }
        val startingIndex = cycle.indexOf(original)
        onMain {
            val nav = resumed.get().findViewById<View>(R.id.mainBottomNav)
            for (label in listOf("主页", "记录", "设置")) check(nav.containsText(label)) { "底部导航缺少入口：$label" }
            check(!nav.containsText("云端 AI 插件") && !nav.containsText("开发者日志"))
        }
        click(R.id.navSettings)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        for (step in 0..cycle.size) {
            val expected = cycle[(startingIndex + step) % cycle.size]
            val next = cycle[(startingIndex + step + 1) % cycle.size]
            checkTheme(expected, next)
            check(Appearance.current(app) == expected) { "主题保存失败：$expected" }
            val night = resumed.get().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            if (expected == Appearance.DARK) check(night == Configuration.UI_MODE_NIGHT_YES)
            if (expected == Appearance.LIGHT) check(night == Configuration.UI_MODE_NIGHT_NO)
            checkStarryDecor(test, resumed.get(), expected == Appearance.STARRY, night)
            if (step == cycle.size) break
            click(R.id.navHome)
            awaitHome()
            onMain {
                val home = resumed.get()
                check(!home.findViewById<View>(R.id.btnOverviewRealtime).isActivated)
                check(!home.findViewById<View>(R.id.homeSyncIndicator).isShown) { "$expected 待机仍有暂停图标" }
                check(!home.findViewById<View>(R.id.tvHomeSessionCounts).isShown) { "$expected 待机仍有本次计数" }
            }
            click(R.id.navSettings)
            awaitTab(R.id.settingsScreen, R.id.navSettings)
            val old = resumed.get()
            click(R.id.btnCycleTheme)
            await("主题 ${next.name} 切换后仍停在设置页") { activity ->
                activity !== old && activity is MainActivity &&
                    activity.findViewById<View>(R.id.settingsScreen).isShown &&
                    activity.findViewById<View>(R.id.btnCycleTheme).isLaidOut
            }
        }
        click(R.id.navHome)
        awaitHome()

        // 主页的补传入口：返回键回主页。
        click(R.id.navOverview)
        awaitPage(R.id.overviewScreen)
        click(R.id.btnNavigateUp)
        awaitHome()
        // 底部导航：记录、设置；系统返回键从任一入口回到主页；已在该入口时再点不离开。
        click(R.id.navRecords)
        awaitTab(R.id.recordsScreen, R.id.navRecords)
        click(R.id.navRecords)
        awaitTab(R.id.recordsScreen, R.id.navRecords)
        systemBack()
        awaitHome()
        click(R.id.navSettings)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        click(R.id.navHelp)
        awaitPage(R.id.guidesLandingScreen)
        check(selectedTab(resumed.get()) == listOf(R.id.navSettings)) { "使用说明属于设置入口" }
        click(R.id.btnNavigateUp)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        click(R.id.navHome)
        awaitHome()

        click(R.id.navSettings)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        click(R.id.navHelp)
        awaitPage(R.id.guidesLandingScreen)
        click(R.id.btnUserGuide)
        awaitPage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitPage(R.id.overviewScreen)
        val beforeRecreation = resumed.get()
        onMain { beforeRecreation.recreate() }
        await("重建后仍显示历史相册与令牌设置") {
            it !== beforeRecreation && it.findViewById<View>(R.id.overviewScreen).isShown
        }
        click(R.id.btnNavigateUp)
        awaitPage(R.id.helpScreen)
        systemBack()
        awaitPage(R.id.guidesLandingScreen)
        click(R.id.btnDeveloperGuide)
        awaitPage(R.id.developerGuideScreen)
        click(R.id.navHome)
        awaitHome()

        click(R.id.navSettings)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        val targetDraft = "-10000000000001"
        var savedAddress = ""
        onMain {
            // 「实时转发方向」是卡片上方的分组标题，卡片自身标题为「实时转发」；常规页不出现第二转发方向。
            val settingsRoot = resumed.get().findViewById<View>(R.id.settingsScreen)
            check(settingsRoot.containsText("实时转发方向")) { "设置页应显示「实时转发方向」分组标题" }
            val targetCard = resumed.get().findViewById<View>(R.id.realtimeTargetCard)
            check(targetCard.isShown && targetCard.containsText("实时转发")) { "转发卡片应显示「实时转发」" }
            check(!settingsRoot.containsText("第二转发方向")) { "常规设置页不应出现第二转发方向" }
            val input = targetCard.findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && targetCard.findViewById<View>(R.id.btnHomeRealtimeTarget).isShown)
            savedAddress = input.text.toString()
            input.setText(targetDraft)
        }
        click(R.id.btnSettingsBotToken)
        awaitPage(R.id.botTokenScreen)
        click(R.id.btnRealtimeTokenGuide)
        awaitPage(R.id.helpScreen)
        click(R.id.btnGuideReturnToToken)
        awaitPage(R.id.botTokenScreen)
        click(R.id.btnNavigateUp)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        onMain {
            val input = resumed.get().findViewById<EditText>(R.id.etHomeRealtimeTarget)
            check(input.isShown && input.text.toString() == targetDraft) { "切换设置页后应保留转发方向草稿" }
            input.setText(savedAddress)
        }

        onMain {
            val settings = resumed.get().findViewById<View>(R.id.settingsScreen)
            check(!settings.containsText("云端 AI 插件"))
        }

        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.customizeHome)
        click(R.id.customizeHome)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        click(R.id.btnSettingsCustomize)
        awaitWindow(CustomizeActivity::class.java, R.id.customizeHome)
        systemBack()
        awaitTab(R.id.settingsScreen, R.id.navSettings)

        click(R.id.btnSettingsAdvanced)
        await("高级功能或风险确认") { activity ->
            if (activity.findViewById<View>(R.id.advancedSettingsScreen).isShown) return@await true
            val confirm = WindowInspector.getGlobalWindowViews().asSequence()
                .mapNotNull { it.findViewById<Button>(android.R.id.button1) }.firstOrNull { it.isShown }
            confirm?.performClick() == true
        }
        awaitPage(R.id.advancedSettingsScreen)
        click(R.id.btnAdvancedTelegramNetwork)
        awaitWindow(TelegramNetworkActivity::class.java, R.id.btnNetworkBack)
        onMain { checkNetworkCards(resumed.get()) }
        click(R.id.btnNetworkBack)
        awaitPage(R.id.advancedSettingsScreen)

        click(R.id.btnAdvancedPermissions)
        awaitPage(R.id.permissionsScreen)
        click(R.id.btnNavigateUp)
        awaitPage(R.id.advancedSettingsScreen)

        onMain {
            val advanced = resumed.get().findViewById<View>(R.id.advancedSettingsScreen)
            check(listOf("开发者日志", "回执诊断", "锁屏测试").none(advanced::containsText))
        }
        click(R.id.btnNavigateUp)
        awaitTab(R.id.settingsScreen, R.id.navSettings)
        click(R.id.navHome)
        awaitHome()
        result.putString("appearance", "PASS: themes from the settings row, bottom navigation, target drafts, and network cards")
        result.putString("navigation", "PASS: bottom tabs, exact previous page after recreation, system back to home, separate activities return")
    } finally {
        test.finishPreviewTask(resumed.get())
        app.unregisterActivityLifecycleCallbacks(observer)
    }
}

private fun drawableMask(drawable: Drawable): ByteArray {
    val size = 48
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val previousBounds = Rect(drawable.bounds)
    try {
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        return ByteArray(size * size) { (bitmap.getPixel(it % size, it / size) ushr 24).toByte() }
    } finally {
        drawable.bounds = previousBounds
        bitmap.recycle()
    }
}

private fun View.containsText(text: String): Boolean {
    val matches = ArrayList<View>()
    findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT)
    return matches.any { it is TextView && it.text.toString() == text }
}

private fun checkNetworkCards(activity: Activity) {
    val targetCard = activity.findViewById<View>(R.id.networkTargetCard)
    val checkCard = activity.findViewById<View>(R.id.networkCheckCard)
    val container = targetCard.parent as ViewGroup
    check(container.indexOfChild(checkCard) == container.indexOfChild(targetCard) + 1) {
        "错误排查卡片应在排查目标卡片的下方"
    }
    check(targetCard.containsText("排查目标") && targetCard.findViewById<Spinner>(R.id.networkTargetChoice)?.isShown == true) {
        "排查目标卡片缺少目标选择器"
    }
    check(checkCard.containsText("错误排查") && checkCard.findViewById<View>(R.id.networkTargetChoice) == null) {
        "错误排查卡片应与目标选择器分开"
    }
    val checkButton = checkCard.findViewById<Button>(R.id.btnNetworkCheck)
    check(checkButton != null && checkButton.isShown && checkButton.text.toString() == "开始排查") {
        "错误排查卡片缺少开始排查按钮"
    }
    val results = listOf(R.id.networkCheckConnection, R.id.networkCheckHttps, R.id.networkCheckToken, R.id.networkCheckTarget)
    for (id in results) {
        check(checkCard.findViewById<TextView>(id)?.isShown == true && targetCard.findViewById<View>(id) == null) {
            "检测结果应显示在错误排查卡片内：${activity.resources.getResourceEntryName(id)}"
        }
    }
}

/** 星空主题：叠加层配色、主页插画和来源卡片只在星空下出现，其他主题保持原样。 */
private fun checkStarryDecor(test: Instrumentation, activity: Activity, starry: Boolean, night: Int) {
    test.runOnMainSync {
        val value = TypedValue()
        check(activity.theme.resolveAttribute(R.attr.c_app_background, value, true)) { "主题缺少页面底色属性" }
        val starryBackground = value.data == activity.getColor(R.color.starry_sky_bottom)
        check(starryBackground == starry) { "星空配色叠加层状态不符：starry=$starry 底色=#${Integer.toHexString(value.data)}" }
        if (starry) check(night == Configuration.UI_MODE_NIGHT_YES) { "星空主题应使用夜间模式" }
        val hero = activity.findViewById<View>(R.id.homeHeroArt)
        if (hero != null) check((hero.visibility == View.VISIBLE) == starry) { "主页插画只应在星空主题显示" }
        check((activity.findViewById<View>(R.id.guideHeroArt).visibility == View.VISIBLE) == starry)
        check((activity.findViewById<View>(R.id.starryTokenExample).visibility == View.VISIBLE) == starry)
        check((activity.findViewById<View>(R.id.developerGuideScreen).background == null) == starry)
        val camera = activity.findViewById<CompoundButton>(R.id.cbRealtimeSourceCamera)
        check((camera.buttonDrawable == null) == starry) { "来源卡片样式只应在星空主题出现" }
        check(camera.text.toString() == activity.getString(R.string.home_sync_photo_camera)) { "来源卡片文字不应改变" }
    }
}
