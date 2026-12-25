package com.local.tgphotosync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.core.graphics.withSave
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/** 每套主题铺满页面的环境特效。所有模糊图形预先画成小图，运行时只做移动和缩放。 */
internal interface SkinScene {
    fun resize(width: Int, height: Int) = Unit
    fun advance(seconds: Float)
    fun draw(canvas: Canvas, width: Int, height: Int)
}

/** 星空沿用原来的极光层，返回空。 */
internal fun skinScene(context: Context): SkinScene? {
    val density = context.resources.displayMetrics.density
    return when (Appearance.current(context)) {
        Appearance.LIGHT -> WindowLightScene(density)
        Appearance.DARK -> SafelightScene(density)
        Appearance.FLAG -> FizzScene(density)
        Appearance.STARRY -> null
    }
}

private fun wave(time: Float, period: Float, shift: Float = 0f) = sin((time / period + shift) * 2 * PI).toFloat()

/** 浅色「窗边日光」：斜照进来的窗光，窗格和叶影随风缓慢摇动。 */
private class WindowLightScene(private val density: Float) : SkinScene {
    private var time = 0f
    private val light = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val shade = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val pane = Path()
    private val branch by lazy { leafBranch() }

    override fun advance(seconds: Float) {
        time += seconds
    }

    override fun resize(width: Int, height: Int) {
        light.shader = LinearGradient(width.toFloat(), 0f, width * .1f, height * .72f,
            intArrayOf(0xF2FFF3CF.toInt(), 0x8CFFF7E2.toInt(), 0x00FFFAEE), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        val w = width.toFloat()
        val h = height.toFloat()
        val drift = wave(time, 26f) * w * .012f
        // 六格窗：每格都是同方向的平行四边形，中间留出窗框的影子。
        for (row in 0..2) for (column in 0..1) {
            val top = h * (-.05f + row * .235f)
            val bottom = top + h * .215f
            val left = w * (.30f + column * .40f) + drift
            val slant = w * .30f
            fun shift(y: Float) = -slant * (y / h) * 1.5f
            pane.rewind()
            pane.moveTo(left + shift(top), top)
            pane.lineTo(left + w * .365f + shift(top), top)
            pane.lineTo(left + w * .365f + shift(bottom), bottom)
            pane.lineTo(left + shift(bottom), bottom)
            pane.close()
            canvas.drawPath(pane, light)
        }
        fun leaves(x: Float, y: Float, size: Float, angle: Float, alpha: Int) = canvas.withSave {
            translate(x, y)
            rotate(angle)
            scale(size / branch.width, size / branch.width)
            shade.alpha = alpha
            drawBitmap(branch, 0f, -branch.height * .1f, shade)
        }
        val size = minOf(w, h * .5f)
        leaves(w * 1.08f, -h * .03f, size * .92f, 128f + 2.6f * wave(time, 7.5f), 74)
        leaves(w * 1.10f, h * .20f, size * .66f, 158f + 3.4f * wave(time, 6.1f, .3f), 52)
        leaves(-w * .10f, h * .90f, size * .60f, -28f + 2.2f * wave(time, 8.7f, .6f), 40)
    }

    /** 一段带叶子的枝条，边缘柔化成影子。 */
    private fun leafBranch(): Bitmap {
        val bitmap = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF3F6A50.toInt()
            maskFilter = BlurMaskFilter(4.5f, BlurMaskFilter.Blur.NORMAL)
        }
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 4f
        val stem = Path().apply { moveTo(0f, 90f); quadTo(170f, 62f, 340f, 112f) }
        canvas.drawPath(stem, ink)
        ink.style = Paint.Style.FILL
        val leaf = Path().apply {
            moveTo(0f, 0f)
            cubicTo(18f, -26f, 58f, -26f, 82f, 0f)
            cubicTo(58f, 18f, 20f, 18f, 0f, 0f)
        }
        for (i in 0..8) {
            val t = i / 8f
            val x = 24f + 300f * t
            val y = 90f - 40f * t * (1 - t) * 2 + 20f * t * t
            canvas.withSave {
                translate(x, y)
                rotate(if (i % 2 == 0) -46f + 10f * t else 40f - 8f * t)
                val size = 1.02f - .34f * t
                scale(size, size)
                drawPath(leaf, ink)
            }
        }
        return bitmap
    }
}

