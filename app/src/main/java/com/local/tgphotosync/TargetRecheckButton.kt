package com.local.tgphotosync

import android.view.View
import android.widget.Button

internal fun MainActivity.renderTargetRecheck(state: SyncSnapshot) {
    for (id in intArrayOf(R.id.homeCheckTarget, R.id.historyCheckTarget)) {
        val button = findViewById<Button>(id) ?: continue
        if (!state.running || state.recheckTargets == 0) {
            button.visibility = View.GONE
            continue
        }
        button.visibility = View.VISIBLE
        button.text = if (state.checkingTargets) getString(R.string.checking_rejected_targets)
            else getString(R.string.check_rejected_targets, state.recheckTargets)
        button.isEnabled = !state.checkingTargets
        button.setOnClickListener {
            it.isEnabled = false
            SyncService.recheckBlockedChannels()
        }
    }
}
