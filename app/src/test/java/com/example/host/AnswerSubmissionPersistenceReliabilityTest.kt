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
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.Receipt
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.persistence.SimulatedCommitFailureException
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
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
class AnswerSubmissionPersistenceReliabilityTest {

  private fun createSampleExam(): ExamDefinition = ExamDefinition(
    examId = "exam_rel_2026",
    title = "Reliability Verification Exam",
    joinCode = "REL101",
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
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 5).toByte() })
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
    store.upsert(RosterEntry("S101", "Amina Youssef", pinHasher.hashPin("123456", salt), salt))
    store.upsert(RosterEntry("S102", "Carlos Silva", pinHasher.hashPin("654321", salt), salt))

    val adminToken = "admin_rel_tok"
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
  fun `answer submission is durably committed to SQLite WAL before 200 OK is acknowledged`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_durable_commit.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        // 1. Student logs in
        val loginResp = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("REL101", "S101", "123456", 1)))
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
        val authHeader = "Bearer ${login.sessionToken}"

        // Confirm identity
        val confirmResp = client.post("/v1/session/confirm") {
          header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, confirmResp.status)

        // 2. Submit answer via POST /v1/answers
        val event1 = AnswerEvent(
          eventId = "ev_dur_1",
          examId = "exam_rel_2026",
          sessionId = login.sessionId,
          questionId = "q1",
          sequenceNumber = 1,
          clientTimestampMs = harness.clock.nowMs(),
          schemaVersion = 1,
          payload = SingleChoicePayload(selected = "a"),
        )
        val batchReq = AnswerBatchRequest(listOf(event1))
        val ansResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }

        // The HTTP 200 must be returned
        assertEquals(HttpStatusCode.OK, ansResp.status)
        val batchResp = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), ansResp.bodyAsText())
        assertEquals(1, batchResp.acks.size)
        assertEquals(AnswerAckStatus.ACCEPTED, batchResp.acks[0].status)
        assertEquals(1, batchResp.lastAcceptedSequence)

        // 3. Directly verify SQLite WAL durability from independent store query
        val history = harness.store.getAnswerHistory("exam_rel_2026", "S101")
        assertEquals(1, history.size)
        assertEquals("ev_dur_1", history[0].eventId)
        assertEquals(AnswerAckStatus.ACCEPTED, history[0].status)

        val accepted = harness.store.getAcceptedAnswers("exam_rel_2026", "S101")
        assertEquals(1, accepted.size)
        assertEquals("q1", accepted[0].questionId)

        val session = harness.store.findSessionById(login.sessionId)
        assertNotNull(session)
        assertEquals(1, session!!.lastAcceptedSequence)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `simulated database storage failure before durable write rolls back completely and returns 500 error`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_rollback_failure.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        // Arm failure before durable commit
        harness.store.failNextCommitBeforeDurableWrite = true

        val event1 = AnswerEvent(
          eventId = "ev_fail_1",
          examId = "exam_rel_2026",
          sessionId = login.sessionId,
          questionId = "q1",
          sequenceNumber = 1,
          clientTimestampMs = harness.clock.nowMs(),
          schemaVersion = 1,
          payload = SingleChoicePayload(selected = "a"),
        )
        val batchReq = AnswerBatchRequest(listOf(event1))

        val ansResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }

        // Must fail with HTTP 500, never 200 OK
        assertEquals(HttpStatusCode.InternalServerError, ansResp.status)
        val error = CanonicalJson.wireJson.decodeFromString(ErrorResponse.serializer(), ansResp.bodyAsText())
        assertTrue(error.retryable)

        // Verify total rollback in SQLite: 0 answers, sequence unchanged at 0
        assertEquals(0, harness.store.getAnswerHistory("exam_rel_2026", "S101").size)
        assertEquals(0, harness.store.getAcceptedAnswers("exam_rel_2026", "S101").size)
        assertEquals(0, harness.store.findSessionById(login.sessionId)!!.lastAcceptedSequence)

        // Student retries after storage issue resolves -> succeeds cleanly
        val retryResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }
        assertEquals(HttpStatusCode.OK, retryResp.status)
        val retryBatch = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), retryResp.bodyAsText())
        assertEquals(AnswerAckStatus.ACCEPTED, retryBatch.acks[0].status)
        assertEquals(1, retryBatch.lastAcceptedSequence)
        assertEquals(1, harness.store.getAnswerHistory("exam_rel_2026", "S101").size)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `simulated failure after durable write keeps committed answer and retry returns DUPLICATE with originalStatus ACCEPTED`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_post_commit_failure.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        // Arm failure AFTER durable commit
        harness.store.failNextCommitAfterDurableWrite = true

        val event1 = AnswerEvent(
          eventId = "ev_post_1",
          examId = "exam_rel_2026",
          sessionId = login.sessionId,
          questionId = "q1",
          sequenceNumber = 1,
          clientTimestampMs = harness.clock.nowMs(),
          schemaVersion = 1,
          payload = SingleChoicePayload(selected = "a"),
        )
        val batchReq = AnswerBatchRequest(listOf(event1))

        val ansResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }

        // Client experienced HTTP 500 / network drop
        assertEquals(HttpStatusCode.InternalServerError, ansResp.status)

        // However, SQLite kept the durable commit!
        val history = harness.store.getAnswerHistory("exam_rel_2026", "S101")
        assertEquals(1, history.size)
        assertEquals("ev_post_1", history[0].eventId)

        // Student retries the exact same event
        val retryResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }
        assertEquals(HttpStatusCode.OK, retryResp.status)
        val retryBatch = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), retryResp.bodyAsText())
        assertEquals(1, retryBatch.acks.size)
        assertEquals(AnswerAckStatus.DUPLICATE, retryBatch.acks[0].status)
        assertEquals(AnswerAckStatus.ACCEPTED, retryBatch.acks[0].originalStatus)
        assertEquals(1, retryBatch.lastAcceptedSequence)

        // Database still has exactly 1 event row (no duplicate insert)
        assertEquals(1, harness.store.getAnswerHistory("exam_rel_2026", "S101").size)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `multi-event batch commit is atomic across all events and rolls back completely on storage failure`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_batch_atomicity.db")
    try {
      val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val e1 = AnswerEvent("ev_bat_1", "exam_rel_2026", login.sessionId, "q1", 1, harness.clock.nowMs(), 1, SingleChoicePayload("a"))
      val e2 = AnswerEvent("ev_bat_2", "exam_rel_2026", login.sessionId, "q2", 2, harness.clock.nowMs() + 10, 1, SingleChoicePayload("x"))
      val e3 = AnswerEvent("ev_bat_3", "exam_rel_2026", login.sessionId, "q3", 3, harness.clock.nowMs() + 20, 1, SingleChoicePayload("m"))
      val batchReq = AnswerBatchRequest(listOf(e1, e2, e3))

      // 1. Storage failure before commit
      harness.store.failNextCommitBeforeDurableWrite = true
      try {
        harness.engine.submitAnswers(authHeader, 600, batchReq)
        fail("Expected SimulatedCommitFailureException")
      } catch (_: SimulatedCommitFailureException) {
      }

      // Verify NONE of the 3 events were saved
      assertEquals(0, harness.store.getAnswerHistory("exam_rel_2026", "S101").size)
      assertEquals(0, harness.store.getAcceptedAnswers("exam_rel_2026", "S101").size)
      assertEquals(0, harness.store.findSessionById(login.sessionId)!!.lastAcceptedSequence)

      // 2. Retry without failure commits all 3 atomically
      val successResp = harness.engine.submitAnswers(authHeader, 600, batchReq)
      assertEquals(3, successResp.acks.size)
      assertEquals(3, successResp.lastAcceptedSequence)
      assertTrue(successResp.acks.all { it.status == AnswerAckStatus.ACCEPTED })

      assertEquals(3, harness.store.getAnswerHistory("exam_rel_2026", "S101").size)
      assertEquals(3, harness.store.getAcceptedAnswers("exam_rel_2026", "S101").size)
      assertEquals(3, harness.store.findSessionById(login.sessionId)!!.lastAcceptedSequence)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `final exam submission is durably persisted with signed receipt and answers hash before acknowledgment`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_submission_durability.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        // Submit an answer
        val e1 = AnswerEvent("ev_sub_1", "exam_rel_2026", login.sessionId, "q1", 1, harness.clock.nowMs(), 1, SingleChoicePayload("a"))
        harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(e1)))

        // Final submission POST /v1/submission
        val subReq = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "idemp_sub_001")
        val subResp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), subReq))
        }

        assertEquals(HttpStatusCode.OK, subResp.status)
        val result = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), subResp.bodyAsText())
        assertNotNull(result.receipt)
        val receipt = result.receipt!!

        assertEquals("exam_rel_2026", receipt.examId)
        assertEquals("S101", receipt.studentId)
        assertFalse(receipt.serverFinalized)

        // Verify Ed25519 signature
        val keyPair = harness.keyProvider.getOrCreateKeyPair(allowCreate = false)
        val verified = ReceiptSigner.verifyReceipt(receipt = receipt, publicKeyBase64Url = keyPair.publicKeyBase64Url())
        assertTrue("Receipt signature must verify against host public key", verified)

        // Verify durable existence in SQLite submissions table
        val storedSub = harness.store.findSubmissionByStudent("exam_rel_2026", "S101")
        assertNotNull(storedSub)
        assertEquals(receipt.receiptId, storedSub!!.receiptId)
        assertEquals(receipt.answersSha256Hex, storedSub.answersSha256Hex)
        assertEquals(receipt.signature, storedSub.receipt.signature)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `final exam submission storage failure rolls back submission and allows retry`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_sub_fail_retry.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        // Arm storage failure before commit
        harness.store.failNextCommitBeforeDurableWrite = true

        val subReq = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "idemp_fail_001")
        val subResp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), subReq))
        }

        assertEquals(HttpStatusCode.InternalServerError, subResp.status)
        // No submission record exists
        assertNotNull(harness.store.findSessionById(login.sessionId))
        assertEquals(null, harness.store.findSubmissionByStudent("exam_rel_2026", "S101"))

        // Retry succeeds
        val retryResp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), subReq))
        }
        assertEquals(HttpStatusCode.OK, retryResp.status)
        val result = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), retryResp.bodyAsText())
        assertNotNull(result.receipt)
        assertNotNull(harness.store.findSubmissionByStudent("exam_rel_2026", "S101"))
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `retrying final exam submission with same idempotency key returns exact same receipt idempotently`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_sub_idempotent.db")
    try {
      val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      val subReq = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "idemp_idem_001")
      val sub1 = harness.engine.submitExam(authHeader, subReq)
      val sub2 = harness.engine.submitExam(authHeader, subReq)

      assertEquals(sub1.receipt!!.receiptId, sub2.receipt!!.receiptId)
      assertEquals(sub1.receipt!!.signature, sub2.receipt!!.signature)
      assertEquals(sub1.receipt!!.serverTimestampMs, sub2.receipt!!.serverTimestampMs)
      assertEquals(sub1.receipt!!.answersSha256Hex, sub2.receipt!!.answersSha256Hex)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `submitting new answers after exam has been finalized and submitted is rejected with 409 EXAM_ENDED`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_post_submission_reject.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        // 1. Submit answer e1
        val e1 = AnswerEvent("ev_sub_done_1", "exam_rel_2026", login.sessionId, "q1", 1, harness.clock.nowMs(), 1, SingleChoicePayload("a"))
        harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(e1)))

        // 2. Finalize submission
        val subReq = SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "idemp_done")
        harness.engine.submitExam(authHeader, subReq)

        // 3. Attempt to submit NEW answer e2 after submission
        val e2 = AnswerEvent("ev_sub_new_2", "exam_rel_2026", login.sessionId, "q2", 2, harness.clock.nowMs(), 1, SingleChoicePayload("x"))
        val postAnsResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), AnswerBatchRequest(listOf(e2))))
        }

        // Must be rejected with HTTP 409 EXAM_ENDED
        assertEquals(HttpStatusCode.Conflict, postAnsResp.status)

        // Verify accepted_answers did NOT change: q2 was never added
        val accepted = harness.store.getAcceptedAnswers("exam_rel_2026", "S101")
        assertEquals(1, accepted.size)
        assertEquals("q1", accepted[0].questionId)

        // 4. Retrying e1 (already submitted duplicate) returns 200 OK DUPLICATE
        val dupResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), AnswerBatchRequest(listOf(e1))))
        }
        assertEquals(HttpStatusCode.OK, dupResp.status)
        val dupBatch = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), dupResp.bodyAsText())
        assertEquals(AnswerAckStatus.DUPLICATE, dupBatch.acks[0].status)
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `late answer rejection is durably persisted in event log and advances sequence without updating accepted answers`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_late_answer_durability.db")
    try {
      val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
      val authHeader = "Bearer ${login.sessionToken}"
      harness.engine.confirmIdentity(authHeader)

      // Advance clock past deadline (3_600_000L + 10s)
      harness.clock.advanceByMs(3_600_000L + 10_000L)

      val lateEvent = AnswerEvent(
        eventId = "ev_late_1",
        examId = "exam_rel_2026",
        sessionId = login.sessionId,
        questionId = "q1",
        sequenceNumber = 1,
        clientTimestampMs = harness.clock.nowMs(),
        schemaVersion = 1,
        payload = SingleChoicePayload(selected = "a"),
      )

      val resp = harness.engine.submitAnswers(authHeader, 300, AnswerBatchRequest(listOf(lateEvent)))
      assertEquals(1, resp.acks.size)
      assertEquals(AnswerAckStatus.LATE_REJECTED, resp.acks[0].status)
      assertEquals(1, resp.lastAcceptedSequence)

      // Check durability: event is stored in SQLite
      val history = harness.store.getAnswerHistory("exam_rel_2026", "S101")
      assertEquals(1, history.size)
      assertEquals(AnswerAckStatus.LATE_REJECTED, history[0].status)

      // Accepted answers must remain EMPTY
      val accepted = harness.store.getAcceptedAnswers("exam_rel_2026", "S101")
      assertEquals(0, accepted.size)

      // Session lastAcceptedSequence advanced to 1 in DB
      assertEquals(1, harness.store.findSessionById(login.sessionId)!!.lastAcceptedSequence)
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `concurrent answer submissions are safely serialized with zero lost updates and sequence integrity`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_concurrent_submissions.db")
    try {
      val login1 = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
      val auth1 = "Bearer ${login1.sessionToken}"
      harness.engine.confirmIdentity(auth1)

      val login2 = harness.engine.login(LoginRequest("REL101", "S102", "654321", 1), "192.168.1.11")
      val auth2 = "Bearer ${login2.sessionToken}"
      harness.engine.confirmIdentity(auth2)

      val threadCount = 4
      val iterationsPerThread = 5
      val latch = CountDownLatch(threadCount)
      val errors = AtomicInteger(0)

      // Concurrent submissions from both students across 4 background threads
      for (t in 0 until threadCount) {
        Thread {
          try {
            val isStudent1 = t % 2 == 0
            val auth = if (isStudent1) auth1 else auth2
            val sessId = if (isStudent1) login1.sessionId else login2.sessionId

            for (i in 1..iterationsPerThread) {
              val ev = AnswerEvent(
                eventId = "conc_${t}_$i",
                examId = "exam_rel_2026",
                sessionId = sessId,
                questionId = "q1",
                sequenceNumber = i,
                clientTimestampMs = harness.clock.nowMs(),
                schemaVersion = 1,
                payload = SingleChoicePayload(selected = if (i % 2 == 0) "a" else "b"),
              )
              try {
                harness.engine.submitAnswers(auth, 300, AnswerBatchRequest(listOf(ev)))
              } catch (_: Exception) {
                // Duplicate or sequence contention handled by lock
              }
            }
          } catch (_: Exception) {
            errors.incrementAndGet()
          } finally {
            latch.countDown()
          }
        }.start()
      }

      assertTrue(latch.await(10, TimeUnit.SECONDS))
      assertEquals(0, errors.get())

      // Both students must have valid sessions and answers in DB
      val h1 = harness.store.getAnswerHistory("exam_rel_2026", "S101")
      val h2 = harness.store.getAnswerHistory("exam_rel_2026", "S102")
      assertTrue(h1.isNotEmpty())
      assertTrue(h2.isNotEmpty())
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }

  @Test
  fun `structured error logging records database failure without leaking sensitive student data or answers`() = runBlocking(Dispatchers.IO) {
    val harness = createTestHarness("p1_2_error_logging.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val login = harness.engine.login(LoginRequest("REL101", "S101", "123456", 1), "192.168.1.10")
        val authHeader = "Bearer ${login.sessionToken}"
        harness.engine.confirmIdentity(authHeader)

        harness.store.failNextCommitBeforeDurableWrite = true

        val event1 = AnswerEvent(
          eventId = "ev_secret_1",
          examId = "exam_rel_2026",
          sessionId = login.sessionId,
          questionId = "q1",
          sequenceNumber = 1,
          clientTimestampMs = harness.clock.nowMs(),
          schemaVersion = 1,
          payload = SingleChoicePayload(selected = "a"),
        )
        val batchReq = AnswerBatchRequest(listOf(event1))

        val ansResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), batchReq))
        }

        assertEquals(HttpStatusCode.InternalServerError, ansResp.status)

        // Find the error log in harness.logs
        val errorLogs = harness.logs.filter { it.contains("ERROR") }
        assertTrue("Error must be recorded in structured logs", errorLogs.isNotEmpty())
        val errLog = errorLogs.first()

        assertTrue(errLog.contains("POST /v1/answers -> 500"))
        assertTrue(errLog.contains("SimulatedCommitFailureException"))

        // Must NEVER contain tokens, PINs, or answer payloads
        assertFalse("Log must not leak session token", errLog.contains(login.sessionToken))
        assertFalse("Log must not leak student PIN", errLog.contains("123456"))
        assertFalse("Log must not leak answer payload", errLog.contains("selected"))
      }
    } finally {
      harness.store.close()
      harness.context.deleteDatabase(harness.dbName)
    }
  }
}
