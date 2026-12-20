package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences

internal enum class LiveRouteSlot {
    FIRST, SECOND;

    fun key(name: String): String = if (this == FIRST) name else "second_$name"
}

internal data class RealtimeOptions(
    val enabled: Boolean,
    val target: String?,
    val revision: Long,
    internal val verifiedBotId: String?,
    val displayAddress: String?,
    internal val historyChoice: Boolean? = null,
    internal val verifiedCredentialRevision: Long = 0L,
    val targetTitle: String? = null
) {
    val useHistory: Boolean get() = historyChoice == true

    fun allowsHistory(token: String, restoring: Boolean): Boolean = when (historyChoice) {
        true -> verifiedBotId != null && verifiedBotId == botId(token)
        false -> false
        null -> restoring
    }

    fun needsVerification(token: String): Boolean = target != null &&
        (chatId(target) == null || verifiedBotId == null || verifiedBotId != botId(token))

    fun dedicatedTarget(history: SyncConfig?): String? =
        // 旧版的统一目标优先于其隐藏的实时设置。新版仅对重新确认的独立目标应用覆盖。
        target.takeIf { displayAddress != null || (history != null && !history.unified && history.channels.isNotEmpty()) }
}

internal object RealtimeSyncSettings {
    private const val PREFS = "tg_realtime_sync"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGET = "target"
    private const val KEY_VERIFIED_BOT = "verified_bot"
    private const val KEY_CREDENTIAL_REVISION = "verified_credential_revision"
    private const val KEY_DISPLAY_ADDRESS = "display_address"
    private const val KEY_TARGET_TITLE = "target_title"
    private const val KEY_REVISION = "revision"
    private const val KEY_USE_HISTORY = "use_history_target"
    private const val KEY_ROUTE_EDITED = "dual_route_edited"
    private const val KEY_PHOTO_SOURCES = "photo_sources"
    // 重新开启时的正常转发下限与单次补发分开保存，不能把下限直接前移。
    private const val KEY_FIRST_ON_SINCE = "first_on_since"
    private const val KEY_SECOND_ON_SINCE = "second_on_since"
    private const val KEY_PAUSED_ALONE = "paused_alone"
    private const val KEY_CATCH_UP_START = "catch_up_start"
    private const val KEY_CATCH_UP_BINDING = "catch_up_binding"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 按窗口取对应的机器人令牌：窗口 1 用主令牌，窗口 2 用第二转发方向的独立令牌。 */
    internal fun liveTokenFor(context: Context, slot: LiveRouteSlot): String =
        if (slot == LiveRouteSlot.FIRST) ForwardingRoutes.botToken(context)
        else ForwardingRoutes.secondBotToken(context)

    /** 按窗口取对应令牌的版本号，用于判断已核验目标是否因令牌更换而失效。 */
    internal fun credentialRevisionFor(context: Context, slot: LiveRouteSlot): Long =
        if (slot == LiveRouteSlot.FIRST) ForwardingRoutes.credentialRevision(context, history = false)
        else ForwardingRoutes.secondCredentialRevision(context)

    fun editedSinceDualRouteUpgrade(context: Context): Boolean = prefs(context).let {
        // 旧版在编辑双窗口时写入此标记。没有绑定记录的旧会话仍须重新确认。
        it.contains("recording_route_revision") || it.getBoolean(KEY_ROUTE_EDITED, false)
    }

    @Synchronized
    fun load(context: Context, slot: LiveRouteSlot = LiveRouteSlot.FIRST): RealtimeOptions {
        val preferences = prefs(context)
        val target = preferences.getString(slot.key(KEY_TARGET), null)
        val address = preferences.getString(slot.key(KEY_DISPLAY_ADDRESS), null)
        val currentRevision = credentialRevisionFor(context, slot)
        val verifiedRevision = preferences.getLong(slot.key(KEY_CREDENTIAL_REVISION), 0L)
        val verifiedBot = preferences.getString(slot.key(KEY_VERIFIED_BOT), null)
            .takeIf { verifiedRevision == currentRevision }
        val historyChoice = when {
            slot == LiveRouteSlot.SECOND -> false
            preferences.contains(KEY_USE_HISTORY) -> preferences.getBoolean(KEY_USE_HISTORY, false)
            else -> null
        }
        // 窗口 1 默认开启；窗口 2 是高级隐藏功能，默认关闭，由独立开关控制。
        val enabled = preferences.getBoolean(slot.key(KEY_ENABLED), slot == LiveRouteSlot.FIRST)
        return RealtimeOptions(
            enabled, target,
            preferences.getLong(KEY_REVISION, 0L), verifiedBot,
            address?.takeIf { target != null && isDisplayAddress(it, target) },
            historyChoice, verifiedRevision,
            target?.let { forwardingTargetTitle(preferences.getString(slot.key(KEY_TARGET_TITLE), null), it) }
        )
    }

