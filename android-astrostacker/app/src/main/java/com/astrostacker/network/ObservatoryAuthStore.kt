package com.astrostacker.network

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AdminAuthRequiredException(
    val hostKey: String,
    val detail: String = "Autenticação de administrador necessária."
) : IOException(detail)

data class ServerAuthStatus(
    val setupRequired: Boolean = false,
    val isAdmin: Boolean = false,
    val setupTokenRequired: Boolean = false
)

/**
 * Per-host encrypted credential & session-cookie store backed by Android Keystore (AES-256-GCM).
 * Persists `astro_admin_session` cookies and optionally the admin password per `host:port` so
 * foreground uploads, status polling, and WorkManager background retries stay authenticated.
 */
class ObservatoryAuthStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "astro_observatory_auth"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "astrostacker_obs_auth_aes_key"
        private const val SESSION_COOKIE_NAME = "astro_admin_session"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
    }

    private fun getOrCreateSecretKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            gen.generateKey()
        }
    }.getOrNull()

    private fun encrypt(plain: String): String {
        val key = getOrCreateSecretKey() ?: return "raw:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ct, 0, combined, iv.size, ct.size)
            "gcm:" + Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrElse {
            "raw:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    private fun decrypt(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return runCatching {
            when {
                encoded.startsWith("gcm:") -> {
                    val key = getOrCreateSecretKey() ?: return null
                    val combined = Base64.decode(encoded.substring(4), Base64.NO_WRAP)
                    if (combined.size <= GCM_IV_LEN) return null
                    val iv = combined.copyOfRange(0, GCM_IV_LEN)
                    val ct = combined.copyOfRange(GCM_IV_LEN, combined.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                }
                encoded.startsWith("raw:") -> {
                    String(Base64.decode(encoded.substring(4), Base64.NO_WRAP), Charsets.UTF_8)
                }
                else -> encoded
            }
        }.getOrNull()
    }

    fun getSessionCookie(hostKey: String): String? =
        decrypt(prefs.getString("cookie_$hostKey", null))?.takeIf { it.isNotBlank() }

    fun saveSessionCookie(hostKey: String, cookieValue: String) {
        if (cookieValue.isBlank()) {
            clearSessionCookie(hostKey)
            return
        }
        prefs.edit().putString("cookie_$hostKey", encrypt(cookieValue)).apply()
    }

    fun clearSessionCookie(hostKey: String) {
        prefs.edit().remove("cookie_$hostKey").apply()
    }

    fun getSavedPassword(hostKey: String): String? =
        decrypt(prefs.getString("pwd_$hostKey", null))?.takeIf { it.isNotEmpty() }

    fun savePassword(hostKey: String, password: String) {
        if (password.isEmpty()) {
            clearSavedPassword(hostKey)
            return
        }
        prefs.edit().putString("pwd_$hostKey", encrypt(password)).apply()
    }

    fun clearSavedPassword(hostKey: String) {
        prefs.edit().remove("pwd_$hostKey").apply()
    }

    fun clearAllForHost(hostKey: String) {
        prefs.edit()
            .remove("cookie_$hostKey")
            .remove("pwd_$hostKey")
            .apply()
    }

    fun hasSession(hostKey: String): Boolean = getSessionCookie(hostKey) != null

    fun hasSavedPassword(hostKey: String): Boolean = getSavedPassword(hostKey) != null

    /**
     * OkHttp CookieJar bound to a specific server hostKey so `astro_admin_session` is
     * automatically saved from `/api/auth/login` and attached to every subsequent request.
     */
    fun createCookieJar(hostKey: String): CookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) {
                if (c.name.equals(SESSION_COOKIE_NAME, ignoreCase = true)) {
                    if (c.value.isBlank() || c.expiresAt <= System.currentTimeMillis()) {
                        clearSessionCookie(hostKey)
                    } else {
                        saveSessionCookie(hostKey, c.value)
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val token = getSessionCookie(hostKey) ?: return emptyList()
            val cookie = Cookie.Builder()
                .name(SESSION_COOKIE_NAME)
                .value(token)
                .domain(url.host)
                .path("/")
                .httpOnly()
                .build()
            return listOf(cookie)
        }
    }
}
