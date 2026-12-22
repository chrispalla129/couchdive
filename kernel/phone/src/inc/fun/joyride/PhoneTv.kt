package inc.`fun`.joyride

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import inc.`fun`.joyride.skydive.PhoneLink
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** A TV this phone can talk to. The secret names the TV's certificate and lets this phone in. */
internal class PhoneTv(name: String, val address: InetAddress, val port: Int, private val secret: ByteArray) {
    /** Its own answer once connected, until then what the link said. */
    var name = clean(name)
        private set

    companion object {
        private fun clean(name: String) = name.filterNot(Char::isISOControl).trim().take(40).ifEmpty { "your TV" }
        private fun prefs(context: Context) = context.getSharedPreferences("phone_tv", Context.MODE_PRIVATE)
        fun saved(context: Context) = prefs(context).getString("link", null)?.let { from(Uri.parse(it)) }
        fun forget(context: Context) = prefs(context).edit().clear().apply()

        /** Null unless it's a complete pairing link to an address in the home. */
        fun from(link: Uri): PhoneTv? = try {
            if (link.scheme != "ripcord" || link.host != "pair") null
            else of(link.getQueryParameter("n"), link.getQueryParameter("h"), link.getQueryParameter("p"),
                Base64.decode(link.getQueryParameter("k").orEmpty(), Base64.URL_SAFE))
        } catch (_: IllegalArgumentException) { null }

        /** What the TV's second QR code says: its web page, with the secret after the #. */
        fun scanned(text: String): PhoneTv? {
            val page = Uri.parse(text)
            if (page.scheme != "http" || page.host == null || page.encodedFragment == null) return null
            return from(Uri.parse("ripcord://pair?h=${page.host}&p=${PhoneLink.PORT}&k=${page.encodedFragment}"))
        }

        fun of(name: String?, host: String?, port: String?, secret: ByteArray): PhoneTv? {
            val address = PhoneLink.local(host.orEmpty()) ?: return null
            val number = port?.toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
            if (secret.size != PhoneLink.SECRET) return null
            return PhoneTv(name.orEmpty(), address, number, secret)
        }
    }

    fun save(context: Context) = prefs(context).edit().putString("link", Uri.Builder().scheme("ripcord").authority("pair")
        .appendQueryParameter("n", name).appendQueryParameter("h", address.hostAddress).appendQueryParameter("p", "$port")
        .appendQueryParameter("k", Base64.encodeToString(secret, Base64.URL_SAFE or Base64.NO_WRAP)).toString()).apply()

    fun at(address: InetAddress, port: Int) = PhoneTv(name, address, port, secret)

    class Refused : IOException("The TV no longer knows this phone")

    /** Connects and says hello. Fails if anything but that TV answers, before telling it the token. */
    fun connect(): PhoneLink {
        // The TV signs its own certificate, so it's recognised by fingerprint instead of by who issued it.
        @SuppressLint("CustomX509TrustManager") val trust = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(chain[0].encoded),
                        secret.copyOfRange(PhoneLink.TOKEN, PhoneLink.SECRET))) throw CertificateException("Not the paired TV")
            }
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val socket = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory.createSocket() as SSLSocket
        try {
            socket.connect(InetSocketAddress(address, port), 3_000)
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            socket.startHandshake()
            val link = PhoneLink(socket)
            link.write(PhoneLink.HELLO, secret.copyOf(PhoneLink.TOKEN) + Build.MODEL.take(40).toByteArray())
            val answer = link.read()
            if (answer.type != PhoneLink.STATE || answer.data.firstOrNull()?.toInt() != PhoneLink.READY) {
                link.close()
                throw Refused()
            }
            if (answer.data.size > 1) name = clean(String(answer.data, 1, answer.data.size - 1))
            return link
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    /** Looks for the TV on this network, in case its address changed. */
    fun find(context: Context): PhoneTv? {
        val manager = context.getSystemService(NsdManager::class.java) ?: return null
        val found = LinkedBlockingQueue<NsdServiceInfo>()
        val search = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { found.add(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) {}
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }
        manager.discoverServices(PhoneLink.SERVICE, NsdManager.PROTOCOL_DNS_SD, search)
        try {
            val until = SystemClock.elapsedRealtime() + 4_000
            while (true) {
                val info = found.poll(until - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS) ?: return null
                val answer = LinkedBlockingQueue<Result<NsdServiceInfo>>()
                @Suppress("DEPRECATION") // Its replacement needs Android 14.
                manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(info: NsdServiceInfo) { answer.add(Result.success(info)) }
                    override fun onResolveFailed(info: NsdServiceInfo, error: Int) { answer.add(Result.failure(IOException())) }
                })
                @Suppress("DEPRECATION")
                val host = answer.poll(2, TimeUnit.SECONDS)?.getOrNull() ?: continue
                @Suppress("DEPRECATION")
                val addresses = if (Build.VERSION.SDK_INT >= 34) host.hostAddresses else listOfNotNull(host.host)
                val address = addresses.firstNotNullOfOrNull { PhoneLink.local(it.hostAddress.orEmpty()) } ?: continue
                // Only the paired TV has the right certificate.
                val tv = at(address, host.port)
                if (runCatching { tv.connect().close() }.isSuccess) return tv
            }
        } finally { runCatching { manager.stopServiceDiscovery(search) } }
    }
}