    @Synchronized
    fun activeConfig(context: Context, restoring: Boolean = false, forStart: Boolean = false): SyncConfig {
        val raw = ForwardingRoutes.botToken(context)
        val token = try {
            ForwardingRoutes.usableToken(context, raw)
        } catch (issue: IllegalArgumentException) {
            // 主凭据被拒绝时，只有已经独立开启并核验的第二方向可以继续。
            if (!secondActive(context)) throw issue
            return SyncConfig(raw, emptyMap())
        }
        return try {
            primaryConfig(context, token, load(context), restoring)
        } catch (primaryIssue: IllegalArgumentException) {
            // 设置页允许检查保存好但尚未开启的方向。真正启动时还要检查开关和来源。
            if (forStart || restoring) {
                if (!secondActive(context)) throw primaryIssue
            } else {
                val secondToken = runCatching {
                    ForwardingRoutes.usableToken(context, ForwardingRoutes.secondBotToken(context))
                }.getOrNull()
                if (secondToken == null ||
                    load(context, LiveRouteSlot.SECOND).verifiedDedicatedTarget(secondToken, null) == null) throw primaryIssue
            }
            // 空路由仅保留主凭据版本比对。routes() 独立验证每个窗口，禁止用备用令牌接管主目标。
            SyncConfig(token, emptyMap())
        }
    }

