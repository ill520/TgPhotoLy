package com.local.tgphotosync

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.StringRes

/**
 * 新手向导的进度：只存一个状态值。
 * - NEW：第一次打开，显示欢迎页；
 * - CHECKLIST：主页显示「开始前 4 步」清单；
 * - DONE：四步都做完，清单已自动收起；
 * - SKIPPED：用户点了跳过。
 * 之后可以从「使用说明 → 新手设置清单」重新打开。
 */
internal object Onboarding {
    enum class State { NEW, CHECKLIST, DONE, SKIPPED }

    private const val PREFS = "onboarding"
    private const val KEY_STATE = "state"

    fun state(context: Context): State {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATE, null)
        return State.entries.firstOrNull { it.name == saved } ?: State.NEW
    }

    fun set(context: Context, state: State) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATE, state.name).apply()
    }
}

/** 四个步骤是否已完成：令牌、接收目标、权限、正在同步。 */
internal data class SetupProgress(
    val token: Boolean,
    val target: Boolean,
    val access: Boolean,
    val running: Boolean
) {
    val steps: List<Boolean> get() = listOf(token, target, access, running)
    val doneCount: Int get() = steps.count { it }
    val allDone: Boolean get() = doneCount == steps.size
}

/** 主页清单卡片：负责显示四步的状态和点击跳转，判断逻辑由主界面提供。 */
internal class SetupChecklist(
    private val card: View,
    onSkip: () -> Unit,
    actions: List<() -> Unit>
) {
    private class Step(val row: View, @StringRes val title: Int, @StringRes val hint: Int) {
        val badge: TextView = row.findViewById(R.id.setupStepBadge)
        val titleView: TextView = row.findViewById(R.id.setupStepTitle)
        val hintView: TextView = row.findViewById(R.id.setupStepHint)
    }

    private val context = card.context
    private val steps = listOf(
        Step(card.findViewById(R.id.setupStepToken), R.string.setup_step_token, R.string.setup_step_token_hint),
        Step(card.findViewById(R.id.setupStepTarget), R.string.setup_step_target, R.string.setup_step_target_hint),
        Step(card.findViewById(R.id.setupStepAccess), R.string.setup_step_access, R.string.setup_step_access_hint),
        Step(card.findViewById(R.id.setupStepStart), R.string.setup_step_start, R.string.setup_step_start_hint)
    )
    private val progressText: TextView = card.findViewById(R.id.setupProgressText)
    private val progressBar: ProgressBar = card.findViewById(R.id.setupProgressBar)
    private val skip: Button = card.findViewById(R.id.btnSetupSkip)
    private var shown: SetupProgress? = null

    init {
        check(actions.size == steps.size)
        steps.forEachIndexed { index, step ->
            step.titleView.setText(step.title)
            step.row.setOnClickListener {
                GlassWindowHelper.tapFeedback(it)
                actions[index]()
            }
        }
        skip.setOnClickListener {
            GlassWindowHelper.tapFeedback(it)
            onSkip()
        }
    }

    fun render(progress: SetupProgress) {
        if (progress == shown) return
        shown = progress
        val next = progress.steps.indexOfFirst { !it }
        steps.forEachIndexed { index, step ->
            val done = progress.steps[index]
            val isNext = index == next
            step.row.isActivated = isNext
            step.badge.text = if (done) "" else (index + 1).toString()
            step.badge.setBackgroundResource(
                when {
                    done -> R.drawable.setup_badge_done
                    isNext -> R.drawable.setup_badge_next
                    else -> R.drawable.setup_badge_todo
                }
            )
            step.hintView.text = if (done) context.getString(R.string.setup_step_done) else context.getString(step.hint)
            step.hintView.setTextColor(context.getColor(if (done) R.color.app_success else R.color.app_muted))
            step.titleView.setTextColor(context.getColor(if (done) R.color.app_muted else R.color.app_ink))
            val state = when {
                done -> context.getString(R.string.setup_step_done)
                isNext -> context.getString(R.string.setup_step_next)
                else -> context.getString(R.string.setup_step_state_todo)
            }
            step.row.contentDescription = context.getString(
                R.string.setup_step_state_desc, index + 1, context.getString(step.title), state
            )
        }
        progressText.text = context.getString(R.string.setup_progress, progress.doneCount)
        progressBar.progress = progress.doneCount
    }
}
