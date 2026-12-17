package com.local.tgphotosync

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged

/**
 * 第二转发方向（高级功能里的独立隐藏页面）：使用独立的 Telegram 机器人令牌与独立接收频道，
 * 配独立开关，可单独勾选转发哪些来源（拍照/截屏/下载/其他）。只有进入高级功能页才能打开，
 * 常规界面不出现、不提示。开启后即使主页暂停也会继续备份，发送记录与通知栏照常显示。
 */
internal class SecondRouteActivity : AppCompatActivity(), PinEditor {
    private lateinit var tokenInput: EditText
    private lateinit var tokenStatus: TextView
    private lateinit var clearButton: Button
    private lateinit var enableSwitch: SwitchCompat
    private lateinit var routeState: TextView
    private lateinit var restartButton: Button
    private lateinit var target: HomeRealtimeTargetControl
    private var tokenSaved = false
    private var updatingSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        // 这里填写第二个机器人令牌：禁止截屏和录屏，最近任务缩略图也不显示内容（思路来自公开库 3 号修改请求）。
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // 不进入高级功能页就打不开本页，也就不会有任何提示。
        if (!AdvancedToolsGate.enabled) {
            finish()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        setContentView(R.layout.activity_second_route)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            findViewById<View>(android.R.id.content).importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnSecondRouteBack, R.id.secondRouteScrollContent)

        tokenInput = findViewById(R.id.etSecondToken)
        tokenStatus = findViewById(R.id.secondTokenStatus)
        clearButton = findViewById(R.id.btnSecondTokenClear)
        enableSwitch = findViewById(R.id.swSecondRouteEnabled)
        routeState = findViewById(R.id.secondRouteState)
        restartButton = findViewById(R.id.btnSecondRouteRestart)

        target = HomeRealtimeTargetControl(
            this, findViewById(R.id.secondRealtimeTargetCard), LiveRouteSlot.SECOND,
            hasUnsavedTokenDraft = ::hasUnsavedTokenDraft, onSaved = ::onRouteSaved
        )
        // 卡片自带的标题位改为「第 2 步」，与第 1、3 步一样把标题放在卡片里。
        findViewById<View>(R.id.secondRealtimeTargetCard).findViewById<TextView>(R.id.liveRouteWindowName)
            .setText(R.string.second_route_step_target)

