package inc.`fun`.joyride.skydive

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/** Runs a shell command through this device's own adb, once its owner allows Couchdive's key on screen. */
internal class LocalAdb(
    private val key: RSAPublicKey,
    private val port: Int = 5555,
    private val sign: (ByteArray) -> ByteArray,
) : Closeable {
    private val socket = Socket()
    private lateinit var input: DataInputStream

    /** If the key isn't allowed yet, either shows Android's debugging prompt and waits [approvalMs] for it, or fails. */
    fun connect(approvalMs: Int, ask: Boolean) {
        // By address, never by name: this key must only ever be offered to this device.
        socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 2_000)
        socket.soTimeout = approvalMs
        input = DataInputStream(socket.getInputStream())
        send(CNXN, 0x01000000, MAX_DATA, "host::\u0000".toByteArray())
        var signed = false
        while (true) {
            val message = read()
            when {
                message.command == CNXN -> return
                message.command != AUTH || message.arg0 != 1 -> throw IOException("Unexpected adb reply")
                // A new token after a signature means the key is not allowed yet, so ask for it.
                signed && !ask -> throw IOException("This TV hasn't allowed Couchdive's adb key")
                signed -> send(AUTH, 3, 0, (encode(key) + " joyride\u0000").toByteArray())
                else -> { signed = true; send(AUTH, 2, 0, sign(SHA1_INFO + message.data)) }
            }
        }
    }

    fun shell(command: String, timeoutMs: Int = 10_000): String {
        socket.soTimeout = timeoutMs
        send(OPEN, 1, 0, "shell:$command\u0000".toByteArray())
        val output = StringBuilder()
        while (true) {
            val message = read()
            when (message.command) {
                WRTE -> { output.append(String(message.data)); send(OKAY, 1, message.arg0) }
                CLSE -> { send(CLSE, 1, message.arg0); return output.toString().trim() }
            }
        }
    }

    private var program = 0

    /** Leaves [command] running for [ask]. The connection can't do anything else after this. */
    fun start(command: String) {
        send(OPEN, 1, 0, "exec:$command\u0000".toByteArray())
        val message = read()
        if (message.command != OKAY) throw IOException("The TV didn't start it")
        program = message.arg0
    }

    /** Sends the started command a line and returns the line it answers with. */
    fun ask(line: String, timeoutMs: Int = 10_000): String {
        socket.soTimeout = timeoutMs
        send(WRTE, 1, program, "$line\n".toByteArray())
        val answer = StringBuilder()
        while ('\n' !in answer) {
            val message = read()
            when (message.command) {
                WRTE -> { answer.append(String(message.data)); send(OKAY, 1, message.arg0) }
                CLSE -> throw IOException("It stopped: ${answer.trim()}")
            }
        }
        return answer.toString().trim()
    }

    override fun close() = socket.close()

    private class Message(val command: Int, val arg0: Int, val data: ByteArray)

    private fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val packet = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
        packet.putInt(data.sumOf { it.toInt() and 0xff }).putInt(command.inv()).put(data)
        socket.getOutputStream().write(packet.array())
    }

    private fun read(): Message {
        val header = ByteArray(24).also(input::readFully).let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }
        val size = header.getInt(12)
        if (header.getInt(20) != header.getInt(0).inv() || size !in 0..MAX_DATA) throw IOException("Not an adb reply")
        return Message(header.getInt(0), header.getInt(4), ByteArray(size).also(input::readFully))
    }

    companion object {
        private const val ALIAS = "local-adb"
        private const val MAX_DATA = 4096
        private const val CNXN = 0x4e584e43
        private const val AUTH = 0x48545541
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val WRTE = 0x45545257
        private const val CLSE = 0x45534c43
        // adb signs its 20-byte token as if it were already a SHA-1 digest.
        private val SHA1_INFO = byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)

        /** The key stays in Android's key store, so it cannot be copied off the device. */
        fun withStoredKey(): LocalAdb {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(ALIAS)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).setKeySize(2048)
                        .setDigests(KeyProperties.DIGEST_NONE)
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1).build())
                }.generateKeyPair()
            }
            val private = store.getKey(ALIAS, null) as PrivateKey
            return LocalAdb(store.getCertificate(ALIAS).publicKey as RSAPublicKey) { data ->
                Signature.getInstance("NONEwithRSA").run { initSign(private); update(data); sign() }
            }
        }

        fun forgetKey() = KeyStore.getInstance("AndroidKeyStore").run { load(null); deleteEntry(ALIAS) }

        /** adb's own public key format: word count, -1/n mod 2^32, n, 2^4096 mod n, exponent; little-endian. */
        fun encode(key: RSAPublicKey): String {
            val word = BigInteger.ONE.shiftLeft(32)
            val n = key.modulus
            val out = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            fun number(value: BigInteger) = repeat(64) { out.putInt(value.shiftRight(32 * it).toInt()) }
            out.putInt(64).putInt(word.subtract(n.modInverse(word)).toInt())
            number(n)
            number(BigInteger.ONE.shiftLeft(4096).mod(n))
            out.putInt(key.publicExponent.toInt())
            return Base64.getEncoder().encodeToString(out.array())
        }
    }
}
