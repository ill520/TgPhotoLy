package com.local.tgphotosync

import android.app.Instrumentation
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val HISTORY_YEAR = 2004
private const val CHAT_A = "-1000000000411"
private const val CHAT_B = "-1000000000412"
private const val CHAT_C = "-1000000000413"

internal fun checkDualGalleryHistory(test: Instrumentation, output: Bundle, resumeHistory: Boolean) {
    GalleryRoutingFixture(test).use { gallery ->
        if (resumeHistory) checkHistoryFirst(gallery, output)
        else checkRealtimeFirst(gallery, output)
    }
}

internal fun checkHistoryWaitNotice(test: Instrumentation, output: Bundle) {
    GalleryRoutingFixture(test).use { gallery ->
        checkHistoryWaitNoticeFlow(gallery, output)
    }
}

private fun checkHistoryWaitNoticeFlow(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val first = publish("wait-history-sent", PhotoOrigin.CAMERA, historical = true)
    val unknown = publish("wait-history-unknown", PhotoOrigin.CAMERA, historical = true)
    val untouched = publish("wait-history-kept", PhotoOrigin.CAMERA, historical = true)
    val firstRequests = listOf(history(first), history(unknown))
    val delayedReply = hold(firstRequests.last(), timeout = true)
    start(realtime = false)
    await("历史同步正在等待第二份回执") { requests == firstRequests }
    start(realtime = true)
    await("历史运行中启动实时监听") { SyncService.snapshot.mode == SyncMode.COMBINED }
    await("首次实时盘点完成，尚无照片等待历史") { SyncService.snapshot.historyWaitingLiveCount == 0 }
    val live = publish("wait-live", PhotoOrigin.CAMERA)
    checkScopes(listOf(first, unknown, untouched), listOf(live))
    awaitOnlyB(live)
    checkRequests(firstRequests, listOf(realtime(live, CHAT_B)))

    val manager = context.getSystemService(NotificationManager::class.java)
    fun syncNotice(): Notification? = manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification
    val endLabel = context.getString(R.string.sync_notice_end_history_action)
    await("通知醒目提示实时照片在等历史") {
        val notice = syncNotice()
        notice != null &&
            notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ==
                context.getString(R.string.sync_notice_waiting_history_title) &&
            notice.actions.orEmpty().any { it.title.toString() == endLabel }
    }
    check(SyncService.realtimeWaitingForHistory)
    output.putString("history_wait_notice", "PASS: only the shared target is waiting, with a one-tap action")

    checkNotNull(syncNotice()).actions.first { it.title.toString() == endLabel }.actionIntent.send()
    await("通知按钮结束历史优先并转入实时") {
        SyncService.snapshot.mode == SyncMode.REALTIME_ONLY && SyncContinuity.unfinishedHistory(context) == null
    }
    delayedReply.countDown()
    await("历史回执超时后 A 继续实时发送，B 不重发") {
        receiptsConfirmed(listOf(live)) && SyncService.snapshot.historyWaitingLiveCount == 0
    }
    checkRequests(firstRequests + realtime(live, CHAT_A), listOf(realtime(live, CHAT_B)))
    val unresolved = pending(LogMediaScope.HISTORY).single()
    check(unresolved.fileName == unknown.name && unresolved.diagnostic.orEmpty().contains("NET-TIMEOUT"))
    check(SyncService.snapshot.running && !SyncService.realtimeWaitingForHistory)
    await("通知恢复为普通同步标题") {
        val notice = syncNotice()
        notice != null && notice.actions.orEmpty().none { it.title.toString() == endLabel } &&
            notice.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() !=
                context.getString(R.string.sync_notice_waiting_history_title)
    }
    output.putString("end_history_priority_from_notice",
        "PASS: live photo reached both targets, earlier history checkpoint retained until history resumes")

    // A 的历史发帖权限被撤回，不能放行同目标实时队列，也不能拦截 B。
    rejectHistory = true
    start(realtime = false)
    await("历史 A 被拒，实时仍在运行") {
        SyncService.realtimeWaitingForHistory && SyncService.snapshot.rejectedTargets == 1
    }
    val photo = publish("history-forbidden", PhotoOrigin.CAMERA)
    awaitOnlyB(photo)
    check(requests.none { it.name == photo.name && it.chat == CHAT_A })
    check(requests.count { it == realtime(photo, CHAT_B) } == 1)
    output.putString("history_rejection_isolated", "PASS")
    // 只在隔离测试中触发实际扫描器的错误回调，不添加生产故障注入开关。
    val service = SyncService::class.java.getDeclaredField("activeService").apply { isAccessible = true }.get(null)
    val feed = SyncService::class.java.getDeclaredField("liveFeed").apply { isAccessible = true }.get(service)
    @Suppress("UNCHECKED_CAST")
    val fatal = RealtimeGalleryFeed::class.java.getDeclaredField("fatal").apply { isAccessible = true }
        .get(feed) as (Exception) -> Unit
    fatal(IllegalStateException("offline-index"))
    await("实时索引失败后历史仍运行") {
        SyncService.snapshot.running && SyncService.snapshot.mode == SyncMode.HISTORY_ONLY
    }
    fatal(IllegalStateException("stale-index"))
    check(SyncService.snapshot.running && SyncService.snapshot.mode == SyncMode.HISTORY_ONLY)
    output.putString("live_index_failure_isolated", "PASS: obsolete callback ignored, history remained active")
}

internal fun checkSecondRoutePause(test: Instrumentation, output: Bundle) {
    GalleryRoutingFixture(test).use { gallery -> checkSecondRoutePauseFlow(gallery, output) }
}

/**
 * 第二转发方向与主页暂停：主页暂停只停窗口 1，后台会话继续为窗口 2 转发；
 * 恢复后暂停期间保存的照片不补发给窗口 1；两边都关才结束会话；只开窗口 2 不会带起窗口 1。
 */
