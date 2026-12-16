package com.local.tgphotosync

import android.content.Context

internal class LivePhotoRoutes(
    val revision: Long,
    /** 窗口 1 开关（主转发方向）。 */
    val firstEnabled: Boolean,
    private val firstSources: Set<PhotoOrigin>,
    private val firstTarget: String?,
    private val historyTargets: Map<String, String>,
    /** 窗口 2 开关（第二转发方向，高级功能里的独立窗口）。 */
    val secondEnabled: Boolean,
    private val secondSources: Set<PhotoOrigin>,
    private val secondTarget: String?,
    /** 窗口 2 的独立机器人令牌；为空表示未配置独立令牌，窗口 2 不工作。 */
    private val secondToken: String?,
    val unverifiedSlots: Set<LiveRouteSlot>
) {
    // 目标集合与 targetsFor 维持「已配置的目标」语义（不随开关变化），开关由派发处按窗口分别门控，
    // 以免影响预览、补传过滤与主页提示等其它使用方的原有行为。
    val targets = buildSet {
        if (firstSources.isNotEmpty()) {
            firstTarget?.let(::add)
            addAll(historyTargets.values)
        }
        if (secondSources.isNotEmpty()) secondTarget?.let(::add)
    }
    val hasConfiguredRoute: Boolean get() = targets.isNotEmpty()
    /** 窗口 1（主页、常规设置）是否已有可用目标；不考虑第二转发方向。 */
    val hasFirstRoute: Boolean
        get() = firstSources.isNotEmpty() && (firstTarget != null || historyTargets.isNotEmpty())

    fun targetsFor(origin: PhotoOrigin, year: Int): List<String> = buildList {
        if (origin in firstSources) {
            (firstTarget ?: historyTargets[year.toString()] ?: historyTargets["default"])?.let(::add)
        }
        if (origin in secondSources && secondTarget != null && secondTarget !in this) add(secondTarget)
    }

    /**
     * 某来源按两个方向分别给出的候选目标（目标, 所属方向）。两个方向同一频道时两条都给出，
     * 由派发处按各自开关取舍并去重；窗口 2 只有在独立令牌和已核验频道都在时才出现。
     */
    fun windowTargetsFor(origin: PhotoOrigin, year: Int): List<Pair<String, LiveRouteSlot>> = buildList {
        if (origin in firstSources) {
            (firstTarget ?: historyTargets[year.toString()] ?: historyTargets["default"])
                ?.let { add(it to LiveRouteSlot.FIRST) }
        }
        if (origin in secondSources && secondTarget != null && secondToken != null) {
            add(secondTarget to LiveRouteSlot.SECOND)
        }
    }

    /** 某方向发送时所用的令牌：窗口 2 用其独立令牌，窗口 1 返回 null（用主令牌）。 */
    fun tokenFor(slot: LiveRouteSlot): String? = if (slot == LiveRouteSlot.SECOND) secondToken else null

    /** 该目标是否属于窗口 2（用于按窗口分别判断开关）。 */
    fun isSecondTarget(target: String): Boolean =
        secondToken != null && target == secondTarget && target != firstTarget && target !in historyTargets.values

    /**
     * 指定目标发送时应使用的机器人令牌：仅当它是窗口 2 的专属独立目标时返回第二令牌，
     * 否则返回 null（表示使用主令牌）。两个窗口若指向同一频道，按窗口 1 语义用主令牌。
     */
    fun tokenFor(target: String): String? = if (isSecondTarget(target)) secondToken else null
}

internal object LiveForwardRoutes {
    fun photoRoutes(context: Context, restoring: Boolean = false): LivePhotoRoutes =
        RealtimeSyncSettings.photoRoutes(context, restoring)

    fun photoTargets(context: Context, origin: PhotoOrigin, year: Int, restoring: Boolean = false): List<String> =
        photoRoutes(context, restoring).targetsFor(origin, year)

    fun photoSources(context: Context, slot: LiveRouteSlot): Set<PhotoOrigin> =
        RealtimeSyncSettings.photoSources(context, slot)

    fun setPhotoSources(context: Context, slot: LiveRouteSlot, sources: Set<PhotoOrigin>): Boolean =
        RealtimeSyncSettings.setPhotoSources(context, slot, sources)
}
