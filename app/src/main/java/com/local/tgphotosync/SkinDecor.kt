package com.local.tgphotosync

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RotateDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import androidx.core.graphics.withSave
import androidx.core.view.updatePadding

/** 来源卡背景。星空和其余三套主题各有画法，图标颜色由背景决定。 */
internal interface SourceSurface {
    val iconColor: Int
}

/** 浅色、深色、蓝粉白的底部导航、主按钮和主页场景。星空由原有类负责。 */
internal object SkinDecor {
    /** 在读取底部导航边距前调用。 */
    fun install(activity: Activity) {
        val skin = Appearance.current(activity)
        if (skin == Appearance.STARRY) return
        val nav = activity.findViewById<ViewGroup>(R.id.mainBottomNav)
        val density = activity.resources.displayMetrics.density
        nav.background = SkinNavBar(activity, skin)
        if (skin == Appearance.DARK) nav.updatePadding(top = (15 * density).toInt())
        for (index in 0 until nav.childCount) {
            (nav.getChildAt(index) as ViewGroup).getChildAt(0).background = SkinNavMark(activity, skin)
        }
        for (id in intArrayOf(R.id.btnOverviewRealtime, R.id.btnStart)) {
            activity.findViewById<Button>(id)?.background = SkinActionSurface(activity, skin)
        }
        activity.findViewById<SkinHeroView>(R.id.skinHero)
            ?.bind(activity.findViewById<ScrollView>(R.id.homeScreen), activity.findViewById(R.id.btnOverviewRealtime))
    }

    fun setRunning(activity: Activity, running: Boolean) {
        activity.findViewById<SkinHeroView>(R.id.skinHero)?.running = running
    }

    /** 历史相册入口的两张示意照片。 */
    fun albumArtwork(context: Context): LayerDrawable {
        val density = context.resources.displayMetrics.density
        val (first, second) = when (Appearance.current(context)) {
            Appearance.DARK -> samplePhoto(1, FILM_TONES[1], 160, 160) to samplePhoto(0, FILM_TONES[0], 160, 160)
            Appearance.FLAG -> samplePhoto(1, SODA_TONES[1], 160, 160) to samplePhoto(4, SODA_TONES[0], 160, 160)
            else -> samplePhoto(1, PAPER_TONES[1], 160, 160) to samplePhoto(3, PAPER_TONES[3], 160, 160)
        }
        val radius = dimension(context, R.attr.skinControlRadius).coerceAtMost(10 * density)
        fun dp(value: Int) = (value * density).toInt()
        return LayerDrawable(arrayOf(card(context.resources, first, radius, -12f), card(context.resources, second, radius, 7f))).apply {
            setLayerInset(0, dp(3), dp(4), dp(3), dp(9))
            setLayerInset(1, dp(5), dp(9), dp(1), dp(4))
        }
    }

    private fun card(resources: Resources, photo: Bitmap, radius: Float, angle: Float) = RotateDrawable().apply {
        val rim = 6f * photo.width / 40f / 2f
        Canvas(photo).drawRect(0f, 0f, photo.width.toFloat(), photo.height.toFloat(), Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = rim
            color = Color.WHITE
        })
        drawable = RoundedBitmapDrawableFactory.create(resources, photo).apply { cornerRadius = radius }
        fromDegrees = angle
        toDegrees = angle
        level = 10_000
    }

    fun color(context: Context, @AttrRes attribute: Int): Int {
        val value = TypedValue()
        check(context.theme.resolveAttribute(attribute, value, true))
        return value.data
    }

    fun dimension(context: Context, @AttrRes attribute: Int): Float {
        val value = TypedValue()
        check(context.theme.resolveAttribute(attribute, value, true))
        return value.getDimension(context.resources.displayMetrics)
    }
}

private abstract class SkinDrawable(protected val context: Context) : Drawable() {
    protected val density = context.resources.displayMetrics.density
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    protected fun color(id: Int) = ContextCompat.getColor(context, id)
    protected fun themed(@AttrRes attribute: Int) = SkinDecor.color(context, attribute)
    protected fun has(attribute: Int) = attribute in state

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return true
    }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val dp = density // 画布自带同名属性，先取出屏幕密度。
        canvas.withSave {
            translate(bounds.left.toFloat(), bounds.top.toFloat())
            scale(dp, dp)
            paint.shader = null
            paint.pathEffect = null
            paint.style = Paint.Style.FILL
            paint(this, bounds.width() / dp, bounds.height() / dp)
        }
    }
    protected abstract fun paint(canvas: Canvas, w: Float, h: Float)
}

/** 底栏底面：浅色是一张纸，深色是一段底片，蓝粉白是浮起的玻璃托盘。 */
private class SkinNavBar(context: Context, private val skin: Appearance) : SkinDrawable(context) {
    private val surface = color(R.color.bottom_nav_surface)
    private val line = color(R.color.app_line)
    private var edge: Shader? = null

