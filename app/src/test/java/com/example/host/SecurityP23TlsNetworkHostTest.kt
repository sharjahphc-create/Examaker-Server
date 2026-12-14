package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.crypto.AndroidKeystoreTlsCertificateProvider
import com.example.host.network.PinnedLocalTlsClient
import com.example.host.server.ExamHttpServer
import com.example.host.server.TransportMode
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.InMemoryTlsCertificateProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.teacher.ConfigureExamRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.lang.reflect.Proxy
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 Workstream P2.3 (`SEC-P2.3-01` .. `SEC-P2.3-05`) host & network security regression tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP23TlsNetworkHostTest {

  private lateinit var context: Context
  private val dayMs = 86_400_000L

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    HostController.resetForTesting()
    cleanupHostFiles()
  }

  @After
  fun tearDown() {
    HostController.resetForTesting()
    cleanupHostFiles()
  }

  private fun cleanupHostFiles() {
    File(context.filesDir, "exammaker").deleteRecursively()
    context.deleteDatabase("exammaker_host.db")
  }

  private fun randomAes256Key(): SecretKey {
    val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return SecretKeySpec(bytes, "AES")
  }

  private fun fakeSslSession(peerCert: X509Certificate?): SSLSession {
    return Proxy.newProxyInstance(
      SSLSession::class.java.classLoader,
      arrayOf(SSLSession::class.java),
    ) { _, method, _ ->
      when (method.name) {
        "getPeerCertificates" -> if (peerCert != null) arrayOf(peerCert) else emptyArray()
        else -> null
      }
    } as SSLSession
  }

  @Test
  fun `SEC-P2_3-01 and SEC-P2_3-03 AndroidKeystoreTlsCertificateProvider detects expiry, SAN mismatch, and rotates atomically`() {
    val wrappingKey = randomAes256Key()
    val storageFile = File(context.filesDir, "exammaker/p23_tls_lifecycle.enc")
    var clockMs = 1_760_000_000_000L
    var currentIp = "192.168.10.20"

    val provider = AndroidKeystoreTlsCertificateProvider(
      context = context,
      keyAlias = "test_tls_p23_alias",
      storageFile = storageFile,
      sanIpProvider = { listOf("127.0.0.1", currentIp) },
      existingKeyLookup = { wrappingKey },
      createKeyLookup = { wrappingKey },
      clockMsProvider = { clockMs },
    )

    val initial = provider.loadOrCreateKeyStore(allowCreate = true)
    val initialHealth = provider.inspectCertificateHealth(bindIp = "192.168.10.20")
    assertNotNull(initialHealth)
    assertFalse(initialHealth!!.isExpired)
    assertFalse(initialHealth.isExpiringSoon)
    assertTrue(initialHealth.matchesBindIp)

    // Network IP changes -> SAN mismatch detected
    val mismatchHealth = provider.inspectCertificateHealth(bindIp = "10.1.2.3")
    assertNotNull(mismatchHealth)
    assertFalse(mismatchHealth!!.matchesBindIp)

    // Advance into near-expiry warning window (80 days elapsed of 90-day cert)
    clockMs += 80 * dayMs
    val nearExpiry = provider.inspectCertificateHealth(bindIp = "192.168.10.20")
    assertNotNull(nearExpiry)
    assertFalse(nearExpiry!!.isExpired)
    assertTrue(nearExpiry.isExpiringSoon)

    // Advance past 90-day expiry -> loadOrCreateKeyStore fails closed
    clockMs += 15 * dayMs
    val expiredHealth = provider.inspectCertificateHealth(bindIp = "192.168.10.20")
    assertNotNull(expiredHealth)
    assertTrue(expiredHealth!!.isExpired)
    assertThrows(TlsException::class.java) {
      provider.loadOrCreateKeyStore(allowCreate = false)
    }

    // Rotate with new IP -> generates fresh valid cert with new SPKI fingerprint and updated SAN IP
    currentIp = "10.1.2.3"
    val rotated = provider.rotateCertificate()
    assertNotEquals(initial.spkiFingerprintHex, rotated.spkiFingerprintHex)
    val afterRotation = provider.inspectCertificateHealth(bindIp = "10.1.2.3")
    assertNotNull(afterRotation)
    assertFalse(afterRotation!!.isExpired)
    assertFalse(afterRotation.isExpiringSoon)
    assertTrue(afterRotation.matchesBindIp)
    assertEquals(rotated.spkiFingerprintHex, provider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex)
  }

  @Test
  fun `SEC-P2_3-01 and SEC-P2_3-03 HostController auto-rotates expired cert before exam, blocks rotation while ACTIVE, and surfaces SAN mismatch`() = runBlocking(Dispatchers.IO) {
    val wrappingKey = randomAes256Key()
    val tlsFile = File(context.filesDir, "exammaker/p23_host_tls.enc")
    var clockMs = 1_760_000_000_000L
    var activeIp = "192.168.50.10"

    val tlsProvider = AndroidKeystoreTlsCertificateProvider(
      context = context,
      keyAlias = "test_host_tls_p23",
      storageFile = tlsFile,
      sanIpProvider = { listOf("127.0.0.1", activeIp) },
      existingKeyLookup = { wrappingKey },
      createKeyLookup = { wrappingKey },
      clockMsProvider = { clockMs },
    )

    // Persist an initial TLS certificate, then advance clock past 90 days so it is expired at startup
    val expiredFp = tlsProvider.loadOrCreateKeyStore(allowCreate = true).spkiFingerprintHex
    clockMs += 95 * dayMs

    HostController.setReceiptKeyProviderForTesting(
      InMemoryReceiptKeyProvider().apply { getOrCreateKeyPair(allowCreate = true) },
    )
    HostController.setTlsCertificateProviderForTesting(tlsProvider)
    HostController.setLanIpProviderForTesting { activeIp }
    HostController.initialize(context)

    // Auto-rotated cleanly because examStatus == NOT_STARTED and server is STOPPED
    val statusAfterInit = HostController.status.value
    assertNotEquals(HostRuntimeState.ERROR, statusAfterInit.state)
    assertNotNull(statusAfterInit.tlsFingerprintHex)
    assertNotEquals(expiredFp, statusAfterInit.tlsFingerprintHex)
    assertFalse(statusAfterInit.tlsCertExpired)
    assertTrue(HostController.engine.let { eng ->
      HostController.setupAdminPassword(context, "TeacherPass!2026")
      HostController.status.value.isTeacherUnlocked
    })

    // Network IP changes outside cert SANs -> tlsSanMismatch warning surfaced
    activeIp = "172.16.99.5"
    HostController.onNetworkLanAddressChanged(activeIp)
    assertTrue(HostController.status.value.tlsSanMismatch)
    assertTrue(HostController.status.value.tlsWarningMessage?.contains("SAN") == true)

    // Manual teacher rotation while locked must be refused
    HostController.lockTeacher()
    assertFalse(HostController.rotateTlsCertificate(context))
    assertTrue(HostController.status.value.adminAuthError?.contains("Unlock") == true)

    // Unlock and rotate cleanly while NOT_STARTED -> updates SPKI fingerprint, clears SAN mismatch for new IP, appends audit
    assertTrue(HostController.unlockTeacher(context, "TeacherPass!2026"))
    val fpBeforeManualRotate = HostController.status.value.tlsFingerprintHex
    assertTrue(HostController.rotateTlsCertificate(context))
    val afterManual = HostController.status.value
    assertNotEquals(fpBeforeManualRotate, afterManual.tlsFingerprintHex)
    assertFalse(afterManual.tlsSanMismatch)
    assertTrue(afterManual.teacherActionMessage?.contains("rotated") == true)

    // Configure + start exam -> rotation MUST be refused while examStatus == ACTIVE
    assertTrue(
      HostController.configureExam(
        context,
        ConfigureExamRequest(
          title = "Security Rotation Gate Exam",
          joinCode = "ROT843",
          durationMinutes = 30,
        ),
      ),
    )
    assertTrue(HostController.startExam(context))
    assertEquals(ExamStatus.ACTIVE, HostController.status.value.examStatus)
    val fpDuringActive = HostController.status.value.tlsFingerprintHex
    assertFalse(HostController.rotateTlsCertificate(context))
    assertEquals(fpDuringActive, HostController.status.value.tlsFingerprintHex)
    assertTrue(HostController.status.value.teacherErrorMessage?.contains("active") == true)

    // Expire cert while ACTIVE and re-initialize -> MUST fail closed (ERROR), never silently rotate mid-exam
    clockMs += 95 * dayMs
    HostController.initialize(context)
    assertEquals(HostRuntimeState.ERROR, HostController.status.value.state)
    assertTrue(HostController.status.value.errorMessage?.contains("expired") == true)
  }

  @Test
  fun `SEC-P2_3-02 PinnedLocalTlsClient enforces trust manager, TLS 1_2+, SAN verification, and live loopback probe`() {
    val nowMs = System.currentTimeMillis()
    val validMat = SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = listOf("127.0.0.1"),
      validityDays = 30,
      nowMs = nowMs,
    )
    val otherMat = SelfSignedX509Generator.generateEcP256ServerCert(
      sanIpAddresses = listOf("127.0.0.1"),
      validityDays = 30,
      nowMs = nowMs,
    )

    val trustManager = PinnedLocalTlsClient.createPinnedTrustManager(
      expectedSpkiHex = validMat.spkiFingerprintHex,
      nowMsProvider = { nowMs },
    )

    // 1. checkClientTrusted fails closed with UnsupportedOperationException (never silent no-op)
    assertThrows(UnsupportedOperationException::class.java) {
      trustManager.checkClientTrusted(arrayOf(validMat.certificate), "ECDHE_ECDSA")
    }

    // 2. Empty chain rejected
    assertThrows(CertificateException::class.java) {
      trustManager.checkServerTrusted(emptyArray(), "ECDHE_ECDSA")
    }

    // 3. Wrong SPKI pin rejected
    assertThrows(CertificateException::class.java) {
      trustManager.checkServerTrusted(arrayOf(otherMat.certificate), "ECDHE_ECDSA")
    }

    // 4. Expired certificate rejected even when SPKI pin matches
    val expiredTrustManager = PinnedLocalTlsClient.createPinnedTrustManager(
      expectedSpkiHex = validMat.spkiFingerprintHex,
      nowMsProvider = { nowMs + 31 * dayMs },
    )
    assertThrows(CertificateException::class.java) {
      expiredTrustManager.checkServerTrusted(arrayOf(validMat.certificate), "ECDHE_ECDSA")
    }

    // 5. Valid cert + matching SPKI pin accepted
    trustManager.checkServerTrusted(arrayOf(validMat.certificate), "ECDHE_ECDSA")

    // 6. Tls12PlusSocketFactory restricts enabled protocols strictly to TLSv1.2 / TLSv1.3
    val factory = PinnedLocalTlsClient.Tls12PlusSocketFactory(SSLContext.getDefault().socketFactory)
    val filtered = factory.filterSupportedProtocols(arrayOf("SSLv3", "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"))
    assertEquals(listOf("TLSv1.2", "TLSv1.3"), filtered.toList())
    assertThrows(IllegalStateException::class.java) {
      factory.filterSupportedProtocols(arrayOf("SSLv3", "TLSv1", "TLSv1.1"))
    }

    // 7. HostnameVerifier checks BOTH hostname equality AND certificate SAN IP/DNS
    val ipVerifier = PinnedLocalTlsClient.createPinnedHostnameVerifier("127.0.0.1")
    assertTrue(ipVerifier.verify("127.0.0.1", fakeSslSession(validMat.certificate)))
    assertFalse(ipVerifier.verify("192.168.1.99", fakeSslSession(validMat.certificate)))
    val missingSanVerifier = PinnedLocalTlsClient.createPinnedHostnameVerifier("192.168.1.99")
    assertFalse(missingSanVerifier.verify("192.168.1.99", fakeSslSession(validMat.certificate)))
    val dnsVerifier = PinnedLocalTlsClient.createPinnedHostnameVerifier("localhost")
    assertTrue(dnsVerifier.verify("localhost", fakeSslSession(validMat.certificate)))

    // 8. End-to-end live loopback HTTPS probe with ExamHttpServer
    val store = InMemoryExamStore()
    val engine = ExamEngine(
      txRunner = store,
      examRepository = store,
      rosterRepository = store,
      sessionRepository = store,
      answerRepository = store,
      submissionRepository = store,
      auditRepository = store,
      teacherAlertRepository = store,
      lifecycleEventRepository = store,
      adminCredentialRepository = store,
      pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000),
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
    )
    val tlsProvider = InMemoryTlsCertificateProvider(validMat)
    val server = ExamHttpServer(
      examEngine = engine,
      isDebugBuild = true,
      tlsCertificateProvider = tlsProvider,
      logger = {},
    )
    server.start(host = "127.0.0.1", port = 0, mode = TransportMode.HTTPS_TLS)
    try {
      val okResponse = PinnedLocalTlsClient.probeHello(
        targetHost = "127.0.0.1",
        port = server.boundPort,
        expectedSpkiHex = validMat.spkiFingerprintHex,
      )
      assertTrue(okResponse.startsWith("HTTPS 200 (127.0.0.1, SPKI pinned):"))

      // Wrong pin must fail handshake
      assertThrows(Exception::class.java) {
        PinnedLocalTlsClient.probeHello(
          targetHost = "127.0.0.1",
          port = server.boundPort,
          expectedSpkiHex = otherMat.spkiFingerprintHex,
        )
      }
    } finally {
      server.stopGracefully()
    }
  }

  @Test
  fun `SEC-P2_3-04 ExamHttpServer validateBindAddress blocks wildcards, multicast, and public IPs in release`() {
    // Release mode rejects IPv4/IPv6 wildcards, multicast, and public/routable IPs
    val forbiddenInRelease = listOf(
      "0.0.0.0",
      "::",
      "0:0:0:0:0:0:0:0",
      "::0",
      "224.0.0.1",
      "ff02::1",
      "8.8.8.8",
      "1.1.1.1",
      "2001:4860:4860::8888",
    )
    for (host in forbiddenInRelease) {
      assertThrows("Release mode must reject bind host '$host'", IllegalStateException::class.java) {
        ExamHttpServer.validateBindAddress(host = host, isDebugBuild = false)
      }
    }
    assertThrows(IllegalArgumentException::class.java) {
      ExamHttpServer.validateBindAddress(host = "   ", isDebugBuild = false)
    }

    // Release mode permits private LAN, hotspot, link-local, and local-only loopback addresses
    val allowedInRelease = listOf(
      "192.168.1.25",
      "10.0.0.42",
      "172.16.4.10",
      "169.254.10.20",
      "127.0.0.1",
      "::1",
      "fd12:3456:789a::1",
      "fe80::1",
    )
    for (host in allowedInRelease) {
      ExamHttpServer.validateBindAddress(host = host, isDebugBuild = false)
    }

    // Debug mode permits wildcard for local testing, but still rejects multicast
    ExamHttpServer.validateBindAddress(host = "0.0.0.0", isDebugBuild = true)
    assertThrows(IllegalStateException::class.java) {
      ExamHttpServer.validateBindAddress(host = "224.0.0.1", isDebugBuild = true)
    }
  }

  @Test
  fun `SEC-P2_3-05 HTTP responses include anti-cache and anti-sniffing security headers and Netty hardening bounds`() = testApplication {
    val store = InMemoryExamStore()
    val engine = ExamEngine(
      txRunner = store,
      examRepository = store,
      rosterRepository = store,
      sessionRepository = store,
      answerRepository = store,
      submissionRepository = store,
      auditRepository = store,
      teacherAlertRepository = store,
      lifecycleEventRepository = store,
      adminCredentialRepository = store,
      pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000),
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
    )
    engine.setupAdminPassword("TeacherSec!2026")
    val adminToken = engine.loginAdmin("TeacherSec!2026", "127.0.0.1").adminToken

    application {
      configureExamMakerRoutes(engine = engine)
    }

    // Verify hardened Netty constants & TLS 1.2/1.3 allowlist
    assertEquals(listOf("TLSv1.2", "TLSv1.3"), ExamHttpServer.ALLOWED_TLS_PROTOCOLS)
    assertTrue(ExamHttpServer.REQUEST_READ_TIMEOUT_SECONDS in 5..30)
    assertTrue(ExamHttpServer.RESPONSE_WRITE_TIMEOUT_SECONDS in 10..60)
    assertTrue(ExamHttpServer.MAX_HEADER_SIZE <= 16_384)

    fun assertSecurityHeaders(headers: io.ktor.http.Headers, label: String) {
      assertEquals("$label Cache-Control", "no-store", headers[HttpHeaders.CacheControl])
      assertEquals("$label Pragma", "no-cache", headers[HttpHeaders.Pragma])
      assertEquals("$label X-Content-Type-Options", "nosniff", headers["X-Content-Type-Options"])
      assertEquals("$label X-Frame-Options", "DENY", headers["X-Frame-Options"])
      assertEquals("$label Referrer-Policy", "no-referrer", headers["Referrer-Policy"])
    }

    // Public student route: /v1/hello
    val helloResp = client.get("/v1/hello")
    assertEquals(HttpStatusCode.OK, helloResp.status)
    assertSecurityHeaders(helloResp.headers, "/v1/hello")

    // Unauthenticated error route: 401 still carries security headers
    val unauthResp = client.get("/v1/exam")
    assertEquals(HttpStatusCode.Unauthorized, unauthResp.status)
    assertSecurityHeaders(unauthResp.headers, "401 /v1/exam")

    // Authenticated teacher routes: /v1/teacher/dashboard & /v1/teacher/results
    val dashboardResp = client.get("/v1/teacher/dashboard") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, dashboardResp.status)
    assertSecurityHeaders(dashboardResp.headers, "/v1/teacher/dashboard")

    val resultsResp = client.get("/v1/teacher/results") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, resultsResp.status)
    assertSecurityHeaders(resultsResp.headers, "/v1/teacher/results")
  }
}
