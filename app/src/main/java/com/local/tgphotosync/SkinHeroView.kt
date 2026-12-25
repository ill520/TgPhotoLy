package com.local.tgphotosync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.graphics.withClip
import androidx.core.graphics.withSave
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * 浅色、深色、蓝粉白的主页场景：照片寄进信封、底片在灯下显影、泡泡托着照片上浮。
 * 待机时缓慢晃动，同步运行时动作加快。纯装饰，不代表真实进度。
 */
internal class SkinHeroView(context: Context, attrs: AttributeSet?) : AmbientView(context, attrs) {
    private val density = resources.displayMetrics.density
    private val art: HeroArt? = when (Appearance.current(context)) {
        Appearance.LIGHT -> EnvelopeArt()
        Appearance.DARK -> FilmArt()
        Appearance.FLAG -> BubbleArt()
        Appearance.STARRY -> null
    }
    private var energy = 0f

    var running = false
        set(value) {
            if (field == value) return
            field = value
            if (!playing) onMotionStopped()
        }

    override val frameDelay: Long get() = if (energy > 0f) 24L else 50L

    override fun advance(seconds: Float) {
        energy = (energy + if (running) seconds / .9f else -seconds / .9f).coerceIn(0f, 1f)
        art?.advance(seconds, energy * energy * (3 - 2 * energy))
    }

    // 系统关闭动画时直接显示对应状态的静止画面。
    override fun onMotionStopped() {
        energy = if (running) 1f else 0f
        art?.advance(0f, energy)
        invalidate()
    }

    /** 主按钮始终留在首屏内。空间不足时先收起场景。 */
    fun bind(scroll: ScrollView, control: View) {
        if (art == null) return
        isVisible = true
        val bounds = Rect()
        val wide = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // 横屏时场景只占左栏，底片两端淡出，不留切口。
        isHorizontalFadingEdgeEnabled = wide && art is FilmArt
        setFadingEdgeLength((40 * density).toInt())
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (scroll.height <= 0 || control.height <= 0) return@addOnLayoutChangeListener
            val available = scroll.height - scroll.paddingTop - scroll.paddingBottom
            val room = if (wide) {
                available - (parent as View).height + height
            } else {
                control.getDrawingRect(bounds)
                (scroll.getChildAt(0) as ViewGroup).offsetDescendantRectToMyCoords(control, bounds)
                available - scroll.verticalFadingEdgeLength - (bounds.bottom - height)
            }
            val ideal = (scroll.height * if (wide) .62f else .31f).toInt().coerceAtMost((250 * density).toInt())
            val target = minOf(room, ideal).let { if (it < 104 * density) 0 else it }
            if (layoutParams.height != target) post { updateLayoutParams { height = target } }
        }
    }

    override fun getLeftFadingEdgeStrength() = 1f
    override fun getRightFadingEdgeStrength() = 1f

    override fun onDraw(canvas: Canvas) {
        if (art == null || height < 60 * density) return
        val dp = density // 画布自带同名属性，先取出屏幕密度和视图尺寸。
        val w = width / dp
        val h = height / dp
        canvas.withSave {
            scale(dp, dp)
            art.draw(this, w, h)
        }
    }
}

