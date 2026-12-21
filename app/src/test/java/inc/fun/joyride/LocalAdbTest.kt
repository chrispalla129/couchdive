package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.LocalAdb
import inc.`fun`.joyride.skydive.SkydiveVideoPictures
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

class LocalAdbTest {
    @Test fun encodesTheKeyAsAdbDoes() {
        // Modulus and .pub text of a throwaway key made with `adb keygen`.
        val modulus = BigInteger(
            "C7466B611D6C2FA993B19F8D5379888B923786F571E57842BDD29B5AECE261961B65583B80C46E522154F2B2DE4011808101" +
                "2BC9D56ED9CD73327BC0C21182029B388ACF72B9A99EF9A4A2DA5490FFC8E2C8ED0C062638A10F9E12F62ECF8D7387F64925" +
                "20622A3C2D2F7352A6D02187DECB8E1DBECCECB2C0F3C77D31DA8B1EABF606C2BBE637C7595BB90E7C5B00FB04A27CC3931D" +
                "E26421874BFD413E553E7D772670EAC797C85834F97E0621B575C01D2DC4B53102ED5B3C9685FEEDF0CB96E1311C6EAB28B9" +
                "3F58401AD9BCF97BA24555428FAA39608ACB3C6E4227E9E1A17747FA006D55169725563B4A3129975434CDFEB787CD33D4FD" +
                "8A2CB5C2C6ED", 16)
        val expected = "QAAAABt5S9HtxsK1LIr91DPNh7f+zTRUlykxSjtWJZcWVW0A+kd3oeHpJ0JuPMuKYDmqj0JVRaJ7+bzZGkBYP7koq24cMeGWy/Dt" +
            "/oWWPFvtAjG1xC0dwHW1IQZ++TRYyJfH6nAmd30+VT5B/UuHIWTiHZPDfKIE+wBbfA65W1nHN+a7wgb2qx6L2jF9x/PAsuzMvh2O" +
            "y96HIdCmUnMvLTwqYiAlSfaHc43PLvYSng+hOCYGDO3I4sj/kFTaoqT5nqm5cs+KOJsCghHCwHsyc83ZbtXJKwGBgBFA3rLyVCFS" +
            "bsSAO1hlG5Zh4uxam9K9QnjlcfWGN5KLiHlTjZ+xk6kvbB1ha0bH1/SlSy19zt1KT95F0BJyb1WZwUkr6v6MXV9pGeLMZNIURdsh" +
            "2x/3qBX4u5ia2Xz408XBx/CLvMRzj1aTksohzf7c0rT989YEUHny9g3L3Ssxyqsdf6OTPCcq6gU86Y/8JCEa/oqcZw4C6qOhrgDb" +
            "wYrFOL+tkrAR3Y/fTrQJbRah2x8uIYFnRQz4VqwTaWoSgr6itKBLoFDXsSfvFoCHF/+PpeN7eaOyDhHhtto0LjuBW+DRE4xZ/f1v" +
            "PuKpuQEUF8834yJtp2m5he5NehGozrIatyAt0iX/j7xK/h6Bqvw5Y5gazg3hGwteFdXxDodKbJNGQENdjj/WMzD79AbMawEAAQA="
        val key = KeyFactory.getInstance("RSA")
            .generatePublic(RSAPublicKeySpec(modulus, BigInteger.valueOf(65537))) as RSAPublicKey
        assertEquals(expected, LocalAdb.encode(key))
    }

    @Test fun asksForApprovalThenRunsTheCommand() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val public = pair.public as RSAPublicKey
        val token = ByteArray(20) { it.toByte() }
        val pool = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 5_000
            val device = pool.submit(Callable {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    assertEquals("CNXN", receive(socket).first)
                    send(socket, "AUTH", 1, token)
                    val (_, signature) = receive(socket)
                    val opened = Cipher.getInstance("RSA/ECB/PKCS1Padding")
                        .run { init(Cipher.DECRYPT_MODE, public); doFinal(signature) }
                    assertArrayEquals(token, opened.takeLast(20).toByteArray())
                    send(socket, "AUTH", 1, token)
                    assertEquals(LocalAdb.encode(public) + " joyride\u0000", String(receive(socket).second))
                    send(socket, "CNXN", 0, "device::".toByteArray())
                    assertEquals("shell:id\u0000", String(receive(socket).second))
                    send(socket, "OKAY", 9)
                    send(socket, "WRTE", 9, "uid=2000".toByteArray())
                    assertEquals("OKAY", receive(socket).first)
                    send(socket, "WRTE", 9, "(shell)\n".toByteArray())
                    assertEquals("OKAY", receive(socket).first)
                    send(socket, "CLSE", 9)
                }
            })
            LocalAdb(public, server.localPort) { data ->
                Cipher.getInstance("RSA/ECB/PKCS1Padding").run { init(Cipher.ENCRYPT_MODE, pair.private); doFinal(data) }
            }.use {
                it.connect(5_000, ask = true)
                assertEquals("uid=2000(shell)", it.shell("id"))
            }
            device.get(5, TimeUnit.SECONDS)
        }
        pool.shutdown()
    }

    @Test fun neverShowsThePromptUnlessAsked() {
        val public = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val pool = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 5_000
            val device = pool.submit(Callable {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    receive(socket)
                    repeat(2) { send(socket, "AUTH", 1, ByteArray(20)); if (it == 0) receive(socket) }
                    // Nothing after the signature: the public key is what brings up the prompt.
                    assertEquals(-1, socket.getInputStream().read())
                }
            })
            LocalAdb(public, server.localPort) { ByteArray(256) }.use {
                assertThrows(IOException::class.java) { it.connect(5_000, ask = false) }
            }
            device.get(5, TimeUnit.SECONDS)
        }
        pool.shutdown()
    }

    @Test fun picksTheBestWayToSeeAVideo() {
        val automatic = SkydiveVideoPictures.Choice.AUTOMATIC
        val smooth = SkydiveVideoPictures.Choice.SMOOTH
        val live = SkydiveVideoPictures.Choice.LIVE
        fun pick(chip: Boolean, choice: SkydiveVideoPictures.Choice, ms: Long) = SkydiveVideoPictures.pick(chip, choice, ms)
        SkydiveVideoPictures.Choice.entries.forEach { assertEquals(SkydiveVideoPictures.CHIP, pick(true, it, 150)) }
        assertEquals(SkydiveVideoPictures.STILL, pick(false, automatic, Long.MAX_VALUE))
        assertEquals(SkydiveVideoPictures.STILL, pick(false, automatic, 150))
        assertEquals(SkydiveVideoPictures.SCREENSHOTS, pick(false, automatic, 30))
        assertEquals(SkydiveVideoPictures.STILL, pick(false, smooth, 30))
        assertEquals(SkydiveVideoPictures.SCREENSHOTS, pick(false, live, 150))
    }

    private fun send(socket: Socket, command: String, arg0: Int, data: ByteArray = ByteArray(0)) {
        val name = ByteBuffer.wrap(command.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
        socket.getOutputStream().write(ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(name).putInt(arg0).putInt(1).putInt(data.size).putInt(0).putInt(name.inv()).put(data).array())
    }

    private fun receive(socket: Socket): Pair<String, ByteArray> {
        val input = DataInputStream(socket.getInputStream())
        val header = ByteArray(24).also(input::readFully)
        val size = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(12)
        return String(header, 0, 4) to ByteArray(size).also(input::readFully)
    }
}
