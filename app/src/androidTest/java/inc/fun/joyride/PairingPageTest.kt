package inc.`fun`.joyride

import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.skydive.PhoneServer
import java.io.DataInputStream
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test

class PairingPageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun servesThePageAndTheWholeApp() {
        PairingPage(context, PairingPage.address(context)!!).use { page ->
            page.open()
            val (host, port) = page.url!!.removePrefix("http://").substringBefore('/').split(':')
            fun get(path: String) = Socket(host, port.toInt()).use { socket ->
                socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                val input = DataInputStream(socket.getInputStream().buffered())
                val head = generateSequence { @Suppress("DEPRECATION") input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                val size = head.first { it.startsWith("Content-Length: ") }.substringAfter(' ').toInt()
                Thread.sleep(200) // A slow phone.
                head.first() to ByteArray(size).also(input::readFully)
            }
            val secret = page.url!!.substringAfter('#')
            assertEquals(64, secret.length)
            assertEquals("http://$host:$port/ripcord.apk", page.appUrl)
            assertNull("only the second code connects", PhoneTv.scanned(page.appUrl))
            val tv = PhoneTv.scanned(page.url!!)!!
            assertEquals(host, tv.address.hostAddress)
            assertNull(PhoneTv.scanned(page.url!!.replace(host, "8.8.8.8")))
            get("/").let { (status, body) ->
                assertEquals("HTTP/1.1 200 OK", status)
                assertTrue("ripcord://pair?h=$host" in String(body))
                assertFalse("the page never contains the secret", secret in String(body))
            }
            repeat(3) { assertArrayEquals(context.assets.open("ripcord.apk").use { it.readBytes() }, get("/ripcord.apk").second) }
            for (path in listOf("/../../etc/hosts", "/data", "//ripcord.apk", "")) assertTrue(path, "404" in get(path).first)
        }
    }
}
