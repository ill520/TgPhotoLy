package com.local.tgphotosync

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream

/**
 * 实时录音发送。与相册队列完全分开，独立线程定时检查已授权的录音文件夹：
 * 来源：授权的录音文件夹、录音机私有目录（经 Shizuku，可选）、从其他 App 分享过来的录音。
 * 实时仅接收本次开启后的新增录音。历史只能由设置页发起单独的有限任务。
 * 同一录音对同一接收方只发一次；回执丢失时最多自动补发一次并标「（补）」。
 */
internal class RecordingRelay(
    private val context: Context,
    /** 共用同步服务的断网等待与恢复，断网时不空转。 */
    private val connectionRetry: () -> TelegramConnectionRetry,
    private val batch: RecordingHistory.Batch? = null,
    /** 实时同步正在运行（非仅历史模式）时为 true。 */
    private val realtimeActive: () -> Boolean
) {
    companion object {
        internal const val STABLE_MS = 10_000L
        private const val WIFI_WAIT = "已设为只走 Wi-Fi，录音等连上 Wi-Fi 后发送"
        private const val BUSY_DELAY_MS = 4_000L
        private const val IDLE_DELAY_MS = 20_000L
        private const val ERROR_DELAY_MS = 60_000L
        private const val MAX_ATTEMPTS = 2

        /** 给主页看的当前状态；null 表示一切正常。 */
        @Volatile internal var status: String? = null
            private set

        /** 最近一轮检查走到哪一步，只含计数和阶段，不含文件名，供离线检查诊断。 */
        @Volatile internal var trace: String = "未开始"
            private set

        /** 离线检查在启动服务前注入的断网处理，避免依赖服务启动后的替换。 */
        @Volatile internal var testConnectionRetry: TelegramConnectionRetry? = null

        /** 离线检查可缩短稳定等待。 */
        @Volatile internal var stableMs = STABLE_MS
    }

    private data class Observation(val size: Long, val modified: Long, val seenAt: Long)
    private data class Ready(val file: RecordingDocument, val targets: List<String>)
    private class Scan {
        val ordinary = mutableListOf<Ready>()
        val archives = linkedSetOf<Ready>()
        var waiting = false

        fun add(file: RecordingDocument, targets: List<String>) {
            if (targets.isEmpty()) return
            val job = Ready(file, targets)
            if (SplitArchive.needed(file.size)) archives.add(job) else ordinary.add(job)
        }
    }

    private val wake = ArrayBlockingQueue<Unit>(1)
    private val seen = HashMap<String, Observation>()
    private val existing = HashSet<String>()
    private val matched = HashSet<Pair<RecordingDocument, String>>()
    /** 已经判断过新旧的文件，避免每轮重复打开。大小或时间变化后重新判断。 */
    private val earlier = HashMap<RecordingDocument, Boolean>()
    private var accessRevision = -1L
    private var sessionStart: Long? = null
    @Volatile private var stopped = false
    @Volatile private var sender: TelegramSender? = null
    private var senderToken: String? = null
    private var queuedContent: RecordingFingerprint? = null
    private var thread: Thread? = null

    fun start() {
        check(batch == null)
        thread = Thread(::loop, "TgPhotoLy-recording").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        sender?.cancel()
        thread?.interrupt()
    }

    /** 一组分卷要传很久，熄屏后也不能停住。每卷续一次，异常退出时到期自动释放。 */
    private val wakeLock by lazy {
        context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgPhotoLy:recording")
            .apply { setReferenceCounted(false) }
    }

    private fun keepAwake() = wakeLock.acquire(SyncService.wakeWindowMs)

    fun wake() {
        wake.offer(Unit)
    }

    private fun checkRunning() {
        if (stopped || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun checkActive() {
        checkRunning()
        if (batch != null) {
            if (RecordingAccess.folder(context) != batch.folder) throw InterruptedException()
            return
        }
        if (sessionStart == null || sessionStart != SyncService.snapshot.recordingStartedAtMs) throw InterruptedException()
        if (!realtimeActive() || accessRevision != RecordingAccess.currentRevision() ||
            !RecordingAccess.anyEnabled(context)) throw InterruptedException()
    }

    /** 每次写出前核对。只走 Wi-Fi 时，发送途中换到流量会停下，不占补发次数。 */
    private fun checkBody() {
        checkActive()
        if (UploadNetwork.waitsForWifi(context)) throw UploadNetwork.leftWifi()
    }

    private fun checkSource(file: RecordingDocument) {
        checkActive()
        if (batch != null) {
            if (file.uri.scheme == LockedRecordings.SCHEME || SharedRecordings.contentId(file) != null ||
                !RecordingHistory.ready(context)) throw SecurityException()
            return
        }
        val allowed = when {
            file.uri.scheme == LockedRecordings.SCHEME ->
                LockedRecordings.enabled(context) && LockedRecordings.state(context) == LockedRecordingState.READY
            SharedRecordings.contentId(file) != null -> true // 已确认的应用内副本，另按接收方核对。
            else -> RecordingAccess.state(context) == RecordingAccessState.READY
        }
        if (!allowed) {
            wake()
            throw InterruptedException()
        }
    }

    // 限流或断网等待期间可能失去授权或更换目标。每次重试、每卷写首块前都重新核对。
    private fun checkRequest(file: RecordingDocument, target: String) {
        checkSource(file)
        if (batch != null) {
            if (target != batch.target || senderToken != batch.token) throw InterruptedException()
            checkDocument(file)
            return
        }
        val year = Instant.ofEpochMilli(file.recordedAt).atZone(ZoneId.systemDefault()).year
        if (senderToken != ForwardingRoutes.botToken(context) ||
            target !in RealtimeSyncSettings.recordingTargets(context, year)) throw InterruptedException()
    }

    private fun loop() {
        val db = SyncDbHelper(context)
        try {
            while (!stopped) {
                val delay = try {
                    pass(db)
                } catch (_: InterruptedException) {
                    if (stopped) break
                    trace = "检查被中断"
                    IDLE_DELAY_MS
                } catch (_: SQLiteException) {
                    status = "录音发送记录暂时无法写入，稍后自动重试"
                    ERROR_DELAY_MS
                } catch (_: IOException) {
                    status = "录音文件夹暂时无法读取，稍后自动重试"
                    ERROR_DELAY_MS
                } catch (_: SecurityException) {
                    status = "录音文件夹授权已失效，请在主页重新授权"
                    ERROR_DELAY_MS
                }
                try {
                    wake.poll(delay, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    if (stopped) break
                }
            }
        } finally {
            db.close()
        }
    }

    /** 检查一轮，返回下一轮前的等待时间。 */
    private fun pass(db: SyncDbHelper): Long {
        trace = "开始检查"
        val revision = RecordingAccess.currentRevision()
        val start = SyncService.snapshot.recordingStartedAtMs
        if (revision != accessRevision || start != sessionStart) {
            sessionStart = start
            accessRevision = revision
            seen.clear()
            existing.clear()
            matched.clear()
            earlier.clear()
        }
        if (start == null || !realtimeActive() || !RecordingAccess.anyEnabled(context)) {
            trace = "未运行或未勾选"
            status = null
            seen.clear()
            matched.clear()
            return IDLE_DELAY_MS
        }
        val token = try {
            ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
        } catch (_: IllegalArgumentException) {
            status = "机器人令牌不可用，录音暂停发送"
            return IDLE_DELAY_MS
        }
        val transport = sender?.takeIf { senderToken == token }
            ?: TelegramSender(context, token, ::checkActive, report = {}, connectionRetry = testConnectionRetry ?: connectionRetry(),
                beforeBodyWrite = ::checkBody, checkReceiptActive = ::checkRunning)
                .also { sender = it; senderToken = token }
        status = null
        val initial = scan(start)
        var latest = initial
        var waiting = initial.waiting
        val attempted = hashSetOf<Pair<RecordingDocument, String>>()
        fun send(job: Ready, yieldToOrdinary: ((Boolean) -> Unit)? = null) {
            val (file, targets) = job
            val shared = SharedRecordings.contentId(file) != null
            for (target in targets) {
                checkActive()
                // 未发出的录音留到连上 Wi-Fi 后的下一轮，不占补发次数。
                if (UploadNetwork.waitsForWifi(context)) {
                    if (pending(db, file, telegramChannelKey(target))) status = WIFI_WAIT
                    return
                }
                if (!attempted.add(file to target)) continue
                trace = if (shared) "正在发送分享的录音" else "正在发送（${file.kind.label}）"
                deliver(db, transport, file, target, yieldToOrdinary)
            }
            if (shared && targets.none { pending(db, file, telegramChannelKey(it)) }) SharedRecordings.remove(context, file)
        }
        // 每次只处理一个有限快照。让行时沿用当前流和卷号，不从头读，也不在本轮反复补发失败项。
        var nextScan = SystemClock.elapsedRealtime() + BUSY_DELAY_MS
        for (job in initial.ordinary) send(job)
        for (job in initial.archives) {
            if (job !in latest.archives) continue
            send(job) { betweenGroups ->
                if (betweenGroups || SystemClock.elapsedRealtime() >= nextScan || wake.peek() != null) {
                    checkActive()
                    wake.poll()
                    latest = scan(start)
                    if (job !in latest.archives) throw InterruptedException()
                    if (latest.waiting || latest.archives.any { it !in initial.archives }) waiting = true
                    for (ordinary in latest.ordinary) send(ordinary)
                    nextScan = SystemClock.elapsedRealtime() + BUSY_DELAY_MS
                }
            }
        }
        trace = if (waiting) "等待录音写完" else "本轮完成"
        return if (waiting) BUSY_DELAY_MS else IDLE_DELAY_MS
    }

    private fun scan(start: Long): Scan {
        val result = Scan()
        val targets = RealtimeSyncSettings.recordingTargets(context)
        // 每条录音按录音年份确定接收方（与照片规则一致），同一年份只查一次。
        val byYear = HashMap<Int, List<String>>()
        fun targetsOf(file: RecordingDocument): List<String> {
            val year = Instant.ofEpochMilli(file.recordedAt).atZone(ZoneId.systemDefault()).year
            return byYear.getOrPut(year) { RealtimeSyncSettings.recordingTargets(context, year) }
        }
        val shared = SharedRecordings.files(context)
        // 三个来源：授权的录音文件夹、录音机私有目录（Shizuku）、手动分享过来的录音。某个来源不可用时其他照常发送。
        var problem: String? = null
        val all = ArrayList<RecordingDocument>()
        if (RecordingAccess.state(context) == RecordingAccessState.READY) {
            all += RecordingAccess.files(context)
        } else {
            problem = "录音文件夹授权已失效，请在主页点「录音」重新授权"
        }
        if (LockedRecordings.enabled(context)) {
            try {
                all += LockedRecordings.files(context)
            } catch (unavailable: LockedRecordingsUnavailable) {
                problem = problem ?: unavailable.message
            }
        }
        val since = maxOf(start, RecordingAccess.since(context))
        val now = System.currentTimeMillis()
        // 老文件被系统重新登记时可能只改时间戳。已经见过的旧 ID 不再升级为实时新增。
        for (file in all) {
            if (file.modified in 1L until since) existing.add(file.documentId)
        }
        all.retainAll { it.size > 0 && it.modified in since..now && it.documentId !in existing }
        checkActive()
        // 每条录音按自己的录音年份选择接收方，跨年时可能与当前年份不同。
        if (targets.isEmpty() && (shared.asSequence() + all.asSequence()).none { targetsOf(it).isNotEmpty() }) {
            status = problem ?: "勾选了录音的接收窗口还没有确认接收方"
            return result
        }
        if (matched.isNotEmpty()) {
            val current = all.toHashSet()
            matched.retainAll { it.first in current }
        }
        val clock = SystemClock.elapsedRealtime()
        val files = all
        seen.keys.retainAll(files.mapTo(HashSet()) { it.documentId })
        trace = "文件 ${files.size} 个，分享 ${shared.size} 个，接收方 ${targets.size} 个"
        // 分享副本已写完，同一队列内优先发送。每次重扫都核对用户批准的目标。
        for (file in shared) {
            val fileTargets = targetsOf(file).filter { SharedRecordings.approved(file, telegramChannelKey(it)) }
            if (fileTargets.isEmpty()) {
                // 不把旧分享改投到新频道，也不把空列表当成已送达。
                problem = context.getString(R.string.recording_share_held)
                continue
            }
            result.add(file, fileTargets)
        }
        for (file in files.sortedBy { it.recordedAt }) {
            checkActive()
            val previous = seen[file.documentId]
            if (previous == null || previous.size != file.size || previous.modified != file.modified) {
                seen[file.documentId] = Observation(file.size, file.modified, clock)
                result.waiting = true
                continue
            }
            // 通话录音在通话期间持续写入：大小和修改时间都要稳定一段时间才发送。
            if (clock - previous.seenAt < stableMs || now - file.modified < stableMs) {
                result.waiting = true
                continue
            }
            // 旧录音被重新下载、复制或搬动后，修改时间会变成现在。它们只能从「历史录音」补传。
            if (earlier.getOrPut(file) { file.recordedBefore(since) { recordingFacts(context, file) } }) continue
            result.add(file, targetsOf(file))
        }
        earlier.keys.retainAll(files.toHashSet())
        if (status == null) status = problem
        return result
    }

    private fun checkDocument(file: RecordingDocument) {
        val folder = checkNotNull(batch).folder
        val unchanged = try {
            RecordingAccess.source.unchanged(context, folder, file)
        } catch (e: SecurityException) {
            throw e
        } catch (_: RuntimeException) {
            false
        }
        if (!unchanged) RecordingFingerprint.changed()
    }

    fun captureHistory(file: RecordingDocument): RecordingFingerprint {
        checkNotNull(batch)
        checkSource(file)
        checkDocument(file)
        return open(file).use { RecordingFingerprint.capture(it, file.size, ::checkActive) }
    }

    /** 历史任务复用发送、分卷和回执处理，不启动实时轮询，也不读取实时令牌。 */
    fun sendHistory(db: SyncDbHelper, file: RecordingDocument, fingerprint: RecordingFingerprint) {
        val route = checkNotNull(batch)
        checkSource(file)
        checkDocument(file)
        val transport = sender ?: TelegramSender(context, route.token, ::checkActive, report = {},
            connectionRetry = testConnectionRetry ?: connectionRetry(), beforeBodyWrite = ::checkBody,
            checkReceiptActive = ::checkRunning).also { sender = it; senderToken = route.token }
        queuedContent = fingerprint
        try {
            deliver(db, transport, file, route.target)
        } finally {
            queuedContent = null
        }
    }

    private fun reportFailure(reason: String) {
        if (batch == null) status = reason else batch.problem = reason
    }

    /** 这条录音对这个接收方还需要发送（没发过、换了内容，或失败次数未满）。 */
    private fun pending(db: SyncDbHelper, file: RecordingDocument, key: String): Boolean {
        if ((file to key) in matched) return false
        SharedRecordings.contentId(file)?.let {
            if (db.recorderAlreadySent(file, key, it)) return false
        }
        val previous = db.recordingDelivery(file.documentId, key) ?: return batch != null || !db.sameRecordingSent(file, key)
        if (previous.size != file.size) return true
        // 旧版把几卷 48 MiB 合成一组，超过官方上限被拒后记为跳过。手动补传时重新按新的分法发送。
        if (batch != null && previous.state == "skipped" && SplitArchive.needed(file.size)) return true
        return previous.state !in setOf("sent", "skipped") && previous.attempts < MAX_ATTEMPTS
    }

    private fun deliver(db: SyncDbHelper, transport: TelegramSender, file: RecordingDocument, target: String,
                        yieldToOrdinary: ((Boolean) -> Unit)? = null) {
        val key = telegramChannelKey(target)
        // 分享编号含内容指纹。录音机仍沿用旧编号以保留已有断点和发送记录。
        if (!pending(db, file, key)) return
        checkSource(file)
        val recorder = file.uri.scheme == LockedRecordings.SCHEME
        if (recorder && db.hasSharedCandidate(file, key)) {
            val sharedId = try {
                open(file).use { input -> SharedRecordings.matchingId(input) { checkActive(); yieldToOrdinary?.invoke(false) } }
            } catch (error: MediaFailure) {
                reportFailure(error.reason)
                return
            } catch (_: IOException) {
                reportFailure(context.getString(R.string.recording_share_read_error))
                return
            }
            if (db.recordingDelivery(sharedId, key)?.state == "sent") {
                matched.add(file to key)
                return
            }
        }
        checkActive()
        val attempt = db.beginRecordingDelivery(file, key)
        val time = Instant.ofEpochMilli(file.recordedAt).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val source = if (batch != null) "${file.kind.label}（历史补传）" else file.kind.label
        val caption = formatMediaCaption(time, source = source, resend = attempt > 1)
        var notDelivered = batch != null || SplitArchive.needed(file.size)
        var completedArchive: String? = null
        val digest = if (recorder) MessageDigest.getInstance("SHA-256") else null
        fun remember(crc: Long) = db.noteCloudParts(cloudTarget(transport, file, key, CloudForm.DOCUMENT, crc, 1), 1, transport.stored)
        try {
            keepAwake()
            if (SplitArchive.needed(file.size)) {
                completedArchive = sendVolumes(db, transport, file, target, key, time, source, attempt > 1, digest,
                    yieldToOrdinary) { notDelivered = it }
            } else if (batch != null) {
                // 核对完毕才建立上传请求，重试只读同一份应用私有暂存文件。
                OriginalMediaStage.withStaged(context.cacheDir, ::checkActive, { consume ->
                    open(file).use(consume)
                }) { staged, length ->
                    checkRequest(file, target)
                    transport.sendDocument(target, file.name, caption, length,
                        definitelyNotDelivered = { notDelivered = true }, onRequestStart = { notDelivered = false },
                        galleryOriginal = true, beforeGalleryAttempt = { checkRequest(file, target) }) {
                        staged.inputStream()
                    }
                    remember(crc32Of(staged))
                }
            } else {
                val crc = CRC32()
                transport.sendDocument(target, file.name, caption, file.size,
                    definitelyNotDelivered = { notDelivered = true }, onRequestStart = { notDelivered = false },
                    galleryOriginal = true, beforeGalleryAttempt = { checkRequest(file, target) }) {
                    // 网络重试会重新打开输入流，丢弃未完成那次的部分摘要。
                    digest?.reset()
                    crc.reset()
                    CheckedInputStream(if (digest == null) open(file) else DigestInputStream(open(file), digest), crc)
                }
                remember(crc.value)
            }
            finish(db, file, key, "sent", digest?.let { "sha256:${it.hexDigest()}" })
            completedArchive?.let { SplitArchiveProgress(context).clear(it) }
        } catch (failure: MediaFailure) {
            if (failure.status == "skip" || failure.code == "MEDIA-SIZE") {
                finish(db, file, key, "skipped", failure.diagnostic, refundAttempt = true)
            } else {
                finish(db, file, key, "unconfirmed", failure.diagnostic, refundAttempt = notDelivered)
                // 历史任务只重试明确因离开 Wi-Fi 中断、请求体尚未写完的这一次。
                if (batch != null && notDelivered && failure.code == TelegramNetworkIssue.WIFI.code) throw failure
                if (failure.scope != FailureScope.ITEM) reportFailure("录音接收方暂时不可用：${failure.reason}")
            }
        } catch (unknown: DeliveryUnconfirmed) {
            finish(db, file, key, "unconfirmed", unknown.diagnostic)
        } catch (interrupted: InterruptedException) {
            // 已写完但回执不明由 TelegramSender 转为 DeliveryUnconfirmed；卷间暂停不消耗补发次数。
            finish(db, file, key, "unconfirmed", "发送被中断", refundAttempt = true)
            throw interrupted
        } catch (revoked: SecurityException) {
            finish(db, file, key, "unconfirmed", "录音读取权限已失效", refundAttempt = true)
            throw revoked
        } catch (error: IOException) {
            finish(db, file, key, "unconfirmed", "[NET-IO] ${error.javaClass.simpleName}",
                refundAttempt = notDelivered)
            reportFailure(if (batch == null) "网络不可用，录音稍后自动发送" else "网络不可用，恢复后请重新核验并继续")
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun open(file: RecordingDocument): InputStream = try {
        checkSource(file)
        val input = if (file.uri.scheme == LockedRecordings.SCHEME) LockedRecordings.open(context, file.uri)
            else context.contentResolver.openInputStream(file.uri) ?: throw IOException()
        queuedContent?.checked(input, ::checkActive) ?: input
    } catch (_: IOException) {
        throw MediaFailure("无法读取录音", code = "MEDIA-READ")
    }

    /** 保存结果，并把最终结果写进同步日志。中途中断或仍会自动补发的不写，避免刷屏。 */
    private fun finish(db: SyncDbHelper, file: RecordingDocument, key: String, state: String, detail: String? = null,
                       refundAttempt: Boolean = false) {
        db.finishRecordingDelivery(file.documentId, key, state, detail, refundAttempt)
        val status = when {
            state == "sent" -> "ok"
            state == "skipped" -> "skip"
            (db.recordingDelivery(file.documentId, key)?.attempts ?: 0) >= MAX_ATTEMPTS -> "fail"
            else -> return
        }
        db.logRecording(file, key, if (batch == null) LogMediaScope.REALTIME else LogMediaScope.HISTORY, status,
            detail.takeIf { status != "ok" }.orEmpty())
    }

    private fun cloudTarget(transport: TelegramSender, file: RecordingDocument, key: String, form: CloudForm, crc: Long, parts: Int) =
        CloudTarget(RECORDING_LOG_PREFIX + file.documentId, key, transport.botId, file.name, file.size, crc, form, parts, file.recordedAt)

    /**
     * 先算 CRC，再按文件组暂存。每组回执确认后保存末卷号和首条消息编号。
     * 最后一组断点要等数据库标记成功后再清理，避免崩溃后重新发送整份录音。
     */
    private fun sendVolumes(
        db: SyncDbHelper, transport: TelegramSender, file: RecordingDocument, target: String, key: String,
        time: LocalDateTime, source: String, resend: Boolean, digest: MessageDigest?,
        yieldToOrdinary: ((Boolean) -> Unit)?, notDelivered: (Boolean) -> Unit
    ): String {
        fun checkPreparing() {
            checkActive()
            yieldToOrdinary?.invoke(false)
        }
        val crc = CRC32()
        var length = 0L
        val buffer = ByteArray(64 * 1024)
        open(file).use { input ->
            while (true) {
                checkPreparing()
                val count = try { input.read(buffer) } catch (_: IOException) { throw MediaFailure("无法读取录音", code = "MEDIA-READ") }
                if (count < 0) break
                crc.update(buffer, 0, count)
                digest?.update(buffer, 0, count)
                length += count
            }
        }
        if (length != file.size) throw MediaFailure("录音仍在写入，稍后自动重试", code = "MEDIA-CHANGED")
        val progress = SplitArchiveProgress(context)
        val (progressKey, volumeSize) = SplitArchive.resume(progress, "recording:${file.documentId}", length, crc.value, key)
        val layout = SplitArchiveLayout(file.name, length, crc.value, time, volumeSize)
        val cloud = cloudTarget(transport, file, key, CloudForm.VOLUMES, crc.value, layout.count)
        val confirmed = progress.sent(progressKey).takeIf { it in 0..layout.count } ?: 0
        var replyTo = if (confirmed > 0) progress.replyTo(progressKey) else null
        if (batch != null) checkDocument(file)
        open(file).use { input ->
            val writer = SplitArchiveWriter(layout, input, ::checkPreparing)
            for (index in 1..confirmed) writer.write(index, Discard)
            var first = confirmed + 1
            while (first <= layout.count) {
                val range = volumeGroup(first, layout.count, layout.perMessage)
                val parts = mutableListOf<ArchiveVolume>()
                notDelivered(true)
                try {
                    try {
                        for (index in range) {
                            keepAwake()
                            checkSource(file)
                            val staged = File.createTempFile("split-", ".part", context.cacheDir)
                            parts += ArchiveVolume(layout.volumeName(index), layout.volumeLength(index), staged)
                            staged.outputStream().buffered().use { writer.write(index, it) }
                        }
                    } catch (_: IOException) {
                        throw MediaFailure("无法暂存录音文件组，请检查手机剩余空间。", code = "MEDIA-STAGE")
                    }
                    // 分组发出前让行，此时上一组的回执、取回凭证和引用已经全部落盘。
                    yieldToOrdinary?.invoke(first > confirmed + 1)
                    // 让行时发完的普通录音会放开防休眠，回来后重新持有。
                    keepAwake()
                    checkRequest(file, target)
                    val label = volumeGroupLabel(range, layout.count, layout.perMessage)
                    if (batch == null) trace = "正在发送录音 $label"
                    if (parts.size == 1) {
                        // 旧版 48 MiB 的卷一条只装得下一卷，或断点只剩一卷。Telegram 不接受单文件组。
                        val part = parts.single()
                        val caption = formatMediaCaption(time, source = source, resend = resend,
                            volume = SplitVolume(first, layout.count))
                        transport.sendDocument(target, part.name, caption, part.size,
                            definitelyNotDelivered = { notDelivered(true) }, onRequestStart = { notDelivered(false) },
                            galleryOriginal = true, beforeGalleryAttempt = { checkRequest(file, target) }, open = part::open)
                    } else {
                        val caption = volumeGroupCaption(formatMediaCaption(time, source = source, resend = resend), range, layout.count, layout.perMessage)
                        val anchor = transport.sendVolumeGroup(target, parts, caption, replyTo,
                            beforePart = { keepAwake(); checkRequest(file, target) },
                            definitelyNotDelivered = { notDelivered(true) }, onRequestStart = { notDelivered(false) })
                        // 后面的组都引用第一组的首条消息。
                        replyTo = replyTo ?: anchor
                    }
                    db.noteCloudParts(cloud, first, transport.stored)
                    progress.mark(progressKey, range.last, replyTo)
                    first = range.last + 1
                } finally {
                    parts.forEach { it.file.delete() }
                }
            }
        }
        return progressKey
    }

    /** 已确认送达的分卷只重新读一遍做校验，写入这里直接丢弃。 */
    private object Discard : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }
}
