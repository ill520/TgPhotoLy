package com.local.tgphotosync

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 设置访问密码。
 *
 * 只保存 PBKDF2 派生出的摘要与随机盐，不保存明文。密码一旦设置，进入设置区（含令牌、
 * 高级功能、权限等子页面与相关页面）都必须先通过校验；校验状态只在进程内有效，
 * 退出设置区或离开应用即重新上锁。
 */
internal object SettingsPasscode {
    private const val PREFS = "guard_access"
    private const val KEY_HASH = "passcode_hash"
    private const val KEY_SALT = "passcode_salt"
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256

    const val MIN_LENGTH = 4
    const val MAX_LENGTH = 32

    /** 本次进程内是否已通过校验；不写入磁盘，进程结束即失效。 */
    @Volatile
    var unlocked: Boolean = false

    /** 仅离线仪器测试使用：置为 true 后跳过校验，不影响正式安装包。 */
    @Volatile
    var bypassForTests: Boolean = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasPasscode(context: Context): Boolean = prefs(context).getString(KEY_HASH, null) != null

    fun setPasscode(context: Context, passcode: String): Boolean {
        if (passcode.length !in MIN_LENGTH..MAX_LENGTH) return false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hash = derive(passcode, salt) ?: return false
        return prefs(context).edit()
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .commit()
    }

    fun verify(context: Context, passcode: String): Boolean {
        if (passcode.isEmpty()) return false
        val prefs = prefs(context)
        val salt = prefs.getString(KEY_SALT, null)?.let { decode(it) } ?: return false
        val expected = prefs.getString(KEY_HASH, null)?.let { decode(it) } ?: return false
        val actual = derive(passcode, salt) ?: return false
        return MessageDigest.isEqual(expected, actual)
    }

    fun changePasscode(context: Context, current: String, next: String): Boolean =
        verify(context, current) && setPasscode(context, next)

    fun lock() {
        unlocked = false
    }

    fun clearForTests(context: Context) {
        prefs(context).edit().clear().commit()
        unlocked = false
    }

    private fun decode(value: String): ByteArray? =
        runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrNull()

    private fun derive(passcode: String, salt: ByteArray): ByteArray? = try {
        val spec = PBEKeySpec(passcode.toCharArray(), salt, ITERATIONS, KEY_BITS)
        try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    } catch (_: Exception) {
        null
    }
}