private fun checkSecondRoutePauseFlow(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    check(RealtimeSyncSettings.pauseOffer(context, LiveRouteSlot.FIRST) == null)
    start(realtime = true)
    await("首次实时扫描") { SyncService.snapshot.scanComplete }
    check(SyncService.snapshot.mode == SyncMode.REALTIME_ONLY && requests.isEmpty())
    val both = publish("pause-both", PhotoOrigin.CAMERA)
    await("两个方向都收到") { receiptsConfirmed(listOf(both)) }
    check(recipients(both) == mapOf(CHAT_A to true, CHAT_B to true))

    // 主页暂停（与 MainActivity 的暂停步骤一致）：会话保留，主页计时消失，只有窗口 2 继续。
    check(RealtimeSyncSettings.setEnabled(context, false))
    SyncService.pauseRealtime(context)
    check(SyncService.snapshot.running && SyncService.snapshot.mode == SyncMode.REALTIME_ONLY)
    check(SyncService.snapshot.realtimeStartedAtElapsedMs == null)
    val during = publish("pause-during", PhotoOrigin.CAMERA)
    val onlyFirst = publish("pause-download", PhotoOrigin.DOWNLOAD)
    await("暂停期间只发窗口 2") { receiptsConfirmed(listOf(during)) }
    check(recipients(during) == mapOf(CHAT_B to true))
    Thread.sleep(1_500)

    // 主页恢复：窗口 1 重新开始，但暂停期间保存的照片不补发给它。
    check(RealtimeSyncSettings.setEnabled(context, true))
    check(RealtimeSyncSettings.catchUpWindow(context, LiveRouteSlot.FIRST) == null)
    check(SyncService.snapshot.realtimeStartedAtElapsedMs != null)
    val after = publish("pause-after", PhotoOrigin.CAMERA)
    await("恢复后两个方向都收到") { receiptsConfirmed(listOf(after)) }
    check(recipients(after) == mapOf(CHAT_A to true, CHAT_B to true))
    check(recipients(during) == mapOf(CHAT_B to true))
    check(requests.none { it.name == onlyFirst.name })
    output.putString("second_route_survives_home_pause", "PASS")

    val first = LiveRouteSlot.FIRST
    val second = LiveRouteSlot.SECOND
    val offer = checkNotNull(RealtimeSyncSettings.pauseOffer(context, first))
    check(RealtimeSyncSettings.setEnabled(context, false))
    SyncService.pauseRealtime(context)
    check(RealtimeSyncSettings.allowCatchUp(context, offer))
    check(RealtimeSyncSettings.catchUpWindow(context, first) == null)
    val shared = publish("opted-in-both", PhotoOrigin.CAMERA)
    val exclusive = publish("opted-in-first-only", PhotoOrigin.DOWNLOAD)
    await("补发未恢复时只发送给 B") { receiptsConfirmed(listOf(shared)) }
    check(recipients(shared) == mapOf(CHAT_B to true) && recipients(exclusive).isEmpty())
    // 相册入库时间精确到秒，恢复必须发生在两张照片入库后的下一秒或更晚。
    val lastAdded = maxOf(addedAt(shared), addedAt(exclusive))
    await("跨过入库秒") { System.currentTimeMillis() / 1000 > lastAdded }
    check(RealtimeSyncSettings.setEnabled(context, true))
    val window = checkNotNull(RealtimeSyncSettings.catchUpWindow(context, first))
    check(window == (offer.start until RealtimeSyncSettings.windowOnSince(context, first)))
    check(lastAdded in window && addedAt(during) !in window)
    check(RealtimeSyncSettings.catchUpWindow(context, second) == null)
    check(!RealtimeSyncSettings.allowCatchUp(context, offer))
    await("仅对这次暂停中符合来源的文件补发 A") {
        recipients(shared) == mapOf(CHAT_A to true, CHAT_B to true) &&
            recipients(exclusive) == mapOf(CHAT_A to true)
    }
    check(requests.count { it == realtime(shared, CHAT_B) } == 1)
    check(requests.none { it.name == onlyFirst.name || it == realtime(during, CHAT_A) })
    output.putString("pause_catch_up_scoped", "PASS")

    val changed = checkNotNull(RealtimeSyncSettings.pauseOffer(context, second))
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(RealtimeSyncSettings.allowCatchUp(context, changed))
    check(RealtimeSyncSettings.catchUpWindow(context, first) == null)
    val stale = publish("stale-pause", PhotoOrigin.SCREENSHOT)
    setSecondTarget(CHAT_C)
    check(!RealtimeSyncSettings.allowCatchUp(context, changed))
    val staleAdded = addedAt(stale)
    await("跨过改目标前的入库秒") { System.currentTimeMillis() / 1000 > staleAdded }
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    check(RealtimeSyncSettings.catchUpWindow(context, second) == null)
    val current = publish("after-switch", PhotoOrigin.SCREENSHOT)
    await("新目标只收到恢复后的新照片") { recipients(current) == mapOf(CHAT_C to true) }
    check(requests.none { it.name == stale.name })
    setSecondTarget(CHAT_B)
    val sources = LiveForwardRoutes.photoSources(context, second)
    val sourceOffer = checkNotNull(RealtimeSyncSettings.pauseOffer(context, second))
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(RealtimeSyncSettings.allowCatchUp(context, sourceOffer))
    check(LiveForwardRoutes.setPhotoSources(context, second, setOf(PhotoOrigin.CAMERA)))
    check(LiveForwardRoutes.setPhotoSources(context, second, sources))
    await("跨过暂停秒") { System.currentTimeMillis() / 1000 > sourceOffer.start }
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    check(RealtimeSyncSettings.catchUpWindow(context, second) == null)
    output.putString("pause_catch_up_revoked", "PASS")

    // 两个方向都关：后台会话结束。
    val interrupted = checkNotNull(RealtimeSyncSettings.pauseOffer(context, second))
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(RealtimeSyncSettings.allowCatchUp(context, interrupted))
    check(RealtimeSyncSettings.setEnabled(context, false))
    SyncService.pauseRealtime(context)
    check(SyncService.awaitStoppedForRules(30_000))
    output.putString("second_route_session_ends_when_both_off", "PASS")

    val picked = publish("picked-second", PhotoOrigin.CAMERA)
    enqueueSecondReview(picked)

    // 只为窗口 2 启动：窗口 1 保持未开启，主页计时不出现，照片只发窗口 2。
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    start(realtime = true)
    await("仅窗口 2 的实时扫描") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
    check(RealtimeSyncSettings.catchUpWindow(context, second) == null)
    check(RealtimeSyncSettings.windowOnSince(context, second) >= interrupted.start)
    check(SyncService.snapshot.realtimeStartedAtElapsedMs == null)
    await("用户补选必须由窗口 2 的机器人发往 B") {
        requests.any { it == realtime(picked, CHAT_B) } &&
            SyncDbHelper(context).use { it.galleryRequests().isEmpty() }
    }
    check(requests.filter { it.name == picked.name } == listOf(realtime(picked, CHAT_B)))
    output.putString("review_second_delivery", "PASS: second bot, exact file and original target only")
    val alone = publish("second-alone", PhotoOrigin.CAMERA)
    await("仅窗口 2 收到") { receiptsConfirmed(listOf(alone)) }
    check(recipients(alone) == mapOf(CHAT_B to true))
    check(requests.none { it.name == alone.name && it.chat == CHAT_A })
    output.putString("second_route_starts_alone", "PASS")

    // 窗口 2 的令牌被 Telegram 拒绝：只停用窗口 2，会话和窗口 1 照常，主令牌不被记为拒绝。
    check(RealtimeSyncSettings.setEnabled(context, true))
    rejectSecond = true
    val rejected = publish("second-rejected", PhotoOrigin.CAMERA)
    await("窗口 2 被拒后窗口 1 照常") { secondRejected() && recipients(rejected)[CHAT_A] == true }
    check(SyncService.snapshot.running && !RealtimeSyncSettings.secondActive(context))
    check(ForwardingRoutes.credentialRejection(context, ForwardingRoutes.botToken(context)) == null)
    val afterReject = publish("after-rejected", PhotoOrigin.CAMERA)
    await("拒绝后只发窗口 1") { receiptsConfirmed(listOf(afterReject)) }
    check(recipients(afterReject) == mapOf(CHAT_A to true))
    output.putString("second_token_rejection_isolated", "PASS")
}

