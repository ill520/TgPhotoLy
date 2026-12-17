package com.local.tgphotosync

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.children
import java.security.MessageDigest
import java.util.UUID

/** Runs only on a disposable offline emulator. No user credentials or PINs are read. */
internal fun checkPinLocks(test: Instrumentation, output: Bundle, relaunch: Boolean) {
    val app = test.targetContext.applicationContext as Application
    check(Build.VERSION.SDK_INT >= 34 && Build.HARDWARE == "ranchu" && app.packageName.endsWith(".preview"))
    check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(app.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
    check(!SyncService.snapshot.running)
    val checks = PinLockChecks(test, output, app)
    app.registerActivityLifecycleCallbacks(checks)
    try {
        if (relaunch) checks.afterRestart() else checks.firstRun()
    } finally {
        app.unregisterActivityLifecycleCallbacks(checks)
    }
}

private class PinLockChecks(
    private val test: Instrumentation,
    private val output: Bundle,
    private val app: Application
) : Application.ActivityLifecycleCallbacks {
    @Volatile private var active: Activity? = null
    private lateinit var host: MainActivity
    // Stable across this test's force-stop only. No hard-coded or persisted test PIN.
    private fun sample(kind: PinKind, variant: Int = 0): List<Int> {
        val stamp = app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime
        val bits = MessageDigest.getInstance("SHA-256").digest((kind.name + stamp).toByteArray())
        return List(kind.digits) { when (it) {
            0 -> 0
            1 -> ((bits[it].toInt() and 255) + variant) % 10
            else -> (bits[it].toInt() and 255) % 10
        } }
    }
    private val appPin = sample(PinKind.APP)
    private val routePin = sample(PinKind.ROUTES)
    private val newRoute = sample(PinKind.ROUTES, 1)
    private val wrongRoute = sample(PinKind.ROUTES, 2)
    private val wrongApp = sample(PinKind.APP, 2)

    override fun onActivityResumed(activity: Activity) { active = activity }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) {
        if (active === activity) active = null
    }
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun main(task: () -> Unit) {
        var result = Result.success(Unit)
        test.runOnMainSync { result = runCatching(task) }
        result.getOrThrow()
    }

    private fun await(stage: String, timeout: Long = 12_000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        do {
            var ready = false
            main { ready = condition() }
            if (ready) return
            Thread.sleep(50)
        } while (SystemClock.elapsedRealtime() < end)
        error("PIN UI timeout: " + stage + " in " + active?.javaClass?.simpleName)
    }

    private fun find(id: Int) = WindowInspector.getGlobalWindowViews().asReversed()
        .mapNotNull { it.findViewById<View>(id) }.firstOrNull { it.isShown }
    private fun text(id: Int) = (find(id) as? TextView)?.text?.toString()
    private fun click(id: Int) {
        await(app.resources.getResourceEntryName(id)) { find(id)?.isEnabled == true }
        main { check(requireNotNull(find(id)).performClick()) }
        test.waitForIdleSync()
    }
    private fun clickDialog(id: Int, button: Int = android.R.id.button1) {
        await(app.resources.getResourceEntryName(id)) { text(button) == app.getString(id) }
        click(button)
    }
    private fun list() = WindowInspector.getGlobalWindowViews().asReversed()
        .mapNotNull { it.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview) }
        .firstOrNull { it.isShown }
    private fun manage(kind: PinKind, action: PinAction) {
        click(R.id.btnSettingsLocks)
        await("manage") { list()?.childCount == 2 }
        main {
            val view = requireNotNull(list())
            val row = kind.ordinal
            check(view.performItemClick(view.getChildAt(row), row, view.getItemIdAtPosition(row)))
        }
        when (action) {
            PinAction.CREATE -> clickDialog(R.string.pin_enable)
            PinAction.DISABLE -> clickDialog(R.string.pin_disable, android.R.id.button3)
            PinAction.CHANGE -> clickDialog(R.string.pin_change)
            else -> error("Only changing settings here")
        }
    }
    private fun done() {
        await("changed") { list()?.childCount == 2 && find(R.id.pinKeys) == null }
        click(android.R.id.button2)
    }
    private fun keys(): List<Button> = (find(R.id.pinKeys) as? ViewGroup)?.children
        ?.flatMap { (it as ViewGroup).children }?.filterIsInstance<Button>()?.toList().orEmpty()
    private fun enter(digits: List<Int>, prompt: Int = R.string.pin_verify) {
        await("keypad", 40_000) {
            text(R.id.pinPrompt) == app.getString(prompt, digits.size) && keys().firstOrNull()?.isEnabled == true
        }
        main {
            val panel = requireNotNull(find(R.id.pinChallenge))
            check((panel.rootView.layoutParams as WindowManager.LayoutParams).flags and
                WindowManager.LayoutParams.FLAG_SECURE != 0)
            val buttons = keys()
            check(buttons.size == 12 && buttons.all { it.filterTouchesWhenObscured })
            digits.forEach { digit ->
                check(buttons.single { it.text.toString() == digit.toString() }.performClick())
            }
        }
    }
    private fun setTwice(digits: List<Int>) {
        enter(digits, R.string.pin_set)
        enter(digits, R.string.pin_confirm)
        done()
    }
    private fun wrong(remaining: Int) {
        await("wrong PIN") { text(R.id.pinStatus) == app.getString(R.string.pin_wrong, remaining) }
    }
    private fun launch(extra: Intent.() -> Unit = {}) {
        val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply(extra)
        host = test.startActivitySync(intent) as MainActivity
    }
    private fun command(value: String) {
        ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(value)).use { it.readBytes() }
    }
    private fun pass(name: String) {
        output.putString(name, "PASS")
        test.sendStatus(0, Bundle().apply { putString("completed", name) })
    }

    fun firstRun() {
        test.waitForIdleSync()
        check(!PinStore.any())
        val token = "1:" + UUID.randomUUID()
        val history = "2:" + UUID.randomUUID()
        val second = "3:" + UUID.randomUUID()
        check(ForwardingRoutes.saveBotToken(app, token, history = false))
        check(ForwardingRoutes.saveBotToken(app, history, history = true))
        check(ForwardingRoutes.saveSecondBotToken(app, second))
        check(RealtimeSyncSettings.setTarget(app, "-1000000073601", token))
        val route = RealtimeSyncSettings.load(app)
        val mapping = ForwardingOptions(ForwardingMode.UNIFIED, emptyMap(),
            RealtimeTarget(-1000000073602L, RealtimeTargetKind.CHANNEL, "QA", null))
        launch()
        click(R.id.navSettings)
        manage(PinKind.ROUTES, PinAction.CREATE)
        enter(routePin, R.string.pin_set)
        enter(wrongRoute, R.string.pin_confirm)
        await("mismatch") { text(R.id.pinStatus) == app.getString(R.string.pin_mismatch) }
        check(!PinStore.any())
        setTwice(routePin)
        check(PinAccess.appOpen && !PinAccess.mayEdit(host))
        check(!ForwardingRoutes.saveBotToken(host, second, history = false))
        check(!ForwardingRoutes.saveBotToken(host, second, history = true))
        check(!ForwardingRoutes.saveSecondBotToken(host, token))
        check(!ForwardingRoutes.clearSecondBotToken(host))
        check(!ForwardingRoutes.save(host, mapping, history))
        check(!RealtimeSyncSettings.setTarget(host, null))
        check(!RealtimeSyncSettings.setSecondEnabled(host, true))
        check(!RealtimeSyncSettings.useHistory(host))
        check(RealtimeSyncSettings.load(app) == route)
        main {
            check(find(R.id.realtimeRouteCards) == null)
            val label = text(R.id.btnUnlockDestination).orEmpty()
            check("3601" in label && "-100" !in label)
        }
        click(R.id.btnSettingsBotToken)
        val primary = host.findViewById<EditText>(R.id.etToken)
        val archived = host.findViewById<EditText>(R.id.etHistoryToken)
        main {
            check(primary.text.isEmpty() && archived.text.isEmpty())
            check(find(R.id.btnBotImport) == null && find(R.id.btnBotExport) == null)
        }
        enter(wrongRoute)
        wrong(4)
        enter(routePin)
        await("token edit") { primary.isShown && primary.text.toString() == token }
        click(R.id.btnToggleToken)
        main { check(primary.transformationMethod == null && archived.text.isEmpty()) }
        click(R.id.btnBotImport)
        click(R.id.transferClose)
        click(R.id.btnRealtimeSettings)
        main { check(primary.text.isEmpty() && primary.transformationMethod != null) }
        check(!PinAccess.mayEdit(host))
        pass("pin_token_guard")
        click(R.id.btnUnlockDestination)
        enter(routePin)
        await("route editor") { find(R.id.etHomeRealtimeTarget) != null }
        check(PinAccess.mayEdit(host) && !PinAccess.mayEdit(app))
        check(RealtimeSyncSettings.setTarget(host, null))
        check(RealtimeSyncSettings.setTarget(host, requireNotNull(route.target), token))
        main { host.startActivity(Intent(host, RealtimeSettingsActivity::class.java)) }
        await("independent live editor locked") {
            active is RealtimeSettingsActivity && find(R.id.btnUnlockDestination) != null
        }
        check(!PinAccess.mayEdit(host))
        click(R.id.btnUnlockDestination)
        enter(routePin)
        await("independent live editor") { find(R.id.etHomeRealtimeTarget) != null }
        main { requireNotNull(active).finish() }
        await("return from live editor") { active === host && find(R.id.btnUnlockDestination) != null }
        click(R.id.navHome)
        check(!PinAccess.mayEdit(host))
        pass("pin_route_guard")
        click(R.id.navOverview)
        main { check(!archived.isShown && archived.text.isEmpty()) }
        click(R.id.btnForwardingSettings)
        enter(routePin)
        await("history unlock") { archived.text.toString() == history && find(R.id.historyForwardingHost) != null }
        main { check(primary.text.isEmpty()) }
        check(ForwardingRoutes.save(host, mapping, history))
        click(R.id.btnToggleHistoryToken)
        main { check(archived.transformationMethod == null) }
        click(R.id.navSettings)
        main { check(archived.text.isEmpty() && !PinAccess.mayEdit(host)) }
        pass("pin_history_guard")
        click(R.id.btnSettingsAdvanced)
        clickDialog(R.string.dev_gate_confirm)
        click(R.id.btnAdvancedSecondRoute)
        await("second locked") { active is SecondRouteActivity && find(R.id.btnUnlockDestination) != null }
        main { check(find(R.id.etSecondToken) == null && find(R.id.btnSecondTokenClear) == null) }
        click(R.id.btnUnlockDestination)
        enter(routePin)
        await("second edit") { find(R.id.btnSecondTokenClear) != null }
        main {
            check(!PinAccess.mayEdit(host))
            requireNotNull(active).finish()
        }
        await("main again") { active === host }
        click(R.id.navSettings)
        check(ForwardingRoutes.secondBotToken(app) == second)
        pass("pin_second_guard")
        manage(PinKind.APP, PinAction.CREATE)
        setTwice(appPin)
        check(PinAccess.appOpen && !PinAccess.mayEdit(host))
        main { check(host.moveTaskToBack(true)) }
        await("background") { !PinAccess.appOpen }
        main {
            check(!host.findViewById<View>(android.R.id.content).isShown)
            app.startActivity(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        await("app lock") { active is AppUnlockActivity }
        enter(wrongApp)
        wrong(4)
        check(!PinAccess.appOpen)
        enter(appPin)
        await("app open") { active is MainActivity && PinAccess.appOpen }
        host = active as MainActivity
        check(!PinAccess.mayEdit(host))
        click(R.id.navHome)
        click(R.id.navSettings)
        click(R.id.btnSettingsBotToken)
        enter(routePin)
        await("unlocked before screen off") { find(R.id.etToken) != null }
        command("input keyevent KEYCODE_SLEEP")
        try {
            await("screen off") { !PinAccess.appOpen && !PinAccess.mayEdit(host) }
            main { check(host.findViewById<EditText>(R.id.etToken).text.isEmpty()) }
        } finally {
            command("input keyevent KEYCODE_WAKEUP")
            command("wm dismiss-keyguard")
        }
        await("wake") { active is AppUnlockActivity }
        enter(appPin)
        await("editor relocked") { active === host && find(R.id.btnUnlockToken) != null }
        // A valid share needs two independent steps: unlock, then explicitly confirm.
        val created = ArrayList<android.net.Uri>()
        val shared = insertAudio(app, "lock-check.m4a", ByteArray(128) { 1 }, "audio/mp4", created)
        check(RecordingAccess.setEnabled(app, LiveRouteSlot.FIRST, true))
        main { check(host.moveTaskToBack(true)) }
        await("lock before share") { !PinAccess.appOpen }
        main {
            app.startActivity(Intent(app, RecordingShareActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                action = Intent.ACTION_SEND
                type = "audio/*"
                putExtra(Intent.EXTRA_STREAM, shared)
                clipData = android.content.ClipData.newUri(app.contentResolver, "audio", shared)
            })
        }
        await("external share lock") { active is AppUnlockActivity }
        check(!PinAccess.appOpen)
        check(SharedRecordings.files(app).isEmpty())
        enter(appPin)
        await("share after app unlock") {
            active is RecordingShareActivity && text(android.R.id.button1) == app.getString(R.string.recording_share_confirm)
        }
        check(SharedRecordings.files(app).isEmpty())
        click(android.R.id.button2)
        await("return from share") { active is MainActivity }
        check(SharedRecordings.files(app).isEmpty())
        check(RecordingAccess.setEnabled(app, LiveRouteSlot.FIRST, false))
        created.forEach { app.contentResolver.delete(it, null, null) }
        host = active as MainActivity
        pass("pin_app_lock")
        click(R.id.navSettings)
        manage(PinKind.ROUTES, PinAction.CHANGE)
        enter(wrongRoute, R.string.pin_current)
        wrong(4)
        enter(routePin, R.string.pin_current)
        setTwice(newRoute)
        manage(PinKind.ROUTES, PinAction.DISABLE)
        enter(routePin, R.string.pin_confirm_disable)
        wrong(4)
        enter(newRoute, R.string.pin_confirm_disable)
        done()
        check(!PinStore.enabled(PinKind.ROUTES) && PinStore.enabled(PinKind.APP))
        check(PinAccess.mayEdit(host))
        manage(PinKind.ROUTES, PinAction.CREATE)
        setTwice(newRoute)
        check(ForwardingRoutes.botToken(app) == token && ForwardingRoutes.historyBotToken(app) == history)
        val record = app.noBackupFilesDir.resolve("access-" + PinKind.ROUTES.name)
        val original = record.readBytes()
        try {
            record.writeBytes(original.copyOf(original.size - 1))
            check(PinStore.checkPin(PinKind.ROUTES) === PinStore.Result.Unavailable)
            check(!PinAccess.mayEdit(host))
        } finally {
            record.writeBytes(original)
        }
        pass("pin_management")
        click(R.id.btnUnlockDestination)
        // Move the fifth attempt across force-stop. This tests persisted counters even
        // when a slow AVD takes more than one cooldown to restart the process.
        repeat(4) {
            enter(wrongRoute)
            wrong(4 - it)
        }
        check(!PinAccess.mayEdit(host))
        pass("pin_throttle")
    }

    fun afterRestart() {
        test.waitForIdleSync()
        check(PinStore.enabled(PinKind.APP) && PinStore.enabled(PinKind.ROUTES))
        check(!PinAccess.appOpen)
        launch { putExtra(SyncService.EXTRA_REJECTED_TOKEN, true) }
        await("cold launch locked") { active is AppUnlockActivity && find(R.id.pinChallenge) != null }
        main {
            check(!host.findViewById<View>(android.R.id.content).isShown)
            check(host.findViewById<EditText>(R.id.etToken).text.isEmpty())
        }
        enter(appPin)
        await("notification locked") { active === host && find(R.id.btnUnlockToken) != null }
        click(R.id.btnUnlockToken)
        enter(wrongRoute)
        await("persistent throttle") {
            val label = text(R.id.pinStatus)
            (1..30).any { label == app.resources.getQuantityString(R.plurals.pin_blocked, it, it) } &&
                keys().firstOrNull()?.isEnabled == false
        }
        check(PinStore.checkPin(PinKind.ROUTES) is PinStore.Result.Wait)
        enter(newRoute)
        await("elapsed cooldown") { find(R.id.etToken) != null }
        click(R.id.navSettings)
        val nextApp = sample(PinKind.APP, 1)
        manage(PinKind.APP, PinAction.CHANGE)
        enter(appPin, R.string.pin_current)
        setTwice(nextApp)
        manage(PinKind.APP, PinAction.DISABLE)
        enter(appPin, R.string.pin_confirm_disable)
        wrong(4)
        enter(nextApp, R.string.pin_confirm_disable)
        done()
        check(PinAccess.appOpen && !PinStore.enabled(PinKind.APP) && !PinAccess.mayEdit(host))
        manage(PinKind.ROUTES, PinAction.DISABLE)
        enter(newRoute, R.string.pin_confirm_disable)
        done()
        check(!PinStore.any() && PinAccess.mayEdit(host))
        main { host.finish() }
        pass("pin_process_relocked")
    }
}
