package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.Proxy
import java.net.URL
import java.net.URLStreamHandler
import java.util.Base64
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal fun checkOfflineBotTransfer(test: Instrumentation, output: Bundle) {
    val app = test.targetContext
    fun offline() {
        check(app.packageName.endsWith(".preview"))
        check(Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(app.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        check(!SyncService.snapshot.running)
    }
    offline()
    // 每个脚本场景有独立进程，除断网外也拦截并统计主动发起的 HTTP(S) 请求。
    val requests = AtomicInteger()
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https" && protocol != "http") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): Nothing {
                requests.incrementAndGet()
                error("离线恢复不允许发起请求")
            }
            override fun openConnection(url: URL, proxy: Proxy): Nothing = openConnection(url)
        }
    }
    val token = "1:" + UUID.randomUUID()
    val draft = BotDraft.from(token, "https://t.me/Example_Qa")
    check(draft.address == "@example_qa" && !draft.toString().contains(token))
    fun verify(code: String, password: CharArray?) {
        val restored = OfflineBotTransfer.decode(code, password)
        check(restored.address == draft.address && restored.token == token)
    }
    fun reject(job: () -> Unit) {
        check(runCatching(job).isFailure)
    }
    fun damaged(s: String) = s.replaceRange(12, 13, if (s[12] == 'a') "b" else "a")
    val plain = OfflineBotTransfer.encode(draft, null)
    verify(plain, null)
    for (input in listOf(plain.dropLast(1), damaged(plain), plain + "=", "https://t.me/other", "",
        "TPL1U." + "x".repeat(2048), "TPL0U." + plain.drop(6), "TPL1U.%%%")) {
        reject { OfflineBotTransfer.decode(input, null) }
    }
    for (target in listOf("0", "@", "x\ny", "https://t.me.evil.invalid/abc", "bad/link")) {
        reject { BotDraft.from(token, target) }
    }
    reject { BotDraft.from("1:bad\nbot", "@test") }
    for (address in listOf("854", "-1004512", "Example_Qa")) {
        val value = BotDraft.from(token, address)
        check(OfflineBotTransfer.decode(OfflineBotTransfer.encode(value, null), null).address == value.address)
    }
    output.putString("offline_bot_envelope", "PASS")
    val password = ("换机 " + UUID.randomUUID()).toCharArray()
    val locked = OfflineBotTransfer.encode(draft, password)
    check(OfflineBotTransfer.needsPassword(locked) && token !in locked)
    check(locked != OfflineBotTransfer.encode(draft, password))
    verify(locked, password)
    reject { OfflineBotTransfer.decode(locked, null) }
    reject { OfflineBotTransfer.decode(plain, password) }
    reject { OfflineBotTransfer.decode(locked, UUID.randomUUID().toString().toCharArray()) }
    reject { OfflineBotTransfer.decode(damaged(locked), password) }
    reject { OfflineBotTransfer.decode(locked.replaceFirst("TPL1P.", "TPL1U."), null) }
    reject { OfflineBotTransfer.encode(draft, charArrayOf()) }
    reject { OfflineBotTransfer.encode(draft, CharArray(20) { ' ' }) }
    val longest = BotDraft.from("1:" + "a".repeat(510), "q".repeat(32))
    val large = OfflineBotTransfer.encode(longest, password)
    check(large.length <= OfflineBotTransfer.MAX_CODE)
    check(OfflineBotTransfer.decode(large, password).token == longest.token)
    password.fill('\u0000')
    output.putString("offline_bot_locked", "PASS")
    // 固定种子只造扫码图案，不含令牌或可导入的配置。覆盖曾经无法定位或解码的短码和长码。
    fun pattern(data: ByteArray): String {
        val prefix = if (data.size == 62) "TPL1U." else "TPL1P."
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }
    fun roundTrip(code: String) {
        val size = 768
        val bitmap = checkNotNull(verifiedTransferQr(code))
        check(bitmap.width == size && bitmap.height == size)
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        val source = RGBLuminanceSource(size, size, pixels)
        check(QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text == code)
        bitmap.recycle()
    }
    for (code in listOf(plain, locked, large)) roundTrip(code)
    output.putString("offline_bot_qr", "PASS")
    for ((length, seed) in listOf(62 to 89L, 94 to 4L, 589 to 38L)) {
        roundTrip(pattern(ByteArray(length).also { Random(seed).nextBytes(it) }))
    }
    // 复跑 3,000 个合成样本中原先无法识别的 42 个。只保留种子和位置，不保存图片或恢复码。
    val samples = listOf(
        62 to setOf(197, 306, 544, 954),
        94 to setOf(39, 459, 516, 579, 580, 704, 770, 903, 967),
        589 to setOf(127, 165, 233, 236, 284, 288, 426, 462, 480, 481, 483, 486, 526, 527, 546,
            578, 606, 640, 646, 671, 701, 702, 738, 822, 865, 885, 891, 919, 922)
    )
    val random = Random(4273149L)
    for ((length, rows) in samples) {
        val data = ByteArray(length)
        repeat(1000) { index ->
            random.nextBytes(data)
            if (index in rows) roundTrip(pattern(data))
        }
    }
    check(verifiedTransferQr("x".repeat(4096)) == null)
    output.putString("offline_bot_qr_masks", "PASS")
    checkTransferUi(test, output, draft, plain, locked)
    offline()
    check(requests.get() == 0)
    output.putString("offline_bot_no_network", "PASS")
}

