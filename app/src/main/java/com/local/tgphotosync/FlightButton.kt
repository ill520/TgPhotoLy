package com.local.tgphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.widget.Button
import android.widget.FrameLayout
import android.view.Gravity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.updateLayoutParams
import kotlin.math.roundToInt

/** 同一个原生按钮承接触摸、焦点和读屏动作。动画不触发同步，也不代替启动校验。 */
internal class FlightButton(context: Context, attrs: AttributeSet) : AppCompatButton(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val vortex by lazy { FlightVortex() }
    private val surface = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val arrow = Path()
    private var enabledScene = false
    private var seconds = 0f
    private var title = ""
    private var gradient: LinearGradient? = null
    private var caption: CharSequence = ""

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun render(started: Boolean, configured: Boolean) {
        if (!enabledScene) {
            enabledScene = true
            background = null
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
            isFocusable = true
        }
        val action = when {
            isActivated -> text.toString().substringBefore('\n')
            !configured -> context.getString(R.string.flight_configure)
            started -> context.getString(R.string.flight_continue)
            else -> context.getString(R.string.flight_start)
        }
        if (action == title) return
        title = action
        contentDescription = action
        val scale = resources.configuration.fontScale.coerceAtLeast(1f)
        val compact = resources.configuration.screenHeightDp < 450
        updateLayoutParams<FrameLayout.LayoutParams> {
            gravity = Gravity.CENTER
            width = FrameLayout.LayoutParams.WRAP_CONTENT
            height = (dp * if (isActivated) (if (compact) 112f else 168f) else 58f * scale).roundToInt()
        }
        updateArtwork(width, height)
        invalidate()
    }

    fun tick(time: Float) {
        if (seconds == time) return
        seconds = time
        if (isActivated) invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (enabledScene) {
            val preferred = when {
                isActivated -> 288f
                title == context.getString(R.string.flight_continue) -> 184f
                else -> 216f
            }
            val scale = if (isActivated) 1f else resources.configuration.fontScale.coerceAtLeast(1f)
            setMeasuredDimension(resolveSize((preferred * dp * scale).roundToInt(), widthMeasureSpec), measuredHeight)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (enabledScene) updateArtwork(w, h)
    }

    private fun updateArtwork(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || isActivated) return
        gradient = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xff2755ac.toInt(), 0xff6546bd.toInt(), 0xff913f9e.toInt()), null, Shader.TileMode.CLAMP)
        label.textSize = minOf(textSize, h * .41f)
        val room = (w - 48 * dp).coerceAtLeast(1f)
        val needed = label.measureText(title).coerceAtLeast(1f)
        if (needed > room) label.textSize *= (room / needed).coerceAtLeast(.72f)
        caption = TextUtils.ellipsize(title, label, room, TextUtils.TruncateAt.END)
        val x = (w - label.measureText(caption, 0, caption.length)) / 2 - 16 * dp
        val y = h * .5f
        arrow.rewind()
        arrow.moveTo(x, y - 7 * dp)
        arrow.lineTo(x + 11 * dp, y)
        arrow.lineTo(x, y + 7 * dp)
        arrow.close()
    }

    override fun onDraw(canvas: Canvas) {
        if (!enabledScene) return super.onDraw(canvas)
        val x = width * .5f
        val y = height * .5f
        if (isActivated) {
            vortex.draw(canvas, x, y, minOf(x / 1.36f, y / .81f), seconds, isPressed)
        } else {
            surface.style = Paint.Style.FILL
            surface.shader = gradient
            surface.alpha = if (!isEnabled) 95 else if (isPressed) 160 else 255
            canvas.drawRoundRect(dp, dp, width - dp, height - dp, y, y, surface)
            surface.shader = null
            label.alpha = if (isEnabled) 255 else 150
            canvas.drawPath(arrow, label)
            val baseline = y - (label.ascent() + label.descent()) / 2
            canvas.drawText(caption, 0, caption.length, x + 10 * dp - label.measureText(caption, 0, caption.length) / 2,
                baseline, label)
        }
        if (!isActivated || isFocused) {
            surface.style = Paint.Style.STROKE
            surface.strokeWidth = (if (isFocused) 2f else 1f) * dp
            surface.color = if (isFocused) Color.WHITE else 0x94e2ccff.toInt()
            canvas.drawRoundRect(dp, dp, width - dp, height - dp, y, y, surface)
        }
    }
}
