package inc.`fun`.ripcord

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ScanTest {
    /** What the TV shows, as a phone's camera would see it: small, dim, noisy and a little turned. */
    private fun photo(texts: List<String>, turn: Double, size: Int = 200): ByteArray {
        val codes = texts.map { QRCodeWriter().encode(it, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)) }
        val noise = Random(1)
        val cos = Math.cos(turn); val sin = Math.sin(turn)
        return ByteArray(1920 * 1080) { i ->
            val x = i % 1920 - 960.0; val y = i / 1920 - 540.0
            val u = x * cos + y * sin; val v = y * cos - x * sin
            val left = u < 0
            val code = codes.getOrNull(if (left) 0 else 1)
            val a = if (left) (u + size * 1.5) / size else (u - size * .5) / size; val b = v / size + .5
            val light = if (code != null && a in 0.0..<1.0 && b in 0.0..<1.0)
                (if (code[(a * code.width).toInt(), (b * code.height).toInt()]) 50 else 190) else 25
            (light + noise.nextInt(21) - 10).toByte()
        }
    }
    private val download = "http://192.168.1.254:45678/ripcord.apk"
    private val connect = "http://192.168.1.254:45678/#" + "Ab3_".repeat(16)

    @Test fun readsBothCodesTheTvShowsSideBySide() {
        for (turn in listOf(0.0, .1, -.2, Math.PI / 2, Math.PI / 2 + .1))
            assertEquals("turned $turn", setOf(download, connect), readQrCodes(photo(listOf(download, connect), turn), 1920, 1080).toSet())
    }

    @Test fun findsNothingWithoutACode() = assertEquals(emptyList<String>(), readQrCodes(photo(emptyList(), 0.0), 1920, 1080))

    @Test fun readsTheConnectCodeAcrossTheRoom() {
        for (turn in listOf(0.0, .1, Math.PI / 2)) for (size in listOf(110, 130, 170))
            assertTrue("$size pixels turned $turn", connect in readQrCodes(photo(listOf(download, connect), turn, size), 1920, 1080))
    }
}