    override fun onBoundsChange(bounds: Rect) {
        edge = if (skin == Appearance.FLAG) LinearGradient(0f, 0f, bounds.width() / density, 0f,
            intArrayOf(0xFF7FD9FF.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFA6C6.toInt()), null, Shader.TileMode.CLAMP) else null
    }

    override fun paint(canvas: Canvas, w: Float, h: Float) {
        paint.color = surface
        when (skin) {
            Appearance.DARK -> {
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.color = 0x73FFA631
                canvas.drawRect(0f, 0f, w, 1f, paint)
                paint.color = 0xFF2E2118.toInt()
                val count = (w / 18f).toInt()
                val gap = w / count
                for (i in 0 until count) canvas.drawRoundRect(i * gap + gap / 2 - 5f, 5f, i * gap + gap / 2 + 5f, 12f, 2f, 2f, paint)
            }
            Appearance.FLAG -> {
                canvas.drawRoundRect(0f, 1f, w, h + 40f, 28f, 28f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.6f
                paint.shader = edge
                canvas.drawRoundRect(.8f, .8f, w - .8f, h + 40f, 28f, 28f, paint)
            }
            else -> {
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.color = line
                canvas.drawRect(0f, 0f, w, 1f, paint)
            }
        }
    }
}

/** 当前入口的标记：荧光笔、亮起的取景框、泡泡。 */
private class SkinNavMark(context: Context, private val skin: Appearance) : SkinDrawable(context) {
    private val start = themed(R.attr.c_bottom_nav_indicator_start)
    private val end = themed(R.attr.c_bottom_nav_indicator_end)
    private val accent = color(R.color.app_accent)
    private val stroke = Path()

    override fun paint(canvas: Canvas, w: Float, h: Float) {
        if (!has(android.R.attr.state_selected)) return
        when (skin) {
            Appearance.LIGHT -> {
                paint.color = start
                stroke.rewind()
                stroke.moveTo(5f, h * .20f)
                stroke.quadTo(w * .45f, h * .02f, w - 3f, h * .12f)
                stroke.quadTo(w + 1f, h * .5f, w - 6f, h * .86f)
                stroke.quadTo(w * .5f, h * 1.02f, 3f, h * .90f)
                stroke.quadTo(-1f, h * .5f, 5f, h * .20f)
                stroke.close()
                canvas.drawPath(stroke, paint)
            }
            Appearance.DARK -> {
                paint.color = start
                canvas.drawRoundRect(4f, 0f, w - 4f, h, 3f, 3f, paint)
                paint.color = accent
                brackets(canvas, 4.75f, .75f, w - 4.75f, h - .75f, 7f, 1.5f, paint)
            }
            else -> {
                paint.shader = LinearGradient(0f, 0f, w, h, start, end, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(0f, 0f, w, h, h / 2, h / 2, paint)
                paint.shader = null
                paint.color = 0xB3FFFFFF.toInt()
                canvas.drawRoundRect(12f, 3.5f, w * .46f, 6.5f, 2f, 2f, paint)
            }
        }
    }
}

/** 取景框四角。 */
internal fun brackets(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, length: Float, width: Float, paint: Paint) {
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = width
    canvas.drawLine(l, t + length, l, t, paint); canvas.drawLine(l, t, l + length, t, paint)
    canvas.drawLine(r - length, t, r, t, paint); canvas.drawLine(r, t, r, t + length, paint)
    canvas.drawLine(l, b - length, l, b, paint); canvas.drawLine(l, b, l + length, b, paint)
    canvas.drawLine(r - length, b, r, b, paint); canvas.drawLine(r, b, r, b - length, paint)
    paint.style = Paint.Style.FILL
}

/** 开始同步的主按钮。运行时换成暂停配色，不改变文字和点击。 */
private class SkinActionSurface(context: Context, private val skin: Appearance) : SkinDrawable(context) {
    private val idle = intArrayOf(themed(R.attr.c_button_glow_blue), themed(R.attr.c_button_glow_aqua), themed(R.attr.c_button_glow_lilac))
    private val live = intArrayOf(themed(R.attr.c_button_glow_rose), themed(R.attr.c_button_glow_blush), themed(R.attr.c_button_glow_orchid))
    private val disabled = color(R.color.app_disabled_surface)
    private val ink = color(R.color.app_ink)
    private val on = color(R.color.app_on_accent)
    private val radius = SkinDecor.dimension(context, R.attr.skinControlRadius) / density

