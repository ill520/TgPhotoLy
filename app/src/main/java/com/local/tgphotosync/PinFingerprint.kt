package com.local.tgphotosync

import android.annotation.SuppressLint
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * 用指纹代替输入密码。每把锁各有一个系统安全区里的密钥，只有本次指纹核对通过才能使用一次，
 * 再用它确认本机保存的凭证与当前密码对应。密码始终可用；密码改动、手机指纹增减都会使凭证失效。
 * 指纹本身由系统保管和核对，应用拿不到。读写凭证只在 [worker] 上进行。
 */
internal object PinFingerprint {
    enum class Support { READY, NOT_ENROLLED, UNAVAILABLE }

    private const val ANDROID_STORE = "AndroidKeyStore"
    private const val ALGORITHM = KeyProperties.KEY_ALGORITHM_HMAC_SHA256
    private const val TAG_SIZE = 32
    private lateinit var app: Application
    @Volatile private var active = emptySet<PinKind>()
    val worker = Executors.newSingleThreadExecutor()

    fun init(application: Application) {
        app = application
        active = PinKind.entries.filter { file(it).baseFile.exists() }.toSet()
    }

    private fun file(kind: PinKind) = AtomicFile(File(app.noBackupFilesDir, "fingerprint-" + kind.name))
    private fun alias(kind: PinKind) = "TgPhotoLy.fingerprint.v1." + kind.name

    fun enabled(kind: PinKind) = kind in active && PinStore.enabled(kind)

    /** Android 8 没有统一的指纹弹窗，不提供此选项。 */
    fun support(context: Context): Support {
        if (Build.VERSION.SDK_INT < 28 || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT))
            return Support.UNAVAILABLE
        if (Build.VERSION.SDK_INT < 29) return Support.READY // 是否录入由打开开关时的弹窗核对。
        val manager = context.getSystemService(BiometricManager::class.java) ?: return Support.UNAVAILABLE
        @Suppress("DEPRECATION")
        val status = if (Build.VERSION.SDK_INT >= 30) manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            else manager.canAuthenticate()
        return when (status) {
            BiometricManager.BIOMETRIC_SUCCESS -> Support.READY
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> Support.NOT_ENROLLED
            else -> Support.UNAVAILABLE
        }
    }

    /** 新建密钥并返回等待指纹授权的计算器。手机没有录入指纹时系统会拒绝创建。 */
    @RequiresApi(28)
    fun prepareNew(kind: PinKind): Mac {
        clear(kind)
        val spec = KeyGenParameterSpec.Builder(alias(kind), KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256).setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        val key = KeyGenerator.getInstance(ALGORITHM, ANDROID_STORE).run {
            init(spec.build())
            generateKey()
        }
        return Mac.getInstance(ALGORITHM).apply { init(key) }
    }

    /** 已开启时返回等待授权的计算器。手机指纹有变动时密钥永久失效，此时关闭指纹并返回空。 */
    fun prepare(kind: PinKind): Mac? {
        if (!enabled(kind)) return null
        return try {
            val store = KeyStore.getInstance(ANDROID_STORE).apply { load(null) }
            val key = store.getKey(alias(kind), null) as? SecretKey
            if (key == null) {
                clear(kind)
                null
            } else Mac.getInstance(ALGORITHM).apply { init(key) }
        } catch (_: KeyPermanentlyInvalidatedException) {
            clear(kind)
            null
        }
    }

    fun save(kind: PinKind, verifier: ByteArray, authorized: Mac) {
        val tag = authorized.doFinal(verifier)
        val target = file(kind)
        val output = target.startWrite()
        try {
            output.write(tag)
            output.fd.sync()
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
        check(target.readFully().contentEquals(tag))
        active = active + kind
    }

    /** 指纹通过后的最后一步：凭证必须与当前密码对应。 */
    fun matches(kind: PinKind, verifier: ByteArray, authorized: Mac): Boolean {
        val saved = file(kind).readFully()
        return saved.size == TAG_SIZE && MessageDigest.isEqual(saved, authorized.doFinal(verifier))
    }

    fun clear(kind: PinKind) {
        active = active - kind
        file(kind).delete()
        try {
            KeyStore.getInstance(ANDROID_STORE).apply { load(null) }.deleteEntry(alias(kind))
        } catch (_: Exception) {
            // 凭证文件已删除，残留密钥单独不能解锁。
        }
    }
}

