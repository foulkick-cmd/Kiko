package com.kareem.routerlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.kareem.routerlink.core.ApiException
import com.kareem.routerlink.core.CertStore
import com.kareem.routerlink.core.Crypto
import com.kareem.routerlink.core.NetTest
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Admin password encrypted with a key that never leaves the Android Keystore. */
class Store(context: Context) : CertStore {
    private val prefs = context.getSharedPreferences("routerlink", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    var password: String?
        get() = try {
            prefs.getString("password", null)?.let { saved ->
                val (iv, data) = saved.split(':').map { Crypto.unb64(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                cipher.doFinal(data).decodeToString()
            }
        } catch (e: Exception) {
            null
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove("password").apply()
                return
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val data = cipher.doFinal(value.toByteArray())
            prefs.edit().putString("password", Crypto.b64(cipher.iv) + ":" + Crypto.b64(data)).apply()
        }

    override var fingerprint: String?
        get() = prefs.getString("certificate", null)
        set(value) {
            prefs.edit().putString("certificate", value).apply()
        }

    override var rsaKey: String?
        get() = prefs.getString("rsaKey", null)
        set(value) {
            prefs.edit().putString("rsaKey", value).apply()
        }

    /** Fast refresh of the Monitor tab while it is on screen. */
    var liveMonitor: Boolean
        get() = prefs.getBoolean("liveMonitor", true)
        set(value) {
            prefs.edit().putBoolean("liveMonitor", value).apply()
        }

    /** Chosen by the user when HTTPS does not work. */
    var useHttp: Boolean
        get() = prefs.getBoolean("useHttp", false)
        set(value) {
            prefs.edit().putBoolean("useHttp", value).apply()
        }

    private companion object {
        const val ALIAS = "routerlink"
    }
}

/** Keeps router traffic on Wi-Fi even when Android prefers mobile data. */
class Phone(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)

    @Suppress("DEPRECATION")
    fun lan(): Network? = manager.allNetworks.firstOrNull {
        val c = manager.getNetworkCapabilities(it) ?: return@firstOrNull false
        !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    fun address(): String? = lan()?.let { network ->
        manager.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address }?.hostAddress
    }

    fun open(url: URL) = lan()?.openConnection(url) ?: url.openConnection()

    /** True when a VPN or similar stops the app from choosing the Wi-Fi itself. */
    private fun bindingRefused(network: Network): Boolean = try {
        Socket().use { network.bindSocket(it) }
        false
    } catch (e: Exception) {
        true
    }

    /** A socket tied to the Wi-Fi; refused by Android when a VPN claims all traffic. */
    fun socket(): Socket = lan()?.socketFactory?.createSocket() ?: Socket()

    fun publicIp(): String {
        val wifi = lan()
        // Unbound, the answer could be the mobile data address, so do not guess.
        if (wifi != null && bindingRefused(wifi)) throw ApiException("Turn off the VPN or DNS app to check the public IP.")
        val connection = open(URL("https://api.ipify.org"))
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        return connection.getInputStream().use { it.readBytes().decodeToString().trim() }
    }

    fun netTest(): NetTest {
        val network = lan() ?: return NetTest(null, null)
        // Unbound tests might run over mobile data and report the router as fine.
        if (bindingRefused(network)) return NetTest(null, null)
        val dns = try {
            network.getAllByName("www.google.com").isNotEmpty()
        } catch (e: Exception) {
            false
        }
        // The ping program follows the default network, so use it only when that is the Wi-Fi.
        val ping = if (manager.activeNetwork == network) ping() || tcp(network) else tcp(network)
        return NetTest(dns, ping)
    }

    private fun ping(): Boolean = try {
        val process = ProcessBuilder("/system/bin/ping", "-c", "3", "-W", "2", "8.8.8.8")
            .redirectErrorStream(true).start()
        val finished = process.waitFor(12, TimeUnit.SECONDS)
        if (!finished) process.destroy()
        finished && process.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    /** Fallback where ping is blocked: a TCP connection to a public address. */
    private fun tcp(network: Network): Boolean = try {
        network.socketFactory.createSocket().use { it.connect(InetSocketAddress("1.1.1.1", 443), 5000) }
        true
    } catch (e: Exception) {
        false
    }
}