        tokenInput.doAfterTextChanged {
            renderTokenStatus()
            target.reload()
        }
        findViewById<Button>(R.id.btnSecondTokenSave).setOnClickListener { saveToken() }
        // 键盘上按「完成」直接保存令牌。
        tokenInput.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            saveToken()
            true
        }
        clearButton.setOnClickListener { clearToken() }
        enableSwitch.setOnCheckedChangeListener { _, checked -> if (!updatingSwitch) onToggle(checked) }
        restartButton.setOnClickListener {
            PinAccess.requestEdit(this) {
                if (canStart()) ensureRealtimeSession()
                renderRouteStateSoon()
            }
        }
        refreshPinAccess()
    }

    override fun refreshPinAccess() {
        if (!::target.isInitialized) return
        val editorOpen = PinAccess.mayEdit(this)
        if (!editorOpen) {
            target.cancel()
            tokenInput.text.clear()
        }
        findViewById<View>(R.id.secondTokenEditor).isVisible = editorOpen
        renderRouteLock(LiveRouteSlot.SECOND)
    }

    override fun onResume() {
        super.onResume()
        if (!::target.isInitialized) return
        refreshPinAccess()
        refreshState()
        target.reload()
    }

    override fun onPause() {
        // 未解锁时 onCreate 已直接关闭页面，控件从未创建，这里不能再访问。
        if (::target.isInitialized) target.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        if (::target.isInitialized) target.close()
        super.onDestroy()
    }

    /** 令牌输入框里有尚未保存的内容时，频道核验会先提示「请先保存令牌」。 */
    private fun hasUnsavedTokenDraft(): Boolean = tokenInput.text.toString().isNotBlank()

    private fun refreshState() {
        tokenSaved = ForwardingRoutes.secondBotToken(this).isNotEmpty()
        clearButton.isVisible = tokenSaved
        tokenInput.setHint(if (tokenSaved) R.string.second_route_token_replace_hint else R.string.bot_token_hint)
        updatingSwitch = true
        enableSwitch.isChecked = RealtimeSyncSettings.secondEnabled(this)
        updatingSwitch = false
        renderTokenStatus()
        renderRouteState()
    }

    /** 频道核验或转发内容保存后：开关已开时，配置一旦齐全就立即开始转发。 */
    private fun onRouteSaved() {
        if (RealtimeSyncSettings.secondEnabled(this)) ensureRealtimeSession()
        refreshState()
        renderRouteStateSoon()
    }

    /** 开关下方的一行状态：正在转发，或者还缺哪一步。 */
    private fun renderRouteState() {
        val enabled = RealtimeSyncSettings.secondEnabled(this)
        val active = RealtimeSyncSettings.secondActive(this)
        val running = active && SyncService.realtimeSessionActive
        val (message, tone) = when {
            !enabled -> R.string.second_route_state_off to FieldFeedback.INFO
            !tokenSaved -> R.string.second_route_state_need_token to FieldFeedback.ERROR
            ForwardingRoutes.credentialRejection(this, ForwardingRoutes.secondBotToken(this)) != null ->
                R.string.second_route_token_rejected to FieldFeedback.ERROR
            LiveForwardRoutes.photoSources(this, LiveRouteSlot.SECOND).isEmpty() ->
                R.string.second_route_state_need_sources to FieldFeedback.ERROR
            !active -> R.string.second_route_state_need_target to FieldFeedback.ERROR
            // 后台会话以主机器人令牌为载体运行，主令牌缺失或失效时第二方向也无法启动。
            runCatching { ForwardingRoutes.usableToken(this, ForwardingRoutes.botToken(this)) }.isFailure ->
                R.string.second_route_state_need_main_token to FieldFeedback.ERROR
            running -> R.string.second_route_state_running to FieldFeedback.SUCCESS
            else -> R.string.second_route_state_stopped to FieldFeedback.INFO
        }
        routeState.renderFieldFeedback(getString(message), tone)
        restartButton.isVisible = message == R.string.second_route_state_stopped
    }

    /** 后台服务的启停是异步的，稍后再刷新一次状态行。 */
    private fun renderRouteStateSoon() {
        routeState.postDelayed({ if (!isFinishing && !isDestroyed) renderRouteState() }, 1_500)
    }

    private fun renderTokenStatus() {
        when {
            hasUnsavedTokenDraft() ->
                tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_unsaved), FieldFeedback.INFO)
            tokenSaved ->
                tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_set), FieldFeedback.SUCCESS)
            else ->
                tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_missing), FieldFeedback.INFO)
        }
    }

    private fun saveToken() {
        if (!PinAccess.mayEdit(this)) return
        val value = tokenInput.text.toString().trim()
        if (value.isEmpty()) {
            tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_missing), FieldFeedback.ERROR)
            return
        }
        val validated = runCatching { SyncConfig.validateToken(value) }.getOrNull()
        if (validated == null) {
            tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_invalid), FieldFeedback.ERROR)
            return
        }
        if (!ForwardingRoutes.saveSecondBotToken(this, validated)) {
            tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_save_failed), FieldFeedback.ERROR)
            return
        }
        // 保存后清空输入框，绝不回显明文。
        tokenInput.setText("")
        hideKeyboard()
        // 换了令牌，原来核验过的频道随之失效；若因此无事可做就结束后台会话。
        stopIfIdle()
        refreshState()
        tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_saved), FieldFeedback.SUCCESS)
        target.reload()
    }

    private fun clearToken() {
        if (!PinAccess.mayEdit(this)) return
        if (!ForwardingRoutes.clearSecondBotToken(this)) {
            tokenStatus.renderFieldFeedback(getString(R.string.second_route_token_save_failed), FieldFeedback.ERROR)
            return
        }
        // 没有独立令牌窗口 2 无法工作，顺手关闭开关。
        RealtimeSyncSettings.setSecondEnabled(this, false)
        stopIfIdle()
        tokenInput.setText("")
        refreshState()
        target.reload()
    }

    private fun onToggle(checked: Boolean) {
        if (checked && !PinAccess.mayEdit(this)) {
            restoreSwitch(false)
            PinAccess.requestEdit(this) { enableSwitch.isChecked = true }
            return
        }
        if (checked && !canStart()) {
            restoreSwitch(false)
            return
        }
        if (!RealtimeSyncSettings.setSecondEnabled(this, checked)) {
            toast(R.string.second_route_switch_failed)
            restoreSwitch(!checked)
            return
        }
        if (checked) ensureRealtimeSession() else stopIfIdle()
        renderRouteState()
        renderRouteStateSoon()
    }

    private fun canStart(): Boolean {
        if (ForwardingRoutes.secondBotToken(this).isEmpty()) {
            toast(R.string.second_route_need_token)
            return false
        }
        if (!SyncContinuity.canShowSyncNotification(this)) {
            toast(R.string.second_route_need_notification)
            return false
        }
        if (!MainActivity.hasFullMediaAccess(this)) {
            toast(R.string.second_route_need_media)
            return false
        }
        return true
    }

    /**
     * 配置齐全时确保后台实时会话在运行。主页没有在实时同步时，先把窗口 1 记为未开启，
     * 免得为窗口 2 启动会话时把主页的窗口 1 一起带起来。
     */
    private fun ensureRealtimeSession() {
        if (!RealtimeSyncSettings.secondActive(this)) return
        if (SyncService.realtimeSessionActive) {
            SyncService.requestRescan()
            return
        }
        if (!RealtimeSyncSettings.setEnabled(this, false)) {
            toast(R.string.second_route_switch_failed)
            return
        }
        if (!SyncContinuity.canShowSyncNotification(this) || !MainActivity.hasFullMediaAccess(this)) return
        try {
            ContextCompat.startForegroundService(
                this, Intent(this, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME)
            )
        } catch (_: IllegalStateException) {
            toast(R.string.sync_start_unavailable)
        }
    }

    /** 第二方向已无事可做、主页的窗口 1 也没在转发时，结束实时会话（正在进行的历史补传不受影响）。 */
    private fun stopIfIdle() {
        if (SyncService.realtimeSessionActive && !RealtimeSyncSettings.load(this).enabled &&
            !RealtimeSyncSettings.secondActive(this)) {
            SyncService.pauseRealtime(this)
        }
    }

    private fun restoreSwitch(value: Boolean) {
        updatingSwitch = true
        enableSwitch.isChecked = value
        updatingSwitch = false
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(tokenInput.windowToken, 0)
        tokenInput.clearFocus()
    }

    private fun toast(@StringRes resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()

    companion object {
        fun intent(context: Context) = Intent(context, SecondRouteActivity::class.java)
    }
}
