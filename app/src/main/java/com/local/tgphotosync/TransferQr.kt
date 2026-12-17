package com.local.tgphotosync

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.WriterException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.journeyapps.barcodescanner.BarcodeEncoder

private const val QR_SIZE = 768

/** 在换机工作线程上验证实际图像。只换二维码掩码，不重新生成恢复码或降级密码保护。 */
internal fun verifiedTransferQr(text: String): Bitmap? {
    val encoder = BarcodeEncoder()
    val pixels = IntArray(QR_SIZE * QR_SIZE)
    try {
        // 优先使用库选出的默认图案。个别图案会干扰定位，依次尝试标准规定的八种掩码。
        for (mask in -1..7) {
            val hints = if (mask < 0) emptyMap() else mapOf(EncodeHintType.QR_MASK_PATTERN to mask)
            val image = encoder.encodeBitmap(text, BarcodeFormat.QR_CODE, QR_SIZE, QR_SIZE, hints)
            var matched = false
            try {
                image.getPixels(pixels, 0, QR_SIZE, 0, 0, QR_SIZE, QR_SIZE)
                val source = RGBLuminanceSource(QR_SIZE, QR_SIZE, pixels)
                // 保留普通扫码器的定位步骤，纯条码模式会掩盖这些失败。
                matched = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text == text
                if (matched) return image
            } catch (_: ReaderException) {
                // 当前图案无法读回，继续尝试下一个。
            } finally {
                if (!matched) image.recycle()
            }
        }
    } catch (_: WriterException) {
        // 图片生成失败时仍可使用原来的文本恢复码。
    } finally {
        pixels.fill(0)
    }
    return null
}
