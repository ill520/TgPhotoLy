package com.local.tgphotosync

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** 只在本次历史任务内保留每 MiB 的内容指纹，不缓存整批录音。 */
internal class RecordingFingerprint private constructor(
    private val size: Long,
    private val blocks: List<ByteArray>
) {
    companion object {
        private const val BLOCK = 1024 * 1024
        fun changed(): Nothing = throw MediaFailure(
            "历史录音在排队期间发生变化，本次已跳过，请核对原件。", code = "MEDIA-CHANGED")

        private fun readBlock(input: InputStream, bytes: ByteArray, remaining: Long, check: () -> Unit): Int {
            val wanted = minOf(remaining, BLOCK.toLong()).toInt()
            var offset = 0
            while (offset < wanted) {
                check()
                val n = input.read(bytes, offset, minOf(64 * 1024, wanted - offset))
                if (n <= 0) changed()
                offset += n
            }
            if (remaining == wanted.toLong() && input.read() != -1) changed()
            return wanted
        }

        fun capture(input: InputStream, size: Long, check: () -> Unit): RecordingFingerprint {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(minOf(size, BLOCK.toLong()).toInt())
            val blocks = ArrayList<ByteArray>()
            var left = size
            while (left > 0) {
                val count = readBlock(input, buffer, left, check)
                digest.update(buffer, 0, count)
                blocks.add(digest.digest())
                left -= count
            }
            return RecordingFingerprint(size, blocks)
        }
    }

    // 先核对完整块，再交给暂存或分卷写入器。即使原件在读取中被覆盖，也不会交出变动的字节。
    fun checked(source: InputStream, check: () -> Unit): InputStream = object : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val buffer = ByteArray(minOf(size, BLOCK.toLong()).toInt())
        private var left = size
        private var index = 0
        private var offset = 0
        private var limit = 0

        private fun availableBlock(): Boolean {
            if (offset < limit) return true
            if (left == 0L) return false
            limit = try {
                readBlock(source, buffer, left, check)
            } catch (_: IOException) {
                throw MediaFailure("读取历史录音失败，请检查原件。", code = "MEDIA-READ")
            }
            digest.update(buffer, 0, limit)
            if (!MessageDigest.isEqual(blocks[index++], digest.digest())) changed()
            left -= limit
            offset = 0
            return true
        }

        override fun read(): Int = if (availableBlock()) buffer[offset++].toInt() and 255 else -1
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!availableBlock()) return -1
            val n = minOf(len, limit - offset)
            buffer.copyInto(bytes, off, offset, offset + n)
            offset += n
            return n
        }

        override fun close() = source.close()
    }
}
