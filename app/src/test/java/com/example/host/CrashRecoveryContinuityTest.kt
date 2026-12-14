package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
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
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.Receipt
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionState
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.StudentMessagesResponse
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.ConfigureExamRequest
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
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 1 — Workstream P1.4: Crash Recovery and Examination Continuity.
 *
 * Validates system resilience against process kills, sudden device restarts, and power loss:
 * - Unclean shutdown detection and SQLite WAL rollback of in-flight uncommitted writes.
 * - Examination state continuity (ACTIVE, PAUSED, ENDED) and roster/student session preservation.
 * - Zero re-login requirement: bearer tokens continue authenticating seamlessly post-crash.
 * - Seamless sequence continuation and idempotent retry of pre-crash committed answers.
 * - Deadline continuity: elapsed wall-clock downtime correctly evaluated by lateAnswerPolicy.
 * - Cryptographic key continuity: Ed25519 signing key is preserved; pre-crash and post-crash receipts verify.
 * - Fail-closed behavior if signing key is missing while recovering an active exam.
 * - Continuous unbroken linear audit hash chain across server process restarts.
 * - Live teacher dashboard reconstruction from persistent storage without exam re-configuration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CrashRecoveryContinuityTest {

  private fun createSampleExam(): ExamDefinition = ExamDefinition(
    examId = "exam_recovery_2026",
    title = "Crash Recovery Verification Exam",
    joinCode = "RCV843",
    defaultDurationMs = 3_600_000L, // 60 minutes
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
      ServerQuestion(
        questionId = "q4",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "Question 4 Prompt",
        options = listOf(ServerOption("p", "Option P"), ServerOption("q", "Option Q")),
        answerKey = AnswerKey.SingleChoice("p"),
      ),
    ),
  )

  private class CrashableHarness(
    val context: Context,
    val dbName: String,
    var store: RoomExamStore,
    var engine: ExamEngine,
    val adminToken: String,
    val clock: MutableTestClock,
    val keyProvider: InMemoryReceiptKeyProvider,
    val pinHasher: Pbkdf2HmacSha256PinHasher,
    val logs: MutableList<String>,
  ) {
    fun crash() {
      // Abruptly close SQLite store without checkpoint or clean shutdown flag.
      store.close()
    }

    fun restart() {
      // Re-open persistent database with new handle simulating process reboot.
      val db = ExamHostDatabase.openPersistent(context, dbName)
      store = RoomExamStore(db)
      engine = ExamEngine(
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
        teacherMessageRepository = store,
        helpRequestRepository = store,
        pinHasher = pinHasher,
        receiptKeyProvider = keyProvider,
        clock = clock,
        onLiveEvent = {},
      )
    }

    fun cleanup() {
      runCatching { store.close() }
      context.deleteDatabase(dbName)
    }
  }

  private fun createHarness(
    dbName: String,
    initialTimeMs: Long = 1_765_530_000_000L,
    durationOverrideMs: Long? = null,
  ): CrashableHarness {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.deleteDatabase(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    val clock = MutableTestClock(initialTimeMs)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 13).toByte() })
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
      teacherMessageRepository = store,
      helpRequestRepository = store,
      pinHasher = pinHasher,
      receiptKeyProvider = keyProvider,
      clock = clock,
      onLiveEvent = {},
    )

    val exam = createSampleExam()
    store.saveExamDefinition(exam)

    val salt = pinHasher.newSaltHex()
    store.upsert(RosterEntry("S101", "Amara Okafor", pinHasher.hashPin("123456", salt), salt, section = "SecA"))
    store.upsert(RosterEntry("S102", "Elena Rostova", pinHasher.hashPin("654321", salt), salt, section = "SecA"))
    store.upsert(RosterEntry("S103", "David Kim", pinHasher.hashPin("112233", salt), salt, section = "SecB"))

    val adminToken = "admin_rec_tok"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )
    engine.startExam(adminToken, durationOverrideMs = durationOverrideMs)
    store.markServerRunningUncleanFlag()

    return CrashableHarness(context, dbName, store, engine, adminToken, clock, keyProvider, pinHasher, logs)
  }

  @Test
  fun `process kill during active exam preserves active status, detects unclean shutdown, and WAL recovers cleanly`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_unclean_kill.db")
    try {
      val initialRuntime = harness.store.getRuntimeState()
      assertEquals(ExamStatus.ACTIVE, initialRuntime.status)

      // Simulate process kill while running:
      harness.crash()

      // Reopen post-crash:
      harness.restart()

      val report = harness.store.runIntegrityAndRecoveryCheck()
      assertFalse("Clean shutdown flag must be false after abrupt process kill", report.cleanShutdown)
      assertTrue("SQLite integrity check must succeed upon WAL replay", report.sqliteIntegrityOk)
      assertTrue("Foreign key constraints must remain valid", report.foreignKeyCheckOk)
      assertTrue("Audit chain must remain valid", report.auditChainResult.valid)
      assertTrue("Recovery report must be marked healthy", report.isHealthy)

      val recoveredRuntime = harness.store.getRuntimeState()
      assertEquals(ExamStatus.ACTIVE, recoveredRuntime.status)
      assertEquals(initialRuntime.startedAtMs, recoveredRuntime.startedAtMs)
      assertEquals(initialRuntime.baseDeadlineMs, recoveredRuntime.baseDeadlineMs)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `student session tokens remain valid post-crash without re-login and session state is restored`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_session_continuity.db")
    try {
      var sessionToken = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val loginResp = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
        sessionToken = login.sessionToken

        val confirmResp = client.post("/v1/session/confirm") {
          header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, confirmResp.status)

        val stateResp = client.get("/v1/session/state") {
          header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals(HttpStatusCode.OK, stateResp.status)
        val preCrashState = CanonicalJson.wireJson.decodeFromString(SessionState.serializer(), stateResp.bodyAsText())
        assertTrue(preCrashState.identityConfirmed)
        assertEquals(0, preCrashState.lastAcceptedSequence)
      }

      // Abrupt process crash:
      harness.crash()
      harness.restart()

      // Post-crash request using pre-crash sessionToken:
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val stateResp = client.get("/v1/session/state") {
          header(HttpHeaders.Authorization, "Bearer $sessionToken")
        }
        assertEquals("Session token must remain authorized after server restart without re-login", HttpStatusCode.OK, stateResp.status)
        val postCrashState = CanonicalJson.wireJson.decodeFromString(SessionState.serializer(), stateResp.bodyAsText())
        assertTrue("Identity confirmation must be preserved", postCrashState.identityConfirmed)
        assertEquals(0, postCrashState.lastAcceptedSequence)
        assertEquals(ExamStatus.ACTIVE, postCrashState.examStatus)
      }
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `in-flight uncommitted answers are rolled back by WAL while committed answers are intact`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_wal_rollback.db")
    try {
      var authHeader = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val loginResp = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
        authHeader = "Bearer ${login.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authHeader) }

        // 1. Submit answers 1 and 2 (durable commits)
        val b1 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_1", "exam_recovery_2026", login.sessionId, "q1", 1, 1000L, 1, SingleChoicePayload("a")),
            AnswerEvent("ev_2", "exam_recovery_2026", login.sessionId, "q2", 2, 1010L, 1, SingleChoicePayload("x")),
          ),
        )
        val r1 = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b1))
        }
        assertEquals(HttpStatusCode.OK, r1.status)

        // 2. Simulate in-flight uncommitted crash during answer 3 write
        harness.store.failNextCommitBeforeDurableWrite = true
        val b2 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_3_inflight", "exam_recovery_2026", login.sessionId, "q3", 3, 1020L, 1, SingleChoicePayload("m")),
          ),
        )
        val r2 = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b2))
        }
        assertEquals(HttpStatusCode.InternalServerError, r2.status)
      }

      // Server crashes immediately after failure:
      harness.crash()
      harness.restart()

      // 3. Verify committed state in database
      val committedAnswers = harness.store.getAcceptedAnswers("exam_recovery_2026", "S101")
      assertEquals(2, committedAnswers.size)
      assertEquals(setOf("q1", "q2"), committedAnswers.map { it.questionId }.toSet())

      val session = harness.store.findActiveSessionByStudentId("S101", harness.clock.nowMs())
      assertNotNull(session)
      assertEquals("Sequence must remain at 2 after uncommitted write rollback", 2, session!!.lastAcceptedSequence)

      // 4. Client retries answer 3 post-crash: succeeds cleanly
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val retryBatch = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_3_retry", "exam_recovery_2026", session.sessionId, "q3", 3, 1030L, 1, SingleChoicePayload("m")),
            AnswerEvent("ev_4_followup", "exam_recovery_2026", session.sessionId, "q4", 4, 1040L, 1, SingleChoicePayload("p")),
          ),
        )
        val resp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), retryBatch))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val batchResp = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), resp.bodyAsText())
        assertEquals(2, batchResp.acks.size)
        assertTrue(batchResp.acks.all { it.status == AnswerAckStatus.ACCEPTED })
      }

      val finalAnswers = harness.store.getAcceptedAnswers("exam_recovery_2026", "S101")
      assertEquals(4, finalAnswers.size)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `retrying committed answers post-crash returns DUPLICATE with originalStatus ACCEPTED without data corruption`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_dup_retry_post_crash.db")
    try {
      var authHeader = ""
      var sessionId = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val loginResp = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val login = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
        authHeader = "Bearer ${login.sessionToken}"
        sessionId = login.sessionId
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authHeader) }

        val b1 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_dup_1", "exam_recovery_2026", sessionId, "q1", 1, 1000L, 1, SingleChoicePayload("a")),
          ),
        )
        client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b1))
        }
      }

      // Process crashes:
      harness.crash()
      harness.restart()

      // Client didn't get ACK or timed out, retries ev_dup_1 post-crash:
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val retryBatch = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_dup_1", "exam_recovery_2026", sessionId, "q1", 1, 1000L, 1, SingleChoicePayload("a")),
          ),
        )
        val resp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authHeader)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), retryBatch))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val batchResp = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), resp.bodyAsText())
        assertEquals(1, batchResp.acks.size)
        val ack = batchResp.acks[0]
        assertEquals(AnswerAckStatus.DUPLICATE, ack.status)
        assertEquals(AnswerAckStatus.ACCEPTED, ack.originalStatus)
      }

      val history = harness.store.getAnswerHistory("exam_recovery_2026", "S101")
      assertEquals("Duplicate retry post-crash must not insert duplicate row", 1, history.size)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `deadline continuity enforces elapsed wall-clock time during server downtime`() = runBlocking(Dispatchers.IO) {
    val startTime = 1_000_000L
    // Exam duration 600_000L (10 minutes) -> S101 base deadline is 1_600_000L
    val harness = createHarness(
      dbName = "p1_4_deadline_downtime.db",
      initialTimeMs = startTime,
      durationOverrideMs = 600_000L,
    )
    try {
      harness.engine.extendStudentDeadline(harness.adminToken, "S102", additionalMs = 300_000L) // S102 deadline is 1_900_000L

      var authS101 = ""
      var authS102 = ""
      var sesS101 = ""
      var sesS102 = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l1 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val s1 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l1.bodyAsText())
        authS101 = "Bearer ${s1.sessionToken}"
        sesS101 = s1.sessionId
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authS101) }

        val l2 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S102", "654321", 1)))
        }
        val s2 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l2.bodyAsText())
        authS102 = "Bearer ${s2.sessionToken}"
        sesS102 = s2.sessionId
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authS102) }
      }

      // Advance clock to 1_200_000L (during exam)
      harness.clock.advanceByMs(200_000L)

      // Server crashes at 1_200_000L and stays dead until 1_700_000L (past S101 deadline of 1_600_000L)
      harness.crash()
      harness.clock.advanceByMs(500_000L) // now = 1_700_000L
      harness.restart()

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        // S101 (deadline 1_600_000L) submits at 1_700_000L -> LATE_REJECTED
        val b1 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_late_s1", "exam_recovery_2026", sesS101, "q1", 1, 1_700_000L, 1, SingleChoicePayload("a")),
          ),
        )
        val r1 = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authS101)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b1))
        }
        assertEquals(HttpStatusCode.OK, r1.status)
        val resp1 = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), r1.bodyAsText())
        assertEquals(AnswerAckStatus.LATE_REJECTED, resp1.acks[0].status)

        // S102 (deadline 1_900_000L) submits at 1_700_000L -> ACCEPTED
        val b2 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_ontime_s2", "exam_recovery_2026", sesS102, "q1", 1, 1_700_000L, 1, SingleChoicePayload("a")),
          ),
        )
        val r2 = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authS102)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b2))
        }
        assertEquals(HttpStatusCode.OK, r2.status)
        val resp2 = CanonicalJson.wireJson.decodeFromString(AnswerBatchResponse.serializer(), r2.bodyAsText())
        assertEquals(AnswerAckStatus.ACCEPTED, resp2.acks[0].status)
      }
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `paused exam continuity preserves remaining time by accounting for downtime when resumed post-crash`() = runBlocking(Dispatchers.IO) {
    val startTime = 1_000_000L
    val harness = createHarness("p1_4_paused_downtime.db", initialTimeMs = startTime)
    try {
      // 3,600,000 duration -> deadline = 4_600_000L

      // Advance 600_000 ms (10 min in), teacher pauses exam
      harness.clock.advanceByMs(600_000L) // now = 1_600_000L
      val pausedState = harness.engine.pauseExam(harness.adminToken)
      assertEquals(ExamStatus.PAUSED, pausedState.status)
      assertEquals(1_600_000L, pausedState.pausedAtMs)

      // Server crashes while paused and stays dead for 1,000,000 ms
      harness.crash()
      harness.clock.advanceByMs(1_000_000L) // now = 2_600_000L
      harness.restart()

      val recoveredState = harness.store.getRuntimeState()
      assertEquals(ExamStatus.PAUSED, recoveredState.status)
      assertEquals(1_600_000L, recoveredState.pausedAtMs)

      // Teacher resumes exam at 2_800_000L (total pause duration 1,200,000 ms)
      harness.clock.advanceByMs(200_000L) // now = 2_800_000L
      val resumedState = harness.engine.resumeExam(harness.adminToken)
      assertEquals(ExamStatus.ACTIVE, resumedState.status)
      assertNull(resumedState.pausedAtMs)
      // New deadline must be extended by exact pause duration: 4_600_000 + 1_200_000 = 5_800_000L
      assertEquals(5_800_000L, resumedState.baseDeadlineMs)
      // Remaining time: 5_800_000 - 2_800_000 = 3,000,000 ms (exact remaining time from when paused!)
      assertEquals(3_000_000L, (resumedState.baseDeadlineMs ?: 0L) - harness.clock.nowMs())
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `cryptographic Ed25519 receipt key is restored across crash and verifies both pre-crash and post-crash receipts`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_receipt_key_continuity.db")
    try {
      val publicKeyBase64Url = harness.keyProvider.getOrCreateKeyPair(allowCreate = false).publicKeyBase64Url()

      var preCrashReceipt: Receipt? = null

      // 1. S101 submits exam before crash
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l1 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val s1 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l1.bodyAsText())
        val auth1 = "Bearer ${s1.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, auth1) }

        val sub1Resp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, auth1)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), SubmissionRequest(s1.sessionId, "sub_key_1")))
        }
        assertEquals(HttpStatusCode.OK, sub1Resp.status)
        val sub1 = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), sub1Resp.bodyAsText())
        preCrashReceipt = sub1.receipt
      }
      assertNotNull(preCrashReceipt)
      assertTrue(ReceiptSigner.verifyReceipt(preCrashReceipt!!, publicKeyBase64Url))

      // 2. Server crashes and recovers
      harness.crash()
      harness.restart()

      // 3. S102 submits exam post-crash
      var postCrashReceipt: Receipt? = null
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l2 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S102", "654321", 1)))
        }
        val s2 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l2.bodyAsText())
        val auth2 = "Bearer ${s2.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, auth2) }

        val sub2Resp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, auth2)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), SubmissionRequest(s2.sessionId, "sub_key_2")))
        }
        assertEquals(HttpStatusCode.OK, sub2Resp.status)
        val sub2 = CanonicalJson.wireJson.decodeFromString(SubmissionResult.serializer(), sub2Resp.bodyAsText())
        postCrashReceipt = sub2.receipt
      }
      assertNotNull(postCrashReceipt)

      // 4. Verify both pre-crash and post-crash receipts using the server's public key
      assertTrue("Pre-crash receipt must verify with key", ReceiptSigner.verifyReceipt(preCrashReceipt!!, publicKeyBase64Url))
      assertTrue("Post-crash receipt must verify with same key", ReceiptSigner.verifyReceipt(postCrashReceipt!!, publicKeyBase64Url))
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `linear audit hash chain remains continuous across crashes and restarts`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_audit_chain_continuity.db")
    try {
      // Events before crash: exam start, login
      val l1 = harness.engine.login(LoginRequest("RCV843", "S101", "123456", 1), "client_1")
      harness.engine.confirmIdentity("Bearer ${l1.sessionToken}")
      val preCrashEntries = harness.store.listAuditEntries()
      assertTrue(preCrashEntries.size >= 2)
      val lastPreCrashEntry = preCrashEntries.last()

      // Server process crashes
      harness.crash()
      harness.restart()

      // New events post-crash
      val l2 = harness.engine.login(LoginRequest("RCV843", "S102", "654321", 1), "client_2")
      harness.engine.confirmIdentity("Bearer ${l2.sessionToken}")

      val postCrashEntries = harness.store.listAuditEntries()
      assertTrue(postCrashEntries.size > preCrashEntries.size)

      val firstPostCrashEntry = postCrashEntries[preCrashEntries.size]
      assertEquals(
        "First post-crash audit entry must link to last pre-crash hash",
        lastPreCrashEntry.entryHashHex,
        firstPostCrashEntry.previousHashHex,
      )
      assertEquals(
        lastPreCrashEntry.index + 1L,
        firstPostCrashEntry.index,
      )

      val chainVerification = harness.store.verifyChain()
      assertTrue("Audit chain across crash must be valid", chainVerification.valid)
      assertEquals(postCrashEntries.size, chainVerification.checkedEntries)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `teacher dashboard state is accurately reconstructed post-crash without exam reset`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_dashboard_reconstruction.db")
    try {
      var authS101 = ""
      var sesS101 = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l1 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val s1 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l1.bodyAsText())
        authS101 = "Bearer ${s1.sessionToken}"
        sesS101 = s1.sessionId
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authS101) }

        // S101 submits 2 answers
        val b1 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_d_1", "exam_recovery_2026", sesS101, "q1", 1, 1000L, 1, SingleChoicePayload("a")),
            AnswerEvent("ev_d_2", "exam_recovery_2026", sesS101, "q2", 2, 1010L, 1, SingleChoicePayload("x")),
          ),
        )
        val ansResp = client.post("/v1/answers") {
          header(HttpHeaders.Authorization, authS101)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b1))
        }
        assertEquals(HttpStatusCode.OK, ansResp.status)

        // S101 requests help
        val helpResp = client.post("/v1/help-request") {
          header(HttpHeaders.Authorization, authS101)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(HelpRequestCreateRequest.serializer(), HelpRequestCreateRequest("req_help_1", HelpRequestKind.NEED_HELP)))
        }
        assertEquals(HttpStatusCode.OK, helpResp.status)

        // S102 logs in and finalizes submission
        val l2 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S102", "654321", 1)))
        }
        val s2 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l2.bodyAsText())
        val authS102 = "Bearer ${s2.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authS102) }
        val subResp = client.post("/v1/submission") {
          header(HttpHeaders.Authorization, authS102)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(SubmissionRequest.serializer(), SubmissionRequest(s2.sessionId, "sub_idemp_s2")))
        }
        assertEquals(HttpStatusCode.OK, subResp.status)
      }

      // Advance clock by 40s (heartbeat timeout threshold is 30s)
      harness.clock.advanceByMs(40_000L)

      // Server process crashes
      harness.crash()
      harness.restart()

      // Teacher inspects dashboard post-crash
      val dashboard = harness.engine.getLiveDashboard(harness.adminToken)
      assertEquals(3, dashboard.totalRoster)
      assertEquals(1, dashboard.submittedCount) // S102

      val s1Row = dashboard.students.first { it.studentId == "S101" }
      assertEquals(2, s1Row.answeredCount)
      assertEquals(RosterStudentStatus.LOGGED_IN, s1Row.status)
      assertTrue("S101 must be marked disconnected until post-crash heartbeat", s1Row.disconnected)
      assertEquals("req_help_1", s1Row.helpRequestId)
      assertEquals(HelpRequestKind.NEED_HELP, s1Row.helpRequestKind)

      val s2Row = dashboard.students.first { it.studentId == "S102" }
      assertEquals(RosterStudentStatus.SUBMITTED, s2Row.status)

      val s3Row = dashboard.students.first { it.studentId == "S103" }
      assertEquals(RosterStudentStatus.NOT_LOGGED_IN, s3Row.status)

      // S101 sends heartbeat post-crash
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }
        val hb = client.post("/v1/heartbeat") {
          header(HttpHeaders.Authorization, authS101)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(HeartbeatRequest.serializer(), HeartbeatRequest(sesS101, 2)))
        }
        assertEquals(HttpStatusCode.OK, hb.status)
      }

      val updatedDashboard = harness.engine.getLiveDashboard(harness.adminToken)
      val s1Updated = updatedDashboard.students.first { it.studentId == "S101" }
      assertFalse("S101 must become connected after heartbeat", s1Updated.disconnected)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `ending exam post-crash finalizes unsubmitted students and produces consistent results export`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_end_exam_recovery.db")
    try {
      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l1 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val s1 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l1.bodyAsText())
        val auth1 = "Bearer ${s1.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, auth1) }

        // S101 answers q1 correctly ("a") and q2 incorrectly ("y")
        val b1 = AnswerBatchRequest(
          events = listOf(
            AnswerEvent("ev_e_1", "exam_recovery_2026", s1.sessionId, "q1", 1, 1000L, 1, SingleChoicePayload("a")),
            AnswerEvent("ev_e_2", "exam_recovery_2026", s1.sessionId, "q2", 2, 1010L, 1, SingleChoicePayload("y")),
          ),
        )
        client.post("/v1/answers") {
          header(HttpHeaders.Authorization, auth1)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(AnswerBatchRequest.serializer(), b1))
        }
      }

      // Process crashes
      harness.crash()
      harness.restart()

      // Teacher ends exam post-crash
      val endState = harness.engine.endExam(harness.adminToken)
      assertEquals(ExamStatus.ENDED, endState.status)

      // S101 must be auto server-finalized
      val sub = harness.store.findSubmissionByStudent("exam_recovery_2026", "S101")
      assertNotNull(sub)
      assertTrue(sub!!.serverFinalized)
      assertNotNull(sub.receipt)

      // Results report grading
      val results = harness.engine.getResultsReport(harness.adminToken)
      val s1Result = results.studentResults.first { it.studentId == "S101" }
      assertEquals(1.0, s1Result.earnedPoints, 0.001) // 1 correct out of 4
      assertEquals(4.0, s1Result.possiblePoints, 0.001)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `teacher messages and help requests maintain continuity across crash`() = runBlocking(Dispatchers.IO) {
    val harness = createHarness("p1_4_messages_continuity.db")
    try {
      var authS101 = ""

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        val l1 = client.post("/v1/login") {
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(LoginRequest.serializer(), LoginRequest("RCV843", "S101", "123456", 1)))
        }
        val s1 = CanonicalJson.wireJson.decodeFromString(LoginResponse.serializer(), l1.bodyAsText())
        authS101 = "Bearer ${s1.sessionToken}"
        client.post("/v1/session/confirm") { header(HttpHeaders.Authorization, authS101) }

        // S101 opens a help request before crash
        val helpResp = client.post("/v1/help-request") {
          header(HttpHeaders.Authorization, authS101)
          contentType(ContentType.Application.Json)
          setBody(CanonicalJson.wireJson.encodeToString(HelpRequestCreateRequest.serializer(), HelpRequestCreateRequest("req_c_1", HelpRequestKind.NEED_HELP)))
        }
        assertEquals(HttpStatusCode.OK, helpResp.status)
      }

      // Teacher broadcasts message 1 before crash
      harness.engine.sendTeacherMessage(
        harness.adminToken,
        TeacherMessageCreate(
          text = "Pre-crash announcement",
          severity = MessageSeverity.INFO,
          target = MessageTarget(type = MessageTargetType.ALL),
        ),
      )

      // Crash and restart
      harness.crash()
      harness.restart()

      // Teacher broadcasts message 2 post-crash
      harness.engine.sendTeacherMessage(
        harness.adminToken,
        TeacherMessageCreate(
          text = "Post-crash announcement",
          severity = MessageSeverity.WARNING,
          target = MessageTarget(type = MessageTargetType.ALL),
        ),
      )

      testApplication {
        application {
          configureExamMakerRoutes(harness.engine, onStructuredLog = { harness.logs.add(it) })
        }

        // Student polls messages
        val mResp = client.get("/v1/messages?after=0") {
          header(HttpHeaders.Authorization, authS101)
        }
        assertEquals(HttpStatusCode.OK, mResp.status)
        val msgs = CanonicalJson.wireJson.decodeFromString(StudentMessagesResponse.serializer(), mResp.bodyAsText())
        assertEquals(2, msgs.messages.size)
        assertEquals("Pre-crash announcement", msgs.messages[0].text)
        assertEquals("Post-crash announcement", msgs.messages[1].text)
        assertEquals(1, msgs.messages[0].messageSeq)
        assertEquals(2, msgs.messages[1].messageSeq)
      }

      // Verify help request is still open post-crash and can be resolved
      val openReqs = harness.engine.listHelpRequests(harness.adminToken, "OPEN")
      assertEquals(1, openReqs.requests.size)
      assertEquals("req_c_1", openReqs.requests[0].requestId)

      harness.engine.resolveHelpRequest(harness.adminToken, "req_c_1")
      val resolvedReqs = harness.engine.listHelpRequests(harness.adminToken, "OPEN")
      assertEquals(0, resolvedReqs.requests.size)
    } finally {
      harness.cleanup()
    }
  }

  @Test
  fun `unclean crash recovery via HostController initialize updates recoveryReport and allows server re-start`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val adminPasswordFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 21).toByte() })

    try {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()

      // 1. Initial setup, configure exam, and start exam
      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      assertTrue(HostController.setupAdminPassword(context, "SecureTeacherPass123!"))
      assertTrue(
        HostController.configureExam(
          context,
          ConfigureExamRequest(
            title = "HostController Recovery Exam",
            joinCode = "HCR843",
            durationMinutes = 45,
          ),
        ),
      )
      assertTrue(HostController.startExam(context))
      assertEquals(ExamStatus.ACTIVE, HostController.status.value.examStatus)

      // Server starts running -> mark unclean flag
      HostController.markServerRunningUncleanFlag()

      // 2. Simulate process kill
      HostController.resetForTesting()

      // 3. Re-initialize after crash with persisted receipt key restored
      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      val snapshot = HostController.status.value

      assertEquals("Exam status must recover to ACTIVE", ExamStatus.ACTIVE, snapshot.examStatus)
      assertEquals("Join code must be restored from persisted exam", "HCR843", snapshot.pairingJoinCode)
      assertTrue("Persistence must be ready", snapshot.persistenceReady)
      assertEquals(HostRuntimeState.STOPPED, snapshot.state)
      val report = snapshot.recoveryReport
      assertNotNull("Recovery report must be attached", report)
      assertFalse("Recovery report must detect unclean shutdown", report!!.cleanShutdown)
      assertTrue("Database must be verified healthy", report.isHealthy)
      assertFalse("Teacher controls must be locked upon reboot", snapshot.isTeacherUnlocked)

      // 4. Teacher unlocks post-crash and dashboard is reconstructed
      val unlocked = HostController.unlockTeacher(context, "SecureTeacherPass123!")
      assertTrue(unlocked)
      assertTrue(HostController.status.value.isTeacherUnlocked)
      assertNotNull(HostController.status.value.dashboardSummary)
      assertEquals(ExamStatus.ACTIVE, HostController.status.value.dashboardSummary!!.examStatus)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()
    }
  }

  @Test
  fun `recovering active exam with missing receipt signing key fails closed in HostController`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val adminPasswordFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 31).toByte() })

    try {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()

      // 1. Start an active exam
      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      assertTrue(HostController.setupAdminPassword(context, "SecureTeacherPass123!"))
      assertTrue(
        HostController.configureExam(
          context,
          ConfigureExamRequest(
            title = "Missing Key Recovery Exam",
            joinCode = "MKR843",
            durationMinutes = 30,
          ),
        ),
      )
      assertTrue(HostController.startExam(context))
      assertEquals(ExamStatus.ACTIVE, HostController.status.value.examStatus)

      // 2. Simulate crash and reboot where persisted Ed25519 key file is absent
      HostController.resetForTesting()
      HostController.initialize(context)
      val snapshot = HostController.status.value

      assertEquals(
        "Missing signing key while exam is ACTIVE must fail closed into ERROR state",
        HostRuntimeState.ERROR,
        snapshot.state,
      )
      assertNotNull(snapshot.errorMessage)
      assertTrue(
        "Error message should clearly report missing signing key",
        snapshot.errorMessage!!.contains("Signing key error", ignoreCase = true),
      )
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()
    }
  }
}
