package com.local.tgphotosync

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import android.widget.Toast
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 对手机里已有文件的操作：打开、分享、导出日志，以及跳到 Telegram 里的原消息。只读取和新增，不删除。 */
internal object RecordFiles {
    /** 取回位置仍能读取时返回可交给其他应用的地址。读取数据库和文件，须在后台调用。 */
    fun existing(context: Context, saved: String): Uri? {
        val uri = Uri.parse(saved)
        val shareable = if (uri.scheme == "file") mediaUri(context, uri.path ?: return null) else uri
        return try {
            context.contentResolver.openFileDescriptor(shareable ?: return null, "r")?.use { shareable }
        } catch (_: IOException) { null } catch (_: RuntimeException) { null }
    }

    /** Android 9 及以下存的是文件路径，系统不允许直接交给其他应用，换成相册里的编号。 */
    @Suppress("DEPRECATION")
    private fun mediaUri(context: Context, path: String): Uri? {
        val files = MediaStore.Files.getContentUri("external")
        return try {
            context.contentResolver.query(files, arrayOf(BaseColumns._ID), "${MediaStore.MediaColumns.DATA}=?", arrayOf(path), null)
                ?.use { if (it.moveToFirst()) ContentUris.withAppendedId(files, it.getLong(0)) else null }
        } catch (_: RuntimeException) { null }
    }

    fun open(activity: Activity, uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, activity.contentResolver.getType(uri) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!start(activity, view)) toast(activity, R.string.cloud_open_none)
    }

    fun share(activity: Activity, uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType(activity.contentResolver.getType(uri) ?: "*/*")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(null, uri)
        if (!start(activity, Intent.createChooser(send, null))) toast(activity, R.string.cloud_open_none)
    }

    /** 先直接交给 Telegram 应用，没有安装时再用网页链接。 */
    fun openMessage(activity: Activity, message: Pair<Long, Long>) {
        val (channel, post) = message
        val opened = listOf("tg://privatepost?channel=$channel&post=$post", "https://t.me/c/$channel/$post")
            .any { start(activity, Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
        if (!opened) toast(activity, R.string.cloud_open_telegram_missing)
    }

    /** 当前是否在用按流量计费的网络。无法判断时按不计费处理，只影响提示。 */
    fun metered(context: Context): Boolean =
        try { context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered } catch (_: RuntimeException) { false }

    /** 返回导出的文件和条数，没有写成时抛出异常，不留半个文件。 */
    fun exportLog(context: Context, store: SyncLogStore, scope: LogMediaScope, filter: String?, query: LogQuery): Pair<Uri, Int> {
        val name = "TgPhotoLy-${context.getString(R.string.log_export_name)}-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".csv"
        var written = 0
        val uri = RestoredMedia.save(context, name, 0) { written = store.export(scope, filter, query, it) }
        return uri to written
    }

    private fun start(activity: Activity, intent: Intent): Boolean =
        try { activity.startActivity(intent); true } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    private fun toast(activity: Activity, text: Int) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
