package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.lang.ref.WeakReference

/** Refresh restricted controls on the main thread, including when the screen goes dark. */
internal interface PinEditor {
    fun refreshPinAccess()
}

/** No launch intent, preference, saved state or recovery code can grant an unlocked session. */
internal object PinAccess : Application.ActivityLifecycleCallbacks {
    private val started = mutableSetOf<Activity>()
    private val resumed = mutableSetOf<Activity>()
    @Volatile private var unlocked = false
    @Volatile private var editorRef: WeakReference<Activity>? = null
    private var editor: Activity?
        get() = editorRef?.get()
        set(value) { editorRef = value?.let { WeakReference(it) } }

    val appOpen get() = !PinStore.enabled(PinKind.APP) || unlocked
    fun mayEdit(context: Context): Boolean = appOpen &&
        (!PinStore.enabled(PinKind.ROUTES) || context === editor)

    fun install(app: Application) {
        PinStore.init(app)
        app.registerActivityLifecycleCallbacks(this)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> lock()
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> resumed.toList().forEach {
                        if (it is AppUnlockActivity) it.ensureInput() else protect(it)
                    }
                }
            }
        }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun unlock(activity: AppUnlockActivity, proof: PinStore.Proof) {
        if (activity !in resumed || proof.kind != PinKind.APP || activity.isFinishing) return
        unlocked = true
        activity.finish()
    }

    fun requestEdit(activity: Activity, then: () -> Unit = {}) {
        if (!appOpen || activity !in resumed || activity.isFinishing) return
        if (mayEdit(activity)) return then()
        PinPrompts.authenticate(activity) { proof ->
            if (proof.kind == PinKind.ROUTES && appOpen && activity in resumed && !activity.isFinishing) {
                revokeOtherEditor(activity)
                editor = activity
                (activity as? PinEditor)?.refreshPinAccess()
                then()
            }
        }
    }

    fun leavePage(activity: Activity) {
        if (editor === activity) editor = null
        PinPrompts.dismiss(activity)
    }

    // Multi-window can resume another screen without stopping the old one.
    private fun revokeOtherEditor(next: Activity) {
        editor?.takeIf { it !== next }?.let {
            leavePage(it)
            (it as? PinEditor)?.refreshPinAccess()
        }
    }

    fun settingsChanged(kind: PinKind, host: Activity) {
        editor = null
        if (kind == PinKind.APP) unlocked = PinStore.enabled(kind) && host in resumed
        started.toList().forEach {
            protect(it)
            (it as? PinEditor)?.refreshPinAccess()
        }
    }

    private fun lock() {
        unlocked = false
        editor = null
        started.toList().forEach {
            PinPrompts.dismiss(it)
            if (it is AppUnlockActivity) {
                it.resetInput()
                it.resetFingerprint()
            }
            else {
                cover(it)
                if (PinStore.any()) (it as? PinEditor)?.refreshPinAccess()
            }
        }
    }

    private fun cover(activity: Activity) {
        if (activity is AppUnlockActivity || appOpen) return
        activity.findViewById<View>(android.R.id.content)?.visibility = View.INVISIBLE
    }

    private fun protect(activity: Activity) {
        if (activity is AppUnlockActivity || activity.isFinishing || activity.isDestroyed) return
        if (PinStore.any()) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (appOpen) {
            activity.findViewById<View>(android.R.id.content)?.visibility = View.VISIBLE
        } else {
            cover(activity)
            if (activity in resumed) activity.startActivity(Intent(activity, AppUnlockActivity::class.java))
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        if (PinStore.any()) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onActivityStarted(activity: Activity) {
        started.add(activity)
        protect(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        revokeOtherEditor(activity)
        resumed.add(activity)
        protect(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        resumed.remove(activity)
    }

    override fun onActivityStopped(activity: Activity) {
        started.remove(activity)
        leavePage(activity)
        if (started.isEmpty() && !activity.isChangingConfigurations) lock()
        if (PinStore.any()) {
            cover(activity)
            (activity as? PinEditor)?.refreshPinAccess()
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        started.remove(activity)
        resumed.remove(activity)
        leavePage(activity)
    }

    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
