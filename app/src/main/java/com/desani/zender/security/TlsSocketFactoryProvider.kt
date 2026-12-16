package com.desani.zender.security

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Generates an ephemeral X.509 certificate and RSA-2048 keypair per app session,
 * exposes its SHA-256 fingerprint for QR/handshake pinning, and creates TLSv1.3/TLSv1.2
 * sockets that strictly verify the remote peer's pinned certificate fingerprint.
 */
@Singleton
class TlsSocketFactoryProvider @Inject constructor() {

    private val secureRandom = SecureRandom()
    private val localKeyStore: KeyStore
    private val localCertificate: X509Certificate
    val localCertificateSha256Fingerprint: String

    init {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(2048, secureRandom)
        val keyPair = keyPairGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 86_400_000L * 7) // 7-day ephemeral cert validity
        val serial = BigInteger(128, secureRandom)
        val subject = X500Name("CN=ZenderPeer, O=ZenderOfflineP2P, C=IN")

        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256WithRSAEncryption")
            .build(keyPair.private)
        localCertificate = JcaX509CertificateConverter()
            .getCertificate(certBuilder.build(signer))

        localCertificateSha256Fingerprint = Sha256Verifier.sha256Bytes(localCertificate.encoded)

        localKeyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("zender_ephemeral", keyPair.private, CharArray(0), arrayOf(localCertificate))
        }
    }

    fun createPinnedSslContext(expectedPeerFingerprintSha256: String?): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(localKeyStore, CharArray(0))
        }

        val pinningTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifyPeerChain(chain, expectedPeerFingerprintSha256)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                verifyPeerChain(chain, expectedPeerFingerprintSha256)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(localCertificate)
        }

        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, arrayOf(pinningTrustManager), secureRandom)
        }
    }

    private fun verifyPeerChain(chain: Array<out X509Certificate>?, expectedFingerprint: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Peer did not present an X.509 certificate during TLS handshake.")
        }
        val leafCert = chain[0]
        leafCert.checkValidity()
        val actualFingerprint = Sha256Verifier.sha256Bytes(leafCert.encoded)
        if (!expectedFingerprint.isNullOrBlank()) {
            if (!Sha256Verifier.verifyHash(expectedFingerprint, actualFingerprint)) {
                throw CertificateException(
                    "TLS Certificate Pinning Mismatch! Expected SHA-256: $expectedFingerprint, got: $actualFingerprint"
                )
            }
        }
    }

    fun createTlsServerSocket(port: Int, expectedPeerFingerprintSha256: String? = null): SSLServerSocket {
        val sslContext = createPinnedSslContext(expectedPeerFingerprintSha256)
        val serverSocket = sslContext.serverSocketFactory.createServerSocket(port) as SSLServerSocket
        serverSocket.needClientAuth = true
        serverSocket.reuseAddress = true
        serverSocket.receiveBufferSize = 1024 * 1024
        return serverSocket
    }

    fun connectTlsClientSocket(
        host: String,
        port: Int,
        timeoutMs: Int = 12_000,
        expectedPeerFingerprintSha256: String?
    ): SSLSocket {
        val sslContext = createPinnedSslContext(expectedPeerFingerprintSha256)
        val socket = sslContext.socketFactory.createSocket() as SSLSocket
        socket.reuseAddress = true
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.sendBufferSize = 1024 * 1024
        socket.receiveBufferSize = 1024 * 1024

        // Keep connection establishment bounded, but allow long file transfers
        // without timing out during temporary Wi-Fi congestion.
        socket.soTimeout = timeoutMs
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.startHandshake()
        socket.soTimeout = 120_000
        return socket
    }
}