/** 深色「胶片暗房」：安全灯忽明忽暗，两侧齿孔缓慢走片，灯下有浮尘。 */
private class SafelightScene(private val density: Float) : SkinScene {
    private var time = 0f
    private val lamp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, intArrayOf(0x66FF8A1F, 0x30E8501A, 0x00B02A10), floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
    }
    private val ember = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, 0x3DD8331A, 0x00D8331A, Shader.TileMode.CLAMP)
    }
    private val hole = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2EFFB765 }
    private val dust = Paint(Paint.ANTI_ALIAS_FLAG)
    private val random = Random(7)
    private val motes = List(26) { FloatArray(4) { random.nextFloat() } }

    override fun advance(seconds: Float) {
        time += seconds
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        val w = width.toFloat()
        val h = height.toFloat()
        val breath = .86f + .14f * wave(time, 6.5f)
        fun glow(paint: Paint, x: Float, y: Float, rx: Float, ry: Float) = canvas.withSave {
            translate(x, y)
            scale(rx, ry)
            drawCircle(0f, 0f, 1f, paint)
        }
        lamp.alpha = (255 * breath).toInt()
        glow(lamp, w * .5f, -h * .02f, w * .95f, h * .46f)
        glow(ember, w * (.5f + .3f * wave(time, 31f)), h * 1.02f, w * .9f, h * .3f)

        // 底片两侧的齿孔，和内容之间留出边距。
        val step = 22f * density
        val offset = time * 3.2f * density % step
        var y = -step + offset
        while (y < h + step) {
            canvas.drawRoundRect(3f * density, y, 9f * density, y + 11f * density, 2f * density, 2f * density, hole)
            canvas.drawRoundRect(w - 9f * density, y, w - 3f * density, y + 11f * density, 2f * density, 2f * density, hole)
            y += step
        }
        for (mote in motes) {
            val life = (mote[1] + time * (.008f + .012f * mote[2])) % 1f
            val x = w * (mote[0] + .05f * wave(time, 9f + 8f * mote[3], mote[1]))
            val top = h * (.62f - .62f * life)
            val fade = sin(life * PI).toFloat() * (1f - top / h)
            dust.color = Color.argb((120 * fade).toInt().coerceIn(0, 255), 255, 206, 140)
            canvas.drawCircle(x, top, (.7f + 1.3f * mote[3]) * density, dust)
        }
    }
}

/** 一颗带彩虹边的汽水泡泡。透明中心露出后面的内容。 */
internal fun sodaBubble(size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val c = size / 2f
    val r = c * .96f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    paint.shader = RadialGradient(c, c, r, intArrayOf(0x00FFFFFF, 0x0EFFFFFF, 0x665BCEFA, 0xA6F5A9B8.toInt()),
        floatArrayOf(0f, .6f, .9f, 1f), Shader.TileMode.CLAMP)
    canvas.drawCircle(c, c, r, paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = max(1.2f, r * .045f)
    paint.shader = SweepGradient(c, c, intArrayOf(0xFF7FDBFF.toInt(), 0xFFFFB3CC.toInt(), 0xFFFFE3A8.toInt(), 0xFFB6F0DD.toInt(),
        0xFFB9B5FF.toInt(), 0xFFFF9EC4.toInt(), 0xFF7FDBFF.toInt()), null)
    canvas.drawCircle(c, c, r - paint.strokeWidth / 2, paint)
    // 左上高光和右下回光。
    paint.shader = null
    paint.color = 0xE6FFFFFF.toInt()
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeWidth = r * .1f
    val inner = r * .76f
    val oval = RectF(c - inner, c - inner, c + inner, c + inner)
    canvas.drawArc(oval, 202f, 38f, false, paint)
    paint.strokeWidth = r * .08f
    canvas.drawPoint(c + inner * .16f, c - inner * .98f, paint)
    paint.color = 0x80FFFFFF.toInt()
    paint.strokeWidth = r * .05f
    canvas.drawArc(oval, 30f, 28f, false, paint)
    return bitmap
}

/** 蓝粉白「汽水泡泡」：天蓝到粉的汽水里，泡泡摇晃着上浮。 */
private class FizzScene(private val density: Float) : SkinScene {
    private var time = 0f
    private val bubble by lazy { sodaBubble(256) }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val pool = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val blue = RadialGradient(0f, 0f, 1f, 0x8A7FD9FF.toInt(), 0x007FD9FF, Shader.TileMode.CLAMP)
    private val pink = RadialGradient(0f, 0f, 1f, 0x8AFFABC8.toInt(), 0x00FFABC8, Shader.TileMode.CLAMP)
    private val random = Random(19)
    // 依次为：横向位置、起始进度、大小、速度。
    private val items = List(18) { FloatArray(4) { random.nextFloat() } }
    private val box = RectF()

    override fun advance(seconds: Float) {
        time += seconds
    }

    override fun draw(canvas: Canvas, width: Int, height: Int) {
        val w = width.toFloat()
        val h = height.toFloat()
        fun glow(shader: Shader, x: Float, y: Float, rx: Float, ry: Float) = canvas.withSave {
            translate(x, y)
            scale(rx, ry)
            pool.shader = shader
            drawCircle(0f, 0f, 1f, pool)
        }
        glow(blue, w * (.12f + .1f * wave(time, 19f)), h * .12f, w * .8f, h * .36f)
        glow(pink, w * (.92f - .1f * wave(time, 23f)), h * .46f, w * .72f, h * .34f)
        glow(blue, w * (.1f + .08f * wave(time, 17f, .4f)), h * .86f, w * .7f, h * .3f)
        for ((index, item) in items.withIndex()) {
            val radius = (if (index < 4) 26f + 26f * item[2] else 4f + 11f * item[2]) * density
            val rise = (item[1] + time * (.012f + .022f * item[3])) % 1f
            val y = h + radius - rise * (h + 2 * radius)
            val x = w * item[0] + wave(time, 5f + 5f * item[3], item[1]) * radius * .5f
            val squash = 1f + .035f * wave(time, 2.6f, item[0])
            paint.alpha = (210 * (1f - rise * .55f)).toInt()
            box.set(x - radius * squash, y - radius / squash, x + radius * squash, y + radius / squash)
            canvas.drawBitmap(bubble, null, box, paint)
        }
    }
}
