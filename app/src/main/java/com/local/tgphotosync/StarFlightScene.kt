package com.local.tgphotosync

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.graphics.withSave
import kotlin.math.roundToInt

/** 仅给星空主题接入帧时钟。页面不可见、窗口失焦或系统关闭动画时不循环绘制。 */
internal class StarFlightScene(context: Context, attrs: AttributeSet) : ScrollView(context, attrs) {
    private val sky by lazy { FlightSky(context) }
    private lateinit var skyLayer: View
    private val nextFrame = Runnable {
        skyLayer.invalidate()
        invalidate()
    }
    private var motionEnabled = true
    private val aircraft by lazy { FlightAircraft(context) }
    private val bounds = Rect()
    private val heroBounds = Rect()
    private val dp = resources.displayMetrics.density
    private val tint = ArgbEvaluator()
    private lateinit var hero: View
    private lateinit var control: FlightButton
    private lateinit var clock: TextView
    private var wide = false
    private var position = 0f
    private var seconds = 0f
    private var lastFrame = 0L
    private var lastElapsed = -1L
    var started = false
        private set
    var running = false
        private set

    fun bind(wasStarted: Boolean) {
        started = wasStarted
        // 星空跨越状态栏、滚动区和底部导航。只移动内容，不让滚动区裁掉背景。
        skyLayer = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                sky.draw(canvas, width, height, if (ValueAnimator.areAnimatorsEnabled()) seconds else 0f, eased())
            }
        }.apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isVisible = this@StarFlightScene.isShown
        }
        rootView.findViewById<FrameLayout>(R.id.mainContentRoot).addView(skyLayer, 0)
        control = findViewById(R.id.btnOverviewRealtime)
        clock = findViewById(R.id.starFlightClock)
        val counts = findViewById<TextView>(R.id.tvHomeSessionCounts)
        val column = counts.parent as android.widget.LinearLayout
        column.removeView(counts)
        column.addView(counts, column.indexOfChild(clock) + 1)
        wide = findViewById<View>(R.id.homeHeroArt) == null
        hero = findViewById(if (wide) R.id.flightWing else R.id.homeHeroArt)
        hero.visibility = VISIBLE
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitHero() }
    }

    fun render(elapsed: Long?, configured: Boolean) {
        running = elapsed != null
        started = started || running
        control.render(started, configured)
        clock.isVisible = running
        if (elapsed != null && lastElapsed != elapsed) {
            clock.text = control.text.toString().substringAfterLast(' ')
            val peak = (elapsed / 3600f).coerceIn(0f, 1f)
            clock.setTextColor(tint.evaluate(peak, 0xfff2f4ff.toInt(), 0xffd39bff.toInt()) as Int)
            clock.setShadowLayer((3f + 6f * peak) * dp, 0f, 0f, 0xcc975bff.toInt())
        }
        lastElapsed = elapsed ?: -1L
        if (running != (position == 1f)) invalidate()
    }

    // 根据真实控件高度为启动清单、警告和主按钮预留空间，字体放大时先收起插画。
    private fun fitHero() {
        if (height <= 0 || control.height <= 0) return
        val available = height - paddingTop - paddingBottom - verticalFadingEdgeLength
        val target = if (wide) {
            val column = hero.parent as View
            (available - column.height + hero.height).coerceIn(0, (height * .82f).toInt())
        } else {
            control.getDrawingRect(bounds)
            findViewById<android.view.ViewGroup>(R.id.homeScrollContent)
                .offsetDescendantRectToMyCoords(control, bounds)
            val room = (available - (bounds.bottom - hero.height) - (4 * dp).roundToInt()).coerceAtLeast(0)
            val idle = minOf(resources.getDimensionPixelSize(R.dimen.home_hero_height), (height * .32f).toInt())
            val active = (room - 10 * dp).coerceAtLeast(0f)
            (idle + (active - idle) * eased()).roundToInt().coerceIn(0, room)
        }
        if (hero.layoutParams.height != target) {
            hero.updateLayoutParams { height = target }
        }
    }

    private fun eased() = position * position * (3f - 2f * position)

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        lastFrame = 0
        removeCallbacks(nextFrame)
        if (hasWindowFocus) invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (::skyLayer.isInitialized) skyLayer.isVisible = isVisible
        removeCallbacks(nextFrame)
        lastFrame = 0
        if (isVisible) invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!::hero.isInitialized) return super.dispatchDraw(canvas)
        val motion = ValueAnimator.areAnimatorsEnabled()
        val loop = motion && isShown && hasWindowFocus() && windowVisibility == VISIBLE
        val now = drawingTime
        // 低帧率下展开和收起仍使用实际经过时间，粒子位移单独限幅以避免跳动。
        val dt = if (loop && lastFrame > 0) (now - lastFrame).coerceIn(0L, 1600L) * .001f else 0f
        lastFrame = if (loop) now else 0
        seconds += dt.coerceAtMost(.08f)
        val before = position
        position = when {
            !motion -> if (running) 1f else 0f
            running -> (position + dt / 1.55f).coerceAtMost(1f)
            else -> (position - dt / 1.15f).coerceAtLeast(0f)
        }
        if (before != position) fitHero()
        val progress = eased()
        val time = if (motion) seconds else 0f
        // 在同一个回调里刷新两层。绘制过程中立即刷新兄弟视图会让低帧率设备无法进入空闲。
        if (motionEnabled && !motion) skyLayer.postInvalidateOnAnimation()
        motionEnabled = motion
        if (hero.height > dp * 48f) {
            hero.getDrawingRect(heroBounds)
            offsetDescendantRectToMyCoords(hero, heroBounds)
            val size = minOf((220f + 110f * progress) * dp, hero.width * .91f, hero.height * 1.13f)
            val x = heroBounds.exactCenterX() + size * .06f * progress
            val y = heroBounds.exactCenterY() - size * (.025f + .065f * progress)
            canvas.withSave {
                // 装饰可以延伸到屏幕边缘。横屏仍须避开另一栏的操作区。
                clipRect(
                    if (wide && layoutDirection == LAYOUT_DIRECTION_RTL) heroBounds.left else 0,
                    heroBounds.top,
                    if (wide && layoutDirection != LAYOUT_DIRECTION_RTL) heroBounds.right else this@StarFlightScene.width,
                    heroBounds.bottom
                )
                aircraft.draw(this, x, y, size, time, progress)
            }
        }
        control.tick(time)
        super.dispatchDraw(canvas)
        removeCallbacks(nextFrame)
        if (loop) {
            if (position > 0f || running) postOnAnimation(nextFrame)
            else postDelayed(nextFrame, 42L)
        }
    }
}
