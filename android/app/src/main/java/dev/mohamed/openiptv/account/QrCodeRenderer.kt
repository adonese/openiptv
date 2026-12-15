package dev.mohamed.openiptv.account

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

internal object QrCodeRenderer {
    fun render(value: String, requestedSize: Int): Bitmap {
        require(value.isNotBlank() && value.length <= MAX_VALUE_LENGTH) { "Invalid QR value" }
        val size = requestedSize.coerceIn(MIN_SIZE, MAX_SIZE)
        val matrix = QRCodeWriter().encode(
            value,
            BarcodeFormat.QR_CODE,
            size,
            size,
            mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.CHARACTER_SET to Charsets.UTF_8.name(),
            ),
        )
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                pixels[row + x] = if (matrix[x, y]) FOREGROUND else BACKGROUND
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
    }

    private const val MIN_SIZE = 128
    private const val MAX_SIZE = 512
    private const val MAX_VALUE_LENGTH = 4_096
    private const val FOREGROUND = 0xff070a10.toInt()
    private const val BACKGROUND = 0xffffffff.toInt()
}
