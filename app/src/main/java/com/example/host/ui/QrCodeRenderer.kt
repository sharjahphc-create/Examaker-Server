package com.example.host.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Pure ZXing QR code encoder rendering into an Android [Bitmap] / Compose [ImageBitmap]
 * with dark modules on a white background + quiet zone so student cameras scan reliably
 * in both light and dark UI themes.
 */
object QrCodeRenderer {
  fun encodeBitMatrix(content: String, sizePx: Int = 512): BitMatrix {
    require(content.isNotBlank()) { "QR content must not be blank" }
    val hints = mapOf(
      EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
      EncodeHintType.MARGIN to 2,
      EncodeHintType.CHARACTER_SET to "UTF-8",
    )
    return QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
  }

  fun renderBitmap(content: String, sizePx: Int = 512): Bitmap {
    val matrix = encodeBitMatrix(content, sizePx)
    val width = matrix.width
    val height = matrix.height
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
      val rowOffset = y * width
      for (x in 0 until width) {
        pixels[rowOffset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
      }
    }
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
      setPixels(pixels, 0, width, 0, 0, width, height)
    }
  }

  fun renderImageBitmap(content: String, sizePx: Int = 512): ImageBitmap =
    renderBitmap(content, sizePx).asImageBitmap()
}
