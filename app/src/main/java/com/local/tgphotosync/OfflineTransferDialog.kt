package com.local.tgphotosync

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import java.util.UUID
import java.util.concurrent.Executors

/** 不通过 Intent、Bundle 或临时文件传递令牌。导入只能生成待核对的草稿。 */
internal class OfflineTransferDialog(
    private val host: AppCompatActivity,
    private val available: () -> Boolean,
    private val source: () -> BotDraft,
    private val fill: (BotDraft) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private var session: Session? = null
    private var unlocking = false
    private var exportAfterDeviceUnlock = false
    private val unlock = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!unlocking) return@registerForActivityResult
        unlocking = false
        exportAfterDeviceUnlock = it.resultCode == Activity.RESULT_OK
        host.window.decorView.post { resumeExport() }
    }
    private val cameraPermission = host.registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val current = session ?: return@registerForActivityResult
        if (current.awaitingCamera) {
            current.awaitingCamera = false
            if (it) current.startCamera() else current.error(R.string.transfer_camera)
        }
    }

    private fun toast(id: Int) = Toast.makeText(host, id, Toast.LENGTH_LONG).show()

    @Suppress("DEPRECATION") // 支持 Android 8 起的系统锁屏验证，无第三方认证组件。
    fun export() {
        if (session != null || unlocking) return
        if (!available()) return toast(R.string.transfer_ready)
        val lock = host.getSystemService(KeyguardManager::class.java)
        if (!lock.isDeviceSecure) return showExport()
        val intent = lock.createConfirmDeviceCredentialIntent(
            host.getString(R.string.transfer_export), host.getString(R.string.transfer_confirm_unlock)
        ) ?: return toast(R.string.transfer_unlock_error)
        unlocking = true
        try {
            unlock.launch(intent)
        } catch (_: RuntimeException) {
            unlocking = false
            toast(R.string.transfer_unlock_error)
        }
    }

    // Android's device credential screen may have put the app in the background.
    // Its result is not a substitute for either local PIN.
    fun resumeExport() {
        if (!exportAfterDeviceUnlock || !PinAccess.appOpen || host.isFinishing || host.isDestroyed) return
        exportAfterDeviceUnlock = false
        PinAccess.requestEdit(host) { showExport() }
    }

    private fun showExport() {
        if (!available()) return toast(R.string.transfer_ready)
        val current = try { source() } catch (_: IllegalArgumentException) {
            return toast(R.string.transfer_missing)
        }
        session = Session(current).also { it.open() }
    }

    fun restore() {
        if (!available()) return toast(R.string.transfer_ready)
        if (session == null && !unlocking) session = Session(null).also { it.open() }
    }

    fun pauseCamera() { session?.stopCamera() }
    fun dismiss() { session?.dialog?.dismiss() }
    fun close() {
        dismiss()
        worker.shutdownNow()
    }

    private inner class Session(val outgoing: BotDraft?) {
        private val root = View.inflate(host, R.layout.dialog_bot_transfer, null)
        private val details = root.findViewById<TextView>(R.id.transferDetails)
        private val hint = root.findViewById<TextView>(R.id.transferHint)
        private val problem = root.findViewById<TextView>(R.id.transferError)
        private val lock = root.findViewById<CheckBox>(R.id.transferLock)
        private val input = root.findViewById<EditText>(R.id.transferInput)
        private val password = root.findViewById<EditText>(R.id.transferPassword)
        private val again = root.findViewById<EditText>(R.id.transferRepeat)
        private val scan = root.findViewById<Button>(R.id.transferScan)
        private val progress = root.findViewById<View>(R.id.transferProgress)
        private val action = root.findViewById<Button>(R.id.transferAction)
        private val qr = root.findViewById<ImageView>(R.id.transferQr)
        private val result = root.findViewById<TextView>(R.id.transferResult)
        private val cameraBox = root.findViewById<FrameLayout>(R.id.transferCamera)
        private var camera: BarcodeView? = null
        var awaitingCamera = false
        private val exporting = outgoing != null
        val dialog: AlertDialog = AlertDialog.Builder(host)
            .setTitle(if (exporting) R.string.transfer_export else R.string.transfer_import)
            .setView(root).create()

        private fun summary(draft: BotDraft) = host.getString(
            R.string.transfer_preview, draft.token.substringBefore(':'),
            host.forwardingTargetLabel(draft.address, draft.address)
        )

        fun open() {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            root.isSaveFromParentEnabled = false
            // 多留一位让超长内容明确报错，避免把截断的口令当成正确输入。
            input.filters = arrayOf(InputFilter.LengthFilter(OfflineBotTransfer.MAX_CODE + 1))
            for (field in listOf(password, again)) {
                field.filters = arrayOf(InputFilter.LengthFilter(OfflineBotTransfer.MAX_PASSWORD + 1))
            }
            details.text = outgoing?.let(::summary) ?: host.getString(R.string.transfer_scope)
            lock.isVisible = exporting
            scan.isVisible = !exporting
            input.isVisible = !exporting
            action.setText(if (exporting) R.string.transfer_export else R.string.transfer_check)
            root.findViewById<Button>(R.id.transferClose).setOnClickListener { dialog.dismiss() }
            lock.setOnCheckedChangeListener { _, _ -> updateForm() }
            input.doAfterTextChanged { if (input.isVisible) updateForm() }
            updateForm()
            scan.setOnClickListener {
                if (camera != null) stopCamera()
                else if (!awaitingCamera) {
                    awaitingCamera = true
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }
            }
            action.filterTouchesWhenObscured = true
            action.setOnClickListener { process() }
            dialog.setOnDismissListener {
                stopCamera()
                if (session === this) session = null
                input.isVisible = false
                listOf(password, again, input).forEach { it.text.clear() }
                result.text = ""
                qr.setImageDrawable(null)
            }
            dialog.show()
        }

        private fun updateForm() {
            problem.isVisible = false
            val protected = if (exporting) lock.isChecked else OfflineBotTransfer.needsPassword(input.text.toString().trim())
            password.isVisible = protected
            again.isVisible = protected && exporting
            if (!protected) {
                password.text.clear()
                again.text.clear()
            }
            hint.isVisible = exporting || input.text.isNotEmpty()
            hint.setText(if (protected) R.string.transfer_info else R.string.transfer_warning)
            hint.setTextColor(host.getColorStateList(if (protected) R.color.app_ink_soft else R.color.app_danger))
        }

        fun error(id: Int) {
            problem.setText(id)
            problem.isVisible = true
        }

        private fun busy(value: Boolean) {
            progress.isVisible = value
            for (field in listOf(input, password, again, lock, action, scan)) field.isEnabled = !value
        }

        private fun process() {
            if (progress.isVisible) return
            if (!available()) return error(R.string.transfer_ready)
            stopCamera()
            if (password.isVisible && (password.length() !in OfflineBotTransfer.MIN_PASSWORD..OfflineBotTransfer.MAX_PASSWORD ||
                    password.text.isBlank())) return error(R.string.transfer_bad_pw)
            if (again.isVisible && !TextUtils.equals(password.text, again.text)) return error(R.string.transfer_mismatch)
            if (!exporting && input.length() > OfflineBotTransfer.MAX_CODE) return error(R.string.transfer_invalid)
            val code = input.text.toString().trim()
            val secret = if (password.isVisible) CharArray(password.length()).also {
                password.text.getChars(0, it.size, it, 0)
            } else null
            busy(true)
            problem.isVisible = false
            worker.execute {
                val outcome: () -> Unit = try {
                    if (outgoing != null) {
                        val text = OfflineBotTransfer.encode(outgoing, secret)
                        val image = verifiedTransferQr(text)
                        ({ display(text, image) })
                    } else {
                        val incoming = OfflineBotTransfer.decode(code, secret)
                        ({ preview(incoming) })
                    }
                } catch (_: Exception) {
                    { -> error(if (exporting) R.string.transfer_problem else R.string.transfer_invalid) }
                } finally {
                    secret?.fill('\u0000')
                }
                host.runOnUiThread {
                    if (session !== this || !dialog.isShowing || host.isDestroyed) return@runOnUiThread
                    busy(false)
                    if (!available()) error(R.string.transfer_ready) else outcome()
                }
            }
        }

        private fun finishForm() {
            for (field in listOf(input, password, again, scan, lock)) field.isVisible = false
            input.text.clear()
            password.text.clear()
            again.text.clear()
            hint.isVisible = true
            root.scrollTo(0, 0)
        }

        private fun display(text: String, image: Bitmap?) {
            finishForm()
            hint.setText(if (lock.isChecked) R.string.transfer_qr else R.string.transfer_warning)
            hint.isVisible = image != null || !lock.isChecked
            qr.setImageBitmap(image)
            qr.isVisible = image != null
            if (image == null) error(R.string.transfer_qr_unavailable)
            result.text = text
            result.isVisible = true
            // 只允许用户主动复制带密码的密文，未加密码时不提供剪贴板入口。
            action.isVisible = lock.isChecked
            action.setText(R.string.transfer_copy)
            action.setOnClickListener {
                try {
                    val label = "TgPhotoLy-" + UUID.randomUUID()
                    val clip = ClipData.newPlainText(label, text)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    val manager = host.applicationContext.getSystemService(ClipboardManager::class.java)
                    manager.setPrimaryClip(clip)
                    clearTransferClipLater(manager, label)
                    toast(R.string.transfer_copied)
                } catch (_: RuntimeException) {
                    error(R.string.transfer_copy_failed)
                }
            }
        }

        private fun preview(incoming: BotDraft) {
            finishForm()
            details.text = summary(incoming)
            hint.setText(R.string.transfer_note)
            action.setText(R.string.transfer_fill)
            action.setOnClickListener {
                if (!available()) return@setOnClickListener error(R.string.transfer_ready)
                if (ForwardingRoutes.credentialRejection(host, incoming.token) != null) {
                    error(R.string.transfer_invalid)
                    return@setOnClickListener
                }
                action.isEnabled = false
                fill(incoming)
                dialog.dismiss()
            }
        }

        fun stopCamera() {
            val view = camera ?: return
            camera = null
            view.stopDecoding()
            view.pause()
            cameraBox.removeAllViews()
            cameraBox.isVisible = false
            scan.setText(R.string.transfer_scan)
        }

        fun startCamera() {
            if (!dialog.isShowing || !input.isVisible || !scan.isEnabled) return
            problem.isVisible = false
            val view = BarcodeView(host)
            camera = view
            view.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            view.addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() = Unit
                override fun previewStarted() = Unit
                override fun previewStopped() = Unit
                override fun cameraClosed() = Unit
                override fun cameraError(e: Exception) {
                    if (camera !== view) return
                    stopCamera()
                    error(R.string.transfer_camera)
                }
            })
            cameraBox.addView(view)
            cameraBox.isVisible = true
            scan.setText(R.string.transfer_stop_scan)
            try {
                view.resume()
                view.decodeSingle { hit ->
                    if (camera === view && dialog.isShowing) {
                        stopCamera()
                        val text = hit.text.orEmpty()
                        if (text.length <= OfflineBotTransfer.MAX_CODE && text.startsWith("TPL1")) {
                            password.text.clear()
                            input.setText(text)
                        } else {
                            input.text.clear()
                            error(R.string.transfer_invalid)
                        }
                    }
                }
            } catch (_: RuntimeException) {
                stopCamera()
                error(R.string.transfer_camera)
            }
        }
    }
}

/** 系统可能拒绝后台访问。只清理本次复制，不读取剪贴板正文，也不清除之后复制的内容。 */
private fun clearTransferClipLater(manager: ClipboardManager, label: String) {
    Handler(Looper.getMainLooper()).postDelayed({
        try {
            if (manager.primaryClipDescription?.label == label) {
                if (Build.VERSION.SDK_INT >= 28) manager.clearPrimaryClip()
                else manager.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: SecurityException) {
            // 应用已在后台，不能保证清理剪贴板。
        }
    }, 30_000)
}
