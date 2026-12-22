package com.astrostacker.network

import android.content.Context
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

class TofuCertificateMismatchException(
    val hostKey: String,
    val expectedSha256: String,
    val actualSha256: String
) : IOException(
    "Certificado TLS alterado para $hostKey!\nEsperado: ${shortFingerprint(expectedSha256)}\nRecebido: ${shortFingerprint(actualSha256)}"
) {
    companion object {
        fun shortFingerprint(fp: String): String =
            if (fp.length > 23) fp.take(23) + "…" else fp
    }
}

class HttpConsentRequiredException(
    val hostKey: String,
    val httpUrl: String
) : IOException(
    "Conexão HTTPS falhou para $hostKey. Confirme explicitamente se deseja usar HTTP sem criptografia."
)

/**
 * Trust-On-First-Use (TOFU) TLS certificate pin store and per-host explicit HTTP consent store.
 */
class TofuTrustStore(context: Context) {
    private val prefs = context.getSharedPreferences("astro_tofu_tls", Context.MODE_PRIVATE)

    fun getPinnedFingerprint(hostKey: String): String? =
        prefs.getString("pin_$hostKey", null)?.takeIf { it.isNotBlank() }

    fun pinFingerprint(hostKey: String, sha256: String) {
        prefs.edit().putString("pin_$hostKey", sha256).apply()
    }

    fun clearPin(hostKey: String) {
        prefs.edit().remove("pin_$hostKey").apply()
    }

    fun isHttpAllowed(hostKey: String): Boolean =
        prefs.getBoolean("allow_http_$hostKey", false)

    fun setHttpAllowed(hostKey: String, allowed: Boolean) {
        prefs.edit().putBoolean("allow_http_$hostKey", allowed).apply()
    }

    fun createTrustManager(hostKey: String): X509TrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) {
                throw CertificateException("Certificado TLS ausente do servidor.")
            }
            val leaf = chain[0]
            val actualFp = sha256Fingerprint(leaf)
            val pinned = getPinnedFingerprint(hostKey)
            if (pinned == null) {
                // Trust-On-First-Use: pin the leaf certificate fingerprint on first connect
                pinFingerprint(hostKey, actualFp)
            } else if (!pinned.equals(actualFp, ignoreCase = true)) {
                throw CertificateException(
                    "TOFU fingerprint mismatch",
                    TofuCertificateMismatchException(hostKey, pinned, actualFp)
                )
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        fun sha256Fingerprint(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return digest.joinToString(":") { b -> "%02X".format(b.toInt() and 0xFF) }
        }

        fun findTofuMismatch(t: Throwable?): TofuCertificateMismatchException? {
            var cur = t
            val visited = HashSet<Throwable>()
            while (cur != null && visited.add(cur)) {
                if (cur is TofuCertificateMismatchException) return cur
                cur = cur.cause
            }
            return null
        }
    }
}