private fun checkRealtimeFirst(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val oldest = publish("history-first", PhotoOrigin.CAMERA, historical = true)
    val next = publish("history-second", PhotoOrigin.CAMERA, historical = true)
    val historyRequests = listOf(history(oldest), history(next))
    val firstReply = hold(historyRequests.first())
    start(realtime = true)
    await("首次实时扫描") { SyncService.snapshot.scanComplete }
    check(SyncService.snapshot.mode == SyncMode.REALTIME_ONLY)
    check(SyncContinuity.unfinishedHistory(context) == null && requests.isEmpty())
    start(realtime = false)
    await("首份历史照片进入模拟接收端") { requests == historyRequests.take(1) }
    check(SyncService.snapshot.mode == SyncMode.COMBINED && SyncContinuity.unfinishedHistory(context) != null)

    val camera = publish("both-camera", PhotoOrigin.CAMERA)
    val screenshot = publish("b-screenshot", PhotoOrigin.SCREENSHOT)
    val download = publish("a-download", PhotoOrigin.DOWNLOAD)
    val live = listOf(camera, screenshot, download)
    checkScopes(listOf(oldest, next), live)
    val toB = listOf(realtime(camera, CHAT_B), realtime(screenshot, CHAT_B))
    await("A 等第一份历史回执时，B 已收到同一张相机照片和后续截图") {
        SyncService.snapshot.historyWaitingLiveCount == 2 &&
            recipients(camera) == mapOf(CHAT_A to false, CHAT_B to true) &&
            recipients(download) == mapOf(CHAT_A to false) && receiptsConfirmed(listOf(screenshot))
    }
    check(SyncService.realtimeWaitingForHistory)
    checkRequests(historyRequests.take(1), toB)
    check(SyncService.snapshot.uploaded == 0) { "B 的实时回执不能记入 A 的历史进度" }
    checkScheduleOnHome(2)
    check(pending(LogMediaScope.HISTORY).single().fileName == oldest.name)
    check(pending(LogMediaScope.REALTIME).isEmpty())
    firstReply.countDown()

    // 独立目标可以并行。共享 A 必须严格先收历史，再收排队的实时原文件。
    val toA = historyRequests + realtime(camera, CHAT_A) + realtime(download, CHAT_A)
    await("历史和实时使用各自令牌完成回执") {
        SyncContinuity.unfinishedHistory(context) == null && SyncService.snapshot.historyWaitingLiveCount == 0 &&
            !SyncService.realtimeWaitingForHistory && receiptsConfirmed(live)
    }
    checkRequests(toA, toB)
    check(recipients(camera) == mapOf(CHAT_A to true, CHAT_B to true))
    check(recipients(screenshot) == mapOf(CHAT_B to true))
    check(recipients(download) == mapOf(CHAT_A to true))
    checkLogs(LogMediaScope.HISTORY, listOf(oldest, next))
    checkLogs(LogMediaScope.REALTIME, live)
    output.putString("gallery_history_before_live", "PASS")
    output.putString("gallery_live_sources_and_overlap", "PASS")

    setSecondTarget(CHAT_A, "t.me/FixtureGalleryAlias")
    val sameTarget = publish("same-chat", PhotoOrigin.CAMERA)
    val duplicateCheck = realtime(sameTarget, CHAT_A)
    await("两个展示地址只有一个数字目标回执") { receiptsConfirmed(listOf(sameTarget)) }
    check(recipients(sameTarget) == mapOf(CHAT_A to true))
    checkRequests(toA + duplicateCheck, toB)
    output.putString("gallery_same_numeric_target_once", "PASS")

    setSecondTarget(CHAT_C)
    val afterSwitch = publish("new-destination", PhotoOrigin.SCREENSHOT)
    await("改目标后只发送新照片") { receiptsConfirmed(listOf(afterSwitch)) }
    checkRequests(toA + duplicateCheck, toB, listOf(realtime(afterSwitch, CHAT_C)))
    check(recipients(camera) == mapOf(CHAT_A to true, CHAT_B to true))
    check(recipients(sameTarget) == mapOf(CHAT_A to true))
    checkLogs(LogMediaScope.HISTORY, listOf(oldest, next))
    check(pending(LogMediaScope.HISTORY).isEmpty() && pending(LogMediaScope.REALTIME).isEmpty())
    output.putString("gallery_route_switch_no_backfill", "PASS")

    rejectPrimary = true
    val denied = publish("primary-rejected", PhotoOrigin.DOWNLOAD)
    await("窗口 1 被拒后不停止窗口 2") {
        ForwardingRoutes.credentialRejection(context, ForwardingRoutes.botToken(context)) != null
    }
    val stillAllowed = publish("independent-after-401", PhotoOrigin.SCREENSHOT)
    await("已核验的第二个机器人仍可发往 C") { receiptsConfirmed(listOf(stillAllowed)) }
    check(SyncService.realtimeSessionActive)
    check(requests.none { it.name == denied.name && it.chat != CHAT_A })
    check(recipients(stillAllowed) == mapOf(CHAT_C to true))
    stop()
    start(realtime = true)
    val afterRestart = publish("second-after-restart", PhotoOrigin.SCREENSHOT)
    await("重启后仍只用窗口 2 的已核验令牌发送") { receiptsConfirmed(listOf(afterRestart)) }
    check(recipients(afterRestart) == mapOf(CHAT_C to true))
    check(requests.count { it.name == stillAllowed.name } == 1)
    checkSecondRouteRunningUi()
    output.putString("primary_rejection_isolated", "PASS")
}

