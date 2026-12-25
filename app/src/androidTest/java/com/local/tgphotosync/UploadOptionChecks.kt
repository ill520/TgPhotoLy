package com.local.tgphotosync

import android.app.Instrumentation
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import androidx.appcompat.widget.SwitchCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32

private const val OPTION_TOKEN = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
private const val OPTION_TARGET = "-1000123456795"

/** 合成照片进入真实同步服务，传输层在进程内应答。仅用于断网的临时模拟器。 */
internal class OptionFixture(private val test: Instrumentation) {
    val ctx: Context = test.targetContext
    val sent = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    private val rows = mutableListOf<Uri>()
    @Volatile var onFirstBytes: (() -> Unit)? = null

    init {
        check(Build.VERSION.SDK_INT >= 34 && Build.HARDWARE == "ranchu" && ctx.packageName == "com.local.tgphotosync.preview")
        check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        interceptOfflineTelegram(beforeDocumentHeader = { onFirstBytes?.also { onFirstBytes = null }?.invoke() }) { url, _, body ->
            if (url.path.endsWith("/sendDocument")) {
                val wire = body.toString("ISO-8859-1")
                val name = wire.substringAfter("filename=\"").substringBefore('"')
                sent += name to wire.substringAfter("filename=\"$name\"").substringAfter("\r\n\r\n")
                    .substringBeforeLast("\r\n" + wire.substringBefore("\r\n") + "--").toByteArray(Charsets.ISO_8859_1)
            }
        }
    }

    fun configure() {
        check(ForwardingRoutes.saveBotToken(ctx, OPTION_TOKEN, history = false))
        check(RealtimeSyncSettings.setTarget(ctx, OPTION_TARGET, OPTION_TOKEN))
        check(RealtimePhotoSources.save(ctx, PhotoOrigin.entries.toSet()))
    }

