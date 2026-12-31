package dev.wakemesh.app.ui.pairing

import com.google.zxing.common.BitMatrix
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

private const val WIDTH = 1280
private const val HEIGHT = 720
private const val STRIDE = 1344
private const val DARK = 60
private const val LIGHT = 180

class QrCodeTest {
    /** As long as a real invitation with an IPv6 address. */
    private val text = "WM1:" + "Ab3_-Zz9".repeat(20)

    /** Brightness as a camera gives it: padded rows and a weak contrast. */
    private fun frame(matrix: BitMatrix, moduleSize: Double, degrees: Int): ByteArray {
        val angle = Math.toRadians(degrees.toDouble())
        return ByteArray(STRIDE * HEIGHT) { index ->
            val x = index % STRIDE - WIDTH / 2.0
            val y = index / STRIDE - HEIGHT / 2.0
            val column = ((x * cos(angle) + y * sin(angle)) / moduleSize + matrix.width / 2.0 - 0.5).roundToInt()
            val row = ((y * cos(angle) - x * sin(angle)) / moduleSize + matrix.height / 2.0 - 0.5).roundToInt()
            val isDark = column in 0 until matrix.width && row in 0 until matrix.height && matrix[column, row]
            (if (isDark) DARK else LIGHT).toByte()
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 20, 90, 180, 270])
    fun `the shown code is read at any angle`(degrees: Int) {
        assertEquals(text, readQr(frame(qrMatrix(text), 6.0, degrees), STRIDE, WIDTH, HEIGHT))
    }

    @Test
    fun `a picture without a code gives nothing`() {
        assertNull(readQr(ByteArray(STRIDE * HEIGHT) { LIGHT.toByte() }, STRIDE, WIDTH, HEIGHT))
        assertNull(readQr(ByteArray(STRIDE * HEIGHT) { (it * 31 % 251).toByte() }, STRIDE, WIDTH, HEIGHT))
    }

    @Test
    fun `the code has a light border`() {
        val matrix = qrMatrix(text)
        (0 until matrix.width).forEach { assertFalse(matrix[it, 3] || matrix[3, it]) }
        assertTrue(matrix[4, 4])
    }
}
