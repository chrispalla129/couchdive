package inc.`fun`.joyride.skydive

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** What a phone and a TV say to each other: a type, a length and that many bytes. */
internal class PhoneLink(private val socket: Socket) : Closeable {
    companion object {
        const val PORT = 47811
        const val SERVICE = "_couchdive._tcp."
        const val TOKEN = 16
        /** The token, then the SHA-256 of the TV's certificate. */
        const val SECRET = TOKEN + 32

        /** Sound is mono, 16-bit and little-endian, in blocks of 10 ms. */
        const val RATE = 16_000
        const val BLOCK = RATE / 100

        // From the phone. HELLO carries the token and the phone's name.
        const val HELLO = 1
        const val START = 2
        const val AUDIO = 3
        const val STOP = 4
        // Either way, so both notice a lost connection.
        const val PING = 5
        // From the TV: one of the states below, then words to show. READY comes with the TV's name.
        const val STATE = 6

        const val READY = 0
        const val CONNECTING = 1
        const val LISTENING = 2
        const val ENDED = 3
        const val REFUSED = 4

        /** An IPv4 address in the home, never a name to look up: a link or QR code could point anywhere. */
        fun local(host: String): InetAddress? {
            val parts = host.split('.').map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } }
            if (parts.size != 4 || null in parts) return null
            return InetAddress.getByAddress(ByteArray(4) { parts[it]!!.toByte() })
                .takeIf { it.isSiteLocalAddress || it.isLinkLocalAddress }
        }
    }
    class Message(val type: Int, val data: ByteArray)

    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())
    private val sender = Executors.newSingleThreadExecutor { Thread(it, "Couchdive-phone-send") }

    fun read(): Message {
        val type = input.readUnsignedByte()
        return Message(type, ByteArray(input.readUnsignedShort()).also(input::readFully))
    }

    fun write(type: Int, data: ByteArray = ByteArray(0)) = synchronized(output) {
        output.writeByte(type)
        output.writeShort(data.size)
        output.write(data)
        output.flush()
    }

    /** From the main thread, which mustn't wait for the network. */
    fun state(value: Int, words: String = "", then: () -> Unit = {}) {
        try {
            sender.execute {
                try { write(STATE, byteArrayOf(value.toByte()) + words.toByteArray()); then() }
                catch (_: IOException) { close() }
            }
        } catch (_: RejectedExecutionException) { }
    }

    override fun close() {
        sender.shutdown()
        runCatching { socket.close() }
    }
}
