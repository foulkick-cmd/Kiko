package com.kareem.routerlink.core

import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import org.bouncycastle.tls.TlsNoCloseNotifyException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

class HttpResult(val status: Int, val body: String)

class HttpReply(val status: Int, val headers: List<Pair<String, String>>, val body: String)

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
 * HTTP/1.1 to the router only, written directly on a socket. Android's own HTTP stack is not
 * used: its TLS could not parse this router's certificate, and it rejected the replacement
 * TLS socket ("Unexpected protocol"). The self-signed certificate is accepted on these
 * connections alone; no global TLS setting is changed.
 */
class RouterTransport(
    private val host: String,
    private val certStore: CertStore,
    private val newSocket: () -> Socket = { Socket() },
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

    override val secure get() = !useHttp()

    @Synchronized
    override fun clearCookies() = cookies.clear()

    /**
     * A VPN or DNS app can forbid tying a socket to the Wi-Fi. That fails before anything is
     * sent, so connecting again unbound is safe, writes included.
     */
    private fun connect(port: Int): Socket {
        val address = InetSocketAddress(host, port)
        fun open(socket: Socket): Socket = try {
            socket.apply { connect(address, 5000) }
        } catch (e: IOException) {
            socket.close()
            throw e
        }
        return try {
            open(newSocket())
        } catch (e: IOException) {
            val refused = generateSequence<Throwable>(e) { it.cause }
                .any { it.message?.contains("Binding socket to network") == true }
            if (!refused) throw e
            open(Socket())
        }
    }

    @Synchronized
    override fun request(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
        // A space or line break would let typed text add its own request lines.
        if (!path.startsWith("/") || path.any { it <= ' ' }) throw IOException("Invalid path")
        val tls = secure
        var socket = connect(if (tls) 443 else 80)
        try {
            socket.soTimeout = 10000
            if (tls) {
                socket = socketFactory.createSocket(socket, host, 443, true)
                (socket as SSLSocket).startHandshake()
            }
            val data = body?.toByteArray()
            val head = StringBuilder("$method $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n")
            head.append("Accept: application/json, text/plain, */*\r\n")
            if (cookies.isNotEmpty()) {
                head.append("Cookie: " + cookies.entries.joinToString("; ") { "${it.key}=${it.value}" } + "\r\n")
            }
            headers.forEach { head.append("${it.key}: ${it.value}\r\n") }
            if (data != null) head.append("Content-Type: application/json\r\n")
            if (data != null || method != "GET") head.append("Content-Length: ${data?.size ?: 0}\r\n")
            head.append("\r\n")
            val out = socket.getOutputStream()
            out.write(head.toString().toByteArray() + (data ?: ByteArray(0)))
            out.flush()

            val reply = readReply(socket.getInputStream())
            reply.headers.filter { it.first.equals("Set-Cookie", true) }.forEach {
                val pair = it.second.substringBefore(';')
                if ('=' in pair) cookies[pair.substringBefore('=').trim()] = pair.substringAfter('=')
            }
            return HttpResult(reply.status, reply.body)
        } catch (e: IOException) {
            if (generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("Router certificate changed") == true }) {
                throw CertificateChangedException()
            }
            throw e
        } finally {
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val MAX_BODY = 16 * 1024 * 1024

        /**
         * Small web servers often close without the TLS goodbye. That counts as the end; a reply
         * with a declared length that was cut off is still reported.
         */
        private fun InputStream.readOrEnd(buffer: ByteArray, length: Int): Int = try {
            read(buffer, 0, length)
        } catch (e: TlsNoCloseNotifyException) {
            -1
        }

        private fun line(input: InputStream): String {
            val out = StringBuilder()
            val one = ByteArray(1)
            while (true) {
                if (input.readOrEnd(one, 1) < 0) {
                    if (out.isEmpty()) throw IOException("The router closed the connection without a complete reply")
                    break
                }
                val c = (one[0].toInt() and 0xff).toChar()
                if (c == '\n') break
                if (c != '\r') out.append(c)
                if (out.length > 16384) throw IOException("Reply header too long")
            }
            return out.toString()
        }

        /** Reads [length] bytes, or up to the end of the stream when [length] is null. */
        private fun copy(input: InputStream, out: ByteArrayOutputStream, length: Int?) {
            val buffer = ByteArray(8192)
            var left = length ?: Int.MAX_VALUE
            while (left > 0) {
                val n = input.readOrEnd(buffer, minOf(left, buffer.size))
                if (n < 0) {
                    if (length != null) throw IOException("The router's reply was cut off")
                    return
                }
                out.write(buffer, 0, n)
                left -= n
                if (out.size() > MAX_BODY) throw IOException("Reply too large")
            }
        }

        fun readReply(stream: InputStream): HttpReply {
            val input = BufferedInputStream(stream)
            var status: Int
            var headers: ArrayList<Pair<String, String>>
            do {
                val first = line(input)
                status = first.split(' ').getOrNull(1)?.toIntOrNull()
                    ?: throw IOException("Not an HTTP reply: ${first.take(40)}")
                headers = ArrayList()
                while (true) {
                    val h = line(input)
                    if (h.isEmpty()) break
                    headers.add(h.substringBefore(':').trim() to h.substringAfter(':', "").trim())
                }
            } while (status == 100)

            fun header(name: String) = headers.firstOrNull { it.first.equals(name, true) }?.second
            val out = ByteArrayOutputStream()
            val length = header("Content-Length")?.toIntOrNull()
            if (status == 204 || status == 304) {
                // No body.
            } else if (header("Transfer-Encoding")?.contains("chunked", true) == true) {
                while (true) {
                    val size = line(input).substringBefore(';').trim().toIntOrNull(16)
                        ?: throw IOException("Bad chunked reply")
                    if (size == 0) break
                    if (size < 0 || size > MAX_BODY) throw IOException("Reply too large")
                    copy(input, out, size)
                    line(input)
                }
            } else {
                if (length != null && (length < 0 || length > MAX_BODY)) throw IOException("Reply too large")
                copy(input, out, length)
            }
            var bytes = out.toByteArray()
            // Small web servers may send script files pre-compressed even when not asked to.
            if (header("Content-Encoding")?.contains("gzip", true) == true && bytes.isNotEmpty()) {
                val plain = ByteArrayOutputStream()
                copy(GZIPInputStream(bytes.inputStream()), plain, null)
                bytes = plain.toByteArray()
            }
            return HttpReply(status, headers, bytes.decodeToString())
        }
    }
}
