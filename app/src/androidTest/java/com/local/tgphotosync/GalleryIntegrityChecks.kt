package com.local.tgphotosync

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

internal fun runGalleryIntegrityChecks(context: Context, assets: AssetManager, output: Bundle) {
    val staged = File.createTempFile("gallery-integrity-", ".tmp", context.cacheDir)
    val jpeg = motionCoverJpeg()
    val png = ByteArrayOutputStream().use { outputStream ->
        val image = Bitmap.createBitmap(1025, 64, Bitmap.Config.ARGB_8888)
        try {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, outputStream))
        } finally {
            image.recycle()
        }
        outputStream.toByteArray()
    }
    val mp4 = assets.open("motion-photo-avc-fixture.mp4").use { it.readBytes() }

    fun examine(name: String, bytes: ByteArray, expected: String? = null, image: Boolean = true, tail: Boolean? = null) {
        staged.writeBytes(bytes)
        val item = MediaItem("fixture", Uri.EMPTY, name, bytes.size.toLong(), 1L, image)
        var verified: Boolean? = null
        val failure = runCatching { verified = checkGalleryIntegrity(staged, item) {} }.exceptionOrNull()
        check(staged.readBytes().contentEquals(bytes)) { "只读检查改变了测试文件" }
        if (expected == null) {
            check(failure == null) { "$name 被误判为损坏：$failure" }
            // 实时新图片据此决定能否不等满 10 秒：只有核对到文件结尾的格式才走快速通道。
            if (tail != null) check(verified == tail) { "$name 是否核对到文件结尾应为 $tail，实际 $verified" }
        } else {
            check(failure is MediaFailure && failure.status == "skip" && failure.code == expected &&
                name !in failure.reason && staged.path !in failure.reason) { "$name 预期 $expected，得到 $failure" }
        }
    }

    fun shifted(bytes: ByteArray) = ByteArray(32) + bytes.copyOf(bytes.size - 32)
    fun box(type: String, data: ByteArray): ByteArray =
        ByteBuffer.allocate(data.size + 8).putInt(data.size + 8).put(type.toByteArray()).put(data).array()

    try {
        examine("photo.jpg", jpeg, tail = true)
        examine("screen.png", png, tail = true)
        examine("renamed.jpg", png, tail = true)
        examine("motion.jpg", jpeg + mp4, tail = true)
        examine("hdr.jpg", jpeg + jpeg, tail = true)
        examine("raw.dng", "II*\u0000synthetic".toByteArray(), tail = false)
        examine("renamed-raw.jpg", "II*\u0000synthetic".toByteArray(), tail = false)
        examine("anim.gif", gif(), tail = false)
        // 仅验证 HEIC 容器与不支持的编解码器分开处理，不把合成容器当作真实 HEIC 解码样本。
        val heic = box("ftyp", "heic0000".toByteArray()) + box("meta", ByteArray(8)) + box("mdat", ByteArray(16))
        examine("photo.heic", heic, tail = true)
        examine("truncated.heic", heic.copyOf(heic.size - 1), "MEDIA-INCOMPLETE")
        examine("shifted.JPG", shifted(jpeg), "MEDIA-CORRUPT")
        examine("shifted.PNG", shifted(png), "MEDIA-CORRUPT")
        examine("short.jpg", jpeg.copyOf(jpeg.size - 2), "MEDIA-INCOMPLETE")
        examine("short.png", png.copyOf(png.size - 12), "MEDIA-INCOMPLETE")
        examine("broken.jpg", jpeg.clone().apply { this[2] = 0 }, "MEDIA-CORRUPT")
        val pixels = png.toString(Charsets.ISO_8859_1).indexOf("IDAT")
        check(pixels >= 0)
        examine("broken.png", png.clone().apply {
            this[pixels + 4] = (this[pixels + 4].toInt() xor 1).toByte()
        }, "MEDIA-CORRUPT")
        output.putString("gallery_integrity_images", "PASS")

        examine("video.mp4", mp4, image = false)
        examine("short.mp4", mp4.copyOf(mp4.size - 1), "MEDIA-INCOMPLETE", image = false)
        examine("shifted.mp4", shifted(mp4), "MEDIA-CORRUPT", image = false)
        val noTracks = box("ftyp", "mp420000".toByteArray()) + box("moov", ByteArray(16)) + box("mdat", ByteArray(8))
        examine("no-tracks.mp4", noTracks, "MEDIA-CORRUPT", image = false)
        output.putString("gallery_integrity_video", "PASS")

        val large = jpeg.copyOf(2) + boxForJpegComment() + boxForJpegComment() + jpeg.copyOfRange(2, jpeg.size)
        staged.writeBytes(large)
        val item = MediaItem("fixture", Uri.EMPTY, "cancel.jpg", large.size.toLong(), 1, true)
        var calls = 0
        val stop = InterruptedException()
        val error = runCatching {
            checkGalleryIntegrity(staged, item) { if (++calls == 3) throw stop }
        }.exceptionOrNull()
        check(error === stop && staged.readBytes().contentEquals(large))
        output.putString("gallery_integrity_cancel", "PASS")
    } finally {
        staged.delete()
    }
}

/** 最小的 1×1 GIF：GIF 没有可靠的写完标记，实时发送仍需等满 10 秒。 */
private fun gif(): ByteArray = byteArrayOf(
    0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0x80.toByte(), 0, 0, 0, 0, 0, -1, -1, -1,
    0x21, 0xF9.toByte(), 4, 0, 0, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B)

private fun boxForJpegComment(): ByteArray = byteArrayOf(-1, -2, -1, -1) + ByteArray(65_533)
