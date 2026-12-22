package com.local.tgphotosync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** 星弧 16 的 780 × 575 透明插画坐标系。容器拥有时钟、可见性和文字区域的渐隐。 */
internal class FlightAircraft(context: Context) {
    private val hero = requireNotNull(BitmapFactory.decodeResource(context.resources, R.drawable.starry_hero))
    // 离线示例来自 https://science.nasa.gov/photojournal/ ，文件数字对应原 PIA 编号。
    // NASA/JPL-Caltech 13932、03654、05421；NASA/JPL 00014；NASA/JPL/Space Science Institute
    // 13453；NASA/JPL-Caltech/UCLA 14104、15252。仅从应用资源读入，不访问用户媒体。
    private val photos = intArrayOf(
        R.drawable.flight_13932, R.drawable.flight_03654, R.drawable.flight_05421,
        R.drawable.flight_00014, R.drawable.flight_13453, R.drawable.flight_14104, R.drawable.flight_15252
    ).let { ids ->
        ids.shuffle()
        val options = BitmapFactory.Options().apply { inSampleSize = 4 }
        Array(ids.size) { requireNotNull(BitmapFactory.decodeResource(context.resources, ids[it], options)) }
    }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 17f
    }
    private val bounds = RectF()
    private val track = Path()
    private val hull = path("M113 185L700 35L705 40L535 405L386 300Q385 341 351 337L288 324Q268 321 271 293L263 287L128 195Z")
    private val edge = path("M118 186L698 39L532 400L387 294")
    private val wing = path("M157 178L664 47L339 208L256 220Z")
    private val fold = path("M398 270L684 52L528 389Z")
    private val idle = path("M0 0H780V478L574 413L531 406L401 373L308 316L263 297L119 198L0 167Z")
    private val orbit = path("M440 99C238 9 68 43 103 146C127 214 268 309 427 361C685 446 835 355 621 217")
    private val orbitMeasure = PathMeasure(orbit, false)
    private val shock = path("M-318 -196L0 0L-318 196")
    private val spark = path("M0 -14Q0 0 10.5 0Q0 0 0 14Q0 0 -10.5 0Q0 0 0 -14Z")
    private val violet = 0xad7aff
    private val cyan = 0x8beaff
    private val white = 0xf6ffff
    private val clamp = Shader.TileMode.CLAMP
    private val rainbow = SweepGradient(405f, 218f, intArrayOf(
        Color.WHITE, 0xff52faff.toInt(), 0xff4597ff.toInt(), 0xff6f52ff.toInt(),
        0xfffc5cf9.toInt(), 0xffffae80.toInt(), Color.WHITE
    ), null)
    private val tip = LinearGradient(525f, 317f, 525f, 398f, intArrayOf(
        0x000974d8, 0xff0b89de.toInt(), 0xff1cbdff.toInt(), 0xffc2fbff.toInt()
    ), floatArrayOf(0f, .38f, .83f, 1f), clamp)
    private val front = LinearGradient(0f, -192f, 0f, 192f, intArrayOf(
        0x00b875ff, 0x5a8b8cff, 0xcc6ce9ff.toInt(), Color.WHITE, 0xcf5deaff.toInt(), 0x65a369ff, 0x00965aff
    ), null, clamp)
    private val beam = LinearGradient(-90f, 0f, 8f, 0f, intArrayOf(
        0x0000feff, 0x5584faff, 0x0000feff
    ), floatArrayOf(0f, .91f, 1f), clamp)
    private val glow = RadialGradient(0f, 0f, 1f, intArrayOf(
        Color.WHITE, 0xff8beaff.toInt(), 0x608beaff, 0x008beaff
    ), floatArrayOf(0f, .12f, .42f, 1f), clamp)
    private val ripple = LinearGradient(0f, -.52f, 0f, 1.34f, intArrayOf(
        0x00b099ff, 0xff8beaff.toInt(), 0xfff6ffff.toInt(), 0x004e96ff
    ), floatArrayOf(0f, .31f, .54f, 1f), clamp)
    private val arc = Path().apply {
        for (i in 0..42) {
            val v = i / 42f * 1.62f - .62f
            val x = .94f * v * v
            val y = v + .34f * v * v
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
    }
    private val particleColors = intArrayOf(white, 0x4e96ff, cyan)
    private val rings = intArrayOf(0x63edff, 0x69bdff, 0x7689ff, violet, 0xdb89ff, 0xe7adff)
    private val dust = FloatArray(2 * 156 * 4).also { data ->
        val random = Random(6247)
        for (i in data.indices step 4) {
            data[i] = random.nextFloat()
            data[i + 1] = .6f + .72f * random.nextFloat()
            data[i + 2] = random.nextFloat() + random.nextFloat() - 1f
            data[i + 3] = (.85f + random.nextFloat().pow(3) * 3.5f) * .55f
        }
    }
    private val code = "0xAF3D {src} => 0110 fn() #2B <T/> :: 7C03 /dev/ ++i 8b[0] = 0xFF; if (x) {async} 0101 *ptr &0C return 42; ".repeat(2)
    private val glyphs = "78T4@M5G0A1FD9>52LG#K"
    private val plume = flameTexture()
    private val cards = Array(14) { Card() }
    private var lastTime = 0f
    private var phase = 0f

    fun draw(canvas: Canvas, cx: Float, cy: Float, width: Float, seconds: Float, progress: Float) {
        if (width <= 0f) return
        val p = progress.coerceIn(0f, 1f)
        val t = seconds.coerceAtLeast(0f)
        // 暂停时不推进照片和气流。系统静态模式使用稳定的起始帧。
        if (t == 0f) phase = 0f else phase += (t - lastTime).coerceIn(0f, .12f) * p
        lastTime = t
        canvas.save()
        val scale = width / 780f
        val rumble = p * sin(t * 2.7f).coerceAtLeast(0f).pow(8)
        canvas.translate(cx, cy)
        canvas.scale(scale, scale)
        canvas.translate(6f * rumble * sin(t * 91f), 8f * sin(t * 1.6f) + 3f * rumble * cos(t * 82f))
        canvas.rotate((.013f + .023f * p) * sin(t * 2.8f) * DEG)
        canvas.translate(-390f, -287.5f)
        if (p > .05f) {
            wingWake(canvas, -1, phase, p)
            wingWake(canvas, 1, phase, p)
        }
        if (p > .01f) exhaust(canvas, phase, p)
        val flying = smooth(p / .18f)
        if (flying < 1f) {
            canvas.save()
            canvas.clipPath(idle)
            canvas.clipOutPath(hull)
            canvas.drawBitmap(hero, 0f, 0f, paint(white, 1f - flying))
            canvas.drawPath(orbit, paint(white, .46f * (1f - flying), 28f, rainbow))
            canvas.drawPath(orbit, paint(white, .8f * (1f - flying), 8f, rainbow))
            for (i in 0..8) {
                val offset = (t * 60f + phase * 1530f + 16f * i) % 766f
                track.rewind()
                orbitMeasure.getSegment(offset, offset + 18f, track, true)
                orbitMeasure.getSegment(offset + 766f, offset + 784f, track, true)
                canvas.drawPath(track, paint(if (i < 3) white else cyan, (1f - flying) * (1f - i / 9f), 8f - .57f * i))
            }
            canvas.restore()
        }
        canvas.save()
        canvas.clipPath(hull)
        canvas.drawBitmap(hero, 0f, 0f, paint(white, 1f))
        if (flying > 0f) canvas.drawRect(402f, 317f, 586f, 407f, paint(white, flying, shader = tip))
        canvas.restore()
        if (flying > 0f) {
            canvas.drawPath(edge, paint(cyan, flying * .16f, 17f))
            canvas.drawPath(edge, paint(cyan, flying * .88f, 3f))
        }
        if (p > .01f) {
            cipher(canvas, wing, t, p, 151f, 203f, -.28f)
            cipher(canvas, fold, t, p, 401f, 285f, -.68f)
            canvas.save()
            canvas.translate(391f, 250f)
            canvas.rotate(-.56f * DEG)
            for (i in 0..10) {
                val u = cycle(t * 2.3f + i / 11f)
                val index = (i + (t * 8f).toInt()) % glyphs.length
                canvas.drawText(glyphs, index, index + 1, u * 215f, 0f, paint(white, p * minOf(1f, (1f - u) * 4f)))
            }
            canvas.restore()
        }
        movingPhotos(canvas, phase, p)
        if (p > .59f) shockwave(canvas, phase, (p - .59f) / .41f)
        flare(canvas, 698f, 39f, 17f + 8f * sin(t * 3f), 1f)
        canvas.restore()
    }

    private fun wingWake(c: Canvas, side: Int, t: Float, p: Float) {
        c.save()
        if (side < 0) c.translate(118f, 186f) else c.translate(532f, 400f)
        c.rotate(HEADING)
        c.scale(-p, side * (.6f + .4f * p))
        for (i in 0..5) {
            val u = cycle(i / 6f + t * .79f)
            val h = 25f + 116f * u
            val a = p * p * (1f - u) * minOf(1f, u * 14f)
            c.save()
            c.translate(395f * u, 0f)
            c.scale(h, h)
            c.drawPath(arc, paint(white, .074f * a, 37.2f / h, ripple))
            c.drawPath(arc, paint(white, .2f * a, 15.5f / h, ripple))
            c.drawPath(arc, paint(white, a, 3.1f / h, ripple))
            for (j in 1..3) {
                c.translate(2f / h, 0f)
                c.drawPath(arc, paint(white, .42f * a / j, 2.2f / h, ripple))
            }
            c.restore()
        }
        val start = if (side < 0) 0 else dust.size / 2
        for (i in 0 until 156) {
            val k = start + 4 * i
            val u = cycle(dust[k] + t * dust[k + 1])
            val x = 405f * u
            val y = 22f * u + dust[k + 2] * 106f * (.08f + u.pow(.72f))
            val size = dust[k + 3]
            val alpha = p * p * ((1f - u * u) * (.68f + .31f * cos(t * 9f + i * 1.17f)) + .15f * (1f - u))
            c.drawLine(x, y, x + size * 10f, y + size * .9f, paint(particleColors[i % 3], alpha, maxOf(.8f, size * .56f)))
        }
        flare(c, 0f, 0f, 30f, p * p)
        c.rotate(.58f * DEG * side)
        c.drawPath(spark, paint(white, p * p))
        c.restore()
    }

    // 预烘湍流纹理，分层伸缩代替每帧逐像素重算。唯一喷口位于锁右下，朝航向反向延伸。
    private fun flameTexture(): Bitmap {
        val colors = intArrayOf(0x4213b6, 0x7d26fe, 0xf740cd, 0x7f51ff, 0x209bff, 0x48f4ff, 0xc6ffff, 0xffffff)
        val ramp = IntArray(256) {
            val pos = it * colors.lastIndex / 255f
            val index = minOf(pos.toInt(), colors.lastIndex - 1)
            ColorUtils.blendARGB(colors[index], colors[index + 1], pos - index)
        }
        val pixels = IntArray(256 * 64)
        for (x in 0..255) {
            val u = x / 255f
            val spread = (.2f + smooth(u * 4f)) * (1f - .73f * u)
            for (y in 0..63) {
                val v = (y - 32f) / 20f
                val curl = sin(.15f * x + 5f * v) * cos(.073f * x - 9f * v) + .4f * sin(.25f * x + 16f * v)
                val heat = 1f - .68f * abs(v + .14f * curl) / spread - .55f * u + .17f * curl
                val alpha = (heat * 2.05f).coerceIn(0f, 1f) * (1f - u * u)
                pixels[y * 256 + x] = ((255f * alpha).toInt() shl 24) or ramp[(heat * 255f).toInt().coerceIn(0, 255)]
            }
        }
        return Bitmap.createBitmap(pixels, 256, 64, Bitmap.Config.ARGB_8888)
    }

    private fun exhaust(c: Canvas, t: Float, p: Float) {
        c.save()
        c.translate(344f, 318f)
        c.rotate(HEADING)
        c.scale(-p, .42f + .58f * p)
        val span = 705f * (.94f + .09f * sin(t * 9f) + .057f * sin(t * 18.3f))
        machRings(c, t, p, false)
        bounds.set(0f, -153f, span * 1.09f, 153f)
        c.drawBitmap(plume, null, bounds, paint(white, .32f * p))
        bounds.set(0f, -91f, span, 91f)
        c.drawBitmap(plume, null, bounds, paint(white, .86f * p))
        bounds.set(0f, -60f, 541f + 74f * sin(t * 12f), 60f)
        c.drawBitmap(plume, null, bounds, paint(white, .82f * p))
        machRings(c, t, p, true)
        for (i in 0..27) {
            val u = cycle(t * (1.06f + .17f * (i % 4)) + i * .618f)
            val y = sin(i * 2.4f) * 54f * (.3f + u * 1.36f)
            c.drawLine(u * span, y, u * span + 4f + i % 6 * 6f, y, paint(particleColors[i % 3], p * (1f - u), 2f))
        }
        c.restore()
    }

    private fun machRings(c: Canvas, t: Float, p: Float, near: Boolean) {
        val ignition = smooth((p - .18f) / .7f)
        if (ignition == 0f) return
        for (i in rings.indices) {
            val wave = sin(t * 12f - i * 1.52f)
            val x = 115f / p + 54f * (1.88f * i - .058f * i * i)
            val h = 56f * (1f - .08f * i) * (.96f + .065f * wave)
            val a = ignition * smooth((p - .18f - .08f * i) / .34f) * (1f - i / 6f) * (.87f + .13f * wave)
            if (a <= 0f) continue
            if (!near) flare(c, x, 0f, h * 1.45f, a * .7f)
            val start = if (near) -90f else 90f
            bounds.set(x - .31f * h, -h, x + .31f * h, h)
            c.drawArc(bounds, start, 180f, false, paint(rings[i], a * .2f, 20f))
            c.drawArc(bounds, start, 180f, false, paint(rings[i], a * .78f, 6f))
            c.drawArc(bounds, start, 180f, false, paint(white, a * .96f, 1.9f))
        }
    }

    private fun shockwave(c: Canvas, t: Float, speed: Float) {
        c.save()
        c.translate(698f, 39f)
        c.rotate(HEADING)
        ink.strokeJoin = Paint.Join.MITER
        for (i in 0..2) {
            val u = if (i == 0) 0f else cycle(t * 1.25f + .5f * i)
            val a = speed * (1f - u).pow(1.6f)
            c.save()
            c.translate(if (i == 0) 10f + 2f * sin(t * 11f) else 9f + 37f * u, 0f)
            c.scale(1f + u * .53f, 1f + u * .53f)
            c.drawPath(shock, paint(white, a * .1f, 21f, front))
            c.drawPath(shock, paint(white, a * .32f, 8f, front))
            c.drawPath(shock, paint(white, a, 2f, front))
            c.restore()
        }
        ink.strokeJoin = Paint.Join.ROUND
        c.restore()
    }

    private fun cipher(c: Canvas, clip: Path, t: Float, p: Float, x: Float, y: Float, angle: Float) {
        c.save()
        c.clipPath(clip)
        c.translate(x, y)
        c.rotate(angle * DEG)
        c.drawRect(-120f, -100f, 640f, 320f, paint(0x031775, p * .25f))
        val length = code.length / 2
        for (row in -3..9) {
            val shift = t * (7 + ((row + 3) * 7) % 12)
            val start = (length + (row + 3) * 31 - shift.toInt() % length) % length
            c.drawText(code, start, start + 64, 10f * (cycle(shift) - 6f), row * 20f,
                paint(if (row % 3 == 0) white else 0x9cffff, p * .86f))
        }
        c.translate(cycle(t * .78f) * 630f - 50f, 0f)
        c.drawRect(-90f, -110f, 8f, 290f, paint(white, p, shader = beam))
        c.restore()
    }

    // 五张卡片从七张打乱的照片中连续抽取，保证同屏不重复。轨迹和尾光共用同一采样函数。
    private class Card {
        val spin = if (Random.nextBoolean()) 1f else -1f
        val offset = Random.nextFloat() * .85f - .425f
        val turn = 1.9f + Random.nextFloat() * .74f
        val drift = Random.nextFloat() * 1.45f
        val span = 50f + Random.nextFloat() * 12f
        var x = 0f
        var y = 0f

        fun position(u: Float, side: Float) {
            val d = 386f * (1f - u) * (1f + .12f * u - .38f * u.pow(5))
            val lateral = side * smooth(d / 195f) * (span + 24f * sin(5.65f * u + drift)) - 18f * smooth(d / 88f)
            val a = .592f + .39f * (1f - smooth(d / 115f))
            x = 323f - d * cos(a) + lateral * sin(a)
            y = 289f + d * sin(a) + lateral * cos(a)
        }
    }

    private fun movingPhotos(c: Canvas, t: Float, p: Float) {
        val time = t * 3.35f + .28f
        for (i in 0..4) {
            val id = (time.toInt() + cards.size - i) % cards.size
            val card = cards[id]
            val side = if (id % 2 == 0) -1f else 1f
            val image = photos[id % photos.size]
            val u = (i + cycle(time)) / 5f
            val fade = smooth(u / .13f)
            if (p > .01f) {
                val start = maxOf(0f, u - .22f)
                val alpha = fade * p * smooth((1f - u) / .04f)
                track.rewind()
                for (j in 0..10) {
                    card.position(start + (u - start) * j / 10f, side)
                    if (j == 0) track.moveTo(card.x, card.y) else track.lineTo(card.x, card.y)
                }
                c.drawPath(track, paint(if (side > 0) violet else cyan, alpha * .28f, 9f))
                c.drawPath(track, paint(white, alpha * .66f, 1.7f))
            }
            card.position(u, side)
            val sweep = 5.65f * u + card.drift
            val angle = card.offset + card.spin * (card.turn * (.47f * u + .53f * u * u) - .56f) + .2f * side * sin(sweep)
            val pitch = .44f + .44f * sin(sweep + 1.25f)
            val yaw = .67f * sin(4.9f * u + card.offset + side)
            val scale = (.122f + .61f * (1f - u)) * smooth((1f - u) * 9f) * (.94f + .09f * cos(sweep))
            if (scale < .006f) continue
            c.save()
            c.translate(card.x, card.y)
            c.rotate(angle * DEG)
            c.scale(scale * cos(yaw), scale * cos(pitch))
            c.skew(sin(pitch) * sin(yaw) / cos(yaw), 0f)
            c.drawRoundRect(-72f, -45f, 72f, 45f, 10f, 10f, paint(white, fade, 5f))
            track.rewind()
            track.addRoundRect(-72f, -45f, 72f, 45f, 10f, 10f, Path.Direction.CW)
            c.clipPath(track)
            val ratio = maxOf(72f / image.width, 45f / image.height)
            bounds.set(-image.width * ratio, -image.height * ratio, image.width * ratio, image.height * ratio)
            c.drawBitmap(image, null, bounds, paint(white, fade))
            c.restore()
        }
        if (p > .01f) flare(c, 323f, 289f, 8f + p * (1f + cos(6.283185f * time)) * 7f, p)
    }

    private fun flare(c: Canvas, x: Float, y: Float, size: Float, alpha: Float) {
        c.save()
        c.translate(x, y)
        c.scale(size, size)
        c.drawCircle(0f, 0f, 1f, paint(white, alpha, shader = glow))
        c.restore()
    }

    private fun paint(rgb: Int, alpha: Float, stroke: Float = 0f, shader: Shader? = null): Paint {
        ink.color = (alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24 or rgb
        ink.style = if (stroke > 0f) Paint.Style.STROKE else Paint.Style.FILL
        ink.strokeWidth = stroke
        ink.shader = shader
        return ink
    }

    private companion object {
        const val HEADING = -33.69007f
        const val DEG = 57.29578f
        fun path(data: String) = requireNotNull(PathParser.createPathFromPathData(data))
        fun cycle(x: Float) = x - floor(x)
        fun smooth(x: Float): Float {
            val u = x.coerceIn(0f, 1f)
            return u * u * (3f - 2f * u)
        }
    }
}
