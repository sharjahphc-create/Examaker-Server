package com.exammaker.engine.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class TlsException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class LoadedTlsKeyStore(
  val keyStore: KeyStore,
  val keyAlias: String,
  val keyPassword: CharArray,
  val spkiFingerprintHex: String,
  val certificate: X509Certificate,
)

data class TlsCertificateHealth(
  val notBeforeMs: Long,
  val notAfterMs: Long,
  val isNotYetValid: Boolean,
  val isExpired: Boolean,
  val isExpiringSoon: Boolean,
  val daysRemaining: Long,
  val sanIpAddresses: List<String>,
  val matchesBindIp: Boolean,
)

class TlsServerMaterial(
  val privateKeyPkcs8: ByteArray,
  val certificateDer: ByteArray,
  val certificate: X509Certificate,
  val spkiFingerprintHex: String,
) {
  fun inspectHealth(
    nowMs: Long = System.currentTimeMillis(),
    bindIp: String? = null,
    warningWindowDays: Int = DEFAULT_EXPIRY_WARNING_DAYS,
  ): TlsCertificateHealth = inspectCertificateHealth(
    certificate = certificate,
    nowMs = nowMs,
    bindIp = bindIp,
    warningWindowDays = warningWindowDays,
  )

  fun requireValidAt(nowMs: Long = System.currentTimeMillis()) {
    try {
      certificate.checkValidity(Date(nowMs))
    } catch (e: Exception) {
      throw TlsException(
        "TLS certificate is not valid at timestamp $nowMs (valid ${certificate.notBefore}..${certificate.notAfter}).",
        e,
      )
    }
  }

  fun buildPkcs12KeyStore(alias: String = DEFAULT_KEY_ALIAS, password: CharArray): LoadedTlsKeyStore {
    val privateKey = try {
      KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKeyPkcs8))
    } catch (e: Exception) {
      throw TlsException("Failed to decode TLS EC private key.", e)
    }
    val keyStore = KeyStore.getInstance("PKCS12").apply {
      load(null, null)
      setKeyEntry(alias, privateKey, password, arrayOf(certificate))
    }
    return LoadedTlsKeyStore(
      keyStore = keyStore,
      keyAlias = alias,
      keyPassword = password,
      spkiFingerprintHex = spkiFingerprintHex,
      certificate = certificate,
    )
  }

  companion object {
    const val DEFAULT_KEY_ALIAS = "exammaker_tls_server_v1"
    const val DEFAULT_EXPIRY_WARNING_DAYS = 14
    private const val SAN_TYPE_DNS = 2
    private const val SAN_TYPE_IP = 7
    private const val MILLIS_PER_DAY = 86_400_000L

    fun fromEncoded(privateKeyPkcs8: ByteArray, certificateDer: ByteArray): TlsServerMaterial {
      val cert = try {
        CertificateFactory.getInstance("X.509")
          .generateCertificate(ByteArrayInputStream(certificateDer)) as X509Certificate
      } catch (e: Exception) {
        throw TlsException("Failed to parse persisted X.509 certificate.", e)
      }
      val spkiHex = computeSpkiFingerprintHex(cert)
      // Verify private key parses cleanly before accepting stored identity.
      try {
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKeyPkcs8))
      } catch (e: Exception) {
        throw TlsException("Failed to decode persisted EC private key.", e)
      }
      return TlsServerMaterial(
        privateKeyPkcs8 = privateKeyPkcs8.copyOf(),
        certificateDer = certificateDer.copyOf(),
        certificate = cert,
        spkiFingerprintHex = spkiHex,
      )
    }

    fun computeSpkiFingerprintHex(certificate: X509Certificate): String =
      Sha256.hashHex(certificate.publicKey.encoded)

    fun extractSanIpAddresses(certificate: X509Certificate): List<String> {
      val sans = runCatching { certificate.subjectAlternativeNames }.getOrNull() ?: return emptyList()
      return sans.mapNotNull { entry ->
        if (entry.size >= 2 && (entry[0] as? Int) == SAN_TYPE_IP) {
          (entry[1] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
          null
        }
      }.distinct()
    }

    fun extractSanDnsNames(certificate: X509Certificate): List<String> {
      val sans = runCatching { certificate.subjectAlternativeNames }.getOrNull() ?: return emptyList()
      return sans.mapNotNull { entry ->
        if (entry.size >= 2 && (entry[0] as? Int) == SAN_TYPE_DNS) {
          (entry[1] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
          null
        }
      }.distinct()
    }

    fun inspectCertificateHealth(
      certificate: X509Certificate,
      nowMs: Long = System.currentTimeMillis(),
      bindIp: String? = null,
      warningWindowDays: Int = DEFAULT_EXPIRY_WARNING_DAYS,
    ): TlsCertificateHealth {
      val notBeforeMs = certificate.notBefore.time
      val notAfterMs = certificate.notAfter.time
      val isNotYetValid = nowMs < notBeforeMs
      val isExpired = nowMs > notAfterMs
      val remainingMs = notAfterMs - nowMs
      val daysRemaining = if (remainingMs <= 0L) 0L else remainingMs / MILLIS_PER_DAY
      val warningThresholdMs = warningWindowDays.coerceAtLeast(1) * MILLIS_PER_DAY
      val isExpiringSoon = !isExpired && !isNotYetValid && remainingMs <= warningThresholdMs
      val sanIps = extractSanIpAddresses(certificate)
      val normalizedBind = bindIp?.trim()?.takeIf { it.isNotEmpty() }
      val matchesBindIp = normalizedBind == null || sanIps.contains(normalizedBind)
      return TlsCertificateHealth(
        notBeforeMs = notBeforeMs,
        notAfterMs = notAfterMs,
        isNotYetValid = isNotYetValid,
        isExpired = isExpired,
        isExpiringSoon = isExpiringSoon,
        daysRemaining = daysRemaining,
        sanIpAddresses = sanIps,
        matchesBindIp = matchesBindIp,
      )
    }
  }
}

