package com.local.tgphotosync

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** 大字和横屏下，长队列提示可以滚动，列表始终保留至少一半的可用区域。 */
class StarRecordHeaderScrollView(context: Context, attrs: AttributeSet) : ScrollView(context, attrs) {
    private val starry = Appearance.current(context) == Appearance.STARRY

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = if (starry && MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
            MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(heightMeasureSpec) / 2, MeasureSpec.AT_MOST)
        } else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, limit)
    }
}
