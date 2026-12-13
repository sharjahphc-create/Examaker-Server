package com.exammaker.engine

import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DashboardGridEngineTest {

  private data class Harness(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val engine: ExamEngine,
    val adminToken: String,
  )

  private fun createHarness(): Harness {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 3).toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_grid_1",
        title = "Physics Quiz",
        joinCode = "PHY202",
        defaultDurationMs = 30 * 60_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Unit of force?",
            points = 1.0,
            options = listOf(
              ServerOption("opt_1", "Newton"),
              ServerOption("opt_2", "Joule"),
            ),
            answerKey = AnswerKey.SingleChoice("opt_1"),
          ),
        ),
      ),
    )

    // Intentionally non-alphabetical roster insertion order to prove stable roster order.
    listOf(
      Triple("S_Z", "Zayd Mansour", "Sec-A"),
      Triple("S_A", "Sara Ahmed", "Sec-A"),
      Triple("S_M", "Mona Khalid", "Sec-B"),
    ).forEach { (id, name, sec) ->
      val salt = pinHasher.newSaltHex()
      val hash = pinHasher.hashPin("1234", salt)
      store.upsert(
        RosterEntry(
          studentId = id,
          displayName = name,
          section = sec,
          pinHashHex = hash,
          pinSaltHex = salt,
        ),
      )
    }

    val rawAdminToken = "admin_tok_grid_1"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(rawAdminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 24 * 60 * 60_000L,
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
      teacherMessageRepository = store,
      helpRequestRepository = store,
    )
    val adminBearer = "Bearer $rawAdminToken"
    engine.startExam(adminBearer)
    return Harness(store, clock, engine, adminBearer)
  }

  @Test
  fun `dashboard row fills help fields for open request and clears on resolve`() {
    val h = createHarness()
    val login = h.engine.login(LoginRequest("PHY202", "S_A", "1234", clientApiVersion = 1))
    val studentBearer = "Bearer ${login.sessionToken}"
    h.engine.confirmIdentity(studentBearer)

    val before = h.engine.getLiveDashboard(h.adminToken).students.first { it.studentId == "S_A" }
    assertNull(before.helpRequestId)
    assertNull(before.helpRequestKind)
    assertNull(before.helpRequestedAtMs)

    h.clock.advanceByMs(15_000L)
    val created = h.engine.createHelpRequest(
      bearerToken = studentBearer,
      request = HelpRequestCreateRequest("req_sa_1", HelpRequestKind.TECHNICAL_PROBLEM),
    )

    val openDash = h.engine.getLiveDashboard(h.adminToken)
    val openRow = openDash.students.first { it.studentId == "S_A" }
    assertEquals(created.requestId, openRow.helpRequestId)
    assertEquals(HelpRequestKind.TECHNICAL_PROBLEM, openRow.helpRequestKind)
    assertEquals(created.createdAtMs, openRow.helpRequestedAtMs)
    assertEquals(1, openDash.openHelpRequestCount)

    // Other students must have null help fields.
    val otherRow = openDash.students.first { it.studentId == "S_Z" }
    assertNull(otherRow.helpRequestId)
    assertNull(otherRow.helpRequestKind)
    assertNull(otherRow.helpRequestedAtMs)

    // Resolve clears all three help fields on the dashboard row.
    h.clock.advanceByMs(10_000L)
    h.engine.resolveHelpRequest(h.adminToken, created.requestId)
    val resolvedDash = h.engine.getLiveDashboard(h.adminToken)
    val resolvedRow = resolvedDash.students.first { it.studentId == "S_A" }
    assertNull(resolvedRow.helpRequestId)
    assertNull(resolvedRow.helpRequestKind)
    assertNull(resolvedRow.helpRequestedAtMs)
    assertEquals(0, resolvedDash.openHelpRequestCount)
  }

  @Test
  fun `dashboard row clears help fields when exam ends`() {
    val h = createHarness()
    val login = h.engine.login(LoginRequest("PHY202", "S_Z", "1234", clientApiVersion = 1))
    val studentBearer = "Bearer ${login.sessionToken}"
    h.engine.confirmIdentity(studentBearer)
    val created = h.engine.createHelpRequest(
      bearerToken = studentBearer,
      request = HelpRequestCreateRequest("req_sz_1", HelpRequestKind.NEED_HELP),
    )

    val openRow = h.engine.getLiveDashboard(h.adminToken).students.first { it.studentId == "S_Z" }
    assertEquals(created.requestId, openRow.helpRequestId)
    assertEquals(HelpRequestKind.NEED_HELP, openRow.helpRequestKind)
    assertEquals(created.createdAtMs, openRow.helpRequestedAtMs)

    h.clock.advanceByMs(60_000L)
    h.engine.endExam(h.adminToken)

    val endedDash = h.engine.getLiveDashboard(h.adminToken)
    val endedRow = endedDash.students.first { it.studentId == "S_Z" }
    assertNull(endedRow.helpRequestId)
    assertNull(endedRow.helpRequestKind)
    assertNull(endedRow.helpRequestedAtMs)
    assertEquals(0, endedDash.openHelpRequestCount)
  }

  @Test
  fun `student session token cannot read teacher dashboard`() {
    val h = createHarness()
    val login = h.engine.login(LoginRequest("PHY202", "S_A", "1234", clientApiVersion = 1))

    try {
      h.engine.getLiveDashboard("Bearer ${login.sessionToken}")
      fail("Student session token must be forbidden from teacher dashboard")
    } catch (e: EngineException) {
      assertEquals(403, e.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, e.error.code)
    }
  }

  @Test
  fun `dashboard row order stays strictly stable when statuses change`() {
    val h = createHarness()
    val expectedOrder = listOf("S_Z", "S_A", "S_M")
    assertEquals(expectedOrder, h.engine.getLiveDashboard(h.adminToken).students.map { it.studentId })

    // S_M logs in and submits; S_A logs in and opens a help request; S_Z stays not logged in then gets locked.
    val loginM = h.engine.login(LoginRequest("PHY202", "S_M", "1234", clientApiVersion = 1))
    val tokM = "Bearer ${loginM.sessionToken}"
    h.engine.confirmIdentity(tokM)
    h.engine.submitExam(tokM, SubmissionRequest(sessionId = loginM.sessionId, idempotencyKey = "sub_m_1"))

    val loginA = h.engine.login(LoginRequest("PHY202", "S_A", "1234", clientApiVersion = 1))
    val tokA = "Bearer ${loginA.sessionToken}"
    h.engine.confirmIdentity(tokA)
    h.engine.createHelpRequest(tokA, HelpRequestCreateRequest("req_sa_2", HelpRequestKind.NEED_HELP))

    // Advance time so S_A becomes disconnected.
    h.clock.advanceByMs(120_000L)

    // Trigger Not-Me lock on S_Z.
    val loginZ = h.engine.login(LoginRequest("PHY202", "S_Z", "1234", clientApiVersion = 1))
    h.engine.reportNotMe("Bearer ${loginZ.sessionToken}")

    val dash = h.engine.getLiveDashboard(h.adminToken)
    assertEquals(expectedOrder, dash.students.map { it.studentId })
    assertTrue(dash.students[0].lockedByNotMe)
    assertTrue(dash.students[1].disconnected)
    assertTrue(dash.students[1].helpRequestId != null)
    assertTrue(dash.students[2].submittedAtMs != null)
  }
}
