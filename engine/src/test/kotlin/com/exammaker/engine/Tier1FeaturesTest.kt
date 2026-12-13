package com.exammaker.engine

import com.exammaker.engine.backup.ExamBackupService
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
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.TeacherAlertType
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import com.exammaker.engine.teacher.QuestionCsvParser
import com.exammaker.engine.teacher.ReviewDocumentBlock
import com.exammaker.engine.teacher.ReviewDocumentBuilder
import com.exammaker.engine.teacher.ReviewItemResult
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherMessageCreate
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Tier1FeaturesTest {

  private data class Harness(
    val store: InMemoryExamStore,
    val clock: MutableTestClock,
    val engine: ExamEngine,
    val adminToken: String,
    val pinHasher: Pbkdf2HmacSha256PinHasher,
    val keyProvider: InMemoryReceiptKeyProvider,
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

  private fun createHarness(): Harness {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 11).toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_tier1",
        title = "World Science Midterm",
        joinCode = "SCI404",
        defaultDurationMs = 60 * 60_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Capital of Egypt?",
            points = 2.0,
            options = listOf(
              ServerOption("opt_1", "Cairo"),
              ServerOption("opt_2", "Alexandria"),
              ServerOption("opt_3", "Giza"),
            ),
            answerKey = AnswerKey.SingleChoice("opt_1"),
          ),
          ServerQuestion(
            questionId = "q2",
            type = QuestionType.MULTIPLE_SELECT,
            prompt = "Select prime numbers.",
            points = 2.0,
            options = listOf(
              ServerOption("opt_1", "2"),
              ServerOption("opt_2", "3"),
              ServerOption("opt_3", "4"),
            ),
            answerKey = AnswerKey.MultipleSelect(setOf("opt_1", "opt_2")),
          ),
          ServerQuestion(
            questionId = "q3",
            type = QuestionType.TRUE_FALSE,
            prompt = "Sound travels faster in water than in air.",
            points = 1.0,
            answerKey = AnswerKey.TrueFalse(true),
          ),
          ServerQuestion(
            questionId = "q4",
            type = QuestionType.SHORT_ANSWER,
            prompt = "Write an essay in Arabic and English.",
            points = 5.0,
            answerKey = AnswerKey.ShortAnswer(acceptedAnswers = emptySet()),
          ),
          ServerQuestion(
            questionId = "q5",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Unanswered sample question?",
            points = 1.0,
            options = listOf(
              ServerOption("opt_1", "Yes"),
              ServerOption("opt_2", "No"),
            ),
            answerKey = AnswerKey.SingleChoice("opt_1"),
          ),
        ),
      ),
    )

    fun addStudent(id: String, name: String, section: String, pin: String) {
      val salt = pinHasher.newSaltHex()
      val hash = pinHasher.hashPin(pin, salt)
      store.upsert(
        RosterEntry(
          studentId = id,
          displayName = name,
          section = section,
          pinHashHex = hash,
          pinSaltHex = salt,
        ),
      )
    }

    addStudent("S1", "Amina Youssef", "Sec-A", "123456")
    addStudent("S2", "Tariq Mansour", "Sec-A", "234567")
    addStudent("S3", "Lina Haddad", "Sec-B", "345678")

    val adminToken = "admin_tok_tier1_secret_value"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 24 * 3_600_000L,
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

    return Harness(store, clock, engine, "Bearer $adminToken", pinHasher, keyProvider)
  }

  private fun loginAndConfirm(h: Harness, studentId: String, pin: String, device: String): Pair<String, String> {
    val login = h.engine.login(
      request = LoginRequest(
        joinCode = "SCI404",
        studentId = studentId,
        pin = pin,
        clientApiVersion = 1,
      ),
      clientKey = device,
    )
    h.engine.confirmIdentity("Bearer ${login.sessionToken}")
    return "Bearer ${login.sessionToken}" to login.sessionId
  }

  // ==================== FEATURE 1: STUDENT REVIEW ====================

  @Test
  fun `student review omits correct answers and score by default and respects each flag independently`() {
    val h = createHarness()
    h.engine.startExam(h.adminToken)
    val (tok1, sid1) = loginAndConfirm(h, "S1", "123456", "dev_1")

    val longArabicAndEnglish = buildString {
      append("مرحبا بالعالم - الإجابة الطويلة: ")
      repeat(240) { idx -> append("Sentence $idx about cellular respiration. ") }
    }.take(5_000)

    h.engine.submitAnswers(
      bearerToken = tok1,
      rawBodyBytes = 6_000,
      request = AnswerBatchRequest(
        events = listOf(
          AnswerEvent("ev1", "exam_tier1", sid1, "q1", 1, h.clock.nowMs(), 1, SingleChoicePayload("opt_1")),
          AnswerEvent("ev2", "exam_tier1", sid1, "q2", 2, h.clock.nowMs(), 1, MultipleSelectPayload(listOf("opt_1", "opt_3"))),
          AnswerEvent("ev3", "exam_tier1", sid1, "q3", 3, h.clock.nowMs(), 1, TrueFalsePayload(true)),
          AnswerEvent("ev4", "exam_tier1", sid1, "q4", 4, h.clock.nowMs(), 1, ShortAnswerPayload(longArabicAndEnglish)),
        ),
      ),
    )
    h.engine.submitExam(tok1, SubmissionRequest(sid1, "sub_s1_1"))

    // Default: both flags false
    val defaultReview = h.engine.getStudentReview(h.adminToken, "S1")
    assertFalse(defaultReview.includesCorrectAnswers)
    assertFalse(defaultReview.includesScore)
    assertNull(defaultReview.earnedPoints)
    assertNull(defaultReview.possiblePoints)
    assertEquals(5, defaultReview.items.size)
    defaultReview.items.forEach { item ->
      assertNull(item.correctAnswerDisplay)
      assertNull(item.result)
      assertNull(item.pointsEarned)
      assertNull(item.pointsPossible)
    }
    assertEquals("opt_1) Cairo", defaultReview.items[0].studentAnswerDisplay)
    assertEquals("opt_1) 2, opt_3) 4", defaultReview.items[1].studentAnswerDisplay)
    assertEquals("True", defaultReview.items[2].studentAnswerDisplay)
    assertEquals(longArabicAndEnglish, defaultReview.items[3].studentAnswerDisplay)
    assertFalse(defaultReview.items[4].answered)
    assertEquals("", defaultReview.items[4].studentAnswerDisplay)

    // Verify no PIN, token, or private key ever appears in serialized review JSON
    val serialized = Json.encodeToString(StudentReview.serializer(), defaultReview)
    assertFalse(serialized.contains("123456"))
    assertFalse(serialized.contains(tok1))
    assertFalse(serialized.contains(h.adminToken))

    // Only correct answers
    val correctOnly = h.engine.getStudentReview(h.adminToken, "S1", includeCorrectAnswers = true, includeScore = false)
    assertTrue(correctOnly.includesCorrectAnswers)
    assertFalse(correctOnly.includesScore)
    assertNull(correctOnly.earnedPoints)
    assertEquals("opt_1) Cairo", correctOnly.items[0].correctAnswerDisplay)
    assertEquals("opt_1) 2, opt_2) 3", correctOnly.items[1].correctAnswerDisplay)
    assertEquals("True", correctOnly.items[2].correctAnswerDisplay)
    assertNull(correctOnly.items[0].result)

    // Only score
    val scoreOnly = h.engine.getStudentReview(h.adminToken, "S1", includeCorrectAnswers = false, includeScore = true)
    assertFalse(scoreOnly.includesCorrectAnswers)
    assertTrue(scoreOnly.includesScore)
    assertEquals(3.0, scoreOnly.earnedPoints!!, 0.001)
    assertEquals(11.0, scoreOnly.possiblePoints!!, 0.001)
    assertEquals(ReviewItemResult.CORRECT, scoreOnly.items[0].result)
    assertEquals(ReviewItemResult.INCORRECT, scoreOnly.items[1].result)
    assertEquals(ReviewItemResult.CORRECT, scoreOnly.items[2].result)
    assertEquals(ReviewItemResult.NEEDS_MANUAL_REVIEW, scoreOnly.items[3].result)
    assertEquals(ReviewItemResult.UNANSWERED, scoreOnly.items[4].result)
    assertNull(scoreOnly.items[0].correctAnswerDisplay)

    // Multi-page layout document preserves every character of the 5,000-char Arabic+English answer
    val doc = ReviewDocumentBuilder.build(defaultReview)
    assertTrue("Expected >1 pages for 5000-char answer, got ${doc.pages.size}", doc.pages.size > 1)
    val allAnswerChunks = doc.pages.flatMap { it.blocks }.filterIsInstance<ReviewDocumentBlock.StudentAnswerChunk>()
    val reconstructedLong = allAnswerChunks
      .filter { it.text.contains("مرحبا") || it.text.contains("cellular respiration") || it.isContinuation }
      .joinToString("") { it.text }
    assertEquals(longArabicAndEnglish, reconstructedLong)
    assertTrue(doc.pages.first().footer.privacyNotice.contains("Personal student data"))

    // Student with no submission -> 404
    val notFound = expectEngineException { h.engine.getStudentReview(h.adminToken, "S2") }
    assertEquals(404, notFound.httpStatus)
    assertEquals(ErrorCode.NOT_FOUND, notFound.error.code)

    // Student token rejected with 403 FORBIDDEN
    val forbidden = expectEngineException { h.engine.getStudentReview(tok1, "S1") }
    assertEquals(403, forbidden.httpStatus)
    assertEquals(ErrorCode.FORBIDDEN, forbidden.error.code)
  }

  // ==================== FEATURE 2: TEACHER BROADCAST MESSAGES ====================

  @Test
  fun `broadcast messages enforce visibility, paging, sanitization, rate limits, exam status, and audit privacy`() {
    val h = createHarness()

    // Rejected before exam starts (409)
    val notStarted = expectEngineException {
      h.engine.sendTeacherMessage(
        h.adminToken,
        TeacherMessageCreate("Hello", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
      )
    }
    assertEquals(409, notStarted.httpStatus)

    h.engine.startExam(h.adminToken)
    val (tok1, sid1) = loginAndConfirm(h, "S1", "123456", "dev_1")
    val (tok2, _) = loginAndConfirm(h, "S2", "234567", "dev_2")
    val (tok3, sid3) = loginAndConfirm(h, "S3", "345678", "dev_3")

    // 281 chars rejected with 422
    val tooLong = expectEngineException {
      h.engine.sendTeacherMessage(
        h.adminToken,
        TeacherMessageCreate("x".repeat(281), MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
      )
    }
    assertEquals(422, tooLong.httpStatus)

    // Send ALL message with HTML literal and control characters
    val rawHtmlWithControl = "<b>Notice</b>\u0000\u0007 Check Q3\nStay seated"
    val sentAll = h.engine.sendTeacherMessage(
      h.adminToken,
      TeacherMessageCreate(rawHtmlWithControl, MessageSeverity.WARNING, MessageTarget(MessageTargetType.ALL)),
    )
    assertEquals(1, sentAll.messageSeq)
    assertEquals(3, sentAll.recipientCount)

    // Rate limit within 5 seconds -> 429
    val rateLimited = expectEngineException {
      h.engine.sendTeacherMessage(
        h.adminToken,
        TeacherMessageCreate("Too fast", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
      )
    }
    assertEquals(429, rateLimited.httpStatus)
    assertEquals(ErrorCode.RATE_LIMITED, rateLimited.error.code)

    // Advance 5s -> SECTION message (Sec-A only)
    h.clock.advanceByMs(5_000L)
    val sentSecA = h.engine.sendTeacherMessage(
      h.adminToken,
      TeacherMessageCreate("Sec-A quiet please", MessageSeverity.INFO, MessageTarget(MessageTargetType.SECTION, section = "Sec-A")),
    )
    assertEquals(2, sentSecA.messageSeq)
    assertEquals(2, sentSecA.recipientCount)

    // Pause exam -> messages still allowed during PAUSED
    h.engine.pauseExam(h.adminToken)
    h.clock.advanceByMs(5_000L)
    val sentStudent = h.engine.sendTeacherMessage(
      h.adminToken,
      TeacherMessageCreate("Direct note to S3", MessageSeverity.INFO, MessageTarget(MessageTargetType.STUDENT, studentId = "S3")),
    )
    assertEquals(3, sentStudent.messageSeq)
    assertEquals(1, sentStudent.recipientCount)

    // Verify visibility per student & literal HTML + stripped ISO control chars
    val msgsS1 = h.engine.getStudentMessages(tok1, afterSeq = 0)
    assertEquals(listOf(1, 2), msgsS1.messages.map { it.messageSeq })
    assertEquals("<b>Notice</b> Check Q3Stay seated", msgsS1.messages[0].text)
    assertEquals(2, msgsS1.latestMessageSeq)
    assertFalse(msgsS1.hasMore)

    val msgsS2 = h.engine.getStudentMessages(tok2, afterSeq = 0)
    assertEquals(listOf(1, 2), msgsS2.messages.map { it.messageSeq })

    val msgsS3 = h.engine.getStudentMessages(tok3, afterSeq = 0)
    assertEquals(listOf(1, 3), msgsS3.messages.map { it.messageSeq })
    assertEquals(3, msgsS3.latestMessageSeq)

    // Heartbeat reports latest visible messageSeq
    val hb1 = h.engine.heartbeat(tok1, HeartbeatRequest(sid1, 0))
    assertEquals(2, hb1.latestMessageSeq)
    val hb3 = h.engine.heartbeat(tok3, HeartbeatRequest(sid3, 0))
    assertEquals(3, hb3.latestMessageSeq)

    // Reconnecting student retrieves missed messages via afterSeq=1
    val missedS3 = h.engine.getStudentMessages(tok3, afterSeq = 1)
    assertEquals(listOf(3), missedS3.messages.map { it.messageSeq })

    // Audit log must NOT contain message text
    val auditEntries = h.store.listAuditEntries()
    val msgAudits = auditEntries.filter { it.eventType == "TEACHER_MESSAGE_SENT" }
    assertEquals(3, msgAudits.size)
    msgAudits.forEach { entry ->
      assertFalse(entry.summary.contains("<b>Notice</b>"))
      assertFalse(entry.summary.contains("Sec-A quiet please"))
      assertFalse(entry.summary.contains("Direct note to S3"))
    }

    // Paging > 50 messages
    h.engine.resumeExam(h.adminToken)
    repeat(55) { idx ->
      h.clock.advanceByMs(5_000L)
      h.engine.sendTeacherMessage(
        h.adminToken,
        TeacherMessageCreate("Msg #$idx", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
      )
    }
    val page1 = h.engine.getStudentMessages(tok1, afterSeq = 0)
    assertEquals(50, page1.messages.size)
    assertTrue(page1.hasMore)
    val lastSeqPage1 = page1.messages.last().messageSeq
    val page2 = h.engine.getStudentMessages(tok1, afterSeq = lastSeqPage1)
    assertEquals(7, page2.messages.size) // 2 original visible to S1 + 55 ALL = 57 -> 50 + 7
    assertFalse(page2.hasMore)

    // Cross-token checks
    assertEquals(403, expectEngineException {
      h.engine.sendTeacherMessage(tok1, TeacherMessageCreate("hack", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)))
    }.httpStatus)
    assertEquals(403, expectEngineException {
      h.engine.getStudentMessages(h.adminToken, afterSeq = 0)
    }.httpStatus)

    // Ended exam rejects broadcast with 409
    h.engine.endExam(h.adminToken)
    h.clock.advanceByMs(5_000L)
    assertEquals(409, expectEngineException {
      h.engine.sendTeacherMessage(h.adminToken, TeacherMessageCreate("After end", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)))
    }.httpStatus)
  }

  // ==================== FEATURE 3: STUDENT HELP REQUESTS ====================

  @Test
  fun `help requests handle idempotency, single open limit, rate limit, resolve, heartbeat, alerts, and auto-resolve on end`() {
    val h = createHarness()
    h.engine.startExam(h.adminToken)
    val (tok1, sid1) = loginAndConfirm(h, "S1", "123456", "dev_1")
    val (tok2, _) = loginAndConfirm(h, "S2", "234567", "dev_2")

    // Before any request -> GET returns 404
    assertEquals(404, expectEngineException { h.engine.getStudentHelpRequest(tok1) }.httpStatus)
    assertFalse(h.engine.heartbeat(tok1, HeartbeatRequest(sid1, 0)).helpRequestOpen)

    // Create help request
    val req1 = h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_s1_1", HelpRequestKind.NEED_HELP))
    assertEquals("req_s1_1", req1.requestId)
    assertEquals(HelpRequestStatus.OPEN, req1.status)
    assertTrue(h.engine.heartbeat(tok1, HeartbeatRequest(sid1, 0)).helpRequestOpen)
    assertEquals(1, h.engine.getLiveDashboard(h.adminToken).openHelpRequestCount)

    // Teacher alert raised
    assertTrue(h.store.listAlerts().any { it.type == TeacherAlertType.HELP_REQUEST && it.studentId == "S1" })

    // Idempotent retry with same requestId -> same response
    val retry1 = h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_s1_1", HelpRequestKind.NEED_HELP))
    assertEquals(req1.requestId, retry1.requestId)
    assertEquals(req1.createdAtMs, retry1.createdAtMs)

    // Second request with different requestId while OPEN -> returns existing OPEN request
    val secondWhileOpen = h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_s1_2", HelpRequestKind.TECHNICAL_PROBLEM))
    assertEquals("req_s1_1", secondWhileOpen.requestId)
    assertEquals(HelpRequestKind.NEED_HELP, secondWhileOpen.kind)

    // S2 opens a help request later -> list is oldest first
    h.clock.advanceByMs(2_000L)
    h.engine.createHelpRequest(tok2, HelpRequestCreateRequest("req_s2_1", HelpRequestKind.TECHNICAL_PROBLEM))
    val openList = h.engine.listHelpRequests(h.adminToken, "OPEN")
    assertEquals(listOf("req_s1_1", "req_s2_1"), openList.requests.map { it.requestId })

    // Resolve S1's request
    val resolved1 = h.engine.resolveHelpRequest(h.adminToken, "req_s1_1")
    assertEquals(HelpRequestStatus.RESOLVED, resolved1.status)
    assertNotNull(resolved1.resolvedAtMs)
    assertFalse(h.engine.heartbeat(tok1, HeartbeatRequest(sid1, 0)).helpRequestOpen)
    assertEquals(HelpRequestStatus.RESOLVED, h.engine.getStudentHelpRequest(tok1).status)

    // Rate limit: S1 tries again 2s after first request (< 30s) -> 429
    val rateLimited = expectEngineException {
      h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_s1_3", HelpRequestKind.NEED_HELP))
    }
    assertEquals(429, rateLimited.httpStatus)

    // After 30s -> succeeds
    h.clock.advanceByMs(30_000L)
    val req1Again = h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_s1_3", HelpRequestKind.NEED_HELP))
    assertEquals("req_s1_3", req1Again.requestId)
    assertEquals(2, h.engine.listHelpRequests(h.adminToken, "OPEN").requests.size)

    // Cross-token checks
    assertEquals(403, expectEngineException { h.engine.listHelpRequests(tok1, "OPEN") }.httpStatus)
    assertEquals(403, expectEngineException { h.engine.resolveHelpRequest(tok1, "req_s2_1") }.httpStatus)
    assertEquals(403, expectEngineException {
      h.engine.createHelpRequest(h.adminToken, HelpRequestCreateRequest("bad", HelpRequestKind.NEED_HELP))
    }.httpStatus)

    // endExam auto-resolves remaining open help requests
    h.engine.endExam(h.adminToken)
    assertEquals(0, h.engine.listHelpRequests(h.adminToken, "OPEN").requests.size)
    assertEquals(3, h.engine.listHelpRequests(h.adminToken, "RESOLVED").requests.size)
    assertEquals(3, h.engine.listHelpRequests(h.adminToken, "ALL").requests.size)
  }

  // ==================== FEATURE 4: QUESTION CSV IMPORT ====================

  @Test
  fun `question CSV parser handles all 4 types, BOM, semicolon, multiline quotes, formula literals, Arabic, dryRun, and all validation errors`() {
    val h = createHarness()

    // 1. Sample template starts with UTF-8 BOM and parses with 0 errors (4 sample questions: 1 of each type)
    val template = h.engine.getQuestionCsvTemplate(h.adminToken)
    assertTrue(template.startsWith("\uFEFF"))
    val templatePreview = h.engine.importQuestionsCsv(h.adminToken, QuestionCsvImportRequest(template, dryRun = true))
    assertTrue(templatePreview.dryRun)
    assertTrue(templatePreview.errors.isEmpty())
    assertEquals(4, templatePreview.importedCount)

    // 2. Dry run does not mutate exam questions
    assertEquals("q1", h.store.getExamDefinition()!!.questions.first().questionId)

    // 3. Full feature CSV: BOM, semicolon separator, quoted newlines/commas, leading =/+/-/@ literal, Arabic, multiple short answers
    val richCsv = "\uFEFFquestion_id;type;prompt;points;option_1;option_2;option_3;option_4;option_5;option_6;correct\n" +
      "csv_1;SINGLE_CHOICE;\"=SUM(A1:A2) - ما هي عاصمة مصر؟\nاختر إجابة واحدة\";2;القاهرة;الإسكندرية;الجيزة;;;;1\n" +
      "csv_2;MULTIPLE_SELECT;\"Select, with comma, primes\";3;2;3;4;5;;;1|2|4\n" +
      "csv_3;TRUE_FALSE;+1 is positive;1;;;;;;;TRUE\n" +
      "csv_4;SHORT_ANSWER;-What is H2O?;2;;;;;;;water|H2O\n" +
      "csv_5;SHORT_ANSWER;@Explain gravity;4;;;;;;;\n"

    val importResult = h.engine.importQuestionsCsv(h.adminToken, QuestionCsvImportRequest(richCsv, dryRun = false))
    assertFalse(importResult.dryRun)
    assertTrue(importResult.errors.isEmpty())
    assertEquals(5, importResult.importedCount)

    val savedQuestions = h.store.getExamDefinition()!!.questions
    assertEquals(5, savedQuestions.size)
    // Verify literal leading characters preserved (no quote prefix added!)
    assertTrue(savedQuestions[0].prompt.startsWith("=SUM(A1:A2)"))
    assertTrue(savedQuestions[0].prompt.contains("ما هي عاصمة مصر؟\nاختر إجابة واحدة"))
    assertEquals(listOf("opt_1", "opt_2", "opt_3"), savedQuestions[0].options!!.map { it.optionId })
    assertEquals(AnswerKey.SingleChoice("opt_1"), savedQuestions[0].answerKey)
    assertEquals(AnswerKey.MultipleSelect(setOf("opt_1", "opt_2", "opt_4")), savedQuestions[1].answerKey)
    assertEquals("+1 is positive", savedQuestions[2].prompt)
    assertEquals(AnswerKey.TrueFalse(true), savedQuestions[2].answerKey)
    assertEquals(AnswerKey.ShortAnswer(setOf("water", "H2O")), savedQuestions[3].answerKey)
    assertNull(savedQuestions[4].answerKey)

    // 4. Error cases: missing column, unknown type, <2 options, gap in options, out-of-range correct, bad TF, duplicate id, invalid points
    val missingCol = QuestionCsvParser.parse("question_id,type,prompt\nq1,TRUE_FALSE,Hi")
    assertTrue(missingCol.errors.any { it.row == 1 && it.column == "correct" })

    val badRowsCsv = """
      question_id,type,prompt,points,option_1,option_2,option_3,option_4,option_5,option_6,correct
      e1,UNKNOWN_TYPE,Bad type,1,,,,,,,
      e2,SINGLE_CHOICE,Too few options,1,Only one,,,,,,1
      e3,SINGLE_CHOICE,Option gap,1,A,B,,D,,,1
      e4,SINGLE_CHOICE,Correct out of range,1,A,B,,,,,3
      e5,TRUE_FALSE,Bad TF value,1,,,,,,,MAYBE
      e6,SHORT_ANSWER,Bad points,-1,,,,,,,ans
      e7,SHORT_ANSWER,Good row,1,,,,,,,ok
      e7,SHORT_ANSWER,Duplicate ID,1,,,,,,,ok
    """.trimIndent()
    val parsedBad = h.engine.importQuestionsCsv(h.adminToken, QuestionCsvImportRequest(badRowsCsv, dryRun = false))
    assertEquals(0, parsedBad.importedCount)
    assertTrue(parsedBad.errors.any { it.row == 2 && it.column == "type" })
    assertTrue(parsedBad.errors.any { it.row == 3 && it.column == "option_2" })
    assertTrue(parsedBad.errors.any { it.row == 4 && it.column == "option_3" })
    assertTrue(parsedBad.errors.any { it.row == 5 && it.column == "correct" })
    assertTrue(parsedBad.errors.any { it.row == 6 && it.column == "correct" })
    assertTrue(parsedBad.errors.any { it.row == 7 && it.column == "points" })
    assertTrue(parsedBad.errors.any { it.row == 9 && it.column == "question_id" })
    // All-or-nothing: previous 5 questions remain intact
    assertEquals("csv_1", h.store.getExamDefinition()!!.questions.first().questionId)

    // 5. >500 rows rejected
    val over500 = buildString {
      append("question_id,type,prompt,points,option_1,option_2,option_3,option_4,option_5,option_6,correct\n")
      repeat(501) { i -> append("q_$i,TRUE_FALSE,Prompt $i,1,,,,,,,TRUE\n") }
    }
    val over500Res = QuestionCsvParser.parse(over500)
    assertTrue(over500Res.errors.any { it.message.contains("500") })

    // 6. Import after exam start -> 409
    h.engine.startExam(h.adminToken)
    val afterStart = expectEngineException {
      h.engine.importQuestionsCsv(h.adminToken, QuestionCsvImportRequest(template, dryRun = false))
    }
    assertEquals(409, afterStart.httpStatus)
  }

  // ==================== BACKUP ROUND-TRIP (MESSAGES + HELP REQUESTS) ====================

  @Test
  fun `encrypted backup round-trip preserves teacher messages and help requests`() {
    val h = createHarness()
    h.engine.startExam(h.adminToken)
    val (tok1, _) = loginAndConfirm(h, "S1", "123456", "dev_1")
    h.engine.sendTeacherMessage(
      h.adminToken,
      TeacherMessageCreate("Backup test announcement", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
    )
    h.engine.createHelpRequest(tok1, HelpRequestCreateRequest("req_backup_1", HelpRequestKind.NEED_HELP))

    val backupService = ExamBackupService(
      txRunner = h.store,
      examRepository = h.store,
      rosterRepository = h.store,
      sessionRepository = h.store,
      submissionRepository = h.store,
      auditRepository = h.store,
      teacherAlertRepository = h.store,
      lifecycleEventRepository = h.store,
      snapshotPort = h.store,
      clock = h.clock,
      kdfIterations = 1_000,
    )
    val exported = backupService.exportEncryptedBackup("StrongBackupPassphrase123!")

    // Restore into a fresh InMemoryExamStore
    val restoredStore = InMemoryExamStore()
    val restoreService = ExamBackupService(
      txRunner = restoredStore,
      examRepository = restoredStore,
      rosterRepository = restoredStore,
      sessionRepository = restoredStore,
      submissionRepository = restoredStore,
      auditRepository = restoredStore,
      teacherAlertRepository = restoredStore,
      lifecycleEventRepository = restoredStore,
      snapshotPort = restoredStore,
      clock = h.clock,
      kdfIterations = 1_000,
    )
    restoreService.restoreEncryptedBackup(exported.encryptedBytes, "StrongBackupPassphrase123!")

    val restoredMsgs = restoredStore.exportAllTeacherMessages()
    val restoredReqs = restoredStore.exportAllHelpRequests()
    assertEquals(1, restoredMsgs.size)
    assertEquals("Backup test announcement", restoredMsgs[0].text)
    assertEquals(1, restoredReqs.size)
    assertEquals("req_backup_1", restoredReqs[0].requestId)
    assertEquals(HelpRequestStatus.OPEN, restoredReqs[0].status)
  }
}
