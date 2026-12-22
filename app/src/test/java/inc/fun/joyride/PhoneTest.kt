package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.PhoneAudio
import inc.`fun`.joyride.skydive.PhoneLink
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PhoneTest {
    private fun pcm(vararg blocks: Int) = ByteBuffer.allocate(blocks.size * PhoneAudio.BLOCK * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        blocks.forEach { value -> repeat(PhoneAudio.BLOCK) { putShort(value.toShort()) } }
    }.array()

    @Test fun waitsForAFewBlocksThenPlaysInOrder() {
        val audio = PhoneAudio()
        audio.add(pcm(1, 2, 3, 4, 5))
        assertNull("too few yet", audio.next())
        audio.add(pcm(6))
        assertEquals((1..6).toList(), (1..6).map { audio.next()!![0].toInt() })
        assertNull("ran out", audio.next())
        audio.add(pcm(7))
        assertNull("waits again after a gap", audio.next())
    }

    @Test fun dropsTheOldestWhenItFallsBehind() {
        val audio = PhoneAudio()
        audio.add(pcm(*IntArray(31) { it }))
        assertEquals(25, audio.next()!![0].toInt())
    }

    @Test fun stretchesSoundWithoutClicks() {
        for (size in listOf(160, 441, 480)) {
            val audio = PhoneAudio()
            val step = 2 * PI * 440 / PhoneAudio.RATE
            val out = (0 until 5).flatMap { block ->
                audio.resample(ShortArray(160) { (10_000 * sin(step * (block * 160 + it + 1))).toInt().toShort() }, size).toList()
            }
            assertEquals(size * 5, out.size)
            out.forEachIndexed { i, sample ->
                assertTrue("$size at $i", abs(sample - 10_000 * sin(step * (i + 1) * 160 / size)) < 120)
            }
        }
    }

    @Test fun onlyAcceptsAddressesAtHome() {
        for (good in listOf("192.168.1.20", "10.0.0.5", "172.16.4.4", "169.254.3.3")) assertNotNull(good, PhoneLink.local(good))
        for (bad in listOf("8.8.8.8", "172.32.0.1", "127.0.0.1", "example.com", "192.168.1", "192.168.1.256", "192.168.01.1",
            "0xc0.168.1.1", "3232235777", "", "192.168.1.20.evil.com")) assertNull(bad, PhoneLink.local(bad))
    }

    @Test fun onlyAcceptsCompletePairings() {
        val secret = ByteArray(PhoneLink.SECRET)
        assertEquals("Den TV", PhoneTv.of(" Den\u0000 TV ", "192.168.1.20", "47811", secret)!!.name)
        assertEquals("your TV", PhoneTv.of(null, "192.168.1.20", "47811", secret)!!.name)
        assertNull(PhoneTv.of("TV", "8.8.8.8", "47811", secret))
        assertNull(PhoneTv.of("TV", "192.168.1.20", "80", secret))
        assertNull(PhoneTv.of("TV", "192.168.1.20", null, secret))
        assertNull(PhoneTv.of("TV", "192.168.1.20", "47811", ByteArray(47)))
    }

    @Test fun carriesMessagesBothWays() {
        ServerSocket(0).use { server ->
            val near = PhoneLink(Socket("127.0.0.1", server.localPort))
            val far = PhoneLink(server.accept())
            near.write(PhoneLink.AUDIO, pcm(9))
            near.write(PhoneLink.STOP)
            assertArrayEquals(pcm(9), far.read().also { assertEquals(PhoneLink.AUDIO, it.type) }.data)
            assertEquals(PhoneLink.STOP, far.read().type)
            far.state(PhoneLink.ENDED, "Bye", then = far::close)
            val message = near.read()
            assertEquals(PhoneLink.ENDED, message.data[0].toInt())
            assertEquals("Bye", String(message.data, 1, message.data.size - 1))
            near.close()
        }
    }
}
