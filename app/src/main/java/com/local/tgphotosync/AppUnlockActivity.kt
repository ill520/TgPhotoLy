package com.local.tgphotosync

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible

/** Opaque, internal entry gate. Back must never reveal the protected activity. */
class AppUnlockActivity : AppCompatActivity() {
    private var input: PinChallenge? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.pin_challenge)
        onBackPressedDispatcher.addCallback(this) { exit() }
        findViewById<View>(R.id.pinPause).setOnClickListener {
            SyncService.pause(this)
            it.isVisible = false
        }
    }

    private fun exit() {
        resetInput()
        if (!moveTaskToBack(true)) finishAffinity()
    }

    override fun onResume() {
        super.onResume()
        ensureInput()
    }

    internal fun ensureInput() {
        if (isFinishing || isDestroyed || input != null) return
        if (PinAccess.appOpen) return finish()
        input = PinChallenge(this, findViewById(R.id.pinChallenge), PinKind.APP, PinAction.VERIFY,
            cancel = ::exit, onVerified = { PinAccess.unlock(this, it) })
        findViewById<View>(R.id.pinPause).isVisible = SyncService.snapshot.running
    }

    internal fun resetInput() {
        input?.close()
        input = null
    }

    override fun onPause() {
        resetInput()
        super.onPause()
    }
}
