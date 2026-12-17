package com.local.tgphotosync

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId

/** 只有用户确认的分享才发布到待发队列。目录名绑定接收方与内容，文件保留原名。 */
internal object SharedRecordings {
    private const val DIR = "recording_inbox"
    private const val PREFIX = "shared:sha256:"
    private const val STAGING = ".staging-"
    private val bucket = Regex("[0-9a-f]{64}-[0-9a-f]{64}")
    private val unsafeText = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
    private val active = mutableSetOf<File>()
    const val MAX_ITEMS = 50

    sealed class Result {
        data class Accepted(val count: Int, val duplicates: Int = 0, val failed: Int = 0) : Result()
        data class Rejected(val reason: String) : Result()
    }

    // 只能由应用构造。不能从外部传入目标、路径或已确认标记。
    class Item internal constructor(
        val uri: Uri, val name: String, val size: Long, val time: Long,
        val target: String, internal val legacy: File?
    )

    class Selection internal constructor(val items: List<Item>, val error: String? = null)

    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** 旧版复制的文件没有用户确认过的接收方，保留副本，交由用户在录音设置复核。 */
    fun legacy(context: Context): List<File> =
        dir(context).listFiles().orEmpty().filter { it.isFile && acceptsRecording(it.name) && it.length() > 0 }
            .sortedBy { it.lastModified() }.take(MAX_ITEMS)

    @Synchronized
    fun files(context: Context): List<RecordingDocument> =
        dir(context).listFiles().orEmpty().mapNotNull { folder ->
            if (folder.name.startsWith(STAGING) && folder !in active) folder.deleteRecursively()
            if (!folder.isDirectory || !bucket.matches(folder.name)) return@mapNotNull null
            val file = folder.listFiles()?.singleOrNull() ?: return@mapNotNull null
            if (!file.isFile || !acceptsRecording(file.name) || file.length() <= 0L) return@mapNotNull null
            RecordingDocument(Uri.fromFile(file), PREFIX + folder.name.substringAfter('-'), file.name,
                file.length(), file.lastModified())
        }.sortedBy { it.recordedAt }

