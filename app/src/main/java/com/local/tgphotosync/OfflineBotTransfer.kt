package com.local.tgphotosync

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 只能填入主窗口的两个草稿。没有“已核验”、来源、权限或自动启动字段。 */
internal class BotDraft private constructor(val token: String, val address: String) {
    override fun toString() = "BotDraft(redacted)"

    companion object {
        fun from(token: String, address: String): BotDraft {
            val normalized = requireNotNull(normalizeHomeRealtimeTarget(address))
            return BotDraft(SyncConfig.validateToken(token), normalized)
        }
    }
}

/**
 * 不依赖设备、服务器或静态密钥。无密码版是持有者凭据，校验码只防抄错。
 * 严格区分两个版本；带密码版解密失败绝不退回无密码读取。
 */
internal object OfflineBotTransfer {
    private const val LOCKED = "TPL1P."
    private const val PORTABLE = "TPL1U."
    private const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    private const val CHECK = 12
    private const val MIN_BODY = 5
    private const val MAX_BODY = 512 + 1 + 80
    const val MAX_CODE = 860
    const val MIN_PASSWORD = 12
    const val MAX_PASSWORD = 128
    private val random = SecureRandom()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    fun needsPassword(code: String): Boolean = code.startsWith(LOCKED)

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iv: ByteArray): Cipher {
        require(password.size in MIN_PASSWORD..MAX_PASSWORD && password.any { !it.isWhitespace() })
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD(LOCKED.toByteArray(Charsets.US_ASCII))
            }
        } finally {
            key.fill(0)
        }
    }

    private fun checksum(body: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(PORTABLE.toByteArray(Charsets.US_ASCII))
        digest(body).copyOf(CHECK)
    }

    fun encode(draft: BotDraft, password: CharArray?): String {
        val body = (draft.token + "\n" + draft.address).toByteArray(Charsets.US_ASCII)
        try {
            if (password == null) {
                val bytes = body + checksum(body)
                return try { PORTABLE + base64.encodeToString(bytes) } finally { bytes.fill(0) }
            }
            val salt = ByteArray(SALT).also(random::nextBytes)
            val iv = ByteArray(IV).also(random::nextBytes)
            val encrypted = cipher(Cipher.ENCRYPT_MODE, password, salt, iv).doFinal(body)
            return LOCKED + base64.encodeToString(salt + iv + encrypted)
        } finally {
            body.fill(0)
        }
    }

    fun decode(code: String, password: CharArray?): BotDraft {
        require(code.length <= MAX_CODE)
        val locked = needsPassword(code)
        require(locked || code.startsWith(PORTABLE))
        require(locked == (password != null))
        val data = code.substring(if (locked) LOCKED.length else PORTABLE.length)
        val raw = Base64.getUrlDecoder().decode(data)
        try {
            require(base64.encodeToString(raw) == data)
            val offset = SALT + IV
            val bodySize = raw.size - (if (locked) offset + TAG else CHECK)
            require(bodySize in MIN_BODY..MAX_BODY)
            val body = if (locked) {
                val salt = raw.copyOfRange(0, SALT)
                val iv = raw.copyOfRange(SALT, offset)
                cipher(Cipher.DECRYPT_MODE, requireNotNull(password), salt, iv)
                    .doFinal(raw, offset, raw.size - offset)
            } else {
                raw.copyOf(bodySize)
            }
            try {
                if (!locked) require(MessageDigest.isEqual(checksum(body), raw.copyOfRange(bodySize, raw.size)))
                val fields = body.toString(Charsets.US_ASCII).split('\n', limit = 3)
                require(fields.size == 2)
                return BotDraft.from(fields[0], fields[1]).also {
                    require(it.token == fields[0] && it.address == fields[1])
                }
            } finally {
                body.fill(0)
            }
        } finally {
            raw.fill(0)
        }
    }
}