/**
 * Pure-JVM X.509 v3 self-signed EC P-256 certificate generator (SHA256withECDSA).
 * Zero Android imports and zero third-party certificate-builder dependencies; works identically
 * on JVM 11+ and Android API 24+.
 */
object SelfSignedX509Generator {
  fun generateEcP256ServerCert(
    commonName: String = "ExamMaker Host",
    sanIpAddresses: List<String> = listOf("127.0.0.1"),
    validityDays: Int = 30,
    nowMs: Long = System.currentTimeMillis(),
    secureRandom: SecureRandom = SecureRandom(),
  ): TlsServerMaterial {
    require(validityDays in 1..3650) { "Validity days must be between 1 and 3650" }

    val keyPairGen = KeyPairGenerator.getInstance("EC")
    keyPairGen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
    val keyPair = keyPairGen.generateKeyPair()

    val serialBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
    serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
    if (serialBytes[0].toInt() == 0) serialBytes[0] = 0x01
    val serial = BigInteger(1, serialBytes)

    val notBefore = Date(nowMs - 5 * 60_000L)
    val notAfter = Date(nowMs + validityDays * 86_400_000L)

    val algId = derSequence(derOid(intArrayOf(1, 2, 840, 10045, 4, 3, 2))) // ecdsa-with-SHA256
    val subjectName = buildX500Name(commonName = commonName, organization = "ExamMaker")

    val extensions = buildExtensions(sanIpAddresses)
    val tbsCertificate = derSequence(
      derExplicit(0, derInteger(BigInteger.valueOf(2))), // version v3 = 2
      derInteger(serial),
      algId,
      subjectName, // issuer
      derSequence(derUtcTime(notBefore), derUtcTime(notAfter)),
      subjectName, // subject
      keyPair.public.encoded, // SubjectPublicKeyInfo DER
      derExplicit(3, extensions),
    )

    val signer = Signature.getInstance("SHA256withECDSA")
    signer.initSign(keyPair.private, secureRandom)
    signer.update(tbsCertificate)
    val signatureDer = signer.sign()

    val certDer = derSequence(
      tbsCertificate,
      algId,
      derBitString(signatureDer),
    )

    val parsed = CertificateFactory.getInstance("X.509")
      .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    parsed.verify(keyPair.public)
    parsed.checkValidity(Date(nowMs))

    val pkcs8 = keyPair.private.encoded
    return try {
      TlsServerMaterial.fromEncoded(pkcs8, certDer)
    } finally {
      pkcs8.fill(0)
    }
  }

  private fun buildX500Name(commonName: String, organization: String): ByteArray {
    val cnRdn = derSet(derSequence(derOid(intArrayOf(2, 5, 4, 3)), derUtf8String(commonName)))
    val orgRdn = derSet(derSequence(derOid(intArrayOf(2, 5, 4, 10)), derUtf8String(organization)))
    return derSequence(cnRdn, orgRdn)
  }

