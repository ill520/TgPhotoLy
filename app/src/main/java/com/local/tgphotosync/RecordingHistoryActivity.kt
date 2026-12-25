package com.local.tgphotosync

import android.app.Activity
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged

/** 只在用户留在本页且明确点开始时补传。保存的目标每次进入都要重新核验。 */
internal class RecordingHistoryActivity : AppCompatActivity(), PinEditor {
    private val settings by lazy { getSharedPreferences("recording_history_route", MODE_PRIVATE) }
    private val token by lazy { findViewById<EditText>(R.id.etHistoryRecordingToken) }
    private val target by lazy { findViewById<EditText>(R.id.etHistoryRecordingTarget) }
    private val verify by lazy { findViewById<Button>(R.id.btnHistoryRecordingVerify) }
    private val start by lazy { findViewById<Button>(R.id.btnHistoryRecordingStart) }
    private val cancel by lazy { findViewById<Button>(R.id.btnHistoryRecordingCancel) }
    private val clear by lazy { findViewById<Button>(R.id.btnHistoryRecordingClear) }
    private val choose by lazy { findViewById<Button>(R.id.btnHistoryRecordingFolder) }
    private val status by lazy { findViewById<TextView>(R.id.historyRecordingStatus) }
    private var pendingFolder: Uri? = null
    private var check: Thread? = null
    private var verified: Destination? = null
    private var running = false

