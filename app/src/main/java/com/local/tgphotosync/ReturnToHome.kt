package com.local.tgphotosync

import android.app.Activity
import android.content.Intent
import android.view.View
import android.widget.Button
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatActivity

internal fun AppCompatActivity.bindPageNavigation(@IdRes backButton: Int, @IdRes scrollContent: Int) {
    findViewById<Button>(backButton).apply {
        setText(R.string.nav_return_up)
        setOnClickListener {
            if (isTaskRoot) returnToHome() else onBackPressedDispatcher.onBackPressed()
        }
    }
    // 独立页面只保留顶部「返回」：与主界面的底部导航配合，不再叠一个悬浮按钮。
    GlassWindowHelper.applyScrollInsets(
        findViewById<View>(scrollContent),
        floatingClearance = resources.getDimensionPixelSize(R.dimen.ui_space_16)
    )
}

internal fun Activity.returnToHome() {
    startActivity(
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_HOME, true)
    )
    finish()
}
