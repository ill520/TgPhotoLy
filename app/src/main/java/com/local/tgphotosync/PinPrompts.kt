package com.local.tgphotosync

import android.app.Activity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible

internal object PinPrompts {
    private val open = mutableMapOf<Activity, AlertDialog>()

    fun dismiss(host: Activity) {
        open.remove(host)?.dismiss()
        enrolling?.takeIf { it.first === host }?.let {
            enrolling = null
            it.second.close()
        }
    }

    private fun show(host: Activity, dialog: AlertDialog, cleanup: () -> Unit = {}) {
        dismiss(host)
        open[host] = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            if (open[host] === dialog) open.remove(host)
            cleanup()
        }
        dialog.show()
    }

    fun settings(host: Activity) {
        if (!PinAccess.appOpen) return
        val labels = PinKind.entries.map { kind ->
            val status = when {
                PinFingerprint.enabled(kind) -> R.string.fingerprint_lock_enabled
                PinStore.enabled(kind) -> R.string.pin_enabled
                else -> R.string.pin_disabled
            }
            host.getString(status, host.getString(kind.title))
        }.toTypedArray()
        show(host, AlertDialog.Builder(host)
            .setTitle(R.string.pin_locks)
            .setItems(labels) { _, index -> manage(host, PinKind.entries[index]) }
            .setNegativeButton(R.string.cancel_action, null).create())
    }

    private fun manage(host: Activity, kind: PinKind) {
        if (!PinAccess.appOpen) return
        val enabled = PinStore.enabled(kind)
        val description = if (kind == PinKind.APP) R.string.pin_app_description else R.string.pin_routes_description
        val dialog = AlertDialog.Builder(host)
            .setTitle(kind.title)
            .setMessage(host.getString(description) + "\n\n" + host.getString(R.string.pin_warning))
            .setNegativeButton(R.string.cancel_action, null)
            .setPositiveButton(if (enabled) R.string.pin_change else R.string.pin_enable) { _, _ ->
                challenge(host, kind, if (enabled) PinAction.CHANGE else PinAction.CREATE)
            }
        if (enabled) dialog.setNeutralButton(R.string.pin_disable) { _, _ ->
            challenge(host, kind, PinAction.DISABLE)
        }
        if (enabled) fingerprintSwitch(host, kind)?.let(dialog::setView)
        show(host, dialog.create())
    }

    /** 密码锁里的「用指纹解锁」开关。手机没有指纹硬件时不显示。 */
    private fun fingerprintSwitch(host: Activity, kind: PinKind): View? {
        val support = PinFingerprint.support(host)
        if (support == PinFingerprint.Support.UNAVAILABLE || host !is AppCompatActivity) return null
        val view = host.layoutInflater.inflate(R.layout.fingerprint_option, null)
        val toggle = view.findViewById<SwitchCompat>(R.id.swFingerprint)
        val on = PinFingerprint.enabled(kind)
        toggle.isChecked = on
        toggle.isEnabled = on || support == PinFingerprint.Support.READY
        view.findViewById<TextView>(R.id.fingerprintHelp).setText(
            if (support == PinFingerprint.Support.READY) R.string.fingerprint_help else R.string.fingerprint_not_enrolled)
        toggle.setOnCheckedChangeListener { _, checked ->
            if (checked) challenge(host, kind, PinAction.VERIFY, fingerprint = false) { proof -> enrollFingerprint(host, proof) }
            else PinFingerprint.worker.execute {
                PinFingerprint.clear(kind)
                host.runOnUiThread { result(host, R.string.fingerprint_off) }
            }
        }
        return view
    }

    private fun result(host: Activity, text: Int) {
        if (host.isFinishing || host.isDestroyed) return
        Toast.makeText(host, text, Toast.LENGTH_LONG).show()
        settings(host)
    }

    private var enrolling: Pair<Activity, FingerprintRequest>? = null

    private fun enrollFingerprint(host: AppCompatActivity, proof: PinStore.Proof) {
        val request = FingerprintRequest(host, proof.kind,
            onMessage = {
                enrolling = null
                if (!host.isFinishing && !host.isDestroyed) Toast.makeText(host, it, Toast.LENGTH_LONG).show()
            },
            onProof = {
                enrolling = null
                result(host, R.string.fingerprint_on)
            })
        enrolling?.second?.close()
        enrolling = host to request
        request.enroll(proof)
    }

    fun authenticate(host: Activity, then: (PinStore.Proof) -> Unit) {
        challenge(host, PinKind.ROUTES, PinAction.VERIFY, then = then)
    }

    private fun challenge(host: Activity, kind: PinKind, action: PinAction, fingerprint: Boolean = true,
                          then: (PinStore.Proof) -> Unit = {}) {
        if (!PinAccess.appOpen || host.isFinishing || host.isDestroyed) return
        val root = host.layoutInflater.inflate(R.layout.pin_challenge, null)
        val dialog = AlertDialog.Builder(host).setView(root).create()
        dialog.setCanceledOnTouchOutside(false)
        val verified = { proof: PinStore.Proof ->
            if (open[host] === dialog && dialog.isShowing) {
                dialog.dismiss()
                then(proof)
            }
        }
        val challenge = PinChallenge(host, root, kind, action, cancel = { dialog.dismiss() },
            onVerified = verified,
            onChanged = {
                if (open[host] === dialog && dialog.isShowing) {
                    dialog.dismiss()
                    val id = if (PinStore.enabled(kind)) R.string.pin_updated else R.string.pin_off
                    Toast.makeText(host, host.getString(id, host.getString(kind.title)), Toast.LENGTH_SHORT).show()
                    settings(host)
                }
            })
        val request = (host as? AppCompatActivity)?.takeIf { fingerprint && action == PinAction.VERIFY }?.let {
            FingerprintRequest(it, kind, onMessage = challenge::note, onProof = verified)
        }?.takeIf { it.available }
        show(host, dialog) {
            request?.close()
            challenge.close()
        }
        request?.let { bindFingerprint(root, it) }
        request?.unlock()
    }

    /** 密码键盘下方的「用指纹解锁」按钮，取消弹窗后可以再点一次。 */
    fun bindFingerprint(root: View, request: FingerprintRequest) {
        root.findViewById<View>(R.id.pinFingerprint).apply {
            isVisible = request.available
            setOnClickListener { request.unlock() }
        }
    }
}

/** Keep the active destination visible while hiding the editable controls. */
internal fun Activity.renderRouteLock(slot: LiveRouteSlot = LiveRouteSlot.FIRST) {
    val first = slot == LiveRouteSlot.FIRST
    val locked = !PinAccess.mayEdit(this)
    findViewById<View>(if (first) R.id.realtimeRouteCards else R.id.secondRealtimeTargetCard).isVisible = !locked
    val button = findViewById<Button>(R.id.btnUnlockDestination)
    button.isVisible = locked
    if (!locked) return
    val route = RealtimeSyncSettings.load(this, slot)
    val destination = when {
        first && route.useHistory -> getString(R.string.pin_history_target)
        route.target != null -> forwardingTargetLabel(route.displayAddress, route.target, route.targetTitle)
        else -> getString(R.string.pin_no_target)
    }
    val action = if (first) R.string.pin_unlock_routes else R.string.pin_unlock_second
    button.text = getString(R.string.pin_destination, destination, getString(action))
    button.setOnClickListener { PinAccess.requestEdit(this) }
}