    override fun paint(canvas: Canvas, w: Float, h: Float) {
        val r = if (skin == Appearance.FLAG) minOf(h / 2, 34f) else radius
        val enabled = has(android.R.attr.state_enabled)
        val pressed = has(android.R.attr.state_pressed)
        if (enabled && skin != Appearance.DARK && !pressed) {
            // 底边的厚度，按下时收回。
            paint.color = ColorUtils.blendARGB(if (has(android.R.attr.state_activated)) live[2] else idle[2], Color.BLACK, if (skin == Appearance.FLAG) .12f else .3f)
            canvas.drawRoundRect(0f, 4f, w, h, r, r, paint)
        }
        val bottom = if (skin == Appearance.DARK) h else h - 3f
        val top = if (pressed && skin != Appearance.DARK) 3f else 0f
        if (enabled) {
            paint.color = Color.WHITE
            paint.shader = LinearGradient(0f, 0f, if (skin == Appearance.DARK) 0f else w, if (skin == Appearance.DARK) h else 0f,
                if (has(android.R.attr.state_activated)) live else idle, null, Shader.TileMode.CLAMP)
        } else paint.color = disabled
        canvas.drawRoundRect(0f, top, w, bottom + top.coerceAtMost(3f), r, r, paint)
        paint.shader = null
        if (enabled) when (skin) {
            Appearance.LIGHT -> { // 像缝在布标上的一圈线
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                paint.color = 0x8CFFFFFF.toInt()
                paint.pathEffect = DashPathEffect(floatArrayOf(6f, 4f), 0f)
                canvas.drawRoundRect(5f, top + 5f, w - 5f, bottom + top - 5f, r - 3f, r - 3f, paint)
                paint.pathEffect = null
            }
            Appearance.DARK -> {
                paint.color = 0x59FFFFFF
                canvas.drawRoundRect(1f, 1f, w - 1f, 2.4f, 1f, 1f, paint)
                paint.color = ColorUtils.setAlphaComponent(on, 150)
                brackets(canvas, 8f, 8f, w - 8f, h - 8f, 9f, 1.6f, paint)
            }
            else -> {
                paint.shader = LinearGradient(0f, top, 0f, top + h * .5f, 0xB3FFFFFF.toInt(), 0x1AFFFFFF, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(9f, top + 4f, w - 9f, top + h * .42f, r * .7f, r * .7f, paint)
            }
        }
        paint.shader = null
        paint.style = Paint.Style.FILL
        if (pressed) {
            paint.color = 0x1F000000
            canvas.drawRoundRect(0f, top, w, bottom + top, r, r, paint)
        }
        if (has(android.R.attr.state_focused)) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = ink
            canvas.drawRoundRect(1f, 1f, w - 1f, h - 1f, r, r, paint)
        }
    }
}

/** 主页来源格子、录音开关、历史入口和转发入口的底面。选中状态取自原控件。 */
internal class SkinSourceCard(view: View) : Drawable(), SourceSurface {
    private val context = view.context
    private val skin = Appearance.current(context)
    private val density = context.resources.displayMetrics.density
    private val audio = view.id == R.id.cbRealtimeSourceRecording
    private val tile = view.id in intArrayOf(R.id.cbRealtimeSourceCamera, R.id.cbRealtimeSourceScreenshot,
        R.id.cbRealtimeSourceDownload, R.id.cbRealtimeSourceOther)
    private fun color(id: Int) = ContextCompat.getColor(context, id)
    private fun themed(@AttrRes attribute: Int) = SkinDecor.color(context, attribute)
    private val accent = color(R.color.app_accent)
    private val onAccent = if (skin == Appearance.DARK) color(R.color.app_on_accent) else Color.WHITE
    private val surface = color(R.color.glass_card_surface)
    private val line = color(R.color.app_control_line)
    private val ink = color(R.color.app_ink)
    private val tint = when (skin) {
        Appearance.LIGHT -> when (view.id) {
            R.id.cbRealtimeSourceScreenshot -> 0xFFF7E4BC
            R.id.cbRealtimeSourceDownload -> 0xFFCFE4EE
            R.id.cbRealtimeSourceOther -> 0xFFF4D6C6
            else -> 0xFFD3E8D9
        }.toInt()
        Appearance.FLAG -> when (view.id) {
            R.id.cbRealtimeSourceScreenshot, R.id.cbRealtimeSourceRecording -> 0xFFFFC6DA
            R.id.cbRealtimeSourceDownload -> 0xFFCFCBFF
            R.id.cbRealtimeSourceOther -> 0xFFFFDDBB
            else -> 0xFFB4E9FF
        }.toInt()
        else -> color(R.color.app_primary_container)
    }
    override val iconColor = if (skin == Appearance.FLAG) ink else accent
    private val radius = SkinDecor.dimension(context, R.attr.skinControlRadius) / density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val box = RectF()

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val checked = android.R.attr.state_checked in state
        val w = bounds.width() / density
        val h = bounds.height() / density
        val dp = density
        canvas.withSave {
            translate(bounds.left.toFloat(), bounds.top.toFloat())
            scale(dp, dp)
            box.set(.75f, .75f, w - .75f, h - .75f)
            val active = checked || !tile && !audio
            paint.style = Paint.Style.FILL
            paint.color = surface
            drawRoundRect(box, radius, radius, paint)
            when (skin) {
                Appearance.LIGHT -> if (tile) {
                    // 相纸：上方是画面，下方留白写字。
                    paint.color = if (checked) tint else ColorUtils.blendARGB(tint, surface, .62f)
                    drawRoundRect(5f, 5f, w - 5f, h * .60f, 4f, 4f, paint)
                }
                Appearance.DARK -> {
                    if (active) {
                        paint.color = tint
                        drawRoundRect(box, radius, radius, paint)
                    }
                    if (tile) { // 上下两排齿孔
                        paint.color = if (checked) accent else 0xFF3A2C21.toInt()
                        val count = (w / 13f).toInt().coerceAtLeast(3)
                        val gap = (w - 8f) / count
                        for (i in 0 until count) {
                            val x = 4f + gap * (i + .5f)
                            drawRoundRect(x - 3f, 4.5f, x + 3f, 8.5f, 1f, 1f, paint)
                            drawRoundRect(x - 3f, h - 8.5f, x + 3f, h - 4.5f, 1f, 1f, paint)
                        }
                    }
                }
                else -> {
                    paint.color = Color.WHITE
                    paint.shader = LinearGradient(0f, 0f, w, h, if (active) tint else 0x40FFFFFF,
                        ColorUtils.blendARGB(if (active) tint else Color.WHITE, Color.WHITE, .55f), Shader.TileMode.CLAMP)
                    drawRoundRect(box, radius, radius, paint)
                    paint.shader = null
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3f
                    paint.color = 0xCCFFFFFF.toInt()
                    val r = radius * .62f
                    drawArc(6f, 6f, 6f + 2 * r, 6f + 2 * r, 188f, 62f, false, paint)
                }
            }
            paint.style = Paint.Style.STROKE
            val focused = android.R.attr.state_focused in state
            paint.strokeWidth = if (focused) 2.4f else if (checked && tile) 1.6f else 1f
            paint.color = if (focused) ink else if (checked && tile) accent else ColorUtils.setAlphaComponent(line, 150)
            drawRoundRect(box, radius, radius, paint)
            paint.style = Paint.Style.FILL
            if (android.R.attr.state_pressed in state) {
                paint.color = ColorUtils.setAlphaComponent(ink, 28)
                drawRoundRect(box, radius, radius, paint)
            }
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                translate(w, 0f)
                scale(-1f, 1f)
            }
            if (tile) check(this, w, checked) else if (audio) toggle(this, w, h, checked)
        }
    }

