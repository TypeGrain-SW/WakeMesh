package dev.wakemesh.app.ui.pairing

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.wakemesh.app.R

/** Light modules around the code. Readers need four. */
private const val QUIET_ZONE = 4
private const val BLACK = 0xFF000000.toInt()
private const val WHITE = 0xFFFFFFFF.toInt()

/** One cell for each module of the code. */
internal fun qrMatrix(text: String): BitMatrix {
    val hints = mapOf(EncodeHintType.MARGIN to QUIET_ZONE, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M)
    return QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
}

/**
 * Looks for a QR code in the brightness plane of a picture, at any angle.
 *
 * @param luma rows of [rowStride] bytes, [width] of them belong to the picture
 */
internal fun readQr(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
    val source = PlanarYUVLuminanceSource(luma, rowStride, height, 0, 0, width, height, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
}

/**
 * Always dark on white: many readers do not see an inverted code.
 *
 * @param maxSize the code has to be on the screen as a whole
 */
@Composable
internal fun QrImage(text: String, maxSize: Dp) {
    val image = remember(text) {
        val matrix = qrMatrix(text)
        val pixels = IntArray(matrix.width * matrix.height) { if (matrix[it % matrix.width, it / matrix.width]) BLACK else WHITE }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Image(
        bitmap = image,
        contentDescription = stringResource(R.string.pair_code_description),
        modifier = Modifier.widthIn(max = minOf(360.dp, maxSize)).fillMaxWidth().aspectRatio(1f),
        filterQuality = FilterQuality.None,
    )
}