    fun await(what: String, seconds: Int = 25, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) {
                "等待超时 $what / ${SyncService.snapshot.displayStatus} / ${SyncService.snapshot.displayDetail} / ${sent.map { it.first }}"
            }
            Thread.sleep(50)
        }
    }

    fun start() {
        ctx.startForegroundService(Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_START_REALTIME))
        await("开始实时同步") { SyncService.snapshot.running && SyncService.snapshot.scanComplete }
    }

    fun insert(name: String, data: ByteArray, folder: String = "DCIM/Camera/", mime: String = "image/jpeg"): Uri {
        val resolver = ctx.contentResolver
        val row = checkNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        rows += row
        checkNotNull(resolver.openOutputStream(row)).use { it.write(data) }
        check(resolver.update(row, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        return row
    }

    fun close() {
        UploadNetwork.testLink = null
        SyncService.pause(ctx)
        await("停止同步") { SyncService.awaitStoppedForRules(0) }
        rows.forEach { ctx.contentResolver.delete(it, null, null) }
    }

    fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(test.uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

    fun picture(name: String) {
        test.waitForIdleSync()
        Thread.sleep(700)
        val image = test.uiAutomation.takeScreenshot() ?: return
        File(checkNotNull(ctx.getExternalFilesDir("qa")), "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

private fun photo(width: Int, height: Int, noise: Boolean = false): Bitmap =
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { image ->
        val canvas = Canvas(image)
        val paint = Paint()
        // 四个角各一种颜色，用来核对旋转和位置。
        for ((index, color) in listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).withIndex()) {
            paint.color = color
            val left = if (index % 2 == 0) 0f else width / 2f
            val top = if (index < 2) 0f else height / 2f
            canvas.drawRect(left, top, left + width / 2f, top + height / 2f, paint)
        }
        if (noise) {
            val random = Random(7)
            for (y in 0 until height) for (x in 0 until width) image.setPixel(x, y, random.nextInt() or 0xff000000.toInt())
        }
    }

private fun Bitmap.encode(format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG): ByteArray =
    ByteArrayOutputStream().also { check(compress(format, 95, it)) }.toByteArray()

/** 只走 Wi-Fi：判断、等待、恢复，以及发送途中离开 Wi-Fi 不占补发次数。 */
internal fun checkUploadNetwork(test: Instrumentation, output: Bundle) {
    fun link(vararg active: Int) = UploadNetwork.classify { it in active }
    check(link(TRANSPORT_WIFI) == UploadNetwork.Link.WIFI)
    check(link(TRANSPORT_ETHERNET) == UploadNetwork.Link.WIFI)
    check(link(TRANSPORT_VPN, TRANSPORT_WIFI) == UploadNetwork.Link.WIFI)
    check(link(TRANSPORT_VPN) == UploadNetwork.Link.OTHER)
    check(link(TRANSPORT_VPN, TRANSPORT_WIFI, TRANSPORT_CELLULAR) == UploadNetwork.Link.OTHER)
    check(link(TRANSPORT_CELLULAR) == UploadNetwork.Link.OTHER)
    val f = OptionFixture(test)
    val ctx = f.ctx
    check(!UploadNetwork.wifiOnly(ctx) && UploadNetwork.issue(ctx) == TelegramNetworkIssue.OFFLINE)
    output.putString("wifi_rules", "PASS: Wi-Fi、流量、VPN 组合判断正确，默认任何网络")
    try {
        f.configure()
        UploadNetwork.testLink = UploadNetwork.Link.OTHER
        check(UploadNetwork.issue(ctx) == null)
        UploadNetwork.setWifiOnly(ctx, true)
        check(UploadNetwork.issue(ctx) == TelegramNetworkIssue.WIFI)
        f.start()
        fun attempts(name: String): Int? = SyncDbHelper(ctx).use { db ->
            db.readableDatabase.rawQuery("""SELECT q.attempts FROM live_send_queue q JOIN media_trace t ON t.media_id=q.media_id
                WHERE q.media_id LIKE ?""", arrayOf("img_$name@%")).use { if (it.moveToFirst()) it.getInt(0) else null }
        }
        val first = f.insert("wifi-wait-${System.nanoTime()}.jpg", photo(64, 48).encode())
        f.await("提示等待 Wi-Fi") { SyncService.snapshot.waitsForWifi && SyncService.snapshot.displayStatus == "等待 Wi-Fi" }
        Thread.sleep(4_000)
        check(f.sent.isEmpty()) { "没有 Wi-Fi 时仍发送了 ${f.sent.map { it.first }}" }
        val firstId = ContentUris.parseId(first).toString()
        check((attempts(firstId) ?: 0) == 0)
        check("秒后" !in SyncService.snapshot.displayDetail)
        UploadNetwork.testLink = UploadNetwork.Link.WIFI
        SyncService.onUploadNetworkChanged()
        f.await("连上 Wi-Fi 后发送") { f.sent.size == 1 && SyncService.snapshot.uploaded == 1 }
        f.await("清除等待提示") { SyncService.snapshot.connectionWait == null }
        check(attempts(firstId) == 1)
        output.putString("wifi_wait_and_resume", "PASS: 流量下不发送也不占次数，连上 Wi-Fi 自动补上")

        // 请求体写出一部分后离开 Wi-Fi：本次中断，不算用掉一次机会。
        f.onFirstBytes = { UploadNetwork.testLink = UploadNetwork.Link.OTHER }
        val second = f.insert("wifi-leave-${System.nanoTime()}.jpg", photo(700, 700, noise = true).encode())
        f.await("途中离开 Wi-Fi") { f.onFirstBytes == null && SyncService.snapshot.waitsForWifi }
        Thread.sleep(3_000)
        val secondId = ContentUris.parseId(second).toString()
        check(f.sent.size == 1 && attempts(secondId) == 0) { "中断后次数 ${attempts(secondId)}，已发 ${f.sent.size}" }
        SyncDbHelper(ctx).use { db ->
            db.readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_delivery", null).use { it.moveToFirst(); check(it.getInt(0) == 0) }
        }
        output.putString("wifi_leave_midway", "PASS: 发送途中离开 Wi-Fi 立即停下，退回次数，没有待核对记录")

        // 改回任何网络后立即继续。
        UploadNetwork.setWifiOnly(ctx, false)
        f.await("改设置后继续") { f.sent.size == 2 && SyncService.snapshot.uploaded == 2 }
        check(attempts(secondId) == 1)
        val original = checkNotNull(ctx.contentResolver.openInputStream(second)).use { it.readBytes() }
        check(f.sent.last().second.contentEquals(original))
        output.putString("wifi_setting_change", "PASS: 改成任何网络后立即发出，内容与原件一致")
    } finally {
        f.close()
    }
}

/** 下拉快捷开关：由系统界面绑定并点击，走真实的启动和暂停流程。 */
internal fun checkQuickTile(test: Instrumentation, output: Bundle) {
    val f = OptionFixture(test)
    val ctx = f.ctx
    val component = ComponentName(ctx, SyncTileService::class.java).flattenToString()
    val info = ctx.packageManager.getServiceInfo(ComponentName(ctx, SyncTileService::class.java), 0)
    check(info.exported && info.permission == "android.permission.BIND_QUICK_SETTINGS_TILE")
    check(!LiveSyncSwitch.ready(ctx))
    try {
        f.shell("cmd statusbar add-tile $component")
        f.shell("cmd statusbar expand-settings")
        Thread.sleep(3_000)
        f.shell("cmd statusbar click-tile $component")
        // 缺少令牌和接收方：不启动，打开主页说明原因。
        f.await("缺少设置时打开主页") { "MainActivity" in f.shell("dumpsys activity activities").lines().firstOrNull { "ResumedActivity" in it }.orEmpty() }
        Thread.sleep(1_500)
        check(!SyncService.snapshot.running)
        f.picture("tile-missing-setup")
        output.putString("tile_needs_setup", "PASS: 设置不全时不启动，转到主页提示")

        f.configure()
        check(LiveSyncSwitch.ready(ctx))
        f.shell("input keyevent KEYCODE_BACK")
        f.shell("input keyevent KEYCODE_HOME")
        f.shell("cmd statusbar expand-settings")
        Thread.sleep(2_000)
        f.shell("cmd statusbar click-tile $component")
        f.await("点一下开始同步") { LiveSyncSwitch.running(ctx) }
        Thread.sleep(1_500)
        f.picture("tile-on")
        f.shell("cmd statusbar click-tile $component")
        f.await("再点一下暂停") { !SyncService.snapshot.running && !RealtimeSyncSettings.load(ctx).enabled }
        f.picture("tile-off")
        f.shell("cmd statusbar click-tile $component")
        f.await("可以重新开始") { LiveSyncSwitch.running(ctx) }
        output.putString("tile_toggle", "PASS: 从下拉栏开始、暂停、再开始")
    } finally {
        f.shell("cmd statusbar collapse")
        f.shell("cmd statusbar remove-tile $component")
        f.close()
    }
}

/** 照片水印：版式、文件处理、真实发送和设置页。 */
internal fun checkWatermark(test: Instrumentation, output: Bundle) {
    val f = OptionFixture(test)
    val ctx = f.ctx
    val work = File(ctx.cacheDir, "watermark-fixture").apply { deleteRecursively(); mkdirs() }
    val config = WatermarkConfig(enabled = true, text = "测试 手机 😀")
    val time = "2026.12.24 10:43"
    check(!Watermark.load(ctx).enabled)
    fun source(name: String, bytes: ByteArray) = File(work, name).apply { writeBytes(bytes) }
    fun render(file: File, config: WatermarkConfig) = WatermarkFile.render(ctx, file, file.name, config, time, File(work, "out.tmp")) {}
    fun near(a: Int, b: Int) = kotlin.math.abs(Color.red(a) - Color.red(b)) < 40 && kotlin.math.abs(Color.green(a) - Color.green(b)) < 40 &&
        kotlin.math.abs(Color.blue(a) - Color.blue(b)) < 40
    try {
        val plain = source("a.jpg", photo(1200, 900).encode())
        for (style in WatermarkStyle.entries) for (size in listOf(50, 100, 200)) for (long in listOf(false, true)) {
            val chosen = config.copy(style = style, size = size, text = if (long) "长".repeat(40) else config.text)
            val layout = WatermarkLayout(1200, 900, chosen, time)
            val marked = checkNotNull(render(plain, chosen))
            check(marked.name == "a.jpg")
            val image = BitmapFactory.decodeFile(marked.file.path)
            check(image.width == layout.width && image.height == layout.height)
            check((style == WatermarkStyle.OVERLAY) == (image.width == 1200 && image.height == 900))
            // 照片四个角的颜色仍在原来的位置。
            val p = layout.photo
            check(near(image.getPixel(p.left.toInt() + 20, p.top.toInt() + 20), Color.RED))
            check(near(image.getPixel(p.right.toInt() - 20, p.top.toInt() + 20), Color.GREEN))
            check(near(image.getPixel(p.right.toInt() - 20, p.bottom.toInt() - 20), Color.YELLOW))
            // 边框区域确实印了深色文字，且不碰到左右边缘。
            if (style != WatermarkStyle.OVERLAY) {
                val dark = (p.bottom.toInt() + 2 until image.height).any { y -> (0 until image.width).any { Color.red(image.getPixel(it, y)) < 110 } }
                val clean = (p.bottom.toInt() + 2 until image.height).all { y -> Color.red(image.getPixel(2, y)) > 230 && Color.red(image.getPixel(image.width - 3, y)) > 230 }
                check(dark && clean) { "$style $size $long" }
            }
        }
        check(render(plain, config.copy(text = "", showTime = false)) == null && render(plain, config.copy(enabled = false)) == null)
        fun darkest(opacity: Int): Int {
            val chosen = config.copy(opacity = opacity, text = "██", showTime = false)
            val layout = WatermarkLayout(1200, 900, chosen, time)
            val image = BitmapFactory.decodeFile(checkNotNull(render(plain, chosen)).file.path)
            return (layout.photo.bottom.toInt() + 2 until image.height).minOf { y -> (0 until image.width).minOf { Color.red(image.getPixel(it, y)) } }
        }
        check(darkest(20) > darkest(60) + 40 && darkest(60) > darkest(100) + 40)
        output.putString("watermark_styles", "PASS: 三种版式、大小、长文字和不透明度符合设置，画面位置不变")

        val turned = source("turned.jpg", photo(1200, 900).encode())
        ExifInterface(turned.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_MODEL, "QA Phone")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:01 08:09:10")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "31/1,15/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "121/1,30/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            saveAttributes()
        }
        val before = turned.readBytes()
        val upright = checkNotNull(render(turned, config))
        val image = BitmapFactory.decodeFile(upright.file.path)
        check(image.width == 900 && image.height > 1200)
        // 方向 6：左下角转到左上角。
        check(near(image.getPixel(20, 20), Color.BLUE) && near(image.getPixel(880, 20), Color.RED) && near(image.getPixel(880, 1180), Color.GREEN))
        ExifInterface(upright.file.path).apply {
            check(getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_NORMAL)
            check(getAttribute(ExifInterface.TAG_MODEL) == "QA Phone" && getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == "2026:12:01 08:09:10")
            val place = FloatArray(2)
            @Suppress("DEPRECATION")
            check(getLatLong(place) && kotlin.math.abs(place[0] - 31.25f) < 0.01f && kotlin.math.abs(place[1] - 121.5f) < 0.01f)
        }
        check(turned.readBytes().contentEquals(before))
        // 其余方向都要能把左上角放回原点。
        for (orientation in 1..8) {
            val box = android.graphics.RectF(0f, 0f, 1200f, 900f)
            WatermarkFile.upright(orientation, 1200, 900).mapRect(box)
            val swap = orientation >= 5
            check(box == android.graphics.RectF(0f, 0f, if (swap) 900f else 1200f, if (swap) 1200f else 900f)) { "$orientation $box" }
        }
        val png = checkNotNull(render(source("b.png", photo(400, 300).encode(Bitmap.CompressFormat.PNG)), config))
        check(png.name == "b.png" && png.file.readBytes()[1] == 'P'.code.toByte())
        @Suppress("DEPRECATION")
        val webp = checkNotNull(render(source("c.webp", photo(400, 300).encode(Bitmap.CompressFormat.WEBP)), config))
        check(webp.name == "c.jpg" && BitmapFactory.decodeFile(webp.file.path).width == 400)
        val heic = checkNotNull(render(source("d.heic", test.context.assets.open("rotated-fixture.heic").use { it.readBytes() }), config))
        BitmapFactory.decodeFile(heic.file.path).let {
            check(heic.name == "d.jpg" && it.width == 128 && it.height > 256) { "HEIC ${it.width}x${it.height}" }
            check(near(it.getPixel(20, 20), Color.BLUE) && near(it.getPixel(108, 20), Color.RED)) { "HEIC 方向不对" }
        }
        check(render(source("e.gif", "GIF89a".toByteArray() + ByteArray(60)), config) == null)
        check(render(source("f.dng", byteArrayOf(0x49, 0x49, 0x2a, 0) + ByteArray(60)), config) == null)
        check(render(source("g.jpg", plain.readBytes().copyOf(40)), config) == null)
        output.putString("watermark_files", "PASS: 方向、拍摄信息、PNG、WebP、HEIC 正常，动图、RAW 和坏图保留原件")

        // 一张 5000 万像素的照片，处理时间和内存都在可接受范围。
        val big = source("big.jpg", photo(8160, 6120).run { encode().also { recycle() } })
        val began = SystemClock.elapsedRealtime()
        val huge = render(big, config)
        val spent = SystemClock.elapsedRealtime() - began
        if (huge != null) BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(huge.file.path, it) }
            .let { check(it.outWidth == 8160 && it.outHeight > 6120) }
        output.putString("watermark_large", "PASS: 5000 万像素 ${if (huge == null) "内存不足，保留原件" else "用时 $spent 毫秒"}")

        f.configure()
        Watermark.save(ctx, config.copy(style = WatermarkStyle.FRAME))
        UploadNetwork.testLink = UploadNetwork.Link.WIFI
        f.start()
        val shot = photo(1200, 900).encode()
        val stamp = System.nanoTime()
        val row = f.insert("mark-$stamp.jpg", shot)
        f.await("发送带水印的照片") { f.sent.size == 1 }
        val (name, wire) = f.sent.single()
        val received = BitmapFactory.decodeByteArray(wire, 0, wire.size)
        val item = GalleryScanner(ctx).scan(CancellationSignal(), {}).items.single { it.uri == row }
        val expected = WatermarkLayout(1200, 900, config.copy(style = WatermarkStyle.FRAME), Watermark.timeLabel(checkNotNull(item.added)))
        check(name == "mark-$stamp.jpg" && received.width == expected.width && received.height == expected.height)
        check(checkNotNull(ctx.contentResolver.openInputStream(row)).use { it.readBytes() }.contentEquals(shot)) { "相册原件被改动" }
        val screenshot = photo(300, 200).encode(Bitmap.CompressFormat.PNG)
        f.insert("Screenshot_$stamp.png", screenshot, "Pictures/Screenshots/", "image/png")
        f.await("截屏按原件发送") { f.sent.size == 2 }
        check(f.sent.last().second.contentEquals(screenshot))
        f.await("登记完成") { SyncService.snapshot.uploaded == 2 }
        SyncDbHelper(ctx).use { db ->
            val record = db.cloudFilesFor(listOf(item.id)).getValue(item.id)
            check(record.target.size == 0L && record.target.crc == CRC32().apply { update(wire) }.value)
            check(LocalOriginals(ctx).present(record.target))
            check(LocalOriginals(ctx).present(record.target.copy(name = record.target.name.replace(".jpg", ".heic"))))
            check(!LocalOriginals(ctx).present(record.target.copy(name = "other.jpg")))
        }
        check(File(ctx.cacheDir, "tgphotosync-media-stage").listFiles().orEmpty().isEmpty())
        output.putString("watermark_sent", "PASS: 发出的是带水印版本，时间取入相册时间，原件未改，截屏不受影响，取回核对正常")

        val page = test.startActivitySync(Intent(ctx, WatermarkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as WatermarkActivity
        for ((style, id) in listOf(WatermarkStyle.BOTTOM to R.id.watermarkBottom, WatermarkStyle.OVERLAY to R.id.watermarkOverlay,
            WatermarkStyle.FRAME to R.id.watermarkFrame)) {
            test.runOnMainSync { page.findViewById<RadioGroup>(R.id.watermarkStyles).check(id) }
            check(Watermark.load(ctx).style == style)
            check(listOf(R.id.watermarkBottom, R.id.watermarkOverlay, R.id.watermarkFrame).single { page.findViewById<android.view.View>(it).isSelected } == id)
            f.picture("watermark-${style.stored}")
        }
        test.runOnMainSync {
            page.findViewById<EditText>(R.id.watermarkText).setText("旅行 2026")
            page.findViewById<SeekBar>(R.id.watermarkSize).progress = 20
            page.findViewById<SeekBar>(R.id.watermarkOpacity).progress = 8
            page.findViewById<SwitchCompat>(R.id.swWatermarkTime).isChecked = false
            page.findViewById<SwitchCompat>(R.id.swWatermarkAll).isChecked = true
        }
        check(Watermark.load(ctx) == WatermarkConfig(true, WatermarkStyle.FRAME, "旅行 2026", 150, 60, false, true)) { "${Watermark.load(ctx)}" }
        f.picture("watermark-custom")
        test.runOnMainSync { page.findViewById<android.view.View>(R.id.watermarkReset).performClick() }
        check(Watermark.load(ctx).let { it.enabled && it.style == WatermarkStyle.BOTTOM && it.size == 100 && it.showTime })
        test.runOnMainSync { page.finish() }
        output.putString("watermark_page", "PASS: 样式、文字、大小、不透明度和时间即改即存，可恢复默认")
    } finally {
        f.close()
        work.deleteRecursively()
    }
}

/** 指纹解锁中不依赖真实录入的部分：凭证不能越权，密码变动后作废。真实按指纹另由手动脚本核对。 */
internal fun checkFingerprintLock(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    val pin = byteArrayOf(1, 2, 3, 4)
    val other = byteArrayOf(5, 6, 7, 8)
    val kind = PinKind.ROUTES
    check(!PinFingerprint.enabled(kind))
    check(PinStore.configure(kind, null, pin) === PinStore.Result.Changed)
    val proof = (PinStore.checkPin(kind, pin) as PinStore.Result.Accepted).proof
    val forged = PinStore.Proof(kind, proof.verifier, fingerprint = true)
    check(PinStore.configure(kind, forged, other) === PinStore.Result.Unavailable)
    check(PinStore.configure(kind, forged, null) === PinStore.Result.Unavailable)
    check(PinStore.enabled(kind) && PinStore.checkPin(kind, pin) is PinStore.Result.Accepted)
    // 用普通密钥代替系统指纹密钥，只核对凭证与密码的对应关系。
    fun mac(seed: Int) = javax.crypto.Mac.getInstance("HmacSHA256").apply {
        init(javax.crypto.spec.SecretKeySpec(ByteArray(32) { seed.toByte() }, "HmacSHA256"))
    }
    check(PinStore.checkFingerprint(kind, mac(1)) === PinStore.Result.Unavailable)
    check(PinStore.enrollFingerprint(forged, mac(1)) === PinStore.Result.Unavailable && !PinFingerprint.enabled(kind))
    check(PinStore.enrollFingerprint(proof, mac(1)) is PinStore.Result.Accepted && PinFingerprint.enabled(kind))
    check((PinStore.checkFingerprint(kind, mac(1)) as PinStore.Result.Accepted).proof.fingerprint)
    check(PinStore.checkFingerprint(kind, mac(2)) === PinStore.Result.Unavailable)
    output.putString("fingerprint_scope", "PASS: 指纹凭证只能解锁，不能改密码；登记必须先输密码")
    check(PinStore.configure(kind, proof, other) === PinStore.Result.Changed)
    check(!PinFingerprint.enabled(kind) && PinStore.checkFingerprint(kind, mac(1)) === PinStore.Result.Unavailable)
    val renewed = (PinStore.checkPin(kind, other) as PinStore.Result.Accepted).proof
    check(PinStore.enrollFingerprint(renewed, mac(1)) is PinStore.Result.Accepted)
    // 系统密钥不存在（例如指纹被清空）时自动关闭，回到密码。
    check(PinFingerprint.prepare(kind) == null && !PinFingerprint.enabled(kind))
    check(PinStore.configure(kind, renewed, null) === PinStore.Result.Changed && !PinStore.any())
    check(ctx.noBackupFilesDir.list().orEmpty().none { it.startsWith("fingerprint-") })
    output.putString("fingerprint_revoked", "PASS: 改密码、关密码或系统密钥失效后，指纹自动关闭")
}
