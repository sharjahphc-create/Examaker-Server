package com.exammaker.loadtest

import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.certification.NetworkTopology
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.certification.TestEnvironmentKind
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.RosterCsvImportResult
import com.exammaker.engine.teacher.TeacherSampleExamFactory
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.EngineSSLConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

class LoadTestRunnerTest {
  @Test
  fun pinnedHttpsTier10BurstVerifiesReceiptsSecurityProbesAndBlocksLoopbackCertification() = runBlocking {
    val store = InMemoryExamStore()
    val receiptKeys = InMemoryReceiptKeyProvider()
    val adminToken = TokenGenerator.generateRandomToken()
    val nowMs = System.currentTimeMillis()
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher-loadtest",
        expiresAtMs = nowMs + 3_600_000L,
      ),
    )
    val exam = TeacherSampleExamFactory.createTemplate(
      examId = "exam_s7_loadtest",
      title = "S7 Load Test Exam",
      joinCode = "S7CERT",
      sectionName = "CERT",
      isPracticeMode = true,
      durationMinutes = 60,
    )
    store.saveExamDefinition(exam)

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
      receiptKeyProvider = receiptKeys,
      config = EngineSecurityConfig(
        maxFailedLoginsPerClientPerMinute = 500,
      ),
    )

    val tlsMaterial = SelfSignedX509Generator.generateEcP256ServerCert(
      commonName = "ExamMaker S7 Test",
      sanIpAddresses = listOf("127.0.0.1"),
    )
    val keyPassword = "test-tls-password".toCharArray()
    val loadedKeyStore = tlsMaterial.buildPkcs12KeyStore(password = keyPassword)
    val freePort = ServerSocket(0).use { it.localPort }

    System.setProperty("io.netty.transport.noNative", "true")
    val server = embeddedServer(
      factory = Netty,
      configure = {
        enableHttp2 = false
        connectors.add(
          EngineSSLConnectorBuilder(
            keyStore = loadedKeyStore.keyStore,
            keyAlias = loadedKeyStore.keyAlias,
            keyStorePassword = { loadedKeyStore.keyPassword },
            privateKeyPassword = { loadedKeyStore.keyPassword },
          ).apply {
            host = "127.0.0.1"
            port = freePort
            enabledProtocols = listOf("TLSv1.2", "TLSv1.3")
          },
        )
      },
      module = {
        installLoadTestRoutes(engine)
      },
    )

    server.start(wait = false)
    try {
      val runner = ExamHostLoadRunner()
      val result = runner.run(
        LoadTestConfig(
          host = "127.0.0.1",
          port = freePort,
          joinCode = "S7CERT",
          expectedSpkiSha256Hex = tlsMaterial.spkiFingerprintHex,
          receiptPublicKeyBase64Url = receiptKeys.getOrCreateKeyPair().publicKeyBase64Url(),
          clientCount = 10,
          answersPerStudent = 3,
          maxConcurrency = 10,
          // Intentionally pass PHYSICAL_WIFI_FIELD_TEST to confirm loopback guard downgrades it!
          networkTopology = NetworkTopology.DEDICATED_WIFI_ROUTER,
          environmentKind = TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST,
          deviceIdentity = SerializableDeviceIdentity("TestVendor", "JvmHost", "JVM", 0),
          adminToken = adminToken,
        ),
      )

      // All 10 students completed login, 3 answers each, heartbeat, and verified Ed25519 receipt
      assertTrue(
        "Expected thresholds to pass: ${result.runRecord.verdict.failureReasons}",
        result.runRecord.verdict.passedThresholds,
      )
      assertEquals(0, result.runRecord.metrics.failedRequestCount)
      assertEquals(30, result.runRecord.metrics.answersAcknowledged)
      assertEquals(10, result.runRecord.metrics.submissionsVerified)
      assertTrue(result.runRecord.metrics.tlsHandshakeLatencyMs.sampleCount > 0)
      assertTrue(result.runRecord.metrics.requestLatencyMs.sampleCount >= 50)
      assertTrue(engine.verifyAuditChain(adminToken).valid)

      // Negative security probes verified
      assertTrue(result.wrongPinRefused)
      assertTrue(result.studentForbiddenOnTeacherRoute)
      assertTrue(result.answerKeysAbsentFromStudentExam)
      assertTrue(result.runRecord.metrics.secretLeakScanClean)

      // Section 7 guard: loopback MUST be downgraded and NEVER certify capacity
      assertEquals(TestEnvironmentKind.LOCALHOST_SELF_BENCHMARK, result.runRecord.metrics.environmentKind)
      assertEquals(NetworkTopology.LOOPBACK_NON_CERTIFYING, result.runRecord.metrics.networkTopology)
      assertFalse(result.runRecord.verdict.eligibleForCapacityRegister)
      assertTrue(result.markdownReport.contains("*(not certified)*"))
      assertFalse(result.markdownReport.contains(adminToken))
    } finally {
      server.stop(200, 1000)
    }
  }

  private fun Application.installLoadTestRoutes(engine: ExamEngine) {
    val wireJson = CanonicalJson.wireJson
    install(ContentNegotiation) { json(wireJson) }
    install(StatusPages) {
      exception<EngineException> { call, cause ->
        call.respond(HttpStatusCode.fromValue(cause.httpStatus), cause.error)
      }
    }

    fun bearerToken(header: String?): String =
      header?.removePrefix("Bearer ")?.trim().orEmpty()

    routing {
      get("/v1/hello") { call.respond(engine.hello()) }
      post("/v1/login") {
        val req = wireJson.decodeFromString(LoginRequest.serializer(), call.receiveText())
        call.respond(engine.login(req, "127.0.0.1"))
      }
      post("/v1/session/confirm") {
        call.respond(engine.confirmIdentity(bearerToken(call.request.headers[HttpHeaders.Authorization])))
      }
      get("/v1/exam") {
        call.respond(engine.getExam(bearerToken(call.request.headers[HttpHeaders.Authorization])))
      }
      post("/v1/answers") {
        val raw = call.receiveText()
        val req = wireJson.decodeFromString(AnswerBatchRequest.serializer(), raw)
        call.respond(
          engine.submitAnswers(
            bearerToken = bearerToken(call.request.headers[HttpHeaders.Authorization]),
            rawBodyBytes = raw.toByteArray(Charsets.UTF_8).size,
            request = req,
          ),
        )
      }
      post("/v1/heartbeat") {
        val req = wireJson.decodeFromString(HeartbeatRequest.serializer(), call.receiveText())
        call.respond(engine.heartbeat(bearerToken(call.request.headers[HttpHeaders.Authorization]), req))
      }
      post("/v1/submission") {
        val req = wireJson.decodeFromString(SubmissionRequest.serializer(), call.receiveText())
        call.respond(engine.submitExam(bearerToken(call.request.headers[HttpHeaders.Authorization]), req))
      }
      post("/v1/teacher/roster/import") {
        val req = wireJson.decodeFromString(RosterCsvImportRequest.serializer(), call.receiveText())
        val resp = engine.importRosterCsv(bearerToken(call.request.headers[HttpHeaders.Authorization]), req)
        call.respondText(
          wireJson.encodeToString(RosterCsvImportResult.serializer(), resp),
          ContentType.Application.Json,
        )
      }
      post("/v1/teacher/exam/start") {
        val state = engine.startExam(bearerToken(call.request.headers[HttpHeaders.Authorization]))
        call.respondText("""{"status":"${state.status.name}"}""", ContentType.Application.Json)
      }
      get("/v1/teacher/dashboard") {
        engine.getLiveDashboard(bearerToken(call.request.headers[HttpHeaders.Authorization]))
        call.respondText("""{"ok":true}""", ContentType.Application.Json)
      }
    }
  }
}