    fun contentId(file: RecordingDocument): String? =
        file.documentId.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)

    fun matchingId(input: InputStream, checkActive: () -> Unit): String {
        val hash = MessageDigest.getInstance("SHA-256")
        digest(input, hash) { _, _ -> checkActive() }
        return PREFIX + hash.hexDigest()
    }

    fun approved(file: RecordingDocument, channelKey: String): Boolean {
        val digest = contentId(file) ?: return false
        return File(file.uri.path ?: return false).parentFile?.name == "$channelKey-$digest"
    }

    @Synchronized
    fun remove(context: Context, document: RecordingDocument) {
        val file = File(document.uri.path ?: return)
        val folder = file.parentFile ?: return
        if (folder.parentFile != dir(context) || !bucket.matches(folder.name) ||
            folder.name.substringAfter('-') != contentId(document) || file.name != document.name ||
            file.length() != document.size) return
        if (file.delete()) folder.delete()
    }

    private fun target(context: Context, time: Long): String? {
        val year = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).year
        return RealtimeSyncSettings.recordingTargets(context, year).singleOrNull()
    }

    /** 预览只查询名称、大小和已核验的目的地，不打开录音流。 */
    fun prepare(context: Context, uris: List<Uri>): Selection {
        if (uris.size > MAX_ITEMS) return Selection(emptyList(), context.getString(R.string.recording_share_limit))
        return selection(context, uris.distinct().map { it to null })
    }

    fun prepareLegacy(context: Context): Selection =
        selection(context, legacy(context).map { Uri.fromFile(it) to it })

    private fun selection(context: Context, sources: List<Pair<Uri, File?>>): Selection {
        fun reject(id: Int) = Selection(emptyList(), context.getString(id))
        if (sources.isEmpty()) return reject(R.string.recording_share_invalid)
        if (sources.size > MAX_ITEMS) return reject(R.string.recording_share_limit)
        val now = System.currentTimeMillis()
        val items = sources.map { (uri, legacy) ->
            val (name, size) = metadata(context, uri, legacy) ?: return reject(R.string.recording_share_invalid)
            if (SplitArchive.tooLarge(size)) return reject(R.string.recording_share_too_large)
            val time = recordingNameTime(name) ?: legacy?.lastModified() ?: now
            val destination = target(context, time) ?: return reject(R.string.recording_share_no_target)
            Item(uri, name, size, time, destination, legacy)
        }
        return Selection(items)
    }

    private fun metadata(context: Context, uri: Uri, legacy: File?): Pair<String, Long>? {
        if (legacy != null) return if (legacy.parentFile == dir(context) && legacy.isFile &&
            legacy.length() > 0 && acceptsRecording(legacy.name)) legacy.name to legacy.length() else null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank() ||
            uri.authority.orEmpty().substringAfterLast('@').startsWith(context.packageName)) return null
        val resolver = context.contentResolver
        return try {
            val mime = resolver.getType(uri)
            if (mime != null && !mime.startsWith("audio/") && mime != "application/octet-stream") return null
            val mediaRow = Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY
            val fields = if (mediaRow) arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
                MediaStore.MediaColumns.IS_PENDING) else arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, fields, null, null, null)?.use { row ->
                if (!row.moveToFirst()) return null
                if (mediaRow && row.getInt(row.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)) != 0) return null
                val name = row.getString(row.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))?.trim() ?: return null
                val column = row.getColumnIndex(OpenableColumns.SIZE)
                val size = if (column < 0 || row.isNull(column)) -1L else row.getLong(column)
                if (name.isEmpty() || name.toByteArray().size > 255 || '/' in name || '\\' in name ||
                    unsafeText.containsMatchIn(name) || !acceptsRecording(name) || size < -1 || size == 0L) return null
                name to size
            }
        } catch (_: RuntimeException) { null }
    }

    /** 调用者已明确确认列表。复制前后都要核对，不能将旧确认转用到新接收方。 */
    fun accept(context: Context, selection: Selection): Result {
        selection.error?.let { return Result.Rejected(it) }
        val items = selection.items
        if (items.isEmpty() || items.size > MAX_ITEMS) return Result.Rejected(context.getString(R.string.recording_share_invalid))
        if (items.any { target(context, it.time) != it.target }) {
            return Result.Rejected(context.getString(R.string.recording_share_changed))
        }
        var added = 0
        var duplicates = 0
        var error = R.string.recording_share_read_error
        for (item in items) {
            try {
                if (copy(context, item)) added++ else duplicates++
                item.legacy?.delete()
            } catch (_: Changed) {
                error = R.string.recording_share_changed
            } catch (_: TooLarge) {
                error = R.string.recording_share_too_large
            } catch (_: IOException) {
                error = R.string.recording_share_read_error
            } catch (_: RuntimeException) {
                error = R.string.recording_share_read_error
            }
        }
        if (added > 0) SyncService.requestRecordingScan()
        if (added + duplicates == 0) return Result.Rejected(context.getString(error))
        return Result.Accepted(added, duplicates, items.size - added - duplicates)
    }

    private class Changed : IOException()
    private class TooLarge : IOException()

    private fun checkedSize(context: Context, item: Item): Long {
        val (name, size) = metadata(context, item.uri, item.legacy) ?: throw Changed()
        if (name != item.name || (item.size >= 0 && item.size != size)) throw Changed()
        if (SplitArchive.tooLarge(size)) throw TooLarge()
        return size
    }

    private fun open(context: Context, item: Item): InputStream =
        item.legacy?.inputStream() ?: context.contentResolver.openInputStream(item.uri) ?: throw IOException()

    private fun copy(context: Context, item: Item): Boolean {
        val before = checkedSize(context, item)
        val root = dir(context)
        val stage = synchronized(this) {
            root.mkdirs()
            Files.createTempDirectory(root.toPath(), STAGING).toFile().also { active.add(it) }
        }
        try {
            val file = File(stage, item.name)
            val hash = MessageDigest.getInstance("SHA-256")
            val size = open(context, item).use { input ->
                file.outputStream().use { output ->
                    val count = digest(input, hash) { bytes, n -> output.write(bytes, 0, n) }
                    output.fd.sync()
                    count
                }
            }
            val after = checkedSize(context, item)
            if (size <= 0 || (before >= 0 && before != size) || (after >= 0 && after != size)) throw Changed()
            val fingerprint = hash.hexDigest()
            // 流式提供者可能始终不报告长度。仅在这种情况下重读比对，不给正常录音增加第二次读取。
            if (after < 0) {
                val again = MessageDigest.getInstance("SHA-256")
                val reread = open(context, item).use { source -> digest(source, again) { _, _ -> } }
                if (reread != size || again.hexDigest() != fingerprint) throw Changed()
            }
            if (!file.setLastModified(item.time)) throw IOException()
            if (target(context, item.time) != item.target) throw Changed()
            val key = telegramChannelKey(item.target)
            val destination = File(root, "$key-$fingerprint")
            synchronized(this) {
                if (destination.isDirectory && destination.listFiles()?.singleOrNull()?.let {
                        it.isFile && it.length() == size
                    } == true) return false
                if (!stage.renameTo(destination)) throw IOException()
                return true
            }
        } finally {
            synchronized(this) {
                active.remove(stage)
                stage.deleteRecursively()
            }
        }
    }

    private inline fun digest(input: InputStream, hash: MessageDigest, consume: (ByteArray, Int) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total
            if (n == 0) throw IOException()
            total += n
            if (SplitArchive.tooLarge(total)) throw TooLarge()
            hash.update(buffer, 0, n)
            consume(buffer, n)
        }
    }
}

internal fun MessageDigest.hexDigest(): String = digest().joinToString("") {
    (it.toInt() and 0xff).toString(16).padStart(2, '0')
}
