package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.app.LocaleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 英文界面检查：离线回归脚本先把预览版的应用语言设为英文，这里逐页确认看不到中文、文字没有被截成省略号，
 * 再在设置里切到中文、切回英文，并核对代码提示、配文、日期分隔线和离线城市名跟随界面语言。
 */
internal fun checkEnglishInterface(test: Instrumentation, result: Bundle) {
    val app = test.targetContext.applicationContext as Application
    check(app.packageName == "com.local.tgphotosync.preview")
    check(AppLanguage.current(app) == AppLanguage.ENGLISH) { "离线脚本应先把预览版的应用语言设为英文" }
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
        var seen = ""
        onMain {
            seen = resumed.get()?.let { now ->
                val pages = listOf(R.id.homeScreen, R.id.overviewScreen, R.id.recordsScreen, R.id.settingsScreen, R.id.helpScreen)
                    .filter { now.findViewById<View>(it)?.isShown == true }.map(app.resources::getResourceEntryName)
                "${now.javaClass.simpleName}@${System.identityHashCode(now)} destroyed=${now.isDestroyed} $pages " +
                    now.findViewById<TextView>(R.id.btnSettingsLanguage)?.text
            } ?: "没有前台页面"
        }
        error("等待界面超时：$label / $seen")
    }
    fun click(id: Int) = onMain {
        val view = resumed.get().findViewById<View>(id)
        check(view != null && view.isShown && view.isEnabled && view.performClick()) {
            "控件不可用：${app.resources.getResourceEntryName(id)}"
        }
    }
    fun awaitScreen(screen: Int) = await(app.resources.getResourceEntryName(screen)) {
        it is MainActivity && it.findViewById<View>(screen).isShown
    }
    fun chooseLanguage(language: AppLanguage) {
        click(R.id.btnSettingsLanguage)
        await("点选语言 $language") {
            val list = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { it.languageList() }
                ?: return@await false
            val index = language.ordinal
            list.performItemClick(null, index, list.adapter.getItemId(index))
        }
        await("语言行显示 $language") { activity ->
            activity is MainActivity && activity.hasWindowFocus() && AppLanguage.current(app) == language &&
                activity.findViewById<View>(R.id.settingsScreen).isShown &&
                activity.findViewById<TextView>(R.id.btnSettingsLanguage).text.toString() ==
                activity.getString(R.string.language_row, activity.getString(language.label))
        }
    }
    // 逐页收集可见文字：出现中文或被截成省略号都算失败。用户输入框里的内容不检查。
    val checkedPages = ArrayList<String>()
    fun checkPageNow(screen: Int) = onMain {
        val root = resumed.get().findViewById<View>(screen)
        val problems = ArrayList<String>()
        root.visibleTexts { view ->
            val text = view.text?.toString().orEmpty()
            // 语言入口特意中英文都写，方便切错语言时找回来。
            if (view.id != R.id.btnSettingsLanguage && HAN.containsMatchIn(text)) problems += "中文残留：" + text.take(40)
            val layout = view.layout
            if (layout != null && (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 }) {
                problems += "文字被截断：" + text.take(40)
            }
            // 折成多行后超出控件高度（下半行被裁掉）也算截断。
            if (layout != null && view.height > 0 &&
                layout.height > view.height - view.totalPaddingTop - view.totalPaddingBottom + 2) {
                problems += "文字超出控件：" + text.take(40)
            }
        }
        check(problems.isEmpty()) { app.resources.getResourceEntryName(screen) + " " + problems.take(5) }
        checkedPages += app.resources.getResourceEntryName(screen)
    }
    fun checkPage(screen: Int) {
        // 计数、状态等文字在后台读取后才填上，等一会儿再检查，避免只看到加载中的文字。
        Thread.sleep(1500)
        checkPageNow(screen)
    }

    app.registerActivityLifecycleCallbacks(observer)
    try {
        test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitScreen(R.id.homeScreen)
        checkPage(R.id.homeScreen)
        onMain { checkCompactHome(resumed.get()) }
        result.putString("english_compact_home", "PASS: recording and background labels fit at 320 dp with enlarged text")
        click(R.id.navOverview)
        awaitScreen(R.id.overviewScreen)
        checkPage(R.id.overviewScreen)
        click(R.id.navRecords)
        awaitScreen(R.id.recordsScreen)
        checkPage(R.id.recordsScreen)
        for (tab in listOf(R.id.btnRecordCloud, R.id.btnRecordFailures, R.id.btnRecordPending)) {
            // 主页内嵌的历史日志有同名按钮，这里只点当前页的。
            onMain { check(resumed.get().findViewById<View>(R.id.recordsScreen).findViewById<View>(tab).performClick()) }
            checkPage(R.id.recordsScreen)
        }
        click(R.id.navSettings)
        awaitScreen(R.id.settingsScreen)
        checkPage(R.id.settingsScreen)
        click(R.id.navHelp)
        awaitScreen(R.id.guidesLandingScreen)
        checkPage(R.id.guidesLandingScreen)
        click(R.id.btnUserGuide)
        awaitScreen(R.id.helpScreen)
        checkPage(R.id.helpScreen)
        click(R.id.navSettings)
        awaitScreen(R.id.settingsScreen)
        result.putString("english_pages", "PASS: no Chinese text or ellipsis on ${checkedPages.size} pages")

        // 设置里的「Language」行：弹出三个选项，名字分别用各自的语言写。
        onMain {
            val row = resumed.get().findViewById<TextView>(R.id.btnSettingsLanguage)
            check(row.text.toString() == "Language / 语言: English") { "语言行文字不对：${row.text}" }
        }
        click(R.id.btnSettingsLanguage)
        var dialogTexts = emptyList<String>()
        val end = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < end && "English" !in dialogTexts) {
            onMain {
                val texts = ArrayList<String>()
                WindowInspector.getGlobalWindowViews().forEach { root -> root.visibleTexts { texts += it.text.toString() } }
                dialogTexts = texts
            }
            Thread.sleep(100)
        }
        check(dialogTexts.containsAll(listOf("Language / 语言", "Follow system", "简体中文", "English"))) {
            "语言选择框缺少选项：$dialogTexts"
        }
        test.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("关闭语言选择框") { it.hasWindowFocus() }

        // 切到中文：页面重建，设置页显示中文，代码提示保持中文原文。
        val english = resumed.get()
        onMain {
            // 切换生效前恰好有文字刷新时，不能把旧语言记住。
            RuntimeText.reset()
            check(RuntimeText.display("未运行") == "Not running")
            AppLanguage.select(app, AppLanguage.CHINESE)
            RuntimeText.display("未运行")
        }
        await("切换到中文后设置页重建") {
            it !== english && it is MainActivity && it.findViewById<View>(R.id.settingsScreen).isShown &&
                it.findViewById<TextView>(R.id.btnSettingsLanguage).text.toString() == "语言 / Language：简体中文"
        }
        check(RuntimeText.display("未运行") == "未运行")
        check(describe(AppLanguage.localized(app), CloudJobState(running = true)) == "正在准备…")
        check(formatMediaCaption(LocalDateTime.of(2026, 12, 17, 8, 30), source = "微信", resend = true)
            .contains("（补）") ) { "中文界面的配文应保持中文" }
        check(OfflineCityLookup(app).cityFor(39.93084, 116.38634) == "北京市")

        // 切回英文：代码提示、配文、分隔线日期和城市名都换成英文。
        val chinese = resumed.get()
        onMain { AppLanguage.select(app, AppLanguage.ENGLISH) }
        await("切回英文后设置页重建") {
            it !== chinese && it is MainActivity && it.findViewById<View>(R.id.settingsScreen).isShown &&
                it.findViewById<TextView>(R.id.btnSettingsLanguage).text.toString() == "Language / 语言: English"
        }
        check(describe(AppLanguage.localized(app), CloudJobState(running = true)) == "Preparing…")

        // 从弹框实际点选。系统已用英文时，这两次切换可能不重建页面，语言行也必须及时更新。
        chooseLanguage(AppLanguage.SYSTEM)
        val systemLocales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkNotNull(app.getSystemService(LocaleManager::class.java)).systemLocales
        } else app.resources.configuration.locales
        await("动态文案跟随系统") { activity ->
            val chinese = systemLocales[0].language == "zh"
            (activity.resources.configuration.locales[0].language == "zh") == chinese &&
                RuntimeText.display("未运行") == (if (chinese) "未运行" else "Not running")
        }
        chooseLanguage(AppLanguage.ENGLISH)
        await("恢复英文") { it.getString(R.string.language_system) == "Follow system" && !RuntimeText.prefersChinese() }
        result.putString("language_switch", "PASS: settings chooser, Chinese, English, follow system, restore progress")

        check(RuntimeText.display("未运行") == "Not running") { "代码提示未翻译" }
        check(RuntimeText.display("手机共享存储: photos 0 · videos 0") == "Phone shared storage: photos 0 · videos 0")
        check(RuntimeText.display("已排队，同一接收方前面还有 3 项") == "Queued; 3 items ahead for the same destination")
        check(RuntimeText.display("[TG-429] Telegram 检查请求仍在限流，请等待 12 秒。") ==
            "[TG-429] Telegram is still rate limiting checks. Please wait 12 seconds.")
        val caption = formatMediaCaption(LocalDateTime.of(2026, 12, 17, 8, 30), source = "微信", resend = true)
        check(caption == "2026-12-17 08:30:00 (resent) <u>WeChat</u>") { "英文配文不对：$caption" }
        val divider = checkNotNull(dividerFor(LocalDate.of(2026, 12, 17), null))
        check("Dec 17, 2026" in divider && "Dec 2026" in divider && !HAN.containsMatchIn(divider)) { "英文分隔线不对：$divider" }
        check(OfflineCityLookup(app).cityFor(39.93084, 116.38634) == "Beijing")
        result.putString("runtime_text", "PASS: status text, captions, date dividers and offline city names follow English")
    } finally {
        app.unregisterActivityLifecycleCallbacks(observer)
        onMain { resumed.get()?.finish() }
    }
}