  private fun buildExtensions(sanIpAddresses: List<String>): ByteArray {
    // BasicConstraints (2.5.29.19, critical = true, cA = false)
    val basicConstraints = derSequence(
      derOid(intArrayOf(2, 5, 29, 19)),
      derBoolean(true),
      derOctetString(derSequence()),
    )

    // KeyUsage (2.5.29.15, critical = true, digitalSignature bit 0 = 0x80)
    val keyUsage = derSequence(
      derOid(intArrayOf(2, 5, 29, 15)),
      derBoolean(true),
      derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7)),
    )

    // ExtendedKeyUsage (2.5.29.37, id-kp-serverAuth = 1.3.6.1.5.5.7.3.1)
    val eku = derSequence(
      derOid(intArrayOf(2, 5, 29, 37)),
      derOctetString(derSequence(derOid(intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)))),
    )

    // SubjectAlternativeName (2.5.29.17: DNS localhost + IPv4 SANs)
    val generalNames = mutableListOf<ByteArray>()
    generalNames += derContextPrimitive(2, "localhost".toByteArray(Charsets.US_ASCII))
    sanIpAddresses
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .forEach { ip ->
        val addrBytes = InetAddress.getByName(ip).address
        generalNames += derContextPrimitive(7, addrBytes)
      }
    val san = derSequence(
      derOid(intArrayOf(2, 5, 29, 17)),
      derOctetString(derSequence(*generalNames.toTypedArray())),
    )

    return derSequence(basicConstraints, keyUsage, eku, san)
  }

  private fun derTag(tag: Int, content: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(2 + content.size)
    out.write(tag)
    writeLength(out, content.size)
    out.write(content)
    return out.toByteArray()
  }

  private fun writeLength(out: ByteArrayOutputStream, len: Int) {
    if (len < 128) {
      out.write(len)
    } else {
      val lenBytes = mutableListOf<Int>()
      var v = len
      while (v > 0) {
        lenBytes.add(v and 0xFF)
        v = v ushr 8
      }
      out.write(0x80 or lenBytes.size)
      for (i in lenBytes.indices.reversed()) {
        out.write(lenBytes[i])
      }
    }
  }

  private fun derSequence(vararg elements: ByteArray): ByteArray {
    val body = ByteArrayOutputStream()
    elements.forEach { body.write(it) }
    return derTag(0x30, body.toByteArray())
  }

  private fun derSet(vararg elements: ByteArray): ByteArray {
    val body = ByteArrayOutputStream()
    elements.forEach { body.write(it) }
    return derTag(0x31, body.toByteArray())
  }

  private fun derExplicit(tagNum: Int, inner: ByteArray): ByteArray =
    derTag(0xA0 or tagNum, inner)

  private fun derContextPrimitive(tagNum: Int, bytes: ByteArray): ByteArray =
    derTag(0x80 or tagNum, bytes)

  private fun derInteger(value: BigInteger): ByteArray =
    derTag(0x02, value.toByteArray())

  private fun derBoolean(value: Boolean): ByteArray =
    derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

  private fun derOctetString(bytes: ByteArray): ByteArray =
    derTag(0x04, bytes)

  private fun derUtf8String(text: String): ByteArray =
    derTag(0x0C, text.toByteArray(Charsets.UTF_8))

  private fun derBitString(bytes: ByteArray, unusedBits: Int = 0): ByteArray {
    val content = ByteArray(1 + bytes.size)
    content[0] = unusedBits.toByte()
    System.arraycopy(bytes, 0, content, 1, bytes.size)
    return derTag(0x03, content)
  }

  private fun derUtcTime(date: Date): ByteArray {
    val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }
    return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
  }

  private fun derOid(arcs: IntArray): ByteArray {
    require(arcs.size >= 2)
    val out = ByteArrayOutputStream()
    out.write(arcs[0] * 40 + arcs[1])
    for (i in 2 until arcs.size) {
      encodeBase128(out, arcs[i])
    }
    return derTag(0x06, out.toByteArray())
  }

  private fun encodeBase128(out: ByteArrayOutputStream, value: Int) {
    if (value < 128) {
      out.write(value)
      return
    }
    val chunks = mutableListOf<Int>()
    var v = value
    while (v > 0) {
      chunks.add(v and 0x7F)
      v = v ushr 7
    }
    for (i in chunks.indices.reversed()) {
      val b = chunks[i] or (if (i > 0) 0x80 else 0)
      out.write(b)
    }
  }
}

class InMemoryTlsCertificateProvider(
  private var material: TlsServerMaterial? = null,
  private val sanIpProvider: () -> List<String> = { listOf("127.0.0.1") },
  private val clockMsProvider: () -> Long = { System.currentTimeMillis() },
) : com.exammaker.engine.policy.TlsCertificateProvider {
  @Synchronized
  override fun spkiFingerprintHex(): String =
    (material ?: loadOrCreateMaterial(allowCreate = true)).spkiFingerprintHex

  @Synchronized
  override fun inspectCertificateHealth(
    bindIp: String?,
    warningWindowDays: Int,
  ): TlsCertificateHealth? = material?.inspectHealth(
    nowMs = clockMsProvider(),
    bindIp = bindIp,
    warningWindowDays = warningWindowDays,
  )

  @Synchronized
  override fun loadOrCreateKeyStore(allowCreate: Boolean): LoadedTlsKeyStore {
    val mat = loadOrCreateMaterial(allowCreate)
    mat.requireValidAt(clockMsProvider())
    return mat.buildPkcs12KeyStore(
      alias = TlsServerMaterial.DEFAULT_KEY_ALIAS,
      password = charArrayOf(),
    )
  }

  @Synchronized
  override fun rotateCertificate(): LoadedTlsKeyStore {
    val fresh = SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = sanIpProvider(),
      nowMs = clockMsProvider(),
    )
    material = fresh
    return fresh.buildPkcs12KeyStore(
      alias = TlsServerMaterial.DEFAULT_KEY_ALIAS,
      password = charArrayOf(),
    )
  }

  private fun loadOrCreateMaterial(allowCreate: Boolean): TlsServerMaterial {
    material?.let { return it }
    if (!allowCreate) {
      throw TlsException("TLS certificate material is missing and creation is disabled.")
    }
    return SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = sanIpProvider(),
      nowMs = clockMsProvider(),
    ).also { material = it }
  }
}
