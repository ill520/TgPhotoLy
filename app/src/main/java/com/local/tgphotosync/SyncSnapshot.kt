package com.local.tgphotosync

import android.content.Context
import android.os.SystemClock

internal data class SyncSnapshot(
    val status: String = "未运行", val detail: String = "等待启动",
    val uploaded: Int = 0, val skipped: Int = 0, val failed: Int = 0, val total: Int = 0,
    val running: Boolean = false, val scanned: Boolean = false,
    val imageCount: Int = 0, val videoCount: Int = 0,
    val volumeSummary: String = "", val scanComplete: Boolean = false, val filtered: Int = 0,
    val mode: SyncMode? = null,
    val realtimeStartedAtElapsedMs: Long? = null,
    // 与文件的修改时间比较须用墙钟。仅在第一方向真正开启时更新。
    val recordingStartedAtMs: Long? = null,
    val realtimeUploadedImages: Int = 0,
    val realtimeUploadedVideos: Int = 0,
    val realtimeScanSummary: String = "",
    val backfillCount: Int = 0,
    val historyWaitingLiveCount: Int = 0,
    val pendingReviewTargets: Int = 0,
    val waitingForReceiptReview: Boolean = false,
    val rejectedTargets: Int = 0,
    val recheckTargets: Int = 0,
    val checkingTargets: Boolean = false,
    val connectionWait: String? = null,
    val queueHead: MediaQueueTrace? = null,
    val targetHeads: Map<String, MediaQueueTrace> = emptyMap()
) {
    val displayStatus: String get() = if (connectionWait != null) "等待网络" else status
    val displayDetail: String get() = connectionWait ?: detail
    val queueHeadReason: String? get() = queueHead?.description(connectionWait, SystemClock.elapsedRealtime())
    fun targetQueueDetails(context: Context): String? {
        if (targetHeads.size < 2) return null
        val now = SystemClock.elapsedRealtime()
        return targetHeads.entries.joinToString("\n") { (target, head) ->
            "${context.savedForwardingTargetLabel(target)} · ${head.description(connectionWait, now)}"
        }
    }
}