/** 一次指纹弹窗。离开页面或锁屏时必须 [cancel]，之后到达的结果一律作废。 */
internal class FingerprintRequest(
    private val host: AppCompatActivity, private val kind: PinKind,
    private val onMessage: (String) -> Unit,
    private val onProof: (PinStore.Proof) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var signal: CancellationSignal? = null
    private var closed = false

    val available: Boolean get() = PinFingerprint.enabled(kind) && PinFingerprint.support(host) == PinFingerprint.Support.READY

    /** 用指纹解锁。 */
    fun unlock() {
        if (Build.VERSION.SDK_INT < 28 || !available) return
        ask({ PinFingerprint.prepare(kind) }, R.string.fingerprint_unlock_title,
            unavailable = R.string.fingerprint_changed) { PinStore.checkFingerprint(kind, it) }
    }

    /** 刚用密码验证过，按一次指纹把它登记下来。 */
    fun enroll(proof: PinStore.Proof) {
        if (Build.VERSION.SDK_INT < 28) return
        ask({ PinFingerprint.prepareNew(kind) }, R.string.fingerprint_enroll_title,
            unavailable = R.string.fingerprint_unavailable) { PinStore.enrollFingerprint(proof, it) }
    }

    private val waitingForScreen: Boolean
        get() = host.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    @RequiresApi(28)
    private fun ask(prepare: () -> Mac?, title: Int, unavailable: Int, finish: (Mac) -> PinStore.Result) {
        if (closed || signal != null || waitingForScreen || host.isFinishing || host.isDestroyed) return
        val current = CancellationSignal()
        signal = current
        PinFingerprint.worker.execute {
            val mac = try { prepare() } catch (_: Exception) { null }
            main.post {
                if (signal !== current) return@post
                if (mac == null) {
                    signal = null
                    onMessage(host.getString(unavailable))
                } else show(mac, title, current, finish)
            }
        }
    }

    @RequiresApi(28)
    @SuppressLint("MissingPermission")
    private fun show(mac: Mac, title: Int, current: CancellationSignal, finish: (Mac) -> PinStore.Result) {
        val executor = host.mainExecutor
        val prompt = BiometricPrompt.Builder(host).setTitle(host.getString(title))
            .setSubtitle(host.getString(kind.title))
            .setNegativeButton(host.getString(R.string.fingerprint_use_pin), executor) { _, _ -> if (signal === current) signal = null }
        if (Build.VERSION.SDK_INT >= 29) prompt.setConfirmationRequired(false)
        if (Build.VERSION.SDK_INT >= 30) prompt.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        prompt.build().authenticate(BiometricPrompt.CryptoObject(mac), current, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authorized = result.cryptoObject?.mac ?: return onAuthenticationError(-1, null)
                    PinFingerprint.worker.execute {
                        val outcome = finish(authorized)
                        main.post { if (signal === current) accept(outcome, current, 40) }
                    }
                }

                override fun onAuthenticationError(code: Int, text: CharSequence?) {
                    if (signal !== current) return
                    signal = null
                    // 主动取消不提示；连续失败被系统锁定等情况显示系统给出的原因。
                    if (code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED && code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED)
                        onMessage(text?.toString().orEmpty().ifBlank { host.getString(R.string.fingerprint_unavailable) })
                }
            })
    }

    // 部分手机的指纹弹窗会让页面短暂离开前台，等它回来再放行，最多等两秒。
    private fun accept(outcome: PinStore.Result, current: CancellationSignal, left: Int) {
        if (signal !== current) return
        if (outcome is PinStore.Result.Accepted && !host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && left > 0) {
            main.postDelayed({ accept(outcome, current, left - 1) }, 50)
            return
        }
        signal = null
        if (outcome is PinStore.Result.Accepted) onProof(outcome.proof)
        else onMessage(host.getString(R.string.fingerprint_unavailable))
    }

    /** 作废进行中的请求。之后可以再次发起。 */
    fun cancel() {
        val current = signal ?: return
        signal = null
        current.cancel()
    }

    fun close() {
        closed = true
        cancel()
    }
}
