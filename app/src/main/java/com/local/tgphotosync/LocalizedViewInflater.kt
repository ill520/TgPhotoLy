package com.local.tgphotosync

import android.content.Context
import android.util.AttributeSet
import android.widget.TextView
import androidx.appcompat.app.AppCompatViewInflater
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatCheckedTextView
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.appcompat.widget.AppCompatTextView

/**
 * 主题里通过 viewInflaterClass 指定。布局中的 TextView、Button、CheckBox、RadioButton、CheckedTextView
 * （含对话框的正文和单选列表）在 setText 时经过 [RuntimeText.display]：
 * 界面是英文时，代码里写死的中文提示会显示为英文；界面是中文时不做任何改动。输入框不翻译。
 */
class LocalizedViewInflater : AppCompatViewInflater() {
    override fun createTextView(context: Context, attrs: AttributeSet?): AppCompatTextView = LocalizedTextView(context, attrs)
    override fun createButton(context: Context, attrs: AttributeSet): AppCompatButton = LocalizedButton(context, attrs)
    override fun createCheckBox(context: Context, attrs: AttributeSet): AppCompatCheckBox = LocalizedCheckBox(context, attrs)
    override fun createRadioButton(context: Context, attrs: AttributeSet): AppCompatRadioButton = LocalizedRadioButton(context, attrs)
    override fun createCheckedTextView(context: Context, attrs: AttributeSet): AppCompatCheckedTextView =
        LocalizedCheckedTextView(context, attrs)
}

internal class LocalizedTextView(context: Context, attrs: AttributeSet?) : AppCompatTextView(context, attrs) {
    override fun setText(text: CharSequence?, type: TextView.BufferType?) = super.setText(RuntimeText.display(text), type)
}

internal class LocalizedButton(context: Context, attrs: AttributeSet?) : AppCompatButton(context, attrs) {
    override fun setText(text: CharSequence?, type: TextView.BufferType?) = super.setText(RuntimeText.display(text), type)
}

internal class LocalizedCheckBox(context: Context, attrs: AttributeSet?) : AppCompatCheckBox(context, attrs) {
    override fun setText(text: CharSequence?, type: TextView.BufferType?) = super.setText(RuntimeText.display(text), type)
}

internal class LocalizedRadioButton(context: Context, attrs: AttributeSet?) : AppCompatRadioButton(context, attrs) {
    override fun setText(text: CharSequence?, type: TextView.BufferType?) = super.setText(RuntimeText.display(text), type)
}

internal class LocalizedCheckedTextView(context: Context, attrs: AttributeSet?) : AppCompatCheckedTextView(context, attrs) {
    override fun setText(text: CharSequence?, type: TextView.BufferType?) = super.setText(RuntimeText.display(text), type)
}
