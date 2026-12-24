package com.local.tgphotosync

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import java.util.concurrent.Executors

internal enum class PinAction { VERIFY, CREATE, CHANGE, DISABLE }

/** A PIN never goes through an IME, EditText, clipboard, saved instance state or Intent. */
internal class PinChallenge(
    private val host: Activity,
    private val root: View,
    private val kind: PinKind,
    private val action: PinAction,
    private val cancel: () -> Unit,
    private val onVerified: (PinStore.Proof) -> Unit = {},
    private val onChanged: () -> Unit = {}
) {
    private enum class Step { CURRENT, NEW, REPEAT }
    private val prompt = root.findViewById<TextView>(R.id.pinPrompt)
    private val status = root.findViewById<TextView>(R.id.pinStatus)
    private val dots = root.findViewById<TextView>(R.id.pinDots)
    private val keypad = root.findViewById<LinearLayout>(R.id.pinKeys)
    private val keys = mutableListOf<Button>()
    private val entry = ByteArray(kind.digits)
    private var size = 0
    private var first: ByteArray? = null
    private var proof: PinStore.Proof? = null
    private var step = if (action == PinAction.CREATE) Step.NEW else Step.CURRENT
    private var waiting = false
    private var closed = false
    private var deadline = 0L
    private val countdown = object : Runnable {
        override fun run() {
            if (closed) return
            val left = deadline - SystemClock.elapsedRealtime()
            if (left > 0) {
                val seconds = ((left + 999) / 1000).toInt()
                message(host.resources.getQuantityString(R.plurals.pin_blocked, seconds, seconds), true)
                main.postDelayed(this, minOf(1000L, left))
            } else {
                enable(true)
                message("")
            }
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= 30) {
            root.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        root.findViewById<TextView>(R.id.pinTitle).setText(kind.title)
        // Clear only the keypad children. A fresh challenge follows each lifecycle interruption.
        keypad.removeAllViews()
        for (rowIndex in 0..3) {
            val row = LinearLayout(host)
            keypad.addView(row, MATCH_PARENT, WRAP_CONTENT)
            for (column in 0..2) {
                val key = host.layoutInflater.inflate(R.layout.pin_key, row, false) as Button
                val index = rowIndex * 3 + column
                when (index) {
                    9, 11 -> {
                        key.textSize = 14f
                        key.setText(when {
                            index == 11 -> R.string.pin_delete
                            host is AppUnlockActivity -> R.string.pin_close
                            else -> R.string.cancel_action
                        })
                        key.setOnClickListener {
                            if (index == 9) cancel()
                            else if (!waiting && size > 0) {
                                entry[--size] = 0
                                renderDots()
                            }
                        }
                        if (index == 11) keys += key
                    }
                    else -> {
                        val digit = (index + 1) % 11
                        key.text = digit.toString()
                        key.setOnClickListener { enter(digit) }
                        keys += key
                    }
                }
                row.addView(key)
            }
        }
        showStep()
        if (step == Step.CURRENT) work { PinStore.checkPin(kind) }
    }

    fun close() {
        closed = true
        main.removeCallbacks(countdown)
        clear()
        first?.fill(0)
        first = null
        proof = null
    }

    private fun clear() {
        entry.fill(0)
        size = 0
        renderDots()
    }

    private fun renderDots() {
        dots.text = (0 until kind.digits).joinToString("  ") { if (it < size) "●" else "○" }
        dots.contentDescription = host.getString(R.string.pin_progress, size, kind.digits)
    }

    private fun showStep() {
        val label = when (step) {
            Step.NEW -> R.string.pin_set
            Step.REPEAT -> R.string.pin_confirm
            Step.CURRENT -> when (action) {
                PinAction.DISABLE -> R.string.pin_confirm_disable
                PinAction.CHANGE -> R.string.pin_current
                else -> R.string.pin_verify
            }
        }
        prompt.text = host.getString(label, kind.digits)
        message("")
        enable(true)
        clear()
    }

    private fun enable(value: Boolean) {
        waiting = !value
        keys.forEach { it.isEnabled = value }
    }

    /** 指纹不可用等说明，不影响继续输入密码。 */
    fun note(value: String) {
        if (!closed && !waiting) message(value, true)
    }

    private fun message(value: String, error: Boolean = false) {
        status.setTextColor(ContextCompat.getColor(host, if (error) R.color.app_danger else R.color.app_muted))
        status.text = value
    }

    private fun enter(digit: Int) {
        if (closed || waiting || size >= entry.size) return
        if (size == 0) message("")
        entry[size++] = digit.toByte()
        renderDots()
        if (size != kind.digits) return
        when (step) {
            Step.CURRENT -> {
                val input = entry.copyOf()
                work { try { PinStore.checkPin(kind, input) } finally { input.fill(0) } }
            }
            Step.NEW -> {
                first = entry.copyOf()
                step = Step.REPEAT
                showStep()
            }
            Step.REPEAT -> {
                val same = MessageDigest.isEqual(first, entry)
                first?.fill(0)
                first = null
                if (!same) {
                    step = Step.NEW
                    showStep()
                    message(host.getString(R.string.pin_mismatch), true)
                    return
                }
                val input = entry.copyOf()
                val previous = proof
                work { try { PinStore.configure(kind, previous, input) } finally { input.fill(0) } }
            }
        }
    }

    private fun work(operation: () -> PinStore.Result) {
        enable(false)
        message(host.getString(R.string.pin_busy))
        entry.fill(0)
        worker.execute {
            val result = operation()
            main.post {
                if (result === PinStore.Result.Changed) {
                    PinAccess.settingsChanged(kind, host)
                    if (!closed) onChanged()
                } else if (!closed && !host.isFinishing && !host.isDestroyed) {
                    handle(result)
                }
            }
        }
    }

    private fun handle(result: PinStore.Result) {
        clear()
        when (result) {
            is PinStore.Result.Accepted -> when (action) {
                PinAction.VERIFY -> onVerified(result.proof)
                PinAction.CHANGE -> {
                    proof = result.proof
                    step = Step.NEW
                    showStep()
                }
                PinAction.DISABLE -> work { PinStore.configure(kind, result.proof, null) }
                PinAction.CREATE -> error("Unexpected PIN step")
            }
            is PinStore.Result.Wait -> {
                deadline = SystemClock.elapsedRealtime() + result.millis
                countdown.run()
            }
            is PinStore.Result.Incorrect -> {
                enable(true)
                message(host.getString(R.string.pin_wrong, result.remaining), true)
            }
            PinStore.Result.Ready -> showStep()
            PinStore.Result.Unavailable -> {
                proof = null
                step = if (action == PinAction.CREATE) Step.NEW else Step.CURRENT
                showStep()
                message(host.getString(R.string.pin_unavailable), true)
            }
            PinStore.Result.Changed -> Unit
        }
    }

    private companion object {
        val worker = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
    }
}
