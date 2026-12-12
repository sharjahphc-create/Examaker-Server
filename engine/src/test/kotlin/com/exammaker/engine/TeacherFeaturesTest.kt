package com.exammaker.engine

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamPayload
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RegradeAction
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.ExamQuestionnaireParser
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.NeedsReviewKind
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.RosterCsvParser
import com.exammaker.engine.teacher.TeacherTemplates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TeacherFeaturesTest {

  private data class Harness(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val engine: ExamEngine,
    val adminToken: String,
  )

  private fun expectEngineException(block: () -> Any?): EngineException {
    try {
      block()
      fail("Expected EngineException")
    } catch (e: EngineException) {
      return e
    }
    throw AssertionError("Unreachable")
  }

  private fun createHarness(withFullExam: Boolean = true): Harness {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 7).toByte() })

    if (withFullExam) {
      store.saveExamDefinition(
        ExamDefinition(
          examId = "exam_bio_midterm",
          title = "Biology Midterm",
          joinCode = "BIO202",
          defaultDurationMs = 45 * 60_000L,
          questions = listOf(
            ServerQuestion(
              questionId = "q1",
              type = QuestionType.SINGLE_CHOICE,
              prompt = "Powerhouse of the cell?",
              points = 2.0,
              options = listOf(
                ServerOption("a", "Nucleus"),
                ServerOption("b", "Mitochondria"),
                ServerOption("c", "Ribosome"),
              ),
              answerKey = AnswerKey.SingleChoice("b"),
            ),
            ServerQuestion(
              questionId = "q2",
              type = QuestionType.MULTIPLE_SELECT,
              prompt = "Select plant cell structures.",
              points = 2.0,
              options = listOf(
                ServerOption("a", "Cell wall"),
                ServerOption("b", "Chloroplast"),
                ServerOption("c", "Centriole"),
              ),
              answerKey = AnswerKey.MultipleSelect(setOf("a", "b")),
            ),
            ServerQuestion(
              questionId = "q3",
              type = QuestionType.TRUE_FALSE,
              prompt = "DNA is double-stranded.",
              points = 1.0,
              answerKey = AnswerKey.TrueFalse(true),
            ),
            ServerQuestion(
              questionId = "q4",
              type = QuestionType.SHORT_ANSWER,
              prompt = "Molecule that stores cellular energy?",
              points = 2.0,
              answerKey = AnswerKey.ShortAnswer(acceptedAnswers = setOf("ATP", "Adenosine Triphosphate")),
            ),
            ServerQuestion(
              questionId = "q5",
              type = QuestionType.SHORT_ANSWER,
              prompt = "Explain osmosis in one sentence.",
              points = 3.0,
              answerKey = null, // manual review question
            ),
          ),
        ),
      )
    }

    val adminToken = "admin_s6_secret_token"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 12 * 3_600_000L,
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
    )
    return Harness(store, clock, engine, adminToken)
  }

  @Test
  fun `CSV parser and importRosterCsv support BOM, quotes, sections, auto-generated PINs, and validation errors`() {
    val h = createHarness()
    val csv = "\uFEFFstudent_id,display_name,section,pin\n" +
      "S101,\"Ahmed, Sara\",Sec-A,123456\n" +
      "S102,Omar Hassan,Sec-A,\n" +
      "S103,Lina Nabil,,654321\n" +
      ",Missing Id,Sec-B,111111\n" +
      "S104,Bad Pin,Sec-B,12\n"

    val result = h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(csvText = csv, defaultSection = "Sec-B"),
    )

    assertEquals(3, result.importedCount)
    assertEquals(0, result.updatedCount)
    assertEquals(2, result.skippedCount)
    assertEquals(2, result.errors.size)
    assertEquals(listOf("Sec-A", "Sec-B"), result.sectionsDetected)
    assertEquals(1, result.generatedPins.size)
    assertEquals("S102", result.generatedPins.single().studentId)
    assertEquals(6, result.generatedPins.single().pin.length)

    // Verify S102 can actually log in with the generated PIN
    h.engine.startExam(h.adminToken)
    val login = h.engine.login(
      LoginRequest("BIO202", "S102", result.generatedPins.single().pin, 1),
      "192.168.1.20",
    )
    assertEquals("S102", login.student.studentId)
    assertEquals("Sec-B", h.store.findByStudentId("S103")?.section)
    assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)
  }

  @Test
  fun `configureExam creates template when empty, supports Practice Mode, and blocks changes while ACTIVE`() {
    val h = createHarness(withFullExam = false)

    val dashboard = h.engine.configureExam(
      h.adminToken,
      ConfigureExamRequest(
        title = "Dry Run Rehearsal",
        joinCode = "prac01",
        sectionName = "Period 1",
        isPracticeMode = true,
        durationMinutes = 20,
        shuffleQuestions = true,
        shuffleOptions = true,
      ),
    )

    assertNotNull(dashboard.examId)
    assertEquals("Dry Run Rehearsal", dashboard.examTitle)
    assertEquals("PRAC01", dashboard.joinCode)
    assertEquals("Period 1", dashboard.sectionName)
    assertTrue(dashboard.isPracticeMode)
    assertTrue(dashboard.plainStatusLine.startsWith("[Practice]"))

    h.engine.startExam(h.adminToken)
    val ex = expectEngineException {
      h.engine.configureExam(
        h.adminToken,
        ConfigureExamRequest(
          title = "Cannot Edit While Running",
          joinCode = "NOEDIT",
          durationMinutes = 30,
        ),
      )
    }
    assertEquals(409, ex.httpStatus)
  }

  @Test
  fun `live dashboard builds plain status line, section filtering, and prioritized Needs Review items`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(
        csvText = "student_id,display_name,section,pin\n" +
          "S1,Sara,A,1111\n" +
          "S2,Omar,A,2222\n" +
          "S3,Lina,B,3333\n",
      ),
    )
    h.engine.startExam(h.adminToken)

    // S1 logs in, confirms, submits
    val l1 = h.engine.login(LoginRequest("BIO202", "S1", "1111", 1), "10.0.0.1")
    h.engine.confirmIdentity("Bearer ${l1.sessionToken}")
    h.engine.submitExam("Bearer ${l1.sessionToken}", SubmissionRequest(l1.sessionId, "sub-1"))

    // S2 logs in and reports Not Me -> HIGH priority Needs Review
    val l2 = h.engine.login(LoginRequest("BIO202", "S2", "2222", 1), "10.0.0.2")
    h.engine.reportNotMe("Bearer ${l2.sessionToken}")

    // S3 logs in, confirms, logs lifecycle event, then goes silent > disconnect threshold
    val l3 = h.engine.login(LoginRequest("BIO202", "S3", "3333", 1), "10.0.0.3")
    h.engine.confirmIdentity("Bearer ${l3.sessionToken}")
    h.engine.recordLifecycleEvents(
      "Bearer ${l3.sessionToken}",
      LifecycleBatchRequest(
        listOf(LifecycleEvent("lc1", LifecycleEventType.APP_BACKGROUNDED, h.clock.nowMs(), 4000L)),
      ),
    )
    h.clock.advanceByMs(65_000L)

    val allDash = h.engine.getLiveDashboard(h.adminToken)
    assertEquals(3, allDash.totalRoster)
    assertEquals(1, allDash.submittedCount)
    assertEquals(1, allDash.disconnectedCount)
    assertTrue(allDash.plainStatusLine.contains("1 of 3 submitted"))
    assertTrue(allDash.plainStatusLine.contains("1 disconnected"))
    assertTrue(allDash.needsReview.isNotEmpty())
    assertEquals(NeedsReviewKind.NOT_ME_LOCK, allDash.needsReview.first().kind)
    assertTrue(allDash.needsReview.any { it.kind == NeedsReviewKind.DISCONNECTED && it.studentId == "S3" })
    assertTrue(allDash.needsReview.any { it.kind == NeedsReviewKind.LIFECYCLE_ALERT && it.studentId == "S3" })

    // Filter by section A
    val secADash = h.engine.getLiveDashboard(h.adminToken, sectionFilter = "A")
    assertEquals(2, secADash.totalRoster)
    assertTrue(secADash.students.all { it.section == "A" })
    assertTrue(secADash.needsReview.all { it.studentId != "S3" })
  }

  @Test
  fun `student PIN reset revokes active session and allows login with new PIN`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest("student_id,display_name,pin\nS10,Nour,4444\n"),
    )
    h.engine.startExam(h.adminToken)

    val firstLogin = h.engine.login(LoginRequest("BIO202", "S10", "4444", 1), "10.0.0.10")
    h.engine.confirmIdentity("Bearer ${firstLogin.sessionToken}")

    h.engine.resetStudentPin(h.adminToken, "S10", "987654")

    val revokedEx = expectEngineException {
      h.engine.getSessionState("Bearer ${firstLogin.sessionToken}")
    }
    assertEquals(ErrorCode.SESSION_REVOKED, revokedEx.error.code)

    expectEngineException {
      h.engine.login(LoginRequest("BIO202", "S10", "4444", 1), "10.0.0.10")
    }
    val relogin = h.engine.login(LoginRequest("BIO202", "S10", "987654", 1), "10.0.0.10")
    assertEquals("S10", relogin.student.studentId)
    assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)
  }

  @Test
  fun `grading, question analysis, regrade (key update, void, unvoid, points) and audit chain work end-to-end`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(
        csvText = "student_id,display_name,section,pin\n" +
          "S1,Alice,Sec-1,1111\n" +
          "S2,Bob,Sec-1,2222\n",
      ),
    )
    h.engine.startExam(h.adminToken)

    val l1 = h.engine.login(LoginRequest("BIO202", "S1", "1111", 1), "10.0.0.1")
    val b1 = "Bearer ${l1.sessionToken}"
    h.engine.confirmIdentity(b1)
    h.engine.submitAnswers(
      b1,
      2048,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("a1", "exam_bio_midterm", l1.sessionId, "q1", 1, 100, 1, SingleChoicePayload(selected = "b")),
          AnswerEvent("a2", "exam_bio_midterm", l1.sessionId, "q2", 2, 101, 1, MultipleSelectPayload(selected = listOf("b", "a"))),
          AnswerEvent("a3", "exam_bio_midterm", l1.sessionId, "q3", 3, 102, 1, TrueFalsePayload(value = true)),
          AnswerEvent("a4", "exam_bio_midterm", l1.sessionId, "q4", 4, 103, 1, ShortAnswerPayload(text = "  atp ")),
          AnswerEvent("a5", "exam_bio_midterm", l1.sessionId, "q5", 5, 104, 1, ShortAnswerPayload(text = "Water moves across membranes.")),
        ),
      ),
    )
    h.engine.submitExam(b1, SubmissionRequest(l1.sessionId, "sub-alice"))

    val l2 = h.engine.login(LoginRequest("BIO202", "S2", "2222", 1), "10.0.0.2")
    val b2 = "Bearer ${l2.sessionToken}"
    h.engine.confirmIdentity(b2)
    h.engine.submitAnswers(
      b2,
      2048,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("b1", "exam_bio_midterm", l2.sessionId, "q1", 1, 100, 1, SingleChoicePayload(selected = "a")),
          AnswerEvent("b2", "exam_bio_midterm", l2.sessionId, "q2", 2, 101, 1, MultipleSelectPayload(selected = listOf("a"))),
          AnswerEvent("b3", "exam_bio_midterm", l2.sessionId, "q3", 3, 102, 1, TrueFalsePayload(value = true)),
          AnswerEvent("b4", "exam_bio_midterm", l2.sessionId, "q3", 4, 103, 1, TrueFalsePayload(cleared = true)),
        ),
      ),
    )
    h.engine.endExam(h.adminToken)

    val report1 = h.engine.getResultsReport(h.adminToken)
    assertEquals(0, report1.regradeVersion)
    val alice1 = report1.studentResults.first { it.studentId == "S1" }
    val bob1 = report1.studentResults.first { it.studentId == "S2" }
    assertEquals(7.0, alice1.earnedPoints, 0.001)
    assertEquals(10.0, alice1.possiblePoints, 0.001)
    assertEquals(70.0, alice1.percentage, 0.001)
    assertEquals(1, alice1.manualReviewCount)
    assertEquals(0.0, bob1.earnedPoints, 0.001)
    assertEquals(RosterStudentStatus.SERVER_FINALIZED, bob1.submissionStatus)
    assertTrue(bob1.serverFinalized)

    val q1Analysis = report1.questionAnalysis.first { it.questionId == "q1" }
    assertEquals(2, q1Analysis.attemptedCount)
    assertEquals(1, q1Analysis.correctCount)
    assertEquals(50.0, q1Analysis.correctRatePercent, 0.001)
    assertEquals(mapOf("a" to 1, "b" to 1), q1Analysis.optionDistribution)

    // Regrade 1: change q1 answer key from b -> a
    val report2 = h.engine.regradeQuestion(
      h.adminToken,
      RegradeRequest(
        questionId = "q1",
        action = RegradeAction.UPDATE_ANSWER_KEY,
        reason = "Answer key typo fix",
        newCorrectOptionId = "a",
      ),
    )
    assertEquals(1, report2.regradeVersion)
    assertEquals(5.0, report2.studentResults.first { it.studentId == "S1" }.earnedPoints, 0.001)
    assertEquals(2.0, report2.studentResults.first { it.studentId == "S2" }.earnedPoints, 0.001)

    // Regrade 2: void q1 (removes 2 pts from total possiblePoints: 10.0 -> 8.0)
    val report3 = h.engine.regradeQuestion(
      h.adminToken,
      RegradeRequest(
        questionId = "q1",
        action = RegradeAction.VOID_QUESTION,
        reason = "Ambiguous diagram",
      ),
    )
    assertEquals(2, report3.regradeVersion)
    assertTrue(report3.questionAnalysis.first { it.questionId == "q1" }.voided)
    assertEquals(8.0, report3.studentResults.first { it.studentId == "S1" }.possiblePoints, 0.001)
    assertEquals(62.5, report3.studentResults.first { it.studentId == "S1" }.percentage, 0.001)

    // Regrade 3 & 4: unvoid q1 (+2 -> 10.0) & update points on q3 from 1.0 to 3.0 (+2 -> 12.0)
    h.engine.regradeQuestion(
      h.adminToken,
      RegradeRequest(questionId = "q1", action = RegradeAction.UNVOID_QUESTION, reason = "Restoring q1"),
    )
    val report5 = h.engine.regradeQuestion(
      h.adminToken,
      RegradeRequest(questionId = "q3", action = RegradeAction.UPDATE_POINTS, reason = "Weight adjustment", newPoints = 3.0),
    )
    assertEquals(4, report5.regradeVersion)
    assertEquals(4, report5.regradeHistory.size)
    assertEquals(12.0, report5.studentResults.first { it.studentId == "S1" }.possiblePoints, 0.001)
    assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)
  }

  @Test
  fun `results CSV export neutralizes spreadsheet formula injection and never leaks secrets`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(
        csvText = "student_id,display_name,section,pin\n" +
          "S77,=CMD|' /C calc'!A0,+SecA,998877\n" +
          "S78,@SUM(A1:A2),-SecB,665544\n",
      ),
    )
    val csv = h.engine.exportResultsCsv(h.adminToken)

    assertTrue(csv.contains("'=CMD|' /C calc'!A0"))
    assertTrue(csv.contains("'+SecA"))
    assertTrue(csv.contains("'@SUM(A1:A2)"))
    assertTrue(csv.contains("'-SecB"))

    assertFalse(csv.contains("998877"))
    assertFalse(csv.contains("665544"))
    assertFalse(csv.contains(h.adminToken))
    val s77Hash = h.store.findByStudentId("S77")!!.pinHashHex
    assertFalse(csv.contains(s77Hash))
  }

  @Test
  fun `createMakeUpExam clones questions for absent students, sets parentExamId, preserves audit chain, and blocks while ACTIVE`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(
        csvText = "student_id,display_name,section,pin\n" +
          "S1,Present Student,A,1111\n" +
          "S2,Absent Student,A,2222\n",
      ),
    )
    h.engine.startExam(h.adminToken)
    val l1 = h.engine.login(LoginRequest("BIO202", "S1", "1111", 1), "10.0.0.1")
    h.engine.confirmIdentity("Bearer ${l1.sessionToken}")
    h.engine.submitExam("Bearer ${l1.sessionToken}", SubmissionRequest(l1.sessionId, "sub-present"))

    val activeErr = expectEngineException {
      h.engine.createMakeUpExam(
        h.adminToken,
        MakeUpExamRequest(newTitle = "Bio Make-Up", newJoinCode = "MKP999", durationMinutes = 45),
      )
    }
    assertEquals(409, activeErr.httpStatus)

    h.engine.endExam(h.adminToken)
    val auditCountBefore = h.engine.getAuditEntries(h.adminToken).size

    val makeUp = h.engine.createMakeUpExam(
      h.adminToken,
      MakeUpExamRequest(
        newTitle = "Bio Make-Up",
        newJoinCode = "MKP999",
        sectionName = "Make-Up",
        durationMinutes = 45,
      ),
    )

    assertEquals("exam_bio_midterm", makeUp.parentExamId)
    assertEquals("MKP999", makeUp.joinCode)
    assertEquals(1, makeUp.studentCount)
    assertEquals("S2", makeUp.generatedPins.single().studentId)

    val auditAfter = h.engine.getAuditEntries(h.adminToken)
    assertTrue(auditAfter.size > auditCountBefore)
    assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)

    h.engine.startExam(h.adminToken)
    val makeupLogin = h.engine.login(
      LoginRequest("MKP999", "S2", makeUp.generatedPins.single().pin, 1),
      "10.0.0.2",
    )
    assertEquals("S2", makeupLogin.student.studentId)
    assertEquals(makeUp.examId, makeupLogin.exam.examId)
  }

  @Test
  fun `student token is rejected with 403 FORBIDDEN on all S6 teacher operations and student exam never leaks answer keys`() {
    val h = createHarness()
    h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest("student_id,display_name,pin\nS1,Student One,1234\n"),
    )
    h.engine.startExam(h.adminToken)
    val login = h.engine.login(LoginRequest("BIO202", "S1", "1234", 1), "10.0.0.1")
    val studentBearer = "Bearer ${login.sessionToken}"
    h.engine.confirmIdentity(studentBearer)

    val examPayload = h.engine.getExam(studentBearer)
    val serialized = CanonicalJson.wireJson.encodeToString(ExamPayload.serializer(), examPayload)
    assertFalse(serialized.contains("answerKey"))
    assertFalse(serialized.contains("regradeHistory"))
    assertFalse(serialized.contains("Adenosine Triphosphate"))

    val teacherCalls: List<() -> Any?> = listOf(
      { h.engine.getLiveDashboard(studentBearer) },
      { h.engine.configureExam(studentBearer, ConfigureExamRequest("Hack", "HACK01", durationMinutes = 10)) },
      { h.engine.importRosterCsv(studentBearer, RosterCsvImportRequest("student_id,display_name\nX,Y\n")) },
      { h.engine.resetStudentPin(studentBearer, "S1", "9999") },
      { h.engine.getResultsReport(studentBearer) },
      { h.engine.regradeQuestion(studentBearer, RegradeRequest("q1", RegradeAction.VOID_QUESTION, "cheat")) },
      { h.engine.exportResultsCsv(studentBearer) },
      { h.engine.createMakeUpExam(studentBearer, MakeUpExamRequest(newTitle = "Hack", newJoinCode = "HACK02", durationMinutes = 10)) },
    )

    teacherCalls.forEach { call ->
      val ex = expectEngineException(call)
      assertEquals(403, ex.httpStatus)
      assertEquals(ErrorCode.FORBIDDEN, ex.error.code)
    }

    assertTrue(RosterCsvParser.parse("student_id,display_name\nS1,A\n").rows.size == 1)
  }

  @Test
  fun `sample roster template round-trips cleanly with zero errors and demonstrates quoted names and blank PIN auto-generation`() {
    val h = createHarness()
    val templateCsv = TeacherTemplates.sampleRosterCsv()

    val parsed = RosterCsvParser.parse(templateCsv)
    assertTrue("Expected zero parse errors, got: ${parsed.errors}", parsed.errors.isEmpty())
    assertEquals(4, parsed.rows.size)
    assertEquals("Reyes, Marco", parsed.rows[1].displayName)
    assertEquals(null, parsed.rows[2].pin)

    val imported = h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(csvText = templateCsv),
    )
    assertEquals(4, imported.importedCount)
    assertEquals(0, imported.skippedCount)
    assertEquals(1, imported.generatedPins.size)
    assertEquals("S-1003", imported.generatedPins.single().studentId)
    assertEquals(6, imported.generatedPins.single().pin.length)
  }

  @Test
  fun `sample exam questionnaire template round-trips through importExamQuestionnaireJson, grades all 4 types, never leaks keys, and enforces auth and NOT_STARTED`() {
    val h = createHarness()
    val templateJson = TeacherTemplates.sampleExamQuestionnaireJson()

    val dashboard = h.engine.importExamQuestionnaireJson(h.adminToken, templateJson)
    assertEquals("sample_science_quiz_1", dashboard.examId)
    assertEquals("General Science Midterm (Sample Template)", dashboard.examTitle)
    assertEquals("SCI2026", dashboard.joinCode)
    assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)

    // Import sample roster and start the imported exam
    val rosterImport = h.engine.importRosterCsv(
      h.adminToken,
      RosterCsvImportRequest(csvText = TeacherTemplates.sampleRosterCsv()),
    )
    assertEquals(4, rosterImport.importedCount)
    h.engine.startExam(h.adminToken)

    // Importing a new exam questionnaire while ACTIVE must fail with 409
    val activeErr = expectEngineException {
      h.engine.importExamQuestionnaireJson(h.adminToken, templateJson)
    }
    assertEquals(409, activeErr.httpStatus)

    // Student logs in with template join code & sample PIN, verifies no answer keys leak
    val login = h.engine.login(LoginRequest("SCI2026", "S-1001", "482910", 1), "10.0.0.5")
    val studentBearer = "Bearer ${login.sessionToken}"
    h.engine.confirmIdentity(studentBearer)

    val studentForbidden = expectEngineException {
      h.engine.importExamQuestionnaireJson(studentBearer, templateJson)
    }
    assertEquals(403, studentForbidden.httpStatus)
    assertEquals(ErrorCode.FORBIDDEN, studentForbidden.error.code)

    val studentExam = h.engine.getExam(studentBearer)
    assertEquals(5, studentExam.questions.size)
    val serialized = CanonicalJson.wireJson.encodeToString(ExamPayload.serializer(), studentExam)
    assertFalse(serialized.contains("answerKey"))
    assertFalse(serialized.contains("correctOptionId"))
    assertFalse(serialized.contains("acceptedAnswers"))

    // Submit answers covering all 5 questions (q1-q4 auto-graded, q5 manual review)
    h.engine.submitAnswers(
      studentBearer,
      2048,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("t1", "sample_science_quiz_1", login.sessionId, "q1", 1, 100, 1, SingleChoicePayload(selected = "b")),
          AnswerEvent("t2", "sample_science_quiz_1", login.sessionId, "q2", 2, 101, 1, MultipleSelectPayload(selected = listOf("a", "c"))),
          AnswerEvent("t3", "sample_science_quiz_1", login.sessionId, "q3", 3, 102, 1, TrueFalsePayload(value = true)),
          AnswerEvent("t4", "sample_science_quiz_1", login.sessionId, "q4", 4, 103, 1, ShortAnswerPayload(text = "na")),
          AnswerEvent("t5", "sample_science_quiz_1", login.sessionId, "q5", 5, 104, 1, ShortAnswerPayload(text = "Sunlight powers chlorophyll.")),
        ),
      ),
    )
    h.engine.submitExam(studentBearer, SubmissionRequest(login.sessionId, "sub-template-1"))

    val report = h.engine.getResultsReport(h.adminToken)
    val ana = report.studentResults.first { it.studentId == "S-1001" }
    assertEquals(7.0, ana.earnedPoints, 0.001)
    assertEquals(10.0, ana.possiblePoints, 0.001)
    assertEquals(4, ana.correctCount)
    assertEquals(1, ana.manualReviewCount)
  }

  @Test
  fun `ExamQuestionnaireParser rejects invalid JSON, mismatched answer keys, and oversized payloads`() {
    val invalidSyntax = expectEngineException {
      ExamQuestionnaireParser.parse("{ not valid json", "fallback_1")
    }
    assertEquals(400, invalidSyntax.httpStatus)
    assertEquals(ErrorCode.VALIDATION_FAILED, invalidSyntax.error.code)

    val badAnswerKeyJson = """
      {
        "templateVersion": 1,
        "title": "Bad Key Test",
        "joinCode": "TEST01",
        "durationMinutes": 30,
        "questions": [
          {
            "questionId": "q1",
            "type": "SINGLE_CHOICE",
            "prompt": "Pick A",
            "points": 1.0,
            "options": [
              { "optionId": "a", "text": "Option A" },
              { "optionId": "b", "text": "Option B" }
            ],
            "answerKey": { "correctOptionId": "z" }
          }
        ]
      }
    """.trimIndent()
    val badKeyErr = expectEngineException {
      ExamQuestionnaireParser.parse(badAnswerKeyJson, "fallback_2")
    }
    assertEquals(400, badKeyErr.httpStatus)
    assertTrue(badKeyErr.error.message.contains("does not match any optionId"))

    val oversized = " ".repeat(ExamQuestionnaireParser.MAX_EXAM_JSON_BYTES + 10)
    val sizeErr = expectEngineException {
      ExamQuestionnaireParser.parse(oversized, "fallback_3")
    }
    assertEquals(400, sizeErr.httpStatus)
    assertTrue(sizeErr.error.message.contains("too large"))
  }
}