private interface HeroArt {
    fun advance(seconds: Float, energy: Float)
    fun draw(canvas: Canvas, w: Float, h: Float)
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
/** 三条轨道按进场先后取图，同屏不会出现两张一样的照片。 */
private fun lanePhoto(turn: Float, lane: Int, count: Int) = (turn.toInt() * 3 + 5 - lane) % count
private fun swing(time: Float, period: Float, shift: Float = 0f) = sin((time / period + shift) * 2 * PI).toFloat()

/** 示意照片的五种画面，全部现场绘制，不读取相册。[tones] 依次为天空上、天空下、太阳、远景、近景。 */
internal fun samplePhoto(scene: Int, tones: IntArray, width: Int = 240, height: Int = 180): Bitmap {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    // 等比铺满后居中裁切，方形画面里的太阳仍是圆的。
    val fill = maxOf(width / 100f, height / 75f)
    canvas.translate((width - 100f * fill) / 2, (height - 75f * fill) / 2)
    canvas.scale(fill, fill)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    paint.shader = LinearGradient(0f, 0f, 0f, 75f, tones[0], tones[1], Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, 100f, 75f, paint)
    paint.shader = null
    val path = Path()
    fun fill(color: Int, build: Path.() -> Unit) {
        paint.color = color
        path.rewind()
        path.build()
        path.close()
        canvas.drawPath(path, paint)
    }
    paint.color = tones[2]
    when (scene % 5) {
        0 -> { // 山和太阳
            canvas.drawCircle(70f, 24f, 10f, paint)
            fill(tones[3]) { moveTo(0f, 58f); lineTo(28f, 28f); lineTo(48f, 50f); lineTo(64f, 36f); lineTo(100f, 62f); lineTo(100f, 75f); lineTo(0f, 75f) }
            fill(tones[4]) { moveTo(0f, 64f); quadTo(34f, 50f, 62f, 64f); quadTo(82f, 72f, 100f, 60f); lineTo(100f, 75f); lineTo(0f, 75f) }
        }
        1 -> { // 海上帆船
            canvas.drawCircle(26f, 26f, 8f, paint)
            fill(tones[3]) { moveTo(0f, 48f); quadTo(26f, 44f, 50f, 48f); quadTo(76f, 52f, 100f, 47f); lineTo(100f, 75f); lineTo(0f, 75f) }
            fill(tones[4]) { moveTo(0f, 62f); quadTo(24f, 57f, 48f, 62f); quadTo(74f, 67f, 100f, 60f); lineTo(100f, 75f); lineTo(0f, 75f) }
            fill(Color.WHITE) { moveTo(62f, 20f); lineTo(62f, 46f); lineTo(80f, 46f) }
            fill(tones[2]) { moveTo(59f, 26f); lineTo(59f, 46f); lineTo(47f, 46f) }
            fill(tones[4]) { moveTo(45f, 48f); lineTo(82f, 48f); lineTo(76f, 55f); lineTo(51f, 55f) }
        }
        2 -> { // 城市
            canvas.drawCircle(50f, 34f, 13f, paint)
            paint.color = tones[3]
            floatArrayOf(4f, 40f, 20f, 30f, 36f, 46f, 52f, 26f, 68f, 42f, 82f, 34f).toList().chunked(2) { (x, y) ->
                canvas.drawRect(x, y, x + 14f, 75f, paint)
            }
            paint.color = tones[4]
            floatArrayOf(-2f, 56f, 14f, 50f, 30f, 60f, 46f, 48f, 62f, 58f, 78f, 52f, 92f, 60f).toList().chunked(2) { (x, y) ->
                canvas.drawRect(x, y, x + 15f, 75f, paint)
            }
            paint.color = tones[2]
            for (i in 0..8) canvas.drawRect(18f + i * 9f, 55f + i % 3 * 5f, 20.5f + i * 9f, 58f + i % 3 * 5f, paint)
        }
        3 -> { // 窗台上的猫
            canvas.drawCircle(74f, 22f, 9f, paint)
            paint.color = tones[3]
            canvas.drawRect(0f, 62f, 100f, 75f, paint)
            fill(tones[4]) {
                moveTo(30f, 62f); quadTo(26f, 46f, 34f, 38f); lineTo(33f, 24f); lineTo(39f, 30f); lineTo(46f, 30f)
                lineTo(52f, 24f); lineTo(51f, 38f); quadTo(62f, 48f, 60f, 62f)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.4f
            paint.strokeCap = Paint.Cap.ROUND
            path.rewind()
            path.moveTo(58f, 60f)
            path.quadTo(74f, 62f, 71f, 48f)
            canvas.drawPath(path, paint)
        }
        else -> { // 花
            fill(tones[3]) { moveTo(0f, 60f); quadTo(50f, 48f, 100f, 60f); lineTo(100f, 75f); lineTo(0f, 75f) }
            for ((x, y, r) in listOf(Triple(30f, 42f, 7f), Triple(56f, 32f, 9f), Triple(78f, 46f, 6f))) {
                paint.color = tones[4]
                canvas.drawRect(x - .8f, y, x + .8f, 70f, paint)
                paint.color = Color.WHITE
                for (i in 0..4) {
                    val a = i * 2 * PI / 5
                    canvas.drawCircle(x + r * .8f * sin(a).toFloat(), y - r * .8f * sin(a + PI / 2).toFloat(), r * .62f, paint)
                }
                paint.color = tones[2]
                canvas.drawCircle(x, y, r * .46f, paint)
            }
        }
    }
    return bitmap
}

internal val PAPER_TONES = arrayOf(
    intArrayOf(0xFFBFE0EC.toInt(), 0xFFFCEBC8.toInt(), 0xFFF6B44B.toInt(), 0xFF7FAE92.toInt(), 0xFF2F7250.toInt()),
    intArrayOf(0xFFCDE8F4.toInt(), 0xFFF3F7EE.toInt(), 0xFFE9824F.toInt(), 0xFF79B7C9.toInt(), 0xFF2C7189.toInt()),
    intArrayOf(0xFFF6C9A0.toInt(), 0xFFFBE9CF.toInt(), 0xFFF9D977.toInt(), 0xFFB48A7A.toInt(), 0xFF5C5560.toInt()),
    intArrayOf(0xFFE4EFD9.toInt(), 0xFFFFF6DD.toInt(), 0xFFF4C04E.toInt(), 0xFFB98A5C.toInt(), 0xFF3C3A36.toInt()),
    intArrayOf(0xFFD6ECDD.toInt(), 0xFFF4F9E9.toInt(), 0xFFF2B13C.toInt(), 0xFF9CC79C.toInt(), 0xFF3F7F55.toInt())
)
internal val FILM_TONES = arrayOf(
    intArrayOf(0xFF6B3410.toInt(), 0xFFE58A2A.toInt(), 0xFFFFE2A6.toInt(), 0xFF7A3A12.toInt(), 0xFF2A1207.toInt()),
    intArrayOf(0xFF4C1F0E.toInt(), 0xFFD8652A.toInt(), 0xFFFFC978.toInt(), 0xFF8C3E18.toInt(), 0xFF32140A.toInt())
)
internal val SODA_TONES = arrayOf(
    intArrayOf(0xFF8FE0FF.toInt(), 0xFFFFE3EE.toInt(), 0xFFFFF0A8.toInt(), 0xFFFFB3CD.toInt(), 0xFFF27FAE.toInt()),
    intArrayOf(0xFFFFC7DB.toInt(), 0xFFFFF4E2.toInt(), 0xFFFF9A9E.toInt(), 0xFF8EDCFB.toInt(), 0xFF4FB4EE.toInt()),
    intArrayOf(0xFFC9C2FF.toInt(), 0xFFFFDCEB.toInt(), 0xFFFFF3B8.toInt(), 0xFFA8B7FF.toInt(), 0xFF6E7BE0.toInt())
)

/** 浅色：三张相纸轮流落进贴好邮票的信封。 */
private class EnvelopeArt : HeroArt {
    private var time = 0f
    private var travel = 0f
    private var energy = 0f
    private val photos = List(5) { samplePhoto(it, PAPER_TONES[it]) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val path = Path()
    private val box = RectF()
    private val body = LinearGradient(0f, 0f, 0f, 92f, 0xFFFFFDF6.toInt(), 0xFFF3EBD8.toInt(), Shader.TileMode.CLAMP)

    override fun advance(seconds: Float, energy: Float) {
        time += seconds
        travel += seconds * .34f * energy
        this.energy = energy
    }

    private fun print(canvas: Canvas, x: Float, y: Float, angle: Float, scale: Float, photo: Bitmap, alpha: Float) = canvas.withSave {
        translate(x, y)
        rotate(angle)
        scale(scale, scale)
        // 两层淡影比实时模糊便宜，也能把相纸从背景上托起来。
        paint.color = Color.argb((26 * alpha).toInt(), 40, 60, 46)
        drawRoundRect(-41f, -43f, 45f, 53f, 5f, 5f, paint)
        drawRoundRect(-40f, -45f, 43f, 50f, 4f, 4f, paint)
        paint.color = Color.argb((255 * alpha).toInt(), 255, 255, 255)
        drawRoundRect(-40f, -47f, 40f, 47f, 2.5f, 2.5f, paint)
        box.set(-34f, -41f, 34f, 25f)
        drawBitmap(photo, Rect(photo.width / 8, 0, photo.width * 7 / 8, photo.height), box, paint)
        paint.color = Color.argb((90 * alpha).toInt(), 44, 78, 60)
        paint.strokeWidth = 1.3f
        drawLine(-26f, 34f, 12f, 33f, paint)
        drawLine(-26f, 39f, -4f, 38.4f, paint)
    }

    override fun draw(canvas: Canvas, w: Float, h: Float) {
        val fit = (h / 196f).coerceIn(.55f, 1.25f)
        canvas.withSave {
            translate(w / 2, h - 6f * fit)
            scale(fit, fit)
            val span = (w / fit).coerceAtMost(420f)
            val sway = .8f * swing(time, 5.2f)
            withSave {
                rotate(sway)
                // 打开的封盖
                paint.shader = null
                paint.color = 0x1F2A4636
                drawRoundRect(-85f, -91f, 85f, 1f, 6f, 6f, paint)
                paint.color = 0xFFE7DDC4.toInt()
                path.rewind()
                path.moveTo(-84f, -98f); path.lineTo(0f, -146f); path.lineTo(84f, -98f); path.close()
                drawPath(path, paint)
                paint.color = 0xFFD8CCAF.toInt()
                drawRoundRect(-84f, -100f, 84f, -4f, 5f, 5f, paint)
            }
            // 待机：左右各躺一张，中间一张半插在信封里。运行：依次从上方落入信封。
            val idleX = floatArrayOf(0f, -span * .335f, span * .335f)
            val idleY = floatArrayOf(-112f, -62f, -70f)
            val idleAngle = floatArrayOf(4f, -11f, 9f)
            for (i in intArrayOf(1, 2, 0)) {
                val turn = travel + i / 3f
                val step = turn % 1f
                val photo = photos[lanePhoto(turn, i, photos.size)]
                val side = if (i == 1) -1f else if (i == 2) 1f else .3f
                val fall = step * step * (3 - 2 * step)
                val flyX = side * span * .30f * (1 - fall) * (1 - fall)
                val flyY = mix(-134f, -48f, fall)
                val x = mix(idleX[i], flyX, energy)
                val y = mix(idleY[i] + 2.6f * swing(time, 4.4f, i / 3f), flyY, energy)
                val angle = mix(idleAngle[i] + 1.4f * swing(time, 6f, i * .4f), side * 26f * (1 - fall), energy)
                val alpha = mix(1f, (step * 4f).coerceAtMost(1f), energy)
                print(this, x, y, angle, if (i == 0) .92f else mix(.86f, .92f, energy), photo, alpha)
            }
            rotate(sway)
            front(this)
        }
    }

    private fun front(canvas: Canvas) = canvas.withSave {
        translate(-84f, -96f)
        paint.color = Color.WHITE
        paint.shader = body
        path.rewind()
        path.moveTo(0f, 0f); path.lineTo(84f, 48f); path.lineTo(168f, 0f); path.lineTo(168f, 87f)
        path.quadTo(168f, 92f, 163f, 92f); path.lineTo(5f, 92f); path.quadTo(0f, 92f, 0f, 87f); path.close()
        drawPath(path, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = 0x4D8C7B52
        drawLine(2f, 90f, 62f, 40f, paint)
        drawLine(166f, 90f, 106f, 40f, paint)
        paint.style = Paint.Style.FILL
        // 航空信封的双色斜纹
        withClip(path) {
            for (i in 0..14) {
                paint.color = if (i % 2 == 0) 0xFF2F7A55.toInt() else 0xFFE2A04A.toInt()
                val x = i * 13f - 8f
                path.rewind()
                path.moveTo(x, 92f); path.lineTo(x + 7f, 92f); path.lineTo(x + 11f, 85f); path.lineTo(x + 4f, 85f); path.close()
                drawPath(path, paint)
            }
        }
        // 封口的绿色火漆，印着一架纸飞机。
        val pulse = 1f + .05f * energy * swing(time, 1.1f)
        translate(84f, 60f)
        scale(pulse, pulse)
        paint.color = 0xFF1F6B47.toInt()
        drawCircle(0f, 0f, 16f, paint)
        paint.color = 0xFF2C8459.toInt()
        drawCircle(0f, 0f, 12.5f, paint)
        paint.color = 0xFFFDFBF2.toInt()
        path.rewind()
        path.moveTo(-8f, -.5f); path.lineTo(8f, -7f); path.lineTo(4.5f, 7.5f); path.lineTo(-.5f, 3f); path.lineTo(-3f, 6f)
        path.lineTo(-3f, 1.6f); path.close()
        drawPath(path, paint)
        paint.color = 0xFF1F6B47.toInt()
        paint.strokeWidth = .9f
        drawLine(-3f, 1.6f, 6f, -5.4f, paint)
    }
}

/** 深色：底片从右向左走，经过安全灯时慢慢显出画面。 */
private class FilmArt : HeroArt {
    private var time = 0f
    private var travel = 0f
    private var energy = 0f
    private val photos = List(5) { samplePhoto(it, FILM_TONES[it % FILM_TONES.size]) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val print = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFA631.toInt(); textSize = 7.5f; letterSpacing = .12f; typeface = android.graphics.Typeface.MONOSPACE }
    private val glow = RadialGradient(0f, 0f, 1f, intArrayOf(0x8CFFA22E.toInt(), 0x38FF6A1F, 0x00FF6A1F), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP)
    private val cone = LinearGradient(0f, 0f, 0f, 1f, 0x80FFC46B.toInt(), 0x00FF8A2B, Shader.TileMode.CLAMP)
    private val box = RectF()
    private val path = Path()

    override fun advance(seconds: Float, energy: Float) {
        time += seconds
        travel += seconds * mix(5f, 58f, energy)
        this.energy = energy
    }

    override fun draw(canvas: Canvas, w: Float, h: Float) {
        val fit = (h / 190f).coerceIn(.6f, 1.3f)
        val lit = mix(.72f, 1f, energy) * (.93f + .07f * swing(time, mix(5f, 1.7f, energy)))
        val cx = w / 2
        // 灯光
        paint.alpha = (255 * lit).toInt()
        paint.shader = glow
        canvas.withSave { translate(cx, h * .5f); scale(w * .56f, h * .5f); drawCircle(0f, 0f, 1f, paint) }
        paint.shader = cone
        canvas.withSave {
            scale(1f, h)
            path.rewind()
            path.moveTo(cx - 24f * fit, .13f); path.lineTo(cx + 24f * fit, .13f); path.lineTo(cx + 92f * fit, 1f); path.lineTo(cx - 92f * fit, 1f); path.close()
            drawPath(path, paint)
        }
        paint.shader = null
        paint.alpha = 255
        canvas.withSave {
            translate(cx, h * .60f)
            rotate(-4f)
            scale(fit, fit)
            film(this, w / fit / 2 + 24f)
        }
        lamp(canvas, cx, fit, lit)
    }

    private fun film(canvas: Canvas, half: Float) {
        paint.color = 0xFF1C110A.toInt()
        canvas.drawRect(-half, -58f, half, 58f, paint)
        paint.color = 0x59FFB04A
        canvas.drawRect(-half, -58f, half, -57.2f, paint)
        canvas.drawRect(-half, 57.2f, half, 58f, paint)
        val holes = 15f
        var x = -half - travel % holes - holes
        paint.color = 0xFF050302.toInt()
        while (x < half + holes) {
            canvas.drawRoundRect(x, -52f, x + 8f, -42f, 2f, 2f, paint)
            canvas.drawRoundRect(x, 42f, x + 8f, 52f, 2f, 2f, paint)
            x += holes
        }
        val pitch = 105f
        val first = ((travel - half) / pitch).toInt() - 1
        val last = ((travel + half) / pitch).toInt() + 1
        for (index in first..last) {
            val left = index * pitch - travel
            if (left > half || left + pitch < -half) continue
            box.set(left + 3f, -35f, left + pitch - 3f, 35f)
            paint.color = 0xFF3A1D0C.toInt()
            canvas.drawRoundRect(box, 2.5f, 2.5f, paint)
            // 灯右侧还没显影，经过灯下逐渐清晰，左侧完全显出。
            val shown = ((58f - box.centerX()) / 116f).coerceIn(.12f, 1f)
            paint.color = Color.WHITE
            paint.alpha = (255 * shown).toInt()
            val photo = photos[index.mod(photos.size)]
            canvas.withSave {
                path.rewind()
                path.addRoundRect(box, 2.5f, 2.5f, Path.Direction.CW)
                clipPath(path)
                drawBitmap(photo, null, box, paint)
            }
            paint.alpha = 255
            print.alpha = 190
            canvas.drawText("TG 400   ${index.mod(36) + 1}A", left + 8f, -36.4f - 1f, print)
        }
        // 灯下正在显影的一格
        if (energy > 0f) {
            paint.color = Color.argb((150 * energy).toInt(), 255, 214, 138)
            canvas.drawRect(-1f, -56f, 1f, 56f, paint)
        }
    }

    private fun lamp(canvas: Canvas, x: Float, fit: Float, lit: Float) = canvas.withSave {
        translate(x, 0f)
        scale(fit, fit)
        paint.color = 0xFF6B4A2C.toInt()
        drawRect(-1f, 0f, 1f, 8f, paint)
        paint.color = 0xFF2A1A10.toInt()
        path.rewind()
        path.moveTo(-9f, 7f); path.lineTo(9f, 7f); path.lineTo(28f, 23f); path.lineTo(-28f, 23f); path.close()
        drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = 0x99FFB35A.toInt()
        drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((255 * lit).toInt().coerceAtMost(255), 255, 200, 110)
        drawRoundRect(-22f, 22f, 22f, 26f, 2f, 2f, paint)
    }
}

/** 蓝粉白：三颗大泡泡各托一张照片，运行时持续上浮并带起细小气泡。 */
private class BubbleArt : HeroArt {
    private var time = 0f
    private var travel = 0f
    private var energy = 0f
    private val photos = List(5) { samplePhoto(it, SODA_TONES[it % SODA_TONES.size], 200, 200) }
    private val bubble = sodaBubble(360)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val random = Random(5)
    private val fizz = List(22) { FloatArray(4) { random.nextFloat() } }
    private val box = RectF()
    private val path = Path()

    override fun advance(seconds: Float, energy: Float) {
        time += seconds
        travel += seconds * .26f * energy
        this.energy = energy
    }

    private fun orb(canvas: Canvas, x: Float, y: Float, radius: Float, photo: Bitmap?, alpha: Float, wobble: Float) = canvas.withSave {
        translate(x, y)
        rotate(6f * wobble)
        scale(1f + .03f * wobble, 1f - .03f * wobble)
        paint.color = Color.WHITE
        paint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        if (photo != null) withSave {
            val inner = radius * .84f
            path.rewind()
            path.addCircle(0f, 0f, inner, Path.Direction.CW)
            clipPath(path)
            box.set(-inner, -inner, inner, inner)
            drawBitmap(photo, null, box, paint)
        }
        box.set(-radius, -radius, radius, radius)
        drawBitmap(bubble, null, box, paint)
    }

    override fun draw(canvas: Canvas, w: Float, h: Float) {
        val fit = (h / 196f).coerceIn(.55f, 1.25f)
        for (item in fizz) {
            val rise = (item[1] + time * .05f * (.5f + item[3]) + travel * (.6f + item[3])) % 1f
            val x = w * item[0] + 7f * swing(time, 2.4f + 2f * item[2], item[1])
            orb(canvas, x, h * (1.02f - rise), (2f + 5f * item[2]) * fit, null, (1f - abs(rise * 2 - 1)) * mix(.75f, 1f, energy), 0f)
        }
        val homeX = floatArrayOf(.5f, .17f, .83f)
        val homeY = floatArrayOf(.50f, .62f, .42f)
        val sizes = floatArrayOf(68f, 40f, 46f)
        for (i in intArrayOf(1, 2, 0)) {
            val turn = travel + i / 3f
            val step = turn % 1f
            val photo = photos[lanePhoto(turn, i, photos.size)]
            val radius = sizes[i] * fit
            val x = w * homeX[i] + 5f * swing(time, 5.6f, i * .37f)
            val idle = h * homeY[i] + 6f * fit * swing(time, 4.2f, i / 3f)
            val y = mix(idle, mix(h + radius * .4f, -radius * .2f, step), energy)
            val fade = mix(1f, (minOf(step, 1f - step) * 5f).coerceAtMost(1f), energy)
            // 到顶时略微胀大再消失，像泡泡破开。
            val swell = 1f + .18f * energy * ((step - .82f) / .18f).coerceIn(0f, 1f)
            orb(canvas, x, y, radius * swell, photo, fade, swing(time, 3.4f, i * .29f))
        }
    }
}
