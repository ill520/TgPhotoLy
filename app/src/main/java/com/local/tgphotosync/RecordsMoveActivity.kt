package com.local.tgphotosync

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 换手机时带走备份记录：旧手机导出加密文件，新手机导入。 */
internal class RecordsMoveActivity : AppCompatActivity() {
    private lateinit var export: Button
    private lateinit var import: Button
    private lateinit var progress: View
    private lateinit var status: TextView
    private var dialog: AlertDialog? = null

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { target ->
        val secret = RecordsMoveJob.secret?.copyOf()
        RecordsMoveJob.secret = null
        if (target == null) return@registerForActivityResult
        // 选择位置期间应用被系统关闭时，密码不会留下，需要重新输入。
        if (secret == null) RecordsMoveJob.report(RecordsMoveNote(R.string.records_move_again, true))
        else RecordsMoveJob.export(this, target, secret)
    }
    private val photos = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (MainActivity.hasFullMediaAccess(this)) askPassword(null)
        else RecordsMoveJob.report(RecordsMoveNote(R.string.records_move_need_photos, true))
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { source ->
        if (source != null) askPassword(source)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_records_move)
        GlassWindowHelper.enableEdgeToEdge(this)
        bindPageNavigation(R.id.recordsMoveBack, R.id.recordsMoveContent)
        export = findViewById(R.id.btnRecordsExport)
        import = findViewById(R.id.btnRecordsImport)
        progress = findViewById(R.id.recordsMoveProgress)
        status = findViewById(R.id.recordsMoveStatus)
        export.setOnClickListener {
            if (!ready()) return@setOnClickListener
            if (MainActivity.hasFullMediaAccess(this)) askPassword(null) else photos.launch(RecordsMoveJob.photoPermissions)
        }
        import.setOnClickListener { if (ready()) launch { picker.launch(arrayOf("*/*")) } }
    }

    override fun onStart() {
        super.onStart()
        RecordsMoveJob.listener = ::render
        getSystemService(android.app.NotificationManager::class.java).cancel(RecordsMoveService.RESULT)
        render()
    }

    override fun onStop() {
        RecordsMoveJob.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    /** 同步期间记录一直在变，要先停下来才能完整带走。 */
    private fun ready(): Boolean {
        if (RecordsMoveJob.busy) return false
        if (!SyncService.snapshot.running) return true
        RecordsMoveJob.report(RecordsMoveNote(R.string.records_move_stop_first, true))
        return false
    }

    private fun launch(open: () -> Unit) = try { open() } catch (_: ActivityNotFoundException) {
        RecordsMoveJob.secret = null
        RecordsMoveJob.report(RecordsMoveNote(R.string.records_move_no_picker, true))
    }

    private fun render() {
        val step = RecordsMoveJob.step
        val note = RecordsMoveJob.note
        export.isEnabled = step == null
        import.isEnabled = step == null
        progress.isVisible = step != null
        status.isVisible = step != null || note != null
        status.text = step?.let(::getString) ?: note?.let { getString(it.text, *it.args) }
        status.setTextColor(getColorStateList(if (step == null && note?.failed == true) R.color.app_danger else R.color.app_ink))
    }

    /** [source] 为空是导出，要输入两遍；否则是导入。 */
    private fun askPassword(source: Uri?) {
        dialog?.dismiss()
        val root = View.inflate(this, R.layout.dialog_records_password, null)
        root.isSaveFromParentEnabled = false
        val first = root.findViewById<EditText>(R.id.recordsPassword)
        val again = root.findViewById<EditText>(R.id.recordsPasswordAgain)
        val problem = root.findViewById<TextView>(R.id.recordsPasswordError)
        for (field in listOf(first, again)) field.filters = arrayOf(InputFilter.LengthFilter(OfflineBotTransfer.MAX_PASSWORD + 1))
        root.findViewById<TextView>(R.id.recordsPasswordHint)
            .setText(if (source == null) R.string.records_move_password_new else R.string.records_move_password_old)
        again.isVisible = source == null
        dialog = AlertDialog.Builder(this)
            .setTitle(if (source == null) R.string.records_move_export else R.string.records_move_import)
            .setView(root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (source == null) R.string.records_move_choose_place else R.string.records_move_import, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnDismissListener { first.text.clear(); again.text.clear() }
                show()
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val message = when {
                        first.length() !in OfflineBotTransfer.MIN_PASSWORD..OfflineBotTransfer.MAX_PASSWORD || first.text.isBlank() -> R.string.transfer_bad_pw
                        source == null && !TextUtils.equals(first.text, again.text) -> R.string.transfer_mismatch
                        else -> null
                    }
                    if (message != null) {
                        problem.setText(message)
                        problem.isVisible = true
                        return@setOnClickListener
                    }
                    val secret = CharArray(first.length()).also { first.text.getChars(0, it.size, it, 0) }
                    dismiss()
                    if (source != null) return@setOnClickListener RecordsMoveJob.import(this@RecordsMoveActivity, source, secret)
                    RecordsMoveJob.secret = secret
                    launch { saver.launch(fileName(LocalDate.now())) }
                }
            }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        GlassWindowHelper.dismissKeyboardOnOutsideTap(this, event)
        return super.dispatchTouchEvent(event)
    }

    internal companion object {
        fun fileName(day: LocalDate) = "TgPhotoLy-records-${DateTimeFormatter.BASIC_ISO_DATE.format(day)}.tgrecords"
    }
}