private fun checkTransferUi(test: Instrumentation, output: Bundle, draft: BotDraft, plain: String, locked: String) {
    val app = test.targetContext
    check(ForwardingRoutes.botToken(app).isEmpty())
    val originalHistory = ForwardingRoutes.historyBotToken(app)
    val originalSecond = ForwardingRoutes.secondBotToken(app)
    val route = RealtimeSyncSettings.load(app)
    val activity = test.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun main(block: () -> Unit) {
        var result = Result.success(Unit)
        test.runOnMainSync { result = runCatching(block) }
        result.getOrThrow()
    }
    fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        do {
            var done = false
            main { done = condition() }
            if (done) return
            Thread.sleep(60)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("换机界面等待超时 $label")
    }
    fun panel(): View? = WindowInspector.getGlobalWindowViews().firstOrNull {
        it.isShown && it.findViewById<View>(R.id.transferAction) != null
    }
    fun click(id: Int) {
        val view = (panel() ?: activity.window.decorView).findViewById<View>(id)
        check(view.isShown && view.isEnabled && view.performClick())
    }
    fun input(id: Int): EditText = requireNotNull(panel()).findViewById(id)
    fun verifyWindow() {
        val flags = (requireNotNull(panel()).layoutParams as WindowManager.LayoutParams).flags
        check(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        check(!input(R.id.transferPassword).isSaveEnabled && !input(R.id.transferInput).isSaveEnabled)
    }
    fun close() {
        main { click(R.id.transferClose) }
        await("关闭") { panel() == null }
        test.waitForIdleSync()
    }
    val token = activity.findViewById<EditText>(R.id.etToken)
    val target = activity.findViewById<EditText>(R.id.etHomeRealtimeTarget)
    try {
        main { click(R.id.btnHomeLiveRouteSettings) }
        await("设置") { activity.findViewById<View>(R.id.btnSettingsBotToken).isShown }
        main { click(R.id.btnSettingsBotToken) }
        await("令牌") { token.isShown }
        main { click(R.id.btnBotImport) }
        await("导入") { panel() != null }
        main {
            verifyWindow()
            input(R.id.transferInput).setText(locked)
            check(input(R.id.transferPassword).isShown)
            input(R.id.transferPassword).setText(UUID.randomUUID().toString())
            click(R.id.transferAction)
        }
        await("错密") { panel()?.findViewById<View>(R.id.transferError)?.isShown == true }
        main {
            check(token.text.isEmpty() && target.text.isEmpty())
            input(R.id.transferInput).setText(plain)
            check(!input(R.id.transferPassword).isShown && input(R.id.transferPassword).length() == 0)
            click(R.id.transferAction)
        }
        await("预览") { panel()?.findViewById<TextView>(R.id.transferAction)?.text == app.getString(R.string.transfer_fill) }
        main {
            val summary = requireNotNull(panel()).findViewById<TextView>(R.id.transferDetails).text.toString()
            check("t.me/example_qa" in summary && draft.token !in summary)
        }
        close()
        main {
            check(token.text.isEmpty() && target.text.isEmpty())
            click(R.id.btnBotImport)
        }
        await("再次导入") { panel() != null }
        main {
            input(R.id.transferInput).setText(plain)
            click(R.id.transferAction)
        }
        await("确认") { panel()?.findViewById<TextView>(R.id.transferAction)?.text == app.getString(R.string.transfer_fill) }
        main { click(R.id.transferAction) }
        test.waitForIdleSync()
        main {
            check(token.text.toString() == draft.token && target.text.toString() == "t.me/example_qa")
            check(ForwardingRoutes.botToken(app).isEmpty() && RealtimeSyncSettings.load(app) == route)
            click(R.id.btnBotExport)
        }
        await("生成") { panel() != null }
        val pass = UUID.randomUUID().toString()
        main {
            verifyWindow()
            check(requireNotNull(panel()).findViewById<CheckBox>(R.id.transferLock).isChecked)
            input(R.id.transferPassword).setText(pass)
            click(R.id.transferAction)
            check(requireNotNull(panel()).findViewById<View>(R.id.transferError).isShown)
            input(R.id.transferRepeat).setText(pass)
            click(R.id.transferAction)
            check(!requireNotNull(panel()).findViewById<View>(R.id.transferAction).isEnabled)
        }
        await("生成二维码") { panel()?.findViewById<ImageView>(R.id.transferQr)?.drawable != null }
        var code = ""
        main {
            val root = requireNotNull(panel())
            code = root.findViewById<TextView>(R.id.transferResult).text.toString()
            check(OfflineBotTransfer.needsPassword(code) && draft.token !in code)
            check(input(R.id.transferPassword).text.isEmpty() && input(R.id.transferRepeat).text.isEmpty())
            click(R.id.transferAction)
            val clip = app.getSystemService(ClipboardManager::class.java)
            check(clip.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            check(clip.primaryClip?.getItemAt(0)?.text.toString() == code)
            clip.clearPrimaryClip()
        }
        close()
        check(OfflineBotTransfer.decode(code, pass.toCharArray()).token == draft.token)
        main { click(R.id.btnBotExport) }
        await("无密码生成") { panel() != null }
        main {
            val toggle = requireNotNull(panel()).findViewById<CheckBox>(R.id.transferLock)
            check(toggle.isShown && toggle.isEnabled && toggle.isChecked)
            toggle.performClick()
            check(!toggle.isChecked)
            check(!input(R.id.transferPassword).isShown)
            click(R.id.transferAction)
        }
        await("无密码提示") { panel()?.findViewById<TextView>(R.id.transferResult)?.isShown == true }
        main {
            val root = requireNotNull(panel())
            check(root.findViewById<TextView>(R.id.transferResult).text.toString() == plain)
            check(!root.findViewById<View>(R.id.transferAction).isShown)
            check(root.findViewById<TextView>(R.id.transferHint).text == app.getString(R.string.transfer_warning))
        }
        close()
        main {
            target.setText("")
            token.setText("")
            click(R.id.btnBotImport)
        }
        await("加密导入") { panel() != null }
        main {
            input(R.id.transferInput).setText(code)
            input(R.id.transferPassword).setText(pass)
            click(R.id.transferAction)
        }
        await("解锁") { panel()?.findViewById<TextView>(R.id.transferAction)?.text == app.getString(R.string.transfer_fill) }
        main { click(R.id.transferAction) }
        test.waitForIdleSync()
        main {
            check(token.text.toString() == draft.token && target.text.toString() == "t.me/example_qa")
            click(R.id.btnSaveSettings)
            click(R.id.btnRealtimeSettings)
            check(target.text.toString() == "t.me/example_qa")
        }
        check(ForwardingRoutes.botToken(app) == draft.token)
        val prefs = app.getSharedPreferences(SyncConfig.PREFS_NAME, Context.MODE_PRIVATE)
        check(BotTokenVault.isSealed(prefs.getString(SyncConfig.KEY_TOKEN, null)))
        check(prefs.all.values.none { it.toString().contains(draft.token) || it.toString().contains(code) })
        check(ForwardingRoutes.historyBotToken(app) == originalHistory)
        check(ForwardingRoutes.secondBotToken(app) == originalSecond)
        check(RealtimeSyncSettings.load(app).target == route.target)
        check(runCatching { RealtimeSyncSettings.activeConfig(app) }.isFailure)
        main { click(R.id.btnSettingsBotToken) }
        await("已保存令牌") { token.isShown }
        main { click(R.id.btnBotImport) }
        await("退入后台") { panel() != null }
        main {
            input(R.id.transferInput).setText(code)
            input(R.id.transferPassword).setText(pass)
            activity.moveTaskToBack(true)
        }
        await("退到后台时不保留恢复窗口") { panel() == null }
        check(ForwardingRoutes.botToken(app) == draft.token)
        output.putString("offline_bot_ui", "PASS")
    } finally {
        main { activity.finish() }
    }
}
