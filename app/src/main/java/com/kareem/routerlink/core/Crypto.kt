package com.kareem.routerlink.core

import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Encryption used by newer Zyxel web interfaces. NOT verified on the NR5103EV2. */
object Crypto {
    private val random = SecureRandom()

    /** Used where the platform rejects the router's keys; never registered globally. */
    val provider = BouncyCastleProvider()

    fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }
    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun unb64(text: String): ByteArray = Base64.getMimeDecoder().decode(text)

    private fun aes(mode: Int, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv.copyOf(16)))
        return cipher.doFinal(data)
    }

    fun aesEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray) = aes(Cipher.ENCRYPT_MODE, data, key, iv)
    fun aesDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray) = aes(Cipher.DECRYPT_MODE, data, key, iv)

    fun rsaEncrypt(publicKeyPem: String, data: ByteArray): ByteArray {
        val der = unb64(publicKeyPem.replace(Regex("-----(BEGIN|END)[^-]*-----"), ""))
        val publicKey = KeyFactory.getInstance("RSA", provider).generatePublic(X509EncodedKeySpec(der))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return cipher.doFinal(data)
    }
}
