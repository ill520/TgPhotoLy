package com.local.tgphotosync

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.PathParser
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import kotlin.math.roundToInt

/** 三个入口和选中状态仍归 MainActivity 管理。系统栏、刘海和输入法沿用 GlassWindowHelper。 */
internal class StarArcNavigation(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    companion object {
        fun install(activity: Activity) {
            if (Appearance.current(activity) != Appearance.STARRY) return
            activity.findViewById<StarArcNavigation>(R.id.mainBottomNav).enableOrbit()
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private var orbit: Orbit? = null
    private var selectedTab: View? = null
    private var position = 0f
    private var travel: ValueAnimator? = null

    private fun enableOrbit() {
        if (orbit != null) return
        background = null
        setWillNotDraw(false)
        gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
        updatePadding(top = dp(20))
        val colors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(Color.WHITE, MUTED)
        )
        val buttonRole = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        val compact = resources.configuration.screenHeightDp <= 710 || resources.configuration.screenWidthDp <= 350
        for (index in 0 until childCount) {
            val tab = getChildAt(index) as LinearLayout
            val holder = tab.getChildAt(0) as ViewGroup
            val icon = holder.getChildAt(0) as ImageView
            val label = tab.getChildAt(1) as TextView
            tab.minimumHeight = dp(if (compact) 48 else 50)
            tab.updatePadding(top = dp(2), bottom = dp(2))
            tab.updateLayoutParams<LayoutParams> {
                weight = 0f
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            holder.background = null
            holder.updateLayoutParams<LayoutParams> { width = dp(24); height = dp(24) }
            icon.imageTintList = null
            icon.setImageDrawable(OrbitIcon(tab.id))
            label.updateLayoutParams<LayoutParams> { topMargin = dp(3) }
            label.includeFontPadding = false
            label.textSize = 13f
            label.setTextColor(colors)
            // 大字英文允许换行。整块可点击区域只提供一个本地化读屏节点。
            label.maxLines = 2
            label.gravity = Gravity.CENTER
            label.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            tab.contentDescription = label.text
            tab.setAccessibilityDelegate(buttonRole)
            if (tab.isSelected) {
                selectedTab = tab
                position = index.toFloat()
            }
        }
        orbit = Orbit()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (orbit != null && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
            val short = resources.configuration.screenHeightDp <= 560
            val margin = dp(if (available <= dp(350) || resources.configuration.screenHeightDp <= 710) 17 else 26)
            val rail = (available - 2 * margin).coerceIn(minOf(available, dp(144)), dp(if (short) 358 else 392))
            for (i in 0 until childCount) getChildAt(i).layoutParams.width = rail / childCount
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun childDrawableStateChanged(child: View) {
        super.childDrawableStateChanged(child)
        if (orbit == null) return
        invalidate() // 键盘焦点独立于当前页。
        if (!child.isSelected || child == selectedTab) return
        selectedTab = child
        travel?.cancel()
        val target = indexOfChild(child).toFloat()
        // 上一页可能仍标为选中。等 MainActivity 同步完三个入口再跟随键盘焦点。
        if (hasFocus() && !isInTouchMode && !child.isFocused) post {
            if (child.isSelected && hasFocus() && !isInTouchMode) child.requestFocus()
        }
        if (!isLaidOut || !isShown || !ValueAnimator.areAnimatorsEnabled()) {
            position = target
            return
        }
        // 快速切换时从光点的实际位置接续，不跳回上一站。
        travel = ValueAnimator.ofFloat(position, target).apply {
            duration = 220L
            interpolator = PathInterpolator(.22f, .75f, .28f, 1f)
            addUpdateListener {
                position = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) {
            travel?.end()
            travel = null
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val art = orbit ?: return
        val first = getChildAt(0)
        val last = getChildAt(childCount - 1)
        val left = minOf(first.left, last.left)
        val rail = maxOf(first.right, last.right) - left
        if (rail <= 0) return
        val x = if (first.left < last.left) position else childCount - 1 - position
        canvas.save()
        canvas.scale(density, density)
        art.draw(canvas, width / density, height / density, left / density, rail / density, x)
        focusedChild?.let {
            art.focus(canvas, it.left / density, it.top / density, it.right / density, it.bottom / density)
        }
        canvas.restore()
    }
}

private const val MUTED = 0xffc0c3e2.toInt()

/** 弧线取自第 16 稿，坐标为 dp。光点纵坐标与二次贝塞尔曲线共用同一个抛物线。 */
private class Orbit {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val arc = Path()
    private val leftLight = RadialGradient(0f, 0f, 1f, 0x225782ff, 0x005782ff, Shader.TileMode.CLAMP)
    private val rightLight = RadialGradient(0f, 0f, 1f, 0x22bc6fff, 0x00bc6fff, Shader.TileMode.CLAMP)
    private val horizonScale = Matrix()
    private var lastRail = 0f
    private val sky = LinearGradient(0f, 0f, 0f, 88f,
        intArrayOf(0x00161634, 0xc0100e2d.toInt(), 0xf008081d.toInt()), null, Shader.TileMode.CLAMP)
    private val horizon = LinearGradient(0f, 0f, 1f, 0f,
        intArrayOf(0x0077dfff, 0x948acbff.toInt(), 0x7ac8c4ff, 0x8fe0a6ff.toInt(), 0x00dbbfff),
        floatArrayOf(0f, .18f, .5f, .82f, 1f), Shader.TileMode.CLAMP)
    private val glow = RadialGradient(0f, 0f, 1f,
        intArrayOf(0x6384b9ff, 0x309281ff, 0x009281ff), floatArrayOf(0f, .54f, 1f), Shader.TileMode.CLAMP)
    private val lens = LinearGradient(-1f, 0f, 1f, 0f,
        intArrayOf(0x0093deff, 0xff93deff.toInt(), Color.WHITE, 0xffe4c5ff.toInt(), 0x00e4c5ff),
        floatArrayOf(0f, .34f, .5f, .7f, 1f), Shader.TileMode.CLAMP)
    private val star = PathParser.createPathFromPathData("M0 -4.5L1 -1 4.5 0 1 1 0 4.5 -1 1 -4.5 0 -1 -1Z")

    fun draw(canvas: Canvas, width: Float, height: Float, left: Float, rail: Float, station: Float) {
        paint.style = Paint.Style.FILL
        paint.shader = sky
        arc.rewind()
        arc.moveTo(0f, 18f)
        arc.quadTo(width / 2f, -10f, width, 18f)
        arc.lineTo(width, height)
        arc.lineTo(0f, height)
        arc.close()
        canvas.drawPath(arc, paint)
        canvas.save()
        canvas.clipPath(arc)
        canvas.translate(width * .18f, 6f)
        canvas.scale(width * .4f, 48f)
        paint.shader = leftLight
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.translate(1.6f, 0f)
        paint.shader = rightLight
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restore()

        canvas.save()
        canvas.translate(left, 6f)
        // 仅缩放渐变，保证宽屏上的线宽仍为 1dp。
        if (rail != lastRail) {
            horizonScale.setScale(rail, 1f)
            horizon.setLocalMatrix(horizonScale)
            lastRail = rail
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.shader = horizon
        arc.rewind()
        arc.moveTo(0f, 12f)
        arc.quadTo(.5f * rail, -12f, rail, 12f)
        canvas.drawPath(arc, paint)

        val offset = station - 1f
        val slot = rail / 3f
        val rise = 16f / 3f * offset * offset
        canvas.translate(slot * (station + .5f), rise)
        paint.style = Paint.Style.FILL
        paint.shader = glow
        canvas.save()
        // 使光晕在导航栏上边缘自然归零，避免选中项上方出现水平切面。
        canvas.translate(0f, 14f - rise)
        canvas.scale(.54f * slot, 20f)
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restore()
        canvas.save()
        canvas.rotate(5f * offset)
        canvas.scale(.34f * slot, 1f)
        paint.shader = lens
        canvas.drawOval(-1f, -1f, 1f, 1f, paint)
        canvas.restore()
        paint.shader = null
        paint.color = 0xffeffbff.toInt()
        canvas.drawPath(star, paint)
        canvas.restore()
    }

    fun focus(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = 0xffb9edff.toInt()
        canvas.drawRoundRect(left + 2, top + 2, right - 2, bottom - 2, 16f, 16f, paint)
    }
}

private class OrbitIcon(tab: Int) : Drawable() {
    private val face = when (tab) {
        R.id.navHome -> PathParser.createPathFromPathData("M3 10.7a3 3 0 0 1 1.1-2.3l6.2-5.1a2.7 2.7 0 0 1 3.4 0l6.2 5.1a3 3 0 0 1 1.1 2.3v7.4a3 3 0 0 1-3 3h-3.1v-5.2a2.9 2.9 0 0 0-5.8 0v5.2H6a3 3 0 0 1-3-3Z")
        R.id.navRecords -> Path().apply { addCircle(12f, 12f, 9.2f, Path.Direction.CW) }
        else -> PathParser.createPathFromPathData("M10.4 1.8h3.2l.6 2.1 1.9.8 1.95-1.05 2.3 2.3L19.3 7.9l.8 1.9 2.1.6v3.2l-2.1.6-.8 1.9 1.05 1.95-2.3 2.3-1.95-1.05-1.9.8-.6 2.1h-3.2l-.6-2.1-1.9-.8-1.95 1.05-2.3-2.3L4.7 16.1l-.8-1.9-2.1-.6v-3.2l2.1-.6.8-1.9-1.05-1.95 2.3-2.3L7.9 4.7l1.9-.8ZM15.8 12a3.8 3.8 0 1 0-7.6 0 3.8 3.8 0 1 0 7.6 0Z").apply { fillType = Path.FillType.EVEN_ODD }
    }
    private val hands = if (tab == R.id.navRecords) PathParser.createPathFromPathData("M12 6.6v5.7l3.6 2.05") else null
    private val ice = LinearGradient(3f, 2f, 19f, 22f,
        intArrayOf(Color.WHITE, 0xffafe5ff.toInt(), 0xffd8b6ff.toInt()), floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
    private val aura = RadialGradient(12f, 12f, 14f, 0x758fb8ff, 0x008fb8ff, Shader.TileMode.CLAMP)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var selected = false
    private var iconAlpha = 255

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val active = android.R.attr.state_selected in state
        if (selected == active) return false
        selected = active
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
        val scale = minOf(bounds.width(), bounds.height()) * 22f / (24f * 24f)
        canvas.scale(scale, scale)
        canvas.translate(-12f, if (selected) -13f else -12f)
        paint.color = if (selected) Color.WHITE else MUTED
        paint.alpha = iconAlpha
        if (selected) {
            paint.shader = aura
            paint.style = Paint.Style.FILL
            canvas.drawCircle(12f, 12f, 14f, paint)
        }
        paint.shader = if (selected) ice else null
        paint.style = if (selected) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        paint.strokeWidth = if (selected) 1.1f else 1.75f
        canvas.drawPath(face, paint)
        if (hands != null) {
            paint.shader = null
            paint.color = if (selected) 0xff343269.toInt() else MUTED
            paint.alpha = iconAlpha
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (selected) 2.1f else 1.75f
            canvas.drawPath(hands, paint)
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        iconAlpha = alpha
        invalidateSelf()
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }
    @Deprecated("Deprecated in Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