private val HAN = Regex("[\\u3400-\\u9fff]")

private fun View.languageList(): ListView? = when {
    !isShown -> null
    this is ListView && count == AppLanguage.entries.size && adapter.getItem(AppLanguage.ENGLISH.ordinal) == "English" -> this
    this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).languageList() }
    else -> null
}

/** 遍历可见的文字控件（不含输入框）。 */
private fun View.visibleTexts(visit: (TextView) -> Unit) {
    if (!isShown) return
    if (this is TextView && this !is EditText && !text.isNullOrEmpty()) visit(this)
    if (this is ViewGroup) for (index in 0 until childCount) getChildAt(index).visibleTexts(visit)
}

/** 即使测试机很宽，也要用实际布局检查 320dp 窄屏。使用独立视图，避免修改用户的系统字号。 */
private fun checkCompactHome(host: Activity) {
    val home = host.layoutInflater.inflate(R.layout.screen_home, android.widget.FrameLayout(host), false)
    val recording = home.findViewById<TextView>(R.id.cbRealtimeSourceRecording)
    val status = home.findViewById<TextView>(R.id.tvOverviewBackgroundStatus)
    status.setText(R.string.overview_background_advice)
    val labels = listOf(recording, status)
    val scale = (1.3f / host.resources.configuration.fontScale).coerceAtLeast(1f)
    labels.forEach { it.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, it.textSize * scale) }
    val width = (320 * host.resources.displayMetrics.density).toInt()
    home.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
    home.layout(0, 0, width, home.measuredHeight)
    for (view in labels) {
        val textLayout = checkNotNull(view.layout)
        val available = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
        check(view.text.isNotEmpty() && available > 0 && textLayout.height <= available + 2 &&
            textLayout.lineCount <= view.maxLines &&
            (0 until textLayout.lineCount).none { textLayout.getEllipsisCount(it) > 0 }) {
            "Narrow layout clipped " + host.resources.getResourceEntryName(view.id)
        }
    }
}
