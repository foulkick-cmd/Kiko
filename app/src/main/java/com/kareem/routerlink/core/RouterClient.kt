package com.kareem.routerlink.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

class AuthException(message: String) : IOException(message)
class ApiException(message: String) : IOException(message)

/**
 * Login: GET /getRSAPublickKey, then an encrypted POST /UserLogin (per published reverse
 * engineering of newer Zyxel devices); plaintext login is used only if the key endpoint
 * returns 404. Only oid=cellwan_status is confirmed, and only for the NR5103E v1.
 */
class RouterClient(
    private val transport: Transport,
    private val log: DebugLog,
    private val trust: CertStore? = null
) {
    private var username = "admin"
    private var password = ""
    private var aesKey: ByteArray? = null
    private var sessionKey = ""

    @Volatile
    var loggedIn = false
        private set

    @Synchronized
    fun login(user: String, pass: String) {
        username = user
        password = pass
        loggedIn = false
        aesKey = null
        sessionKey = ""
        transport.clearCookies()

        val keyReply = transport.request("GET", "/getRSAPublickKey")
        log.add("GET /getRSAPublickKey -> HTTP ${keyReply.status}", keyReply.body)
        val pem = json(keyReply.body)?.optString("RSAPublicKey").orEmpty()
        if (pem.isEmpty() && keyReply.status != 404) {
            throw ApiException("No RSA key from router (HTTP ${keyReply.status}). See Debug.")
        }

        if (!transport.secure) {
            if (pem.isEmpty()) throw ApiException("No encryption key over HTTP, so the password was not sent.")
            val known = trust?.rsaKey
            if (known != null && known != pem.trim()) throw CertificateChangedException("login key")
        }

        val login = JSONObject()
            .put("Input_Account", user)
            .put("Input_Passwd", Crypto.b64(pass.toByteArray()))
            .put("currLang", "en")
            .put("RememberPassword", 0)
            .put("SHA512_password", false)

        val body = if (pem.isEmpty()) {
            login.toString()
        } else {
            val key = Crypto.randomBytes(32)
            val iv = Crypto.randomBytes(32)
            aesKey = key
            JSONObject()
                .put("content", Crypto.b64(Crypto.aesEncrypt(login.toString().toByteArray(), key, iv)))
                .put("key", Crypto.b64(Crypto.rsaEncrypt(pem, Crypto.b64(key).toByteArray())))
                .put("iv", Crypto.b64(iv))
                .toString()
        }

        val reply = transport.request("POST", "/UserLogin", body)
        val text = decrypt(reply.body)
        log.add("POST /UserLogin (${if (pem.isEmpty()) "plain" else "encrypted"}) -> HTTP ${reply.status}", text)
        val result = json(text)?.optString("result").orEmpty()
        if (reply.status == 401 || reply.status == 403 || (result.isNotEmpty() && result != SUCCESS)) {
            throw AuthException(
                "Login refused (HTTP ${reply.status} $result). Check the password. " +
                    "Do not retry many times: the router may lock the account."
            )
        }
        if (reply.status !in 200..299) throw ApiException("Login failed: HTTP ${reply.status}. See Debug.")
        sessionKey = json(text)?.opt("sessionkey")?.toString().orEmpty()
        if (pem.isNotEmpty()) trust?.rsaKey = pem.trim()
        loggedIn = true
    }

    private fun decrypt(body: String): String {
        val key = aesKey ?: return body
        val obj = json(body) ?: return body
        if (!obj.has("content") || !obj.has("iv")) return body
        return try {
            Crypto.aesDecrypt(Crypto.unb64(obj.getString("content")), key, Crypto.unb64(obj.getString("iv")))
                .decodeToString()
        } catch (e: Exception) {
            log.add("Decryption failed: ${e.javaClass.simpleName}", body)
            body
        }
    }

    private fun encrypt(plain: String): String {
        val key = aesKey ?: return plain
        val iv = Crypto.randomBytes(32)
        return JSONObject()
            .put("content", Crypto.b64(Crypto.aesEncrypt(plain.toByteArray(), key, iv)))
            .put("iv", Crypto.b64(iv))
            .toString()
    }

    private fun send(method: String, path: String, body: String?): HttpResult {
        var url = path
        val headers = HashMap<String, String>()
        if (method != "GET" && sessionKey.isNotEmpty()) {
            url += (if ('?' in url) "&" else "?") + "sessionkey=" + URLEncoder.encode(sessionKey, "UTF-8")
            headers["CSRFToken"] = sessionKey
        }
        val reply = try {
            transport.request(method, url, body?.let { encrypt(it) }, headers)
        } catch (e: IOException) {
            log.add("$method $path failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val text = decrypt(reply.body)
        log.add("$method $path -> HTTP ${reply.status}", text)
        if (body != null) log.add("  request body", body)
        return HttpResult(reply.status, text)
    }

    /** GET any path on the router. A lapsed session is renewed once; reads only. */
    @Synchronized
    fun get(path: String): HttpResult {
        if (!loggedIn) throw ApiException("Not logged in")
        val first = send("GET", path, null)
        if (first.status != 401) return first
        login(username, password)
        return send("GET", path, null)
    }

    /** A static file of the web page. Only its size is logged. */
    @Synchronized
    fun fetch(path: String): String? {
        val reply = transport.request("GET", path)
        log.add("GET $path -> HTTP ${reply.status}, ${reply.body.length} characters")
        return reply.body.takeIf { reply.status in 200..299 }
    }

    /** Returns the "Object" array of a DAL read. */
    fun dalGet(oid: String): List<JSONObject> {
        val reply = get("/cgi-bin/DAL?oid=$oid")
        if (reply.status !in 200..299) throw ApiException("oid=$oid: HTTP ${reply.status}")
        val obj = json(reply.body) ?: throw ApiException("oid=$oid: response is not JSON")
        val result = obj.optString("result")
        if (result.isNotEmpty() && result != SUCCESS) throw ApiException("oid=$oid: $result")
        val array: JSONArray = obj.optJSONArray("Object") ?: throw ApiException("oid=$oid: no Object in response")
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    /** Writes are never repeated automatically (a repeated wrong PIN can lock the SIM). */
    @Synchronized
    fun dalPut(oid: String, obj: JSONObject) {
        if (!loggedIn) throw ApiException("Not logged in")
        check(send("PUT", "/cgi-bin/DAL?oid=$oid", obj.toString()), "Write to $oid")
    }

    @Synchronized
    fun reboot() {
        if (!loggedIn) throw ApiException("Not logged in")
        check(send("POST", "/cgi-bin/Reboot", null), "Reboot")
        loggedIn = false
    }

    @Synchronized
    fun logout() {
        if (!loggedIn) return
        try {
            send("POST", "/cgi-bin/UserLogout", null)
        } finally {
            loggedIn = false
            aesKey = null
            sessionKey = ""
            transport.clearCookies()
        }
    }

    private fun check(reply: HttpResult, what: String) {
        val result = json(reply.body)?.optString("result").orEmpty()
        if (reply.status !in 200..299 || (result.isNotEmpty() && result != SUCCESS)) {
            throw ApiException("$what failed: HTTP ${reply.status} $result")
        }
    }

    companion object {
        private const val SUCCESS = "ZCFG_SUCCESS"

        fun json(text: String): JSONObject? = try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
    }
}
