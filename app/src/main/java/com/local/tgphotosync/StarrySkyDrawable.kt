package com.local.tgphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * 星空主题的窗口背景：深藏蓝竖向渐变、上方一团柔和蓝光，加上位置固定的稀疏星点与少量十字星光。
 *
 * 星点按屏幕面积分布、按固定种子生成，每次打开位置都一样；直接画在画布上，不生成整屏大图，
 * 屏幕比例变化时星点也不会被拉成椭圆。窗口背景只在界面重建时重绘，开销很小。
 */
internal class StarrySkyDrawable(context: Context) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val top = ContextCompat.getColor(context, R.color.starry_sky_top)
    private val middle = ContextCompat.getColor(context, R.color.starry_sky_middle)
    private val bottom = ContextCompat.getColor(context, R.color.starry_sky_bottom)
    private val glow = ContextCompat.getColor(context, R.color.starry_sky_glow)
    private val skyPaint = Paint(Paint.DITHER_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparklePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    private class Star(val x: Float, val y: Float, val radiusDp: Float, val alpha: Int, val tint: Int)

    private var stars: List<Star> = emptyList()
    private var sparkles: List<Star> = emptyList()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        skyPaint.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(top, middle, bottom),
            floatArrayOf(0f, 0.46f, 1f), Shader.TileMode.CLAMP)
        val glowRadius = max(w, h) * 0.55f
        glowPaint.shader = RadialGradient(w * 0.62f, h * 0.24f, glowRadius,
            intArrayOf(glow, ColorUtils.setAlphaComponent(glow, 0)), null, Shader.TileMode.CLAMP)
        // 每 1 万平方 dp 约 7 颗星；同一屏幕尺寸下位置固定。
        val areaDp = (w / density) * (h / density)
        val random = Random(20261216)
        val white = 0xFFFFFFFF.toInt()
        val ice = 0xFFBFDFFF.toInt()
        stars = List(min(260, (areaDp / 10_000f * 7f).toInt())) {
            Star(random.nextFloat() * w, random.nextFloat() * h,
                0.45f + random.nextFloat() * random.nextFloat() * 1.15f,
                40 + random.nextInt(170), if (random.nextInt(3) == 0) ice else white)
        }
        sparkles = List(min(9, (areaDp / 60_000f).toInt() + 3)) {
            Star(random.nextFloat() * w, random.nextFloat() * h * 0.8f, 3.5f + random.nextFloat() * 3f,
                120 + random.nextInt(90), white)
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val save = canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.drawRect(0f, 0f, b.width().toFloat(), b.height().toFloat(), skyPaint)
        canvas.drawRect(0f, 0f, b.width().toFloat(), b.height().toFloat(), glowPaint)
        for (star in stars) {
            starPaint.color = ColorUtils.setAlphaComponent(star.tint, star.alpha)
            canvas.drawCircle(star.x, star.y, star.radiusDp * density, starPaint)
        }
        // 十字星光：中心一点亮光，四个方向细长渐隐的光线。
        for (star in sparkles) {
            val arm = star.radiusDp * density
            sparklePaint.strokeWidth = 0.9f * density
            sparklePaint.shader = RadialGradient(star.x, star.y, arm,
                intArrayOf(ColorUtils.setAlphaComponent(star.tint, star.alpha), 0x00FFFFFF), null, Shader.TileMode.CLAMP)
            canvas.drawLine(star.x - arm, star.y, star.x + arm, star.y, sparklePaint)
            canvas.drawLine(star.x, star.y - arm, star.x, star.y + arm, sparklePaint)
            sparklePaint.shader = null
            starPaint.color = ColorUtils.setAlphaComponent(star.tint, star.alpha)
            canvas.drawCircle(star.x, star.y, 1.1f * density, starPaint)
        }
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
