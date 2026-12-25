package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

class TgPhotoLyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Appearance.initialize(this)
        PinAccess.install(this)
        RuntimeText.init(this)
        AppLanguage.restore(this)
        SplitArchive.load(this)
        AppCompatDelegate.setDefaultNightMode(Appearance.current(this).nightMode)
        val started = System.currentTimeMillis()
        Thread({
            // 发送途中被系统结束时留下的分卷暂存。只删本次启动前的，不影响正在写的。
            cacheDir.listFiles { file -> file.name.startsWith("split-") && file.name.endsWith(".part") && file.lastModified() < started }
                ?.forEach { it.delete() }
            releaseRetiredFolderAccess(this)
            removeRetiredProviderSettings(this)
        }, "retired-settings-cleanup").start()
    }
}

internal enum class Appearance(@StringRes val label: Int, val nightMode: Int, @DrawableRes val icon: Int) {
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_light),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_dark),
    /** 蓝粉白始终是明亮底色。跟随系统夜间模式会让它和深色难以区分。 */
    FLAG(R.string.theme_flag, AppCompatDelegate.MODE_NIGHT_NO, R.drawable.ic_theme_palette),

    /** 深蓝星空发光风格：始终使用夜间配色，再叠加 ThemeOverlay.TgPhotoLy.Starry。 */
    STARRY(R.string.theme_starry, AppCompatDelegate.MODE_NIGHT_YES, R.drawable.ic_theme_starry);

    val next: Appearance get() = entries[(ordinal + 1) % entries.size]

    fun select(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY, name).apply()
        val currentNight = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val targetNight = when (this) {
            LIGHT, FLAG -> Configuration.UI_MODE_NIGHT_NO
            DARK, STARRY -> Configuration.UI_MODE_NIGHT_YES
        }
        rememberLaunchLook(activity)
        AppCompatDelegate.setDefaultNightMode(nightMode)
        // 明暗未变时 AppCompat 不会重建窗口，配色和卡片仍需重新加载。
        if (currentNight == targetNight) activity.recreate()
    }

    /** 系统在应用启动前就画启动画面。提前告诉系统所选外观的底色，深色和星空启动时不再闪白。Android 12 起支持。 */
    fun rememberLaunchLook(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        activity.splashScreen.setSplashScreenTheme(when (this) {
            LIGHT -> R.style.Theme_TgPhotoLy_Launch_Paper
            DARK -> R.style.Theme_TgPhotoLy_Launch_Darkroom
            FLAG -> R.style.Theme_TgPhotoLy_Launch_Soda
            STARRY -> R.style.Theme_TgPhotoLy_Launch_Starry
        })
    }

    companion object {
        private const val PREFS = "appearance"
        private const val KEY = "palette"
        private const val STARRY_INITIALIZED = "starry_initialized"

        /** 此次升级和全新安装均从星空开始。标记不与版本号绑定，后续升级保留用户的选择。 */
        fun initialize(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(STARRY_INITIALIZED, false)) return
            prefs.edit().putString(KEY, STARRY.name).putBoolean(STARRY_INITIALIZED, true).apply()
        }

        /**
         * 在页面创建前（super.onCreate 之前）调用：把所选主题的配色、圆角和标题字体套到本页主题上。
         * 对话框、弹窗从页面主题复制，因此会一并带上。
         */
        fun applyTheme(activity: Activity) {
            activity.theme.applyStyle(when (current(activity)) {
                LIGHT -> R.style.ThemeOverlay_TgPhotoLy_Paper
                DARK -> R.style.ThemeOverlay_TgPhotoLy_Darkroom
                FLAG -> R.style.ThemeOverlay_TgPhotoLy_Soda
                STARRY -> R.style.ThemeOverlay_TgPhotoLy_Starry
            }, true)
        }

        fun current(context: Context): Appearance {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            return entries.firstOrNull { it.name == saved } ?: STARRY
        }
    }
}
