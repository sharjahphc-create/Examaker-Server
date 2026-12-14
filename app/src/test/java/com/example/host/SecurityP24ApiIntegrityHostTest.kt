package com.example.host

import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostController
import com.example.host.service.ServerStatusSnapshot
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.persistence.InMemoryExamStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 Workstream P2.4 (`SEC-P2.4-01` .. `SEC-P2.4-03`) Ktor HTTP & host regression tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP24ApiIntegrityHostTest {

  private fun setupEngineWithAssets(): Triple<ExamEngine, String, Pair<String, String>> {
    val store = InMemoryExamStore()
    val hasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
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
      pinHasher = hasher,
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
    )
    engine.setupAdminPassword("TeacherSec!2026")
    val adminToken = engine.loginAdmin("TeacherSec!2026", "127.0.0.1").adminToken

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam-http-p24",
        title = "HTTP Asset & Validation Exam",
        joinCode = "HTP424",
        defaultDurationMs = 30 * 60_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Check image",
            assetIds = listOf("valid.png"),
            options = listOf(ServerOption("a", "A"), ServerOption("b", "B")),
            answerKey = AnswerKey.SingleChoice("a"),
          ),
        ),
        assets = mapOf(
          "valid.png" to ExamAsset("valid.png", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)),
          "xss.html" to ExamAsset("xss.html", "text/html", "<html><script>alert(1)</script></html>".toByteArray()),
          "vector.svg" to ExamAsset("vector.svg", "image/svg+xml", "<svg/>".toByteArray()),
          "broken.mime" to ExamAsset("broken.mime", "invalid///mime", byteArrayOf(1)),
        ),
      ),
    )
    store.saveRuntimeState(ExamRuntimeState(status = ExamStatus.NOT_STARTED))

    val salt = hasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S200",
        displayName = "Bilal",
        pinHashHex = hasher.hashPin("654321", salt),
        pinSaltHex = salt,
      ),
    )
    val login = engine.login(
      LoginRequest(studentId = "S200", pin = "654321", joinCode = "HTP424", clientApiVersion = 1),
      clientKey = "192.168.1.51",
    )
    engine.confirmIdentity("Bearer ${login.sessionToken}")
    return Triple(engine, adminToken, login.sessionToken to login.sessionId)
  }

  @Test
  fun `SEC-P2_4-01 and SEC-P2_4-03 HTTP GET assets enforces ACTIVE state, MIME allowlist, and nosniff header`() = testApplication {
    val (engine, adminToken, studentAuth) = setupEngineWithAssets()
    val (studentToken, _) = studentAuth

    application {
      configureExamMakerRoutes(engine = engine)
    }

    // 1. NOT_STARTED -> 409 EXAM_NOT_STARTED
    val preStart = client.get("/v1/assets/valid.png") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
    }
    assertEquals(HttpStatusCode.Conflict, preStart.status)
    assertTrue(preStart.bodyAsText().contains("EXAM_NOT_STARTED"))

    // 2. ACTIVE -> valid PNG succeeds with 200 + image/png + nosniff
    engine.startExam(adminToken)
    val okAsset = client.get("/v1/assets/valid.png") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
    }
    assertEquals(HttpStatusCode.OK, okAsset.status)
    assertEquals("image/png", okAsset.headers[HttpHeaders.ContentType])
    assertEquals("nosniff", okAsset.headers["X-Content-Type-Options"])

    // 3. Disallowed or malformed MIME types fail closed with 422 VALIDATION_FAILED (never 500 or raw HTML/SVG)
    listOf("xss.html", "vector.svg", "broken.mime").forEach { badAsset ->
      val resp = client.get("/v1/assets/$badAsset") {
        header(HttpHeaders.Authorization, "Bearer $studentToken")
      }
      assertEquals("Asset '$badAsset' must return 422", HttpStatusCode.UnprocessableEntity, resp.status)
      assertTrue(resp.bodyAsText().contains("VALIDATION_FAILED"))
    }

    // 4. PAUSED -> 409 EXAM_PAUSED
    engine.pauseExam(adminToken)
    val paused = client.get("/v1/assets/valid.png") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
    }
    assertEquals(HttpStatusCode.Conflict, paused.status)
    assertTrue(paused.bodyAsText().contains("EXAM_PAUSED"))

    // 5. ENDED -> 409 EXAM_ENDED
    engine.endExam(adminToken)
    val ended = client.get("/v1/assets/valid.png") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
    }
    assertEquals(HttpStatusCode.Conflict, ended.status)
    assertTrue(ended.bodyAsText().contains("EXAM_ENDED"))
  }

  @Test
  fun `SEC-P2_4-02 HostController default pairing join codes are randomized and never static EXM843`() {
    val codes = (1..20).map { ServerStatusSnapshot().pairingJoinCode }.toSet()
    assertTrue("Expected distinct random default pairing codes", codes.size >= 15)
    codes.forEach { code ->
      assertEquals(6, code.length)
      assertNotEquals("EXM843", code)
      assertNotEquals("EXAM2026", code)
    }
    val direct = HostController.generateDefaultPairingJoinCode()
    assertEquals(6, direct.length)
    assertNotEquals("EXM843", direct)
  }

  @Test
  fun `SEC-P2_4-03 HTTP student mutation routes reject oversized and newline-containing identifiers with 422`() = testApplication {
    val (engine, adminToken, studentAuth) = setupEngineWithAssets()
    val (studentToken, sessionId) = studentAuth
    engine.startExam(adminToken)

    application {
      configureExamMakerRoutes(engine = engine)
    }

    val oversized = "a".repeat(130)

    // Oversized eventId on POST /v1/answers -> 422
    val badAnswerResp = client.post("/v1/answers") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
      contentType(ContentType.Application.Json)
      setBody(
        """{"events":[{"eventId":"$oversized","examId":"exam-http-p24","sessionId":"$sessionId","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1760000000000,"schemaVersion":1,"payload":{"type":"SINGLE_CHOICE","selected":"a"}}]}""",
      )
    }
    assertEquals(HttpStatusCode.UnprocessableEntity, badAnswerResp.status)
    assertTrue(badAnswerResp.bodyAsText().contains("VALIDATION_FAILED"))

    // Newline-injected idempotencyKey on POST /v1/submission -> 422
    val badSubResp = client.post("/v1/submission") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
      contentType(ContentType.Application.Json)
      setBody("""{"sessionId":"$sessionId","idempotencyKey":"idem\ninjected"}""")
    }
    assertEquals(HttpStatusCode.UnprocessableEntity, badSubResp.status)
    assertTrue(badSubResp.bodyAsText().contains("VALIDATION_FAILED"))

    // Newline-injected eventId on POST /v1/lifecycle-events -> 422
    val badLifecycleResp = client.post("/v1/lifecycle-events") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
      contentType(ContentType.Application.Json)
      setBody("""{"events":[{"eventId":"lc\ninjected","type":"APP_BACKGROUNDED","clientTimestampMs":1760000000000}]}""")
    }
    assertEquals(HttpStatusCode.UnprocessableEntity, badLifecycleResp.status)
    assertTrue(badLifecycleResp.bodyAsText().contains("VALIDATION_FAILED"))

    // Newline-injected requestId on POST /v1/help-request -> 422
    val badHelpResp = client.post("/v1/help-request") {
      header(HttpHeaders.Authorization, "Bearer $studentToken")
      contentType(ContentType.Application.Json)
      setBody("""{"requestId":"help\ninjected","kind":"NEED_HELP"}""")
    }
    assertEquals(HttpStatusCode.UnprocessableEntity, badHelpResp.status)
    assertTrue(badHelpResp.bodyAsText().contains("VALIDATION_FAILED"))
  }
}
