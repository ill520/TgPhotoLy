package com.local.tgphotosync

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.BaseColumns
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import java.io.IOException
import java.util.concurrent.Executors

/** 预览区。照片只解码一次，拖动滑块时直接重画，排版与发送时完全相同。 */
class WatermarkPreview @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var photo: Bitmap? = null
    private var time = ""
    private var config = WatermarkConfig()
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val edge = Paint().apply {
        style = Paint.Style.STROKE
        color = ContextCompat.getColor(context, R.color.app_muted)
        alpha = 90
    }

    internal fun show(photo: Bitmap, time: String) {
        this.photo = photo
        this.time = time
        invalidate()
    }

    internal fun show(config: WatermarkConfig) {
        this.config = config
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val image = photo ?: return
        // 没有内容可印时与发送时一样保持原图。
        val plain = !config.hasContent
        val layout = WatermarkLayout(image.width, image.height, if (plain) config.copy(style = WatermarkStyle.OVERLAY) else config, time)
        val scale = minOf(width / layout.width.toFloat(), height / layout.height.toFloat())
        val left = (width - layout.width * scale) / 2
        val top = (height - layout.height * scale) / 2
        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, layout.width.toFloat(), layout.height.toFloat())
        layout.drawBase(canvas)
        canvas.drawBitmap(image, null, layout.photo, smooth)
        if (!plain) layout.drawText(canvas)
        canvas.restore()
        canvas.drawRect(left, top, left + layout.width * scale, top + layout.height * scale, edge)
    }
}

/** 照片水印设置。改动立即保存，下一张照片起生效；预览用手机里最近拍的照片，只读取不修改。 */
internal class WatermarkActivity : AppCompatActivity() {
    private class Sample(val uri: Uri, val added: Long)

