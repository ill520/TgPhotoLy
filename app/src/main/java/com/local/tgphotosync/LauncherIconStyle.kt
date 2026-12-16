package com.local.tgphotosync

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * 桌面启动图标样式切换：默认（纸飞机加锁插画，枚举名沿用 CLASSIC）与盾牌。
 *
 * 通过两个指向同一个 MainActivity 的 activity-alias 实现，任意时刻只启用其中一个。
 * 切换时启用目标别名、停用另一个（DONT_KILL_APP，不杀进程）。注意这是系统能力：
 * 切换后桌面图标通常会「消失一下再出现」，个别桌面可能有短暂延迟，属正常现象。
 */
internal enum class LauncherIconStyle(internal val alias: String) {
    CLASSIC("com.local.tgphotosync.ClassicLauncher"),
    SHIELD("com.local.tgphotosync.ShieldLauncher");

    companion object {
        /** 读取当前启用的样式；两个别名都异常时按默认图标处理。 */
        fun current(context: Context): LauncherIconStyle {
            val pm = context.packageManager
            fun enabled(style: LauncherIconStyle): Boolean =
                when (pm.getComponentEnabledSetting(ComponentName(context.packageName, style.alias))) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    // 清单里默认图标启用、盾牌停用。
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> style == CLASSIC
                    else -> false
                }
            return if (enabled(SHIELD) && !enabled(CLASSIC)) SHIELD else CLASSIC
        }

        /** 切换到指定样式。先启用目标别名，再停用其余，保证始终有一个启动入口。 */
        fun apply(context: Context, style: LauncherIconStyle) {
            if (current(context) == style) return
            val pm = context.packageManager
            pm.setComponentEnabledSetting(
                ComponentName(context.packageName, style.alias),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            entries.filter { it != style }.forEach {
                pm.setComponentEnabledSetting(
                    ComponentName(context.packageName, it.alias),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }
}
