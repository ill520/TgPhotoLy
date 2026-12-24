package com.local.tgphotosync

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Size
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** 给待发送的暂存副本加水印，写成另一个文件。相册原件和暂存副本都不改动。 */
internal object WatermarkFile {
    /** 加好水印的文件和对应的文件名。HEIC、WebP 会存成 JPEG，扩展名随之改变。 */
    class Marked(val file: File, val name: String)

    private const val STRIP = 1024
    private const val JPEG_QUALITY = 96
    private const val MAX_PIXELS = 220_000_000L

    private enum class Kind { JPEG, PNG, OTHER }

    /** 按文件头判断能否处理。动图、GIF、RAW 等返回空。 */
    private fun kind(file: File): Kind? = RandomAccessFile(file, "r").use { input ->
        val head = ByteArray(minOf(64L, input.length()).toInt()).also(input::readFully)
        val text = head.toString(Charsets.ISO_8859_1)
        when {
            text.startsWith("\u00ff\u00d8") -> Kind.JPEG
            // APNG 的动画标记在图像数据之前，紧跟文件头或少量附加信息。
            text.startsWith("\u0089PNG") -> Kind.PNG.takeUnless { animatedPng(input) }
            text.startsWith("RIFF") && text.startsWith("WEBP", 8) ->
                Kind.OTHER.takeUnless { text.startsWith("VP8X", 12) && head.size > 20 && head[20].toInt() and 0x02 != 0 }
            text.startsWith("ftyp", 4) -> Kind.OTHER.takeIf {
                Build.VERSION.SDK_INT >= 28 && text.substring(8, minOf(12, text.length)) in setOf("heic", "heix", "mif1", "avif")
            }
            else -> null
        }
    }

    private fun animatedPng(input: RandomAccessFile): Boolean {
        var at = 8L
        while (at + 8 <= input.length()) {
            input.seek(at)
            val length = input.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also(input::readFully).toString(Charsets.ISO_8859_1)
            if (type == "acTL") return true
            if (type == "IDAT" || type == "IEND") return false
            at += 12 + length
        }
        return false
    }

