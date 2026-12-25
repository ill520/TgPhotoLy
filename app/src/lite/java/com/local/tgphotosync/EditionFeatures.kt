package com.local.tgphotosync

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress

/**
 * 简洁版：不带内置代理和增强通道，安装包小，也不限手机处理器。
 * 专业版在 src/full 里有同名对象。从专业版换过来时，原来的内置代理设置保留但不能使用。
 */
internal object EditionFeatures {
    const val ADVANCED_NETWORK = false

    val archive: EnhancedArchive get() = NoArchive

    /** 不能悄悄改成直连：用户选了只走节点时，照常报告连接失败。 */
    fun proxyAddress(@Suppress("UNUSED_PARAMETER") context: Context): InetSocketAddress =
        throw IOException("简洁版不带内置代理，请到「Telegram 网络」改用 HTTP 代理或直连，或安装专业版。")

    fun stopProxy() = Unit

    fun proxyStatus(context: Context): String = context.getString(R.string.network_builtin_not_included)

    fun proxyProblem(context: Context): String? = proxyStatus(context)

    fun openProxy(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    fun openEnhanced(@Suppress("UNUSED_PARAMETER") context: Context) = Unit
}

/** 简洁版没有增强通道，[ready] 始终为否，其余方法不会被调用。 */
private object NoArchive : EnhancedArchive {
    override fun ready(context: Context) = false
    override fun connect(context: Context, token: String) = throw IOException("no-enhanced-channel")
    override fun download(file: StoredFile, target: File, checkActive: () -> Unit, progress: (Long) -> Unit) =
        throw IOException("no-enhanced-channel")
    override fun messages(chatId: Long, first: Long, count: Int, seen: (Int) -> Unit): List<ArchivedMessage> =
        throw IOException("no-enhanced-channel")
}
