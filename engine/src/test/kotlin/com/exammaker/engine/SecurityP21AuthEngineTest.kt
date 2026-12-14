package com.exammaker.engine

import com.exammaker.engine.crypto.InMemoryKeyBlobStore
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.policy.SlidingWindowRateLimiter
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Phase 2 — Workstream P2.1: Authentication and Authorization Security Regression Suite (:engine).
 *
 * Covers:
 * - SEC-P2.1-02: Per-endpoint rate limiting on authenticated student & teacher endpoints.
 * - SEC-P2.1-03: Bounded SlidingWindowRateLimiter eviction & pre-validation of login studentId keys.
 * - SEC-P2.1-06: Global revocation of other admin tokens on changeAdminPassword().
 * - SEC-P2.1-08: Constant-effort KDF verification on locked/unknown/wrong-joinCode login paths and
 *   uniform teacher login failure message when unconfigured vs wrong password.
 */
class SecurityP21AuthEngineTest {

  private class CountingPinHasher(
    private val delegate: PinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000),
  ) : PinHasher {
    val verifyCalls = AtomicInteger(0)

    override fun newSaltHex(): String = delegate.newSaltHex()

    override fun hashPin(pin: String, saltHex: String): String = delegate.hashPin(pin, saltHex)

    override fun verifyPin(pin: String, saltHex: String, expectedHashHex: String): Boolean {
      verifyCalls.incrementAndGet()
      return delegate.verifyPin(pin, saltHex, expectedHashHex)
    }
  }

  private data class Harness(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val pinHasher: CountingPinHasher,
    val engine: ExamEngine,
    val adminToken: String,
  )

  private fun createHarness(
    config: EngineSecurityConfig = EngineSecurityConfig(),
    configureAdminPassword: Boolean = true,
  ): Harness {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = CountingPinHasher()
    val keyProvider = InMemoryReceiptKeyProvider(InMemoryKeyBlobStore(ByteArray(32) { (it + 7).toByte() }))

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_sec_p21",
        title = "Security P2.1 Exam",
        joinCode = "SEC210",
        defaultDurationMs = 3_600_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "2 + 2 = ?",
            assetIds = listOf("fig1"),
            options = listOf(ServerOption("a", "3"), ServerOption("b", "4")),
            answerKey = AnswerKey.SingleChoice("b"),
          ),
        ),
        assets = mapOf(
          "fig1" to ExamAsset("fig1", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)),
        ),
      ),
    )

    val salt1 = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1001",
        displayName = "Sara Ahmed",
        pinSaltHex = salt1,
        pinHashHex = pinHasher.hashPin("482915", salt1),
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
    )

    val adminToken = if (configureAdminPassword) {
      engine.setupAdminPassword("TeacherPass2026!").adminToken
    } else {
      val fallback = "seed_admin_tok"
      store.saveAdminToken(
        AdminTokenRecord(
          tokenHashHex = TokenGenerator.hashTokenHex(fallback),
          adminId = "teacher_admin",
          expiresAtMs = clock.nowMs() + 3_600_000L,
        ),
      )
      fallback
    }

    return Harness(store, clock, pinHasher, engine, adminToken)
  }

  private fun assertRateLimited(block: () -> Unit) {
    try {
      block()
      fail("Expected 429 RATE_LIMITED EngineException")
    } catch (e: EngineException) {
      assertEquals(429, e.httpStatus)
      assertEquals(ErrorCode.RATE_LIMITED, e.error.code)
      assertTrue("retryAfterMs should be positive", (e.error.retryAfterMs ?: 0L) > 0L)
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-02: Per-endpoint rate limiting on authenticated endpoints
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-02 authenticated student endpoints enforce per-session rate limits`() {
    val config = EngineSecurityConfig(
      lifecycleEventsMaxPerSessionPerMinute = 2,
      heartbeatMaxPerSessionPerMinute = 2,
      examFetchMaxPerSessionPerMinute = 2,
      assetFetchMaxPerSessionPerMinute = 2,
      submissionMaxPerSessionPerMinute = 2,
      messagesFetchMaxPerSessionPerMinute = 2,
      sessionMutationMaxPerSessionPerMinute = 3,
    )
    val h = createHarness(config = config)
    h.engine.startExam(h.adminToken)

    val login = h.engine.login(
      LoginRequest(joinCode = "SEC210", studentId = "S1001", pin = "482915", clientApiVersion = 1),
      clientKey = "10.0.0.10",
    )
    val bearer = "Bearer ${login.sessionToken}"

    // Session mutation endpoints: confirmIdentity (1), getSessionState (2, 3) -> 4th rate limited
    h.engine.confirmIdentity(bearer)
    h.engine.getSessionState(bearer)
    h.engine.getSessionState(bearer)
    assertRateLimited { h.engine.getSessionState(bearer) }

    // Lifecycle events: 2 allowed, 3rd rate limited
    val lcReq = LifecycleBatchRequest(
      listOf(LifecycleEvent("ev-1", LifecycleEventType.APP_BACKGROUNDED, h.clock.nowMs())),
    )
    h.engine.recordLifecycleEvents(bearer, lcReq)
    h.engine.recordLifecycleEvents(bearer, lcReq)
    assertRateLimited { h.engine.recordLifecycleEvents(bearer, lcReq) }

    // Heartbeat: 2 allowed, 3rd rate limited
    val hbReq = HeartbeatRequest(sessionId = login.sessionId, lastKnownSequence = 0)
    h.engine.heartbeat(bearer, hbReq)
    h.engine.heartbeat(bearer, hbReq)
    assertRateLimited { h.engine.heartbeat(bearer, hbReq) }

    // Exam fetch: 2 allowed, 3rd rate limited
    h.engine.getExam(bearer)
    h.engine.getExam(bearer)
    assertRateLimited { h.engine.getExam(bearer) }

    // Asset fetch: 2 allowed, 3rd rate limited
    h.engine.getAsset(bearer, "fig1")
    h.engine.getAsset(bearer, "fig1")
    assertRateLimited { h.engine.getAsset(bearer, "fig1") }

    // Messages fetch: 2 allowed, 3rd rate limited
    h.engine.getStudentMessages(bearer, afterSeq = 0)
    h.engine.getStudentMessages(bearer, afterSeq = 0)
    assertRateLimited { h.engine.getStudentMessages(bearer, afterSeq = 0) }

    // Submission + receipt fetch share submission budget: 2 allowed, 3rd rate limited
    h.engine.submitExam(bearer, SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "idem-1"))
    h.engine.getSubmission(bearer)
    assertRateLimited { h.engine.getSubmission(bearer) }

    // After 61 seconds window advances, endpoints recover cleanly
    h.clock.advanceByMs(61_000L)
    assertNotNull(h.engine.getSubmission(bearer))
    assertNotNull(h.engine.getStudentMessages(bearer, afterSeq = 0))
  }

  @Test
  fun `SEC-P2_1-02 admin password change and teacher heavy reads enforce rate limits`() {
    val config = EngineSecurityConfig(
      adminPasswordChangeMaxPerAdminPerMinute = 2,
      teacherHeavyReadMaxPerAdminPerMinute = 2,
    )
    val h = createHarness(config = config)

    // Teacher heavy HTTP rate limit: 2 allowed, 3rd rate limited
    h.engine.checkTeacherHeavyHttpRateLimit(h.adminToken, clientKey = "10.0.0.5")
    h.engine.checkTeacherHeavyHttpRateLimit(h.adminToken, clientKey = "10.0.0.5")
    assertRateLimited {
      h.engine.checkTeacherHeavyHttpRateLimit(h.adminToken, clientKey = "10.0.0.5")
    }

    // Password change rate limit: 2 allowed, 3rd rate limited
    h.engine.changeAdminPassword(h.adminToken, "TeacherPass2026!", "TeacherPass2027!")
    h.engine.changeAdminPassword(h.adminToken, "TeacherPass2027!", "TeacherPass2028!")
    assertRateLimited {
      h.engine.changeAdminPassword(h.adminToken, "TeacherPass2028!", "TeacherPass2029!")
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-03: Bounded SlidingWindowRateLimiter & pre-validated login keys
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-03 SlidingWindowRateLimiter bounds keys under key-churn flood and sweeps expired buckets`() {
    val maxKeys = 256
    val limiter = SlidingWindowRateLimiter(maxRequests = 5, windowMs = 60_000L, maxKeys = maxKeys)
    val baseTime = 1_000_000L

    // Insert 10,000 distinct keys within the same window
    for (i in 0 until 10_000) {
      val decision = limiter.checkAndConsume("attacker_key_$i", baseTime + (i % 100))
      assertTrue(decision.allowed)
      assertTrue(
        "Tracked key count ${limiter.trackedKeyCount()} exceeded cap $maxKeys",
        limiter.trackedKeyCount() <= maxKeys,
      )
    }

    // Advance past window and trigger sweep: expired buckets should be cleared
    val later = baseTime + 120_000L
    for (i in 0 until 130) {
      limiter.checkAllowed("probe_$i", later)
    }
    assertEquals(0, limiter.trackedKeyCount())
  }

  @Test
  fun `SEC-P2_1-03 unknown studentId and wrong joinCode login floods do not allocate per-student limiter entries`() {
    val config = EngineSecurityConfig(
      loginMaxPerClientPerMinute = 10_000,
      maxFailedLoginsPerClientPerMinute = 10_000,
      loginMaxPerStudentPerMinute = 12,
    )
    val h = createHarness(config = config)

    // Flood 500 random unknown studentIds with valid joinCode
    for (i in 0 until 500) {
      try {
        h.engine.login(
          LoginRequest(joinCode = "SEC210", studentId = "FAKE_STU_$i", pin = "000000", clientApiVersion = 1),
          clientKey = "10.0.1.${i % 250}",
        )
        fail("Unknown student must fail")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
      }
    }

    // Flood 100 attempts with wrong joinCode against a real studentId
    for (i in 0 until 100) {
      try {
        h.engine.login(
          LoginRequest(joinCode = "WRONG1", studentId = "S1001", pin = "482915", clientApiVersion = 1),
          clientKey = "10.0.2.${i % 250}",
        )
        fail("Wrong join code must fail")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
      }
    }

    assertEquals(
      "Invalid studentIds and wrong joinCodes must not pollute loginStudentRateLimiter",
      0,
      h.engine.trackedLoginStudentRateLimitKeyCount(),
    )

    // Real student with valid joinCode can still log in cleanly without being locked out by wrong-joinCode flood
    val ok = h.engine.login(
      LoginRequest(joinCode = "SEC210", studentId = "S1001", pin = "482915", clientApiVersion = 1),
      clientKey = "10.0.9.1",
    )
    assertEquals("S1001", ok.student.studentId)
    assertEquals(1, h.engine.trackedLoginStudentRateLimitKeyCount())
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-06: Global admin token revocation on password change
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-06 changeAdminPassword immediately revokes all other active admin tokens while keeping caller valid`() {
    val h = createHarness()

    // Create two additional admin sessions (simulating another teacher device or stolen token)
    val secondLogin = h.engine.loginAdmin("TeacherPass2026!", clientKey = "10.0.0.21")
    val thirdLogin = h.engine.loginAdmin("TeacherPass2026!", clientKey = "10.0.0.22")

    // Both work before password change
    assertNotNull(h.engine.getLiveDashboard(secondLogin.adminToken))
    assertNotNull(h.engine.getLiveDashboard(thirdLogin.adminToken))

    // Primary teacher changes password using h.adminToken
    h.engine.changeAdminPassword(h.adminToken, "TeacherPass2026!", "RotatedSecret2026!")

    // Caller's own token remains valid
    assertNotNull(h.engine.getLiveDashboard(h.adminToken))

    // All other previously issued admin tokens are immediately revoked
    for (staleToken in listOf(secondLogin.adminToken, thirdLogin.adminToken)) {
      try {
        h.engine.getLiveDashboard(staleToken)
        fail("Expected stale admin token to be rejected after password change")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
        assertEquals(ErrorCode.SESSION_EXPIRED, e.error.code)
      }
    }

    // Audit log recorded the password change
    val auditEntries = h.store.listAuditEntries()
    assertTrue(auditEntries.any { it.eventType == "ADMIN_PASSWORD_CHANGED" })
  }

  // -------------------------------------------------------------------------
  // SEC-P2.1-08: Constant-effort KDF on all login error paths & uniform admin error
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_1-08 student login executes KDF verification uniformly on unknown, wrong joinCode, lockedByNotMe, and lockout paths`() {
    val config = EngineSecurityConfig(
      maxFailedPinAttempts = 2,
      accountLockoutDurationMs = 300_000L,
      loginMaxPerClientPerMinute = 500,
      maxFailedLoginsPerClientPerMinute = 500,
    )
    val h = createHarness(config = config)

    // 1. Unknown studentId -> must still invoke verifyPin (dummy KDF)
    val beforeUnknown = h.pinHasher.verifyCalls.get()
    try {
      h.engine.login(LoginRequest("SEC210", "NO_SUCH_STUDENT", "111111", 1))
      fail("Expected 401")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
    }
    assertEquals(beforeUnknown + 1, h.pinHasher.verifyCalls.get())

    // 2. Wrong joinCode -> must still invoke verifyPin (dummy KDF)
    val beforeWrongJoin = h.pinHasher.verifyCalls.get()
    try {
      h.engine.login(LoginRequest("BADJCD", "S1001", "482915", 1))
      fail("Expected 401")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
    }
    assertEquals(beforeWrongJoin + 1, h.pinHasher.verifyCalls.get())

    // 3. Account locked by failed PIN attempts -> subsequent attempt during lockout must still invoke verifyPin
    repeat(2) {
      try {
        h.engine.login(LoginRequest("SEC210", "S1001", "000000", 1))
        fail("Expected 401")
      } catch (_: EngineException) {
      }
    }
    val beforeLockout = h.pinHasher.verifyCalls.get()
    try {
      h.engine.login(LoginRequest("SEC210", "S1001", "482915", 1))
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }
    assertEquals(
      "Lockout branch must execute dummy KDF to prevent timing oracle",
      beforeLockout + 1,
      h.pinHasher.verifyCalls.get(),
    )

    // 4. Account lockedByNotMe -> attempt must still invoke verifyPin
    val s2 = h.store.findByStudentId("S1002")!!
    h.store.upsert(s2.copy(lockedByNotMe = true))
    val beforeNotMe = h.pinHasher.verifyCalls.get()
    try {
      h.engine.login(LoginRequest("SEC210", "S1002", "193847", 1))
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }
    assertEquals(
      "lockedByNotMe branch must execute dummy KDF to prevent timing oracle",
      beforeNotMe + 1,
      h.pinHasher.verifyCalls.get(),
    )
  }

  @Test
  fun `SEC-P2_1-08 loginAdmin returns uniform error message when unconfigured versus wrong password`() {
    val unconfigured = createHarness(configureAdminPassword = false)
    val unconfiguredErr = try {
      unconfigured.engine.loginAdmin("SomeAttempt123!", clientKey = "10.0.0.1")
      fail("Expected 401 when unconfigured")
      throw AssertionError()
    } catch (e: EngineException) {
      e
    }

    val configured = createHarness(configureAdminPassword = true)
    val wrongPassErr = try {
      configured.engine.loginAdmin("WrongAttempt123!", clientKey = "10.0.0.1")
      fail("Expected 401 on wrong password")
      throw AssertionError()
    } catch (e: EngineException) {
      e
    }

    assertEquals(401, unconfiguredErr.httpStatus)
    assertEquals(401, wrongPassErr.httpStatus)
    assertEquals(ErrorCode.INVALID_CREDENTIALS, unconfiguredErr.error.code)
    assertEquals(ErrorCode.INVALID_CREDENTIALS, wrongPassErr.error.code)
    assertEquals(
      "Unconfigured and wrong-password responses must have identical messages",
      wrongPassErr.error.message,
      unconfiguredErr.error.message,
    )
    assertFalse(unconfiguredErr.error.message.contains("not configured", ignoreCase = true))
  }
}