private fun checkHistoryFirst(gallery: GalleryRoutingFixture, output: Bundle) = with(gallery) {
    val first = publish("history-confirmed", PhotoOrigin.CAMERA, historical = true)
    val unknown = publish("history-pending", PhotoOrigin.CAMERA, historical = true)
    val inFlight = publish("history-in-flight", PhotoOrigin.CAMERA, historical = true)
    val last = publish("history-resume", PhotoOrigin.CAMERA, historical = true)
    val firstRequests = listOf(history(first), history(unknown))
    val firstReply = hold(history(first))
    val delayedReply = hold(firstRequests.last(), timeout = true)
    val inFlightReply = hold(history(inFlight))
    start(realtime = false)
    await("先启动的历史同步正在等待第一份回执") { requests == firstRequests.take(1) }
    check(SyncService.snapshot.mode == SyncMode.HISTORY_ONLY)
    val binding = checkNotNull(SyncContinuity.unfinishedHistory(context))
    start(realtime = true)
    await("历史运行中启动实时监听") { SyncService.snapshot.mode == SyncMode.COMBINED }
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(RealtimeSyncSettings.setEnabled(context, false))
    SyncService.pauseRealtime(context)
    await("暂停两路实时，保留历史会话和续传标记") {
        SyncService.snapshot.mode == SyncMode.HISTORY_ONLY && !SyncService.realtimeSessionActive &&
            SyncContinuity.restoreMode(context) == SyncMode.HISTORY_ONLY && SyncContinuity.unfinishedHistory(context) == binding
    }
    firstReply.countDown()
    await("实时暂停期间历史继续发送第二张") { requests == firstRequests }
    check(RealtimeSyncSettings.setEnabled(context, true))
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    start(realtime = true)
    await("历史运行中恢复实时监听") { SyncService.snapshot.mode == SyncMode.COMBINED }
    val live = publish("live-waiting", PhotoOrigin.CAMERA)
    checkScopes(listOf(first, unknown, inFlight, last), listOf(live))
    awaitOnlyB(live)
    val toB = listOf(realtime(live, CHAT_B))
    checkRequests(firstRequests, toB)
    delayedReply.countDown()
    val beforePause = firstRequests + history(unknown) + history(inFlight)
    await("第二份回执超时后自动补发，第三张历史仍先于 A 的实时照片") {
        requests.filter { it.chat == CHAT_A } == beforePause
    }
    checkRequests(beforePause, toB)
    SyncService.pauseHistory(context)
    inFlightReply.countDown()
    await("暂停历史后收完在途回执，继续向 A 发送实时照片") {
        SyncService.snapshot.mode == SyncMode.REALTIME_ONLY && SyncService.snapshot.running &&
            SyncContinuity.restoreMode(context) == SyncMode.REALTIME_ONLY && SyncContinuity.unfinishedHistory(context) == null &&
            SyncService.snapshot.historyWaitingLiveCount == 0 && !SyncService.realtimeWaitingForHistory &&
            receiptsConfirmed(listOf(live))
    }
    val toA = beforePause + realtime(live, CHAT_A)
    checkRequests(toA, toB)
    checkLogs(LogMediaScope.HISTORY, listOf(first, unknown, inFlight))
    stop()
    start(realtime = true)
    val another = publish("after-history-retry", PhotoOrigin.DOWNLOAD)
    await("重建后只发新照片") { receiptsConfirmed(listOf(another)) }
    val afterRestart = toA + realtime(another, CHAT_A)
    checkRequests(afterRestart, toB)
    check(SyncService.snapshot.mode == SyncMode.REALTIME_ONLY && SyncContinuity.unfinishedHistory(context) == null)
    output.putString("gallery_history_first_pause_and_resume", "PASS")

    start(realtime = false)
    await("明确恢复历史后只补最后一张") {
        history(last) in requests && SyncContinuity.unfinishedHistory(context) == null &&
            SyncService.snapshot.mode == SyncMode.REALTIME_ONLY
    }
    checkRequests(afterRestart + history(last), toB)
    checkLogs(LogMediaScope.HISTORY, listOf(first, unknown, inFlight, last))
    checkLogs(LogMediaScope.REALTIME, listOf(live, another))
    check(pending(LogMediaScope.HISTORY).isEmpty() && pending(LogMediaScope.REALTIME).isEmpty())
    output.putString("gallery_history_receipt_checkpoint", "PASS")
}

