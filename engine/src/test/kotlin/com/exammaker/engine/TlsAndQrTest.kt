package com.exammaker.engine

import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.InMemoryTlsCertificateProvider
import com.exammaker.engine.crypto.JoinQrPayload
import com.exammaker.engine.crypto.JoinQrUri
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.crypto.TlsServerMaterial
import com.exammaker.engine.crypto.VerificationCode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.interfaces.ECPublicKey

class TlsAndQrTest {

  @Test
  fun `self-signed X509 generator produces valid EC P-256 server cert with SPKI fingerprint and SANs`() {
    val nowMs = 1_765_526_000_000L
    val material = SelfSignedX509Generator.generateEcP256ServerCert(
      commonName = "ExamMaker Host",
      sanIpAddresses = listOf("127.0.0.1", "192.168.1.20"),
      validityDays = 30,
      nowMs = nowMs,
    )

    val cert = material.certificate
    assertEquals(3, cert.version)
    assertEquals("SHA256withECDSA", cert.sigAlgName)
    assertTrue(cert.publicKey is ECPublicKey)
    cert.verify(cert.publicKey)

    // BasicConstraints: CA=false -> getBasicConstraints returns -1
    assertEquals(-1, cert.basicConstraints)
    // KeyUsage: digitalSignature bit (index 0) is true, keyCertSign (index 5) is false
    assertNotNull(cert.keyUsage)
    assertTrue(cert.keyUsage[0])
    assertFalse(cert.keyUsage[5])
    // ExtendedKeyUsage contains id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
    assertTrue(cert.extendedKeyUsage.contains("1.3.6.1.5.5.7.3.1"))
    // SAN includes DNS localhost and both IPv4 SANs
    val sans = cert.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }
    assertTrue(sans.contains(2 to "localhost"))
    assertTrue(sans.contains(7 to "127.0.0.1"))
    assertTrue(sans.contains(7 to "192.168.1.20"))

    // SPKI SHA-256 fingerprint is 64 lowercase hex chars
    assertEquals(64, material.spkiFingerprintHex.length)
    assertTrue(material.spkiFingerprintHex.all { it in '0'..'9' || it in 'a'..'f' })
    assertEquals(material.spkiFingerprintHex, TlsServerMaterial.computeSpkiFingerprintHex(cert))

    // Round-trip via PKCS#8 + X.509 DER & PKCS12 KeyStore
    val reloaded = TlsServerMaterial.fromEncoded(material.privateKeyPkcs8, material.certificateDer)
    assertEquals(material.spkiFingerprintHex, reloaded.spkiFingerprintHex)
    assertArrayEquals(material.certificateDer, reloaded.certificateDer)

    val ks = reloaded.buildPkcs12KeyStore(password = "secret".toCharArray())
    assertEquals(TlsServerMaterial.DEFAULT_KEY_ALIAS, ks.keyAlias)
    assertNotNull(ks.keyStore.getKey(ks.keyAlias, "secret".toCharArray()))
    assertEquals(cert, ks.keyStore.getCertificate(ks.keyAlias))
  }

  @Test
  fun `InMemoryTlsCertificateProvider fails closed when allowCreate is false and missing`() {
    val provider = InMemoryTlsCertificateProvider()
    try {
      provider.loadOrCreateKeyStore(allowCreate = false)
      fail("Expected TlsException when missing and allowCreate=false")
    } catch (_: TlsException) {
      // expected
    }
    val created = provider.loadOrCreateKeyStore(allowCreate = true)
    assertEquals(provider.spkiFingerprintHex(), created.spkiFingerprintHex)
  }

  @Test
  fun `canonical join QR URI builds and parses fp pk host port code and checks version`() {
    val fp = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    val pk = Ed25519KeyPair.fromSeed(ByteArray(32) { it.toByte() }).publicKeyBase64Url()
    val uri = JoinQrUri.build(
      host = "192.168.1.20",
      port = 8443,
      code = "K7M2QX",
      fingerprintHex = fp,
      receiptPublicKey = pk,
    )

    assertTrue(uri.startsWith("exammaker://join?v=1&host=192.168.1.20&port=8443&code=K7M2QX&fp=$fp&pk="))

    val parsed = JoinQrUri.parse(uri)
    assertEquals(
      JoinQrPayload(
        version = 1,
        host = "192.168.1.20",
        port = 8443,
        code = "K7M2QX",
        fingerprintHex = fp,
        receiptPublicKey = pk,
      ),
      parsed,
    )

    // Verification code from x-test-vectors still matches
    assertEquals("CZPR-PZS3", VerificationCode.compute(parsed.code, parsed.fingerprintHex))

    // Receipt signing key and TLS SPKI fingerprint come from separate keys
    val tlsMat = SelfSignedX509Generator.generateEcP256ServerCert()
    assertTrue(tlsMat.spkiFingerprintHex != pk)

    // Unknown QR version prompts update
    try {
      JoinQrUri.parse(uri.replace("v=1", "v=2"))
      fail("Expected unsupported version failure")
    } catch (e: IllegalArgumentException) {
      assertEquals("Please update ExamMaker before joining.", e.message)
    }

    // Invalid fp fails
    try {
      JoinQrUri.parse(uri.replace(fp, "deadbeef"))
      fail("Expected invalid fp rejection")
    } catch (_: IllegalArgumentException) {
      // expected
    }
  }
}