    private lateinit var preview: WatermarkPreview
    private lateinit var source: TextView
    private lateinit var status: TextView
    private lateinit var sizeLabel: TextView
    private lateinit var opacityLabel: TextView
    private lateinit var next: Button
    private lateinit var config: WatermarkConfig
    private var samples = emptyList<Sample>()
    private var index = 0
    private var filling = false
    private val loader = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watermark)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.watermarkBack, R.id.watermarkContent)
        preview = findViewById(R.id.watermarkPreview)
        source = findViewById(R.id.watermarkSource)
        status = findViewById(R.id.watermarkStatus)
        sizeLabel = findViewById(R.id.watermarkSizeLabel)
        opacityLabel = findViewById(R.id.watermarkOpacityLabel)
        next = findViewById(R.id.watermarkNext)
        config = Watermark.load(this)
        index = savedInstanceState?.getInt("sample") ?: 0
        bind()
        fill()
        next.setOnClickListener {
            index = (index + 1) % samples.size.coerceAtLeast(1)
            loadPhoto()
        }
        findViewById<View>(R.id.watermarkReset).setOnClickListener {
            update(WatermarkConfig(enabled = config.enabled, text = Build.MODEL.orEmpty().take(Watermark.MAX_TEXT)))
            fill()
        }
        val app = applicationContext
        loader.execute {
            val found = try { recentPhotos(app) } catch (_: RuntimeException) { emptyList() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                samples = found
                next.isVisible = found.size > 1
                loadPhoto()
            }
        }
    }

    private fun bind() {
        findViewById<SwitchCompat>(R.id.swWatermark).setOnCheckedChangeListener { _, on -> change { copy(enabled = on) } }
        findViewById<SwitchCompat>(R.id.swWatermarkTime).setOnCheckedChangeListener { _, on -> change { copy(showTime = on) } }
        findViewById<SwitchCompat>(R.id.swWatermarkAll).setOnCheckedChangeListener { _, on -> change { copy(allImages = on) } }
        findViewById<RadioGroup>(R.id.watermarkStyles).setOnCheckedChangeListener { _, id ->
            STYLES.entries.firstOrNull { it.value == id }?.let { change { copy(style = it.key) } }
        }
        findViewById<EditText>(R.id.watermarkText).doAfterTextChanged {
            change { copy(text = it.toString().take(Watermark.MAX_TEXT)) }
        }
        fun slider(id: Int, range: IntRange, apply: WatermarkConfig.(Int) -> WatermarkConfig) = findViewById<SeekBar>(id).apply {
            max = (range.last - range.first) / STEP
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) =
                    change { apply(range.first + progress * STEP) }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        slider(R.id.watermarkSize, Watermark.SIZE) { copy(size = it) }
        slider(R.id.watermarkOpacity, Watermark.OPACITY) { copy(opacity = it) }
    }

    /** 把当前设置填到控件上，期间不触发保存。 */
    private fun fill() {
        filling = true
        findViewById<SwitchCompat>(R.id.swWatermark).isChecked = config.enabled
        findViewById<SwitchCompat>(R.id.swWatermarkTime).isChecked = config.showTime
        findViewById<SwitchCompat>(R.id.swWatermarkAll).isChecked = config.allImages
        findViewById<RadioGroup>(R.id.watermarkStyles).check(STYLES.getValue(config.style))
        findViewById<EditText>(R.id.watermarkText).setText(config.text)
        findViewById<SeekBar>(R.id.watermarkSize).progress = (config.size - Watermark.SIZE.first) / STEP
        findViewById<SeekBar>(R.id.watermarkOpacity).progress = (config.opacity - Watermark.OPACITY.first) / STEP
        filling = false
        render()
    }

    private fun change(edit: WatermarkConfig.() -> WatermarkConfig) {
        if (!filling) update(config.edit())
    }

    private fun update(next: WatermarkConfig) {
        if (next == config) return
        config = next
        Watermark.save(this, next)
        render()
    }

    private fun render() {
        preview.show(config)
        STYLES.forEach { (style, id) -> findViewById<View>(id).isSelected = style == config.style }
        sizeLabel.text = getString(R.string.watermark_size, config.size)
        opacityLabel.text = getString(R.string.watermark_opacity, config.opacity)
        status.setText(when {
            !config.hasContent -> R.string.watermark_empty
            config.enabled -> R.string.watermark_status_on
            else -> R.string.watermark_status_off
        })
    }

    private fun loadPhoto() {
        val sample = samples.getOrNull(index % samples.size.coerceAtLeast(1))
        next.isEnabled = false
        val app = applicationContext
        loader.execute {
            val own = sample?.let { decode(app, it.uri) }
            val image = own ?: BitmapFactory.decodeResource(app.resources, R.drawable.flight_13453)
            val time = Watermark.timeLabel(if (own != null) sample.added else System.currentTimeMillis() / 1000)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                next.isEnabled = true
                image?.let { preview.show(it, time) }
                source.text = getString(if (own != null) R.string.watermark_source_photo else R.string.watermark_source_sample, time)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("sample", index)
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }

    private companion object {
        const val STEP = 5
        const val PREVIEW_SIDE = 1600
        val STYLES = mapOf(WatermarkStyle.BOTTOM to R.id.watermarkBottom, WatermarkStyle.OVERLAY to R.id.watermarkOverlay,
            WatermarkStyle.FRAME to R.id.watermarkFrame)

        /** 最近的照片，优先相机拍的，最多 30 张。没有相册权限时返回空，改用内置示例图。 */
        fun recentPhotos(context: Context): List<Sample> {
            if (!MainActivity.hasFullMediaAccess(context)) return emptyList()
            val folder = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH
                else @Suppress("DEPRECATION") MediaStore.MediaColumns.DATA
            val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val camera = ArrayList<Sample>()
            val other = ArrayList<Sample>()
            context.contentResolver.query(images, arrayOf(BaseColumns._ID, MediaStore.MediaColumns.DATE_ADDED, folder), null, null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { rows ->
                var seen = 0
                while (camera.size < 30 && seen++ < 500 && rows.moveToNext()) {
                    val sample = Sample(ContentUris.withAppendedId(images, rows.getLong(0)), rows.getLong(1))
                    if (rows.getString(2).orEmpty().contains("DCIM/Camera")) camera += sample else if (other.size < 30) other += sample
                }
            }
            return camera.ifEmpty { other }
        }

        fun decode(context: Context, uri: Uri): Bitmap? = try {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) / PREVIEW_SIDE).coerceAtLeast(1))
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val options = BitmapFactory.Options().apply {
                    inSampleSize = Integer.highestOneBit((maxOf(bounds.outWidth, bounds.outHeight) / PREVIEW_SIDE).coerceAtLeast(1))
                }
                val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                val orientation = context.contentResolver.openInputStream(uri)?.use {
                    android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
                } ?: 1
                raw?.let { Bitmap.createBitmap(it, 0, 0, it.width, it.height, WatermarkFile.upright(orientation, it.width, it.height), true) }
            }
        } catch (_: IOException) { null } catch (_: RuntimeException) { null } catch (_: OutOfMemoryError) { null }
    }
}