/** 用固定长度请求体首段的写入异常模拟确定未送达；错误发生在文件字节交出前。 */
internal fun checkGalleryItemRetry(test: Instrumentation, output: Bundle) {
    val attempts = CopyOnWriteArrayList<Pair<String, String>>()
    val cappedStarted = CountDownLatch(1)
    val nextIndexed = CountDownLatch(1)
    GalleryRoutingFixture(test) { header ->
        val target = header.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
        val name = header.substringAfter("filename=\"").substringBefore('"')
        val key = target to name
        attempts.add(key)
        if (target == CHAT_A && name.endsWith("-capped.jpg") && attempts.count { it == key } == 1) {
            cappedStarted.countDown()
            check(nextIndexed.await(30, TimeUnit.SECONDS))
        }
        if (target == CHAT_A && (
                (name.endsWith("-once.jpg") && attempts.count { it == key } == 1) || name.endsWith("-capped.jpg")
            )) throw IOException("合成文件在请求体首段写入时断开")
    }.use { fixture -> with(fixture) {
        start(realtime = true)
        await("建立实时边界") { SyncService.snapshot.scanComplete }
        val once = publish("once", PhotoOrigin.DOWNLOAD)
        await("发生一次确定未送达的错误") { attempts.isNotEmpty() }
        val capped = publish("capped", PhotoOrigin.CAMERA)
        val later = try {
            check(cappedStarted.await(30, TimeUnit.SECONDS))
            publish("later", PhotoOrigin.DOWNLOAD)
        } finally { nextIndexed.countDown() }
        await("两次写入中断后只跳过故障目标，另一个目标和后续照片都能收件", timeoutMs = 60_000L) {
            recipients(capped)[CHAT_B] == true && receiptsConfirmed(listOf(once, later))
        }
        check(attempts.filter { it.first == CHAT_A }.map { it.second } ==
            listOf(once.name, once.name, capped.name, capped.name, later.name))
        check(recipients(capped) == mapOf(CHAT_A to false, CHAT_B to true))
        check(skipDetails(capped, CHAT_A).single().let { "[SEND-LIMIT]" in it && "NET-BODY" in it })
        check(skipDetails(capped, CHAT_B).isEmpty())
        check(requests.filter { it.chat == CHAT_A }.map { it.name } == listOf(once.name, later.name))
        check(requests.filter { it.chat == CHAT_B }.map { it.name } == listOf(capped.name))
        check(pending(LogMediaScope.REALTIME).isEmpty())
        val changing = publish("saving", PhotoOrigin.DOWNLOAD, incomplete = true)
        await("未写完的合成照片留下读失败事件") { readAttempts(changing, "retry") > 0 }
        val ready = publish("ready", PhotoOrigin.DOWNLOAD)
        check(requests.none { it.name == ready.name })
        check(requests.none { it.name == changing.name } && readAttempts(changing, "fail") == 0)
        finishPhoto(changing)
        await("保存完成后原位发送，再发下一张") { receiptsConfirmed(listOf(changing, ready)) }
        check(requests.size == 5 && requests.takeLast(2) ==
            listOf(realtime(changing, CHAT_A), realtime(ready, CHAT_A))) { "补写时的实际发送顺序 $requests" }
        check(galleryDisplayName(null, true, 12) == "img_12" && galleryDisplayName(" ", false, 13) == "vid_13")
        // 新行与目标 B 的最后一张在同一个保存秒，行号靠后；只有目标 A 已经发过更新的照片。
        val middle = savedAt(capped)
        check(middle > 0L && middle < savedAt(ready))
        val late = publish("late", PhotoOrigin.CAMERA, savedAtSeconds = middle)
        checkScopes(emptyList(), listOf(late))
        await("同一迟到照片只跳过已发过更新照片的目标") {
            skipDetails(late, CHAT_A).any { "[MEDIA-LATE]" in it } && recipients(late)[CHAT_B] == true
        }
        val beforeRestart = requests.toList()
        check(attempts.filter { it.second == late.name } == listOf(CHAT_B to late.name))
        check(skipDetails(late, CHAT_B).isEmpty())
        stop()
        start(realtime = true)
        val resumed = publish("after-terminal", PhotoOrigin.CAMERA)
        await("重启后两个目标继续收件") { receiptsConfirmed(listOf(resumed)) }
        val afterRestart = requests.drop(beforeRestart.size)
        check(afterRestart.size == 2 && afterRestart.toSet() == setOf(realtime(resumed, CHAT_A), realtime(resumed, CHAT_B)))
        check(attempts.count { it == (CHAT_A to capped.name) } == 2 && attempts.none { it == (CHAT_A to late.name) })
        check(skipDetails(capped, CHAT_A).size == 1 && skipDetails(late, CHAT_A).size == 1)
        checkEarlierPhotoBeforeWrite(resumed, attempts)
        for (failure in listOf(IllegalArgumentException(), IllegalStateException(), java.io.FileNotFoundException())) {
            val saved = runCatching { readFromGalleryProvider({ true }) { throw failure } }.exceptionOrNull()
            check(saved is MediaFailure && saved.code == "MEDIA-READ")
        }
        check(runCatching { readFromGalleryProvider({ false }) { throw SecurityException() } }.exceptionOrNull() is SecurityException)
        val cancellation = java.util.concurrent.CancellationException()
        check(runCatching { readFromGalleryProvider({ true }) { throw cancellation } }.exceptionOrNull() === cancellation)
        output.putString("gallery_item_retry", "PASS: capped per target, repaired JPEG retained order, late handling survived restart and a new predecessor took its turn before the first byte")
    } }
}

internal class GalleryRoutingFixture(private val test: Instrumentation, beforeDocumentHeader: ((String) -> Unit)? = null) : AutoCloseable {
    val context: Context = test.targetContext
    data class Photo(val name: String, val origin: PhotoOrigin, val bytes: ByteArray)
    data class Request(val name: String, val chat: String, val bot: String)
    private data class ReplyGate(val release: CountDownLatch, val timeout: Boolean)

    private val id = UUID.randomUUID().toString()
    private val historyToken = "130000411:OnlyForOfflineHistory${id.replace("-", "")}"
    private val realtimeToken = "130000412:OnlyForOfflineRealtime${id.replace("-", "")}"
    // 窗口 2（第二转发方向）用独立机器人令牌，且需单独打开开关。
    private val secondToken = "130000414:OnlyForOfflineSecond${id.replace("-", "")}"
    private val photos = ConcurrentHashMap<String, Photo>()
    private val replyGates = ConcurrentHashMap<Request, ReplyGate>()
    private val nextConnect = AtomicReference<(() -> Unit)?>()
    private val failure = AtomicReference<Exception?>()
    private val rows = mutableListOf<SyntheticPhotoRow>()
    val requests = CopyOnWriteArrayList<Request>()
    /** 置为 true 后，窗口 2 独立机器人的请求一律收到 Telegram 的 401。 */
    @Volatile var rejectSecond = false
    @Volatile var rejectHistory = false
    @Volatile var rejectPrimary = false
    fun secondRejected(): Boolean = ForwardingRoutes.credentialRejection(context, secondToken) != null

