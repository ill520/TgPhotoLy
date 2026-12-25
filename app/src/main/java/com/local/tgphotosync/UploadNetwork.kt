package com.local.tgphotosync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** 自动发送使用的网络：默认任何网络都发，也可以只在 Wi-Fi 下发。只限制发送，不影响取回、核验等手动操作。 */
internal object UploadNetwork {
    enum class Link { NONE, WIFI, OTHER }

    private const val WIFI_ONLY = "upload_wifi_only"

    /** 离线检查注入网络类型，正常使用时为空。 */
    @Volatile internal var testLink: Link? = null

    private fun prefs(context: Context) = context.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun wifiOnly(context: Context): Boolean = prefs(context).getBoolean(WIFI_ONLY, false)

    fun setWifiOnly(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(WIFI_ONLY, enabled).apply()
        SyncService.onUploadNetworkChanged()
    }

    /** 当前不能发送的原因，可以发送时为空。 */
    fun issue(context: Context): TelegramNetworkIssue? {
        if (wifiOnly(context)) return if (link(context) == Link.WIFI) null else TelegramNetworkIssue.WIFI
        val connected = testLink?.let { it != Link.NONE }
            ?: (context.getSystemService(ConnectivityManager::class.java).activeNetwork != null)
        return if (connected) null else TelegramNetworkIssue.OFFLINE
    }

    /** 仅因为「只走 Wi-Fi」而需要等待。 */
    fun waitsForWifi(context: Context): Boolean = wifiOnly(context) && link(context) != Link.WIFI

    private fun link(context: Context): Link {
        testLink?.let { return it }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return Link.NONE
        val now = manager.getNetworkCapabilities(network) ?: return Link.OTHER
        return classify(now::hasTransport)
    }

    /** 只认当前网络明确报告的传输方式。VPN 底层未知时，其他可用的 Wi-Fi 不能证明上传走它。 */
    internal fun classify(hasTransport: (Int) -> Boolean): Link = when {
        hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Link.OTHER
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Link.WIFI
        else -> Link.OTHER
    }

    /** 发送途中离开 Wi-Fi 时中断本次请求。请求体没有写完，Telegram 不会收到。 */
    fun leftWifi() = MediaFailure("已离开 Wi-Fi，本次发送已停下，连上 Wi-Fi 后重新发送。", code = TelegramNetworkIssue.WIFI.code)
}
