package com.local.tgphotosync

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

internal fun bindLiveRouteSettings(
    activity: AppCompatActivity,
    root: View,
    hasUnsavedTokenDraft: () -> Boolean = { false },
    onSaved: () -> Unit
): Map<LiveRouteSlot, HomeRealtimeTargetControl> {
    // 窗口 2（第二转发方向）已移入高级功能页，常规页面只绑定窗口 1。
    return mapOf(
        LiveRouteSlot.FIRST to HomeRealtimeTargetControl(activity, root.findViewById(R.id.realtimeTargetCard),
            LiveRouteSlot.FIRST, hasUnsavedTokenDraft, onSaved)
    )
}

internal class RealtimeSettingsActivity : AppCompatActivity(), PinEditor {
    private lateinit var routes: Map<LiveRouteSlot, HomeRealtimeTargetControl>

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        setContentView(R.layout.activity_realtime_settings)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnRealtimeBack, R.id.realtimeScrollContent)
        routes = bindLiveRouteSettings(this, findViewById(R.id.realtimeRouteCards)) {
            routes.values.forEach { it.reload() }
        }
        refreshPinAccess()
    }

    override fun refreshPinAccess() {
        if (!::routes.isInitialized) return
        if (!PinAccess.mayEdit(this)) routes.values.forEach { it.cancel() }
        renderRouteLock()
    }

    override fun onResume() {
        super.onResume()
        refreshPinAccess()
        routes.values.forEach { it.reload() }
    }

    override fun onPause() {
        routes.values.forEach { it.cancel() }
        super.onPause()
    }

    override fun onDestroy() {
        routes.values.forEach { it.close() }
        super.onDestroy()
    }
}
