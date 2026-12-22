package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Live pictures from the capture hardware in TCL TVs, which copies the screen without stalling a playing video.
 * Only adb's shell user may use it, so this runs kernel/tvcapture through the TV's own adb. Off until its owner turns it on.
 */
internal class SkydiveChip(private val context: Context) : Closeable {
    /** Couchdive's key is allowed, but the hardware gave no picture. */
    class NoPicture : IOException()

    companion object {
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val PREFERENCE = "capture_chip"
        /** Whether this TV has TCL's capture library. */
        val supported by lazy { listOf("system_ext", "vendor").any { File("/$it/lib/libthal_display.so").exists() } }
        fun enabled(context: Context) = supported && SkydiveVideoPictures.prefs(context).getBoolean(PREFERENCE, false)
        private fun setEnabled(context: Context, on: Boolean) =
            SkydiveVideoPictures.prefs(context).edit().putBoolean(PREFERENCE, on).apply()

        /**
         * Asks the owner to allow Couchdive's adb key and takes a test picture, since having the library doesn't prove
         * the hardware works. Blocks until then. Null on success, or what went wrong.
         */
        fun turnOn(context: Context): Exception? = try {
            LocalAdb.withStoredKey().use { adb ->
                adb.connect(approvalMs = 90_000, ask = true)
                // TCL's startup manager otherwise keeps accessibility services off after a restart.
                adb.shell("cmd appops set ${context.packageName} AUTO_START allow; cmd appops write-settings")
            }
            if (!givesPicture(context)) throw NoPicture()
            setEnabled(context, true)
            null
        } catch (error: Exception) {
            Log.w("Couchdive", "Capture chip setup failed: ${error.javaClass.simpleName}")
            error
        }

        private fun givesPicture(context: Context) = SkydiveChip(context).use { chip ->
            val result = CompletableFuture<Boolean>()
            chip.start()
            // Waits its turn behind the helper's connection, or gives null if that fails.
            chip.take { result.complete(it != null) }
            result.get(20, TimeUnit.SECONDS)
        }

        fun turnOff(context: Context) {
            setEnabled(context, false)
            if (!SkydiveKeys.enabled(context)) LocalAdb.forgetKey()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Couchdive-chip") }
    private val server = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private var adb: LocalAdb? = null
    private var socket: Socket? = null
    private var closed = false
    @Volatile var connecting = true
        private set
    @Volatile var ready = false
        private set

    fun start() {
        val token = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        Thread({ runHelper(token) }, "Couchdive-chip-adb").start()
        worker.execute {
            try {
                server.soTimeout = 10_000
                val client = server.accept()
                synchronized(this) { if (closed) return@execute client.close() else socket = client }
                client.soTimeout = 3_000
                val sent = ByteArray(token.length).also(DataInputStream(client.getInputStream())::readFully)
                if (String(sent) != token) throw IOException("Wrong token")
                ready = true
                connecting = false
                Log.i("Couchdive", "Capture chip ready")
            } catch (error: IOException) { giveUp(error) }
        }
    }

    private fun runHelper(token: String) {
        try {
            LocalAdb.withStoredKey().use {
                synchronized(this) { if (closed) return else adb = it }
                it.connect(approvalMs = 5_000, ask = false)
                // Android's linker runs the helper straight from the installed package.
                val output = it.shell("exec /system/bin/linker '${context.applicationInfo.sourceDir}!/lib/armeabi-v7a/" +
                    "libtvcapture.so' ${server.localPort} $token", timeoutMs = 0)
                if (output.isNotEmpty()) Log.w("Couchdive", "Capture chip helper: ${output.take(120)}")
            }
        } catch (error: Exception) { giveUp(error) }
        // Without a helper nothing will connect, so stop waiting for it.
        runCatching { server.close() }
    }

    /** Calls [done] on the main thread with a picture, or null if the hardware refused, as it does for protected video. */
    fun take(done: (Bitmap?) -> Unit) {
        try {
            worker.execute {
                val bitmap = try { read() } catch (error: Exception) { giveUp(error); null }
                main.post { done(bitmap) }
            }
        } catch (_: RejectedExecutionException) { main.post { done(null) } }
    }

    private fun read(): Bitmap? {
        val client = socket ?: throw IOException("Not connected")
        client.getOutputStream().write(1)
        val input = DataInputStream(client.getInputStream())
        val result = input.readInt()
        if (result != 0) {
            Log.i("Couchdive", "Capture chip refused: ${Integer.reverseBytes(result)}")
            return null
        }
        val pixels = ByteArray(WIDTH * HEIGHT * 4).also(input::readFully)
        return Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
            setHasAlpha(false)
        }
    }

    private fun giveUp(error: Exception) {
        ready = false
        connecting = false
        val stopped = synchronized(this) { closed }
        if (!stopped) Log.w("Couchdive", "Capture chip unavailable: ${error.javaClass.simpleName}: ${error.message}")
    }

    /** Closing its connection also ends the helper. */
    override fun close() {
        ready = false
        synchronized(this) {
            closed = true
            runCatching { socket?.close() }
            runCatching { adb?.close() }
        }
        runCatching { server.close() }
        worker.shutdown()
    }
}
