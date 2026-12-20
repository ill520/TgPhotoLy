package com.local.tgphotosync

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding

/**
 * 星空主题专属的界面装饰。只在 Appearance.STARRY 下调用，其他主题的布局和外观完全不变。
 *
 * 不改控件 id、勾选逻辑和点击事件，只换外观：
 * - 主页显示纸飞机插画；后台权限状态前加盾牌图标；
 * - 来源区去掉外层卡片，拍照/截屏/下载/其他改为等宽发光小卡（右上角对勾），录音改为整行卡片；
 * - 「转发设置」入口改为带 Telegram 圆形图标和箭头的卡片；
 * - 欢迎页、设置清单和两份使用说明使用同一套星空装饰。
 */
internal object StarryDecor {

    fun isActive(activity: Activity) = Appearance.current(activity) == Appearance.STARRY

    fun decorateHome(activity: Activity) {
        if (!isActive(activity)) return
        fitHomeHero(activity)
        decorateBackgroundStatus(activity)
        decorateSources(activity)
        decorateRouteCard(activity)
        decorateGuides(activity)
    }

    private fun fitHomeHero(activity: Activity) {
        // 横屏双栏没有这张插画。
        val hero = activity.findViewById<View>(R.id.homeHeroArt) ?: return
        val home = activity.findViewById<ScrollView>(R.id.homeScreen)
        val content = activity.findViewById<ViewGroup>(R.id.homeScrollContent)
        val checklist = activity.findViewById<View>(R.id.homeSetupChecklist)
        val button = activity.findViewById<View>(R.id.btnOverviewRealtime)
        val screen = activity.resources.configuration.screenHeightDp * activity.resources.displayMetrics.density
        val normal = minOf(activity.resources.getDimensionPixelSize(R.dimen.home_hero_height), (screen * 0.24f).toInt())
        hero.updateLayoutParams<ViewGroup.LayoutParams> { height = normal }
        hero.isVisible = true

        val bounds = Rect()
        home.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            // 用内容坐标排除滑动距离，保留按钮下方的渐隐区。极小窗口优先保留清单和按钮，仍可滚动。
            val target = if (checklist.isVisible && home.height > 0 && button.height > 0) {
                button.getDrawingRect(bounds)
                content.offsetDescendantRectToMyCoords(button, bounds)
                val available = home.height - home.paddingTop - home.paddingBottom - home.verticalFadingEdgeLength
                (available - (bounds.bottom - hero.height)).coerceIn(0, normal)
            } else normal
            if (hero.layoutParams.height != target) {
                hero.updateLayoutParams<ViewGroup.LayoutParams> { height = target }
            }
        }
    }

    /** 本次计数里的数字用青色加粗突出，其余文字保持原色。 */
    fun highlightNumbers(activity: Activity, text: String): CharSequence {
        if (!isActive(activity)) return text
        val spannable = SpannableString(text)
        val cyan = ContextCompat.getColor(activity, R.color.starry_cyan)
        Regex("[0-9][0-9,，.]*").findAll(text).forEach { match ->
            val end = match.range.last + 1
            spannable.setSpan(ForegroundColorSpan(cyan), match.range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            spannable.setSpan(StyleSpan(Typeface.BOLD), match.range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return spannable
    }

    private fun decorateBackgroundStatus(activity: Activity) {
        val status = activity.findViewById<TextView>(R.id.tvOverviewBackgroundStatus) ?: return
        status.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_starry_shield, 0, 0, 0)
        status.compoundDrawablePadding = activity.dp(8)
        status.gravity = Gravity.CENTER_VERTICAL
    }

    private fun decorateSources(activity: Activity) {
        val group = activity.findViewById<FrostedGlassLayout>(R.id.homeSyncContent) ?: return
        group.bareSurface = true
        group.updatePadding(left = 0, right = 0, top = activity.dp(4), bottom = 0)
        // 小节标题：与参考图「同步来源」一致，白色、稍大。
        (group.getChildAt(0) as? TextView)?.apply {
            setTextColor(ContextCompat.getColor(activity, R.color.starry_ink))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(activity.dp(2), 0, 0, activity.dp(8))
        }
        val textColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ContextCompat.getColor(activity, R.color.starry_ink), ContextCompat.getColor(activity, R.color.starry_muted))
        )
        val iconColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ContextCompat.getColor(activity, R.color.starry_cyan), ContextCompat.getColor(activity, R.color.starry_icon_off))
        )
        val tiles = listOf(
            R.id.cbRealtimeSourceCamera to R.drawable.ic_source_camera,
            R.id.cbRealtimeSourceScreenshot to R.drawable.ic_source_screenshot,
            R.id.cbRealtimeSourceDownload to R.drawable.ic_source_download,
            R.id.cbRealtimeSourceOther to R.drawable.ic_source_folder
        )
        for ((index, pair) in tiles.withIndex()) {
            val box = activity.findViewById<CheckBox>(pair.first) ?: continue
            if (index == 0) {
                // 来源行：隐藏行首小图标；横向滚动容器撑满整行，四张卡片等宽。
                val strip = box.parent as? LinearLayout
                val scroller = strip?.parent as? HorizontalScrollView
                val row = scroller?.parent as? LinearLayout
                row?.getChildAt(0)?.takeIf { it is ImageView }?.isVisible = false
                scroller?.apply {
                    isFillViewport = true
                    isHorizontalScrollBarEnabled = false
                }
                strip?.updateLayoutParams<ViewGroup.LayoutParams> { width = ViewGroup.LayoutParams.MATCH_PARENT }
            }
            styleTile(activity, box, pair.second, textColors, iconColors)
            box.minHeight = activity.dp(92)
            box.updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
                // 用最小高度而不是固定高度：系统字体调大时卡片随文字长高，不会裁字。
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                marginStart = if (index == 0) 0 else activity.dp(4)
                marginEnd = if (index == tiles.lastIndex) 0 else activity.dp(4)
            }
        }
        activity.findViewById<CheckBox>(R.id.cbRealtimeSourceRecording)?.let { box ->
            (box.parent as? LinearLayout)?.apply {
                getChildAt(0)?.takeIf { it is ImageView }?.isVisible = false
                updatePadding(top = activity.dp(8))
            }
            box.buttonDrawable = null
            box.setBackgroundResource(R.drawable.starry_source_row)
            box.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_source_mic, 0, 0, 0)
            TextViewCompat.setCompoundDrawableTintList(box, iconColors)
            box.compoundDrawablePadding = activity.dp(12)
            box.setTextColor(textColors)
            box.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            box.setPadding(activity.dp(16), 0, activity.dp(48), 0)
            box.updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            box.minHeight = activity.dp(60)
        }
    }

    private fun styleTile(
        activity: Activity, box: CheckBox, @DrawableRes icon: Int,
        textColors: ColorStateList, iconColors: ColorStateList
    ) {
        box.buttonDrawable = null
        box.setBackgroundResource(R.drawable.starry_source_tile)
        box.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
        TextViewCompat.setCompoundDrawableTintList(box, iconColors)
        box.compoundDrawablePadding = activity.dp(6)
        box.setTextColor(textColors)
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        // 四等分卡片比原来的横向列表窄，长标签要允许换行并随内容增高。
        box.maxLines = Int.MAX_VALUE
        box.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NORMAL
        box.gravity = Gravity.CENTER
        box.minWidth = 0
        box.minimumWidth = 0
        box.setPadding(activity.dp(4), activity.dp(14), activity.dp(4), activity.dp(10))
    }

    private fun decorateRouteCard(activity: Activity) {
        val button = activity.findViewById<Button>(R.id.btnHomeLiveRouteSettings) ?: return
        button.setBackgroundResource(R.drawable.starry_route_card)
        TextViewCompat.setCompoundDrawableTintList(button, null)
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_starry_telegram_badge, 0, R.drawable.ic_starry_arrow, 0)
        button.compoundDrawablePadding = activity.dp(14)
        button.setTextColor(ContextCompat.getColor(activity, R.color.starry_ink))
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        button.setPadding(activity.dp(12), activity.dp(10), activity.dp(16), activity.dp(10))
        button.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            marginStart = 0
            topMargin = activity.dp(14)
            bottomMargin = activity.dp(8)
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        button.minHeight = activity.dp(68)
    }

    private fun decorateGuides(activity: Activity) {
        val cyan = ContextCompat.getColor(activity, R.color.starry_cyan)
        val screenHeight = activity.resources.configuration.screenHeightDp
        val heroHeight = activity.dp((screenHeight / 5).coerceIn(72, 178))
        for (id in intArrayOf(R.id.welcomeLogo, R.id.guideHeroArt)) {
            activity.findViewById<ImageView>(id).apply {
                setImageResource(R.drawable.starry_hero)
                scaleType = ImageView.ScaleType.FIT_CENTER
                updateLayoutParams<ViewGroup.LayoutParams> {
                    width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = heroHeight
                }
                isVisible = true
            }
        }
        activity.findViewById<TextView>(R.id.welcomeTitle).gravity = Gravity.CENTER
        activity.findViewById<TextView>(R.id.welcomeSubtitle).gravity = Gravity.CENTER
        activity.findViewById<TextView>(R.id.setupProgressText).setTextColor(cyan)
        activity.findViewById<View>(R.id.guideSaveIllustration).isVisible = false
        activity.findViewById<View>(R.id.starryTokenExample).isVisible = true
        activity.findViewById<TextView>(R.id.tokenGuideHeading).setTextColor(cyan)

        // 保留长文阅读对比度，露出窗口星空。其它主题沿用黑底白字。
        activity.findViewById<View>(R.id.developerGuideScreen).background = null
        activity.findViewById<TextView>(R.id.developerGuideTitle).setTextColor(cyan)
        activity.findViewById<TextView>(R.id.developerManualText).apply {
            setBackgroundResource(R.drawable.starry_route_card)
            val inset = activity.dp(16)
            setPadding(inset, inset, inset, inset)
            updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = activity.dp(12)
                bottomMargin = activity.dp(64)
            }
        }
    }

    private fun Activity.dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
