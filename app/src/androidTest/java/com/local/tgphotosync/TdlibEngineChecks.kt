package com.local.tgphotosync

import android.app.Instrumentation
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import org.drinkless.tdlib.TdApi
import java.io.Closeable
import java.io.File

/**
 * 增强通道离线检查：TDLib 能在模拟器加载；MTProxy 链接解析与校验；应用密钥加密保存；
 * 引擎启动后参数被接受、进入机器人登录步骤；MTProxy 与「跟随网络设置」真正写入 TDLib；断网时给出中文原因。
 */
internal fun checkTdlibEngine(test: Instrumentation, output: Bundle) {
    val ctx = test.targetContext
    check(Build.VERSION.SDK_INT >= 30 && Build.HARDWARE == "ranchu")
    check(ctx.packageName == "com.local.tgphotosync.preview")
    check(Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(ctx.getSystemService(ConnectivityManager::class.java).activeNetwork == null)

    check(TdlibEngine.available()) { "TDLib 没能在模拟器上加载" }

    // MTProxy 链接与手动填写校验。
    val secret = "ee" + "0123456789abcdef0123456789abcdef" + "6578616d706c652e636f6d"
    check(parseMtProxyLink("tg://proxy?server=192.0.2.10&port=443&secret=$secret") == MtProxy("192.0.2.10", 443, secret))
    check(parseMtProxyLink("https://t.me/proxy?server=mt.example.com&port=8443&secret=dd0123456789abcdef0123456789abcdef") ==
        MtProxy("mt.example.com", 8443, "dd0123456789abcdef0123456789abcdef"))
    // Base64 写法的密钥含「+」时，不能被当成空格。
    check(parseMtProxyLink("tg://proxy?server=192.0.2.11&port=443&secret=ABCD+efgh/ijklmnopqrstuvw")?.secret ==
        "ABCD+efgh/ijklmnopqrstuvw") { "MTProxy 密钥里的「+」被解析成了空格" }
    check(parseMtProxyLink("https://t.me/socks?server=a&port=1") == null)
    check(parseMtProxyLink("tg://proxy?server=a&secret=b") == null) { "缺少端口应识别失败" }
    check(parseMtProxyLink("ss://abc@192.0.2.1:1#a") == null)
    check(validateMtProxy(MtProxy("192.0.2.10", 443, secret)) == null)
    check(validateMtProxy(MtProxy("192.0.2.10", 70000, secret)) != null)
    check(validateMtProxy(MtProxy("bad host!", 443, secret)) != null)
    check(validateMtProxy(MtProxy("192.0.2.10", 443, "短")) != null)
    val mtproxyHint = (ClashProfile.classify("tg://proxy?server=192.0.2.10&port=443&secret=$secret") as ClashImport.Unsupported).reason
    check("增强通道" in mtproxyHint) { "内置代理页应引导到增强通道：$mtproxyHint" }
    output.putString("tdlib_links", "PASS: TDLib 在模拟器加载成功；MTProxy 链接解析与填写校验正确，内置代理页会引导到增强通道")

    val token = "123456789:OnlyForOfflineFixtureABCDEFGHIJKLMNOP"
    Closeable {
        TdlibEngine.close()
        TdlibSettings.clear(ctx)
        File(ctx.filesDir, "tdlib").deleteRecursively()
        ctx.getSharedPreferences("telegram_network", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }.use {
        check(ForwardingRoutes.saveBotToken(ctx, token, history = false))
        check(TdlibSettings.saveCredentials(ctx, "abc", "0123456789abcdef0123456789abcdef") != null)
        check(TdlibSettings.saveCredentials(ctx, "123456", "不是密钥") != null)
        val hash = "0123456789abcdef0123456789abcdef"
        check(TdlibSettings.saveCredentials(ctx, " 123456 ", hash.uppercase()) == null)
        check(TdlibSettings.apiId(ctx) == 123456 && TdlibSettings.apiHash(ctx) == hash)
        val stored = TdlibSettings.prefs(ctx).getString("api_hash", null).orEmpty()
        check(stored.startsWith("tgv1:") && hash !in stored) { "应用密钥没有加密保存" }
        check(TdlibSettings.saveMtProxy(ctx, MtProxy("192.0.2.10", 443, secret)) == null)
        check(secret !in TdlibSettings.prefs(ctx).all.values.joinToString()) { "MTProxy 密钥没有加密保存" }
        output.putString("tdlib_settings", "PASS: 应用编号与密钥校验正确，密钥和 MTProxy 密钥均加密保存")

        // 模拟旧版留下的未加密数据库目录：首次生成数据库密钥时应整个清掉。
        val legacyDir = File(ctx.filesDir, "tdlib/legacy-unencrypted").apply { mkdirs() }
        File(legacyDir, "td.binlog").writeText("旧版未加密数据库")
        check(TdlibSettings.prefs(ctx).getString("db_key", null) == null) { "测试开始前不应已有数据库密钥" }

        // 模拟上一进程已提交密钥、尚未清理旧缓存。单独读到密钥不代表迁移已完成。
        val interrupted = checkNotNull(TdlibSettings.databaseKey(ctx))
        check(!TdlibEngine.isDatabaseKeyError("Failed to open database: database is locked"))
        check(!TdlibEngine.isDatabaseKeyError("Failed to open database: No space left on device"))
        check(interrupted.fresh && !checkNotNull(TdlibSettings.databaseKey(ctx)).fresh)
        check(!TdlibSettings.migrateCache(ctx) { false }) { "清理失败不能放行" }
        check(!TdlibSettings.migrateCache(ctx) { false }) { "失败后必须继续重试清理" }
        check(legacyDir.exists())
        val sibling = File(ctx.filesDir, "qa-unrelated").apply { writeText("keep") }

        // 断网：参数被接受并进入机器人登录步骤，MTProxy 已写入 TDLib，给出中文原因。
        val offline = runCatching { TdlibEngine.connect(ctx, timeoutMs = 8_000) }.exceptionOrNull()
        check(offline is TdlibFailure && offline.raw == "TIMEOUT") { "断网时应超时：$offline" }
        check(offline.message == "手机没有网络，请连接网络后重试" || offline.message!!.startsWith("连不上")) { "断网原因不符：${offline.message}" }
        val auth = TdlibEngine.authorizationState()
        check(auth is TdApi.AuthorizationStateWaitPhoneNumber) { "参数没有被接受：$auth" }
        val proxies = TdlibEngine.query(TdApi.GetProxies()).proxies
        check(proxies.size == 1 && proxies[0].isEnabled && proxies[0].proxy.server == "192.0.2.10" &&
            proxies[0].proxy.port == 443 && proxies[0].proxy.type is TdApi.ProxyTypeMtproto) { "MTProxy 没有写入 TDLib" }

        // 改为跟随网络设置（直连）：TDLib 里不再有启用的代理。
        check(TdlibSettings.saveFollowNetwork(ctx))
        runCatching { TdlibEngine.connect(ctx, timeoutMs = 3_000) }
        check(TdlibEngine.query(TdApi.GetProxies()).proxies.none { it.isEnabled }) { "改为直连后仍有启用的代理" }
        // 改为跟随网络设置（HTTP 代理）：写入 HTTP 代理。
        TelegramRouteSettings(ctx).save(TelegramRouteConfig(TelegramRouteMode.NODE_ONLY, "192.0.2.20", 8080))
        runCatching { TdlibEngine.connect(ctx, timeoutMs = 3_000) }
        val http = TdlibEngine.query(TdApi.GetProxies()).proxies.single { it.isEnabled }
        check(http.proxy.server == "192.0.2.20" && http.proxy.port == 8080 && http.proxy.type is TdApi.ProxyTypeHttp)
        // 更换令牌后重新建立会话：回调线程已在运行，新客户端的首个状态更新最容易早于创建函数返回，
        // 连续换三次都必须重新进入机器人登录步骤，不能卡在等待参数。
        for (round in 1..3) {
            check(ForwardingRoutes.saveBotToken(ctx, "12345678$round:OnlyForOfflineFixtureABCDEFGHIJKLMNO$round", history = false))
            runCatching { TdlibEngine.connect(ctx, timeoutMs = 4_000) }
            val state = TdlibEngine.authorizationState()
            check(state is TdApi.AuthorizationStateWaitPhoneNumber) { "第 $round 次更换令牌后没有进入登录步骤：$state" }
        }
        output.putString("tdlib_offline_engine", "PASS: 引擎启动并进入机器人登录步骤；MTProxy、直连、HTTP 代理三种路线都正确写入 TDLib；连续更换令牌三次都能重新登录；断网时提示「${offline.message}」")

        // 本地数据库加密：密钥随机生成、只以密文保存，重复读取不变；旧版未加密目录已被清掉。
        check(!legacyDir.exists()) { "首次生成数据库密钥后，旧版未加密的数据库目录应被清掉" }
        check(sibling.readText() == "keep")
        sibling.delete()
        check(TdlibSettings.migrateCache(ctx) { error("已完成的迁移不能重复清理") })
        check(interrupted.bytes.contentEquals(checkNotNull(TdlibSettings.databaseKey(ctx)).bytes))
        output.putString("tdlib_resume_cleanup", "PASS")
        val storedKey = TdlibSettings.prefs(ctx).getString("db_key", null).orEmpty()
        check(BotTokenVault.isSealed(storedKey)) { "数据库密钥没有加密保存" }
        val key1 = checkNotNull(TdlibSettings.databaseKey(ctx))
        val key2 = checkNotNull(TdlibSettings.databaseKey(ctx))
        check(!key1.fresh && !key2.fresh && key1.bytes.size == 32 && key1.bytes.contentEquals(key2.bytes)) { "数据库密钥不稳定" }
        check(Base64.encodeToString(key1.bytes, Base64.NO_WRAP) !in storedKey)
        // 数据库与密钥对不上（模拟文件损坏或密钥被替换）：自动清空当前令牌的数据库，重建一次后照常进入登录步骤。
        TdlibEngine.close()
        val wrong = Base64.encodeToString(ByteArray(32) { 7 }, Base64.NO_WRAP)
        check(TdlibSettings.prefs(ctx).edit().putString("db_key", BotTokenVault.seal(wrong)).commit())
        // 每个令牌的数据库目录放一个标记：重建只清空当前令牌的目录，其余目录保留。
        val tokenDirs = File(ctx.filesDir, "tdlib").listFiles().orEmpty().filter { it.isDirectory }
        check(tokenDirs.size >= 2) { "此前更换过令牌，应有多个数据库目录：${tokenDirs.size}" }
        tokenDirs.forEach { File(it, "qa-marker").writeText("重建前") }
        val rebuilt = runCatching { TdlibEngine.connect(ctx, timeoutMs = 8_000) }.exceptionOrNull()
        check(rebuilt is TdlibFailure && rebuilt.raw == "TIMEOUT") { "密钥对不上时应自动重建后照常进入登录：$rebuilt / ${(rebuilt as? TdlibFailure)?.raw}" }
        val cleared = tokenDirs.count { !File(it, "qa-marker").exists() }
        check(cleared == 1) { "密钥对不上时应只重建当前令牌的数据库目录，实际清空了 $cleared 个" }
        check(TdlibEngine.authorizationState() is TdApi.AuthorizationStateWaitPhoneNumber) { "重建后没有进入登录步骤" }
        // 安全存储读不到旧密钥（密钥被系统永久清除）：生成新密钥并清空全部数据库，同样能重新登录。
        TdlibEngine.close()
        check(TdlibSettings.prefs(ctx).edit().putString("db_key", "tgv1:AAAA").commit())
        val regenerated = runCatching { TdlibEngine.connect(ctx, timeoutMs = 8_000) }.exceptionOrNull()
        check(regenerated is TdlibFailure && regenerated.raw == "TIMEOUT") { "密钥失效后应重新生成并照常进入登录：$regenerated" }
        check(TdlibSettings.prefs(ctx).getString("db_key", null) != "tgv1:AAAA") { "失效的密钥没有被替换" }
        output.putString("tdlib_db_encryption", "PASS: 数据库密钥随机生成并加密保存，重复读取一致；首次加密时清掉旧版未加密目录；密钥对不上或失效时自动重建并重新登录")
    }
}
