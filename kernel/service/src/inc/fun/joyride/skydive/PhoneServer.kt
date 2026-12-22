package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.ChatLogin
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/** Lets a paired phone start a session on this TV and be its microphone. Runs for as long as Couchdive Controls does. */
internal class PhoneServer(private val ax: SkydiveWindows) : Closeable {
    companion object {
        private const val ALIAS = "phone-link"
        // Long enough for a phone to change Wi-Fi access points.
        private const val LOST_MS = 10_000L
        private fun prefs(context: Context) = context.getSharedPreferences("phones", Context.MODE_PRIVATE)
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        /** The last phone that paired, or null if none has. */
        fun phone(context: Context) = prefs(context).getString("name", null)
        fun tvName(context: Context): String =
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL

        /** What a phone needs to recognise this TV and be let in; only the pairing QR code carries it. */
        fun secret(context: Context): ByteArray {
            val token = prefs(context).getString("token", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
                ?: ByteArray(PhoneLink.TOKEN).also {
                    SecureRandom().nextBytes(it)
                    prefs(context).edit().putString("token", Base64.encodeToString(it, Base64.NO_WRAP)).commit()
                }
            return token + MessageDigest.getInstance("SHA-256").digest(certificate().encoded)
        }

        private fun certificate(): X509Certificate {
            val store = store()
            if (!store.containsAlias(ALIAS)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512).build())
            }.generateKeyPair()
            return store.getCertificate(ALIAS) as X509Certificate
        }

        /** Changes the secret, so no phone paired before can connect. */
        fun forgetPhones(context: Context) {
            prefs(context).edit().clear().commit()
            store().deleteEntry(ALIAS)
        }

        // By name, because this key store also holds keys for other things.
        private fun tls() = SSLContext.getInstance("TLS").apply {
            val key = store().getKey(ALIAS, null) as PrivateKey
            val chain = arrayOf(certificate())
            init(arrayOf(object : X509ExtendedKeyManager() {
                override fun chooseServerAlias(type: String, issuers: Array<Principal>?, socket: Socket?) = ALIAS.takeIf { type == "EC" }
                override fun chooseEngineServerAlias(type: String, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS.takeIf { type == "EC" }
                override fun getServerAliases(type: String, issuers: Array<Principal>?) = arrayOf(ALIAS)
                override fun chooseClientAlias(types: Array<String>, issuers: Array<Principal>?, socket: Socket?) = null
                override fun getClientAliases(type: String, issuers: Array<Principal>?) = null
                override fun getCertificateChain(alias: String) = chain
                override fun getPrivateKey(alias: String) = key
            }), null, null)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val token = secret(ax).copyOf(PhoneLink.TOKEN)
    private val server = tls().serverSocketFactory.createServerSocket()
    private val room = Semaphore(4)
    private val nsd = ax.getSystemService(NsdManager::class.java)
    // Lets a phone find this TV after its address changes.
    private val announcement = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {}
        override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w("Couchdive", "Phone link not announced: $error") }
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
    }
    val audio = PhoneAudio()
    // These belong to the main thread.
    private var current: PhoneLink? = null
    private var talking = false
    private val lost = Runnable { if (talking) SkydiveForeground.active?.end(ax.getString(R.string.phone_lost)) }

    init {
        Thread({
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress(PhoneLink.PORT))
                while (true) {
                    val socket = server.accept()
                    if (!room.tryAcquire()) { socket.close(); continue }
                    Thread({ try { serve(socket) } finally { room.release() } }, "Couchdive-phone").start()
                }
            } catch (error: IOException) {
                if (!server.isClosed) Log.w("Couchdive", "Phone link stopped: ${error.message}")
            }
        }, "Couchdive-phones").start()
        nsd?.registerService(NsdServiceInfo().apply {
            serviceName = "Couchdive"
            serviceType = PhoneLink.SERVICE
            port = PhoneLink.PORT
        }, NsdManager.PROTOCOL_DNS_SD, announcement)
    }

    private fun serve(socket: Socket) {
        var link: PhoneLink? = null
        try {
            socket.soTimeout = 5_000
            socket.tcpNoDelay = true
            link = PhoneLink(socket)
            val hello = link.read()
            if (hello.type != PhoneLink.HELLO || hello.data.size !in PhoneLink.TOKEN..PhoneLink.TOKEN + 200 ||
                !MessageDigest.isEqual(token, hello.data.copyOf(PhoneLink.TOKEN))) {
                link.write(PhoneLink.STATE, byteArrayOf(PhoneLink.REFUSED.toByte()))
                return
            }
            val name = String(hello.data, PhoneLink.TOKEN, hello.data.size - PhoneLink.TOKEN).ifBlank { "phone" }.take(40)
            main.post { paired(name) }
            socket.soTimeout = 10_000
            link.write(PhoneLink.STATE, byteArrayOf(PhoneLink.READY.toByte()) + tvName(ax).toByteArray())
            while (true) {
                val message = link.read()
                when (message.type) {
                    PhoneLink.START -> main.post { start(link) }
                    PhoneLink.AUDIO -> if (link === speaking) audio.add(message.data)
                    PhoneLink.STOP -> main.post { if (link === current) SkydiveForeground.active?.end() }
                    PhoneLink.PING -> link.write(PhoneLink.PING)
                }
            }
        } catch (_: IOException) {
        } finally {
            link?.close() ?: runCatching { socket.close() }
            main.post { if (link != null && link === current) dropped() }
        }
    }

    @Volatile private var speaking: PhoneLink? = null

    private fun paired(name: String) {
        if (name == phone(ax)) return
        prefs(ax).edit().putString("name", name).apply()
        Log.i("Couchdive", "Phone paired")
        MainActivity.update()
    }

    private fun start(link: PhoneLink) {
        if (server.isClosed) return link.close() // Phones were forgotten in the meantime.
        main.removeCallbacks(lost)
        val session = SkydiveForeground.active
        val problem = when {
            session != null -> null
            !ChatLogin(ax).signedIn -> R.string.phone_sign_in
            !ax.getSystemService(PowerManager::class.java)!!.isInteractive -> R.string.phone_tv_off
            else -> null
        }
        if (problem != null) return link.state(PhoneLink.ENDED, ax.getString(problem))
        if (current !== link) current?.close()
        current = link
        speaking = link
        talking = true
        audio.clear()
        Log.i("Couchdive", "Phone is the microphone")
        try {
            if (session == null) ax.startForegroundService(Intent(ax, SkydiveForeground::class.java).putExtra("task", "").putExtra("phone", true))
            else session.usePhone(audio)
        } catch (error: RuntimeException) {
            Log.w("Couchdive", "Phone start failed: ${error.javaClass.simpleName}")
            return ended(ax.getString(R.string.phone_not_started))
        }
        link.state(if (session?.connected == true) PhoneLink.LISTENING else PhoneLink.CONNECTING)
    }

    private fun dropped() {
        current = null
        speaking = null
        main.postDelayed(lost, LOST_MS)
    }

    /** The session can hear now. */
    fun listening() { current?.state(PhoneLink.LISTENING) }

    /** The session ended, here or on the phone. */
    fun ended(reason: String?) {
        main.removeCallbacks(lost)
        talking = false
        speaking = null
        current?.let { it.state(PhoneLink.ENDED, reason.orEmpty(), then = it::close) }
        current = null
    }

    override fun close() {
        ended(null)
        runCatching { nsd?.unregisterService(announcement) }
        runCatching { server.close() }
    }
}
