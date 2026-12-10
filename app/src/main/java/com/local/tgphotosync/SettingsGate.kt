package com.local.tgphotosync

import android.app.Activity
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible

/**
 * 设置区访问闸门：首次进入时创建密码，之后每次进入都要校验，密码错误即拒绝访问。
 * 校验通过后本次进程内可继续在设置区翻页，离开设置区（或离开应用）后重新上锁。
 */
internal object SettingsGate {
    private enum class Mode { CREATE, VERIFY, CHANGE }

    /** 连续输错达到次数后关闭对话框，需要重新发起才能再试。 */
    private const val MAX_ATTEMPTS = 5

    /** 当前显示的密码对话框，避免重复点击叠出多个窗口。 */
    private var activeDialog: AlertDialog? = null

    /** 设置相关页面 / 独立 Activity 的入口校验；被拒绝时结束页面。 */
    fun guardActivity(activity: Activity) {
        if (SettingsPasscode.bypassForTests) {
            SettingsPasscode.unlocked = true
            return
        }
        if (SettingsPasscode.unlocked) return
        if (activeDialog?.isShowing == true) {
            // 已有密码窗口在等待输入时，不额外放行其他受保护页面。
            activity.finish()
            return
        }
        require(activity, onUnlocked = {}, onDenied = { activity.finish() })
    }

    /** 从后台回到受保护页面时重新校验；应用内正常返回不会触发。 */
    fun guardOnResume(activity: Activity) {
        if (SettingsPasscode.bypassForTests || SettingsPasscode.unlocked) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (!SettingsPasscode.hasPasscode(activity)) return
        if (activeDialog?.isShowing == true) return
        require(activity, onUnlocked = {}, onDenied = { activity.finish() })
    }

    fun require(activity: Activity, onUnlocked: () -> Unit, onDenied: (() -> Unit)? = null) {
        if (SettingsPasscode.bypassForTests) {
            SettingsPasscode.unlocked = true
            onUnlocked()
            return
        }
        if (SettingsPasscode.unlocked) {
            onUnlocked()
            return
        }
        if (SettingsPasscode.hasPasscode(activity)) show(activity, Mode.VERIFY, onUnlocked, onDenied)
        else show(activity, Mode.CREATE, onUnlocked, onDenied)
    }

    fun change(activity: Activity, onChanged: () -> Unit) {
        if (SettingsPasscode.bypassForTests) {
            onChanged()
            return
        }
        if (!SettingsPasscode.hasPasscode(activity)) show(activity, Mode.CREATE, onChanged, null)
        else show(activity, Mode.CHANGE, onChanged, null)
    }

    private fun show(activity: Activity, mode: Mode, onSuccess: () -> Unit, onDenied: (() -> Unit)?) {
        if (activeDialog?.isShowing == true) return
        if (activity.isFinishing || activity.isDestroyed) {
            onDenied?.invoke()
            return
        }
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_passcode, null)
        val help = view.findViewById<TextView>(R.id.passcodeHelp)
        val current = view.findViewById<EditText>(R.id.passcodeCurrent)
        val input = view.findViewById<EditText>(R.id.passcodeInput)
        val confirm = view.findViewById<EditText>(R.id.passcodeConfirm)
        val error = view.findViewById<TextView>(R.id.passcodeError)

        help.setText(when (mode) {
            Mode.CREATE -> R.string.guard_passcode_create_help
            Mode.VERIFY -> R.string.guard_passcode_verify_help
            Mode.CHANGE -> R.string.guard_passcode_change_help
        })
        current.isVisible = mode == Mode.CHANGE
        confirm.isVisible = mode != Mode.VERIFY
        input.setHint(if (mode == Mode.VERIFY) R.string.guard_passcode_entry else R.string.guard_passcode_new)
        input.setImeOptions(
            if (mode == Mode.VERIFY) android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            else android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        )

        fun fail(message: Int) {
            error.setText(message)
            error.isVisible = true
        }

        fun failText(message: String) {
            error.text = message
            error.isVisible = true
        }

        fun accept() {
            SettingsPasscode.unlocked = true
            val notice = if (mode == Mode.CHANGE) R.string.guard_passcode_changed else R.string.guard_passcode_saved
            if (mode != Mode.VERIFY) {
                Toast.makeText(activity, activity.getString(notice), Toast.LENGTH_SHORT).show()
            }
            onSuccess()
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(when (mode) {
                Mode.CREATE -> R.string.guard_passcode_create_title
                Mode.VERIFY -> R.string.guard_passcode_verify_title
                Mode.CHANGE -> R.string.guard_passcode_change_title
            })
            .setView(view)
            .setPositiveButton(R.string.guard_passcode_confirm_action, null)
            .setNegativeButton(R.string.cancel_action) { _, _ -> onDenied?.invoke() }
            .setOnCancelListener { onDenied?.invoke() }
            .create()

        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            var failures = 0
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                error.isVisible = false
                val passcode = input.text.toString()
                when (mode) {
                    Mode.CREATE, Mode.CHANGE -> {
                        if (mode == Mode.CHANGE && !SettingsPasscode.verify(activity, current.text.toString())) {
                            fail(R.string.guard_passcode_wrong)
                            return@setOnClickListener
                        }
                        if (passcode.length < SettingsPasscode.MIN_LENGTH) {
                            failText(activity.getString(R.string.guard_passcode_too_short, SettingsPasscode.MIN_LENGTH))
                            return@setOnClickListener
                        }
                        if (passcode.length > SettingsPasscode.MAX_LENGTH) {
                            failText(activity.getString(R.string.guard_passcode_too_long, SettingsPasscode.MAX_LENGTH))
                            return@setOnClickListener
                        }
                        if (passcode != confirm.text.toString()) {
                            fail(R.string.guard_passcode_mismatch)
                            return@setOnClickListener
                        }
                        if (!SettingsPasscode.setPasscode(activity, passcode)) {
                            failText(activity.getString(R.string.guard_passcode_too_long, SettingsPasscode.MAX_LENGTH))
                            return@setOnClickListener
                        }
                        dialog.dismiss()
                        accept()
                    }
                    Mode.VERIFY -> {
                        if (SettingsPasscode.verify(activity, passcode)) {
                            dialog.dismiss()
                            accept()
                        } else {
                            failures++
                            input.setText("")
                            if (failures >= MAX_ATTEMPTS) {
                                dialog.dismiss()
                                Toast.makeText(activity, activity.getString(R.string.guard_passcode_wrong),
                                    Toast.LENGTH_LONG).show()
                                onDenied?.invoke()
                            } else {
                                fail(R.string.guard_passcode_wrong)
                                input.requestFocus()
                            }
                        }
                    }
                }
            }
        }
        activeDialog = dialog
        dialog.show()
        input.requestFocus()
    }
}
