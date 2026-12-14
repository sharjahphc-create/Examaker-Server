package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.crypto.AdminCredentialStorageException
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.server.ExamHttpServer
import com.example.host.server.LiveWebSocketHub
import com.example.host.server.TransportMode
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LiveServerMessage
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.TeacherMessageCreate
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 — Workstream P2.1: Authentication & Authorization Host/Ktor/WebSocket/Room Regression Suite.
 *
 * Covers:
 * - SEC-P2.1-01: Application-wide case-insensitive query-parameter token rejection across all routes.
 * - SEC-P2.1-02: HTTP 429 + Retry-After enforcement on student lifecycle & teacher heavy read routes.
 * - SEC-P2.1-04: LiveWebSocketHub expiration close, per-session & global caps, and identity-confirmed
 *   gating for teacher.message frames.
 * - SEC-P2.1-05: Fail-closed FileAdminPasswordStore on corruption & atomic writes + HostController guard.
 * - SEC-P2.1-06: RoomExamStore.revokeAllAdminTokens persistence.
 * - SEC-P2.1-07: Strict Authorization: Bearer <token> header enforcement at Ktor HTTP boundary.
 * - SEC-P2.1-09: HostController privileged UI actions require unlocked admin session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP21AuthHostTest {

  private data class TestServerSetup(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val engine: ExamEngine,
    val adminToken: String,
    val student1Token: String,
    val student2Token: String,
  )

  private fun createSetup(
    config: EngineSecurityConfig = EngineSecurityConfig(),
    liveHubProvider: (() -> LiveWebSocketHub?)? = null,
  ): TestServerSetup {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 3).toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_p21_host",
        title = "Host Security Exam",
        joinCode = "HST210",
        defaultDurationMs = 3_600_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "1 + 1 = ?",
            options = listOf(ServerOption("a", "2"), ServerOption("b", "3")),
            answerKey = AnswerKey.SingleChoice("a"),
          ),
        ),
      ),
    )

    val s1Salt = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1001",
        displayName = "Sara Ahmed",
        pinSaltHex = s1Salt,
        pinHashHex = pinHasher.hashPin("482915", s1Salt),
      ),
    )
    val s2Salt = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1002",
        displayName = "Omar Hassan",
        pinSaltHex = s2Salt,
        pinHashHex = pinHasher.hashPin("193847", s2Salt),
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
      config = config,
      onLiveEvent = { event -> liveHubProvider?.invoke()?.dispatch(event) },
    )

    val adminToken = engine.setupAdminPassword("TeacherSecret2026!").adminToken
    engine.startExam(adminToken)

    val s1 = engine.login(LoginRequest("HST210", "S1001", "482915", 1), "10.0.0.11")
    val s2 = engine.login(LoginRequest("HST210", "S1002", "193847", 1), "10.0.0.12")

    return TestServerSetup(
      store = store,
      clock = clock,
      engine = engine,
      adminToken = adminToken,
      student1Token = s1.sessionToken,
      student2Token = s2.sessionToken,
    )
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-01: Case-insensitive query-parameter token rejection across ALL routes
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-01 query parameter tokens are rejected case-insensitively across student, teacher, and public routes`() = testApplication {
    val setup = createSetup()
    setup.engine.confirmIdentity("Bearer ${setup.student1Token}")
    val liveHub = LiveWebSocketHub(setup.engine)

    application {
      configureExamMakerRoutes(
        engine = setup.engine,
        liveHub = liveHub,
        onStructuredLog = {},
      )
    }

    val pathsAndHeaders = listOf(
      Triple("/v1/hello?token=abc", null, "token on /v1/hello"),
      Triple("/v1/hello?TOKEN=abc", null, "uppercase TOKEN on /v1/hello"),
      Triple("/v1/session/state?Token=${setup.student1Token}", "Bearer ${setup.student1Token}", "mixed-case Token on /v1/session/state"),
      Triple("/v1/exam?ACCESS_TOKEN=${setup.student1Token}", "Bearer ${setup.student1Token}", "ACCESS_TOKEN on /v1/exam"),
      Triple("/v1/messages?SessionToken=${setup.student1Token}", "Bearer ${setup.student1Token}", "SessionToken on /v1/messages"),
      Triple("/v1/live?Authorization=${setup.student1Token}", "Bearer ${setup.student1Token}", "Authorization query on /v1/live"),
      Triple("/v1/teacher/dashboard?admin_token=${setup.adminToken}", "Bearer ${setup.adminToken}", "admin_token on /v1/teacher/dashboard"),
      Triple("/v1/teacher/dashboard?BEARER=${setup.adminToken}", "Bearer ${setup.adminToken}", "BEARER on /v1/teacher/dashboard"),
      Triple("/v1/teacher/dashboard?password=leak", "Bearer ${setup.adminToken}", "password query on /v1/teacher/dashboard"),
      Triple("/v1/session/state?PIN=482915", "Bearer ${setup.student1Token}", "PIN query on /v1/session/state"),
    )

    for ((path, authHeader, label) in pathsAndHeaders) {
      val resp = client.get(path) {
        if (authHeader != null) header(HttpHeaders.Authorization, authHeader)
      }
      assertEquals("Expected 401 for $label", HttpStatusCode.Unauthorized, resp.status)
      val err = CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), resp.bodyAsText())
      assertEquals("Expected INVALID_CREDENTIALS for $label", ErrorCode.INVALID_CREDENTIALS, err.code)
    }

    // Legitimate request with header only and no forbidden query params succeeds
    val validResp = client.get("/v1/session/state") {
      header(HttpHeaders.Authorization, "Bearer ${setup.student1Token}")
    }
    assertEquals(HttpStatusCode.OK, validResp.status)
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-07: Strict Authorization: Bearer <token> header enforcement
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-07 Ktor rejects raw tokens without Bearer prefix and malformed Authorization headers`() = testApplication {
    val setup = createSetup()
    setup.engine.confirmIdentity("Bearer ${setup.student1Token}")
    val liveHub = LiveWebSocketHub(setup.engine)

    application {
      configureExamMakerRoutes(
        engine = setup.engine,
        liveHub = liveHub,
        onStructuredLog = {},
      )
    }

    val invalidStudentHeaders = listOf(
      setup.student1Token, // raw token without Bearer
      "Basic ${setup.student1Token}", // wrong scheme
      "Bearer ${setup.student1Token} extra", // whitespace inside token
      "Bearer ", // empty token
    )
    for (badHeader in invalidStudentHeaders) {
      val resp = client.get("/v1/session/state") {
        header(HttpHeaders.Authorization, badHeader)
      }
      assertEquals("Student header '$badHeader' must fail with 401", HttpStatusCode.Unauthorized, resp.status)
    }

    val invalidTeacherHeaders = listOf(
      setup.adminToken, // raw admin token without Bearer
      "Token ${setup.adminToken}", // wrong scheme
      "Bearer ${setup.adminToken} trailing", // whitespace inside token
    )
    for (badHeader in invalidTeacherHeaders) {
      val resp = client.get("/v1/teacher/dashboard") {
        header(HttpHeaders.Authorization, badHeader)
      }
      assertEquals("Teacher header '$badHeader' must fail with 401", HttpStatusCode.Unauthorized, resp.status)
    }

    // Standard Bearer scheme succeeds on both
    assertEquals(
      HttpStatusCode.OK,
      client.get("/v1/session/state") {
        header(HttpHeaders.Authorization, "Bearer ${setup.student1Token}")
      }.status,
    )
    assertEquals(
      HttpStatusCode.OK,
      client.get("/v1/teacher/dashboard") {
        header(HttpHeaders.Authorization, "Bearer ${setup.adminToken}")
      }.status,
    )
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-02: HTTP 429 + Retry-After on student lifecycle & teacher heavy read routes
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-02 HTTP routes return 429 with Retry-After on lifecycle and teacher heavy read floods`() = testApplication {
    val config = EngineSecurityConfig(
      lifecycleEventsMaxPerSessionPerMinute = 2,
      teacherHeavyReadMaxPerAdminPerMinute = 2,
    )
    val setup = createSetup(config = config)
    setup.engine.confirmIdentity("Bearer ${setup.student1Token}")
    val liveHub = LiveWebSocketHub(setup.engine)

    application {
      configureExamMakerRoutes(
        engine = setup.engine,
        liveHub = liveHub,
        onStructuredLog = {},
      )
    }

    val lifecycleBody = CanonicalJson.wireJson.encodeToString(
      LifecycleBatchRequest.serializer(),
      LifecycleBatchRequest(listOf(LifecycleEvent("ev-1", LifecycleEventType.APP_BACKGROUNDED, setup.clock.nowMs()))),
    )

    repeat(2) {
      val ok = client.post("/v1/lifecycle-events") {
        header(HttpHeaders.Authorization, "Bearer ${setup.student1Token}")
        contentType(ContentType.Application.Json)
        setBody(lifecycleBody)
      }
      assertEquals(HttpStatusCode.Accepted, ok.status)
    }
    val lcLimited = client.post("/v1/lifecycle-events") {
      header(HttpHeaders.Authorization, "Bearer ${setup.student1Token}")
      contentType(ContentType.Application.Json)
      setBody(lifecycleBody)
    }
    assertEquals(HttpStatusCode.TooManyRequests, lcLimited.status)
    assertNotNull("429 response must include Retry-After header", lcLimited.headers[HttpHeaders.RetryAfter])

    // Teacher heavy endpoints: /v1/teacher/results (1), /v1/teacher/results/export (2), 3rd -> 429
    assertEquals(
      HttpStatusCode.OK,
      client.get("/v1/teacher/results") {
        header(HttpHeaders.Authorization, "Bearer ${setup.adminToken}")
      }.status,
    )
    assertEquals(
      HttpStatusCode.OK,
      client.get("/v1/teacher/results/export") {
        header(HttpHeaders.Authorization, "Bearer ${setup.adminToken}")
      }.status,
    )
    val heavyLimited = client.get("/v1/teacher/students/S1001/review.pdf") {
      header(HttpHeaders.Authorization, "Bearer ${setup.adminToken}")
    }
    assertEquals(HttpStatusCode.TooManyRequests, heavyLimited.status)
    assertNotNull("429 response must include Retry-After header", heavyLimited.headers[HttpHeaders.RetryAfter])
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-04: LiveWebSocketHub expiration, caps, and identity-confirmed message gating
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-04 LiveWebSocketHub closes expired sessions, enforces caps, and gates teacher messages on confirmed identity`() {
    var hubRef: LiveWebSocketHub? = null
    val config = EngineSecurityConfig(
      sessionTokenTtlMs = 2_000L, // short TTL to test tick-based expiration
      wsConnectMaxPerClientPerMinute = 100,
    )
    val setup = createSetup(config = config, liveHubProvider = { hubRef })
    // Confirm S1001 only; leave S1002 unconfirmed
    setup.engine.confirmIdentity("Bearer ${setup.student1Token}")

    val hub = LiveWebSocketHub(
      engine = setup.engine,
      timeSyncIntervalMs = 60L,
      maxConnectionsPerSession = 2,
      maxTotalConnections = 3,
    )
    hubRef = hub

    val server = ExamHttpServer(
      examEngine = setup.engine,
      isDebugBuild = true,
      liveHub = hub,
      logger = {},
    )
    val httpClient = OkHttpClient.Builder()
      .readTimeout(5, TimeUnit.SECONDS)
      .build()

    val openedSockets = mutableListOf<WebSocket>()

    try {
      server.start(host = "127.0.0.1", port = 0, mode = TransportMode.DEBUG_HTTP_TEST_ONLY)
      val port = server.boundPort
      val wsUrl = "ws://127.0.0.1:$port/v1/live"

      class RecordingWsListener : WebSocketListener() {
        val openLatch = CountDownLatch(1)
        val closeLatch = CountDownLatch(1)
        val messages = LinkedBlockingQueue<String>()
        val closeCode = AtomicInteger(-1)

        override fun onOpen(webSocket: WebSocket, response: Response) {
          openLatch.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          messages.offer(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          closeCode.set(code)
          webSocket.close(code, reason)
          closeLatch.countDown()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          closeCode.compareAndSet(-1, code)
          closeLatch.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          closeLatch.countDown()
        }
      }

      fun connect(token: String): Pair<WebSocket, RecordingWsListener> {
        val listener = RecordingWsListener()
        val req = Request.Builder()
          .url(wsUrl)
          .header("Authorization", "Bearer $token")
          .build()
        val ws = httpClient.newWebSocket(req, listener)
        openedSockets.add(ws)
        assertTrue("WebSocket should open cleanly", listener.openLatch.await(5, TimeUnit.SECONDS))
        return ws to listener
      }

      // 1. Connect confirmed S1001 and unconfirmed S1002
      val (_, s1Listener1) = connect(setup.student1Token)
      val (_, s2Listener) = connect(setup.student2Token)

      // Drain initial frames (time.sync + exam.status)
      assertNotNull(s1Listener1.messages.poll(3, TimeUnit.SECONDS))
      assertNotNull(s1Listener1.messages.poll(3, TimeUnit.SECONDS))
      assertNotNull(s2Listener.messages.poll(3, TimeUnit.SECONDS))
      assertNotNull(s2Listener.messages.poll(3, TimeUnit.SECONDS))

      // 2. Broadcast a teacher message to ALL students -> confirmed S1001 receives it, unconfirmed S1002 does NOT
      setup.engine.sendTeacherMessage(
        adminToken = setup.adminToken,
        request = TeacherMessageCreate(
          target = MessageTarget(type = MessageTargetType.ALL),
          severity = MessageSeverity.INFO,
          text = "Confirmed-only announcement",
        ),
      )

      var s1GotAnnouncement = false
      val deadline = System.currentTimeMillis() + 3_000L
      while (System.currentTimeMillis() < deadline) {
        val frame = s1Listener1.messages.poll(200, TimeUnit.MILLISECONDS) ?: continue
        val parsed = CanonicalJson.wireJson.decodeFromString(LiveServerMessage.serializer(), frame)
        if (parsed is LiveServerMessage.TeacherMessage && parsed.text == "Confirmed-only announcement") {
          s1GotAnnouncement = true
          break
        }
      }
      assertTrue("Confirmed student must receive teacher.message", s1GotAnnouncement)

      // Verify unconfirmed S1002 did not receive any TeacherMessage frame
      Thread.sleep(250)
      val s2Drained = mutableListOf<String>()
      s2Listener.messages.drainTo(s2Drained)
      val s2GotTeacherMsg = s2Drained.any { raw ->
        val parsed = CanonicalJson.wireJson.decodeFromString(LiveServerMessage.serializer(), raw)
        parsed is LiveServerMessage.TeacherMessage
      }
      assertFalse("Unconfirmed student must NOT receive teacher.message", s2GotTeacherMsg)

      // 3. Per-session cap (maxConnectionsPerSession = 2): open 2nd and 3rd socket for S1001 -> 1st socket evicted
      val (_, s1Listener2) = connect(setup.student1Token)
      val (_, s1Listener3) = connect(setup.student1Token)
      assertTrue(
        "Oldest socket for S1001 must be evicted when exceeding maxConnectionsPerSession=2",
        s1Listener1.closeLatch.await(3, TimeUnit.SECONDS),
      )
      assertEquals(1008, s1Listener1.closeCode.get()) // VIOLATED_POLICY

      // 4. Global cap (maxTotalConnections = 3): currently 2 (S1001) + 1 (S1002) = 3.
      // Opening another connection for S1002 (within S1002's per-session cap of 2) hits global cap -> 1013 TRY_AGAIN_LATER
      val (_, s2ExtraListener) = connect(setup.student2Token)
      assertTrue(
        "Connection exceeding maxTotalConnections must be closed immediately",
        s2ExtraListener.closeLatch.await(3, TimeUnit.SECONDS),
      )
      assertEquals(1013, s2ExtraListener.closeCode.get()) // TRY_AGAIN_LATER

      // 5. Session expiration: advance clock past sessionTokenTtlMs -> remaining sockets closed on next tick
      setup.clock.advanceByMs(5_000L)
      assertTrue("S1001 socket 2 must close when session expires", s1Listener2.closeLatch.await(3, TimeUnit.SECONDS))
      assertTrue("S1001 socket 3 must close when session expires", s1Listener3.closeLatch.await(3, TimeUnit.SECONDS))
      assertTrue("S1002 socket must close when session expires", s2Listener.closeLatch.await(3, TimeUnit.SECONDS))
      assertEquals(1008, s1Listener2.closeCode.get())
      assertEquals(1008, s2Listener.closeCode.get())
    } finally {
      openedSockets.forEach { runCatching { it.cancel() } }
      server.stopGracefully()
      httpClient.dispatcher.executorService.shutdown()
      httpClient.connectionPool.evictAll()
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-05: Fail-closed FileAdminPasswordStore & HostController corruption guard
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-05 FileAdminPasswordStore fails closed on corrupted or truncated files and writes atomically`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val testFile = File(context.cacheDir, "sec_p21_admin_pw_${System.nanoTime()}.json")
    try {
      val store = FileAdminPasswordStore(context, testFile)

      // Absent file returns null (genuine first-run)
      assertNull(store.read())

      // Valid atomic write + round-trip read
      val record = AdminPasswordRecord(
        adminId = "teacher_admin",
        passwordSaltHex = "00112233445566778899aabbccddeeff",
        passwordHashHex = "ffeeddccbbaa99887766554433221100",
        failedAttempts = 1,
        lockoutUntilMs = null,
        updatedAtMs = 1_765_526_000_000L,
      )
      store.write(record)
      assertEquals(record, store.read())

      // Corrupt JSON must throw AdminCredentialStorageException (never return null)
      testFile.writeText("{corrupted_json")
      try {
        store.read()
        fail("Expected AdminCredentialStorageException on corrupt JSON")
      } catch (_: AdminCredentialStorageException) {
        // expected
      }

      // Truncated / empty file must throw AdminCredentialStorageException
      testFile.writeText("   ")
      try {
        store.read()
        fail("Expected AdminCredentialStorageException on empty file")
      } catch (_: AdminCredentialStorageException) {
        // expected
      }

      // Missing required fields must throw AdminCredentialStorageException
      testFile.writeText("""{"adminId":"","passwordSaltHex":"","passwordHashHex":"","updatedAtMs":1}""")
      try {
        store.read()
        fail("Expected AdminCredentialStorageException on blank credential fields")
      } catch (_: AdminCredentialStorageException) {
        // expected
      }
    } finally {
      runCatching { testFile.delete() }
    }
  }

  @Test
  fun `SEC-P2_1-05 HostController fails closed into ERROR and refuses password reset when admin_password json is corrupted`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val adminPasswordFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)

    try {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      adminPasswordFile.parentFile?.mkdirs()
      adminPasswordFile.writeText("{truncated_corrupt_store")

      HostController.initialize(context)
      val snap = HostController.status.value

      assertEquals(
        "Corrupted admin_password.json must force HostRuntimeState.ERROR",
        HostRuntimeState.ERROR,
        snap.state,
      )
      assertTrue(
        "isAdminPasswordConfigured must remain true so first-run setup cannot overwrite corrupted store",
        snap.isAdminPasswordConfigured,
      )
      assertFalse(snap.isTeacherUnlocked)

      // Attempting setupAdminPassword must fail closed
      val overwriteAllowed = HostController.setupAdminPassword(context, "AttackerResetPass123!")
      assertFalse("setupAdminPassword must fail closed when admin store is corrupted", overwriteAllowed)
      assertFalse(HostController.status.value.isTeacherUnlocked)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      runCatching { adminPasswordFile.delete() }
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-06: RoomExamStore.revokeAllAdminTokens persistence
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-06 RoomExamStore revokeAllAdminTokens persists revocation for all other admin tokens`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "sec_p21_revoke_${System.nanoTime()}.db"
    val db = ExamHostDatabase.openPersistent(context, dbName)
    try {
      val store = RoomExamStore(db)
      val keepHash = TokenGenerator.hashTokenHex("keep_tok")
      val revokeHash1 = TokenGenerator.hashTokenHex("revoke_tok_1")
      val revokeHash2 = TokenGenerator.hashTokenHex("revoke_tok_2")

      store.saveAdminToken(AdminTokenRecord(keepHash, "teacher_admin", 9_999_999_999_999L, revoked = false))
      store.saveAdminToken(AdminTokenRecord(revokeHash1, "teacher_admin", 9_999_999_999_999L, revoked = false))
      store.saveAdminToken(AdminTokenRecord(revokeHash2, "teacher_admin", 9_999_999_999_999L, revoked = false))

      store.revokeAllAdminTokens(exceptTokenHashHex = keepHash)

      assertFalse(store.findAdminByTokenHash(keepHash)!!.revoked)
      assertTrue(store.findAdminByTokenHash(revokeHash1)!!.revoked)
      assertTrue(store.findAdminByTokenHash(revokeHash2)!!.revoked)

      // Calling with null revokes all remaining tokens too
      store.revokeAllAdminTokens(exceptTokenHashHex = null)
      assertTrue(store.findAdminByTokenHash(keepHash)!!.revoked)
    } finally {
      db.close()
      context.deleteDatabase(dbName)
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-09: HostController privileged UI actions gated on activeAdminToken
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-09 HostController refuses privileged server and backup mutations while teacher dashboard is locked`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val adminPasswordFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 41).toByte() })

    try {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()

      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      assertTrue(HostController.setupAdminPassword(context, "TeacherLockTest123!"))

      // Lock teacher session
      HostController.lockTeacher()
      assertFalse(HostController.status.value.isTeacherUnlocked)

      val originalJoinCode = HostController.status.value.pairingJoinCode

      // 1. updatePairingJoinCode must be refused while locked
      HostController.updatePairingJoinCode("NEW999")
      assertEquals(originalJoinCode, HostController.status.value.pairingJoinCode)
      assertTrue(
        HostController.status.value.adminAuthError?.contains("Unlock", ignoreCase = true) == true,
      )

      // 2. setAutoBackupPassphrase must be refused while locked
      val passphraseAccepted = HostController.setAutoBackupPassphrase("BackupSecret1234!")
      assertFalse("setAutoBackupPassphrase must return false when locked", passphraseAccepted)
      assertFalse(HostController.status.value.hasAutoBackupPassphrase)

      // 3. saveAutoBackupFolderUri must be refused while locked
      HostController.saveAutoBackupFolderUri(context, "content://com.android.externalstorage.documents/tree/primary%3ABackups")
      assertNull(HostController.status.value.backupFolderUri)

      // 4. stopServerFromUi must be refused while locked
      HostController.stopServerFromUi(context)
      assertTrue(
        HostController.status.value.adminAuthError?.contains("Unlock", ignoreCase = true) == true,
      )

      // Unlocking allows all privileged actions to succeed
      assertTrue(HostController.unlockTeacher(context, "TeacherLockTest123!"))
      HostController.updatePairingJoinCode("NEW999")
      assertEquals("NEW999", HostController.status.value.pairingJoinCode)
      assertTrue(HostController.setAutoBackupPassphrase("BackupSecret1234!"))
      assertTrue(HostController.status.value.hasAutoBackupPassphrase)
      HostController.saveAutoBackupFolderUri(context, "content://com.android.externalstorage.documents/tree/primary%3ABackups")
      assertNotEquals(null, HostController.status.value.backupFolderUri)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()
    }
  }
}
