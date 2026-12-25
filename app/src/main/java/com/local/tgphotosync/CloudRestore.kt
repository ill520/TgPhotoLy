package com.local.tgphotosync

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Collections
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** 取回的文件固定放在各公共目录的 TgPhotoLy 子文件夹。相册扫描跳过这里，避免取回后又被当成新照片发出。 */
internal object RestoredMedia {
    const val FOLDER = "TgPhotoLy"
    private val scanned = setOf("pictures", "movies")

    fun isRestored(relativePath: String?): Boolean {
        val path = relativePath?.lowercase(Locale.ROOT)?.trim('/')?.split('/') ?: return false
        return path.size >= 2 && path[0] in scanned && path[1] == FOLDER.lowercase(Locale.ROOT)
    }

    fun mimeOf(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT).let { extension ->
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: when (extension) {
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "dng" -> "image/x-adobe-dng"
            else -> "application/octet-stream"
        }
    }

    /** 先写入未公开的条目，[write] 全部成功后才显示在相册或下载目录，失败时删除半成品。 */
    fun save(context: Context, name: String, savedAt: Long, write: (OutputStream) -> Unit): Uri {
        val mime = mimeOf(name)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                insert(context, name, mime, savedAt, write)
            } catch (_: IllegalArgumentException) {
                // 少数格式系统不接受放进相册，改放下载目录，文件内容不变。
                insert(context, name, "application/octet-stream", savedAt, write)
            }
        } else saveLegacy(context, name, mime, savedAt, write)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun insert(context: Context, name: String, mime: String, savedAt: Long, write: (OutputStream) -> Unit): Uri {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(volume) to Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(volume) to Environment.DIRECTORY_MOVIES
            else -> MediaStore.Downloads.getContentUri(volume) to Environment.DIRECTORY_DOWNLOADS
        }
        val resolver = context.contentResolver
        val row = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/$FOLDER/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (savedAt > 0 && !mime.startsWith("application/")) put(MediaStore.MediaColumns.DATE_TAKEN, savedAt)
        }) ?: throw CloudFailure(R.string.cloud_error_storage)
        var published = false
        try {
            stream(resolver, row, write)
            setSavedTime(resolver, row, savedAt)
            published = resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1
            if (!published) throw CloudFailure(R.string.cloud_error_storage)
            return row
        } finally {
            if (!published) try { resolver.delete(row, null, null) } catch (_: RuntimeException) { }
        }
    }

    private fun stream(resolver: ContentResolver, row: Uri, write: (OutputStream) -> Unit) {
        val descriptor = try { resolver.openFileDescriptor(row, "w") } catch (_: IOException) { null }
            ?: throw CloudFailure(R.string.cloud_error_storage)
        descriptor.use {
            val output = java.io.FileOutputStream(it.fileDescriptor)
            write(output)
            try { Os.fsync(it.fileDescriptor) } catch (_: ErrnoException) { throw CloudFailure(R.string.cloud_error_storage) }
        }
    }

    /** 没有拍摄信息的截图和视频按文件时间排序，尽量恢复成原来的保存时间。 */
    private fun setSavedTime(resolver: ContentResolver, row: Uri, savedAt: Long) {
        if (savedAt <= 0) return
        try {
            @Suppress("DEPRECATION")
            val path = resolver.query(row, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return
            File(path).setLastModified(savedAt)
        } catch (_: RuntimeException) { }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, name: String, mime: String, savedAt: Long, write: (OutputStream) -> Unit): Uri {
        val type = when {
            mime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val folder = File(Environment.getExternalStoragePublicDirectory(type), FOLDER)
        if (!folder.isDirectory && !folder.mkdirs()) throw CloudFailure(R.string.cloud_error_permission)
        val target = saveLegacyFile(folder, name, savedAt, write)
        MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf(mime), null)
        return Uri.fromFile(target)
    }

    /** Android 8–9 直接写公共目录。临时文件独占创建，发布时遇到重名就换下一个名字。 */
    internal fun saveLegacyFile(folder: File, name: String, savedAt: Long, write: (OutputStream) -> Unit): File {
        val safe = name.replace('/', '_').replace('\u0000', '_').ifBlank { "file" }
        val stem = safe.substringBeforeLast('.')
        val extension = safe.substringAfterLast('.', "").let { if (it.isEmpty() || stem.isEmpty()) "" else ".$it" }
        val partial = try { File.createTempFile(".restore-", ".part", folder) }
            catch (_: IOException) { throw CloudFailure(R.string.cloud_error_permission) }
        try {
            val output = try { partial.outputStream() } catch (_: IOException) { throw CloudFailure(R.string.cloud_error_permission) }
            output.use(write)
            if (savedAt > 0) partial.setLastModified(savedAt)
            var index = 0
            while (true) {
                val target = File(folder, if (index == 0) safe else "${safe.removeSuffix(extension)} ($index)$extension")
                try {
                    Files.move(partial.toPath(), target.toPath())
                    return target
                } catch (_: FileAlreadyExistsException) {
                    index++
                } catch (_: IOException) {
                    throw CloudFailure(R.string.cloud_error_storage)
                }
            }
        } finally {
            partial.delete()
        }
    }
}