    private fun primaryConfig(context: Context, token: String, realtime: RealtimeOptions, restoring: Boolean): SyncConfig {
        if (realtime.useHistory) {
            require(realtime.allowsHistory(token, restoring)) { context.getString(R.string.realtime_check_stale) }
            return verifiedHistoryForRealtime(context)
        }
        val history = try {
            activeHistoryForRealtime(context, allowLegacy = true)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (realtime.dedicatedTarget(history) != null) {
            require(!realtime.needsVerification(token)) { context.getString(R.string.realtime_check_stale) }
            return history ?: SyncConfig(token, emptyMap())
        }
        // 旧版已在运行的会话可以按原有方向恢复，新的启动需由用户选择方向。
        require(realtime.allowsHistory(token, restoring) && history != null) {
            context.getString(R.string.realtime_target_required)
        }
        return history
    }

    @Synchronized
    fun photoRoutes(context: Context, restoring: Boolean): LivePhotoRoutes =
        routes(context, restoring, photoSources(context, LiveRouteSlot.FIRST), photoSources(context, LiveRouteSlot.SECOND))

    /**
     * 勾选了录音的接收窗口所对应的已核验接收方，规则与照片相同（窗口 A 未单独设置时沿用历史目标）。
     * year 为录音的年份：窗口 A 沿用按年份分的历史目标时，补传的旧录音进对应年份的接收方。
     */
    fun recordingTargets(context: Context, year: Int = java.time.Year.now().value): List<String> {
        val marker = setOf(PhotoOrigin.OTHER)
        // 窗口 2 只转发照片四类来源，不转录音：录音目标只看窗口 1（第二槽恒为空）。
        val first = if (RecordingAccess.enabled(context, LiveRouteSlot.FIRST)) marker else emptySet()
        if (first.isEmpty()) return emptyList()
        return routes(context, restoring = false, first, emptySet()).targetsFor(PhotoOrigin.OTHER, year)
    }

    private fun routes(context: Context, restoring: Boolean, firstSources: Set<PhotoOrigin>,
                       secondSources: Set<PhotoOrigin>): LivePhotoRoutes {
        val credentialRevision = ForwardingRoutes.credentialRevision(context, history = false)
        val secondRevision = ForwardingRoutes.secondCredentialRevision(context)
        val first = load(context)
        val second = load(context, LiveRouteSlot.SECOND)
        val token = runCatching { ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context)) }.getOrNull()
        // 窗口 2 用自己的独立令牌核验目标；令牌缺失或无效时窗口 2 没有可用目标。
        val secondToken = runCatching { ForwardingRoutes.usableToken(context, ForwardingRoutes.secondBotToken(context)) }
            .getOrNull()
        val primary = token?.let {
            try { primaryConfig(context, it, first, restoring) } catch (_: IllegalArgumentException) { null }
        }
        val firstTarget = if (primary == null || first.useHistory) null
            else first.verifiedDedicatedTarget(primary.token, primary)
        val history = primary?.channels?.mapNotNull { (year, target) -> chatId(target)?.let { year to it.toString() } }
            ?.toMap().orEmpty().takeIf { firstTarget == null }.orEmpty()
        val secondTarget = secondToken?.let { second.verifiedDedicatedTarget(it, null) }
        if (credentialRevision != ForwardingRoutes.credentialRevision(context, history = false) ||
            secondRevision != ForwardingRoutes.secondCredentialRevision(context)) {
            val unverified = buildSet {
                if (firstSources.isNotEmpty()) add(LiveRouteSlot.FIRST)
                if (secondSources.isNotEmpty()) add(LiveRouteSlot.SECOND)
            }
            return LivePhotoRoutes(first.revision, first.enabled, firstSources, null, emptyMap(),
                second.enabled, secondSources, null, null, unverified)
        }
        val unverified = buildSet {
            if (firstSources.isNotEmpty() && firstTarget == null && history.isEmpty()) add(LiveRouteSlot.FIRST)
            if (secondSources.isNotEmpty() && secondTarget == null) add(LiveRouteSlot.SECOND)
        }
        return LivePhotoRoutes(first.revision, first.enabled, firstSources, firstTarget, history,
            second.enabled, secondSources, secondTarget, secondToken.takeIf { secondTarget != null }, unverified)
    }

    @Synchronized
    fun photoSources(context: Context, slot: LiveRouteSlot): Set<PhotoOrigin> =
        prefs(context).getStringSet(slot.key(KEY_PHOTO_SOURCES), null)?.mapNotNullTo(mutableSetOf(), PhotoOrigin::of)
            ?: if (slot == LiveRouteSlot.FIRST) RealtimePhotoSources.legacySelection(context) else emptySet()

    @Synchronized
    fun setPhotoSources(context: Context, slot: LiveRouteSlot, sources: Set<PhotoOrigin>): Boolean {
        val key = slot.key(KEY_PHOTO_SOURCES)
        val preferences = prefs(context)
        if (preferences.contains(key) && photoSources(context, slot) == sources) return true
        val revision = currentRevision(context)
        val old = preferences.getStringSet(key, null)
        if (!preferences.edit().putStringSet(key, sources.mapTo(mutableSetOf()) { it.key })
                .putLong(KEY_REVISION, revision + 1).putBoolean(KEY_ROUTE_EDITED, true).commit()) {
            preferences.edit().putStringSet(key, old).putLong(KEY_REVISION, revision)
                .commit()
            return false
        }
        SyncService.onLiveRoutesEdited(context)
        SyncService.requestGalleryScan()
        return true
    }

    fun verifiedHistoryForRealtime(context: Context): SyncConfig =
        activeHistoryForRealtime(context, allowLegacy = false)

    private fun activeHistoryForRealtime(context: Context, allowLegacy: Boolean): SyncConfig {
        val liveToken = ForwardingRoutes.usableToken(context, ForwardingRoutes.botToken(context))
        val historical = ForwardingRoutes.activeConfig(context, allowLegacy)
        require(liveToken == historical.token) {
            context.getString(R.string.realtime_history_bot_mismatch)
        }
        // 沿用方向时只借用路由，实时任务仍使用自己的令牌并逐个同步新增原文件。
        return historical.copy(token = liveToken)
    }

    @Synchronized
    fun currentRevision(context: Context): Long = prefs(context).getLong(KEY_REVISION, 0L)

    fun setEnabled(context: Context, enabled: Boolean): Boolean = switch(context, LiveRouteSlot.FIRST, enabled)

    fun setSecondEnabled(context: Context, enabled: Boolean): Boolean = switch(context, LiveRouteSlot.SECOND, enabled)

    private val LiveRouteSlot.sinceKey: String
        get() = if (this == LiveRouteSlot.FIRST) KEY_FIRST_ON_SINCE else KEY_SECOND_ON_SINCE

    /** 某方向本次在运行中被重新打开的时刻（秒）；0 表示不限制。 */
    @Synchronized
    fun windowOnSince(context: Context, slot: LiveRouteSlot): Long = prefs(context).getLong(slot.sinceKey, 0L)

    @Synchronized
    private fun switch(context: Context, slot: LiveRouteSlot, enabled: Boolean): Boolean {
        if (slot == LiveRouteSlot.SECOND && enabled && !PinAccess.mayEdit(context)) return false
        val previous = load(context, slot)
        if (previous.enabled == enabled) return true
        val preferences = prefs(context)
        val pausedKey = slot.key(KEY_PAUSED_ALONE)
        val wasPaused = preferences.getBoolean(pausedKey, false)
        val previousSince = windowOnSince(context, slot)
        val live = SyncService.realtimeSessionActive
        val editor = preferences.edit().putBoolean(slot.key(KEY_ENABLED), enabled)
            .putLong(KEY_REVISION, previous.revision + 1).putBoolean(KEY_ROUTE_EDITED, true)
        if (enabled) {
            // 单独暂停后即便另一方向也停止，下次启动也不能自动放行这段照片。
            if (live || wasPaused) editor.putLong(slot.sinceKey, System.currentTimeMillis() / 1000)
            editor.remove(pausedKey)
        } else {
            val peerEnabled = if (slot == LiveRouteSlot.FIRST) secondEnabled(context) else load(context).enabled
            editor.putBoolean(pausedKey, live && peerEnabled)
        }
        if (!enabled || !live || !wasPaused) {
            editor.remove(slot.key(KEY_CATCH_UP_START)).remove(slot.key(KEY_CATCH_UP_BINDING))
        }
        if (!editor.commit()) {
            preferences.edit().putBoolean(slot.key(KEY_ENABLED), previous.enabled)
                .putLong(KEY_REVISION, previous.revision).putLong(slot.sinceKey, previousSince)
                .putBoolean(pausedKey, wasPaused).remove(slot.key(KEY_CATCH_UP_START))
                .remove(slot.key(KEY_CATCH_UP_BINDING)).commit()
            return false
        }
        SyncService.onLiveRoutesEdited(context)
        if (slot == LiveRouteSlot.FIRST) SyncService.onRealtimeEnabledChanged(enabled) else SyncService.requestRescan()
        return true
    }

    @Synchronized
    fun secondEnabled(context: Context): Boolean = prefs(context).getBoolean(LiveRouteSlot.SECOND.key(KEY_ENABLED), false)

    // 只在暂停操作和确认弹窗之间暂存，未明确选择补发时不落盘。
    class PauseOffer internal constructor(
        val slot: LiveRouteSlot, val start: Long, val revision: Long, val binding: String
    )

    @Synchronized
    fun pauseOffer(context: Context, slot: LiveRouteSlot): PauseOffer? {
        if (!SyncService.realtimeSessionActive || !load(context).enabled || !secondActive(context) ||
            !photoRoutes(context, restoring = false).hasFirstRoute) return null
        val revision = currentRevision(context)
        val start = System.currentTimeMillis() / 1000
        val binding = catchUpBinding(context, slot, revision + 2, start) ?: return null
        return PauseOffer(slot, start, revision, binding)
    }

    /** 仅能确认刚刚发生的暂停。再次切换、修改配置或撤回权限均使原弹窗失效。 */
    @Synchronized
    fun allowCatchUp(context: Context, offer: PauseOffer): Boolean {
        val slot = offer.slot
        val preferences = prefs(context)
        if (!PinAccess.mayEdit(context) || !SyncService.realtimeSessionActive ||
            !preferences.getBoolean(slot.key(KEY_PAUSED_ALONE), false) || load(context, slot).enabled ||
            currentRevision(context) != offer.revision + 1 ||
            catchUpBinding(context, slot, offer.revision + 2, offer.start) != offer.binding) return false
        if (preferences.edit().putLong(slot.key(KEY_CATCH_UP_START), offer.start)
                .putString(slot.key(KEY_CATCH_UP_BINDING), offer.binding).commit()) return true
        preferences.edit().remove(slot.key(KEY_CATCH_UP_START)).remove(slot.key(KEY_CATCH_UP_BINDING)).commit()
        return false
    }

    /** 只返回最近一次明确同意的闭区间，恢复秒起走正常转发。切勿跨多次暂停拼接。 */
    @Synchronized
    fun catchUpWindow(context: Context, slot: LiveRouteSlot): LongRange? {
        val preferences = prefs(context)
        val start = preferences.getLong(slot.key(KEY_CATCH_UP_START), 0L)
        if (start <= 0 || !SyncService.realtimeSessionActive) return null
        val since = windowOnSince(context, slot)
        if (since <= start || since > System.currentTimeMillis() / 1000 || !load(context, slot).enabled) return null
        val binding = preferences.getString(slot.key(KEY_CATCH_UP_BINDING), null) ?: return null
        if (binding != catchUpBinding(context, slot, currentRevision(context), start)) return null
        return start until since
    }

    // revision 同时覆盖目标、来源和两个开关，改回原值也不恢复旧授权。另核对凭据版本及继承的历史目标。
    private fun catchUpBinding(context: Context, slot: LiveRouteSlot, revision: Long, start: Long): String? {
        val route = load(context, slot)
        val token = runCatching { ForwardingRoutes.usableToken(context, liveTokenFor(context, slot)) }.getOrNull()
            ?: return null
        if (route.verifiedBotId == null || route.verifiedBotId != botId(token)) return null
        val targets = if (route.useHistory) {
            runCatching { verifiedHistoryForRealtime(context).channels.toSortedMap().toString() }.getOrNull() ?: return null
        } else route.verifiedDedicatedTarget(token, null) ?: return null
        val rules = runCatching { SyncRulesStore.load(context) }.getOrNull() ?: return null
        return mediaIndexEpoch(listOf(slot, revision, start, route.verifiedCredentialRevision, route.verifiedBotId,
            targets, photoSources(context, slot).map { it.key }.sorted(), rules).joinToString("\n"))
    }

    /**
     * 窗口 2 是否处于「可发送」状态：已开启、独立令牌有效、且已核验独立接收频道。
     * 用于决定实时会话是否需要为窗口 2 单独运行（即便窗口 1 已暂停）。
     */
    @Synchronized
    fun secondActive(context: Context): Boolean {
        if (!secondEnabled(context)) return false
        val token = runCatching { ForwardingRoutes.usableToken(context, ForwardingRoutes.secondBotToken(context)) }
            .getOrNull() ?: return false
        val second = load(context, LiveRouteSlot.SECOND)
        return second.verifiedDedicatedTarget(token, null) != null &&
            photoSources(context, LiveRouteSlot.SECOND).isNotEmpty()
    }

    @Synchronized
    fun useHistory(context: Context): Boolean {
        if (!PinAccess.mayEdit(context)) return false
        val revision = ForwardingRoutes.credentialRevision(context, history = false)
        val config = try { verifiedHistoryForRealtime(context) } catch (_: IllegalArgumentException) { return false }
        if (revision != ForwardingRoutes.credentialRevision(context, history = false)) return false
        val bot = botId(config.token) ?: return false
        val previous = load(context)
        if (previous.useHistory && previous.verifiedBotId == bot && previous.target == null) return true
        return saveRoute(context, LiveRouteSlot.FIRST, previous, previous.copy(
            target = null, displayAddress = null, targetTitle = null, verifiedBotId = bot, historyChoice = true,
            verifiedCredentialRevision = revision, revision = previous.revision + 1
        ))
    }

    @Synchronized
    fun setTarget(
        context: Context, target: String?, verifiedToken: String? = null, displayAddress: String? = null,
        slot: LiveRouteSlot = LiveRouteSlot.FIRST, expectedRevision: Long? = null,
        expectedCredentialRevision: Long? = null, targetTitle: String? = null
    ): Boolean {
        if (!PinAccess.mayEdit(context)) return false
        // 窗口 1 用主令牌与其版本号校验，窗口 2 用第二转发方向的独立令牌与独立版本号校验。
        val revision = credentialRevisionFor(context, slot)
        if (expectedRevision != null && expectedRevision != currentRevision(context)) return false
        if (expectedCredentialRevision != null && expectedCredentialRevision != revision) return false
        val address = target?.let { displayAddress ?: it }
        val verifiedBot = if (target == null) null else {
            if (chatId(target) == null || address == null || !isDisplayAddress(address, target) ||
                verifiedToken == null || liveTokenFor(context, slot) != verifiedToken ||
                credentialRevisionFor(context, slot) != revision ||
                ForwardingRoutes.credentialRejection(context, verifiedToken) != null) return false
            botId(verifiedToken) ?: return false
        }
        val previous = load(context, slot)
        val title = target?.let { forwardingTargetTitle(targetTitle, it) }
            ?: previous.targetTitle.takeIf { target != null && target == previous.target }
        if (previous.target == target && previous.verifiedBotId == verifiedBot &&
            previous.displayAddress == address && previous.historyChoice == false) {
            if (title == previous.targetTitle) return true
            val preferences = prefs(context)
            val key = slot.key(KEY_TARGET_TITLE)
            if (preferences.edit().putString(key, title).commit()) return true
            preferences.edit().putString(key, previous.targetTitle).commit()
            return false
        }
        return saveRoute(context, slot, previous, previous.copy(
            target = target, verifiedBotId = verifiedBot, displayAddress = address, targetTitle = title,
            historyChoice = false, verifiedCredentialRevision = revision, revision = previous.revision + 1
        ))
    }

    private fun saveRoute(context: Context, slot: LiveRouteSlot, previous: RealtimeOptions, next: RealtimeOptions): Boolean {
        val preferences = prefs(context)
        val previousBot = preferences.getString(slot.key(KEY_VERIFIED_BOT), null)
        if (!preferences.edit().writeRoute(slot, next, next.verifiedBotId)
                .putBoolean(KEY_ROUTE_EDITED, true).commit()) {
            preferences.edit().writeRoute(slot, previous, previousBot)
                .commit()
            return false
        }
        SyncService.onLiveRoutesEdited(context)
        SyncService.requestGalleryScan()
        return true
    }

    private fun SharedPreferences.Editor.writeRoute(slot: LiveRouteSlot, options: RealtimeOptions, bot: String?) =
        putString(slot.key(KEY_TARGET), options.target)
            .putString(slot.key(KEY_VERIFIED_BOT), bot)
            .putLong(KEY_REVISION, options.revision)
            .putLong(slot.key(KEY_CREDENTIAL_REVISION), options.verifiedCredentialRevision)
            .putString(slot.key(KEY_DISPLAY_ADDRESS), options.displayAddress)
            .putString(slot.key(KEY_TARGET_TITLE), options.targetTitle)
            .apply {
                if (slot == LiveRouteSlot.FIRST) {
                    if (options.historyChoice == null) remove(KEY_USE_HISTORY)
                    else putBoolean(KEY_USE_HISTORY, options.historyChoice)
                }
            }
}

private fun RealtimeOptions.verifiedDedicatedTarget(token: String, history: SyncConfig?): String? =
    if (useHistory || needsVerification(token)) null else dedicatedTarget(history)

private const val MAX_CHAT_ID = (1L shl 52) - 1
private val publicAddress = Regex("t\\.me/[A-Za-z0-9_]{1,32}")
private fun isDisplayAddress(value: String, target: String): Boolean = value == target || publicAddress.matches(value)
private fun chatId(target: String): Long? =
    target.toLongOrNull()?.takeIf { it != 0L && it in -MAX_CHAT_ID..MAX_CHAT_ID && it.toString() == target }
private fun botId(token: String): String? = token.substringBefore(':').toLongOrNull()?.takeIf { it > 0 }?.toString()
