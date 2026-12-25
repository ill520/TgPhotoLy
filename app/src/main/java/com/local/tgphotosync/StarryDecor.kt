package com.local.tgphotosync

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding

/**
 * 主页装饰。来源小卡和历史入口四套主题共用排版，各用自己的底面，其余装饰只属于星空。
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
        decorateSources(activity)
        if (!isActive(activity)) return decorateRouteRow(activity)
        decorateBackgroundStatus(activity)
        decorateRouteCard(activity)
        decorateGuides(activity)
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

    private fun surface(view: View): Drawable =
        if (Appearance.current(view.context) == Appearance.STARRY) StarrySourceGlass(view) else SkinSourceCard(view)

    private fun ink(activity: Activity) =
        ContextCompat.getColor(activity, if (isActive(activity)) R.color.starry_ink else R.color.app_ink)

    private fun softInk(activity: Activity, starry: Int) =
        if (isActive(activity)) starry else ContextCompat.getColor(activity, R.color.app_muted)

    /** 四个照片来源排成等宽小卡，录音和历史相册各占一行。各主题只换底面画法。 */
    private fun decorateSources(activity: Activity) {
        val group = activity.findViewById<FrostedGlassLayout>(R.id.homeSyncContent) ?: return
        group.bareSurface = true
        group.updatePadding(left = 0, right = 0, top = activity.dp(4), bottom = 0)
        val config = activity.resources.configuration
        val compact = config.screenWidthDp <= 350 || config.screenHeightDp <= 710
        group.findViewById<TextView>(R.id.homeSourceTitle).apply {
            setTextColor(ink(activity))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(activity.dp(2), 0, 0, activity.dp(8))
        }
        val textColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ink(activity), softInk(activity, 0xFFC8CBEA.toInt()))
        )
        val tiles = listOf(
            R.id.cbRealtimeSourceCamera to R.drawable.ic_source_camera,
            R.id.cbRealtimeSourceScreenshot to R.drawable.ic_source_screenshot,
            R.id.cbRealtimeSourceDownload to R.drawable.ic_source_download,
            R.id.cbRealtimeSourceOther to R.drawable.ic_source_folder
        )
        val strip = group.findViewById<LinearLayout>(R.id.homePhotoStrip)
        // 横向滚动容器会让长英文标签按无限宽测量。星空主题直接把原控件排进可用宽度。
        (strip.parent as? HorizontalScrollView)?.let { scroller ->
            val row = scroller.parent as LinearLayout
            row.getChildAt(0).isVisible = false
            scroller.removeView(strip)
            scroller.isVisible = false
            row.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        strip.isBaselineAligned = false
        for ((index, pair) in tiles.withIndex()) {
            val box = strip.findViewById<CheckBox>(pair.first)
            styleTile(activity, box, pair.second, textColors, compact)
            box.minHeight = activity.dp(if (compact) 76 else 86)
            box.updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
                // 整行随最长标签增高，保留四项一致的触控区域。
                height = ViewGroup.LayoutParams.MATCH_PARENT
                val halfGap = activity.dp(if (compact) 3 else 5)
                marginStart = if (index == 0) 0 else halfGap
                marginEnd = if (index == tiles.lastIndex) 0 else halfGap
            }
        }
        group.findViewById<CheckBox>(R.id.cbRealtimeSourceRecording)?.let { box ->
            (box.parent as? LinearLayout)?.apply {
                getChildAt(0)?.takeIf { it is ImageView }?.isVisible = false
                updatePadding(top = activity.dp(10))
            }
            box.buttonDrawable = null
            val glass = surface(box)
            box.background = glass
            box.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_starry_source_wave, 0, 0, 0)
            TextViewCompat.setCompoundDrawableTintList(box, ColorStateList.valueOf((glass as SourceSurface).iconColor))
            box.compoundDrawablePadding = activity.dp(if (compact) 8 else 10)
            box.setTextColor(ink(activity))
            box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            box.maxLines = Int.MAX_VALUE
            box.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            box.setPaddingRelative(activity.dp(if (compact) 11 else 15), activity.dp(8), activity.dp(64), activity.dp(8))
            box.updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
            box.minHeight = activity.dp(55)
        }
        group.findViewById<TextView>(R.id.tvRecordingSourceStatus).minHeight = activity.dp(48)
        decorateHistoryEntry(activity)
    }

    private fun styleTile(
        activity: Activity, box: CheckBox, @DrawableRes icon: Int,
        textColors: ColorStateList, compact: Boolean
    ) {
        box.buttonDrawable = null
        val glass = surface(box)
        box.background = glass
        val size = activity.dp(if (compact) 24 else 28)
        val glyph = ContextCompat.getDrawable(activity, icon)?.apply { setBounds(0, 0, size, size) }
        box.setCompoundDrawablesRelative(null, glyph, null, null)
        val iconColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf((glass as SourceSurface).iconColor, softInk(activity, 0xFFB2B8D5.toInt()))
        )
        TextViewCompat.setCompoundDrawableTintList(box, iconColors)
        box.compoundDrawablePadding = activity.dp(if (compact) 5 else 7)
        box.setTextColor(textColors)
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 13f else 14f)
        // 四等分卡片比原来的横向列表窄，长标签要允许换行并随内容增高。
        box.maxLines = Int.MAX_VALUE
        box.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NORMAL
        box.gravity = Gravity.CENTER
        box.minWidth = 0
        box.minimumWidth = 0
        box.setPadding(activity.dp(2), activity.dp(18), activity.dp(2), activity.dp(8))
    }

    private fun decorateHistoryEntry(activity: Activity) {
        val entry = activity.findViewById<LinearLayout>(R.id.navOverview) ?: return
        (entry.parent as? FrostedGlassLayout)?.apply {
            bareSurface = true
            setPadding(0, 0, 0, 0)
        }
        entry.background = surface(entry)
        entry.minimumHeight = activity.dp(70)
        entry.findViewById<ImageView>(R.id.homeHistoryArt).apply {
            background = null
            imageTintList = null
            scaleType = ImageView.ScaleType.FIT_XY
            setPadding(0, 0, 0, 0)
            setImageDrawable(if (isActive(activity)) sourceAlbumArtwork(resources) else SkinDecor.albumArtwork(activity))
        }
        entry.findViewById<TextView>(R.id.homeHistoryTitle).apply {
            setText(R.string.nav_overview)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        entry.findViewById<TextView>(R.id.homeHistoryDetail).apply {
            setTextColor(softInk(activity, 0xFFC8CBEA.toInt()))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        entry.findViewById<ImageView>(R.id.homeHistoryArrow).imageTintList = ColorStateList.valueOf(softInk(activity, 0xFFEDE5FF.toInt()))
    }

    private fun decorateRouteRow(activity: Activity) {
        val button = activity.findViewById<Button>(R.id.btnHomeLiveRouteSettings) ?: return
        button.background = SkinSourceCard(button)
        button.setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(10))
        button.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            marginStart = 0
            topMargin = activity.dp(12)
            bottomMargin = activity.dp(4)
        }
        button.minHeight = activity.dp(56)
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
