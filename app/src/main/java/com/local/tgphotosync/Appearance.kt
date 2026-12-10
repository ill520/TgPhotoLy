package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

class TGuardApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(Appearance.current(this).nightMode)
        installSessionLock()
        Thread({ removeRetiredProviderSettings(this) }, "retired-provider-cleanup").start()
    }

    /**
     * 只有整个应用退到后台（所有界面都停止）时才清掉访问密码的会话状态。
     * 应用内 Activity 之间的跳转、旋转屏幕都不会触发，避免设置内部被重复要求输入密码。
     */
    private fun installSessionLock() {
        val handler = Handler(Looper.getMainLooper())
        val relock = Runnable { SettingsPasscode.lock() }
        var started = 0
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
                handler.removeCallbacks(relock)
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) handler.postDelayed(relock, 600L)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

internal enum class Appearance(@StringRes val label: Int, val nightMode: Int, @DrawableRes val icon: Int) {
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_light),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_dark),
    FLAG(R.string.theme_flag, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, R.drawable.ic_theme_palette);

    val next: Appearance get() = entries[(ordinal + 1) % entries.size]

    fun select(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY, name).apply()
        val currentNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val targetNight = when (this) {
            LIGHT -> Configuration.UI_MODE_NIGHT_NO
            DARK -> Configuration.UI_MODE_NIGHT_YES
            FLAG -> activity.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        // 明暗未变时 AppCompat 不会重建窗口，但旗帜底图和卡片仍需重新加载。
        if (currentNight == targetNight) activity.recreate()
    }

    companion object {
        private const val PREFS = "appearance"
        private const val KEY = "palette"
        fun current(context: Context): Appearance {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            return entries.firstOrNull { it.name == saved } ?: FLAG
        }
    }
}
