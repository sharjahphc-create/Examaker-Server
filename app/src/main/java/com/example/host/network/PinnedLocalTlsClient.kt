package com.example.host.network

import com.exammaker.engine.crypto.Sha256
import com.exammaker.engine.crypto.TlsServerMaterial
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Hardened local HTTPS probe client used by the host self-test (`SEC-P2.3-02`).
 *
 * Security properties:
 * - Rejects client-certificate trust checks (`UnsupportedOperationException`) instead of using an empty no-op.
 * - Enforces certificate validity window (`checkValidity`) and constant-time SHA-256 SPKI pin verification.
 * - Restricts TLS client socket protocols strictly to TLSv1.2 and TLSv1.3 (never SSLv3/TLS 1.0/1.1).
 * - Verifies both target hostname equality and certificate Subject Alternative Name (IP or DNS SAN).
 */
object PinnedLocalTlsClient {
  val ALLOWED_TLS_PROTOCOLS: Set<String> = setOf("TLSv1.2", "TLSv1.3")

  fun createPinnedTrustManager(
    expectedSpkiHex: String,
    nowMsProvider: () -> Long = { System.currentTimeMillis() },
  ): X509TrustManager {
    val expectedNormalized = expectedSpkiHex.trim().lowercase(Locale.US)
    require(expectedNormalized.length == 64 && expectedNormalized.all { it in '0'..'9' || it in 'a'..'f' }) {
      "Expected SPKI fingerprint must be a 64-character hex SHA-256 string."
    }
    val expectedBytes = expectedNormalized.toByteArray(Charsets.US_ASCII)
    return object : X509TrustManager {
      override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
        throw UnsupportedOperationException("Client certificates are not supported by local TLS probe.")
      }

      override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
          throw CertificateException("Empty server certificate chain")
        }
        val leaf = chain[0]
        leaf.checkValidity(Date(nowMsProvider()))
        val actualBytes = Sha256.hashHex(leaf.publicKey.encoded)
          .lowercase(Locale.US)
          .toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(actualBytes, expectedBytes)) {
          throw CertificateException("SPKI pin mismatch")
        }
      }

      override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
  }

  fun createPinnedHostnameVerifier(targetHost: String): HostnameVerifier {
    val normalizedTarget = targetHost.trim()
    return HostnameVerifier { hostname, session ->
      if (!hostname.equals(normalizedTarget, ignoreCase = true)) {
        return@HostnameVerifier false
      }
      val leaf = runCatching {
        session.peerCertificates.firstOrNull() as? X509Certificate
      }.getOrNull() ?: return@HostnameVerifier false

      val sanIps = TlsServerMaterial.extractSanIpAddresses(leaf)
      if (sanIps.any { it.equals(normalizedTarget, ignoreCase = true) }) {
        return@HostnameVerifier true
      }
      val sanDns = TlsServerMaterial.extractSanDnsNames(leaf)
      sanDns.any { it.equals(normalizedTarget, ignoreCase = true) }
    }
  }

  class Tls12PlusSocketFactory(
    private val delegate: SSLSocketFactory,
  ) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
      enforceProtocols(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
      enforceProtocols(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
      enforceProtocols(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
      enforceProtocols(delegate.createSocket(host, port))

    override fun createSocket(
      address: InetAddress,
      port: Int,
      localAddress: InetAddress,
      localPort: Int,
    ): Socket = enforceProtocols(delegate.createSocket(address, port, localAddress, localPort))

    override fun createSocket(): Socket = enforceProtocols(delegate.createSocket())

    internal fun filterSupportedProtocols(supported: Array<String>): Array<String> {
      val allowed = supported.filter { it in ALLOWED_TLS_PROTOCOLS }.toTypedArray()
      if (allowed.isEmpty()) {
        throw IllegalStateException("No TLSv1.2 or TLSv1.3 protocol is supported by this SSLSocket.")
      }
      return allowed
    }

    private fun enforceProtocols(socket: Socket): Socket {
      if (socket is SSLSocket) {
        socket.enabledProtocols = filterSupportedProtocols(socket.supportedProtocols)
      }
      return socket
    }
  }

  fun probeHello(
    targetHost: String,
    port: Int,
    expectedSpkiHex: String,
    connectTimeoutMs: Int = 2_000,
    readTimeoutMs: Int = 2_000,
  ): String {
    val trustManager = createPinnedTrustManager(expectedSpkiHex)
    val sslContext = SSLContext.getInstance("TLS").apply {
      init(null, arrayOf(trustManager), SecureRandom())
    }
    val url = URL("https://$targetHost:$port/v1/hello")
    val conn = (url.openConnection() as HttpsURLConnection).apply {
      sslSocketFactory = Tls12PlusSocketFactory(sslContext.socketFactory)
      hostnameVerifier = createPinnedHostnameVerifier(targetHost)
      requestMethod = "GET"
      instanceFollowRedirects = false
      connectTimeout = connectTimeoutMs
      readTimeout = readTimeoutMs
    }
    return try {
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
      "HTTPS $code ($targetHost, SPKI pinned): $body"
    } finally {
      conn.disconnect()
    }
  }
}
