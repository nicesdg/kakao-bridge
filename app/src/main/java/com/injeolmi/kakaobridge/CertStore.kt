package com.injeolmi.kakaobridge
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLServerSocketFactory

/**
 * TLS certificate (PKCS#12) storage for the HTTPS listener.
 *
 * Why import instead of auto-provisioning: the Tailscale Android app cannot
 * issue certificates (the cert endpoint is disabled on Android), and the
 * ts.net zone is not user-controlled, so this app cannot obtain a publicly
 * trusted certificate for its MagicDNS name by itself. The supported path
 * is a certificate for a domain the user controls (e.g. Let's Encrypt via
 * DNS-01), imported here as PKCS#12. The bundle and its password are stored
 * encrypted with Android Keystore AES-GCM, same as the Bearer token.
 */
object CertStore {
    private const val ALIAS = "kakao_bridge_cert_key"
    private const val PREF = "secure_cert"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): Pair<String, String> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain)
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) to Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun decrypt(ivB64: String, ctB64: String): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
        cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
    } catch (e: Exception) { null }

    /** Validates the PKCS#12 bundle, then stores it encrypted. Returns cert summary or throws. */
    fun save(ctx: Context, p12: ByteArray, password: String): String {
        val summary = summarize(loadKeyStore(p12, password))
        val (iv1, ct1) = encrypt(p12)
        val (iv2, ct2) = encrypt(password.toByteArray(Charsets.UTF_8))
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("p12_iv", iv1).putString("p12_ct", ct1)
            .putString("pw_iv", iv2).putString("pw_ct", ct2).apply()
        return summary
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun hasCert(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).contains("p12_ct")

    /** Human-readable subject/expiry of the stored cert, or null if none/invalid. */
    fun summary(ctx: Context): String? = try {
        val ks = loadStored(ctx) ?: return null
        summarize(ks)
    } catch (e: Exception) { null }

    /** SSLServerSocketFactory for NanoHTTPD.makeSecure, or null if no valid cert stored. */
    fun sslServerSocketFactory(ctx: Context): SSLServerSocketFactory? = try {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val pw = decrypt(p.getString("pw_iv", null) ?: return null, p.getString("pw_ct", null) ?: return null)
            ?.let { String(it, Charsets.UTF_8) } ?: return null
        val ks = loadStored(ctx) ?: return null
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pw.toCharArray())
        fi.iki.elonen.NanoHTTPD.makeSSLSocketFactory(ks, kmf)
    } catch (e: Exception) { null }

    private fun loadStored(ctx: Context): KeyStore? {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val p12 = decrypt(p.getString("p12_iv", null) ?: return null, p.getString("p12_ct", null) ?: return null) ?: return null
        val pw = decrypt(p.getString("pw_iv", null) ?: return null, p.getString("pw_ct", null) ?: return null)
            ?.let { String(it, Charsets.UTF_8) } ?: return null
        return loadKeyStore(p12, pw)
    }

    private fun loadKeyStore(p12: ByteArray, password: String): KeyStore {
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(ByteArrayInputStream(p12), password.toCharArray())
        return ks
    }

    private fun summarize(ks: KeyStore): String {
        val aliases = ks.aliases().toList()
        val cert = aliases.firstNotNullOfOrNull { ks.getCertificate(it) as? X509Certificate }
            ?: throw IllegalArgumentException("인증서가 없습니다")
        val sans = cert.subjectAlternativeNames?.mapNotNull { it.getOrNull(1)?.toString() }?.joinToString(", ") ?: ""
        return "주체: ${cert.subjectX500Principal.name}\nSAN: $sans\n만료: ${cert.notAfter}"
    }
}
