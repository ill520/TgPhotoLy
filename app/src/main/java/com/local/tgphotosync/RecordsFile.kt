package com.local.tgphotosync

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 不是备份记录文件，或内容不完整、密码不对。三种情况无法可靠区分，统一提示。 */
internal class RecordsFileRejected(message: String) : IOException(message)

/** 由密码得出的密钥。导出后的核对和导入前的检查会重复打开同一个文件，同一份盐只计算一次。 */
internal class RecordsKey(password: CharArray, private val rounds: Int = 600_000) {
    private val password = password.copyOf()
    private var salt = ByteArray(0)
    private var key: SecretKeySpec? = null

    init { require(password.size in OfflineBotTransfer.MIN_PASSWORD..OfflineBotTransfer.MAX_PASSWORD && password.any { !it.isWhitespace() }) }

    fun of(salt: ByteArray): SecretKeySpec {
        key?.takeIf { salt.contentEquals(this.salt) }?.let { return it }
        val spec = PBEKeySpec(password, salt, rounds, 256)
        val bytes = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
        return SecretKeySpec(bytes, "AES").also {
            bytes.fill(0)
            this.salt = salt.copyOf()
            key = it
        }
    }

    fun clear() {
        password.fill('\u0000')
        key = null
    }
}

/**
 * 备份记录文件的加密外壳。内容切成固定大小的段，逐段用 AES-GCM 加密并校验，几十万条记录也不必整个装进内存。
 * 随机数含段号和「是否最后一段」，调换、删减或截断都会校验失败。
 */
private object RecordsSeal {
    val MAGIC = "TPLREC01".toByteArray(Charsets.US_ASCII)
    const val SALT = 16
    const val PREFIX = 7
    const val TAG = 16
    const val SEGMENT = 256 * 1024

    fun cipher(mode: Int, key: SecretKeySpec, prefix: ByteArray, index: Int, last: Boolean): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            val nonce = ByteBuffer.allocate(12).put(prefix).putInt(index).put(if (last) 1 else 0).array()
            init(mode, key, GCMParameterSpec(TAG * 8, nonce))
            updateAAD(MAGIC)
        }
}

internal class SealedOutput(private val out: OutputStream, key: RecordsKey) : OutputStream() {
    private val prefix = ByteArray(RecordsSeal.PREFIX)
    private val secret: SecretKeySpec
    private val buffer = ByteArray(RecordsSeal.SEGMENT)
    private var used = 0
    private var index = 0
    private var closed = false

    init {
        val random = SecureRandom()
        val salt = ByteArray(RecordsSeal.SALT).also(random::nextBytes)
        random.nextBytes(prefix)
        secret = key.of(salt)
        out.write(RecordsSeal.MAGIC)
        out.write(salt)
        out.write(prefix)
    }

    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

    override fun write(source: ByteArray, offset: Int, length: Int) {
        var from = offset
        var left = length
        while (left > 0) {
            // 缓冲满了也先留着，等确定后面还有内容才写出，这样最后一段总能标成最后一段。
            if (used == buffer.size) seal(last = false)
            val count = minOf(left, buffer.size - used)
            source.copyInto(buffer, used, from, from + count)
            used += count
            from += count
            left -= count
        }
    }

    private fun seal(last: Boolean) {
        out.write(RecordsSeal.cipher(Cipher.ENCRYPT_MODE, secret, prefix, index++, last).doFinal(buffer, 0, used))
        used = 0
    }

    override fun flush() = Unit

    override fun close() {
        if (closed) return
        closed = true
        out.use {
            seal(last = true)
            it.flush()
        }
    }
}

internal class SealedInput(private val source: InputStream, key: RecordsKey) : InputStream() {
    private val prefix = ByteArray(RecordsSeal.PREFIX)
    private val secret: SecretKeySpec
    private var ahead: ByteArray
    private var plain = ByteArray(0)
    private var position = 0
    private var index = 0
    private var finished = false

    init {
        val magic = ByteArray(RecordsSeal.MAGIC.size)
        val salt = ByteArray(RecordsSeal.SALT)
        if (fill(magic) != magic.size || !magic.contentEquals(RecordsSeal.MAGIC) ||
            fill(salt) != salt.size || fill(prefix) != prefix.size) throw RecordsFileRejected("不是备份记录文件")
        secret = key.of(salt)
        ahead = segment()
    }

    private fun fill(target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val count = source.read(target, total, target.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }

    private fun segment(): ByteArray {
        val bytes = ByteArray(RecordsSeal.SEGMENT + RecordsSeal.TAG)
        val count = fill(bytes)
        return if (count == bytes.size) bytes else bytes.copyOf(count)
    }

    /** 每段先通过校验才交出内容。 */
    private fun advance(): Boolean {
        while (position == plain.size) {
            if (finished) return false
            val current = ahead
            ahead = if (current.size == RecordsSeal.SEGMENT + RecordsSeal.TAG) segment() else ByteArray(0)
            finished = ahead.isEmpty()
            plain = try {
                RecordsSeal.cipher(Cipher.DECRYPT_MODE, secret, prefix, index++, finished).doFinal(current)
            } catch (_: GeneralSecurityException) {
                throw RecordsFileRejected("密码不对或文件不完整")
            }
            position = 0
        }
        return true
    }

    override fun read(): Int = if (advance()) plain[position++].toInt() and 255 else -1

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!advance()) return -1
        val count = minOf(length, plain.size - position)
        plain.copyInto(target, offset, position, position + count)
        position += count
        return count
    }

    /** 压缩数据结束后，加密外壳也必须正好结束。 */
    fun requireEnd() {
        if (read() != -1) throw RecordsFileRejected("文件末尾有多余内容")
    }

    override fun close() = source.close()
}

/** 按行读取并限制长度。文件虽已通过校验，仍不能让异常内容耗尽内存。 */
internal class BoundedLines(private val input: InputStream) {
    private val buffer = ByteArray(64 * 1024)
    private var size = 0
    private var position = 0

    /** 返回一行，到结尾时返回 null。最后一行没有换行符说明内容不完整。 */
    fun next(): String? {
        val line = java.io.ByteArrayOutputStream(256)
        while (true) {
            if (position == size) {
                size = input.read(buffer)
                position = 0
                if (size < 0) {
                    size = 0
                    if (line.size() > 0) throw EOFException("记录不完整")
                    return null
                }
            }
            val start = position
            while (position < size && buffer[position] != '\n'.code.toByte()) position++
            line.write(buffer, start, position - start)
            if (line.size() > MAX_LINE) throw RecordsFileRejected("单条记录过长")
            if (position < size) {
                position++
                return line.toString("UTF-8")
            }
        }
    }

    private companion object { const val MAX_LINE = 8 * 1024 * 1024 }
}
