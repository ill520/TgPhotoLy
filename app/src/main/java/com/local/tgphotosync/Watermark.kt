package com.local.tgphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import androidx.annotation.StringRes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 三种版式。排法参考手机相机常见的样子，不使用任何厂商的商标和字体。 */
internal enum class WatermarkStyle(val stored: String, @StringRes val label: Int) {
    /** 照片下方加一条白边，左边文字，右边时间。 */
    BOTTOM("bottom", R.string.watermark_style_bottom),
    /** 文字直接盖在照片左下角，不改变照片尺寸。 */
    OVERLAY("overlay", R.string.watermark_style_overlay),
    /** 四周白边像相框，文字和时间在下方居中。 */
    FRAME("frame", R.string.watermark_style_frame);

    companion object {
        fun of(value: String?) = entries.firstOrNull { it.stored == value } ?: BOTTOM
    }
}

internal data class WatermarkConfig(
    val enabled: Boolean = false, val style: WatermarkStyle = WatermarkStyle.BOTTOM, val text: String = "",
    /** 文字大小，百分比。 */
    val size: Int = 100,
    /** 文字不透明程度，百分比，100 为完全不透明。 */
    val opacity: Int = 100,
    val showTime: Boolean = true,
    /** 默认只给相机拍的照片加，截屏、下载等图片保持原样。 */
    val allImages: Boolean = false
) {
    val hasContent: Boolean get() = text.isNotBlank() || showTime
    /** 打开了开关并且确实有内容可印。 */
    val active: Boolean get() = enabled && hasContent
}

internal object Watermark {
    const val MAX_TEXT = 40
    val SIZE = 50..200
    val OPACITY = 20..100
    private const val PREFS = "photo_watermark"
    private val TIME = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm", Locale.ROOT)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): WatermarkConfig = prefs(context).let {
        WatermarkConfig(it.getBoolean("enabled", false), WatermarkStyle.of(it.getString("style", null)),
            it.getString("text", null) ?: Build.MODEL.orEmpty().take(MAX_TEXT),
            it.getInt("size", 100).coerceIn(SIZE), it.getInt("opacity", 100).coerceIn(OPACITY),
            it.getBoolean("time", true), it.getBoolean("all_images", false))
    }

    fun save(context: Context, config: WatermarkConfig) = prefs(context).edit()
        .putBoolean("enabled", config.enabled).putString("style", config.style.stored)
        .putString("text", config.text.take(MAX_TEXT)).putInt("size", config.size).putInt("opacity", config.opacity)
        .putBoolean("time", config.showTime).putBoolean("all_images", config.allImages).apply()

    /** 照片出现在相册里的时间，精确到分钟。 */
    fun timeLabel(albumSeconds: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        TIME.format(Instant.ofEpochSecond(albumSeconds).atZone(zone))

    /** 系统没给出入库时间时，才用文件的保存时间代替。 */
    fun albumSecond(item: MediaItem): Long = item.added?.takeIf { it > 0 } ?: item.savedSecondOr(System.currentTimeMillis() / 1000)
}

/**
 * 按照片尺寸算好的版式。预览和真正发送使用同一份排版，各项尺寸都按照片短边的比例计算，
 * 所以预览看到的就是发出去的样子。照片应画在 [photo] 位置，先 [drawBase]，再画照片，最后 [drawText]。
 */
internal class WatermarkLayout(photoWidth: Int, photoHeight: Int, private val config: WatermarkConfig, time: String) {
    val width: Int
    val height: Int
    val photo: RectF
    private class Line(val text: String, val paint: Paint, val x: Float, val baseline: Float)
    private val lines = ArrayList<Line>()