internal fun crc32Of(file: File): Long = CRC32().also { crc ->
    file.inputStream().use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            crc.update(buffer, 0, count)
        }
    }
}.value

/**
 * 取回一个文件：逐部分下载到应用私有缓存，全部核对后还原原件并写入相册。
 * 已下载的部分保留到成功为止，断网、取消或重启后继续时不重复下载。
 */
internal class CloudRestorer(
    private val context: Context, private val checkActive: () -> Unit,
    /** 当前文件已下载的字节数与总字节数，总数未知时为 0。 */
    private val progress: (Long, Long) -> Unit = { _, _ -> },
    private val client: (String) -> TelegramFileClient = { TelegramFileClient(context, it, checkActive) }
) {
    @Volatile private var active: TelegramFileClient? = null
    private var enhancedBot: Long? = null

    fun cancel() { active?.cancel() }

    fun restore(db: SyncDbHelper, file: CloudFile): Uri {
        if (!file.complete) throw CloudFailure(R.string.cloud_error_incomplete)
        val token = CloudTokens.find(context, file.target.botId) ?: throw CloudFailure(R.string.cloud_error_no_token)
        val parts = db.cloudParts(file.id)
        if (parts.size != file.target.parts || (file.target.form == CloudForm.DOCUMENT && parts.size != 1))
            throw CloudFailure(R.string.cloud_error_incomplete)
        val folder = File(root(context), folderName(file, parts))
        if (!folder.isDirectory && !folder.mkdirs()) throw CloudFailure(R.string.cloud_error_storage)
        val targets = parts.map { File(folder, "part-%03d".format(Locale.ROOT, it.index)) }
        val ready = parts.indices.filter { targets[it].isFile && (parts[it].file.bytes <= 0 || targets[it].length() == parts[it].file.bytes) }.toSet()
        val missing = parts.indices.filter { it !in ready }.sumOf { parts[it].file.bytes }
        val needed = missing + maxOf(file.target.size, file.bytes) + SPARE_BYTES
        if (context.cacheDir.usableSpace < needed)
            throw CloudFailure(R.string.cloud_error_space, android.text.format.Formatter.formatShortFileSize(context, needed))
        var done = ready.sumOf { targets[it].length() }
        progress(done, file.bytes)
        for ((index, part) in parts.withIndex()) {
            if (index in ready) continue
            checkActive()
            fetch(token, file.target.botId, part.file, targets[index]) { progress(done + it, file.bytes) }
            done += targets[index].length()
        }
        checkActive()
        val uri = when (file.target.form) {
            CloudForm.DOCUMENT -> RestoredMedia.save(context, file.target.name, file.target.savedAt) { out ->
                targets.single().inputStream().use { copyVerified(it, out, file.target, folder) }
            }
            CloudForm.VOLUMES -> extract(file, targets, folder)
            CloudForm.LIVE -> saveLive(file, parts, targets)
        }
        db.markCloudRestored(file, uri.toString())
        folder.deleteRecursively()
        return uri
    }

    private fun fetch(token: String, bot: Long, part: StoredFile, target: File, report: (Long) -> Unit) {
        if (part.bytes <= SplitArchive.DOWNLOAD_LIMIT_BYTES) {
            val direct = client(token)
            active = direct
            try { if (direct.download(part, target, report)) return } finally { active = null }
        }
        // 旧版发送的 20 MB 以上文件，机器人接口不提供下载。
        val archive = EnhancedArchive.current
        if (!archive.ready(context)) throw CloudFailure(R.string.cloud_error_enhanced)
        try {
            if (enhancedBot != bot) {
                archive.connect(context, token)
                enhancedBot = bot
            }
            archive.download(part, target, checkActive, report)
        } catch (error: IOException) {
            enhancedBot = null
            checkActive()
            throw CloudFailure(R.string.cloud_error_enhanced_failed, (error as? EnhancedFailure)?.message
                ?: context.getString(R.string.cloud_error_interrupted))
        }
    }

    /** 分卷直接拼接解压。大小、压缩包校验值与发送时记录的校验值都要一致。 */
    private fun extract(file: CloudFile, volumes: List<File>, folder: File): Uri =
        RestoredMedia.save(context, file.target.name, file.target.savedAt) { out ->
            try {
                SequenceInputStream(Collections.enumeration(volumes.map { it.inputStream() })).use { joined ->
                    ZipInputStream(joined.buffered(256 * 1024)).use { zip ->
                        zip.nextEntry ?: throw ZipException()
                        copyVerified(zip, out, file.target, folder)
                        if (zip.nextEntry != null) throw ZipException()
                    }
                }
            } catch (_: ZipException) {
                throw damaged(folder)
            } catch (_: java.io.EOFException) {
                throw damaged(folder)
            }
        }

    private fun copyVerified(input: InputStream, out: OutputStream, target: CloudTarget, folder: File) {
        val crc = CRC32()
        val buffer = ByteArray(256 * 1024)
        var size = 0L
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            crc.update(buffer, 0, count)
            size += count
            try { out.write(buffer, 0, count) } catch (_: IOException) { throw CloudFailure(R.string.cloud_error_storage) }
        }
        if (target.size > 0 && size != target.size || target.crc != null && crc.value != target.crc) throw damaged(folder)
    }

    // 内容不符时重新下载才有意义，不能一直复用坏的缓存。
    private fun damaged(folder: File): CloudFailure {
        folder.deleteRecursively()
        return CloudFailure(R.string.cloud_error_mismatch)
    }

    /** 实况照片在 Telegram 里已拆开，分别存成一张照片和一段视频。 */
    private fun saveLive(file: CloudFile, parts: List<CloudPart>, targets: List<File>): Uri {
        val stem = file.target.name.substringBeforeLast('.').ifBlank { "live_photo" }
        var photo: Uri? = null
        var video: Uri? = null
        for ((index, part) in parts.withIndex()) {
            val still = part.file.role == StoredFile.LIVE_PHOTO
            val uri = RestoredMedia.save(context, stem + if (still) ".jpg" else ".mp4", file.target.savedAt) { out ->
                targets[index].inputStream().use { it.copyTo(out) }
            }
            if (still) photo = uri else video = uri
        }
        return photo ?: video ?: throw CloudFailure(R.string.cloud_error_incomplete)
    }

    companion object {
        private const val SPARE_BYTES = 32L * 1024 * 1024

        internal fun root(context: Context) = File(context.cacheDir, "cloud-restore")

        /** 目录名包含各部分编号，同一记录重新上传后不会误用旧缓存。 */
        private fun folderName(file: CloudFile, parts: List<CloudPart>): String =
            "${file.id}-" + telegramChannelKey(parts.joinToString("|") { it.file.fileId }).take(16)

        /** 取回的文件是否还在手机上。用户删掉后可以再次取回。 */
        fun stillPresent(context: Context, uri: String?): Boolean {
            val target = uri?.let(Uri::parse) ?: return false
            if (target.scheme == "file") return target.path?.let { File(it).isFile } == true
            return try {
                context.contentResolver.query(target, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } == true
            } catch (_: RuntimeException) { false }
        }
    }
}

