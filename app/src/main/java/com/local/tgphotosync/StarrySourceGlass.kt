package com.local.tgphotosync

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.graphics.ColorUtils

/** 来源区的流光玻璃。选中、焦点、按下状态均来自原控件，背景不处理点击。 */
internal class StarrySourceGlass(view: View) : Drawable(), SourceSurface {
    private val density = view.resources.displayMetrics.density
    private val audio = view.id == R.id.cbRealtimeSourceRecording
    private val album = view.id == R.id.navOverview
    private val tile = !audio && !album
    private val palette = when (view.id) {
        R.id.cbRealtimeSourceCamera -> 0x5CCCFF to 0x8B93FF
        R.id.cbRealtimeSourceScreenshot -> 0x7EAAFF to 0xA181FF
        R.id.cbRealtimeSourceDownload -> 0xB97AFF to 0xDD84FF
        R.id.cbRealtimeSourceOther -> 0xF58BDB to 0xB680FF
        R.id.cbRealtimeSourceRecording -> 0xA38BFF to 0xF58BDB
        else -> 0x78B2FF to 0xB97AFF
    }
    private val primaryColor = palette.first
    private val secondaryColor = palette.second
    override val iconColor = ColorUtils.blendARGB(primaryColor or Color.BLACK, Color.WHITE, .48f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val card = RectF()
    private val horizon = Path()
    private var base: Shader? = null
    private var glow: Shader? = null
    private var rim: Shader? = null
    private var accent: Shader? = null
    private var checked = false

    var locked = false
        set(value) {
            if (value == field) return
            field = value
            invalidateSelf()
        }

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val next = android.R.attr.state_checked in state
        if (next != checked) {
            checked = next
            updateGradients()
        }
        return true
    }

    override fun onBoundsChange(bounds: Rect) {
        card.set(.75f, .75f, bounds.width() / density - .75f, bounds.height() / density - .75f)
        updateGradients()
    }

    private fun updateGradients() {
        if (card.isEmpty) return
        val w = card.right
        val h = card.bottom
        val clamp = Shader.TileMode.CLAMP
        val active = !tile || checked
        val colors = when {
            album -> intArrayOf(0xAB24355A.toInt(), 0xBD211941.toInt(), 0xAA372064.toInt())
            audio -> intArrayOf(0xAC303156.toInt(), 0x9E16152E.toInt(), 0x833F234E.toInt())
            checked -> intArrayOf(0xC1212852.toInt(), 0xA9111431.toInt(), 0x8E18163B.toInt())
            else -> intArrayOf(0x842F3353.toInt(), 0xB110102C.toInt())
        }
        base = LinearGradient(0f, 0f, w, h, colors, null, clamp)
        glow = if (active) RadialGradient(
            w * (if (tile) .27f else .05f), 0f, w * (if (tile) .88f else .46f),
            ColorUtils.setAlphaComponent(primaryColor, if (tile) 86 else 46), primaryColor, clamp
        ) else null
        val edge = if (active) intArrayOf(
            if (tile) Color.WHITE else ColorUtils.setAlphaComponent(primaryColor, 195),
            ColorUtils.setAlphaComponent(primaryColor, if (tile) 192 else 68),
            Color.TRANSPARENT, ColorUtils.setAlphaComponent(secondaryColor, 40),
            ColorUtils.setAlphaComponent(secondaryColor, 185)
        ) else intArrayOf(0x70A8BCF8, 0x10BDB2FF, 0x04FFFFFF, 0x55A6A1DE)
        rim = LinearGradient(0f, 0f, w, h, edge, null, clamp)
        accent = when {
            album -> {
                horizon.rewind()
                horizon.moveTo(w * .56f, h)
                horizon.quadTo(w * .79f, h - 35f, w - 8f, h - 24f)
                LinearGradient(w * .58f, 0f, w, 0f, intArrayOf(0x009EDBFF, 0x969EDBFF.toInt(), 0x00FEC6FF), null, clamp)
            }
            audio -> LinearGradient(w - 54f, 0f, w - 15f, 0f,
                if (checked) 0xFF497AD9.toInt() else 0xFF403C62.toInt(),
                if (checked) 0xFF9560EB.toInt() else 0xFF252641.toInt(), clamp)
            else -> LinearGradient(0f, 5f, 0f, 22f, Color.WHITE, primaryColor or Color.BLACK, clamp)
        }
    }

    override fun draw(canvas: Canvas) {
        if (card.isEmpty) return
        val saved = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(density, density)
        val radius = if (tile && card.width() < 74f) 17f else 20f
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.shader = base
        canvas.drawRoundRect(card, radius, radius, paint)
        // 锁定只降低高光，不让文字、对勾和开关一起褪色。
        paint.alpha = if (locked || android.R.attr.state_enabled !in state) 194 else 255
        if (glow != null) {
            paint.shader = glow
            canvas.drawRoundRect(card, radius, radius, paint)
        }
        val focus = android.R.attr.state_focused in state
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (focus) 2f else 1f
        paint.shader = if (focus) null else rim
        if (focus) paint.color = 0xFFE4F4FF.toInt()
        canvas.drawRoundRect(card, radius, radius, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
        if (android.R.attr.state_pressed in state) {
            paint.color = 0x33FFFFFF
            canvas.drawRoundRect(card, radius, radius, paint)
        }
        paint.color = Color.WHITE
        if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            canvas.translate(bounds.width() / density, 0f)
            canvas.scale(-1f, 1f)
        }
        when {
            audio -> drawSwitch(canvas)
            album -> if (card.width() > 260f) {
                paint.style = Paint.Style.STROKE
                paint.shader = accent
                paint.strokeWidth = 1.1f
                canvas.drawPath(horizon, paint)
            }
            else -> drawCheck(canvas)
        }
        canvas.restoreToCount(saved)
    }

    private fun drawCheck(canvas: Canvas) {
        val small = card.width() < 74f
        val r = if (small) 6.5f else 7.5f
        val y = r + if (small) 5f else 7f
        val x = card.right - y
        if (checked) {
            paint.shader = accent
            canvas.drawCircle(x, y, r, paint)
            canvas.translate(x, y)
            paint.shader = null
            paint.color = 0xFF141235.toInt()
            paint.strokeWidth = 2f
            canvas.drawLine(-3.3f, 0f, -.8f, 2.5f, paint)
            canvas.drawLine(-.8f, 2.5f, 3.4f, -2.5f, paint)
        } else {
            paint.color = 0xA8A7AFDB.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.25f
            canvas.drawCircle(x, y, r, paint)
        }
    }

    private fun drawSwitch(canvas: Canvas) {
        val x = card.right - 54f
        val y = card.centerY()
        paint.shader = accent
        canvas.drawRoundRect(x, y - 11.5f, x + 39f, y + 11.5f, 11.5f, 11.5f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = 0x68D0D7FF
        canvas.drawRoundRect(x, y - 11.5f, x + 39f, y + 11.5f, 11.5f, 11.5f, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (checked) Color.WHITE else 0xFFCED2F3.toInt()
        canvas.drawCircle(x + if (checked) 27.5f else 11.5f, y, 8.5f, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
