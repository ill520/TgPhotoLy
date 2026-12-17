package com.local.tgphotosync

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.text.format.Formatter
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** 只在用户核对文件、接收方并主动确认后，才读取音频并添加到队列。 */
internal open class RecordingShareActivity : AppCompatActivity(), PinEditor {
    private var dialog: AlertDialog? = null
    private var generation = 0
    private var resumed = false
    private var importing = false
    private var outcome: SharedRecordings.Result? = null
    private val reviewingLegacy get() = this is LegacyRecordingReviewActivity

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // 不从保存的界面状态恢复 URI 或提交操作。
        if (savedInstanceState != null) finish()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (!ready()) return
        outcome?.let { return showResult(it) }
        if (importing) return progress()
        val request = ++generation
        val app = applicationContext
        val legacy = reviewingLegacy
        val sources = if (legacy) emptyList() else runCatching { sharedUris(intent) }.getOrDefault(emptyList())
        show(AlertDialog.Builder(this).setTitle(R.string.recording_share_title)
            .setMessage(R.string.recording_share_checking)
            .setNegativeButton(R.string.cancel_action) { _, _ -> finish() }
            .setOnCancelListener { finish() })
        Thread({
            val plan = try {
                if (legacy) SharedRecordings.prepareLegacy(app) else SharedRecordings.prepare(app, sources)
            } catch (_: RuntimeException) { null }
            runOnUiThread {
                if (request != generation || !ready()) return@runOnUiThread
                if (plan == null || plan.items.isEmpty()) {
                    message(plan?.error ?: getString(R.string.recording_share_invalid))
                } else confirm(plan)
            }
        }, "TgPhotoLy-share-preview").start()
    }

    private fun ready() = resumed && PinAccess.appOpen && !isFinishing && !isDestroyed

    private fun show(builder: AlertDialog.Builder) {
        dismiss()
        dialog = builder.create().apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            show()
            getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
        }
    }

    private fun confirm(plan: SharedRecordings.Selection) {
        val details = buildString {
            append(getString(R.string.recording_share_review, plan.items.size))
            for (item in plan.items) {
                append("\n\n").append(item.name)
                if (item.size > 0) append(" · ").append(Formatter.formatFileSize(this@RecordingShareActivity, item.size))
                else append(" · ").append(getString(R.string.recording_share_size_unknown))
                append("\n").append(getString(R.string.recording_share_destination, savedForwardingTargetLabel(item.target)))
            }
        }
        val request = generation
        show(AlertDialog.Builder(this)
            .setTitle(R.string.recording_share_title)
            .setMessage(details)
            .setOnCancelListener { finish() }
            .setNegativeButton(R.string.cancel_action) { _, _ -> finish() }
            .setPositiveButton(R.string.recording_share_confirm) { _, _ ->
                if (!ready() || request != generation || importing) return@setPositiveButton
                importing = true
                progress()
                val app = applicationContext
                Thread({
                    val result = try {
                        SharedRecordings.accept(app, plan)
                    } catch (_: RuntimeException) {
                        SharedRecordings.Result.Rejected(app.getString(R.string.recording_share_read_error))
                    }
                    runOnUiThread {
                        outcome = result
                        if (ready()) showResult(result)
                    }
                }, "TgPhotoLy-share-import").start()
            })
    }

    private fun progress() = show(AlertDialog.Builder(this).setTitle(R.string.recording_share_title)
        .setMessage(R.string.recording_share_copying).setCancelable(false))

    private fun showResult(result: SharedRecordings.Result) = message(when (result) {
        is SharedRecordings.Result.Rejected -> result.reason
        is SharedRecordings.Result.Accepted -> buildString {
            if (result.count > 0) append(getString(if (SyncService.realtimeSessionActive)
                R.string.recording_share_sending else R.string.recording_share_not_running, result.count))
            if (result.duplicates > 0) appendLine().append(getString(R.string.recording_share_duplicate, result.duplicates))
            if (result.failed > 0) appendLine().append(getString(R.string.recording_share_failed, result.failed))
        }.trim()
    })

    private fun message(text: String) = show(AlertDialog.Builder(this)
        .setTitle(R.string.recording_share_title).setMessage(text)
        .setPositiveButton(R.string.recording_share_ok) { _, _ -> finish() }
        .setOnCancelListener { finish() })

    private fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    override fun refreshPinAccess() {
        if (!PinAccess.appOpen) {
            generation++
            dismiss()
        }
    }

    override fun onPause() {
        resumed = false
        generation++
        dismiss()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent): List<Uri> {
        if (intent.type?.startsWith("audio/") != true ||
            intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return emptyList()
        val items: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM)
            )
            Intent.ACTION_SEND_MULTIPLE -> (
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            ).orEmpty()
            else -> emptyList()
        }
        if (items.size > SharedRecordings.MAX_ITEMS) return items.take(SharedRecordings.MAX_ITEMS + 1)
        // 只接收明确授予本次读取权限的链接，不借用已授权的录音目录读取别的文件。
        val clip = intent.clipData ?: return emptyList()
        if (clip.itemCount > SharedRecordings.MAX_ITEMS) return emptyList()
        val granted = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.toSet()
        if (!items.all { it.scheme == "content" && it in granted &&
                checkUriPermission(it, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED }) return emptyList()
        return items
    }
}

/** 非导出页。旧副本来自应用内部，外部 Intent 无法选中它们。 */
internal class LegacyRecordingReviewActivity : RecordingShareActivity()
