package com.syncstream.signaling

import io.ktor.network.tls.certificates.KeyType
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.network.tls.extensions.HashAlgorithm
import io.ktor.network.tls.extensions.SignatureAlgorithm
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * The master's TLS identity for the signaling server: a self-signed certificate + private key
 * persisted in an app-private PKCS#12 keystore, created lazily on first hosting and reused for
 * every later session (guests can then keep trusting the same fingerprint across room restarts).
 */
data class HostTlsConfig(
    val keyStore: KeyStore,
    val alias: String,
    val password: String,
    /** Lowercase hex SHA-256 of the certificate's DER encoding (64 chars). */
    val fingerprintHex: String,
)

/**
 * Loads (or creates) the master's host certificate from [storeFile], a PKCS#12 keystore in the
 * app's private storage. [passwordFile] holds the randomly generated keystore password; both
 * files are app-private, so nothing here is secret to another app. If either file is missing or
 * unreadable, a fresh certificate is generated and both files are rewritten.
 */
object HostCertificates {
    const val ALIAS = "syncstream-host"
    private const val DAYS_VALID = 3650L

    fun getOrCreate(storeFile: File, passwordFile: File): HostTlsConfig {
        val password = runCatching { passwordFile.readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
        if (password != null) {
            runCatching { load(storeFile, password) }.getOrNull()?.let { return it }
        }
        val freshPassword = randomPassword()
        val created = generate(storeFile, freshPassword)
        runCatching { passwordFile.writeText(freshPassword) }
        return created
    }

    private fun load(storeFile: File, password: String): HostTlsConfig {
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(storeFile.inputStream(), password.toCharArray())
        val cert = keyStore.getCertificate(ALIAS) as? X509Certificate
            ?: error("no $ALIAS entry in host keystore")
        return HostTlsConfig(keyStore, ALIAS, password, fingerprintOf(cert))
    }

    private fun generate(storeFile: File, password: String): HostTlsConfig {
        val generated = buildKeyStore {
            certificate(ALIAS) {
                this.password = password
                hash = HashAlgorithm.SHA256
                sign = SignatureAlgorithm.RSA
                keySizeInBits = 2048
                daysValid = DAYS_VALID
                keyType = KeyType.Server
                domains = listOf("syncstream")
                ipAddresses = emptyList()
            }
        }
        // The builder's keystore uses the JVM default type (BKS on Android), which Android
        // cannot reliably persist; copy the entry into a PKCS#12 store, which it can.
        val key = generated.getKey(ALIAS, password.toCharArray()) as PrivateKey
        val chain = generated.getCertificateChain(ALIAS)
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(ALIAS, key, password.toCharArray(), chain)
        storeFile.parentFile?.mkdirs()
        keyStore.store(storeFile.outputStream(), password.toCharArray())
        val cert = keyStore.getCertificate(ALIAS) as X509Certificate
        return HostTlsConfig(keyStore, ALIAS, password, fingerprintOf(cert))
    }

    /**
     * Lowercase hex SHA-256 of the certificate's DER encoding — the value published in the join
     * QR (`fp=`), the NSD `fp` TXT record, and verified byte-for-byte by guests.
     */
    fun fingerprintOf(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256")
            .digest(certificate.encoded)
            .joinToString("") { "%02x".format(it) }

    private fun randomPassword(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Trust manager pinning the master's certificate by its SHA-256 fingerprint. When
 * [expectedFingerprint] is known (join QR / NSD), any other certificate is rejected. When it is
 * null (manual `host:port:pin` join), the first certificate the host presents is accepted for the
 * lifetime of the client process — trust on first use, documented in the privacy policy as
 * protecting against passive sniffing but not an active man-in-the-middle.
 */
class PinnedTrustManager(private val expectedFingerprint: String?) : X509TrustManager {

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val expected = expectedFingerprint ?: return
        val presented = runCatching { HostCertificates.fingerprintOf(chain.first()) }.getOrNull()
            ?: throw CertificateException("no certificate presented")
        if (!presented.equals(expected, ignoreCase = true)) {
            throw CertificateException("certificate fingerprint mismatch")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
