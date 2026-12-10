package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * 验证「设置 → 应用图标」的切换机制：两个 activity-alias 任意时刻只启用一个，
 * 默认经典。以应用自身 uid 调用 setComponentEnabledSetting（始终被系统允许），
 * 核对启动器可解析到的入口随之变化，最后恢复经典避免影响其他场景。
 */
internal fun checkLauncherIcon(context: Context, output: Bundle) {
    val pm = context.packageManager
    fun launcherAliases(): Set<String> =
        pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0
        ).map { it.activityInfo.name }.toSet()
    try {
        check(LauncherIconStyle.current(context) == LauncherIconStyle.CLASSIC) { "默认应为经典" }
        check(launcherAliases() == setOf(LauncherIconStyle.CLASSIC.alias)) { "默认启动入口应仅有经典别名：${launcherAliases()}" }

        LauncherIconStyle.apply(context, LauncherIconStyle.SHIELD)
        check(LauncherIconStyle.current(context) == LauncherIconStyle.SHIELD) { "切换后应为盾牌" }
        check(launcherAliases() == setOf(LauncherIconStyle.SHIELD.alias)) { "切到盾牌后启动入口应仅有盾牌别名：${launcherAliases()}" }

        LauncherIconStyle.apply(context, LauncherIconStyle.CLASSIC)
        check(LauncherIconStyle.current(context) == LauncherIconStyle.CLASSIC) { "切回后应为经典" }
        check(launcherAliases() == setOf(LauncherIconStyle.CLASSIC.alias)) { "切回经典后启动入口应仅有经典别名：${launcherAliases()}" }

        // 幂等：重复切到当前样式不报错、状态不变。
        LauncherIconStyle.apply(context, LauncherIconStyle.CLASSIC)
        check(launcherAliases() == setOf(LauncherIconStyle.CLASSIC.alias))
        output.putString("launcher_icon_toggle",
            "PASS: classic default, switch to shield and back each leaves exactly one launcher entry")
    } finally {
        runCatching { LauncherIconStyle.apply(context, LauncherIconStyle.CLASSIC) }
    }
}
