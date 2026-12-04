package com.hearport.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class Credential(val spki: ByteArray, val peerId: ByteArray, val secret: ByteArray) {
    init { require(spki.size == 32 && peerId.size == 16 && secret.size == 32) }
    val id get() = spki.toHex()

    fun mac(nonce: ByteArray): ByteArray {
        require(nonce.size == 32)
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret, "HmacSHA256"))
            update("HearPort-Auth-v1".encodeToByteArray())
            update(nonce)
            doFinal(spki)
        }
    }
}

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
internal fun sameIdentity(first: ByteArray, second: ByteArray) = MessageDigest.isEqual(first, second)

internal fun spkiHash(der: ByteArray): ByteArray {
    val certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    return MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
}

internal class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("paired-computers", Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY, null) as? SecretKey)?.let { return it }
        check(create) { "The device pairing key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    @Synchronized
    fun save(credential: Credential, computer: Computer) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(credential.spki)
        val plaintext = credential.peerId + credential.secret
        val encrypted = try { cipher.doFinal(plaintext) } finally { plaintext.fill(0) }
        val entry = JSONObject().put("name", computer.name).put("host", computer.host)
            .put("port", computer.port).put("iv", encode(cipher.iv)).put("payload", encode(encrypted))
        check(prefs.edit().putString(credential.id, entry.toString()).commit()) {
            "Could not save the paired computer"
        }
    }

    fun computers(): List<Computer> = prefs.all.mapNotNull { (id, data) ->
        runCatching {
            val record = JSONObject(data as String)
            Computer(record.getString("name"), record.getString("host"), record.getInt("port"), id)
        }.getOrNull()
    }.sortedBy { it.name.lowercase() }

    fun load(id: String): Credential? {
        val record = prefs.getString(id, null)?.let(::JSONObject) ?: return null
        require(id.matches(Regex("[0-9a-f]{64}")))
        val spki = ByteArray(32) { id.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, decode(record.getString("iv"))))
        cipher.updateAAD(spki)
        val plaintext = cipher.doFinal(decode(record.getString("payload")))
        try {
            require(plaintext.size == 48)
            return Credential(spki, plaintext.copyOfRange(0, 16), plaintext.copyOfRange(16, 48))
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun forget(id: String) { prefs.edit().remove(id).apply() }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(text: String) = Base64.decode(text, Base64.NO_WRAP)
    private companion object { const val KEY = "HearPort paired PCs v1" }
}
