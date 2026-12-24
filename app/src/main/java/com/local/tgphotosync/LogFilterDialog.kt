package com.local.tgphotosync

import android.app.Activity
import android.app.DatePickerDialog
import android.app.Dialog
import android.widget.RadioGroup
import androidx.appcompat.app.AlertDialog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 按类型和时间筛选。应用后才生效，选日期时依次选开始和结束两天。 */
internal class LogFilterDialog(private val activity: Activity, private val onApply: (LogQuery) -> Unit) {
    private var shown: Dialog? = null

    fun open(current: LogQuery) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_log_filter, null)
        val kinds = view.findViewById<RadioGroup>(R.id.logKindGroup)
        val times = view.findViewById<RadioGroup>(R.id.logTimeGroup)
        kinds.check(KINDS.entries.first { it.value == current.kind }.key)
        times.check(TIMES.entries.firstOrNull { it.value == LogTime.of(current) }?.key ?: R.id.logTimeCustom)
        show(AlertDialog.Builder(activity).setTitle(R.string.log_filter_title).setView(view)
            .setNegativeButton(R.string.cancel_action, null)
            .setNeutralButton(R.string.log_filter_clear) { _, _ -> onApply(LogQuery(current.text)) }
            .setPositiveButton(R.string.log_filter_apply) { _, _ ->
                val chosen = current.copy(kind = KINDS[kinds.checkedRadioButtonId])
                val time = TIMES[times.checkedRadioButtonId]
                if (time != null) onApply(chosen.copy(from = time.from(), until = null)) else pickRange(chosen)
            }.create())
    }

    private fun pickRange(query: LogQuery) {
        val from = query.from?.let(::day) ?: LocalDate.now()
        pick(R.string.log_time_from, from, null) { start ->
            val end = query.until?.let { day(it - 1) }?.takeIf { it >= start } ?: maxOf(start, LocalDate.now())
            pick(R.string.log_time_until, end, start) { last ->
                onApply(query.copy(from = LogTime.dayStart(start), until = LogTime.dayStart(last.plusDays(1))))
            }
        }
    }

    private fun pick(title: Int, initial: LocalDate, earliest: LocalDate?, chosen: (LocalDate) -> Unit) {
        val dialog = DatePickerDialog(activity, { _, year, month, day -> chosen(LocalDate.of(year, month + 1, day)) },
            initial.year, initial.monthValue - 1, initial.dayOfMonth)
        dialog.setTitle(title)
        earliest?.let { dialog.datePicker.minDate = LogTime.dayStart(it) }
        show(dialog)
    }

    private fun show(dialog: Dialog) {
        shown?.dismiss()
        shown = dialog
        dialog.show()
    }

    fun close() { shown?.dismiss() }

    private companion object {
        val KINDS = mapOf(R.id.logKindAll to null, R.id.logKindImage to LogKind.IMAGE, R.id.logKindVideo to LogKind.VIDEO,
            R.id.logKindAudio to LogKind.AUDIO)
        val TIMES = mapOf(R.id.logTimeAll to LogTime.ALL, R.id.logTimeToday to LogTime.TODAY, R.id.logTimeWeek to LogTime.WEEK,
            R.id.logTimeMonth to LogTime.MONTH, R.id.logTimeYear to LogTime.YEAR)

        fun day(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
    }
}
