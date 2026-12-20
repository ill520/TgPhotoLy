package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

class TgPhotoLyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PinAccess.install(this)
        RuntimeText.init(this)
        AppLanguage.restore(this)
        AppCompatDelegate.setDefaultNightMode(Appearance.current(this).nightMode)
        Thread({
            releaseRetiredFolderAccess(this)
            removeRetiredProviderSettings(this)
        }, "retired-settings-cleanup").start()
    }
}

internal enum class Appearance(@StringRes val label: Int, val nightMode: Int, @DrawableRes val icon: Int) {
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_light),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_dark),
    FLAG(R.string.theme_flag, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, R.drawable.ic_theme_palette),

    /** 深蓝星空发光风格：始终使用夜间配色，再叠加 ThemeOverlay.TgPhotoLy.Starry。 */
    STARRY(R.string.theme_starry, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_starry);

    val next: Appearance get() = entries[(ordinal + 1) % entries.size]

    fun select(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY, name).apply()
        val currentNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val targetNight = when (this) {
            LIGHT -> Configuration.UI_MODE_NIGHT_NO
            DARK, STARRY -> Configuration.UI_MODE_NIGHT_YES
            FLAG -> activity.applicationContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        // 明暗未变时 AppCompat 不会重建窗口，但旗帜底图和卡片仍需重新加载。
        if (currentNight == targetNight) activity.recreate()
    }

    companion object {
        private const val PREFS = "appearance"
        private const val KEY = "palette"
        /**
         * 在页面创建前（super.onCreate 之前）调用：星空主题把配色叠加层套到本页主题上。
         * 对话框、弹窗从页面主题复制，因此会一并带上星空配色。
         */
        fun applyTheme(activity: Activity) {
            if (current(activity) == STARRY) activity.theme.applyStyle(R.style.ThemeOverlay_TgPhotoLy_Starry, true)
        }

        fun current(context: Context): Appearance {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            // 未选择过外观时使用星空。不要覆盖升级前保存的浅色、深色或蓝粉白。
            return entries.firstOrNull { it.name == saved } ?: STARRY
        }
    }
}
