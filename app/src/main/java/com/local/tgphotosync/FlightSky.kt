package com.local.tgphotosync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** 星弧主页背景。只跟随主控的动画时钟，不自行请求下一帧。 */
internal class FlightSky(context: Context) {
    private val density = context.resources.displayMetrics.density
    private val orbit = checkNotNull(BitmapFactory.decodeResource(context.resources, R.drawable.flight_orbit))
    private val area = Rect()
    private val base = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tile = cloudTile(orbit)
    private val clouds = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val mask = Paint().apply {
        shader = RadialGradient(
            0f, 0f, 1f, intArrayOf(0xeb05091d.toInt(), 0xbd05091d.toInt(), 0x00030819),
            floatArrayOf(0f, .49f, 1f), Shader.TileMode.CLAMP
        )
    }
    private val fade = Paint().apply {
        shader = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(0x99040b21.toInt(), 0x22040b21, 0x00040b21, 0x62040b21, 0xef040b21.toInt()),
            floatArrayOf(0f, .12f, .37f, .62f, .9f), Shader.TileMode.CLAMP
        )
    }
    private val random = Random(74813)
    private val colors = intArrayOf(0x69dfff, 0xfed5ff, 0x7996ff, 0xc596ff, 0xffffff)
    private val seeds = FloatArray(450 * 3) { random.nextFloat() }
    private val lines = FloatArray(15 * 4)
    private val star = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val heading = atan2(-250f, 375f)
    private var previous = 0f
    private var travelX = 0.0
    private var travelY = 0.0

    fun draw(canvas: Canvas, width: Int, height: Int, seconds: Float, progress: Float) {
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val span = maxOf(300f * density, minOf(w, h))
        val p = if (seconds > 0f) progress.coerceIn(0f, 1f) else 0f
        val angle = heading + (.013f + .023f * p) * sin(seconds * 2.8f)
        val fx = cos(angle)
        val fy = sin(angle)
        // 积分位移，改变油门时保留已走过的距离，恢复前台时避免跳帧。
        val dt = if (previous > 0f) (seconds - previous).coerceIn(0f, .12f) else 0f
        previous = seconds
        if (seconds <= 0f) {
            travelX = 0.0
            travelY = 0.0
        }
        val step = dt * p * p * 1.65f * span
        travelX -= fx * step
        travelY -= fy * step

        canvas.save()
        area.set(0, 0, width, height)
        canvas.clipRect(area)
        canvas.drawColor(0xff04071c.toInt())
        base.alpha = ((1f - p) * 255).toInt()
        if (base.alpha > 0) canvas.drawBitmap(orbit, null, area, base)
        if (p > 0f) {
            drawClouds(canvas, w * 1.54f, h * 1.54f, .125f, .13f, p * .70f)
            drawClouds(canvas, w * 1.09f, h * 1.09f, .335f, .63f, p * .48f)
        }
        drawStars(canvas, w, h, span, seconds, p, fx, fy)
        drawMeteor(canvas, w, h, seconds, angle)

        // 控件在外层绘制。先压暗摘要与来源区下方的亮斑，包括掠过的流星。
        canvas.save()
        canvas.translate(w * .5f, h * (.37f + .105f * p))
        canvas.scale(w * .49f, minOf(w * .49f, h * .35f))
        canvas.drawCircle(0f, 0f, 1f, mask)
        canvas.restore()
        canvas.scale(w, h)
        canvas.drawRect(0f, 0f, 1f, 1f, fade)
        canvas.restore()
    }

    // 只取原图地平线以上的气体云。四边渐隐再交叠，平铺时没有硬接缝。
    private fun cloudTile(source: Bitmap): Bitmap {
        val w = source.width
        val h = (source.height * .27f).toInt()
        val layer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val brush = Canvas(layer)
        brush.drawBitmap(source, 0f, 0f, null)
        val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        val stops = floatArrayOf(0f, .16f, .84f, 1f)
        val ramp = intArrayOf(0, Color.WHITE, Color.WHITE, 0)
        for (horizontal in booleanArrayOf(true, false)) {
            paint.shader = LinearGradient(
                0f, 0f, if (horizontal) w.toFloat() else 0f, if (horizontal) 0f else h.toFloat(),
                ramp, stops, Shader.TileMode.CLAMP
            )
            brush.drawPaint(paint)
        }
        val result = Bitmap.createBitmap((w * .84f).toInt(), (h * .84f).toInt(), Bitmap.Config.ARGB_8888)
        val target = Canvas(result)
        paint.shader = null
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        for (x in 0..1) for (y in 0..1) {
            target.drawBitmap(layer, -x * result.width.toFloat(), -y * result.height.toFloat(), paint)
        }
        return result
    }

    private fun drawClouds(canvas: Canvas, w: Float, h: Float, speed: Float, offset: Float, alpha: Float) {
        val x = (travelX * speed % w).toFloat() + w * offset
        val y = (travelY * speed % h).toFloat() + h * (1f - offset)
        clouds.alpha = (alpha * 255).toInt()
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(w / tile.width, h / tile.height)
        canvas.drawPaint(clouds)
        canvas.restore()
    }

    private fun wrap(value: Double, span: Float): Float {
        val pos = (value % span).toFloat()
        return if (pos < 0f) pos + span else pos
    }

    private fun drawStars(
        canvas: Canvas, w: Float, h: Float, span: Float, time: Float, p: Float, fx: Float, fy: Float
    ) {
        val margin = span * .24f
        val sw = w + 2 * margin
        val sh = h + 2 * margin
        // 同一组共享颜色、深度和闪烁相位，批量绘制 15 颗星。
        for (group in 0 until 30) {
            val phase = (group + .5f) / 30f
            val depth = phase * phase
            val light = (.35f + .65f * depth) * (.48f + .24f * sin(group * 4.1f + time * 1.9f))
            for (i in 0 until 15) {
                val seed = (group * 15 + i) * 3
                val weight = .42f + seeds[seed + 2]
                val speed = .16f + depth * weight
                val x = wrap(seeds[seed] * sw + travelX * speed, sw) - margin
                val y = wrap(seeds[seed + 1] * sh + travelY * speed, sh) - margin
                val trail = .62f * density + span * p * p * (.009f + depth * depth * weight * .129f)
                lines[i * 4] = x
                lines[i * 4 + 1] = y
                lines[i * 4 + 2] = x + trail * fx
                lines[i * 4 + 3] = y + trail * fy
            }
            star.color = colors[group % colors.size] or Color.BLACK
            star.strokeWidth = density * (.35f + depth * .58f)
            star.alpha = (light * 133).toInt()
            canvas.drawLines(lines, star)
            if (p <= .08f || depth <= .38f) continue
            for (i in lines.indices step 4) {
                lines[i + 2] = lines[i] + (lines[i + 2] - lines[i]) * .24f
                lines[i + 3] = lines[i + 1] + (lines[i + 3] - lines[i + 1]) * .24f
            }
            star.strokeWidth *= 1.55f
            star.alpha = (light * p * 255).toInt()
            canvas.drawLines(lines, star)
        }
    }

    private val lanes = floatArrayOf(.43f, .18f, .29f, .59f)
    private val tail = Path().apply {
        moveTo(0f, -1.7f)
        lineTo(168f, 0f)
        lineTo(0f, 1.7f)
        close()
    }
    private val streak = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, 168f, 0f,
            intArrayOf(Color.WHITE, 0xce7eefff.toInt(), 0x88a453ff.toInt(), 0x00ff9cff),
            floatArrayOf(0f, .24f, .58f, 1f), Shader.TileMode.CLAMP
        )
    }
    private val glow = Paint().apply {
        shader = RadialGradient(
            0f, 0f, 18f, intArrayOf(Color.WHITE, 0xffb4ffff.toInt(), 0x005686ff),
            floatArrayOf(0f, .16f, 1f), Shader.TileMode.CLAMP
        )
    }

    private fun drawMeteor(canvas: Canvas, w: Float, h: Float, time: Float, angle: Float) {
        val u = (time % 4.7f - 3.19f) / .79f
        if (u < 0f || u > 1f) return
        val distance = (.5f - u) * w * 1.63f
        val lane = lanes[(time / 4.7f).toInt() % lanes.size]
        streak.alpha = (255 * sin(PI * u)).toInt()
        glow.alpha = streak.alpha
        canvas.save()
        canvas.translate(.5f * w + distance * cos(angle), h * lane + distance * sin(angle))
        canvas.rotate(Math.toDegrees(angle.toDouble()).toFloat())
        canvas.scale(density, density)
        canvas.drawPath(tail, streak)
        canvas.drawCircle(0f, 0f, 18f, glow)
        canvas.restore()
    }
}
