package com.local.tgphotosync

import android.content.Context
import android.os.Bundle

/**
 * 第二转发方向（高级功能里的独立隐藏窗口）离线校验：独立令牌、独立开关、独立内容来源、
 * 独立频道，与窗口 1 互不影响；窗口 1 暂停时窗口 2 仍可单独运行，且发送改用其独立令牌。
 */
internal fun checkSecondRoute(context: Context, output: Bundle) {
    val first = LiveRouteSlot.FIRST
    val second = LiveRouteSlot.SECOND
    val mainToken = "731050001:SecondRouteMain"
    val secondToken = "915060002:SecondRouteBot"
    val secondRotated = "915060002:SecondRouteBotRotated"
    val chatMain = "-1000000002001"
    val chatSecond = "-1000000002002"
    val camera = PhotoOrigin.CAMERA
    val screenshot = PhotoOrigin.SCREENSHOT

    // ---- 独立令牌：加密落盘、版本号、清除，均与主令牌互不影响 ----
    check(ForwardingRoutes.secondBotToken(context) == "")
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(ForwardingRoutes.secondBotToken(context) == secondToken)
    val prefs = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
    val sealed = prefs.getString(SyncConfig.KEY_SECOND_TOKEN, null).orEmpty()
    // 只以密文落盘，明文与令牌主体都不出现。
    check(BotTokenVault.isSealed(sealed) && secondToken !in sealed && secondToken.substringAfter(':') !in sealed)
    val rev0 = ForwardingRoutes.secondCredentialRevision(context)
    check(ForwardingRoutes.saveSecondBotToken(context, secondRotated))
    check(ForwardingRoutes.secondCredentialRevision(context) > rev0)
    val rev1 = ForwardingRoutes.secondCredentialRevision(context)
    check(ForwardingRoutes.clearSecondBotToken(context))
    check(ForwardingRoutes.secondBotToken(context) == "")
    check(ForwardingRoutes.secondCredentialRevision(context) > rev1)
    // 密文损坏时按未设置处理，不崩溃。
    check(prefs.edit().putString(SyncConfig.KEY_SECOND_TOKEN, "tgv1:AAAA").commit())
    check(ForwardingRoutes.secondBotToken(context) == "")
    // 与主令牌互不影响：保存主令牌后再动第二令牌，主令牌及其版本号不变。
    check(ForwardingRoutes.saveBotToken(context, mainToken, history = false))
    val mainRev = ForwardingRoutes.credentialRevision(context, history = false)
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(ForwardingRoutes.botToken(context) == mainToken)
    check(ForwardingRoutes.credentialRevision(context, history = false) == mainRev)
    output.putString("second_token_storage", "PASS")

    // ---- 独立开关：与窗口 1 开关互不影响 ----
    check(RealtimeSyncSettings.setEnabled(context, true))
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    check(RealtimeSyncSettings.secondEnabled(context) && RealtimeSyncSettings.load(context).enabled)
    check(RealtimeSyncSettings.setEnabled(context, false))
    check(!RealtimeSyncSettings.load(context).enabled && RealtimeSyncSettings.secondEnabled(context))
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(!RealtimeSyncSettings.secondEnabled(context) && !RealtimeSyncSettings.load(context).enabled)
    check(RealtimeSyncSettings.setEnabled(context, true))
    check(RealtimeSyncSettings.load(context).enabled && !RealtimeSyncSettings.secondEnabled(context))
    output.putString("second_switch_independent", "PASS")

    // ---- secondActive 需同时满足：已开启 + 第二令牌有效 + 已核验独立目标 + 窗口 2 有来源 ----
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(LiveForwardRoutes.setPhotoSources(context, second, setOf(screenshot)))
    check(RealtimeSyncSettings.setTarget(context, chatSecond, secondToken, slot = second))
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    check(RealtimeSyncSettings.secondActive(context))
    // 缺「开关」。
    check(RealtimeSyncSettings.setSecondEnabled(context, false))
    check(!RealtimeSyncSettings.secondActive(context))
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    // 缺「来源」。
    check(LiveForwardRoutes.setPhotoSources(context, second, emptySet()))
    check(!RealtimeSyncSettings.secondActive(context))
    check(LiveForwardRoutes.setPhotoSources(context, second, setOf(screenshot)))
    // 缺「已核验目标」。
    check(RealtimeSyncSettings.setTarget(context, null, slot = second))
    check(!RealtimeSyncSettings.secondActive(context))
    check(RealtimeSyncSettings.setTarget(context, chatSecond, secondToken, slot = second))
    check(RealtimeSyncSettings.secondActive(context))
    // 缺「有效令牌」（放最后：清除会使版本号变化，目标随之失效）。
    check(ForwardingRoutes.clearSecondBotToken(context))
    check(!RealtimeSyncSettings.secondActive(context))
    output.putString("second_active_conditions", "PASS")

    // ---- 窗口 2 目标必须用它自己的独立令牌核验，用主令牌核验应失败 ----
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(!RealtimeSyncSettings.setTarget(context, chatSecond, mainToken, slot = second))
    check(RealtimeSyncSettings.setTarget(context, chatSecond, secondToken, slot = second))
    output.putString("second_target_requires_own_token", "PASS")

    // ---- 路由携带令牌：窗口 2 专属目标用独立令牌，其余用主令牌；清掉第二令牌后窗口 2 目标消失 ----
    check(ForwardingRoutes.saveBotToken(context, mainToken, history = false))
    check(LiveForwardRoutes.setPhotoSources(context, first, setOf(camera)))
    check(RealtimeSyncSettings.setTarget(context, chatMain, mainToken, slot = first))
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(LiveForwardRoutes.setPhotoSources(context, second, setOf(screenshot)))
    check(RealtimeSyncSettings.setTarget(context, chatSecond, secondToken, slot = second))
    val routes = LiveForwardRoutes.photoRoutes(context)
    check(routes.targets == setOf(chatMain, chatSecond))
    check(routes.isSecondTarget(chatSecond) && !routes.isSecondTarget(chatMain))
    check(routes.tokenFor(chatSecond) == secondToken && routes.tokenFor(chatMain) == null)
    check(routes.targetsFor(camera, 2026) == listOf(chatMain))
    check(routes.targetsFor(screenshot, 2026) == listOf(chatSecond))
    check(ForwardingRoutes.clearSecondBotToken(context))
    val afterClear = LiveForwardRoutes.photoRoutes(context)
    check(chatSecond !in afterClear.targets && afterClear.tokenFor(chatSecond) == null)
    output.putString("second_route_token_routing", "PASS")

    // ---- 录音目标不含窗口 2（窗口 2 只转四类照片来源，不转录音） ----
    check(RecordingAccess.setEnabled(context, second, true))
    check(RecordingAccess.setEnabled(context, first, false))
    check(RealtimeSyncSettings.recordingTargets(context).isEmpty())
    check(RecordingAccess.setEnabled(context, first, true))
    check(RealtimeSyncSettings.recordingTargets(context) == listOf(chatMain))
    output.putString("recording_excludes_second", "PASS")

    // ---- 窗口 1 暂停时，窗口 2 仍可单独运行，且其目标使用独立令牌 ----
    check(ForwardingRoutes.saveSecondBotToken(context, secondToken))
    check(LiveForwardRoutes.setPhotoSources(context, second, setOf(screenshot)))
    check(RealtimeSyncSettings.setTarget(context, chatSecond, secondToken, slot = second))
    check(RealtimeSyncSettings.setSecondEnabled(context, true))
    check(RealtimeSyncSettings.setEnabled(context, false))
    check(!RealtimeSyncSettings.load(context).enabled)
    check(RealtimeSyncSettings.secondActive(context))
    val pausedFirst = LiveForwardRoutes.photoRoutes(context)
    check(!pausedFirst.firstEnabled && pausedFirst.secondEnabled)
    check(pausedFirst.tokenFor(chatSecond) == secondToken)
    output.putString("second_runs_when_first_paused", "PASS")
}
