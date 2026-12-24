package com.local.tgphotosync

import android.app.KeyguardManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible

/** Opaque, internal entry gate. Back must never reveal the protected activity. */
class AppUnlockActivity : AppCompatActivity() {
    private var input: PinChallenge? = null
    // 指纹弹窗可能让页面短暂暂停，不能随密码键盘一起重建，否则会反复弹出。
    private lateinit var fingerprint: FingerprintRequest
    private var askedFingerprint = false

    override fun onCreate(savedInstanceState: Bundle?) {
        Appearance.applyTheme(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.pin_challenge)
        fingerprint = FingerprintRequest(this, PinKind.APP, onMessage = { input?.note(it) },
            onProof = { PinAccess.unlock(this, it) })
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
        if (isFinishing || isDestroyed) return
        if (PinAccess.appOpen) return finish()
        showInput()
        PinPrompts.bindFingerprint(findViewById(R.id.pinChallenge), fingerprint)
        // 每次来到这个页面自动询问一次，手机还在系统锁屏时等解锁后再问。
        if (!askedFingerprint && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            askedFingerprint = true
            fingerprint.unlock()
        }
    }

    private fun showInput() {
        if (input != null) return
        input = PinChallenge(this, findViewById(R.id.pinChallenge), PinKind.APP, PinAction.VERIFY,
            cancel = ::exit, onVerified = { PinAccess.unlock(this, it) })
        findViewById<View>(R.id.pinPause).isVisible = SyncService.snapshot.running
    }

    internal fun resetInput() {
        input?.close()
        input = null
    }

    /** 离开页面或熄屏后，未完成的指纹请求作废，下次回来重新询问。 */
    internal fun resetFingerprint() {
        fingerprint.cancel()
        askedFingerprint = false
    }

    override fun onStop() {
        resetFingerprint()
        super.onStop()
    }

    override fun onPause() {
        resetInput()
        super.onPause()
    }
}
