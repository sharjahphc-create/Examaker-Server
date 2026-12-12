package com.example.host

import com.example.host.server.ExamHttpServer
import com.example.host.server.configureExamMakerRoutes
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchResponse
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamPayload
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HeartbeatResponse
import com.exammaker.engine.model.HelloResponse
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionState
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.SubmissionState
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExamMakerKtorRoutesTest {

  private fun setupEngine(logs: MutableList<String>): Pair<ExamEngine, String> {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyPair = Ed25519KeyPair.fromSeed(ByteArray(32) { it.toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_math_q1",
        title = "Algebra Quiz",
        joinCode = "K7M2QX",
        defaultDurationMs = 3_600_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "2 + 2 = ?",
            assetIds = listOf("img1"),
            options = listOf(ServerOption("a", "3"), ServerOption("b", "4")),
            answerKey = AnswerKey.SingleChoice("b"),
          ),
        ),
        assets = mapOf(
          "img1" to ExamAsset("img1", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)),
        ),
      ),
    )

    val salt = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1001",
        displayName = "Sara Ahmed",
        pinSaltHex = salt,
        pinHashHex = pinHasher.hashPin("482915", salt),
      ),
    )
    val salt2 = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1002",
        displayName = "Omar Hassan",
        pinSaltHex = salt2,
        pinHashHex = pinHasher.hashPin("193847", salt2),
      ),
    )

    val adminToken = "admin_tok_123"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )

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
      pinHasher = pinHasher,
      receiptKeyPair = keyPair,
      clock = clock,
    )
    engine.startExam(adminToken)
    return engine to adminToken
  }

  @Test(expected = IllegalStateException::class)
  fun `release mode refuses to start plain HTTP server`() {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    ExamHttpServer(examEngine = engine, isDebugBuild = false).start(port = 0)
  }

  @Test
  fun `debug ExamHttpServer starts over CIO, serves hello and login, and stops gracefully`() {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    val port = java.net.ServerSocket(0).use { it.localPort }
    val server = ExamHttpServer(
      examEngine = engine,
      isDebugBuild = true,
      logger = { logs.add(it) },
    )
    try {
      server.start(host = "127.0.0.1", port = port)
      val conn = (java.net.URL("http://127.0.0.1:$port/v1/hello").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 3000
        readTimeout = 3000
      }
      assertEquals(200, conn.responseCode)
      val body = conn.inputStream.bufferedReader().use { it.readText() }
      conn.disconnect()
      assertTrue(body.contains("\"apiVersion\":1"))

      val loginConn = (java.net.URL("http://127.0.0.1:$port/v1/login").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        connectTimeout = 3000
        readTimeout = 3000
        outputStream.use {
          it.write("""{"joinCode":"K7M2QX","studentId":"S1001","pin":"482915","clientApiVersion":1}""".toByteArray())
        }
      }
      assertEquals(200, loginConn.responseCode)
      val loginBody = loginConn.inputStream.bufferedReader().use { it.readText() }
      loginConn.disconnect()
      assertTrue(loginBody.contains("\"sessionToken\""))
    } finally {
      server.stopGracefully()
    }
  }

  @Test
  fun `full student HTTP lifecycle matches openapi contract and logs no secrets`() = testApplication {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    application {
      configureExamMakerRoutes(engine) { logs.add(it) }
    }

    // 1. GET /v1/hello
    val helloResp = client.get("/v1/hello")
    assertEquals(HttpStatusCode.OK, helloResp.status)
    val hello = CanonicalJson.wireJson.decodeFromString(HelloResponse.serializer(), helloResp.bodyAsText())
    assertEquals(1, hello.apiVersion)
    assertEquals(1, hello.minClientApiVersion)

    // 2. POST /v1/login
    val loginResp = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody("""{"joinCode":"K7M2QX","studentId":"S1001","pin":"482915","clientApiVersion":1}""")
    }
    assertEquals(HttpStatusCode.OK, loginResp.status)
    val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
    assertFalse(login.identityConfirmed)

    val bearer = "Bearer ${login.sessionToken}"

    // 3. POST /v1/session/confirm
    val confirmResp = client.post("/v1/session/confirm") {
      header(HttpHeaders.Authorization, bearer)
    }
    assertEquals(HttpStatusCode.OK, confirmResp.status)
    val confirmedState = CanonicalJson.wireJson.decodeFromString(SessionState.serializer(), confirmResp.bodyAsText())
    assertTrue(confirmedState.identityConfirmed)

    // 4. GET /v1/exam & GET /v1/assets/{assetId}
    val examResp = client.get("/v1/exam") {
      header(HttpHeaders.Authorization, bearer)
    }
    assertEquals(HttpStatusCode.OK, examResp.status)
    val examText = examResp.bodyAsText()
    assertFalse(examText.contains("answerKey"))
    val examPayload = CanonicalJson.wireJson.decodeFromString(ExamPayload.serializer(), examText)
    assertEquals("exam_math_q1", examPayload.examId)

    val assetResp = client.get("/v1/assets/img1") {
      header(HttpHeaders.Authorization, bearer)
    }
    assertEquals(HttpStatusCode.OK, assetResp.status)
    assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), assetResp.bodyAsBytes())

    // 5. POST /v1/answers (oversized > 8 KB returns 413 PAYLOAD_TOO_LARGE)
    val hugePayload = """{"events":[{"eventId":"e1","examId":"exam_math_q1","sessionId":"${login.sessionId}","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1,"schemaVersion":1,"payload":{"type":"SHORT_ANSWER","text":"${"x".repeat(9000)}"}}]}"""
    val largeResp = client.post("/v1/answers") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody(hugePayload)
    }
    assertEquals(HttpStatusCode.PayloadTooLarge, largeResp.status)
    val largeErr = CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), largeResp.bodyAsText())
    assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, largeErr.code)

    // 6. POST /v1/answers (valid)
    val ansResp = client.post("/v1/answers") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody("""{"events":[{"eventId":"0b9f6a52-3a4c-4f0e-9b8e-7d2c1e5f1a10","examId":"exam_math_q1","sessionId":"${login.sessionId}","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1765526100000,"schemaVersion":1,"payload":{"type":"SINGLE_CHOICE","selected":"b"}}]}""")
    }
    assertEquals(HttpStatusCode.OK, ansResp.status)
    val ansBatch = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), ansResp.bodyAsText())
    assertEquals(AnswerAckStatus.ACCEPTED, ansBatch.acks.single().status)
    assertEquals(1, ansBatch.lastAcceptedSequence)

    // 7. POST /v1/heartbeat
    val hbResp = client.post("/v1/heartbeat") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody("""{"sessionId":"${login.sessionId}","lastKnownSequence":1}""")
    }
    assertEquals(HttpStatusCode.OK, hbResp.status)
    val hb = CanonicalJson.wireJson.decodeFromString(HeartbeatResponse.serializer(), hbResp.bodyAsText())
    assertEquals(ExamStatus.ACTIVE, hb.examStatus)

    // 8. POST /v1/lifecycle-events
    val lcResp = client.post("/v1/lifecycle-events") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody("""{"events":[{"eventId":"lc-001","type":"APP_BACKGROUNDED","clientTimestampMs":1765526110000,"durationMs":500}]}""")
    }
    assertEquals(HttpStatusCode.Accepted, lcResp.status)

    // 9. GET /v1/session/state
    val stateResp = client.get("/v1/session/state") {
      header(HttpHeaders.Authorization, bearer)
    }
    assertEquals(HttpStatusCode.OK, stateResp.status)
    val state = CanonicalJson.wireJson.decodeFromString(SessionState.serializer(), stateResp.bodyAsText())
    assertEquals(1, state.acceptedAnswers.size)

    // 10. POST /v1/submission and GET /v1/submission
    val subResp = client.post("/v1/submission") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody("""{"sessionId":"${login.sessionId}","idempotencyKey":"sub-idem-001"}""")
    }
    assertEquals(HttpStatusCode.OK, subResp.status)
    val sub = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), subResp.bodyAsText())
    assertEquals(SubmissionState.SUBMITTED, sub.state)
    assertNotNull(sub.receipt)
    assertTrue(ReceiptSigner.verifyReceipt(sub.receipt!!, login.receiptPublicKey))

    val getSubResp = client.get("/v1/submission") {
      header(HttpHeaders.Authorization, bearer)
    }
    assertEquals(HttpStatusCode.OK, getSubResp.status)
    val getSub = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), getSubResp.bodyAsText())
    assertEquals(sub.receipt, getSub.receipt)

    // 11. POST /v1/session/not-me on S1002 -> 204 No Content
    val login2Resp = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody("""{"joinCode":"K7M2QX","studentId":"S1002","pin":"193847","clientApiVersion":1}""")
    }
    val login2 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), login2Resp.bodyAsText())
    val notMeResp = client.post("/v1/session/not-me") {
      header(HttpHeaders.Authorization, "Bearer ${login2.sessionToken}")
    }
    assertEquals(HttpStatusCode.NoContent, notMeResp.status)

    // 12. Structured logs must NEVER contain PINs or tokens
    val joinedLogs = logs.joinToString("\n")
    assertTrue(logs.isNotEmpty())
    assertFalse(joinedLogs.contains("482915"))
    assertFalse(joinedLogs.contains("193847"))
    assertFalse(joinedLogs.contains(login.sessionToken))
    assertFalse(joinedLogs.contains(login2.sessionToken))
  }
}