    init {
        check(Build.HARDWARE == "ranchu" && context.packageName == "com.local.tgphotosync.preview")
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        check(TelegramRouteSettings(context).read().mode == TelegramRouteMode.DIRECT_ONLY)
        check(SyncContinuity.unfinishedHistory(context) == null)
        check(ForwardingRoutes.saveBotToken(context, historyToken, history = true))
        check(ForwardingRoutes.saveBotToken(context, realtimeToken, history = false))
        check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
        check(RealtimeSyncSettings.setSecondEnabled(context, true))
        val target = RealtimeTarget(CHAT_A.toLong(), RealtimeTargetKind.CHANNEL, "合成相册", null)
        val historyRoute = ForwardingOptions(ForwardingMode.BY_YEAR, mapOf(HISTORY_YEAR.toString() to target), null)
        check(ForwardingRoutes.save(context, historyRoute, historyToken))
        check(RealtimeSyncSettings.setEnabled(context, true))
        check(RealtimeSyncSettings.setTarget(context, CHAT_A, realtimeToken))
        setSecondTarget(CHAT_B)
        check(LiveForwardRoutes.setPhotoSources(context, LiveRouteSlot.FIRST,
            setOf(PhotoOrigin.CAMERA, PhotoOrigin.DOWNLOAD)))
        check(LiveForwardRoutes.setPhotoSources(context, LiveRouteSlot.SECOND,
            setOf(PhotoOrigin.CAMERA, PhotoOrigin.SCREENSHOT)))
        val rules = SyncRules(includeVideos = false, includeLocation = false, includeSource = false)
        check(SyncRulesStore.saveIfUnchanged(context, SyncRulesStore.load(context), rules))
        fun botOf(url: java.net.URL) = url.path.substringBeforeLast('/').removePrefix("/bot")
        fun replyStatus(url: java.net.URL) = when {
            rejectHistory && botOf(url) == historyToken -> 403
            rejectPrimary && botOf(url) == realtimeToken -> 401
            rejectSecond && botOf(url) == secondToken -> 401
            else -> 200
        }
        interceptOfflineTelegram(connectAttempt = { nextConnect.getAndSet(null)?.invoke() },
            beforeDocumentHeader = beforeDocumentHeader,
            status = ::replyStatus,
            receipt = { url, _ ->
                when (replyStatus(url)) {
                    403 -> """{"ok":false,"error_code":403,"description":"Forbidden: bot is not a member of the channel chat"}"""
                    401 -> """{"ok":false,"error_code":401,"description":"Unauthorized"}"""
                    else -> null
                }
            }) { url, _, body ->
            val wire = body.toString(Charsets.ISO_8859_1.name())
            val bot = url.path.substringBeforeLast('/').removePrefix("/bot")
            try {
                val destinations = when (bot) {
                    historyToken -> setOf(CHAT_A)
                    // 窗口 1 只发 CHAT_A；窗口 2 的专属频道必须走它自己的独立机器人。
                    realtimeToken -> setOf(CHAT_A)
                    secondToken -> setOf(CHAT_B, CHAT_C)
                    else -> error("收到没有配置的机器人请求")
                }
                when (url.path.substringAfterLast('/')) {
                    "sendMessage" -> check(wire.substringAfter("chat_id=").substringBefore('&') in destinations)
                    "sendDocument" -> {
                        val chat = wire.substringAfter("name=\"chat_id\"\r\n\r\n").substringBefore("\r\n")
                        check(chat in destinations)
                        val name = wire.substringAfter("filename=\"").substringBefore('"')
                        val photo = photos.getValue(name)
                        val boundary = wire.substringBefore("\r\n").removePrefix("--")
                        val actual = wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
                            .removeSuffix("\r\n--$boundary--\r\n")
                        check(actual.toByteArray(Charsets.ISO_8859_1).contentEquals(photo.bytes)) { "$name 原文件字节不一致" }
                        val request = Request(name, chat, if (bot == historyToken) "history" else "realtime")
                        requests.add(request)
                        // 等待期间保留闸门，断言失败退出时 close() 也能立即释放在途请求。
                        replyGates[request]?.let { gate ->
                            try {
                                // 要短于应用自己的回执时限，否则应用会按设计重新发送，反而看不出真正的原因。
                                check(gate.release.await(40, TimeUnit.SECONDS)) {
                                    "$request 的回执 40 秒没有放行 / ${SyncService.snapshot.displayStatus} / $requests"
                                }
                                if (gate.timeout) throw SocketTimeoutException("synthetic history response timeout")
                            } finally {
                                replyGates.remove(request, gate)
                            }
                        }
                    }
                    else -> error("意外的离线相册请求")
                }
            } catch (error: SocketTimeoutException) {
                throw error
            } catch (error: Exception) {
                failure.compareAndSet(null, error)
                throw error
            }
        }
    }

    fun history(photo: Photo) = Request(photo.name, CHAT_A, "history")

    fun realtime(photo: Photo, chat: String) = Request(photo.name, chat, "realtime")

    fun checkRequests(toA: List<Request>, toB: List<Request>, toC: List<Request> = emptyList()) {
        val actual = requests.toList().groupBy { it.chat }
        val expected = (toA + toB + toC).groupBy { it.chat }
        check(actual == expected) { "各接收方发送顺序不符，预期 $expected，实际 $actual" }
    }

