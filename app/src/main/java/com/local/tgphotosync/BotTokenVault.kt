package com.local.tgphotosync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 机器人令牌在 SharedPreferences 中只保存 Android Keystore 加密后的密文。
 * 旧版明文仍可读取，由 [ForwardingRoutes] 在首次读取时改写为密文。
 */
internal object BotTokenVault {
    private const val PREFIX = "tgv1:"
    private const val ALIAS = "tgphotoly_bot_token_v1"
    private const val KEY_STORE = "AndroidKeyStore"
    private const val CIPHER = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private val associatedData = "tgphotoly:telegram-bot-token".toByteArray(Charsets.UTF_8)

    class VaultUnavailable : Exception("无法使用 Android 安全存储，请在手机解锁后重试。")

    fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    /** 空字符串表示未设置，保持为空，不加密。 */
    @Throws(VaultUnavailable::class)
    fun seal(token: String): String {
        if (token.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(associatedData)
            val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            check(cipher.iv.size == IV_BYTES)
            PREFIX + Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        } catch (_: GeneralSecurityException) {
            throw VaultUnavailable()
        } catch (_: IOException) {
            throw VaultUnavailable()
        } catch (_: RuntimeException) {
            throw VaultUnavailable()
        }
    }

    /**
     * 读取结果分三种（思路来自公开库 3 号修改请求）：
     * - [OpenResult.Plain]：解密成功，或旧版明文；
     * - [OpenResult.Empty]：未设置、数据损坏，或密钥已被系统永久清除，需要用户重新填写；
     * - [OpenResult.Unavailable]：安全存储暂时不可用（例如刚开机、系统密钥服务未就绪），稍后可能恢复，
     *   调用方不得据此覆盖、继承或清空已保存的数据。
     */
    sealed interface OpenResult {
        data class Plain(val value: String) : OpenResult
        data object Empty : OpenResult
        data object Unavailable : OpenResult
    }

    fun openDetailed(stored: String?): OpenResult {
        if (stored.isNullOrEmpty()) return OpenResult.Empty
        if (!isSealed(stored)) return OpenResult.Plain(stored)
        val raw = try {
            Base64.decode(stored.substring(PREFIX.length), Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return OpenResult.Empty
        }
        if (raw.size <= IV_BYTES) return OpenResult.Empty
        return try {
            val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return OpenResult.Empty
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, IV_BYTES))
            cipher.updateAAD(associatedData)
            OpenResult.Plain(cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES).toString(Charsets.UTF_8))
        } catch (_: KeyPermanentlyInvalidatedException) {
            OpenResult.Empty
        } catch (_: AEADBadTagException) {
            OpenResult.Empty
        } catch (_: GeneralSecurityException) {
            OpenResult.Unavailable
        } catch (_: IOException) {
            OpenResult.Unavailable
        } catch (_: RuntimeException) {
            OpenResult.Unavailable
        }
    }

    /** 旧版明文原样返回。解不开（无论永久还是暂时）时返回空字符串；需要区分时用 [openDetailed]。 */
    fun open(stored: String?): String? {
        if (stored == null || !isSealed(stored)) return stored
        return when (val result = openDetailed(stored)) {
            is OpenResult.Plain -> result.value
            OpenResult.Empty, OpenResult.Unavailable -> ""
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEY_STORE).apply { load(null) }

    private fun getOrCreateKey(): SecretKey {
        (keyStore().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEY_STORE).run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }
}