    init {
        val short = minOf(photoWidth, photoHeight).toFloat()
        val unit = (short * 0.034f * config.size / 100f).coerceAtLeast(1f)
        val title = config.text.trim().takeIf { it.isNotEmpty() }
        val clock = time.takeIf { config.showTime }
        val alpha = (255 * config.opacity / 100f).toInt().coerceIn(0, 255)
        fun paint(bold: Boolean, size: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            textSize = size
            this.color = color
            this.alpha = alpha
        }
        when (config.style) {
            WatermarkStyle.OVERLAY -> {
                width = photoWidth
                height = photoHeight
                photo = RectF(0f, 0f, photoWidth.toFloat(), photoHeight.toFloat())
                val margin = short * 0.045f
                fun white(bold: Boolean, size: Float) = paint(bold, size, Color.WHITE).apply {
                    // 浅色画面上也看得清。
                    setShadowLayer(size * 0.18f, 0f, size * 0.04f, Color.argb(alpha * 3 / 5, 0, 0, 0))
                }
                var bottom = height - margin
                clock?.let {
                    val pen = white(false, unit * if (title == null) 1f else 0.78f)
                    fit(pen, it, width - 2 * margin)
                    lines += Line(it, pen, margin, bottom - pen.fontMetrics.descent)
                    bottom -= pen.fontSpacing * 1.08f
                }
                title?.let {
                    val pen = white(true, unit * 1.2f)
                    fit(pen, it, width - 2 * margin)
                    lines += Line(it, pen, margin, bottom - pen.fontMetrics.descent)
                }
            }
            WatermarkStyle.BOTTOM -> {
                width = photoWidth
                val bar = (unit * 3.4f).coerceAtLeast(2f)
                height = photoHeight + Math.round(bar)
                photo = RectF(0f, 0f, photoWidth.toFloat(), photoHeight.toFloat())
                val margin = short * 0.045f
                val left = paint(true, unit * 1.15f, INK)
                val right = paint(false, unit * 0.92f, SOFT)
                val gap = if (title != null && clock != null) margin else 0f
                val needed = (title?.let(left::measureText) ?: 0f) + (clock?.let(right::measureText) ?: 0f)
                val room = width - 2 * margin - gap
                if (needed > room && needed > 0) for (pen in listOf(left, right)) pen.textSize *= room / needed
                fun center(pen: Paint) = photoHeight + bar / 2 - (pen.fontMetrics.ascent + pen.fontMetrics.descent) / 2
                title?.let { lines += Line(it, left, margin, center(left)) }
                clock?.let {
                    lines += Line(it, right, if (title == null) margin else width - margin - right.measureText(it), center(right))
                }
            }
            WatermarkStyle.FRAME -> {
                val side = Math.round(short * 0.045f).coerceAtLeast(1)
                width = photoWidth + 2 * side
                val pens = listOfNotNull(title?.let { it to paint(true, unit * 1.25f, INK) },
                    clock?.let { it to paint(false, unit * 0.88f, SOFT) })
                pens.forEach { (text, pen) -> fit(pen, text, width - 2f * side) }
                val spacing = unit * 0.25f
                val block = pens.sumOf { it.second.fontSpacing.toDouble() }.toFloat() + spacing * (pens.size - 1).coerceAtLeast(0)
                val foot = block + unit * 1.8f
                height = photoHeight + side + Math.round(foot)
                photo = RectF(side.toFloat(), side.toFloat(), (side + photoWidth).toFloat(), (side + photoHeight).toFloat())
                var top = photo.bottom + (foot - block) / 2
                for ((text, pen) in pens) {
                    lines += Line(text, pen, (width - pen.measureText(text)) / 2, top - pen.fontMetrics.ascent)
                    top += pen.fontSpacing + spacing
                }
            }
        }
    }

    private fun fit(pen: Paint, text: String, room: Float) {
        val needed = pen.measureText(text)
        if (needed > room && needed > 0) pen.textSize *= room / needed
    }

    fun drawBase(canvas: Canvas) {
        if (config.style != WatermarkStyle.OVERLAY) canvas.drawColor(Color.WHITE)
    }

    fun drawText(canvas: Canvas) = lines.forEach { canvas.drawText(it.text, it.x, it.baseline, it.paint) }

    private companion object {
        val INK = Color.rgb(24, 24, 26)
        val SOFT = Color.rgb(110, 112, 118)
    }
}
