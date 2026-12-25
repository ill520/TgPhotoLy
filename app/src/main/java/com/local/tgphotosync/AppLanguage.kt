package com.local.tgphotosync

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * 界面语言：跟随系统、简体中文、英文。
 * 中文手机（含繁体、香港、台湾地区设置）显示 values-zh 里的简体中文，其他语言显示 values 里的英文。
 * Android 13 起「应用语言」由系统保存，也能在系统设置里改；Android 8～12 由本应用自己保存，
 * 启动时交给 AppCompat，后台服务和通知再用 [localized] 取得同一语言的上下文。
 */
internal enum class AppLanguage(val tag: String, @StringRes val label: Int) {
    SYSTEM("", R.string.language_system),
    CHINESE("zh-CN", R.string.language_chinese),
    ENGLISH("en", R.string.language_english);

    companion object {
        private const val PREFS = "app_language"
        private const val KEY = "tag"

        fun current(context: Context): AppLanguage = fromTag(savedTag(context))

        fun fromTag(tag: String): AppLanguage = when {
            tag.isBlank() -> SYSTEM
            tag.startsWith("zh", ignoreCase = true) -> CHINESE
            else -> ENGLISH
        }

        /** 切换语言：已打开的页面会由 AppCompat 自动重建。 */
        fun select(context: Context, language: AppLanguage) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, language.tag).commit()
            RuntimeText.reset()
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language.tag))
        }

        /** Android 12 及以下：进程启动时恢复上次选择的语言。Android 13 起系统自己恢复，这里不重复设置。 */
        fun restore(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val tag = savedTag(context)
            if (tag.isNotBlank()) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }

        /**
         * 后台服务、通知等不经过 AppCompat 页面的地方用它取文字。
         * Android 13 起系统已把应用语言用到整个进程，直接返回原上下文。
         */
        fun localized(base: Context): Context {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return base
            val tag = savedTag(base)
            if (tag.isBlank()) return base
            val config = Configuration(base.resources.configuration)
            config.setLocales(LocaleList.forLanguageTags(tag))
            return base.createConfigurationContext(config)
        }

        /** 当前界面是否显示中文。不是中文时，代码里写死的中文提示要在显示前翻译。 */
        fun showsChinese(context: Context): Boolean {
            // Android 12 及以下的 Application 不随应用内语言改变。直接读选择，避免每条提示都创建新上下文。
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val language = current(context)
                if (language != SYSTEM) return language == CHINESE
            }
            return context.resources.configuration.locales[0].language == "zh"
        }

        private fun savedTag(context: Context): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // 直接问系统：AppCompat 在还没有打开任何页面时（后台服务、通知）读不到应用语言。
                context.getSystemService(LocaleManager::class.java)?.applicationLocales?.toLanguageTags().orEmpty()
            } else {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "").orEmpty()
            }
    }
}
