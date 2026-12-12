package com.example.host

import com.example.host.server.ExamHttpServer
import com.example.host.server.LiveWebSocketHub
import com.example.host.server.MAX_ANSWER_BODY_BYTES
import com.example.host.server.MAX_STANDARD_JSON_BODY_BYTES
import com.example.host.server.TransportMode
import com.example.host.server.configureExamMakerRoutes
import com.example.host.server.readBoundedBodyBytes
import com.example.host.ui.QrCodeRenderer
import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.InMemoryTlsCertificateProvider
import com.exammaker.engine.crypto.JoinQrUri
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.crypto.VerificationCode
import com.exammaker.engine.crypto.hexToBytes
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
import com.exammaker.engine.model.LiveServerMessage
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionRevocationReason
import com.exammaker.engine.model.SessionState
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.SubmissionState
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.ExamControlResponse
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MakeUpExamResult
import com.exammaker.engine.teacher.RosterCsvImportResult
import com.exammaker.engine.teacher.StudentActionResponse
import com.exammaker.engine.teacher.TeacherLoginResponse
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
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
import io.ktor.utils.io.ByteReadChannel
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import kotlinx.io.Buffer
import kotlinx.io.Source
import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExamMakerKtorRoutesTest {

  private fun setupEngine(
    logs: MutableList<String>,
    liveHubProvider: (() -> LiveWebSocketHub?)? = null,
  ): Pair<ExamEngine, String> {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { it.toByte() })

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
      receiptKeyProvider = keyProvider,
      clock = clock,
      onLiveEvent = { event -> liveHubProvider?.invoke()?.dispatch(event) },
    )
    engine.startExam(adminToken)
    return engine to adminToken
  }

  private class Virtual256KbChannel(private val totalBytes: Int) : ByteReadChannel {
    private val buffer = Buffer()
    var bytesEmitted = 0
      private set

    override val closedCause: Throwable? = null

    override val isClosedForRead: Boolean
      get() = bytesEmitted >= totalBytes && buffer.exhausted()

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    override val readBuffer: Source
      get() = buffer

    override suspend fun awaitContent(min: Int): Boolean {
      while (buffer.size < min && bytesEmitted < totalBytes) {
        val next = minOf(512, totalBytes - bytesEmitted)
        buffer.write(ByteArray(next) { 'a'.code.toByte() })
        bytesEmitted += next
      }
      return buffer.size >= min
    }

    override fun cancel(cause: Throwable?) = Unit
  }

  @Test(expected = IllegalStateException::class)
  fun `release mode refuses to start plain HTTP server`() {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    ExamHttpServer(examEngine = engine, isDebugBuild = false)
      .start(host = "127.0.0.1", port = 0, mode = TransportMode.DEBUG_HTTP_TEST_ONLY)
  }

  @Test
  fun `readBoundedBodyBytes aborts early on oversize Content-Length and chunked stream`() = runBlocking {
    val headerStream = Virtual256KbChannel(256 * 1024)
    try {
      readBoundedBodyBytes(headerStream, contentLengthHeader = 256L * 1024L, maxBytes = MAX_ANSWER_BODY_BYTES)
      fail("Expected 413 PAYLOAD_TOO_LARGE from Content-Length")
    } catch (e: EngineException) {
      assertEquals(413, e.httpStatus)
      assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, e.error.code)
      assertEquals(0, headerStream.bytesEmitted)
    }

    val chunkedStream = Virtual256KbChannel(256 * 1024)
    try {
      readBoundedBodyBytes(chunkedStream, contentLengthHeader = null, maxBytes = MAX_ANSWER_BODY_BYTES)
      fail("Expected 413 PAYLOAD_TOO_LARGE from chunked stream")
    } catch (e: EngineException) {
      assertEquals(413, e.httpStatus)
      assertEquals(ErrorCode.PAYLOAD_TOO_LARGE, e.error.code)
      assertTrue(
        "Stream must stop far before buffering 256 KB; emitted=${chunkedStream.bytesEmitted}",
        chunkedStream.bytesEmitted <= MAX_ANSWER_BODY_BYTES + 1024,
      )
    }
  }

  @Test
  fun `debug ExamHttpServer rejects chunked oversize bodies and serves valid requests`() {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    val port = java.net.ServerSocket(0).use { it.localPort }
    val server = ExamHttpServer(
      examEngine = engine,
      isDebugBuild = true,
      logger = { logs.add(it) },
    )
    try {
      server.start(host = "127.0.0.1", port = port, mode = TransportMode.DEBUG_HTTP_TEST_ONLY)
      val conn = (java.net.URL("http://127.0.0.1:$port/v1/hello").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 3000
        readTimeout = 3000
      }
      assertEquals(200, conn.responseCode)
      val body = conn.inputStream.bufferedReader().use { it.readText() }
      conn.disconnect()
      assertTrue(body.contains("\"apiVersion\":1"))

      // Chunked > 4 KB on /v1/login -> 413 PAYLOAD_TOO_LARGE without Content-Length
      val chunkedLogin = (java.net.URL("http://127.0.0.1:$port/v1/login").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setChunkedStreamingMode(256)
        setRequestProperty("Content-Type", "application/json")
        connectTimeout = 3000
        readTimeout = 3000
      }
      val oversizeLoginJson = """{"joinCode":"K7M2QX","studentId":"S1001","pin":"${"1".repeat(MAX_STANDARD_JSON_BODY_BYTES + 100)}","clientApiVersion":1}"""
      chunkedLogin.outputStream.use { it.write(oversizeLoginJson.toByteArray()) }
      assertEquals(413, chunkedLogin.responseCode)
      val chunkedErr = chunkedLogin.errorStream.bufferedReader().use { it.readText() }
      chunkedLogin.disconnect()
      assertTrue(chunkedErr.contains("PAYLOAD_TOO_LARGE"))

      // Normal login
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
      val sessionToken = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginBody).sessionToken

      // Chunked > 8 KB on /v1/answers -> 413 PAYLOAD_TOO_LARGE
      val chunkedAnswers = (java.net.URL("http://127.0.0.1:$port/v1/answers").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setChunkedStreamingMode(256)
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("Authorization", "Bearer $sessionToken")
        connectTimeout = 3000
        readTimeout = 3000
      }
      val oversizeAnswersJson = """{"events":[{"eventId":"e-chunked","examId":"exam_math_q1","sessionId":"s","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1,"schemaVersion":1,"payload":{"type":"SHORT_ANSWER","text":"${"z".repeat(MAX_ANSWER_BODY_BYTES + 500)}"}}]}"""
      chunkedAnswers.outputStream.use { it.write(oversizeAnswersJson.toByteArray()) }
      assertEquals(413, chunkedAnswers.responseCode)
      val chunkedAnsErr = chunkedAnswers.errorStream.bufferedReader().use { it.readText() }
      chunkedAnswers.disconnect()
      assertTrue(chunkedAnsErr.contains("PAYLOAD_TOO_LARGE"))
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

  @Test
  fun `exact byte limits are accepted, standard JSON routes reject above 4 KB, and wrong token returns 403 FORBIDDEN`() = testApplication {
    val logs = mutableListOf<String>()
    val (engine, adminToken) = setupEngine(logs)
    application {
      configureExamMakerRoutes(engine) { logs.add(it) }
    }

    // Wrong token type on student endpoint -> 403 FORBIDDEN
    val forbiddenResp = client.get("/v1/exam") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)
    val forbiddenErr = CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), forbiddenResp.bodyAsText())
    assertEquals(ErrorCode.FORBIDDEN, forbiddenErr.code)

    // Exact 4096 bytes on /v1/login -> 200 OK
    val baseLogin = """{"joinCode":"K7M2QX","studentId":"S1001","pin":"482915","clientApiVersion":1}"""
    val exact4KbLogin = baseLogin + " ".repeat(MAX_STANDARD_JSON_BODY_BYTES - baseLogin.length)
    assertEquals(MAX_STANDARD_JSON_BODY_BYTES, exact4KbLogin.toByteArray(Charsets.UTF_8).size)
    val okLogin = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody(exact4KbLogin)
    }
    assertEquals(HttpStatusCode.OK, okLogin.status)
    val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), okLogin.bodyAsText())
    val bearer = "Bearer ${login.sessionToken}"
    assertEquals(
      HttpStatusCode.OK,
      client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, bearer) }.status,
    )

    // 4097 bytes on /v1/login -> 413 PAYLOAD_TOO_LARGE
    val over4KbLogin = baseLogin + " ".repeat(MAX_STANDARD_JSON_BODY_BYTES + 1 - baseLogin.length)
    val rejectLogin = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody(over4KbLogin)
    }
    assertEquals(HttpStatusCode.PayloadTooLarge, rejectLogin.status)
    assertEquals(
      ErrorCode.PAYLOAD_TOO_LARGE,
      CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), rejectLogin.bodyAsText()).code,
    )

    // > 4 KB on /v1/heartbeat, /v1/submission, /v1/lifecycle-events -> 413 PAYLOAD_TOO_LARGE
    val bigStandardPadding = " ".repeat(MAX_STANDARD_JSON_BODY_BYTES + 20)
    listOf(
      "/v1/heartbeat" to """{"sessionId":"${login.sessionId}","lastKnownSequence":0}$bigStandardPadding""",
      "/v1/submission" to """{"sessionId":"${login.sessionId}","idempotencyKey":"k"}$bigStandardPadding""",
      "/v1/lifecycle-events" to """{"events":[{"eventId":"e","type":"APP_BACKGROUNDED","clientTimestampMs":1}]}$bigStandardPadding""",
    ).forEach { (path, body) ->
      val resp = client.post(path) {
        header(HttpHeaders.Authorization, bearer)
        contentType(ContentType.Application.Json)
        setBody(body)
      }
      assertEquals("Expected 413 on $path", HttpStatusCode.PayloadTooLarge, resp.status)
      assertEquals(
        ErrorCode.PAYLOAD_TOO_LARGE,
        CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), resp.bodyAsText()).code,
      )
    }

    // Exact 8192 bytes on /v1/answers -> 200 OK
    val baseAnswer = """{"events":[{"eventId":"exact-8k-1","examId":"exam_math_q1","sessionId":"${login.sessionId}","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1,"schemaVersion":1,"payload":{"type":"SINGLE_CHOICE","selected":"b"}}]}"""
    val exact8KbAnswer = baseAnswer + " ".repeat(MAX_ANSWER_BODY_BYTES - baseAnswer.length)
    assertEquals(MAX_ANSWER_BODY_BYTES, exact8KbAnswer.toByteArray(Charsets.UTF_8).size)
    val okAns = client.post("/v1/answers") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody(exact8KbAnswer)
    }
    assertEquals(HttpStatusCode.OK, okAns.status)
    assertEquals(
      AnswerAckStatus.ACCEPTED,
      CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), okAns.bodyAsText()).acks.single().status,
    )

    // 8193 bytes on /v1/answers -> 413 PAYLOAD_TOO_LARGE
    val over8KbAnswer = baseAnswer + " ".repeat(MAX_ANSWER_BODY_BYTES + 1 - baseAnswer.length)
    val rejectAns = client.post("/v1/answers") {
      header(HttpHeaders.Authorization, bearer)
      contentType(ContentType.Application.Json)
      setBody(over8KbAnswer)
    }
    assertEquals(HttpStatusCode.PayloadTooLarge, rejectAns.status)
    assertEquals(
      ErrorCode.PAYLOAD_TOO_LARGE,
      CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), rejectAns.bodyAsText()).code,
    )
  }

  // -------------------------------------------------------------------------
  // S3 — TLS 1.2+ SPKI Certificate Pinning, WSS /v1/live & QR Round-Trip Tests
  // -------------------------------------------------------------------------

  private fun buildSpkiPinnedOkHttpClient(
    trustedCert: X509Certificate,
    pinBase64: String,
  ): OkHttpClient {
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
      load(null, null)
      setCertificateEntry("pinned-leaf", trustedCert)
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
      init(trustStore)
    }
    val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    val sslContext = SSLContext.getInstance("TLS").apply {
      init(null, arrayOf(trustManager), SecureRandom())
    }
    val pinner = CertificatePinner.Builder()
      .add("127.0.0.1", "sha256/$pinBase64")
      .build()
    return OkHttpClient.Builder()
      .sslSocketFactory(sslContext.socketFactory, trustManager)
      .certificatePinner(pinner)
      .connectTimeout(5, TimeUnit.SECONDS)
      .readTimeout(5, TimeUnit.SECONDS)
      .build()
  }

  @Test
  fun `S3 Netty TLS server accepts matching OkHttp SPKI pin in release mode and rejects mismatched SPKI pin`() {
    val logs = mutableListOf<String>()
    val (engine, _) = setupEngine(logs)
    val tlsProvider = InMemoryTlsCertificateProvider()
    val loaded = tlsProvider.loadOrCreateKeyStore(allowCreate = true)
    val server = ExamHttpServer(
      examEngine = engine,
      isDebugBuild = false, // Release mode MUST allow HTTPS_TLS
      tlsCertificateProvider = tlsProvider,
      logger = { logs.add(it) },
    )
    try {
      server.start(host = "127.0.0.1", port = 0, mode = TransportMode.HTTPS_TLS)
      assertEquals("true", System.getProperty("io.netty.transport.noNative"))
      assertFalse(io.netty.channel.kqueue.KQueue.isAvailable())
      assertFalse(io.netty.channel.epoll.Epoll.isAvailable())
      assertTrue(
        io.netty.channel.kqueue.KQueue.unavailabilityCause()?.message?.contains("noNative") == true,
      )
      assertTrue(
        io.netty.channel.epoll.Epoll.unavailabilityCause()?.message?.contains("noNative") == true,
      )
      val port = server.boundPort
      assertTrue(port > 0)

      val expectedPinB64 = Base64.getEncoder().encodeToString(loaded.spkiFingerprintHex.hexToBytes())
      val pinnedClient = buildSpkiPinnedOkHttpClient(loaded.certificate, expectedPinB64)

      val helloResp = pinnedClient.newCall(
        Request.Builder().url("https://127.0.0.1:$port/v1/hello").get().build(),
      ).execute()
      assertEquals(200, helloResp.code)
      val helloJson = helloResp.body?.string().orEmpty()
      assertTrue(helloJson.contains("\"apiVersion\":1"))
      val handshake = helloResp.handshake
      assertNotNull(handshake)
      assertTrue(
        "Expected TLS 1.2 or TLS 1.3 handshake, got ${handshake!!.tlsVersion}",
        handshake.tlsVersion.javaName == "TLSv1.2" || handshake.tlsVersion.javaName == "TLSv1.3",
      )

      // Full HTTPS login check over pinned TLS
      val loginReq = """{"joinCode":"K7M2QX","studentId":"S1001","pin":"482915","clientApiVersion":1}"""
        .toRequestBody("application/json".toMediaType())
      val loginResp = pinnedClient.newCall(
        Request.Builder().url("https://127.0.0.1:$port/v1/login").post(loginReq).build(),
      ).execute()
      assertEquals(200, loginResp.code)
      val parsedLogin = CanonicalJson.wireJson.decodeFromString(
        LoginResponse.serializer(),
        loginResp.body!!.string(),
      )
      assertEquals("S1001", parsedLogin.student.studentId)

      // Mismatched SPKI pin MUST fail closed with SSLPeerUnverifiedException
      val wrongPinB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 0x5A })
      val wrongPinClient = buildSpkiPinnedOkHttpClient(loaded.certificate, wrongPinB64)
      try {
        wrongPinClient.newCall(
          Request.Builder().url("https://127.0.0.1:$port/v1/hello").get().build(),
        ).execute()
        fail("Expected SSLPeerUnverifiedException when SPKI pin does not match")
      } catch (_: SSLPeerUnverifiedException) {
        // expected
      }
    } finally {
      server.stopGracefully()
    }
  }

  @Test
  fun `S3 WSS live endpoint enforces Bearer header auth, rejects query tokens and admin tokens, and pushes live events`() {
    val logs = mutableListOf<String>()
    var hubRef: LiveWebSocketHub? = null
    val (engine, adminToken) = setupEngine(logs) { hubRef }
    hubRef = LiveWebSocketHub(engine, timeSyncIntervalMs = 60_000L)

    val tlsProvider = InMemoryTlsCertificateProvider()
    val loaded = tlsProvider.loadOrCreateKeyStore(allowCreate = true)
    val server = ExamHttpServer(
      examEngine = engine,
      isDebugBuild = true,
      tlsCertificateProvider = tlsProvider,
      liveHub = hubRef,
      logger = { logs.add(it) },
    )
    try {
      server.start(host = "127.0.0.1", port = 0, mode = TransportMode.HTTPS_TLS)
      val port = server.boundPort
      val expectedPinB64 = Base64.getEncoder().encodeToString(loaded.spkiFingerprintHex.hexToBytes())
      val client = buildSpkiPinnedOkHttpClient(loaded.certificate, expectedPinB64)

      val login = engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "127.0.0.1")
      val studentBearer = "Bearer ${login.sessionToken}"

      // 1. Query string token MUST be rejected (401)
      val queryReject = client.newCall(
        Request.Builder().url("https://127.0.0.1:$port/v1/live?token=${login.sessionToken}").get().build(),
      ).execute()
      assertEquals(401, queryReject.code)

      // 2. Missing Authorization header MUST be rejected (401)
      val unauthReject = client.newCall(
        Request.Builder().url("https://127.0.0.1:$port/v1/live").get().build(),
      ).execute()
      assertEquals(401, unauthReject.code)

      // 3. Admin token MUST be rejected with 403 FORBIDDEN
      val adminReject = client.newCall(
        Request.Builder()
          .url("https://127.0.0.1:$port/v1/live")
          .header("Authorization", "Bearer $adminToken")
          .get()
          .build(),
      ).execute()
      assertEquals(403, adminReject.code)
      val adminErr = CanonicalJson.wireJson.decodeFromString(
        ErrorResponse.serializer(),
        adminReject.body!!.string(),
      )
      assertEquals(ErrorCode.FORBIDDEN, adminErr.code)

      // 4. Valid student Bearer header opens WSS /v1/live and receives initial + pushed events
      val incomingFrames = LinkedBlockingQueue<String>()
      val closedReasons = LinkedBlockingQueue<Int>()
      val ws = client.newWebSocket(
        Request.Builder()
          .url("wss://127.0.0.1:$port/v1/live")
          .header("Authorization", studentBearer)
          .build(),
        object : WebSocketListener() {
          override fun onMessage(webSocket: WebSocket, text: String) {
            incomingFrames.offer(text)
          }

          override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closedReasons.offer(code)
            webSocket.close(code, reason)
          }

          override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            closedReasons.offer(-1)
          }
        },
      )

      val msg1 = CanonicalJson.wireJson.decodeFromString(
        LiveServerMessage.serializer(),
        incomingFrames.poll(5, TimeUnit.SECONDS)!!,
      )
      val msg2 = CanonicalJson.wireJson.decodeFromString(
        LiveServerMessage.serializer(),
        incomingFrames.poll(5, TimeUnit.SECONDS)!!,
      )
      assertTrue(msg1 is LiveServerMessage.TimeSync)
      assertTrue(msg2 is LiveServerMessage.ExamStatusChanged)
      assertEquals(ExamStatus.ACTIVE, (msg2 as LiveServerMessage.ExamStatusChanged).status)

      // Trigger pause & resume -> student receives exam.status PAUSED then ACTIVE
      engine.pauseExam(adminToken)
      val pausedMsg = CanonicalJson.wireJson.decodeFromString(
        LiveServerMessage.serializer(),
        incomingFrames.poll(5, TimeUnit.SECONDS)!!,
      ) as LiveServerMessage.ExamStatusChanged
      assertEquals(ExamStatus.PAUSED, pausedMsg.status)

      engine.resumeExam(adminToken)
      val resumedMsg = CanonicalJson.wireJson.decodeFromString(
        LiveServerMessage.serializer(),
        incomingFrames.poll(5, TimeUnit.SECONDS)!!,
      ) as LiveServerMessage.ExamStatusChanged
      assertEquals(ExamStatus.ACTIVE, resumedMsg.status)

      // Trigger reportNotMe -> student receives session.revoked(NOT_ME) and socket closes
      engine.reportNotMe(studentBearer)
      val revokedMsg = CanonicalJson.wireJson.decodeFromString(
        LiveServerMessage.serializer(),
        incomingFrames.poll(5, TimeUnit.SECONDS)!!,
      ) as LiveServerMessage.SessionRevoked
      assertEquals(SessionRevocationReason.NOT_ME, revokedMsg.reason)
      assertNotNull(closedReasons.poll(5, TimeUnit.SECONDS))
      ws.cancel()
    } finally {
      server.stopGracefully()
    }
  }

  @Test
  fun `S3 ZXing QR code round-trip encodes and decodes canonical exammaker join URI`() {
    val tlsProvider = InMemoryTlsCertificateProvider()
    val fp = tlsProvider.spkiFingerprintHex()
    val receiptPk = InMemoryReceiptKeyProvider(ByteArray(32) { it.toByte() })
      .getOrCreateKeyPair(allowCreate = true)
      .publicKeyBase64Url()
    val uri = JoinQrUri.build(
      host = "192.168.1.20",
      port = 8443,
      code = "K7M2QX",
      fingerprintHex = fp,
      receiptPublicKey = receiptPk,
    )

    val matrix = QrCodeRenderer.encodeBitMatrix(uri, sizePx = 384)
    val w = matrix.width
    val h = matrix.height
    val rgb = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        rgb[y * w + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
      }
    }
    val decoded = QRCodeReader().decode(
      BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, rgb))),
    )
    val payload = JoinQrUri.parse(decoded.text)
    assertEquals("192.168.1.20", payload.host)
    assertEquals(8443, payload.port)
    assertEquals("K7M2QX", payload.code)
    assertEquals(fp, payload.fingerprintHex)
    assertEquals(receiptPk, payload.receiptPublicKey)
    assertEquals(VerificationCode.compute("K7M2QX", fp), VerificationCode.compute(payload.code, payload.fingerprintHex))
  }

  // -------------------------------------------------------------------------
  // S6 — Dedicated Teacher API (/v1/teacher/*) & Strict Token Separation Tests
  // -------------------------------------------------------------------------

  @Test
  fun `S6 teacher routes support full workflow, reject query tokens and student tokens with 403 FORBIDDEN, and log no secrets`() = testApplication {
    val logs = mutableListOf<String>()
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 5).toByte() })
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
      receiptKeyProvider = keyProvider,
      clock = clock,
    )
    engine.setupAdminPassword("TeacherSecret#2026")

    application {
      configureExamMakerRoutes(engine) { logs.add(it) }
    }

    // 1. POST /v1/teacher/login
    val loginResp = client.post("/v1/teacher/login") {
      contentType(ContentType.Application.Json)
      setBody("""{"password":"TeacherSecret#2026"}""")
    }
    assertEquals(HttpStatusCode.OK, loginResp.status)
    val teacherLogin = CanonicalJson.wireJson.decodeFromString(
      TeacherLoginResponse.serializer(),
      loginResp.bodyAsText(),
    )
    val teacherBearer = "Bearer ${teacherLogin.adminToken}"

    // Query-string token on teacher route MUST be rejected (401)
    val queryReject = client.get("/v1/teacher/dashboard?token=${teacherLogin.adminToken}")
    assertEquals(HttpStatusCode.Unauthorized, queryReject.status)

    // 2. POST /v1/teacher/exam/configure (Practice Mode)
    val cfgResp = client.post("/v1/teacher/exam/configure") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody("""{"title":"Physics Quiz","joinCode":"PHY101","sectionName":"Sec-A","isPracticeMode":true,"durationMinutes":30}""")
    }
    assertEquals(HttpStatusCode.OK, cfgResp.status)
    val cfgDash = CanonicalJson.wireJson.decodeFromString(
      LiveDashboardSummary.serializer(),
      cfgResp.bodyAsText(),
    )
    assertTrue(cfgDash.isPracticeMode)
    assertEquals("PHY101", cfgDash.joinCode)

    // 3. POST /v1/teacher/roster/import
    val csvJson = """{"csvText":"student_id,display_name,section,pin\nS1,=EvilName,Sec-A,1234\nS2,Absent Student,Sec-A,5678\n","defaultSection":"Sec-A"}"""
    val importResp = client.post("/v1/teacher/roster/import") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody(csvJson)
    }
    assertEquals(HttpStatusCode.OK, importResp.status)
    val importRes = CanonicalJson.wireJson.decodeFromString(
      RosterCsvImportResult.serializer(),
      importResp.bodyAsText(),
    )
    assertEquals(2, importRes.importedCount)

    // 4. Start exam & log in student S1
    val startResp = client.post("/v1/teacher/exam/start") {
      header(HttpHeaders.Authorization, teacherBearer)
    }
    assertEquals(HttpStatusCode.OK, startResp.status)
    assertEquals(
      ExamStatus.ACTIVE,
      CanonicalJson.wireJson.decodeFromString(ExamControlResponse.serializer(), startResp.bodyAsText()).status,
    )

    val studentLoginResp = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody("""{"joinCode":"PHY101","studentId":"S1","pin":"1234","clientApiVersion":1}""")
    }
    assertEquals(HttpStatusCode.OK, studentLoginResp.status)
    val studentLogin = CanonicalJson.wireJson.decodeFromString(
      LoginResponse.serializer(),
      studentLoginResp.bodyAsText(),
    )
    val studentBearer = "Bearer ${studentLogin.sessionToken}"

    // 5. Student token MUST receive 403 FORBIDDEN on every teacher route
    listOf(
      client.get("/v1/teacher/dashboard") { header(HttpHeaders.Authorization, studentBearer) },
      client.get("/v1/teacher/results") { header(HttpHeaders.Authorization, studentBearer) },
      client.get("/v1/teacher/results/export") { header(HttpHeaders.Authorization, studentBearer) },
      client.post("/v1/teacher/exam/pause") { header(HttpHeaders.Authorization, studentBearer) },
    ).forEach { resp ->
      assertEquals(HttpStatusCode.Forbidden, resp.status)
      assertEquals(
        ErrorCode.FORBIDDEN,
        CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), resp.bodyAsText()).code,
      )
    }

    // Teacher token MUST receive 403 FORBIDDEN on student route
    val teacherOnStudent = client.get("/v1/exam") {
      header(HttpHeaders.Authorization, teacherBearer)
    }
    assertEquals(HttpStatusCode.Forbidden, teacherOnStudent.status)

    // 6. Student confirms, submits, and teacher extends / ends / regrades / exports CSV / creates make-up
    assertEquals(
      HttpStatusCode.OK,
      client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, studentBearer) }.status,
    )
    assertEquals(
      HttpStatusCode.OK,
      client.post("/v1/answers") {
        header(HttpHeaders.Authorization, studentBearer)
        contentType(ContentType.Application.Json)
        setBody("""{"events":[{"eventId":"s6-e1","examId":"${studentLogin.exam.examId}","sessionId":"${studentLogin.sessionId}","questionId":"q1","sequenceNumber":1,"clientTimestampMs":1000,"schemaVersion":1,"payload":{"type":"SINGLE_CHOICE","selected":"b"}}]}""")
      }.status,
    )
    assertEquals(
      HttpStatusCode.OK,
      client.post("/v1/submission") {
        header(HttpHeaders.Authorization, studentBearer)
        contentType(ContentType.Application.Json)
        setBody("""{"sessionId":"${studentLogin.sessionId}","idempotencyKey":"s6-sub-1"}""")
      }.status,
    )

    // Extend student deadline (+5m) & invalid extension (0m -> 422)
    val extOk = client.post("/v1/teacher/students/S1/extend") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody("""{"additionalMinutes":5}""")
    }
    assertEquals(HttpStatusCode.OK, extOk.status)
    assertEquals(
      "S1",
      CanonicalJson.wireJson.decodeFromString(StudentActionResponse.serializer(), extOk.bodyAsText()).studentId,
    )
    val extBad = client.post("/v1/teacher/students/S1/extend") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody("""{"additionalMinutes":0}""")
    }
    assertEquals(HttpStatusCode.UnprocessableEntity, extBad.status)

    // End exam, fetch results, regrade q1, export formula-safe CSV
    assertEquals(
      HttpStatusCode.OK,
      client.post("/v1/teacher/exam/end") { header(HttpHeaders.Authorization, teacherBearer) }.status,
    )
    val regradeResp = client.post("/v1/teacher/regrade") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody("""{"questionId":"q1","action":"VOID_QUESTION","reason":"Practice question voided"}""")
    }
    assertEquals(HttpStatusCode.OK, regradeResp.status)
    val regraded = CanonicalJson.wireJson.decodeFromString(
      ExamResultsReport.serializer(),
      regradeResp.bodyAsText(),
    )
    assertEquals(1, regraded.regradeVersion)
    assertTrue(regraded.questionAnalysis.first { it.questionId == "q1" }.voided)

    val exportResp = client.get("/v1/teacher/results/export") {
      header(HttpHeaders.Authorization, teacherBearer)
    }
    assertEquals(HttpStatusCode.OK, exportResp.status)
    val csvOut = exportResp.bodyAsText()
    assertTrue(csvOut.contains("'=EvilName"))
    assertFalse(csvOut.contains("1234"))
    assertFalse(csvOut.contains("TeacherSecret#2026"))
    assertFalse(csvOut.contains(teacherLogin.adminToken))

    // Create Make-Up exam for absent student S2
    val makeupResp = client.post("/v1/teacher/makeup") {
      header(HttpHeaders.Authorization, teacherBearer)
      contentType(ContentType.Application.Json)
      setBody("""{"newTitle":"Physics Make-Up","newJoinCode":"PHY202","sectionName":"Make-Up","durationMinutes":30}""")
    }
    assertEquals(HttpStatusCode.OK, makeupResp.status)
    val makeup = CanonicalJson.wireJson.decodeFromString(
      MakeUpExamResult.serializer(),
      makeupResp.bodyAsText(),
    )
    assertEquals(1, makeup.studentCount)
    assertEquals("S2", makeup.generatedPins.single().studentId)

    // Logout teacher token
    assertEquals(
      HttpStatusCode.NoContent,
      client.post("/v1/teacher/logout") { header(HttpHeaders.Authorization, teacherBearer) }.status,
    )

    // Logs must never contain passwords, PINs, or tokens
    val joinedLogs = logs.joinToString("\n")
    assertFalse(joinedLogs.contains("TeacherSecret#2026"))
    assertFalse(joinedLogs.contains(teacherLogin.adminToken))
    assertFalse(joinedLogs.contains(studentLogin.sessionToken))
  }
}