    private fun check(canvas: Canvas, w: Float, checked: Boolean) {
        val y = if (skin == Appearance.DARK) 19f else 13f
        val x = w - 13f
        if (!checked) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.4f
            paint.color = line
            if (skin == Appearance.DARK) canvas.drawRoundRect(x - 6f, y - 6f, x + 6f, y + 6f, 2f, 2f, paint)
            else canvas.drawCircle(x, y, 6.5f, paint)
            return
        }
        paint.color = accent
        if (skin == Appearance.DARK) canvas.drawRoundRect(x - 7f, y - 7f, x + 7f, y + 7f, 2.5f, 2.5f, paint)
        else canvas.drawCircle(x, y, 7.5f, paint)
        paint.color = onAccent
        paint.strokeWidth = 2f
        canvas.drawLine(x - 3.3f, y, x - .8f, y + 2.5f, paint)
        canvas.drawLine(x - .8f, y + 2.5f, x + 3.4f, y - 2.5f, paint)
    }

    private fun toggle(canvas: Canvas, w: Float, h: Float, checked: Boolean) {
        val x = w - 54f
        val y = h / 2
        val r = if (skin == Appearance.DARK) 4f else 11.5f
        paint.color = if (checked) accent else themed(R.attr.c_switch_track_off)
        canvas.drawRoundRect(x, y - 11.5f, x + 39f, y + 11.5f, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = if (checked) accent else line
        canvas.drawRoundRect(x, y - 11.5f, x + 39f, y + 11.5f, r, r, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (checked) onAccent else color(R.color.app_muted)
        val knob = x + if (checked) 27.5f else 11.5f
        if (skin == Appearance.DARK) canvas.drawRoundRect(knob - 8f, y - 8f, knob + 8f, y + 8f, 2.5f, 2.5f, paint)
        else canvas.drawCircle(knob, y, 8.5f, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
