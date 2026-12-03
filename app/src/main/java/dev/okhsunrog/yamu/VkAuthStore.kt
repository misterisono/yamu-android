package dev.okhsunrog.yamu

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class VkSession(
    val cookieHeader: String,
    val accessToken: String,
    val expiresAtEpochSec: Long,
)

internal class VkAuthStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): VkSession? {
        val ciphertext = preferences.getString(CIPHERTEXT, null) ?: return null
        val iv = preferences.getString(IV, null) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            val plaintext = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP))
            val json = JSONObject(String(plaintext, StandardCharsets.UTF_8))
            val cookieHeader = json.optString("cookieHeader", "")
            val accessToken = json.optString("accessToken", "")
            val expiresAt = json.optLong("expiresAtEpochSec", 0L)
            if (cookieHeader.isBlank() || accessToken.isBlank()) {
                clear()
                null
            } else {
                VkSession(cookieHeader, accessToken, expiresAt)
            }
        } catch (_: Throwable) {
            clear()
            null
        }
    }

    fun save(session: VkSession) {
        val payload = JSONObject()
            .put("cookieHeader", session.cookieHeader)
            .put("accessToken", session.accessToken)
            .put("expiresAtEpochSec", session.expiresAtEpochSec)
            .toString()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
        preferences.edit()
            .putString(CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString(IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
            .apply()
    }

    fun clear() {
        preferences.edit().remove(CIPHERTEXT).remove(IV).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "vk-music-session"
        const val PREFS = "vk_credentials"
        const val CIPHERTEXT = "session_ciphertext"
        const val IV = "session_iv"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
