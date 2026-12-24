package com.kareem.routerlink.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class HttpResult(val status: Int, val body: String)

interface Transport {
    fun request(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): HttpResult
    fun clearCookies()
}

/** Remembers the router certificate seen at the first successful login. */
interface CertStore {
    var fingerprint: String?
}

class CertificateChangedException :
    IOException("The router certificate changed. This may be another router, or the router was reset. Use \"Trust new router certificate\" only if you are on your own network.")

/**
 * HTTPS to the router only. The self-signed certificate is accepted on these connections
 * alone; no global TLS setting is changed.
 */
class RouterTransport(
    private val host: String,
    private val certStore: CertStore,
    private val opener: (URL) -> URLConnection = { it.openConnection() }
) : Transport {
    private val cookies = LinkedHashMap<String, String>()

    @Volatile
    private var seenFingerprint: String? = null

    private val trustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            throw CertificateException("Client certificates are not used")

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val cert = chain?.firstOrNull() ?: throw CertificateException("No certificate")
            val print = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString("") { "%02x".format(it) }
            seenFingerprint = print
            val pinned = certStore.fingerprint
            if (pinned != null && pinned != print) throw CertificateException("Router certificate changed")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val socketFactory = SSLContext.getInstance("TLS")
        .apply { init(null, arrayOf(trustManager), null) }.socketFactory

    /** Call after a successful login. */
    fun pinCertificate() {
        if (certStore.fingerprint == null) certStore.fingerprint = seenFingerprint
    }

    @Synchronized
    override fun clearCookies() = cookies.clear()

    @Synchronized
    override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
        val conn = opener(URL("https://$host$path")) as HttpURLConnection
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
            val text = stream?.use { it.readBytes().decodeToString() } ?: ""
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
