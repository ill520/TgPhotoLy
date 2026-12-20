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

        check(RealtimeSyncSettings.setTarget(context, chatB, secondToken, slot = second))
        check(LiveForwardRoutes.photoTargets(context, camera, 2026) == listOf(chatA, chatB))
        check(LiveForwardRoutes.photoTargets(context, screenshot, 2026) == listOf(chatB))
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
        // 主令牌轮换不影响窗口 2 独立令牌版本号。
        val secondRevisionBeforeMainRotation = ForwardingRoutes.secondCredentialRevision(context)
        check(ForwardingRoutes.saveBotToken(context, rotated, history = false))
        check(ForwardingRoutes.saveBotToken(context, token, history = false))
        check(ForwardingRoutes.secondCredentialRevision(context) == secondRevisionBeforeMainRotation)
        output.putString("live_route_stale_credential", "PASS")
    } finally {
        context.cleanUp()
    }
}
