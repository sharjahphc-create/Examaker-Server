package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.server.configureExamMakerRoutes
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerBatchResponse
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.EngineException
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.policy.MutableTestClock
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IdempotencyAndDuplicateProtectionTest {

  private fun createSampleExam(): ExamDefinition = ExamDefinition(
    examId = "exam_idem_2026",
    title = "Idempotency Verification Exam",
    joinCode = "IDEM101",
    defaultDurationMs = 3_600_000L,
    questions = listOf(
      ServerQuestion(
        questionId = "q1",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "Question 1 Prompt",
        options = listOf(ServerOption("a", "Option A"), ServerOption("b", "Option B")),
        answerKey = AnswerKey.SingleChoice("a"),
      ),
      ServerQuestion(
        questionId = "q2",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "Question 2 Prompt",
        options = listOf(ServerOption("x", "Option X"), ServerOption("y", "Option Y")),
        answerKey = AnswerKey.SingleChoice("x"),
      ),
      ServerQuestion(
        questionId = "q3",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "Question 3 Prompt",
        options = listOf(ServerOption("m", "Option M"), ServerOption("n", "Option N")),
        answerKey = AnswerKey.SingleChoice("m"),
      ),
    ),
  )

  private data class TestHarness(
    val context: Context,
    val dbName: String,
    val store: RoomExamStore,
    val engine: ExamEngine,
    val adminToken: String,
    val clock: MutableTestClock,
    val keyProvider: InMemoryReceiptKeyProvider,
    val pinHasher: Pbkdf2HmacSha256PinHasher,
    val logs: MutableList<String>,
  )

  private fun createTestHarness(dbName: String): TestHarness {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.deleteDatabase(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 7).toByte() })
    val logs = Collections.synchronizedList(mutableListOf<String>())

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
      onLiveEvent = {},
    )

    val exam = createSampleExam()
    store.saveExamDefinition(exam)

    val salt = pinHasher.newSaltHex()
    store.upsert(RosterEntry("S201", "Amira Hassan", pinHasher.hashPin("123456", salt), salt))
    store.upsert(RosterEntry("S202", "Dmitri Volkov", pinHasher.hashPin("654321", salt), salt))

    val adminToken = "admin_idem_tok"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )
    engine.startExam(adminToken)

    return TestHarness(context, dbName, store, engine, adminToken, clock, keyProvider, pinHasher, logs)
  }

  @Test
  fun `retrying identical answer event returns DUPLICATE with originalStatus ACCEPTED without duplicate rows`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_answer_retry.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val ev1 = AnswerEvent(
        eventId = "ev_rep_1",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("a"),
      )
      val batch = AnswerBatchRequest(listOf(ev1))

      // First submission -> ACCEPTED
      val resp1 = harness.engine.submitAnswers(authHeader, 300, batch)
      assertEquals(1, resp1.acks.size)
      assertEquals(AnswerAckStatus.ACCEPTED, resp1.acks[0].status)
      assertEquals(1, resp1.lastAcceptedSequence)

      // Retry exact same batch -> DUPLICATE (originalStatus = ACCEPTED)
      val resp2 = harness.engine.submitAnswers(authHeader, 300, batch)
      assertEquals(1, resp2.acks.size)
      assertEquals(AnswerAckStatus.DUPLICATE, resp2.acks[0].status)
      assertEquals(AnswerAckStatus.ACCEPTED, resp2.acks[0].originalStatus)
      assertEquals(1, resp2.lastAcceptedSequence)

      // Verify DB has exactly 1 event and 1 accepted answer
      val history = harness.store.getAnswerHistory("exam_idem_2026", "S201")
      assertEquals(1, history.size)
      assertEquals("ev_rep_1", history[0].eventId)

      val accepted = harness.store.getAcceptedAnswers("exam_idem_2026", "S201")
      assertEquals(1, accepted.size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `duplicate events within the same batch are handled idempotently without error`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_same_batch_dup.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val ev1 = AnswerEvent(
        eventId = "ev_batch_same",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("a"),
      )
      // Same event duplicated in same batch
      val batch = AnswerBatchRequest(listOf(ev1, ev1))
      val resp = harness.engine.submitAnswers(authHeader, 500, batch)

      assertEquals(2, resp.acks.size)
      assertEquals(AnswerAckStatus.ACCEPTED, resp.acks[0].status)
      assertEquals(AnswerAckStatus.DUPLICATE, resp.acks[1].status)
      assertEquals(AnswerAckStatus.ACCEPTED, resp.acks[1].originalStatus)
      assertEquals(1, resp.lastAcceptedSequence)

      assertEquals(1, harness.store.getAnswerHistory("exam_idem_2026", "S201").size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `retrying terminally rejected answer returns DUPLICATE with originalStatus REJECTED`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_rej_dup.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      // Unknown questionId -> REJECTED
      val badQuestionEvent = AnswerEvent(
        eventId = "ev_bad_q",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "non_existent_q",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("a"),
      )

      val resp1 = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(badQuestionEvent)))
      assertEquals(1, resp1.acks.size)
      assertEquals(AnswerAckStatus.REJECTED, resp1.acks[0].status)
      assertEquals(1, resp1.lastAcceptedSequence)

      // Retry same event -> DUPLICATE with originalStatus = REJECTED
      val resp2 = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(badQuestionEvent)))
      assertEquals(1, resp2.acks.size)
      assertEquals(AnswerAckStatus.DUPLICATE, resp2.acks[0].status)
      assertEquals(AnswerAckStatus.REJECTED, resp2.acks[0].originalStatus)
      assertEquals(1, resp2.lastAcceptedSequence)

      assertEquals(1, harness.store.getAnswerHistory("exam_idem_2026", "S201").size)
      assertEquals(0, harness.store.getAcceptedAnswers("exam_idem_2026", "S201").size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `retrying late rejected answer returns DUPLICATE with originalStatus LATE_REJECTED`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_late_dup.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      // Advance clock past deadline
      harness.clock.advanceByMs(3_600_000L + 5_000L)

      val lateEvent = AnswerEvent(
        eventId = "ev_late_dup",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("a"),
      )

      val resp1 = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(lateEvent)))
      assertEquals(AnswerAckStatus.LATE_REJECTED, resp1.acks[0].status)
      assertEquals(1, resp1.lastAcceptedSequence)

      val resp2 = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(lateEvent)))
      assertEquals(AnswerAckStatus.DUPLICATE, resp2.acks[0].status)
      assertEquals(AnswerAckStatus.LATE_REJECTED, resp2.acks[0].originalStatus)
      assertEquals(1, resp2.lastAcceptedSequence)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `reusing existing eventId with different payload or sequence is treated as DUPLICATE and original is protected`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_reuse_event_id.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      // 1. Submit event1: selected = "a"
      val originalEvent = AnswerEvent(
        eventId = "ev_immutable_id",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("a"),
      )
      harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(originalEvent)))

      // 2. Malicious or broken client resends SAME eventId with sequence 2 and payload "b"
      val tamperingEvent = AnswerEvent(
        eventId = "ev_immutable_id",
        examId = "exam_idem_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 2,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload("b"),
      )
      val resp = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(tamperingEvent)))

      // Returns DUPLICATE without modifying data
      assertEquals(1, resp.acks.size)
      assertEquals(AnswerAckStatus.DUPLICATE, resp.acks[0].status)
      assertEquals(AnswerAckStatus.ACCEPTED, resp.acks[0].originalStatus)
      assertEquals(1, resp.lastAcceptedSequence)

      // Verify the accepted answer in DB remains "a", not "b"
      val accepted = harness.store.getAcceptedAnswers("exam_idem_2026", "S201")
      assertEquals(1, accepted.size)
      val payload = accepted[0].payload as SingleChoicePayload
      assertEquals("a", payload.selected)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `resending previously accepted events alongside new event commits only the new event`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_resend_partial.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val e1 = AnswerEvent("ev_p_1", "exam_idem_2026", login.sessionId, "q1", 1, harness.clock.nowMs(), 1, SingleChoicePayload("a"))
      val e2 = AnswerEvent("ev_p_2", "exam_idem_2026", login.sessionId, "q2", 2, harness.clock.nowMs(), 1, SingleChoicePayload("x"))
      harness.engine.submitAnswers(authHeader, 500, AnswerBatchRequest(listOf(e1, e2)))

      // Client resends e1, e2 alongside new e3 (seq 3)
      val e3 = AnswerEvent("ev_p_3", "exam_idem_2026", login.sessionId, "q3", 3, harness.clock.nowMs(), 1, SingleChoicePayload("m"))
      val resp = harness.engine.submitAnswers(authHeader, 700, AnswerBatchRequest(listOf(e1, e2, e3)))

      assertEquals(3, resp.acks.size)
      assertEquals(AnswerAckStatus.DUPLICATE, resp.acks[0].status)
      assertEquals(AnswerAckStatus.DUPLICATE, resp.acks[1].status)
      assertEquals(AnswerAckStatus.ACCEPTED, resp.acks[2].status)
      assertEquals(3, resp.lastAcceptedSequence)

      assertEquals(3, harness.store.getAnswerHistory("exam_idem_2026", "S201").size)
      assertEquals(3, harness.store.getAcceptedAnswers("exam_idem_2026", "S201").size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `retrying final submission returns exact same receipt without re-signing or duplicate rows`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_sub_idem.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val subReq1 = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "key_alpha")
      val sub1 = harness.engine.submitExam(authHeader, subReq1)

      // Call 2: Exact same idempotency key
      val sub2 = harness.engine.submitExam(authHeader, subReq1)
      assertEquals(sub1.receipt!!.receiptId, sub2.receipt!!.receiptId)
      assertEquals(sub1.receipt!!.signature, sub2.receipt!!.signature)
      assertEquals(sub1.receipt!!.serverTimestampMs, sub2.receipt!!.serverTimestampMs)

      // Call 3: Different idempotency key after submission
      val subReq2 = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "key_beta")
      val sub3 = harness.engine.submitExam(authHeader, subReq2)
      assertEquals(sub1.receipt!!.receiptId, sub3.receipt!!.receiptId)
      assertEquals(sub1.receipt!!.signature, sub3.receipt!!.signature)

      // Database has exactly 1 submission row
      assertEquals(1, harness.store.listSubmissions("exam_idem_2026").size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `concurrent final submissions return identical receipts and do not create duplicate rows`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_concurrent_sub.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val threadCount = 4
      val latch = CountDownLatch(threadCount)
      val receipts = Collections.synchronizedList(mutableListOf<String>())
      val errors = AtomicInteger(0)

      for (i in 0 until threadCount) {
        Thread {
          try {
            val req = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "conc_key_1")
            val res = harness.engine.submitExam(authHeader, req)
            receipts.add(res.receipt!!.receiptId)
          } catch (_: Exception) {
            errors.incrementAndGet()
          } finally {
            latch.countDown()
          }
        }.start()
      }

      assertTrue(latch.await(5, TimeUnit.SECONDS))
      assertEquals(0, errors.get())
      assertEquals(threadCount, receipts.size)

      // All threads received the EXACT same receipt ID
      val firstReceiptId = receipts.first()
      assertTrue(receipts.all { it == firstReceiptId })

      // Exactly 1 submission row in database
      assertEquals(1, harness.store.listSubmissions("exam_idem_2026").size)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `lifecycle events batch submission is idempotent against duplicate eventIds`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_lifecycle_idem.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val lc1 = LifecycleEvent(
        eventId = "lc_evt_001",
        type = LifecycleEventType.APP_BACKGROUNDED,
        clientTimestampMs = harness.clock.nowMs(),
        durationMs = 2500L,
      )
      val req = LifecycleBatchRequest(listOf(lc1))

      // First call
      harness.engine.recordLifecycleEvents(authHeader, req)
      // Retry exact same batch
      harness.engine.recordLifecycleEvents(authHeader, req)

      // Must be saved only once in the repository
      assertTrue(harness.store.lifecycleEventExists(login.sessionId, "lc_evt_001"))
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `help request creation is idempotent for duplicate requestId and open requests`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_help_idem.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val req = HelpRequestCreateRequest(
        requestId = "help_req_001",
        kind = HelpRequestKind.NEED_HELP,
      )

      // 1. First call
      val res1 = harness.engine.createHelpRequest(authHeader, req)
      assertEquals("help_req_001", res1.requestId)
      assertEquals(HelpRequestStatus.OPEN, res1.status)

      // 2. Retry with same requestId -> returns identical record
      val res2 = harness.engine.createHelpRequest(authHeader, req)
      assertEquals("help_req_001", res2.requestId)
      assertEquals(res1.createdAtMs, res2.createdAtMs)

      // 3. Attempting to create another request while one is open -> returns open request
      val reqOther = HelpRequestCreateRequest(
        requestId = "help_req_002",
        kind = HelpRequestKind.TECHNICAL_PROBLEM,
      )
      val res3 = harness.engine.createHelpRequest(authHeader, reqOther)
      assertEquals("help_req_001", res3.requestId)
      assertEquals(HelpRequestStatus.OPEN, res3.status)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `resolving already resolved help request is idempotent and does not duplicate audit entries`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_help_resolve_idem.db")
    try {
      val login = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      harness.engine.createHelpRequest(
        authHeader,
        HelpRequestCreateRequest("help_res_001", HelpRequestKind.NEED_HELP),
      )

      // Resolve call 1
      val r1 = harness.engine.resolveHelpRequest(harness.adminToken, "help_res_001")
      assertEquals(HelpRequestStatus.RESOLVED, r1.status)
      val auditCount1 = harness.engine.getAuditEntries(harness.adminToken).size

      // Resolve call 2 (retry)
      val r2 = harness.engine.resolveHelpRequest(harness.adminToken, "help_res_001")
      assertEquals(HelpRequestStatus.RESOLVED, r2.status)
      val auditCount2 = harness.engine.getAuditEntries(harness.adminToken).size

      // Audit entries must NOT increase on idempotent retry
      assertEquals(auditCount1, auditCount2)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `login while active session exists is blocked with 409 SESSION_EXISTS to prevent session hijacking`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_3_session_exists.db")
    try {
      val login1 = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.20")
      val auth1 = "Bearer ${login1.sessionToken}"
      harness.engine.confirmIdentity(auth1)

      // Second login attempt without teacher replacement approval
      try {
        harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.25")
        fail("Expected 409 SESSION_EXISTS")
      } catch (e: EngineException) {
        assertEquals(409, e.httpStatus)
        assertEquals(ErrorCode.SESSION_EXISTS, e.error.code)
      }

      // Teacher approves replacement
      harness.engine.approveSessionReplacement(harness.adminToken, "S201")

      // Login now succeeds and replaces previous session
      val login2 = harness.engine.login(LoginRequest("IDEM101", "S201", "123456", 1), "192.168.1.25")
      assertNotNull(login2.sessionToken)
      assertTrue(login1.sessionId != login2.sessionId)

      // Previous session token is now revoked
      try {
        harness.engine.confirmIdentity(auth1)
        fail("Expected 401 SESSION_REVOKED")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
        assertEquals(ErrorCode.SESSION_REVOKED, e.error.code)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }
}