    fun checkSecondRouteRunningUi() {
        val host = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val unlocked = AdvancedToolsGate.enabled
        try {
            if (!unlocked) {
                test.runOnMainSync { AdvancedToolsGate.open(host) {} }
                await("确认进入高级功能") {
                    test.runOnMainSync {
                        android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { root ->
                            root.findViewById<android.widget.Button>(android.R.id.button1)
                                ?.takeIf { it.isShown && it.text == host.getString(R.string.dev_gate_confirm) }
                        }?.performClick()
                    }
                    AdvancedToolsGate.enabled
                }
            }
            val page = test.startActivitySync(SecondRouteActivity.intent(context)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SecondRouteActivity
            try {
                test.runOnMainSync {
                    check(page.findViewById<android.widget.TextView>(R.id.secondRouteState).text ==
                        page.getString(R.string.second_route_state_running))
                    check(page.findViewById<android.view.View>(R.id.btnSecondRouteRestart).visibility == android.view.View.GONE)
                }
            } finally {
                test.runOnMainSync { page.finish() }
            }
        } finally {
            test.runOnMainSync {
                if (!unlocked) AdvancedToolsGate.lock()
                host.finish()
            }
        }
    }

    fun checkScheduleOnHome(expected: Int) {
        val activity = test.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_OPEN_HOME, true)) as MainActivity
        try {
            await("主页显示实际排队数和独立暂停实时入口", 8_000L) {
                var ready = false
                test.runOnMainSync {
                    val message = activity.findViewById<android.widget.TextView>(R.id.homeGallerySchedule)
                    val pause = activity.findViewById<android.widget.Button>(R.id.btnOverviewRealtime)
                    ready = message.isShown && message.text.contains(activity.getString(R.string.overview_history_live_waiting, expected)) &&
                        pause.isEnabled && pause.text.contains(activity.getString(R.string.overview_pause_live))
                }
                ready
            }
            test.runOnMainSync { activity.findViewById<android.view.View>(R.id.navOverview).performClick() }
            await("历史页只显示一个暂停入口，等待数与主页一致", 8_000L) {
                var ready = false
                test.runOnMainSync {
                    val schedule = activity.findViewById<android.widget.TextView>(R.id.historyGallerySchedule)
                    val pause = activity.findViewById<android.widget.Button>(R.id.btnStop)
                    val release = activity.findViewById<android.view.View>(R.id.btnEndHistoryPriority)
                    ready = schedule.isShown && schedule.text.contains(activity.getString(R.string.overview_history_live_waiting, expected)) &&
                        pause.isShown && pause.isEnabled && pause.text == activity.getString(R.string.overview_pause_history) &&
                        release.visibility == android.view.View.GONE
                }
                ready
            }
        } finally {
            test.runOnMainSync { activity.finish() }
        }
    }

    fun awaitOnlyB(photo: Photo) {
        await("同一张实时照片已送达 B，只有 A 还在等历史") {
            SyncService.snapshot.historyWaitingLiveCount == 1 && SyncService.realtimeWaitingForHistory &&
                recipients(photo) == mapOf(CHAT_A to false, CHAT_B to true)
        }
    }

    fun setSecondTarget(chat: String, address: String? = null) {
        check(RealtimeSyncSettings.setTarget(context, chat, secondToken, address, slot = LiveRouteSlot.SECOND))
    }

    fun hold(request: Request, timeout: Boolean = false): CountDownLatch =
        CountDownLatch(1).also { replyGates[request] = ReplyGate(it, timeout) }

    fun start(realtime: Boolean) {
        val serviceClass = SyncService::class.java
        val activeField = serviceClass.getDeclaredField("activeService").apply { isAccessible = true }
        val intent = Intent(context, serviceClass).apply {
            if (realtime) action = SyncService.ACTION_START_REALTIME
        }
        if (activeField.get(null) != null) {
            context.startForegroundService(intent)
            return
        }
        val queue = serviceClass.getDeclaredField("queue").apply { isAccessible = true }.get(null) as ExecutorService
        val release = CountDownLatch(1)
        queue.submit { check(release.await(35, TimeUnit.SECONDS)) }
        try {
            context.startForegroundService(intent)
            await("真实服务启动") { activeField.get(null) != null && SyncService.snapshot.running }
            // 设备全程断网，只让本进程的假 HTTPS 传输通过联网预检。
            serviceClass.getDeclaredField("connectionRetry\$delegate").apply { isAccessible = true }
                .set(activeField.get(null), lazyOf(TelegramConnectionRetry({})))
        } finally {
            release.countDown()
        }
    }

    fun publish(label: String, origin: PhotoOrigin, historical: Boolean = false, incomplete: Boolean = false,
                savedAtSeconds: Long? = null): Photo {
        val folder = when (origin) {
            PhotoOrigin.CAMERA -> "DCIM/Camera/"
            PhotoOrigin.SCREENSHOT -> "Pictures/Screenshots/"
            PhotoOrigin.DOWNLOAD -> "Download/"
            else -> error("未配置的合成相册目录")
        }
        val name = "tg-gallery-$id-$label.jpg"
        val width = 16 + photos.size
        val bitmap = Bitmap.createBitmap(width, 16, Bitmap.Config.ARGB_8888)
        val bytes = try {
            bitmap.eraseColor(0xff226698.toInt() + width * 0x010300)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        val photo = Photo(name, origin, bytes)
        photos[name] = photo
        val resolver = context.contentResolver
        val collection = if (origin == PhotoOrigin.DOWNLOAD)
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val row = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows.add(SyntheticPhotoRow(row, name, folder))
        checkNotNull(resolver.openOutputStream(row)).use { it.write(bytes, 0, if (incomplete) bytes.size - 2 else bytes.size) }
        if (historical || savedAtSeconds != null) {
            @Suppress("DEPRECATION")
            val path = resolver.query(row, arrayOf(MediaStore.MediaColumns.DATA), null, null, null).use {
                check(it != null && it.moveToFirst())
                it.getString(0)
            }
            val date = savedAtSeconds?.let(Instant::ofEpochSecond)
                ?: Instant.parse("$HISTORY_YEAR-07-10T12:00:00Z").plusSeconds(width.toLong())
            check(File(path).setLastModified(date.toEpochMilli())) { "无法设置合成照片的保存时间" }
        }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        await("系统相册登记 $label") { findPhotos()[name]?.origin == origin }
        return photo
    }

    private fun findPhotos(): Map<String, MediaItem> =
        GalleryScanner(context).scan(CancellationSignal(), {}).items.filter { it.name in photos.keys }.associateBy { it.name }

    fun savedAt(photo: Photo): Long = findPhotos().getValue(photo.name).modified

    fun addedAt(photo: Photo): Long = checkNotNull(findPhotos().getValue(photo.name).added)

    fun checkEarlierPhotoBeforeWrite(previous: Photo, attempts: List<Pair<String, String>>) {
        val connected = CountDownLatch(1)
        val release = CountDownLatch(1)
        val initialHeaders = attempts.size
        val initialRequests = requests.size
        // 本场景的下载图片仅发往目标 A。只拦截首次建连，写入请求体首段时已经记次。
        nextConnect.set {
            connected.countDown()
            check(release.await(45, TimeUnit.SECONDS))
        }
        val ordered = try {
            val newer = publish("before-write-newer", PhotoOrigin.DOWNLOAD)
            check(connected.await(35, TimeUnit.SECONDS)) { "较新照片没有进入模拟建连" }
            val older = publish("before-write-older", PhotoOrigin.DOWNLOAD, savedAtSeconds = savedAt(newer) - 1)
            check(savedAt(previous) < savedAt(older) && savedAt(older) < savedAt(newer))
            // 相册可见不等于调度器已看见。只读查询，等同一接收方两张都入队，尚未消耗首发。
            await("较早照片在首字节写入前进入队列") { liveAttempts(older) == 0 }
            check(liveAttempts(newer) == 0 && attempts.size == initialHeaders)
            await("首字节前较早文件已按保存时间排在前面", timeoutMs = 8_000L) { queueTime(older) < queueTime(newer) }
            check(liveAttempts(older) == 0 && liveAttempts(newer) == 0 && attempts.size == initialHeaders)
            listOf(older, newer)
        } finally {
            release.countDown()
        }
        await("按保存时间先后送达两张照片") { receiptsConfirmed(ordered) }
        check(attempts.drop(initialHeaders) == ordered.map { CHAT_A to it.name }) {
            "首段顺序 ${attempts.drop(initialHeaders).map { it.second }}，完整请求 ${requests.drop(initialRequests).map { it.name }}，" +
                "队列时间 ${ordered.map(::queueTime)}，尝试次数 ${ordered.map(::liveAttempts)}"
        }
        check(requests.drop(initialRequests) == ordered.map { realtime(it, CHAT_A) })
        check(ordered.all { liveAttempts(it) == 1 && skipDetails(it, CHAT_A).isEmpty() })
        check(pending(LogMediaScope.REALTIME).isEmpty())
    }

    private fun queueTime(photo: Photo): Long {
        val item = findPhotos().getValue(photo.name)
        return SyncDbHelper(context).use { db ->
            db.readableDatabase.rawQuery("SELECT modified FROM live_send_queue WHERE media_id=? AND channel_key=?",
                arrayOf(item.id, telegramChannelKey(CHAT_A))).use { check(it.moveToFirst()); it.getLong(0) }
        }
    }

    private fun liveAttempts(photo: Photo): Int? {
        val item = findPhotos().getValue(photo.name)
        return SyncDbHelper(context).use { db ->
            db.readableDatabase.rawQuery("SELECT attempts FROM live_send_queue WHERE media_id=? AND channel_key=?",
                arrayOf(item.id, telegramChannelKey(CHAT_A))).use { if (it.moveToFirst()) it.getInt(0) else null }
        }
    }

    fun skipDetails(photo: Photo, target: String): List<String> = SyncDbHelper(context).use { db ->
        db.readableDatabase.rawQuery("""SELECT detail FROM sync_log WHERE file_name=? AND alert_target_key=?
            AND log_scope='realtime' AND status='skip'""", arrayOf(photo.name, telegramChannelKey(target))).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    fun readAttempts(photo: Photo, status: String): Int {
        val item = findPhotos().getValue(photo.name)
        return SyncDbHelper(context).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM developer_upload_events WHERE media_id=? AND status=? AND error_code='MEDIA-CHANGED'",
                arrayOf(item.id, status)).use { it.moveToFirst(); it.getInt(0) }
        }
    }

    fun finishPhoto(photo: Photo) {
        val resolver = context.contentResolver
        val uri = findPhotos().getValue(photo.name).uri
        fun pending(value: Int) = check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, value)
        }, null, null) == 1)
        pending(1)
        checkNotNull(resolver.openOutputStream(uri, "rwt")).use { it.write(photo.bytes) }
        pending(0)
    }

    fun checkScopes(older: List<Photo>, newer: List<Photo>) {
        val items = findPhotos()
        val boundary = checkNotNull(RealtimeMediaBoundary.loadOrCapture(context)).snapshot(context)
        check(older.all { boundary.classify(items.getValue(it.name)) == RealtimeMediaScope.HISTORY })
        check(newer.all { boundary.classify(items.getValue(it.name)) == RealtimeMediaScope.LIVE })
    }

    fun enqueueSecondReview(photo: Photo) {
        val item = findPhotos().getValue(photo.name)
        val scope = LogMediaScope.REALTIME
        val route = galleryDestinations(context, item, scope).single { it.slot == LiveRouteSlot.SECOND }
        check(!route.enabled && route.matchesToken(secondToken) && route.target == CHAT_B)
        val revision = readGalleryRevision(context, item, CancellationSignal())
        val request = GalleryReviewRequest(item.id, item.name, revision, route.binding, scope)
        SyncDbHelper(context).use { check(it.queueGalleryReview(request, null)) }
    }

    fun recipients(photo: Photo): Map<String, Boolean> {
        val item = findPhotos()[photo.name] ?: return emptyMap()
        val keys = listOf(CHAT_A, CHAT_B, CHAT_C).associateBy(::telegramChannelKey)
        return SyncDbHelper(context).use {
            it.galleryDeliveryPlans(listOf(item))[item.id].orEmpty().mapKeys { entry -> keys.getValue(entry.key) }
        }
    }

    fun receiptsConfirmed(photos: List<Photo>): Boolean {
        val items = findPhotos()
        return SyncDbHelper(context).use { db ->
            val records = db.getSyncLog(LogMediaScope.REALTIME).asReversed().associateBy { it.fileName }
            photos.all { photo ->
                val item = items.getValue(photo.name)
                val plans = db.galleryDeliveryPlans(listOf(item))[item.id].orEmpty()
                plans.isNotEmpty() && plans.values.all { it } && records[photo.name]?.status == "ok"
            }
        }
    }

    fun pending(scope: LogMediaScope): List<SyncDbHelper.PendingDelivery> =
        SyncDbHelper(context).use { it.getPendingDeliveries(scope) }

    fun checkLogs(scope: LogMediaScope, expected: List<Photo>) {
        val done = SyncDbHelper(context).use { it.getSyncLog(scope) }
        check(done.isNotEmpty() && done.all { it.status == "ok" })
        check(done.map { it.fileName }.toSet() == expected.map { it.name }.toSet())
    }

    fun await(label: String, timeoutMs: Long = 35_000L, condition: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        val deadline = started + timeoutMs
        while (true) {
            failure.get()?.let { throw IllegalStateException("$label 等到 ${SystemClock.elapsedRealtime() - started} 毫秒时模拟接收端失败", it) }
            if (condition()) {
                android.util.Log.i("DualGallery", "$label ${SystemClock.elapsedRealtime() - started} 毫秒")
                return
            }
            check(SystemClock.elapsedRealtime() < deadline) {
                "$label 超时 / ${SyncService.snapshot.displayStatus} / ${SyncService.snapshot.displayDetail} / $requests"
            }
            Thread.sleep(45)
        }
    }

    fun stop() {
        SyncService.pause(context)
        check(SyncService.awaitStoppedForRules(30_000))
    }

    override fun close() {
        replyGates.values.forEach { it.release.countDown() }
        try {
            stop()
        } finally {
            rows.forEach { it.remove(test) }
        }
    }
}
