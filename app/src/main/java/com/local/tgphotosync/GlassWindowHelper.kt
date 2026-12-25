package com.local.tgphotosync

import android.app.Activity
import android.content.res.Resources
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.annotation.DimenRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnAttach
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * 统一配置沉浸式透明状态栏 / 导航栏、安全区 Inset 边距与主流应用级无感交互：
 * - 点击输入框外部空白区域自动收起键盘并释放焦点，同时避免点击按钮时提前触发布局位移；
 * - 为高频控制项提供克制的轻触震动反馈。
 */
internal object GlassWindowHelper {

    fun enableEdgeToEdge(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val lightBars = activity.resources.getBoolean(R.bool.app_light_bars)
        window.decorView.doOnAttach { decor ->
            val controller = WindowCompat.getInsetsController(window, decor)
            controller.isAppearanceLightStatusBars = lightBars
            controller.isAppearanceLightNavigationBars = lightBars
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val appearance = Appearance.current(activity)
        val backdrop = if (appearance == Appearance.STARRY) StarrySkyDrawable(activity)
            else ColorDrawable(ContextCompat.getColor(activity, R.color.app_background))
        window.setBackgroundDrawable(backdrop)
        val glow = AuroraGlowView(activity)
        // 移动高光只适合玻璃质感的按钮。星弧主按钮自绘发光盘，相纸和暗房的按钮没有反光面。
        if (appearance == Appearance.FLAG) glow.lightButton(activity.findViewById(R.id.btnOverviewRealtime))
        if (appearance == Appearance.FLAG || appearance == Appearance.STARRY) glow.lightButton(activity.findViewById(R.id.btnStart))
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        content.addView(
            glow, 0,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        applyEdgeFades(content)
    }

    /** 页面边缘渐隐：可滚动的内容在上下边缘慢慢淡出，不再被一刀切断。 */
    fun applyEdgeFades(root: View) {
        val length = (32 * root.resources.displayMetrics.density).toInt()
        fun visit(view: View) {
            if (view is ScrollView) {
                view.isVerticalFadingEdgeEnabled = true
                view.setFadingEdgeLength(length)
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
    }

    fun dismissKeyboardOnOutsideTap(activity: Activity, event: MotionEvent) {
        if (event.action != MotionEvent.ACTION_DOWN) return
        val focused = activity.currentFocus as? EditText ?: return
        val x = event.rawX.toInt()
        val y = event.rawY.toInt()
        val rect = Rect()
        focused.getGlobalVisibleRect(rect)
        if (rect.contains(x, y)) return
        // 点击按钮/开关等可交互控件时不提前收起键盘，避免 adjustResize 在 ACTION_UP 前移动按钮导致误触失效
        val decor = activity.window?.decorView
        if (decor != null && isInsideInteractiveControl(decor, x, y, rect)) return
        focused.clearFocus()
        activity.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(focused.windowToken, 0)
    }

    private fun isInsideInteractiveControl(view: View, rawX: Int, rawY: Int, rect: Rect): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (!view.getGlobalVisibleRect(rect) || !rect.contains(rawX, rawY)) return false
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                if (isInsideInteractiveControl(view.getChildAt(i), rawX, rawY, rect)) return true
            }
        }
        return view !is EditText && (view.isClickable || view is CompoundButton)
    }

    /** 平板和横屏时让内容限宽居中：返回左右各需额外留出的宽度，窄屏手机为 0。 */
    fun readableGutter(resources: Resources, @DimenRes maxWidth: Int, horizontalInsets: Int): Int {
        val available = (resources.configuration.screenWidthDp * resources.displayMetrics.density).toInt() - horizontalInsets
        return ((available - resources.getDimensionPixelSize(maxWidth)) / 2).coerceAtLeast(0)
    }

    fun tapFeedback(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun applyScrollInsets(scrollContent: View, floatingClearance: Int = 0) {
        val initialLeft = scrollContent.paddingLeft
        val initialTop = scrollContent.paddingTop
        val initialRight = scrollContent.paddingRight
        val initialBottom = scrollContent.paddingBottom
        // 状态栏高度留在外层滚动框上并裁掉越界部分：内容往上滑时停在状态栏下方，不会和时间、信号图标叠在一起。
        val scroller = (scrollContent.parent as? View)?.takeIf {
            it is android.widget.ScrollView || it is androidx.core.widget.NestedScrollView
        } as? ViewGroup
        scroller?.clipToPadding = true
        ViewCompat.setOnApplyWindowInsetsListener(scrollContent) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            scroller?.updatePadding(top = bars.top)
            val gutter = readableGutter(view.resources, R.dimen.ui_content_max_width, bars.left + bars.right)
            view.updatePadding(
                left = initialLeft + bars.left + gutter,
                top = initialTop + if (scroller == null) bars.top else 0,
                right = initialRight + bars.right + gutter,
                bottom = initialBottom + maxOf(bars.bottom + floatingClearance, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(scrollContent)
    }

    fun applyMainInsets(
        insetHost: View,
        headerContainer: View,
        pageContainer: View,
        bottomNav: View
    ) {
        val headerTop = headerContainer.paddingTop
        val headerLeft = headerContainer.paddingLeft
        val headerRight = headerContainer.paddingRight
        val pageLeft = pageContainer.paddingLeft
        val pageRight = pageContainer.paddingRight
        val pageBottom = pageContainer.paddingBottom
        val navLeft = bottomNav.paddingLeft
        val navRight = bottomNav.paddingRight
        val navBottom = bottomNav.paddingBottom
        val resources = insetHost.resources
        // 页面停在底部导航栏上方，滑到最后留一点呼吸空间即可。
        val contentBottom = resources.getDimensionPixelSize(R.dimen.ui_space_16)
        val pages = (pageContainer as? ViewGroup)?.let { group -> (0 until group.childCount).map(group::getChildAt) }.orEmpty()
        // 可滚动的页面把留白加在里面的内容上：滚动框本身铺满，底边渐隐正好落在导航栏上沿。
        val targets = pages.associateWith { page -> (page as? ScrollView)?.getChildAt(0) ?: page }
        val targetPadding = targets.values.associateWith { intArrayOf(it.paddingLeft, it.paddingRight, it.paddingBottom) }
        pages.forEach { page -> if (page !is ScrollView) (page as? ViewGroup)?.clipToPadding = false }

        ViewCompat.setOnApplyWindowInsetsListener(insetHost) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            // 键盘弹出时收起导航栏，输入框可以完整滑到键盘上方；收起键盘后恢复（欢迎页显示时保持隐藏）。
            val typing = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (typing && bottomNav.visibility == View.VISIBLE) bottomNav.visibility = View.GONE
            else if (!typing && bottomNav.visibility == View.GONE) bottomNav.visibility = View.VISIBLE
            val extraBottom = if (typing) maxOf(ime.bottom, bars.bottom) else contentBottom
            val sides = bars.left + bars.right
            val headerGutter = readableGutter(resources, R.dimen.ui_content_max_width, sides)
            headerContainer.updatePadding(
                left = headerLeft + bars.left + headerGutter, top = headerTop + bars.top,
                right = headerRight + bars.right + headerGutter
            )
            pageContainer.updatePadding(left = pageLeft + bars.left, right = pageRight + bars.right, bottom = pageBottom)
            targets.forEach { (page, target) ->
                val base = targetPadding.getValue(target)
                val maxWidth = if (page.id == R.id.homeScreen) R.dimen.ui_home_max_width else R.dimen.ui_content_max_width
                val gutter = readableGutter(resources, maxWidth, sides)
                target.updatePadding(left = base[0] + gutter, right = base[1] + gutter, bottom = base[2] + extraBottom)
            }
            val navGutter = readableGutter(resources, R.dimen.ui_content_max_width, sides)
            bottomNav.updatePadding(
                left = navLeft + bars.left + navGutter,
                right = navRight + bars.right + navGutter,
                bottom = navBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(insetHost)
    }
}
