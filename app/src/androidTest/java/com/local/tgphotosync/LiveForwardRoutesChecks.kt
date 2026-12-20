package com.local.tgphotosync

import android.content.Context
import android.os.Bundle

internal fun checkLiveForwardRoutes(base: Context, output: Bundle) {
    val context = RecoveryTestContext(base)
    try {
        val first = LiveRouteSlot.FIRST
        val second = LiveRouteSlot.SECOND
        val token = "731055101:OfflineRouteFixture"
        val rotated = "731055101:OfflineRotatedFixture"
        // 窗口 2 使用独立机器人令牌（bot id 与主令牌不同），与主令牌互不影响。
        val secondToken = "820166202:OfflineSecondFixture"
        val secondRotated = "820166202:OfflineSecondRotated"
        val chatA = "-1000000000101"
        val chatB = "-1000000000102"
        val camera = PhotoOrigin.CAMERA
        val screenshot = PhotoOrigin.SCREENSHOT
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(context.getSharedPreferences("tg_realtime_sources", Context.MODE_PRIVATE).edit()
            .putStringSet("photo_sources", setOf(camera.key)).commit())
        check(RealtimeSyncSettings.setTarget(context, chatA, token))
        check(LiveForwardRoutes.photoSources(context, first) == setOf(camera))
        check(LiveForwardRoutes.photoSources(context, second).isEmpty())
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA))
        output.putString("live_route_legacy_selection", "PASS")

        check(SyncContinuity.recordStarted(context, SyncMode.REALTIME_ONLY))
        check(SyncContinuity.mayRestoreLiveAuthorization(context))
        check(LiveForwardRoutes.setPhotoSources(context, second, setOf(camera, screenshot)))
        check(!SyncContinuity.mayRestoreLiveAuthorization(context))
        check(SyncContinuity.recordPaused(context))
        output.putString("live_route_restore_requires_current_consent", "PASS")
        // 窗口 2 已选来源但尚未核验目标：属于未核验窗口。
        check(LiveForwardRoutes.photoRoutes(context).unverifiedSlots == setOf(second))
        // 窗口 2 的目标必须用它自己的独立令牌核验：用主令牌核验窗口 2 应失败。
        check(!RealtimeSyncSettings.setTarget(context, chatA, token, "t.me/FixtureAlias", second))
        check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
        check(RealtimeSyncSettings.setTarget(context, chatA, secondToken, "t.me/FixtureAlias", second))
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA))
        val photo = MediaItem("img_2", android.net.Uri.EMPTY, "camera.jpg", 10, 1_790_000_000, true, origin = camera)
        val live = LogMediaScope.REALTIME
        val shared = galleryDestinations(context, photo, live)
        check(shared.map { it.slot } == listOf(first, second))
        check(shared[0].matchesToken(token) && shared[1].matchesToken(secondToken))
        check(shared[0].binding != shared[1].binding && galleryDestination(context, photo, live) == null)
        check(shared.map(context::galleryReviewDestinationLabel).distinct().size == 2)
        check(shared.all { "t.me/fixturealias" in context.galleryReviewDestinationLabel(it) })

        check(RealtimeSyncSettings.setTarget(context, chatB, secondToken, slot = second))
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA, chatB))
        check(LiveForwardRoutes.photoTargets(context, screenshot, 2026) == listOf(chatB))
        val shot = MediaItem("img_1", android.net.Uri.EMPTY, "test.jpg", 10, 1_790_000_000, true, origin = screenshot)
        val binding = galleryRecipientBinding(secondToken, chatB)
        check(galleryDestination(context, shot, LogMediaScope.REALTIME, binding)?.target == chatB) {
            "第二方向的手动补选没有绑定第二机器人"
        }
        check(galleryDestination(context, shot, LogMediaScope.REALTIME, galleryRecipientBinding(token, chatB)) == null)
        check(galleryDestination(context, photo, live, shared[1].binding) == null)
        val paused = checkNotNull(galleryDestination(context, shot, live))
        check(paused.slot == second && !paused.enabled && paused.matchesToken(secondToken) && !paused.matchesToken(token))
        check(paused.binding != binding && secondToken !in paused.toString())
        check("-100" !in context.galleryReviewDestinationLabel(paused))
        check(galleryDestination(context, photo, live, paused.binding) == paused)
        check(RealtimeSyncSettings.setEnabled(context, false))
        check(RealtimeSyncSettings.setSecondEnabled(context, true))
        check(galleryDestination(context, photo, live, shared[0].binding)?.enabled == false)
        check(galleryDestination(context, shot, live, paused.binding) == paused.copy(enabled = true))
        check(RealtimeSyncSettings.setSecondEnabled(context, false))
        check(RealtimeSyncSettings.setEnabled(context, true))
        output.putString("gallery_review_live_recipient_and_switch", "PASS")
        check(RealtimeSyncSettings.setTarget(context, null))
        check(RealtimeSyncSettings.activeConfig(context).token == token)
        check(!RealtimeSyncSettings.secondActive(context))
        check(runCatching { SyncMode.REALTIME_ONLY.startupConfig(context, restoring = false) }
            .exceptionOrNull() is IllegalArgumentException) { "已保存但未开启的方向不能独自启动服务" }
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatB))
        output.putString("live_route_numeric_deduplication_and_second_only", "PASS")

        // 窗口 2 的独立令牌版本号变化后，其已核验目标自动失效（与主令牌版本号互不影响）。
        val secondCredentialRevision = ForwardingRoutes.secondCredentialRevision(context)
        val priorRevision = RealtimeSyncSettings.currentRevision(context)
        check(ForwardingRoutes.saveSecondBotToken(context, secondRotated))
        check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
        check(!RealtimeSyncSettings.setTarget(context, chatB, secondToken, slot = second,
            expectedRevision = priorRevision, expectedCredentialRevision = secondCredentialRevision))
        check(LiveForwardRoutes.photoRoutes(context).targets.isEmpty())
        check(galleryDestination(context, shot, live, paused.binding) == null)
        // 主令牌轮换不影响窗口 2 独立令牌版本号。
        val secondRevisionBeforeMainRotation = ForwardingRoutes.secondCredentialRevision(context)
        check(ForwardingRoutes.saveBotToken(context, rotated, history = false))
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(ForwardingRoutes.secondCredentialRevision(context) == secondRevisionBeforeMainRotation)
        output.putString("live_route_stale_credential", "PASS")

        // 相同的机器人和目标也必须保留所选窗口。旧实时摘要无法区分窗口时拒绝。
        check(ForwardingRoutes.saveSecondBotToken(context, token))
        check(RealtimeSyncSettings.setTarget(context, chatA, token, slot = first))
        check(RealtimeSyncSettings.setTarget(context, chatA, token, slot = second))
        val identical = galleryDestinations(context, photo, live)
        check(identical.size == 2 && identical[0].binding != identical[1].binding)
        check(identical.all { galleryDestination(context, photo, live, it.binding) == it })
        val oldBinding = galleryRecipientBinding(token, chatA)
        check(galleryDestination(context, photo, live, oldBinding) == null)
        check(ForwardingRoutes.saveBotToken(context, token, history = true))
        val historical = RealtimeTarget(chatA.toLong(), RealtimeTargetKind.CHANNEL, "Fixture", null)
        check(ForwardingRoutes.save(context, ForwardingOptions(ForwardingMode.UNIFIED, emptyMap(), historical), token))
        val old = checkNotNull(galleryDestination(context, photo, LogMediaScope.HISTORY, oldBinding))
        check(old.slot == null && old.enabled && old.binding == oldBinding && old.matchesToken(token))
        check(galleryDestination(context, photo, LogMediaScope.HISTORY, identical[0].binding) == null)
        output.putString("gallery_review_legacy_recipient", "PASS")
    } finally {
        context.cleanUp()
    }
}
