package com.local.tgphotosync

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

/** 装饰动画的共用时钟。省电、熄屏、窗口失焦、页面不可见或系统关闭动画时停下，保留静止画面。 */
internal abstract class AmbientView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val power = context.getSystemService(PowerManager::class.java)
    private var lastFrame = 0L
    private var durationScale = 1f
    protected var playing = false
        private set

    /** 两帧间隔。背景移动缓慢，不需要跟满屏幕刷新率。 */
    protected open val frameDelay: Long get() = 60L

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** [seconds] 是距上一帧的时长，已按系统动画速度换算。 */
    protected abstract fun advance(seconds: Float)

    private val frame = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            advance((now - lastFrame).coerceAtMost(250L) / (1000f * durationScale))
            lastFrame = now
            invalidate()
            postOnAnimationDelayed(this, frameDelay)
        }
    }
    private val motionSetting = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = updateMotion()
    }
    private val powerState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateMotion()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, motionSetting)
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(context, powerState, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        updateMotion()
    }

    override fun onDetachedFromWindow() {
        context.contentResolver.unregisterContentObserver(motionSetting)
        context.unregisterReceiver(powerState)
        playing = false
        removeCallbacks(frame)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateMotion()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotion()
    }

    private fun updateMotion() {
        if (!isAttachedToWindow) return
        durationScale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val play = durationScale > 0 && ValueAnimator.areAnimatorsEnabled() && isShown &&
            windowVisibility == VISIBLE && hasWindowFocus() && power.isInteractive && !power.isPowerSaveMode
        if (play == playing) return
        playing = play
        if (play) {
            lastFrame = SystemClock.uptimeMillis()
            postOnAnimation(frame)
        } else {
            removeCallbacks(frame)
            onMotionStopped()
        }
    }

    protected open fun onMotionStopped() = Unit
}
