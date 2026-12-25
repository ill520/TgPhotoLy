package com.local.tgphotosync

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

internal val editionSecretScreens: List<Class<out Activity>> = listOf(TdlibActivity::class.java, ClashProxyActivity::class.java)

/** 只有专业版才有的场景。不属于这里时返回 false。 */
internal fun checkEdition(scenario: String?, test: Instrumentation, output: Bundle): Boolean {
    when (scenario) {
        "tdlib-engine" -> checkTdlibEngine(test, output)
        "clash-proxy" -> checkClashProxy(test, output)
        else -> return false
    }
    return true
}
