package com.local.tgphotosync

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.IOException
import java.util.concurrent.Executors

/**
 * 列表左侧的小图。只读手机里的文件：取回过的读取回的那份，其余要与记录核对一致才显示。
 * 找不到时显示类型图标，不会为了预览去 Telegram 下载。除后台读取外都在主线程使用。
 */
internal class RecordThumbnails(private val context: Context) : AutoCloseable {
    private val edge = (96 * context.resources.displayMetrics.density).toInt()
    private val inspector = RecordMediaInspector(context, edge)
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val signal = CancellationSignal()
    private val missing = HashSet<String>()
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun bind(view: ImageView, row: SyncLogRow) {
        val restored = row.cloud?.restoredUri
        val key = "${row.mediaId}|${restored.orEmpty()}|${row.loggedAt}"
        view.tag = key
        cache[key]?.let { return show(view, it) }
        view.scaleType = ImageView.ScaleType.CENTER
        view.setImageResource(row.kind?.icon ?: R.drawable.ic_record_file)
        if (key in missing || restored == null && !row.gallery || row.kind == LogKind.AUDIO || executor.isShutdown) return
        executor.execute {
            // 快速滑过的行已经换成别的记录，不再读取。
            if (view.tag != key || signal.isCanceled) return@execute
            val image = restored?.let(::restoredThumbnail) ?: if (!row.gallery) null else try {
                inspector.inspect(row.mediaId, row.fileName?.takeIf { it.isNotBlank() }, row.loggedAt, signal).thumbnail
            } catch (_: RuntimeException) { null }
            main.post {
                if (image == null) missing += key else {
                    cache.put(key, image)
                    if (view.tag == key) show(view, image)
                }
            }
        }
    }

    private fun show(view: ImageView, image: Bitmap) {
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setImageBitmap(image)
    }

    private fun restoredThumbnail(uri: String): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try { context.contentResolver.loadThumbnail(Uri.parse(uri), Size(edge, edge), signal) }
            catch (_: IOException) { null } catch (_: RuntimeException) { null }
    }

    /** 用户刷新时重新查找之前没找到的文件。 */
    fun retryMissing() = missing.clear()

    override fun close() {
        signal.cancel()
        executor.shutdownNow()
        main.removeCallbacksAndMessages(null)
    }
}
