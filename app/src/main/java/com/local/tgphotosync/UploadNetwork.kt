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
        return classify(
            wifi = now.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || now.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            cellular = now.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            vpn = now.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) { wifiBehindVpn(manager) }
    }

    /** 同时走流量时按流量处理，宁可多等也不偷跑流量。 */
    internal fun classify(wifi: Boolean, cellular: Boolean, vpn: Boolean, wifiBehindVpn: () -> Boolean): Link = when {
        cellular -> Link.OTHER
        wifi -> Link.WIFI
        vpn && wifiBehindVpn() -> Link.WIFI
        else -> Link.OTHER
    }

    // 部分代理应用不声明自己底下走的是哪种网络，此时看手机是否连着能上网的 Wi-Fi。
    @Suppress("DEPRECATION")
    private fun wifiBehindVpn(manager: ConnectivityManager): Boolean = manager.allNetworks.any { network ->
        manager.getNetworkCapabilities(network)?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } == true
    }

    /** 发送途中离开 Wi-Fi 时中断本次请求。请求体没有写完，Telegram 不会收到。 */
    fun leftWifi() = MediaFailure("已离开 Wi-Fi，本次发送已停下，连上 Wi-Fi 后重新发送。", code = TelegramNetworkIssue.WIFI.code)
}
