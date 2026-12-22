package inc.`fun`.joyride

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.*
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.*
import java.security.*
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/** Public-client PKCE. Only the system browser sees the login page. */
class ChatLogin(context: Context) {
    companion object {
        // Finish before Android's three-minute shortService limit, including the last socket read.
        private const val CALLBACK_TIMEOUT_MS = 170_000L
        const val RETURN_SCHEME = "inc.fun.joyride.signin"
        // OpenAI's device codes expire after 15 minutes.
        private const val DEVICE_TIMEOUT_MS = 15 * 60_000L
    }

    private val returnMessage = context.getString(R.string.return_to_finish)
    private val declinedMessage = context.getString(R.string.login_cancelled)
    private val store = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val client = "app_EMoamEEZ73f0CkXaXp7hrann"
    private val issuer = "https://auth.openai.com"
    private val callback = "http://127.0.0.1:1455/auth/callback"
    private val alias = "joyride.login"
    val signedIn get() = store.contains("session")

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM).setEncryptionPaddings(ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun signOut() {
        store.edit().clear().apply()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    private fun encode(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun random() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    suspend fun login(
        switching: Boolean = false,
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
        awaitReturn: suspend () -> Unit
    ) {
        val state = random()
        val verifier = random()
        val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val query = mapOf("response_type" to "code", "client_id" to client, "redirect_uri" to callback,
            "scope" to "openid profile email offline_access", "state" to state,
            "code_challenge" to challenge, "code_challenge_method" to "S256",
            "id_token_add_organizations" to "true", "codex_cli_simplified_flow" to "true",
            "originator" to "skydroid")
        val url = Uri.parse("$issuer/oauth/authorize").buildUpon()
        if (switching) {
            url.appendQueryParameter("prompt", "select_account")
            // Let the browser offer another workspace even with the same email.
            runCatching { ChatCredentials.stored(readSession()).accountId }.getOrNull()?.let {
                url.appendQueryParameter("current_workspace_id", it)
            }
        }
        query.forEach { (k,v) -> url.appendQueryParameter(k,v) }
        val code = receiveCode(url.build(), state, openBrowser)
        // Android can block DNS for the whole time the browser is in front.
        // Close the listener first and hold the one-time code only in memory.
        awaitReturn()
        exchange(mapOf("grant_type" to "authorization_code", "code" to code,
            "redirect_uri" to callback, "code_verifier" to verifier))
    }

    private suspend fun receiveCode(
        url: Uri, state: String, openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean
    ): String {
        ServerSocket().use { server ->
            server.reuseAddress = true
            server.bind(InetSocketAddress("127.0.0.1", 1455))
            val autoReturn = openBrowser(url, server::close)
            val until = android.os.SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS
            while (android.os.SystemClock.elapsedRealtime() < until) {
                val connection = try {
                    server.soTimeout = (until - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
                    server.accept()
                } catch (failure: SocketException) {
                    if (server.isClosed) throw Denied()
                    throw failure
                }
                connection.use client@{ socket ->
                    socket.soTimeout = 3000
                    val line = runCatching {
                        val input = socket.getInputStream().buffered()
                        buildString {
                            while (length < 16384 && android.os.SystemClock.elapsedRealtime() < until) {
                                val c = input.read()
                                if (c < 0 || c == 10) break
                                append(c.toChar())
                            }
                        }
                    }.getOrNull() ?: return@client
                    if (!line.startsWith("GET /auth/callback?")) return@client
                    val uri = Uri.parse(line.split(" ")[1])
                    if (uri.getQueryParameter("state") != state) return@client
                    val code = uri.getQueryParameter("code")?.takeIf {
                        it.isNotBlank() && uri.getQueryParameter("error") == null
                    }
                    val body = (if (code != null) returnMessage else declinedMessage).toByteArray(Charsets.UTF_8)
                    runCatching {
                        val output = socket.getOutputStream()
                        // The Auth Tab consumes this fixed redirect only to close itself.
                        // Never forward the callback parameters to another URI.
                        val status = if (autoReturn) "302 Found\r\nLocation: $RETURN_SCHEME://complete" else "200 OK"
                        output.write(("HTTP/1.1 $status\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                            "Content-Type: text/plain; charset=utf-8\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray())
                        output.write(body)
                    }
                    return code ?: throw Denied()
                }
            }
            throw SocketTimeoutException("Sign-in expired")
        }
    }

    /** Device-code sign-in (the flow `codex login --device-auth` uses): the TV shows a code, a phone signs in. */
    suspend fun deviceLogin(showCode: suspend (url: String, code: String) -> Unit) {
        val start = postJson("$issuer/api/accounts/deviceauth/usercode", JSONObject().put("client_id", client))
            ?: throw ExchangeFailed(404)
        val id = start.getString("device_auth_id")
        val code = start.optString("user_code").ifEmpty { start.getString("usercode") }
        // The server sends the interval as a string ("5").
        val interval = start.optString("interval").toLongOrNull()?.coerceIn(1, 30) ?: 5
        showCode("$issuer/codex/device", code)
        val until = android.os.SystemClock.elapsedRealtime() + DEVICE_TIMEOUT_MS
        while (true) {
            // 403 and 404 mean the phone hasn't finished yet.
            val result = postJson("$issuer/api/accounts/deviceauth/token",
                JSONObject().put("device_auth_id", id).put("user_code", code))
            if (result != null) {
                exchange(mapOf("grant_type" to "authorization_code", "code" to result.getString("authorization_code"),
                    "redirect_uri" to "$issuer/deviceauth/callback", "code_verifier" to result.getString("code_verifier")))
                return
            }
            if (android.os.SystemClock.elapsedRealtime() > until) throw SocketTimeoutException("Sign-in code expired")
            kotlinx.coroutines.delay(interval * 1000)
        }
    }

    /** Returns the JSON body on 200, null on 403/404 (still pending), and throws on anything else. */
    private fun postJson(url: String, body: JSONObject): JSONObject? {
        val request = URL(url).openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 10000
            request.readTimeout = 15000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/json")
            request.outputStream.use { it.write(body.toString().toByteArray()) }
            return when (val status = request.responseCode) {
                200 -> request.inputStream.use { JSONObject(String(it.readUpTo(131072))) }
                403, 404 -> null
                else -> throw ExchangeFailed(status)
            }
        } finally { request.disconnect() }
    }

    class Denied : Exception()
    class ExchangeFailed(val status: Int) : Exception()

    private fun readSession(): JSONObject {
        val data = Base64.decode(store.getString("session", ""), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
        return JSONObject(String(cipher.doFinal(data, 12, data.size - 12)))
    }

    internal fun access(refresh: Boolean): ChatCredentials {
        val auth = readSession()
        val credentials = ChatCredentials.stored(auth)
        if (!refresh && auth.getLong("expires") > System.currentTimeMillis() + 60_000)
            return credentials
        return exchange(mapOf("grant_type" to "refresh_token", "refresh_token" to auth.getString("refresh_token")), credentials)
    }

    private fun exchange(fields: Map<String, String>, refreshing: ChatCredentials? = null): ChatCredentials {
        val request = URL("$issuer/oauth/token").openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 10000
            request.readTimeout = 15000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type","application/x-www-form-urlencoded")
            val body = (fields + ("client_id" to client)).entries.joinToString("&") { (k,v) -> "$k=${Uri.encode(v)}" }
            request.outputStream.use { it.write(body.toByteArray()) }
            val status = request.responseCode
            if (status != 200) throw ExchangeFailed(status)
            val result = request.inputStream.use { JSONObject(String(it.readUpTo(131072))) }
            val access = ChatCredentials.exchanged(result, refreshing)
            val auth = JSONObject().put("access_token", access.token)
                .put("account_id", access.accountId)
                .put("refresh_token", result.optString("refresh_token").ifEmpty { fields["refresh_token"] })
                .put("expires", System.currentTimeMillis() + result.optLong("expires_in", 3600) * 1000)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val bytes = cipher.iv + cipher.doFinal(auth.toString().toByteArray())
            check(store.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
            return access
        } finally { request.disconnect() }
    }
}

/** InputStream.readNBytes, which Android only has from version 13. */
internal fun InputStream.readUpTo(max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val part = ByteArray(8192)
    while (out.size() < max) {
        val count = read(part, 0, minOf(part.size, max - out.size()))
        if (count < 0) break
        out.write(part, 0, count)
    }
    return out.toByteArray()
}
