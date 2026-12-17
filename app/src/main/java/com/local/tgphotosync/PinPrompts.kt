package com.local.tgphotosync

import android.app.Activity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible

internal object PinPrompts {
    private val open = mutableMapOf<Activity, AlertDialog>()

    fun dismiss(host: Activity) {
        open.remove(host)?.dismiss()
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
            val status = if (PinStore.enabled(kind)) R.string.pin_enabled else R.string.pin_disabled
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
        show(host, dialog.create())
    }

    fun authenticate(host: Activity, then: (PinStore.Proof) -> Unit) {
        challenge(host, PinKind.ROUTES, PinAction.VERIFY, then)
    }

    private fun challenge(host: Activity, kind: PinKind, action: PinAction, then: (PinStore.Proof) -> Unit = {}) {
        if (!PinAccess.appOpen || host.isFinishing || host.isDestroyed) return
        val root = host.layoutInflater.inflate(R.layout.pin_challenge, null)
        val dialog = AlertDialog.Builder(host).setView(root).create()
        dialog.setCanceledOnTouchOutside(false)
        val challenge = PinChallenge(host, root, kind, action, cancel = { dialog.dismiss() },
            onVerified = {
                if (open[host] === dialog && dialog.isShowing) {
                    dialog.dismiss()
                    then(it)
                }
            },
            onChanged = {
                if (open[host] === dialog && dialog.isShowing) {
                    dialog.dismiss()
                    val id = if (PinStore.enabled(kind)) R.string.pin_updated else R.string.pin_off
                    Toast.makeText(host, host.getString(id, host.getString(kind.title)), Toast.LENGTH_SHORT).show()
                    settings(host)
                }
            })
        show(host, dialog, challenge::close)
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