    private class Destination(val token: String, val id: String, val folder: Uri)

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pendingFolder = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }
        if (pendingFolder == null) errorMessage(R.string.recording_access_cancelled)
        refreshPinAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_recording_history)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.btnHistoryRecordingBack, R.id.historyRecordingContent)
        findViewById<Button>(R.id.btnHistoryRecordingUnlock).setOnClickListener { PinAccess.requestEdit(this) }
        choose.setOnClickListener {
            if (!PinAccess.mayEdit(this)) return@setOnClickListener
            try {
                picker.launch(RecordingAccess.pickerIntent())
            } catch (_: ActivityNotFoundException) {
                errorMessage(R.string.recording_access_picker_missing)
            }
        }
        token.doAfterTextChanged { invalidateCheck() }
        target.doAfterTextChanged { invalidateCheck() }
        clear.setOnClickListener {
            if (!PinAccess.mayEdit(this) || running || check != null) return@setOnClickListener
            invalidateCheck()
            if (!settings.edit().clear().commit()) errorMessage(R.string.second_route_token_save_failed)
            else resetInputs()
        }
        verify.setOnClickListener { verifyDestination() }
        start.setOnClickListener { startHistory() }
        cancel.setOnClickListener {
            stopWork()
            status.renderFieldFeedback(getString(R.string.recording_history_cancelled))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPinAccess()
    }

    override fun onPause() {
        stopWork()
        super.onPause()
    }

    override fun refreshPinAccess() {
        val open = PinAccess.mayEdit(this)
        findViewById<View>(R.id.historyRecordingEditor).isVisible = open
        findViewById<View>(R.id.btnHistoryRecordingUnlock).isVisible = !open
        if (!open) {
            stopWork()
            token.text.clear()
            target.text.clear()
            return
        }
        // 从系统选择器返回时密码锁可能已生效，等用户解锁后才保存，只取读取授权。
        val previous = RecordingAccess.folder(this)
        pendingFolder?.let { tree ->
            pendingFolder = null
            if (RecordingAccess.state(this) != RecordingAccessState.READY) {
                if (!RecordingHistory.allowed(tree)) errorMessage(R.string.recording_history_need_folder)
                else if (previous != null && tree != previous) errorMessage(R.string.recording_history_wrong_folder)
                else RecordingAccess.save(this, tree)?.let { status.renderFieldFeedback(it, FieldFeedback.ERROR) }
            }
        }
        val ready = RecordingHistory.ready(this)
        val folder = RecordingAccess.folder(this)
        val supported = folder == null || RecordingHistory.allowed(folder)
        findViewById<TextView>(R.id.historyRecordingFolder).text = when {
            ready -> getString(R.string.recording_history_folder, RecordingAccess.label(folder))
            !supported -> getString(R.string.recording_history_wrong_folder)
            folder != null -> getString(R.string.recording_history_restore, RecordingAccess.label(folder))
            else -> getString(R.string.recording_history_need_folder)
        }
        choose.isVisible = !ready && supported
        verify.isEnabled = ready
        renderSaved()
        renderActions()
    }

    private fun renderSaved() {
        val id = settings.getString("target", null)
        clear.isVisible = id != null || settings.contains("token")
        token.setHint(if (settings.contains("token")) R.string.second_route_token_replace_hint else R.string.bot_token_hint)
        target.hint = if (id == null) getString(R.string.home_target_hint)
            else getString(R.string.recording_history_use_saved, forwardingTargetLabel(id, id))
    }

    private fun resetInputs() {
        token.text.clear()
        target.text.clear()
        renderSaved()
    }

    private fun invalidateCheck() {
        verified = null
        start.isVisible = false
        status.renderFieldFeedback(null)
    }

    private fun renderActions() {
        val busy = check != null || running
        token.isEnabled = !busy
        target.isEnabled = !busy
        clear.isEnabled = !busy
        verify.isVisible = !busy
        start.isVisible = !busy && verified != null
        cancel.isVisible = busy
        cancel.setText(if (check != null) R.string.realtime_cancel_check else R.string.cancel_action)
    }

    private fun verifyDestination() {
        if (!PinAccess.mayEdit(this) || running || check != null) return
        invalidateCheck()
        val folder = RecordingAccess.folder(this)?.takeIf { RecordingHistory.ready(this) }
            ?: return errorMessage(R.string.recording_history_need_folder)
        val raw = token.text.toString().trim()
        val saved = settings.getString("token", null)
        if (raw.isEmpty() && saved.isNullOrEmpty()) return errorMessage(R.string.second_route_token_missing)
        val address = normalizeHomeRealtimeTarget(target.text.toString().trim().ifEmpty {
            settings.getString("target", null).orEmpty()
        }) ?: return errorMessage(R.string.home_target_invalid)
        status.renderFieldFeedback(getString(R.string.realtime_checking))
        val worker = Thread({
            try {
                val value = raw.ifEmpty {
                    val opened = BotTokenVault.openDetailed(saved?.takeIf(BotTokenVault::isSealed))
                    (opened as? BotTokenVault.OpenResult.Plain)?.value ?: throw BotTokenVault.VaultUnavailable()
                }
                val credential = SyncConfig.validateToken(value)
                val encrypted = if (raw.isEmpty()) saved else BotTokenVault.seal(credential)
                val result = checkHomeRealtimeTarget(applicationContext, credential, address) {
                    Thread.currentThread().isInterrupted
                }
                completeCheck {
                    when (result) {
                        is RealtimeTargetCheckResult.Rejected -> status.renderFieldFeedback(result.reason, FieldFeedback.ERROR)
                        is RealtimeTargetCheckResult.Verified -> {
                            val id = result.target.chatId.toString()
                            if (RecordingAccess.folder(this) != folder || !RecordingHistory.ready(this)) {
                                errorMessage(R.string.recording_history_busy)
                            } else if (!settings.edit().putString("token", encrypted).putString("target", id).commit()) {
                                errorMessage(R.string.second_route_token_save_failed)
                            } else {
                                resetInputs()
                                verified = Destination(credential, id, folder)
                                status.renderFieldFeedback(getString(R.string.recording_history_verified,
                                    forwardingTargetDetails(result.target)), FieldFeedback.SUCCESS)
                            }
                        }
                    }
                }
            } catch (_: BotTokenVault.VaultUnavailable) {
                completeCheck { errorMessage(R.string.recording_history_unavailable) }
            } catch (_: IllegalArgumentException) {
                completeCheck { errorMessage(R.string.second_route_token_invalid) }
            } catch (_: RuntimeException) {
                completeCheck { errorMessage(R.string.recording_history_check_failed) }
            }
        }, "TgPhotoLy-history-check")
        check = worker
        renderActions()
        worker.start()
    }

    private fun completeCheck(showResult: () -> Unit) {
        val worker = Thread.currentThread()
        runOnUiThread {
            if (check !== worker || isFinishing || isDestroyed || !PinAccess.mayEdit(this)) return@runOnUiThread
            check = null
            showResult()
            renderActions()
        }
    }

    private fun startHistory() {
        val route = verified ?: return
        if (!PinAccess.mayEdit(this) || running || check != null) return
        if (RecordsMoveJob.busy) return errorMessage(R.string.records_move_sync_waiting)
        verified = null
        running = route.folder == RecordingAccess.folder(this) && RecordingHistory.ready(this) &&
            RecordingHistory.start(applicationContext, route.token, route.id)
        if (running) progress.run() else {
            refreshPinAccess()
            errorMessage(R.string.recording_history_busy)
        }
    }

    private val progress = object : Runnable {
        override fun run() {
            if (!running) return
            running = RecordingHistory.active
            status.renderFieldFeedback(RecordingHistory.status)
            renderActions()
            if (running) status.postDelayed(this, 500L)
        }
    }

    private fun stopWork() {
        check?.interrupt()
        check = null
        status.removeCallbacks(progress)
        if (running) RecordingHistory.stop()
        running = false
        invalidateCheck()
        renderActions()
    }

    private fun errorMessage(message: Int) = status.renderFieldFeedback(getString(message), FieldFeedback.ERROR)
}
