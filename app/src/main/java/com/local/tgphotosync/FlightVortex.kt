package com.local.tgphotosync

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import androidx.core.graphics.withSave
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

/** 第 16 稿的银河盘。宿主负责触控和时钟，减少动态时传入固定的秒数。 */
internal class FlightVortex {
    private val add = PorterDuffXfermode(PorterDuff.Mode.ADD)
    private val texture = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = add }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        xfermode = add
    }

    private fun glow(colors: IntArray, stops: FloatArray) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
        xfermode = add
    }

    private val halo = glow(
        intArrayOf(0xffb693ff.toInt(), 0xac7830f8.toInt(), 0x406723ff, 0x005831ff),
        floatArrayOf(0f, .34f, .67f, 1f)
    )
    private val disc = glow(
        intArrayOf(0x0028126b, 0x9f702bff.toInt(), 0xac8c36ff.toInt(), 0x5c4a2df4, 0x003d16e7),
        floatArrayOf(0f, .16f, .43f, .65f, 1f)
    )
    private val beam = glow(
        intArrayOf(0xd0ffbbff.toInt(), 0xbbbc89ff.toInt(), 0x00714eff),
        floatArrayOf(0f, .36f, 1f)
    )
    private val core = glow(
        intArrayOf(0xfff5e6ff.toInt(), 0xfff1ddff.toInt(), 0xf2d0a6ff.toInt(),
            0xbea965f3.toInt(), 0x4d7a30d3, 0x008341ff),
        floatArrayOf(0f, .22f, .41f, .61f, .8f, 1f)
    ).apply { xfermode = null }
    private val spiral = Path().apply {
        moveTo(39f, 0f)
        for (i in 1..28) {
            val v = i / 28f
            val d = 39f - 21f * v
            lineTo(d * cos(v * 2.75f), d * sin(v * 2.75f))
        }
    }
    private val light = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        shader = SweepGradient(0f, 0f,
            intArrayOf(0x00fdcfff, 0x9fefdfff.toInt(), 0x00ffd4ff, 0x00bbbeff),
            floatArrayOf(0f, .18f, .43f, 1f))
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val triangle = Path().apply {
        moveTo(-4.9f, -5.3f)
        quadTo(-5.2f, -7.9f, -2.7f, -6.5f)
        lineTo(6.7f, -1.3f)
        quadTo(9.1f, 0f, 6.7f, 1.3f)
        lineTo(-2.7f, 6.5f)
        quadTo(-5.2f, 7.9f, -4.9f, 5.3f)
        quadTo(-4.3f, 0f, -4.9f, -5.3f)
        close()
    }
    private val play = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(-3f, -7f, 3f, 7f,
            intArrayOf(0xffb17afa.toInt(), 0xff8744d3.toInt(), 0xff7531bb.toInt(), 0xffaf63df.toInt()),
            floatArrayOf(0f, .46f, .61f, 1f), Shader.TileMode.CLAMP)
    }
    private val pause = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff7331bf.toInt() }

    fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float, seconds: Float, pressed: Boolean) {
        if (radius <= 0f) return
        val phase = seconds * 1.9f
        val angle = phase * (180 / PI).toFloat()
        canvas.withSave {
            translate(cx, cy)
            scale(radius / 111f, radius / 111f)
            // 盘心坐标采用原稿的 111 单位半径，含光晕限制在 ±1.35r、±0.78r。
            clipRect(-149f, -86f, 149f, 86f)
            haze(148f, 85f, halo)
            withSave {
                rotate(-22.63f)
                withSave {
                    scale(1.08f, .48f)
                    haze(138f, 138f, disc)
                    rotate(angle * .47f)
                    texture.alpha = 227
                    drawBitmap(Dust.outer, null, Dust.outerBounds, texture)
                    rotate(angle * .78f)
                    texture.alpha = 247
                    drawBitmap(Dust.inner, null, Dust.innerBounds, texture)
                }
                ring.strokeWidth = 1f
                ring.color = 0x70c993ff
                drawOval(-112f, -45f, 112f, 45f, ring)
                ring.strokeWidth = .75f
                ring.color = 0x809ba0ff.toInt()
                drawOval(-126f, -52f, 126f, 52f, ring)
                withSave {
                    rotate(4.87f)
                    haze(151f, 7.55f, beam)
                }
                val size = 1f + .024f * sin(phase * 1.04f) - if (pressed) .06f else 0f
                scale(1.21f * size, .8f * size)
                haze(53f, 53f, core)
                rotate(angle * .72f)
                repeat(3) {
                    light.strokeWidth = 2.8f
                    light.alpha = 97
                    drawPath(spiral, light)
                    light.strokeWidth = .74f
                    light.alpha = 235
                    drawPath(spiral, light)
                    rotate(120f)
                }
            }
            if (pressed) {
                scale(.86f, .86f)
                drawRoundRect(-5.3f, -6.65f, -1.4f, 6.65f, 1.7f, 1.7f, pause)
                drawRoundRect(1.4f, -6.65f, 5.3f, 6.65f, 1.7f, 1.7f, pause)
            } else {
                drawPath(triangle, play)
            }
        }
    }

    private fun Canvas.haze(rx: Float, ry: Float, paint: Paint) = withSave {
        scale(rx, ry)
        drawCircle(0f, 0f, 1f, paint)
    }

    /** 两层纹理共约 1 MiB，固定种子，跨帧和视图复用。 */
    private object Dust {
        private val palette = intArrayOf(0x7340ff, 0x9384ff, 0xffaffb, 0xd2c1ff, 0x6f75ff, 0xbc54ff)
        val outerBounds = RectF(-138f, -138f, 138f, 138f)
        val innerBounds = RectF(-85f, -85f, 85f, 85f)
        val outer = make(432, outerBounds, 35f, 100f)
        val inner = make(280, innerBounds, 17f, 65f)

        private fun make(side: Int, bounds: RectF, start: Float, span: Float): Bitmap {
            val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(side * .5f, side * .5f)
            val scale = side / bounds.width()
            canvas.scale(scale, scale)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
            val random = Random(17023 + side)
            // 四条对数螺旋臂。向外减弱亮度，零星亮点带十字星芒。
            repeat(8200) { i ->
                val z = random.nextFloat()
                val r = start + span * z
                val a = (i % 4) * 1.5708f - ln(r) * 2.9f +
                    (random.nextFloat() + random.nextFloat() - 1f) * 1.35f
                val x = r * cos(a)
                val y = r * sin(a)
                val k = random.nextFloat()
                val intensity = k * k * k * k * (1f - z * z)
                paint.color = palette[i % palette.size]
                paint.alpha = ((26f + 222f * intensity) * (1f - z * z)).toInt()
                val d = .32f + intensity * 1.18f
                canvas.drawRect(x - d, y - d, x + d, y + d, paint)
                if (random.nextFloat() > .986f) {
                    canvas.drawRect(x - 2f, y - .2f, x + 2f, y + .2f, paint)
                    canvas.drawRect(x - .2f, y - 2f, x + .2f, y + 2f, paint)
                }
            }
            paint.style = Paint.Style.STROKE
            repeat(370) { i ->
                val z = random.nextFloat()
                val r = start + span * .86f * z
                paint.color = palette[i % palette.size]
                paint.alpha = (random.nextFloat() * 112f * (1f - z)).toInt()
                paint.strokeWidth = .15f + random.nextFloat() * .75f
                canvas.drawArc(-r, -r, r, r, random.nextFloat() * 360f, random.nextFloat() * 92f, false, paint)
            }
            val filament = Path()
            repeat(96) { i ->
                val base = (i % 4) * 1.5708f + (random.nextFloat() + random.nextFloat() - 1f) * .58f
                val from = start + random.nextFloat() * 21f
                filament.rewind()
                for (j in 0..64) {
                    val r = from + j * span * .008f
                    val a = base - ln(r) * 2.9f + .05f * sin(7f * r + i)
                    val x = r * cos(a)
                    val y = r * sin(a)
                    if (j == 0) filament.moveTo(x, y) else filament.lineTo(x, y)
                }
                paint.color = palette[i % palette.size]
                paint.alpha = 10 + random.nextInt(18)
                paint.strokeWidth = .25f + random.nextFloat() * .9f
                canvas.drawPath(filament, paint)
            }
            return bitmap
        }
    }
}
