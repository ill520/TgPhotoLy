package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import java.net.InetSocketAddress
import java.text.DateFormat
import java.util.Date

/**
 * 专业版：带内置代理（mihomo）和增强通道（TDLib）。
 * 简洁版在 src/lite 里有同名对象。共用代码只通过这里使用两项功能。
 */
internal object EditionFeatures {
    const val ADVANCED_NETWORK = true

    val archive: EnhancedArchive get() = TdlibArchive

    /** 启动内置代理并返回本机代理入口。 */
    fun proxyAddress(context: Context) = InetSocketAddress(ClashCore.LOOPBACK, ClashCore.ensureRunning(context))

    fun stopProxy() = ClashCore.stop()

    fun proxyStatus(context: Context): String = when {
        !ClashCore.available(context) -> context.getString(R.string.network_builtin_unsupported)
        !ClashProfile.exists(context) -> context.getString(R.string.network_builtin_none)
        else -> context.getString(R.string.network_builtin_ready,
            context.getString(if (ClashProfile.fromSubscription(context)) R.string.clash_source_url else R.string.clash_source_inline),
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ClashProfile.updatedAt(context))))
    }

    /** 还不能使用内置代理的原因，可以使用时为 null。 */
    fun proxyProblem(context: Context): String? = when {
        !ClashCore.available(context) -> context.getString(R.string.network_builtin_unsupported)
        !ClashProfile.exists(context) -> context.getString(R.string.clash_need_profile)
        else -> null
    }

    fun openProxy(context: Context) = context.startActivity(Intent(context, ClashProxyActivity::class.java))

    fun openEnhanced(context: Context) = context.startActivity(Intent(context, TdlibActivity::class.java))
}
