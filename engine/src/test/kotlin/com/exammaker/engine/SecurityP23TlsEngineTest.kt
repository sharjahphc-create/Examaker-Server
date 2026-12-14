package com.exammaker.engine

import com.exammaker.engine.crypto.InMemoryTlsCertificateProvider
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.crypto.TlsServerMaterial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 Workstream P2.3 (`SEC-P2.3-01`, `SEC-P2.3-03`) pure-JVM engine regression tests.
 */
class SecurityP23TlsEngineTest {

  private val baseNowMs = 1_760_000_000_000L
  private val dayMs = 86_400_000L

  @Test
  fun `SEC-P2_3-01 inspects valid, near-expiry, expired, and not-yet-valid TLS certificates`() {
    val material = SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = listOf("127.0.0.1", "192.168.43.1"),
      validityDays = 90,
      nowMs = baseNowMs,
    )

    // Healthy right after issuance
    val healthy = material.inspectHealth(nowMs = baseNowMs + 10 * dayMs, bindIp = "192.168.43.1")
    assertFalse(healthy.isExpired)
    assertFalse(healthy.isNotYetValid)
    assertFalse(healthy.isExpiringSoon)
    assertTrue(healthy.daysRemaining in 79L..80L)
    assertTrue(healthy.matchesBindIp)
    material.requireValidAt(baseNowMs + 10 * dayMs)

    // Near expiry (10 days remaining <= 14-day window)
    val expiringSoon = material.inspectHealth(nowMs = baseNowMs + 80 * dayMs, bindIp = "192.168.43.1")
    assertFalse(expiringSoon.isExpired)
    assertTrue(expiringSoon.isExpiringSoon)
    assertTrue(expiringSoon.daysRemaining in 9L..10L)

    // Expired (91 days after issuance)
    val expired = material.inspectHealth(nowMs = baseNowMs + 91 * dayMs, bindIp = "192.168.43.1")
    assertTrue(expired.isExpired)
    assertFalse(expired.isExpiringSoon)
    assertEquals(0L, expired.daysRemaining)
    assertThrows(TlsException::class.java) {
      material.requireValidAt(baseNowMs + 91 * dayMs)
    }

    // Not yet valid (1 hour before notBefore, which has a 5-min clock skew margin)
    val tooEarly = material.inspectHealth(nowMs = baseNowMs - 60 * 60_000L, bindIp = "192.168.43.1")
    assertTrue(tooEarly.isNotYetValid)
    assertThrows(TlsException::class.java) {
      material.requireValidAt(baseNowMs - 60 * 60_000L)
    }
  }

  @Test
  fun `SEC-P2_3-01 InMemoryTlsCertificateProvider fails closed on expired cert and rotates cleanly`() {
    var clockMs = baseNowMs
    val provider = InMemoryTlsCertificateProvider(
      sanIpProvider = { listOf("127.0.0.1", "10.0.0.5") },
      clockMsProvider = { clockMs },
    )

    val initial = provider.loadOrCreateKeyStore(allowCreate = true)
    assertEquals(64, initial.spkiFingerprintHex.length)

    // Advance past 30-day default validity
    clockMs = baseNowMs + 31 * dayMs
    val expiredHealth = provider.inspectCertificateHealth(bindIp = "10.0.0.5")
    assertNotNull(expiredHealth)
    assertTrue(expiredHealth!!.isExpired)
    assertThrows(TlsException::class.java) {
      provider.loadOrCreateKeyStore(allowCreate = false)
    }

    // Rotate produces a brand-new valid certificate and SPKI fingerprint
    val rotated = provider.rotateCertificate()
    assertNotEquals(initial.spkiFingerprintHex, rotated.spkiFingerprintHex)
    val freshHealth = provider.inspectCertificateHealth(bindIp = "10.0.0.5")
    assertNotNull(freshHealth)
    assertFalse(freshHealth!!.isExpired)
    assertTrue(freshHealth.matchesBindIp)
    assertEquals(rotated.spkiFingerprintHex, provider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex)
  }

  @Test
  fun `SEC-P2_3-03 detects SAN IP match and mismatch when active LAN IP changes`() {
    val material = SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = listOf("127.0.0.1", "192.168.1.50"),
      validityDays = 90,
      nowMs = baseNowMs,
    )

    val sanIps = TlsServerMaterial.extractSanIpAddresses(material.certificate)
    val sanDns = TlsServerMaterial.extractSanDnsNames(material.certificate)
    assertTrue(sanIps.contains("127.0.0.1"))
    assertTrue(sanIps.contains("192.168.1.50"))
    assertTrue(sanDns.contains("localhost"))

    assertTrue(material.inspectHealth(nowMs = baseNowMs, bindIp = "192.168.1.50").matchesBindIp)
    assertTrue(material.inspectHealth(nowMs = baseNowMs, bindIp = "127.0.0.1").matchesBindIp)
    assertFalse(material.inspectHealth(nowMs = baseNowMs, bindIp = "192.168.2.99").matchesBindIp)
  }
}
