package com.dincer552.tvremote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID

object TicketDeviceKeys {
    private const val PREFS_NAME = "tv_ticket_center_v1"
    private const val KEY_DEVICE_ID = "ticket_device_id"
    private const val KEY_REGISTERED = "ticket_device_registered"
    private const val KEY_ALIAS = "tv_ticket_device_key_v1"
    private const val KEY_PENDING_LINK_ID = "ticket_pending_link_id"
    private const val KEY_PENDING_LINK_SECRET = "ticket_pending_link_secret"
    private const val KEY_PENDING_APPROVAL_URL = "ticket_pending_approval_url"
    private const val KEY_ACCESS_TOKEN = "ai_gateway_access_token_enc"
    private const val AES_ALIAS = "tv_ai_gateway_session_aes_v1"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isRegistered(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REGISTERED, false) &&
            !prefs(context).getString(KEY_DEVICE_ID, null).isNullOrBlank() &&
            !accessToken(context).isNullOrBlank()

    fun savedDeviceId(context: Context): String? =
        prefs(context).getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }

    fun registeredDeviceId(context: Context): String? =
        savedDeviceId(context).takeIf { isRegistered(context) }

    fun deviceId(context: Context): String {
        savedDeviceId(context)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs(context).edit().putString(KEY_DEVICE_ID, id).putBoolean(KEY_REGISTERED, false).apply()
        return id
    }

    fun markRegistered(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_REGISTERED, true)
            .remove(KEY_PENDING_LINK_ID)
            .remove(KEY_PENDING_LINK_SECRET)
            .remove(KEY_PENDING_APPROVAL_URL)
            .apply()
    }

    fun savePendingLink(context: Context, requestId: String, pollSecret: String, approvalUrl: String) {
        prefs(context).edit()
            .putBoolean(KEY_REGISTERED, false)
            .putString(KEY_PENDING_LINK_ID, requestId)
            .putString(KEY_PENDING_LINK_SECRET, pollSecret)
            .putString(KEY_PENDING_APPROVAL_URL, approvalUrl)
            .apply()
    }

    fun pendingLinkId(context: Context): String? =
        prefs(context).getString(KEY_PENDING_LINK_ID, null)?.takeIf { it.isNotBlank() }

    fun pendingLinkSecret(context: Context): String? =
        prefs(context).getString(KEY_PENDING_LINK_SECRET, null)?.takeIf { it.isNotBlank() }

    fun pendingApprovalUrl(context: Context): String? =
        prefs(context).getString(KEY_PENDING_APPROVAL_URL, null)?.takeIf { it.isNotBlank() }

    fun clearPendingLink(context: Context) {
        prefs(context).edit()
            .remove(KEY_PENDING_LINK_ID)
            .remove(KEY_PENDING_LINK_SECRET)
            .remove(KEY_PENDING_APPROVAL_URL)
            .apply()
    }

    private fun sessionEncryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(AES_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            AES_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun storeAccessToken(context: Context, token: String) {
        require(token.isNotBlank() && token.length in 40..200) { "AI oturum anahtarı geçersiz." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sessionEncryptionKey())
        val ciphertext = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + ciphertext
        val encoded = Base64.getEncoder().encodeToString(packed)
        prefs(context).edit().putString(KEY_ACCESS_TOKEN, encoded).apply()
    }

    fun accessToken(context: Context): String? {
        val encoded = prefs(context).getString(KEY_ACCESS_TOKEN, null) ?: return null
        return runCatching {
            val packed = Base64.getDecoder().decode(encoded)
            require(packed.size > 12) { "Şifreli oturum verisi eksik." }
            val iv = packed.copyOfRange(0, 12)
            val ciphertext = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, sessionEncryptionKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrElse {
            prefs(context).edit().remove(KEY_ACCESS_TOKEN).putBoolean(KEY_REGISTERED, false).apply()
            null
        }
    }

    fun clearAccessToken(context: Context) {
        prefs(context).edit().remove(KEY_ACCESS_TOKEN).putBoolean(KEY_REGISTERED, false).apply()
    }

    fun markUnregistered(context: Context) {
        clearAccessToken(context)
    }

    fun rotateDeviceId(context: Context): String {
        val id = UUID.randomUUID().toString()
        prefs(context).edit().putString(KEY_DEVICE_ID, id).putBoolean(KEY_REGISTERED, false)
            .remove(KEY_ACCESS_TOKEN).apply()
        return id
    }

    fun loadOrCreateKey(context: Context): ECPublicKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val publicKey = runCatching {
            keyStore.getCertificate(KEY_ALIAS)?.publicKey as? ECPublicKey
        }.getOrNull()
        if (publicKey != null) return publicKey

        runCatching { keyStore.deleteEntry(KEY_ALIAS) }
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .build()

        return KeyPairGenerator.getInstance("EC", "AndroidKeyStore").run {
            initialize(spec)
            generateKeyPair().public as ECPublicKey
        }
    }

    fun publicKeyPem(context: Context): String {
        val der = loadOrCreateKey(context).encoded
        val encoded = Base64.getEncoder().encodeToString(der).chunked(64).joinToString("\n")
        return "-----BEGIN PUBLIC KEY-----\n$encoded\n-----END PUBLIC KEY-----\n"
    }

    fun sign(context: Context, canonical: String): String {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: error("Ticket cihaz özel anahtarı bulunamadı")
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(canonical.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())
    }
}