/** 批量取回前核对原件是否还在手机里。录音清单在一次任务里只读取一遍。 */
internal class LocalOriginals(private val context: Context) {
    private val recordings by lazy {
        // 文件夹授权失效时无法确认，按手机里没有处理，最多多下载一份。
        try { RecordingAccess.files(context).associateBy { it.documentId } }
        catch (_: IOException) { emptyMap() } catch (_: RuntimeException) { emptyMap() }
    }

    fun present(target: CloudTarget): Boolean {
        if (target.mediaId.startsWith(RECORDING_LOG_PREFIX))
            return recordings[target.mediaId.removePrefix(RECORDING_LOG_PREFIX)]?.let { it.name == target.name && it.size == target.size } == true
        return try { sameRow(target) || sameFile(target) } catch (_: RuntimeException) { false }
    }

    /** 同一索引编号、同名且大小一致。 */
    private fun sameRow(target: CloudTarget): Boolean {
        val match = MEDIA_ID.matchEntire(target.mediaId) ?: return false
        val volume = match.groupValues[3].ifEmpty { "external" }
        if (match.groupValues[4].isNotEmpty() &&
            mediaIndexVersion(context, volume)?.let(::mediaIndexEpoch) != match.groupValues[4]) return false
        val collection = if (match.groupValues[1] == "img") MediaStore.Images.Media.getContentUri(volume)
            else MediaStore.Video.Media.getContentUri(volume)
        return context.contentResolver.query(ContentUris.withAppendedId(collection, match.groupValues[2].toLong()),
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            it.moveToFirst() && if (target.size > 0) it.getString(0) == target.name && it.getLong(1) == target.size
                // 加了水印的照片与原件大小不同，扩展名也可能变成 jpg，按编号和主文件名核对。
                else it.getString(0).orEmpty().substringBeforeLast('.') == target.name.substringBeforeLast('.')
        } == true
    }

    /** 相册重建索引后编号会变，从频道找回的记录也没有编号，改用文件名加大小核对。大小未知时用保存日期代替。 */
    private fun sameFile(target: CloudTarget): Boolean {
        val columns = arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        return listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI).any { collection ->
            context.contentResolver.query(collection, columns, "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(target.name), null)?.use {
                generateSequence { if (it.moveToNext()) it else null }.any { row ->
                    if (target.size > 0) row.getLong(0) == target.size
                    else target.savedAt > 0 && kotlin.math.abs(row.getLong(1) * 1_000 - target.savedAt) <= DAY_MS
                }
            } == true
        }
    }

    private companion object {
        val MEDIA_ID = Regex("(img|vid)_([1-9][0-9]*)(?:@([a-zA-Z0-9_-]+)!([0-9a-f]{64}))?")
        const val DAY_MS = 24L * 60 * 60 * 1_000
    }
}