    /**
     * 成功时把结果写进 [target]。不适合或无法处理时返回空，调用方照常发送原件。
     * 历史和实时可能同时发照片，大图逐张处理，避免内存叠加。
     */
    @Synchronized
    fun render(context: Context, source: File, name: String, config: WatermarkConfig, time: String, target: File,
               checkActive: () -> Unit): Marked? {
        if (!config.active) return null
        checkActive()
        return try {
            val kind = kind(source) ?: return null
            val exif = try { ExifInterface(source.path) } catch (_: IOException) { null } catch (_: RuntimeException) { null }
            val bitmap = compose(context, source, kind, exif, config, time, checkActive) ?: return null
            val png = kind == Kind.PNG
            try {
                target.outputStream().buffered(256 * 1024).use {
                    if (!bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)) return null
                }
            } finally {
                bitmap.recycle()
            }
            checkActive()
            if (!png && exif != null) copyExif(exif, target)
            val stem = name.substringBeforeLast('.', name)
            Marked(target, if (kind == Kind.OTHER) "$stem.jpg" else name)
        } catch (_: IOException) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** 分条读取原图画到新画布上，内存里始终只有一张大图。 */
    private fun compose(context: Context, source: File, kind: Kind, exif: ExifInterface?, config: WatermarkConfig, time: String,
                        checkActive: () -> Unit): Bitmap? {
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(source.path, false) ?: return null
        try {
            val rawWidth = decoder.width
            val rawHeight = decoder.height
            // 分条解码不会替任何格式转正。HEIC、AVIF 的角度写在容器里，以它为准。
            val orientation = if (kind == Kind.OTHER && isHeif(source)) heifOrientation(source, rawWidth, rawHeight) ?: return null
                else exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) ?: ExifInterface.ORIENTATION_NORMAL
            val turned = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
            val layout = WatermarkLayout(if (turned) rawHeight else rawWidth, if (turned) rawWidth else rawHeight, config, time)
            val pixels = layout.width.toLong() * layout.height
            if (pixels > MAX_PIXELS || !enoughMemory(context, pixels * 4)) return null
            fun strip(top: Int) = decoder.decodeRegion(Rect(0, top, rawWidth, minOf(top + STRIP, rawHeight)),
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
            var part = strip(0) ?: return null
            val transparent = kind == Kind.PNG && part.hasAlpha()
            // 沿用照片自己的色彩空间，广色域照片不会发灰。
            val space = part.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            val result = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888, transparent, space)
            var done = false
            try {
                val canvas = Canvas(result)
                // 带透明的 WebP 存成 JPEG 时用白底，免得透明处变黑。
                if (!transparent) canvas.drawColor(Color.WHITE)
                layout.drawBase(canvas)
                canvas.save()
                canvas.concat(upright(orientation, rawWidth, rawHeight).apply { postTranslate(layout.photo.left, layout.photo.top) })
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                var top = 0
                while (true) {
                    checkActive()
                    canvas.drawBitmap(part, 0f, top.toFloat(), paint)
                    part.recycle()
                    top += STRIP
                    if (top >= rawHeight) break
                    part = strip(top) ?: return null
                }
                canvas.restore()
                layout.drawText(canvas)
                done = true
                return result
            } finally {
                if (!done) result.recycle()
            }
        } finally {
            decoder.recycle()
        }
    }

    private fun isHeif(file: File) = RandomAccessFile(file, "r").use { input ->
        input.seek(4)
        ByteArray(4).also(input::readFully).toString(Charsets.ISO_8859_1) == "ftyp"
    }

    /** 读取容器里的旋转角度，并与系统显示这张图时的尺寸核对。对不上时返回空，改发原件，不冒险发出横倒的照片。 */
    private fun heifOrientation(file: File, width: Int, height: Int): Int? {
        if (Build.VERSION.SDK_INT < 28) return null
        val retriever = MediaMetadataRetriever()
        val degrees = try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_IMAGE_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: RuntimeException) {
            return null
        } finally {
            retriever.release()
        }
        val orientation = when (degrees) {
            0 -> ExifInterface.ORIENTATION_NORMAL
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> return null
        }
        val turned = degrees % 180 != 0
        val shown = shownSize(file) ?: return null
        return orientation.takeIf { shown.width == (if (turned) height else width) && shown.height == (if (turned) width else height) }
    }

    private class HeaderRead(val size: Size) : RuntimeException()

    /** 只读文件头得到显示尺寸，不解码画面。 */
    @RequiresApi(28)
    private fun shownSize(file: File): Size? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { _, info, _ -> throw HeaderRead(info.size) }
        null
    } catch (header: HeaderRead) {
        header.size
    }

    /** 除了成品画布，还要给条带、编码器和系统留出余量，不让手机因此杀掉同步。 */
    private fun enoughMemory(context: Context, bytes: Long): Boolean {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return !info.lowMemory && info.availMem - info.threshold > bytes + bytes / 4 + 64L * 1024 * 1024
    }

    /** 把传感器方向的画面转正，左上角落在原点。 */
    internal fun upright(orientation: Int, width: Int, height: Int): Matrix = Matrix().apply {
        val w = width.toFloat()
        val h = height.toFloat()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> { postScale(-1f, 1f); postTranslate(w, 0f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> { postRotate(180f); postTranslate(w, h) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> { postScale(1f, -1f); postTranslate(0f, h) }
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> { postRotate(90f); postTranslate(h, 0f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f); postTranslate(h, w) }
            ExifInterface.ORIENTATION_ROTATE_270 -> { postRotate(-90f); postTranslate(0f, w) }
        }
    }

    /** 拍摄时间、地点、机型等照原样带过去。画面已经转正，方向改回正常。写不进去时保留不带信息的图片。 */
    private fun copyExif(from: ExifInterface, target: File) {
        val backup = target.length()
        try {
            val to = ExifInterface(target.path)
            for (tag in TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.saveAttributes()
        } catch (error: IOException) {
            // 系统先写临时文件再替换，失败时可能留下残件，宁可发原件。
            if (target.length() < backup) throw error
        } catch (_: RuntimeException) {
        }
    }

    private val TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        "OffsetTime", "OffsetTimeOriginal", "OffsetTimeDigitized",
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE, "LensMake", "LensModel",
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF
    )
}
