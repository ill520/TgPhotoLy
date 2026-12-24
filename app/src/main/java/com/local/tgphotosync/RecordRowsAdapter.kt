package com.local.tgphotosync

import android.content.Context
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible

/** 日期小标题，不可点击。 */
internal data class RecordDay(val label: String)

/** 每行右侧的一键操作。 */
internal enum class RecordAction(val icon: Int, val label: Int) {
    DOWNLOAD(R.drawable.ic_record_download, R.string.cloud_action_download),
    OPEN(R.drawable.ic_record_open, R.string.cloud_action_open),
    RETRY(R.drawable.ic_record_refresh, R.string.cloud_action_retry)
}

/** 一行要显示的内容，由页面按当前分页给出。 */
internal data class RecordRowText(val name: String, val meta: String, val color: Int, val reason: String?, val hint: String)

internal interface RecordRowHost {
    val selecting: Boolean
    fun text(row: SyncLogRow): RecordRowText
    fun action(row: SyncLogRow): RecordAction?
    fun run(action: RecordAction, row: SyncLogRow)
    fun selectable(row: SyncLogRow): Boolean
    fun selected(row: SyncLogRow): Boolean
}

internal class RecordRowsAdapter(
    private val context: Context, val items: List<Any>, private val host: RecordRowHost, private val thumbnails: RecordThumbnails
) : BaseAdapter() {
    private val inflater = LayoutInflater.from(context)

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getViewTypeCount() = 2
    override fun getItemViewType(position: Int) = if (items[position] is RecordDay) 0 else 1
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = items[position] is SyncLogRow

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val item = items[position]
        if (item is RecordDay) return (convertView ?: inflater.inflate(R.layout.item_record_day, parent, false)).also {
            it.findViewById<TextView>(R.id.recordDay).text = item.label
        }
        val row = item as SyncLogRow
        val view = convertView ?: inflater.inflate(R.layout.item_sync_record, parent, false)
        val text = host.text(row)
        thumbnails.bind(view.findViewById(R.id.recordRowThumbnail), row)
        view.findViewById<TextView>(R.id.failureFileName).text = text.name
        view.findViewById<TextView>(R.id.recordRowMeta).apply {
            this.text = text.meta
            setTextColor(ContextCompat.getColor(context, text.color))
        }
        view.findViewById<TextView>(R.id.failureDescription).apply {
            isVisible = text.reason != null
            this.text = text.reason
        }
        val action = if (host.selecting) null else host.action(row)
        view.findViewById<ImageButton>(R.id.recordRowAction).apply {
            isVisible = action != null
            if (action != null) {
                setImageResource(action.icon)
                contentDescription = context.getString(action.label, text.name)
                setOnClickListener { host.run(action, row) }
            }
        }
        val selectable = host.selectable(row)
        val selected = host.selected(row)
        view.findViewById<CheckBox>(R.id.recordRowCheck).apply {
            isVisible = host.selecting && selectable
            isChecked = selected
        }
        view.alpha = if (host.selecting && !selectable) 0.45f else 1f
        view.isActivated = host.selecting && selected
        view.contentDescription = listOfNotNull(text.meta, text.name, text.reason,
            text.hint.takeUnless { host.selecting }).joinToString("\n")
        return view
    }

    companion object {
        /** 在每一天的第一条前插入日期。[rows] 已按时间倒序。 */
        fun byDay(context: Context, rows: List<SyncLogRow>): List<Any> {
            var previous: String? = null
            return rows.flatMap { row ->
                val label = dayLabel(context, row.time)
                if (label == previous) listOf(row) else listOf(RecordDay(label), row).also { previous = label }
            }
        }

        private fun dayLabel(context: Context, time: Long): String {
            if (time <= 0) return context.getString(R.string.trace_unknown)
            val date = DateUtils.formatDateTime(context, time,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_WEEKDAY)
            return when {
                DateUtils.isToday(time) -> context.getString(R.string.log_day_today, date)
                DateUtils.isToday(time + DateUtils.DAY_IN_MILLIS) -> context.getString(R.string.log_day_yesterday, date)
                else -> date
            }
        }
    }
}
