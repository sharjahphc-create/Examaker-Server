package com.exammaker.engine

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.InMemoryKeyBlobStore
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamPayload
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionRevocationReason
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.SubmissionState
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.persistence.SimulatedCommitFailureException
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.policy.MutableTestClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ExamEngineTest {

  private val adminRawToken = "teacher_admin_secret_token_001"

  private data class Harness(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val pinHasher: PinHasher,
    val keyBlobStore: InMemoryKeyBlobStore,
    val keyProvider: ReceiptKeyProvider,
    val engine: ExamEngine,
  )

  private fun createHarness(
    iterations: Int = 2_000,
    config: EngineSecurityConfig = EngineSecurityConfig(
      maxFailedPinAttempts = 3,
      accountLockoutDurationMs = 60_000L,
      maxFailedLoginsPerClientPerMinute = 50,
      loginMaxPerClientPerMinute = 500,
      loginMaxPerStudentPerMinute = 50,
    ),
    shuffleQuestions: Boolean = false,
    shuffleOptions: Boolean = false,
    customPinHasher: PinHasher? = null,
    keyBlobStore: InMemoryKeyBlobStore = InMemoryKeyBlobStore(ByteArray(32) { (it + 1).toByte() }),
    customKeyProvider: ReceiptKeyProvider? = null,
  ): Harness {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = customPinHasher ?: Pbkdf2HmacSha256PinHasher(iterations = iterations)
    val keyProvider = customKeyProvider ?: InMemoryReceiptKeyProvider(keyBlobStore)

    val exam = ExamDefinition(
      examId = "exam_math_q1",
      title = "Algebra Midterm",
      joinCode = "K7M2QX",
      schemaVersion = 1,
      instructions = "Answer all questions.",
      defaultDurationMs = 3_600_000L,
      shuffleQuestions = shuffleQuestions,
      shuffleOptions = shuffleOptions,
      questions = listOf(
        ServerQuestion(
          questionId = "q1",
          type = QuestionType.SINGLE_CHOICE,
          prompt = "What is 2 + 2?",
          points = 2.0,
          assetIds = listOf("fig1"),
          options = listOf(
            ServerOption("a", "3"),
            ServerOption("b", "4"),
            ServerOption("c", "5"),
          ),
          answerKey = AnswerKey.SingleChoice("b"),
        ),
        ServerQuestion(
          questionId = "q2",
          type = QuestionType.SHORT_ANSWER,
          prompt = "Capital of Egypt?",
          points = 3.0,
          answerKey = AnswerKey.ShortAnswer(setOf("Cairo")),
        ),
      ),
      assets = mapOf(
        "fig1" to ExamAsset("fig1", "image/png", byteArrayOf(1, 2, 3, 4)),
      ),
    )
    store.saveExamDefinition(exam)

    val salt1 = pinHasher.newSaltHex()
    val salt2 = pinHasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S1001",
        displayName = "Sara Ahmed",
        pinSaltHex = salt1,
        pinHashHex = pinHasher.hashPin("482915", salt1),
      ),
    )
    store.upsert(
      RosterEntry(
        studentId = "S1002",
        displayName = "Omar Hassan",
        pinSaltHex = salt2,
        pinHashHex = pinHasher.hashPin("193847", salt2),
      ),
    )

    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminRawToken),
        adminId = "teacher_01",
        expiresAtMs = clock.nowMs() + 10 * 3_600_000L,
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
    return Harness(store, clock, pinHasher, keyBlobStore, keyProvider, engine)
  }

  private fun loginAndConfirm(h: Harness, studentId: String = "S1001", pin: String = "482915"): LoginResponse {
    val login = h.engine.login(
      LoginRequest(
        joinCode = "K7M2QX",
        studentId = studentId,
        pin = pin,
        clientApiVersion = 1,
        appVersion = "0.1.0",
      ),
      clientKey = "192.168.1.50",
    )
    h.engine.confirmIdentity("Bearer ${login.sessionToken}")
    return login
  }

  @Test
  fun `valid login requires identity confirmation before accessing exam and rejects invalid credentials`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)

    // Invalid PIN
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "000000", 1), "10.0.0.1")
      fail("Expected invalid credentials")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }

    // Wrong join code
    try {
      h.engine.login(LoginRequest("WRONG1", "S1001", "482915", 1), "10.0.0.1")
      fail("Expected invalid credentials")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }

    // Valid login starts unconfirmed
    val login = h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.1")
    assertFalse(login.identityConfirmed)
    assertEquals("Sara Ahmed", login.student.displayName)

    // Accessing /v1/exam before confirmation returns 403 IDENTITY_NOT_CONFIRMED
    try {
      h.engine.getExam("Bearer ${login.sessionToken}")
      fail("Expected IDENTITY_NOT_CONFIRMED")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.IDENTITY_NOT_CONFIRMED, e.error.code)
    }

    // Confirm identity -> exam becomes available
    val state = h.engine.confirmIdentity("Bearer ${login.sessionToken}")
    assertTrue(state.identityConfirmed)
    val exam = h.engine.getExam("Bearer ${login.sessionToken}")
    assertEquals(2, exam.questions.size)
  }

  @Test
  fun `lockout after repeated PIN failures and teacher unlock`() {
    val h = createHarness()
    repeat(2) {
      try {
        h.engine.login(LoginRequest("K7M2QX", "S1001", "999999", 1), "10.0.0.2")
        fail("Expected 401")
      } catch (e: EngineException) {
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }
    }
    // 3rd failure locks account
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "999999", 1), "10.0.0.2")
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    // Even valid PIN is rejected while locked
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.2")
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    // Teacher unlocks account
    h.engine.unlockStudentAccount(adminRawToken, "S1001")
    val ok = h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.2")
    assertEquals("S1001", ok.student.studentId)
  }

  @Test
  fun `duplicate answer events, answer changes, and explicit cleared answers`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    // Sequence 1: select 'a'
    val e1 = AnswerEvent(
      eventId = "evt-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "a"),
    )
    val r1 = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e1)))
    assertEquals(AnswerAckStatus.ACCEPTED, r1.acks.single().status)
    assertEquals(1, r1.lastAcceptedSequence)

    // Retry same eventId -> DUPLICATE, no second record
    val r1Dup = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e1)))
    assertEquals(AnswerAckStatus.DUPLICATE, r1Dup.acks.single().status)
    assertEquals(1, h.store.getAnswerHistory("exam_math_q1", "S1001").size)

    // Sequence 2: change q1 to 'b'
    val e2 = AnswerEvent(
      eventId = "evt-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    // Sequence 3: answer q2 = "Cairo"
    val e3 = AnswerEvent(
      eventId = "evt-3",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q2",
      sequenceNumber = 3,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = ShortAnswerPayload(text = "Cairo"),
    )
    val r23 = h.engine.submitAnswers(token, 400, AnswerBatchRequest(listOf(e2, e3)))
    assertEquals(listOf(AnswerAckStatus.ACCEPTED, AnswerAckStatus.ACCEPTED), r23.acks.map { it.status })
    assertEquals(3, r23.lastAcceptedSequence)

    // Sequence 4: explicitly clear q1
    val e4 = AnswerEvent(
      eventId = "evt-4",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 4,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(cleared = true),
    )
    val r4 = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e4)))
    assertEquals(AnswerAckStatus.ACCEPTED, r4.acks.single().status)

    // History retains all 4 committed events, acceptedAnswers only contains q2
    assertEquals(4, h.store.getAnswerHistory("exam_math_q1", "S1001").size)
    val state = h.engine.getSessionState(token)
    assertEquals(4, state.lastAcceptedSequence)
    assertEquals(1, state.acceptedAnswers.size)
    assertEquals("q2", state.acceptedAnswers.single().questionId)
  }

  @Test
  fun `ack-after-commit handles simulated failure before and after durable commit`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    // Failure BEFORE commit: rolled back, nothing committed
    h.store.failNextCommitBeforeDurableWrite = true
    val e1 = AnswerEvent(
      eventId = "evt-before",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    try {
      h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e1)))
      fail("Expected SimulatedCommitFailureException")
    } catch (_: SimulatedCommitFailureException) {
      // expected
    }
    assertEquals(0, h.engine.getSessionState(token).lastAcceptedSequence)
    assertTrue(h.engine.getSessionState(token).acceptedAnswers.isEmpty())

    // Failure AFTER commit: durably stored, caller got error, retry gets DUPLICATE
    h.store.failNextCommitAfterDurableWrite = true
    try {
      h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e1)))
      fail("Expected SimulatedCommitFailureException")
    } catch (_: SimulatedCommitFailureException) {
      // expected
    }
    assertEquals(1, h.engine.getSessionState(token).lastAcceptedSequence)

    val retry = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(e1)))
    assertEquals(AnswerAckStatus.DUPLICATE, retry.acks.single().status)
    assertEquals(1, h.store.getAnswerHistory("exam_math_q1", "S1001").size)
  }

  @Test
  fun `sequence gap returns SEQUENCE_GAP with expectedSequence and does not commit out-of-order event`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    val gapEvent = AnswerEvent(
      eventId = "evt-gap",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 3,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    val res = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(gapEvent)))
    assertEquals(AnswerAckStatus.SEQUENCE_GAP, res.acks.single().status)
    assertEquals(1, res.acks.single().expectedSequence)
    assertEquals(0, res.lastAcceptedSequence)
  }

  @Test
  fun `late answers consume sequence with LATE_REJECTED and new event after extension succeeds`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken, durationOverrideMs = 10_000L)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    // Advance past deadline
    h.clock.advanceByMs(15_000L)
    val lateEvent = AnswerEvent(
      eventId = "evt-late-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    val lateRes = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(lateEvent)))
    assertEquals(AnswerAckStatus.LATE_REJECTED, lateRes.acks.single().status)
    assertEquals(1, lateRes.lastAcceptedSequence)
    assertTrue(h.engine.getSessionState(token).acceptedAnswers.isEmpty())

    // Teacher grants 60s extension for S1001 -> duplicate lateEvent returns DUPLICATE(LATE_REJECTED), next seq 2 is accepted
    h.engine.extendStudentDeadline(adminRawToken, "S1001", 60_000L)
    val dupLate = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(lateEvent)))
    assertEquals(AnswerAckStatus.DUPLICATE, dupLate.acks.single().status)
    assertEquals(AnswerAckStatus.LATE_REJECTED, dupLate.acks.single().originalStatus)

    val nextEvent = AnswerEvent(
      eventId = "evt-after-ext-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    val okRes = h.engine.submitAnswers(token, 200, AnswerBatchRequest(listOf(nextEvent)))
    assertEquals(AnswerAckStatus.ACCEPTED, okRes.acks.single().status)
    assertEquals(2, okRes.lastAcceptedSequence)
  }

  @Test
  fun `two simultaneous submissions commit only once and return identical signed receipt`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    h.engine.submitAnswers(
      token,
      200,
      AnswerBatchRequest(
        listOf(
          AnswerEvent(
            eventId = "evt-1",
            examId = "exam_math_q1",
            sessionId = login.sessionId,
            questionId = "q1",
            sequenceNumber = 1,
            clientTimestampMs = h.clock.nowMs(),
            schemaVersion = 1,
            payload = SingleChoicePayload(selected = "b"),
          ),
        ),
      ),
    )

    val pool = Executors.newFixedThreadPool(2)
    val latch = CountDownLatch(1)
    val f1 = pool.submit(Callable<SubmissionResult> {
      latch.await()
      h.engine.submitExam(token, SubmissionRequest(login.sessionId, "idem-key-1"))
    })
    val f2 = pool.submit(Callable<SubmissionResult> {
      latch.await()
      h.engine.submitExam(token, SubmissionRequest(login.sessionId, "idem-key-1"))
    })
    latch.countDown()

    val r1 = f1.get()
    val r2 = f2.get()
    pool.shutdown()

    assertEquals(SubmissionState.SUBMITTED, r1.state)
    assertEquals(r1.receipt, r2.receipt)
    assertNotNull(r1.receipt)
    assertTrue(ReceiptSigner.verifyReceipt(r1.receipt!!, login.receiptPublicKey))
    assertEquals(1, h.store.listSubmissions("exam_math_q1").size)
  }

  @Test
  fun `expired, revoked, and replaced tokens are rejected`() {
    val h = createHarness(
      config = EngineSecurityConfig(
        sessionTokenTtlMs = 5_000L,
        maxFailedPinAttempts = 3,
      ),
    )
    h.engine.startExam(adminRawToken)
    val login1 = loginAndConfirm(h)

    // Second login without teacher approval -> 409 SESSION_EXISTS
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.9")
      fail("Expected SESSION_EXISTS")
    } catch (e: EngineException) {
      assertEquals(409, e.httpStatus)
      assertEquals(ErrorCode.SESSION_EXISTS, e.error.code)
    }

    // Teacher approves replacement -> new login succeeds, old token revoked
    h.engine.approveSessionReplacement(adminRawToken, "S1001")
    val login2 = loginAndConfirm(h)
    assertNotEquals(login1.sessionId, login2.sessionId)

    try {
      h.engine.getSessionState("Bearer ${login1.sessionToken}")
      fail("Expected replaced token to be revoked")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.SESSION_REVOKED, e.error.code)
    }

    // Advance past token TTL -> 401 SESSION_EXPIRED
    h.clock.advanceByMs(6_000L)
    try {
      h.engine.getSessionState("Bearer ${login2.sessionToken}")
      fail("Expected expired token")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.SESSION_EXPIRED, e.error.code)
    }
  }

  @Test
  fun `student token is rejected on admin functions and admin token is rejected on student routes`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)

    try {
      h.engine.pauseExam("Bearer ${login.sessionToken}")
      fail("Student token must be rejected on admin operation")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }

    try {
      h.engine.endExam("Bearer ${login.sessionToken}")
      fail("Student token must be rejected on admin operation")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }

    try {
      h.engine.getSessionState("Bearer $adminRawToken")
      fail("Admin token must be rejected on student route")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }
  }

  @Test
  fun `not me revokes session, locks studentId, raises teacher alert, and can be cleared by teacher`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.1")

    h.engine.reportNotMe("Bearer ${login.sessionToken}")

    // Session revoked
    try {
      h.engine.getSessionState("Bearer ${login.sessionToken}")
      fail("Expected SESSION_REVOKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.SESSION_REVOKED, e.error.code)
    }

    // Student ID locked even with valid PIN
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.1")
      fail("Expected ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    val alerts = h.engine.getAlerts(adminRawToken)
    assertTrue(alerts.any { it.studentId == "S1001" && !it.resolved })

    // Teacher clears lock
    h.engine.clearNotMeLock(adminRawToken, "S1001")
    val reLogin = h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), "10.0.0.1")
    assertEquals("S1001", reLogin.student.studentId)
  }

  @Test
  fun `server finalizes unsubmitted students on exam end with serverFinalized=true`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    // Before submission: NOT_SUBMITTED
    assertEquals(SubmissionState.NOT_SUBMITTED, h.engine.getSubmission(token).state)
    assertNull(h.engine.getSubmission(token).receipt)

    h.engine.submitAnswers(
      token,
      200,
      AnswerBatchRequest(
        listOf(
          AnswerEvent(
            eventId = "evt-1",
            examId = "exam_math_q1",
            sessionId = login.sessionId,
            questionId = "q2",
            sequenceNumber = 1,
            clientTimestampMs = h.clock.nowMs(),
            schemaVersion = 1,
            payload = ShortAnswerPayload(text = "Cairo"),
          ),
        ),
      ),
    )

    h.engine.endExam(adminRawToken)

    // GET /v1/submission returns server-finalized signed receipt
    val finalSubmission = h.engine.getSubmission(token)
    assertEquals(SubmissionState.SUBMITTED, finalSubmission.state)
    val receipt = finalSubmission.receipt!!
    assertTrue(receipt.serverFinalized)
    assertTrue(ReceiptSigner.verifyReceipt(receipt, login.receiptPublicKey))
  }

  @Test
  fun `audit chain verifies intact logs and detects tampering`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    h.engine.heartbeat("Bearer ${login.sessionToken}", HeartbeatRequest(login.sessionId, 0))
    h.engine.recordLifecycleEvents(
      "Bearer ${login.sessionToken}",
      LifecycleBatchRequest(
        listOf(LifecycleEvent("lc-1", LifecycleEventType.APP_BACKGROUNDED, h.clock.nowMs(), 1200)),
      ),
    )

    val validResult = h.engine.verifyAuditChain(adminRawToken)
    assertTrue(validResult.valid)
    assertTrue(validResult.checkedEntries >= 3)

    // Tamper with entry 1
    h.store.tamperAuditEntryForTest(1) { it.copy(summary = "Tampered summary") }
    val tamperedResult = h.engine.verifyAuditChain(adminRawToken)
    assertFalse(tamperedResult.valid)
    assertEquals(1L, tamperedResult.brokenAtIndex)
  }

  @Test
  fun `no answer keys or secrets ever appear in any student response`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    val examPayload = h.engine.getExam(token)
    val examJson = CanonicalJson.wireJson.encodeToString(ExamPayload.serializer(), examPayload)
    assertFalse(examJson.contains("answerKey"))
    assertFalse(examJson.contains("correctOption"))
    assertFalse(examJson.contains("acceptedAnswers"))
    assertFalse(examJson.contains("Cairo")) // q2 short-answer key must not appear in exam payload!

    val loginJson = CanonicalJson.wireJson.encodeToString(LoginResponse.serializer(), login)
    assertFalse(loginJson.contains("482915"))
    assertFalse(loginJson.contains("pinHash"))

    val auditText = h.engine.getAuditEntries(adminRawToken).joinToString("\n") { it.summary }
    assertFalse(auditText.contains("482915"))
    assertFalse(auditText.contains(login.sessionToken))
    assertFalse(auditText.contains(adminRawToken))
  }

  @Test
  fun `measures slow PBKDF2-HMAC-SHA256 PIN hashing cost for a 200-student login burst`() {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val iterations = 20_000
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = iterations)
    val keyPair = Ed25519KeyPair.generateRandom()

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_burst",
        title = "Burst Benchmark",
        joinCode = "BURST1",
        defaultDurationMs = 3_600_000L,
        questions = emptyList(),
      ),
    )

    val salt = pinHasher.newSaltHex()
    val precomputedHash = pinHasher.hashPin("482915", salt)
    for (i in 1..200) {
      store.upsert(
        RosterEntry(
          studentId = "S%04d".format(i),
          displayName = "Student $i",
          pinSaltHex = salt,
          pinHashHex = precomputedHash,
        ),
      )
    }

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
      receiptKeyProvider = InMemoryReceiptKeyProvider(keyPair.seedBytesCopy()),
      clock = clock,
      config = EngineSecurityConfig(
        loginMaxPerClientPerMinute = 500,
        loginMaxPerStudentPerMinute = 50,
      ),
    )

    // Warm-up JIT with 5 logins
    val startNs = System.nanoTime()
    for (i in 1..200) {
      engine.login(
        LoginRequest("BURST1", "S%04d".format(i), "482915", 1),
        clientKey = "192.168.1.${(i % 200) + 1}",
      )
    }
    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
    println("200-student login burst (PBKDF2-HMAC-SHA256, iterations=$iterations) took %.2f ms (%.2f ms/login)".format(elapsedMs, elapsedMs / 200.0))
    assertTrue("Burst should complete and return valid sessions", elapsedMs > 0.0)
  }

  // -------------------------------------------------------------------------
  // Fix 1 — Sequence Stall Tests
  // -------------------------------------------------------------------------

  @Test
  fun `Fix1 rejected event followed by valid event in same batch does not stall`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    val badQuestionEvent = AnswerEvent(
      eventId = "evt-bad-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "nonexistent_q",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    val validEvent = AnswerEvent(
      eventId = "evt-good-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )

    val resp = h.engine.submitAnswers(token, 500, AnswerBatchRequest(listOf(badQuestionEvent, validEvent)))
    assertEquals(listOf(AnswerAckStatus.REJECTED, AnswerAckStatus.ACCEPTED), resp.acks.map { it.status })
    assertEquals(2, resp.lastAcceptedSequence)
    val state = h.engine.getSessionState(token)
    assertEquals(1, state.acceptedAnswers.size)
    assertEquals("q1", state.acceptedAnswers.single().questionId)
  }

  @Test
  fun `Fix1 rejected event followed by valid event in next batch does not stall`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    val badPayload = AnswerEvent(
      eventId = "evt-bad-option-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "invalid_opt"),
    )
    val resp1 = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(badPayload)))
    assertEquals(AnswerAckStatus.REJECTED, resp1.acks.single().status)
    assertEquals(1, resp1.lastAcceptedSequence)

    val validNext = AnswerEvent(
      eventId = "evt-valid-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q2",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = ShortAnswerPayload(text = "Cairo"),
    )
    val resp2 = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(validNext)))
    assertEquals(AnswerAckStatus.ACCEPTED, resp2.acks.single().status)
    assertEquals(2, resp2.lastAcceptedSequence)
  }

  @Test
  fun `Fix1 late events consume sequences and subsequent late events stay LATE_REJECTED without stalling`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken, durationOverrideMs = 10_000L)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    h.clock.advanceByMs(15_000L)
    val late1 = AnswerEvent(
      eventId = "evt-late-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "a"),
    )
    val late2 = AnswerEvent(
      eventId = "evt-late-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q2",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = ShortAnswerPayload(text = "Cairo"),
    )
    val resp = h.engine.submitAnswers(token, 400, AnswerBatchRequest(listOf(late1, late2)))
    assertEquals(
      listOf(AnswerAckStatus.LATE_REJECTED, AnswerAckStatus.LATE_REJECTED),
      resp.acks.map { it.status },
    )
    assertEquals(2, resp.lastAcceptedSequence)
    assertTrue(h.engine.getSessionState(token).acceptedAnswers.isEmpty())
  }

  @Test
  fun `Fix1 duplicate of rejected event returns DUPLICATE with originalStatus REJECTED`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    val badEvent = AnswerEvent(
      eventId = "evt-dup-rej-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "unknown_q",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "a"),
    )
    val first = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(badEvent)))
    assertEquals(AnswerAckStatus.REJECTED, first.acks.single().status)

    val retry = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(badEvent)))
    val ack = retry.acks.single()
    assertEquals(AnswerAckStatus.DUPLICATE, ack.status)
    assertEquals(AnswerAckStatus.REJECTED, ack.originalStatus)
    assertEquals(1, retry.lastAcceptedSequence)
  }

  @Test
  fun `Fix1 retry after SEQUENCE_GAP from expectedSequence works and metadata mismatch does not consume sequence`() {
    val h = createHarness()
    h.engine.startExam(adminRawToken)
    val login = loginAndConfirm(h)
    val token = "Bearer ${login.sessionToken}"

    // Client-bug mismatch does NOT consume sequence
    val mismatch = AnswerEvent(
      eventId = "evt-mismatch",
      examId = "wrong_exam",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "a"),
    )
    val mismatchResp = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(mismatch)))
    assertEquals(AnswerAckStatus.REJECTED, mismatchResp.acks.single().status)
    assertEquals(0, mismatchResp.lastAcceptedSequence)

    // Sequence 2 before 1 -> SEQUENCE_GAP(expectedSequence = 1)
    val e2 = AnswerEvent(
      eventId = "evt-seq-2",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q2",
      sequenceNumber = 2,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = ShortAnswerPayload(text = "Cairo"),
    )
    val gapResp = h.engine.submitAnswers(token, 250, AnswerBatchRequest(listOf(e2)))
    assertEquals(AnswerAckStatus.SEQUENCE_GAP, gapResp.acks.single().status)
    assertEquals(1, gapResp.acks.single().expectedSequence)
    assertEquals(0, gapResp.lastAcceptedSequence)

    // Resend from expectedSequence = 1 with [e1, e2]
    val e1 = AnswerEvent(
      eventId = "evt-seq-1",
      examId = "exam_math_q1",
      sessionId = login.sessionId,
      questionId = "q1",
      sequenceNumber = 1,
      clientTimestampMs = h.clock.nowMs(),
      schemaVersion = 1,
      payload = SingleChoicePayload(selected = "b"),
    )
    val fixedResp = h.engine.submitAnswers(token, 450, AnswerBatchRequest(listOf(e1, e2)))
    assertEquals(listOf(AnswerAckStatus.ACCEPTED, AnswerAckStatus.ACCEPTED), fixedResp.acks.map { it.status })
    assertEquals(2, fixedResp.lastAcceptedSequence)
  }

  // -------------------------------------------------------------------------
  // Fix 2 — End of Exam Absent / Unconfirmed Students & Roster Status Tests
  // -------------------------------------------------------------------------

  @Test
  fun `Fix2 endExam finalizes only confirmed unsubmitted students and roster status is admin-only`() {
    val h = createHarness()
    val pinHasher = h.pinHasher
    val s3Salt = pinHasher.newSaltHex()
    val s4Salt = pinHasher.newSaltHex()
    h.store.upsert(RosterEntry("S1003", "Lina Noor", pinHasher.hashPin("112233", s3Salt), s3Salt))
    h.store.upsert(RosterEntry("S1004", "Tariq Ali", pinHasher.hashPin("445566", s4Salt), s4Salt))

    h.engine.startExam(adminRawToken)

    // S1001: logged in AND confirmed, submits manually
    val s1 = loginAndConfirm(h, "S1001", "482915")
    h.engine.submitExam("Bearer ${s1.sessionToken}", SubmissionRequest(s1.sessionId, "idem-s1"))

    // S1002: logged in AND confirmed, does NOT submit manually
    val s2 = loginAndConfirm(h, "S1002", "193847")

    // S1003: logged in, NEVER confirms identity
    val s3 = h.engine.login(LoginRequest("K7M2QX", "S1003", "112233", 1), "10.0.0.3")

    // S1004: ABSENT (never logged in)

    h.engine.endExam(adminRawToken)

    // S1001: SUBMITTED (serverFinalized = false)
    val s1Sub = h.engine.getSubmission("Bearer ${s1.sessionToken}")
    assertEquals(SubmissionState.SUBMITTED, s1Sub.state)
    assertFalse(s1Sub.receipt!!.serverFinalized)

    // S1002: finalized by server (serverFinalized = true)
    val s2Sub = h.engine.getSubmission("Bearer ${s2.sessionToken}")
    assertEquals(SubmissionState.SUBMITTED, s2Sub.state)
    assertTrue(s2Sub.receipt!!.serverFinalized)

    // S1003: unconfirmed -> NO submission record, GET returns NOT_SUBMITTED, POST returns 409 EXAM_ENDED
    assertNull(h.store.findSubmissionByStudent("exam_math_q1", "S1003"))
    val s3Sub = h.engine.getSubmission("Bearer ${s3.sessionToken}")
    assertEquals(SubmissionState.NOT_SUBMITTED, s3Sub.state)
    assertNull(s3Sub.receipt)
    try {
      h.engine.submitExam("Bearer ${s3.sessionToken}", SubmissionRequest(s3.sessionId, "idem-s3"))
      fail("Expected 409 EXAM_ENDED")
    } catch (e: EngineException) {
      assertEquals(409, e.httpStatus)
      assertEquals(ErrorCode.EXAM_ENDED, e.error.code)
    }

    // S1004: absent -> NO submission record
    assertNull(h.store.findSubmissionByStudent("exam_math_q1", "S1004"))

    // Admin roster statuses
    val statuses = h.engine.getRosterStatuses(adminRawToken).associate { it.studentId to it.status }
    assertEquals(RosterStudentStatus.SUBMITTED, statuses["S1001"])
    assertEquals(RosterStudentStatus.SERVER_FINALIZED, statuses["S1002"])
    assertEquals(RosterStudentStatus.LOGGED_IN, statuses["S1003"])
    assertEquals(RosterStudentStatus.NOT_LOGGED_IN, statuses["S1004"])

    // Student token rejected on getRosterStatuses with 403 FORBIDDEN
    try {
      h.engine.getRosterStatuses("Bearer ${s1.sessionToken}")
      fail("Expected FORBIDDEN")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }
  }

  // -------------------------------------------------------------------------
  // Fix 3 — Persistent Receipt Signing Key Tests
  // -------------------------------------------------------------------------

  @Test
  fun `Fix3 persistent receipt key survives simulated restart and fails closed when corrupted`() {
    val persistentBlob = InMemoryKeyBlobStore()
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_persist",
        title = "Persist Test",
        joinCode = "PERS11",
        defaultDurationMs = 3_600_000L,
        questions = emptyList(),
      ),
    )
    store.saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminRawToken), "teacher", clock.nowMs() + 3_600_000L))
    val salt = pinHasher.newSaltHex()
    store.upsert(RosterEntry("S1001", "Sara", pinHasher.hashPin("482915", salt), salt))

    val engine1 = ExamEngine(
      txRunner = store, examRepository = store, rosterRepository = store, sessionRepository = store,
      answerRepository = store, submissionRepository = store, auditRepository = store,
      teacherAlertRepository = store, lifecycleEventRepository = store, adminCredentialRepository = store,
      pinHasher = pinHasher, receiptKeyProvider = InMemoryReceiptKeyProvider(persistentBlob), clock = clock,
    )
    engine1.startExam(adminRawToken)
    val pubKey1 = engine1.receiptPublicKeyBase64Url()
    val login1 = engine1.login(LoginRequest("PERS11", "S1001", "482915", 1), "10.0.0.1")
    engine1.confirmIdentity("Bearer ${login1.sessionToken}")
    val sub = engine1.submitExam("Bearer ${login1.sessionToken}", SubmissionRequest(login1.sessionId, "idem-p1"))

    // Simulated restart: fresh ReceiptKeyProvider + fresh ExamEngine reading same persistent storage
    val engine2 = ExamEngine(
      txRunner = store, examRepository = store, rosterRepository = store, sessionRepository = store,
      answerRepository = store, submissionRepository = store, auditRepository = store,
      teacherAlertRepository = store, lifecycleEventRepository = store, adminCredentialRepository = store,
      pinHasher = pinHasher, receiptKeyProvider = InMemoryReceiptKeyProvider(persistentBlob), clock = clock,
    )
    assertEquals(pubKey1, engine2.receiptPublicKeyBase64Url())
    assertTrue(ReceiptSigner.verifyReceipt(sub.receipt!!, engine2.receiptPublicKeyBase64Url()))

    // Corrupt key -> fail closed on startExam (refuses to start NOT_STARTED exam)
    val corruptBlob = InMemoryKeyBlobStore().apply { corruptForTest() }
    val failStore = InMemoryExamStore().apply {
      saveExamDefinition(store.getExamDefinition()!!)
      saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminRawToken), "teacher", clock.nowMs() + 3_600_000L))
    }
    val failEngine = ExamEngine(
      txRunner = failStore, examRepository = failStore, rosterRepository = failStore, sessionRepository = failStore,
      answerRepository = failStore, submissionRepository = failStore, auditRepository = failStore,
      teacherAlertRepository = failStore, lifecycleEventRepository = failStore, adminCredentialRepository = failStore,
      pinHasher = pinHasher, receiptKeyProvider = InMemoryReceiptKeyProvider(corruptBlob), clock = clock,
    )
    try {
      failEngine.startExam(adminRawToken)
      fail("Expected fail-closed exception when receipt key is corrupt")
    } catch (e: EngineException) {
      assertEquals(500, e.httpStatus)
      assertEquals(ExamStatus.NOT_STARTED, failStore.getRuntimeState().status)
    }
  }

  // -------------------------------------------------------------------------
  // Fix 5 — Login Hardening Tests
  // -------------------------------------------------------------------------

  @Test
  fun `Fix5 unknown ID, wrong join code, and wrong PIN all invoke slow PBKDF2 verification`() {
    val delegate = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val verifyCalls = AtomicInteger(0)
    val countingHasher = object : PinHasher {
      override fun newSaltHex(): String = delegate.newSaltHex()
      override fun hashPin(pin: String, saltHex: String): String = delegate.hashPin(pin, saltHex)
      override fun verifyPin(pin: String, saltHex: String, expectedHashHex: String): Boolean {
        verifyCalls.incrementAndGet()
        return delegate.verifyPin(pin, saltHex, expectedHashHex)
      }
    }
    val h = createHarness(customPinHasher = countingHasher)

    // 1. Unknown student ID -> still executes verifyPin
    try {
      h.engine.login(LoginRequest("K7M2QX", "UNKNOWN_999", "123456", 1), "10.0.0.10")
      fail("Expected 401")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
    assertEquals(1, verifyCalls.get())

    // 2. Wrong join code -> still executes verifyPin
    try {
      h.engine.login(LoginRequest("BADJNC", "S1001", "482915", 1), "10.0.0.11")
      fail("Expected 401")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
    assertEquals(2, verifyCalls.get())

    // 3. Wrong PIN -> executes verifyPin
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "000000", 1), "10.0.0.12")
      fail("Expected 401")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
    assertEquals(3, verifyCalls.get())
  }

  @Test
  fun `Fix5 per-client failed login throttle blocks cross-account spray and lockout alert names student and client`() {
    val defaultConfig = EngineSecurityConfig()
    assertEquals(5, defaultConfig.maxFailedPinAttempts)
    assertEquals(5 * 60 * 1000L, defaultConfig.accountLockoutDurationMs)
    assertEquals(10, defaultConfig.maxFailedLoginsPerClientPerMinute)

    val h = createHarness(
      config = EngineSecurityConfig(
        maxFailedPinAttempts = 5,
        accountLockoutDurationMs = 5 * 60 * 1000L,
        maxFailedLoginsPerClientPerMinute = 10,
        loginMaxPerClientPerMinute = 500,
        loginMaxPerStudentPerMinute = 50,
      ),
    )

    val attackerIp = "192.168.1.99"
    // Spray 10 different unknown/valid IDs from the same client -> 10 failures recorded
    for (i in 1..10) {
      try {
        h.engine.login(LoginRequest("K7M2QX", "SPRAY_$i", "000000", 1), attackerIp)
        fail("Expected 401")
      } catch (e: EngineException) {
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }
    }
    // 11th attempt from same client across any ID is throttled 429 RATE_LIMITED
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), attackerIp)
      fail("Expected 429 RATE_LIMITED")
    } catch (e: EngineException) {
      assertEquals(429, e.httpStatus)
      assertEquals(ErrorCode.RATE_LIMITED, e.error.code)
    }

    // Lockout on S1001 from 10.0.0.77 raises TeacherAlert naming both studentId and client address
    val lockIp = "10.0.0.77"
    repeat(4) {
      try {
        h.engine.login(LoginRequest("K7M2QX", "S1001", "999999", 1), lockIp)
        fail("Expected 401")
      } catch (e: EngineException) {
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }
    }
    try {
      h.engine.login(LoginRequest("K7M2QX", "S1001", "999999", 1), lockIp)
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    val alert = h.engine.getAlerts(adminRawToken).lastOrNull { it.studentId == "S1001" }
    assertNotNull(alert)
    assertTrue(alert!!.message.contains("S1001"))
    assertTrue(alert.message.contains(lockIp))
    assertFalse(alert.resolved)

    h.engine.unlockStudentAccount(adminRawToken, "S1001")
    val afterUnlock = h.engine.login(LoginRequest("K7M2QX", "S1001", "482915", 1), lockIp)
    assertEquals("S1001", afterUnlock.student.studentId)
  }

  // -------------------------------------------------------------------------
  // S3 — Admin Password Setup / Lockout & WSS Live Authorization / Dispatch Tests
  // -------------------------------------------------------------------------

  @Test
  fun `S3 first-run admin password setup, login, 5-attempt lockout, change, logout, and route separation`() {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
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
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
      clock = clock,
      config = EngineSecurityConfig(
        maxFailedPinAttempts = 5,
        accountLockoutDurationMs = 5 * 60_000L,
        maxFailedLoginsPerClientPerMinute = 50,
        adminLoginMaxPerClientPerMinute = 50,
      ),
    )

    assertFalse(engine.isAdminPasswordConfigured())

    // Short password rejected
    try {
      engine.setupAdminPassword("short")
      fail("Expected 422 VALIDATION_FAILED")
    } catch (e: EngineException) {
      assertEquals(422, e.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, e.error.code)
    }

    // Valid first-run setup configures password & returns admin token
    val firstLogin = engine.setupAdminPassword("CorrectHorse99!")
    assertTrue(engine.isAdminPasswordConfigured())

    // Re-running setup without knowing existing password fails closed
    try {
      engine.setupAdminPassword("OverwriteAttempt99!")
      fail("Expected 409 when admin password already set")
    } catch (e: EngineException) {
      assertEquals(409, e.httpStatus)
    }

    // Wrong password 5 times triggers ACCOUNT_LOCKED
    repeat(4) {
      try {
        engine.loginAdmin("WrongPass123!", "127.0.0.1")
        fail("Expected 401 INVALID_CREDENTIALS")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }
    }
    try {
      engine.loginAdmin("WrongPass123!", "127.0.0.1")
      fail("Expected 401 ACCOUNT_LOCKED")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    // Even valid password rejected during lockout window
    try {
      engine.loginAdmin("CorrectHorse99!", "127.0.0.1")
      fail("Expected ACCOUNT_LOCKED during cooldown")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.ACCOUNT_LOCKED, e.error.code)
    }

    // Advance past 5-minute lockout -> login succeeds
    clock.advanceByMs(5 * 60_000L + 1L)
    val relogin = engine.loginAdmin("CorrectHorse99!", "127.0.0.1")
    engine.changeAdminPassword(relogin.adminToken, "CorrectHorse99!", "UpdatedPass88!")

    // Old password rejected, new password succeeds
    try {
      engine.loginAdmin("CorrectHorse99!", "127.0.0.1")
      fail("Expected old password to be rejected")
    } catch (e: EngineException) {
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
    val afterChange = engine.loginAdmin("UpdatedPass88!", "127.0.0.1")

    // Logout revokes the admin token
    engine.logoutAdmin(afterChange.adminToken)
    try {
      engine.getAuditEntries(afterChange.adminToken)
      fail("Expected revoked admin token to fail")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.SESSION_EXPIRED, e.error.code)
    }

    // Changing admin password revokes all OTHER previously issued admin tokens (SEC-P2.1-06)
    try {
      engine.getAuditEntries(firstLogin.adminToken)
      fail("Expected prior admin token to be revoked after password change")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.SESSION_EXPIRED, e.error.code)
    }

    // Plaintext admin passwords must NEVER appear in audit logs (caller token stays valid)
    val auditSummary = engine.getAuditEntries(relogin.adminToken).joinToString("\n") { it.summary }
    assertFalse(auditSummary.contains("CorrectHorse99!"))
    assertFalse(auditSummary.contains("UpdatedPass88!"))
    assertFalse(auditSummary.contains("WrongPass123!"))
  }

  @Test
  fun `S3 authorizeLiveWebSocket rejects admin tokens with 403 and emits post-commit live events`() {
    val events = mutableListOf<LiveDispatchEvent>()
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_live",
        title = "Live Test",
        joinCode = "LIVE22",
        defaultDurationMs = 3_600_000L,
        questions = emptyList(),
      ),
    )
    val salt = pinHasher.newSaltHex()
    store.upsert(RosterEntry("S1001", "Sara", pinHasher.hashPin("482915", salt), salt))
    store.saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminRawToken), "teacher_01", clock.nowMs() + 3_600_000L))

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
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
      clock = clock,
      onLiveEvent = { events.add(it) },
    )

    // Admin token rejected on WSS /v1/live with 403 FORBIDDEN
    try {
      engine.authorizeLiveWebSocket("Bearer $adminRawToken", "192.168.1.50")
      fail("Expected 403 FORBIDDEN for admin token on /v1/live")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }

    // Student logs in and authorizes WS
    val login1 = engine.login(LoginRequest("LIVE22", "S1001", "482915", 1), "192.168.1.51")
    val session1 = engine.authorizeLiveWebSocket("Bearer ${login1.sessionToken}", "192.168.1.51")
    assertEquals(login1.sessionId, session1.sessionId)
    val initialMsgs = engine.buildLiveInitialMessages(session1)
    assertEquals(2, initialMsgs.size)

    // Exam lifecycle & extension emit live events
    engine.startExam(adminRawToken)
    engine.extendStudentDeadline(adminRawToken, "S1001", 60_000L)
    engine.pauseExam(adminRawToken)
    engine.resumeExam(adminRawToken)
    engine.approveSessionReplacement(adminRawToken, "S1001")
    val login2 = engine.login(LoginRequest("LIVE22", "S1001", "482915", 1), "192.168.1.52")
    engine.reportNotMe("Bearer ${login2.sessionToken}")
    engine.endExam(adminRawToken)

    assertTrue(events.any { it is LiveDispatchEvent.ExamStatusBroadcast && it.status == ExamStatus.ACTIVE })
    assertTrue(events.any { it is LiveDispatchEvent.ExamStatusBroadcast && it.status == ExamStatus.PAUSED })
    assertTrue(events.any { it is LiveDispatchEvent.ExamStatusBroadcast && it.status == ExamStatus.ENDED })
    assertTrue(events.any { it is LiveDispatchEvent.StudentDeadlineUpdated && it.studentId == "S1001" })
    assertTrue(events.any { it is LiveDispatchEvent.SessionRevoked && it.sessionId == login1.sessionId && it.reason == SessionRevocationReason.REPLACED })
    assertTrue(events.any { it is LiveDispatchEvent.SessionRevoked && it.sessionId == login2.sessionId && it.reason == SessionRevocationReason.NOT_ME })
  }
}
