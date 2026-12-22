package inc.`fun`.joyride

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import inc.`fun`.joyride.skydive.PhoneLink
import inc.`fun`.joyride.skydive.PhoneServer
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore

/**
 * What the TV's two QR codes point at, served only while they're on screen: the Ripcord phone app, and the code that
 * pairs. Ripcord reads that one itself; a phone's own camera opens it as a page with a link to Ripcord. The secret is in the address's fragment, which browsers don't send, so it never crosses the network.
 */
internal class PairingPage(private val context: Context, private val address: InetAddress) : Closeable {
    companion object {
        /** This TV's address at home, not on a VPN. */
        fun address(context: Context): InetAddress? {
            val manager = context.getSystemService(ConnectivityManager::class.java)!!
            @Suppress("DEPRECATION") // Its replacement needs a callback, and the page checks again when it's refreshed.
            return manager.allNetworks.filter { network ->
                manager.getNetworkCapabilities(network)?.let { !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) } == true
            }.flatMap { manager.getLinkProperties(it)?.linkAddresses.orEmpty() }.map { it.address }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }

        private const val APK = "/ripcord.apk"

        fun html(host: String, name: String) = """<!DOCTYPE html><html lang="en"><meta charset="utf-8">
<meta name="viewport" content="width=device-width"><title>Ripcord</title>
<style>body{background:#000;color:#e6e6e6;font:17px sans-serif;max-width:26em;margin:auto;padding:2em 1.5em}
a{display:block;background:#fff;color:#000;text-align:center;text-decoration:none;border-radius:2em;padding:1em;margin:1em 0 2em}
p{color:#a1a1a6}</style>
<h1>Talk to your TV</h1>
<a id="pair" href="#">Connect with Ripcord</a>
<p>Nothing happens? This phone doesn't have Ripcord yet. Install it, then come back to this page. Your browser may ask you to allow it.</p>
<a href="$APK" download="ripcord.apk">Download Ripcord</a>
<script>document.getElementById("pair").href="ripcord://pair?h=$host&p=${PhoneLink.PORT}&n=${Uri.encode(name)}&k="+location.hash.slice(1)</script></html>"""
    }

    private val server = ServerSocket()
    private val room = Semaphore(6)
    /** Pairs. Null until [open] is done. */
    @Volatile var url: String? = null
        private set
    /** Downloads Ripcord. */
    val appUrl get() = "http://${address.hostAddress}:${server.localPort}$APK"

    /** Off the main thread: making the TV's key takes a moment. */
    fun open() {
        server.bind(InetSocketAddress(address, 0))
        // Kept short, so the code's squares are big enough to read across the room.
        url = "http://${address.hostAddress}:${server.localPort}/#" +
            Base64.encodeToString(PhoneServer.secret(context), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        Thread({
            try {
                while (true) {
                    val socket = server.accept()
                    if (!room.tryAcquire()) { socket.close(); continue }
                    Thread({ try { socket.use(::serve) } catch (_: IOException) { } finally { room.release() } }, "Couchdive-page").start()
                }
            } catch (_: IOException) { } // Closed.
        }, "Couchdive-pages").start()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val request = StringBuilder()
        val input = socket.getInputStream()
        while (!request.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0 || request.length > 16_384) return
            request.append(next.toChar())
        }
        val output = socket.getOutputStream()
        fun head(status: String, type: String, length: Long) = output.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\n" +
            "Content-Length: $length\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n").toByteArray())
        when (request.lineSequence().first().split(' ').let { if (it[0] == "GET") it.getOrNull(1) else null }) {
            "/" -> html(address.hostAddress!!, PhoneServer.tvName(context)).toByteArray().let {
                head("200 OK", "text/html; charset=utf-8", it.size.toLong())
                output.write(it)
            }
            APK -> context.assets.openFd("ripcord.apk").use { apk ->
                head("200 OK", "application/vnd.android.package-archive", apk.length)
                apk.createInputStream().use { it.copyTo(output) }
            }
            else -> head("404 Not Found", "text/plain", 0)
        }
        output.flush()
        // Hanging up right away can cut off the end of the app, so let the phone go first.
        socket.shutdownOutput()
        socket.soTimeout = 60_000
        while (input.read() >= 0) Unit
    }

    override fun close() = server.close()
}
