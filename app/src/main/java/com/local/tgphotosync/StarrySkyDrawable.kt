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

/** 内页静态星弧。按宽度等比显示原图，从标题向下渐隐，正文后方保持深色。 */
internal class StarrySkyDrawable(context: Context) : Drawable() {
    // 由资源系统共享位图。每个窗口只持有自己的绘制边界和渐变。
    private val orbit = requireNotNull(ContextCompat.getDrawable(context, R.drawable.flight_orbit))
    private val top = ContextCompat.getColor(context, R.color.starry_sky_top)
    private val middle = ContextCompat.getColor(context, R.color.starry_sky_middle)
    private val bottom = ContextCompat.getColor(context, R.color.starry_sky_bottom)
    private val glow = ContextCompat.getColor(context, R.color.starry_sky_glow)
    private val fadeEnd = 0.59f
    private val basePaint = Paint().apply { color = bottom }
    private val fadePaint = Paint(Paint.DITHER_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(top, top, middle, bottom),
            floatArrayOf(0f, 0.16f, 0.31f, fadeEnd),
            Shader.TileMode.CLAMP
        )
    }
    private val glowPaint = Paint(Paint.DITHER_FLAG).apply {
        shader = RadialGradient(
            0f, 0f, 1f, glow, ColorUtils.setAlphaComponent(glow, 0), Shader.TileMode.CLAMP
        )
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val height = bounds.width() * orbit.intrinsicHeight / orbit.intrinsicWidth
        orbit.setBounds(bounds.left, bounds.top, bounds.right, bounds.top + height)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val save = canvas.save()
        canvas.clipRect(b)
        canvas.drawRect(b, basePaint)
        // 窄分屏下让渐变在原图底边之前结束，避免出现横向接缝。
        val height = minOf(b.height().toFloat(), orbit.bounds.height() / fadeEnd)
        canvas.clipRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + height * fadeEnd)
        orbit.draw(canvas)
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.scale(b.width().toFloat(), height)
        canvas.drawRect(0f, 0f, 1f, 1f, fadePaint)
        canvas.translate(0.98f, 0.05f)
        canvas.scale(0.64f, 0.26f)
        canvas.drawCircle(0f, 0f, 1f, glowPaint)
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
