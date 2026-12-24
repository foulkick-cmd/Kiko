package com.kareem.routerlink.core

import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import org.bouncycastle.tls.TlsNoCloseNotifyException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager

class HttpResult(val status: Int, val body: String)

interface Transport {
    /** False when requests go over plain HTTP. */
    val secure: Boolean get() = true

    fun request(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): HttpResult
    fun clearCookies()
}

/** Remembers the router certificate seen at the first successful login. */
interface CertStore {
    var fingerprint: String?

    /** The router's login encryption key; protects the password when HTTP is used. */
    var rsaKey: String?
}

class CertificateChangedException(what: String = "certificate") : IOException(
    "The router $what changed. This may be another router, or the router was reset or restarted. " +
        "Use \"Trust new router certificate\" only if you are on your own network."
)

/**
 * HTTPS to the router only. The self-signed certificate is accepted on these connections
 * alone; no global TLS setting is changed.
 *
 * Uses Bouncy Castle's TLS instead of the platform's: Android (Conscrypt) could not parse
 * the public key in this router's certificate, so the handshake failed before any login.
 */
class RouterTransport(
    private val host: String,
    private val certStore: CertStore,
    private val opener: (URL) -> URLConnection = { it.openConnection() },
    private val useHttp: () -> Boolean = { false },
    private val onCertificate: (String) -> Unit = {}
) : Transport {
    private val cookies = LinkedHashMap<String, String>()

    @Volatile
    private var seenFingerprint: String? = null

    // "Extended" so that the TLS library does not wrap it in checks of its own.
    private val trustManager = object : X509ExtendedTrustManager() {
        private fun refuseClient(): Nothing = throw CertificateException("Client certificates are not used")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = refuseClient()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = refuseClient()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = refuseClient()
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun check(chain: Array<out X509Certificate>?) {
            val cert = chain?.firstOrNull() ?: throw CertificateException("No certificate")
            val der = cert.encoded
            val print = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
            if (print != seenFingerprint) {
                // The certificate is public; logging it lets a parsing fault be reproduced.
                onCertificate("key ${cert.publicKey.algorithm}, signature ${cert.sigAlgName}\n" + Base64.getEncoder().encodeToString(der))
            }
            seenFingerprint = print
            val pinned = certStore.fingerprint
            if (pinned != null && pinned != print) throw CertificateException("Router certificate changed")
        }
    }

    private val socketFactory = SSLContext.getInstance("TLS", BouncyCastleJsseProvider(Crypto.provider))
        .apply { init(null, arrayOf(trustManager), null) }.socketFactory

    /** Call after a successful login. */
    fun pinCertificate() {
        if (certStore.fingerprint == null) certStore.fingerprint = seenFingerprint
    }

    /**
     * Small web servers often close without the TLS goodbye. What arrived is kept; a cut-off
     * reply then fails to parse instead of being taken as complete.
     */
    private fun readAll(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        stream.use {
            try {
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            } catch (e: TlsNoCloseNotifyException) {
                // End of the reply.
            }
        }
        return out.toByteArray().decodeToString()
    }

    override val secure get() = !useHttp()

    @Synchronized
    override fun clearCookies() = cookies.clear()

    @Synchronized
    override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
        val url = URL((if (secure) "https://" else "http://") + host + path)
        return try {
            exchange(opener, url, method, body, headers)
        } catch (e: IOException) {
            // A VPN or DNS app can forbid tying a socket to the Wi-Fi. That fails before anything
            // is sent, so repeating the request unbound is safe, writes included.
            if (!bindingRefused(e)) throw e
            exchange({ it.openConnection() }, url, method, body, headers)
        }
    }

    private fun bindingRefused(e: Throwable) =
        generateSequence(e) { it.cause }.any { it.message?.contains("Binding socket to network") == true }

    private fun exchange(
        open: (URL) -> URLConnection,
        url: URL,
        method: String,
        body: String?,
        headers: Map<String, String>
    ): HttpResult {
        val conn = open(url) as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = socketFactory
            conn.hostnameVerifier = HostnameVerifier { name, _ -> name == host }
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            if (cookies.isNotEmpty()) {
                conn.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
            headers.forEach { conn.setRequestProperty(it.key, it.value) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = conn.responseCode
            conn.headerFields.forEach { (name, values) ->
                if (name != null && name.equals("Set-Cookie", ignoreCase = true)) {
                    values.forEach { line ->
                        val pair = line.substringBefore(';')
                        if ('=' in pair) cookies[pair.substringBefore('=').trim()] = pair.substringAfter('=')
                    }
                }
            }
            val stream = if (status < 400) conn.inputStream else conn.errorStream
            val text = stream?.let { readAll(it) } ?: ""
            return HttpResult(status, text)
        } catch (e: IOException) {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause.message?.contains("Router certificate changed") == true) throw CertificateChangedException()
                cause = cause.cause
            }
            throw e
        } finally {
            conn.disconnect()
        }
    }
}
