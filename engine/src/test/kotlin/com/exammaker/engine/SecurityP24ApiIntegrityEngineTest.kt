package com.exammaker.engine

import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.Clock
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2 Workstream P2.4 (`SEC-P2.4-01` .. `SEC-P2.4-03`) pure-JVM engine regression tests.
 */
class SecurityP24ApiIntegrityEngineTest {

  private class MutableClock(var now: Long = 1_760_000_000_000L) : Clock {
    override fun nowMs(): Long = now
  }

  private fun buildHarness(
    assets: Map<String, ExamAsset> = mapOf(
      "diagram1.png" to ExamAsset("diagram1.png", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)),
    ),
  ): Triple<ExamEngine, InMemoryExamStore, String> {
    val clock = MutableClock()
    val store = InMemoryExamStore()
    val hasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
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
      pinHasher = hasher,
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
      clock = clock,
    )
    engine.setupAdminPassword("TeacherSec!2026")
    val adminToken = engine.loginAdmin("TeacherSec!2026", "127.0.0.1").adminToken

    val exam = ExamDefinition(
      examId = "exam-p24",
      title = "P2.4 Integrity Exam",
      joinCode = "SEC424",
      defaultDurationMs = 30 * 60_000L,
      questions = listOf(
        ServerQuestion(
          questionId = "q1",
          type = QuestionType.SINGLE_CHOICE,
          prompt = "What is shown in diagram1?",
          assetIds = listOf("diagram1.png"),
          options = listOf(
            ServerOption("a", "Option A"),
            ServerOption("b", "Option B"),
          ),
          answerKey = AnswerKey.SingleChoice("a"),
        ),
      ),
      assets = assets,
    )
    store.saveExamDefinition(exam)
    store.saveRuntimeState(ExamRuntimeState(status = ExamStatus.NOT_STARTED))

    val salt = hasher.newSaltHex()
    store.upsert(
      RosterEntry(
        studentId = "S100",
        displayName = "Alice",
        pinHashHex = hasher.hashPin("123456", salt),
        pinSaltHex = salt,
      ),
    )
    return Triple(engine, store, adminToken)
  }

  @Test
  fun `SEC-P2_4-01 getAsset enforces ACTIVE-only exam state matching getExam`() {
    val (engine, _, adminToken) = buildHarness()
    val login = engine.login(
      LoginRequest(studentId = "S100", pin = "123456", joinCode = "SEC424", clientApiVersion = 1),
      clientKey = "192.168.1.50",
    )
    engine.confirmIdentity("Bearer ${login.sessionToken}")

    // 1. NOT_STARTED -> 409 EXAM_NOT_STARTED
    val notStarted = assertThrows(EngineException::class.java) {
      engine.getAsset("Bearer ${login.sessionToken}", "diagram1.png")
    }
    assertEquals(409, notStarted.httpStatus)
    assertEquals(ErrorCode.EXAM_NOT_STARTED, notStarted.error.code)

    // 2. ACTIVE -> 200 OK
    engine.startExam(adminToken)
    val asset = engine.getAsset("Bearer ${login.sessionToken}", "diagram1.png")
    assertEquals("image/png", asset.contentType)
    assertEquals(4, asset.bytes.size)

    // 3. PAUSED -> 409 EXAM_PAUSED
    engine.pauseExam(adminToken)
    val paused = assertThrows(EngineException::class.java) {
      engine.getAsset("Bearer ${login.sessionToken}", "diagram1.png")
    }
    assertEquals(409, paused.httpStatus)
    assertEquals(ErrorCode.EXAM_PAUSED, paused.error.code)

    // 4. ENDED -> 409 EXAM_ENDED
    engine.endExam(adminToken)
    val ended = assertThrows(EngineException::class.java) {
      engine.getAsset("Bearer ${login.sessionToken}", "diagram1.png")
    }
    assertEquals(409, ended.httpStatus)
    assertEquals(ErrorCode.EXAM_ENDED, ended.error.code)
  }

  @Test
  fun `SEC-P2_4-02 default join codes are randomized via SecureRandom and never static EXAM2026 or EXM843`() {
    val generated = (1..25).map { ExamEngine.generateRandomJoinCode() }.toSet()
    assertTrue("Expected high diversity across random 6-char join codes", generated.size >= 20)
    generated.forEach { code ->
      assertEquals(6, code.length)
      assertNotEquals("EXAM2026", code)
      assertNotEquals("EXM843", code)
      assertFalse("Ambiguous chars (0/O/1/I/L) should not appear in '$code'", code.any { it in "0O1IL" })
    }

    // Importing questions CSV onto an empty host creates a random joinCode instead of static EXAM2026
    val store = InMemoryExamStore()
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
      pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000),
      receiptKeyProvider = InMemoryReceiptKeyProvider(),
    )
    engine.setupAdminPassword("TeacherSec!2026")
    val adminToken = engine.loginAdmin("TeacherSec!2026", "127.0.0.1").adminToken
    val csv = """
      type,prompt,option_1,option_2,option_3,option_4,option_5,option_6,correct,points,question_id
      SINGLE_CHOICE,"2 + 2 = ?",3,4,5,6,,,2,1,q1
    """.trimIndent()
    val res = engine.importQuestionsCsv(adminToken, QuestionCsvImportRequest(csvText = csv, dryRun = false))
    assertEquals(1, res.importedCount)
    val savedExam = store.getExamDefinition()
    assertNotNull(savedExam)
    assertEquals(6, savedExam!!.joinCode.length)
    assertNotEquals("EXAM2026", savedExam.joinCode)
    assertNotEquals("EXM843", savedExam.joinCode)
  }

  @Test
  fun `SEC-P2_4-03 getAsset allows safe raster image MIME types and rejects HTML, SVG, or malformed MIME`() {
    val (engine, _, adminToken) = buildHarness(
      assets = mapOf(
        "ok_png" to ExamAsset("ok_png", "IMAGE/PNG; charset=binary", byteArrayOf(1, 2, 3)),
        "ok_jpg" to ExamAsset("ok_jpg", "image/jpeg", byteArrayOf(4, 5, 6)),
        "ok_webp" to ExamAsset("ok_webp", "image/webp", byteArrayOf(7, 8, 9)),
        "bad_html" to ExamAsset("bad_html", "text/html", "<script>alert(1)</script>".toByteArray()),
        "bad_svg" to ExamAsset("bad_svg", "image/svg+xml", "<svg onload=alert(1)/>".toByteArray()),
        "bad_malformed" to ExamAsset("bad_malformed", "not a valid/mime/type;;;", byteArrayOf(0)),
      ),
    )
    engine.startExam(adminToken)
    val login = engine.login(
      LoginRequest(studentId = "S100", pin = "123456", joinCode = "SEC424", clientApiVersion = 1),
      clientKey = "192.168.1.50",
    )
    engine.confirmIdentity("Bearer ${login.sessionToken}")
    val bearer = "Bearer ${login.sessionToken}"

    assertEquals("image/png", engine.getAsset(bearer, "ok_png").contentType)
    assertEquals("image/jpeg", engine.getAsset(bearer, "ok_jpg").contentType)
    assertEquals("image/webp", engine.getAsset(bearer, "ok_webp").contentType)

    assertNull(ExamEngine.normalizeAllowedAssetMimeType("text/html"))
    assertNull(ExamEngine.normalizeAllowedAssetMimeType("image/svg+xml"))
    assertNull(ExamEngine.normalizeAllowedAssetMimeType("application/javascript"))

    listOf("bad_html", "bad_svg", "bad_malformed").forEach { id ->
      val ex = assertThrows(EngineException::class.java) {
        engine.getAsset(bearer, id)
      }
      assertEquals("Asset '$id' must fail with 422", 422, ex.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, ex.error.code)
    }
  }

  @Test
  fun `SEC-P2_4-03 rejects oversized and newline-injected identifiers across answer, submission, lifecycle, and help APIs`() {
    val (engine, _, adminToken) = buildHarness()
    engine.startExam(adminToken)
    val login = engine.login(
      LoginRequest(studentId = "S100", pin = "123456", joinCode = "SEC424", clientApiVersion = 1),
      clientKey = "192.168.1.50",
    )
    engine.confirmIdentity("Bearer ${login.sessionToken}")
    val bearer = "Bearer ${login.sessionToken}"
    val tooLong = "x".repeat(ExamEngine.MAX_IDENTIFIER_LENGTH + 1)

    // 1. Answer eventId too long or containing newline -> 422
    listOf(tooLong, "ev-1\ninjected").forEach { badEventId ->
      val ex = assertThrows(EngineException::class.java) {
        engine.submitAnswers(
          bearerToken = bearer,
          rawBodyBytes = 200,
          request = AnswerBatchRequest(
            events = listOf(
              AnswerEvent(
                eventId = badEventId,
                examId = "exam-p24",
                sessionId = login.sessionId,
                questionId = "q1",
                sequenceNumber = 1,
                clientTimestampMs = 1_760_000_000_000L,
                schemaVersion = 1,
                payload = SingleChoicePayload(selected = "a"),
              ),
            ),
          ),
        )
      }
      assertEquals(422, ex.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, ex.error.code)
    }

    // 2. Answer questionId too long or containing CR -> 422
    listOf(tooLong, "q1\rspoof").forEach { badQuestionId ->
      val ex = assertThrows(EngineException::class.java) {
        engine.submitAnswers(
          bearerToken = bearer,
          rawBodyBytes = 200,
          request = AnswerBatchRequest(
            events = listOf(
              AnswerEvent(
                eventId = "ev-ok",
                examId = "exam-p24",
                sessionId = login.sessionId,
                questionId = badQuestionId,
                sequenceNumber = 1,
                clientTimestampMs = 1_760_000_000_000L,
                schemaVersion = 1,
                payload = SingleChoicePayload(selected = "a"),
              ),
            ),
          ),
        )
      }
      assertEquals(422, ex.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, ex.error.code)
    }

    // 3. Submission idempotencyKey too long or containing newline -> 422
    listOf(tooLong, "idem\n123").forEach { badKey ->
      val ex = assertThrows(EngineException::class.java) {
        engine.submitExam(bearer, SubmissionRequest(sessionId = login.sessionId, idempotencyKey = badKey))
      }
      assertEquals(422, ex.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, ex.error.code)
    }

    // 4. Lifecycle eventId too long or containing control char -> 422
    listOf(tooLong, "lc\u0000id", "lc\nid").forEach { badLcId ->
      val ex = assertThrows(EngineException::class.java) {
        engine.recordLifecycleEvents(
          bearer,
          LifecycleBatchRequest(
            events = listOf(
              LifecycleEvent(
                eventId = badLcId,
                type = LifecycleEventType.APP_BACKGROUNDED,
                clientTimestampMs = 1_760_000_000_000L,
              ),
            ),
          ),
        )
      }
      assertEquals(422, ex.httpStatus)
      assertEquals(ErrorCode.VALIDATION_FAILED, ex.error.code)
    }

    // 5. Help request requestId containing newline -> 422
    val helpEx = assertThrows(EngineException::class.java) {
      engine.createHelpRequest(
        bearer,
        HelpRequestCreateRequest(requestId = "req-1\ninjected", kind = HelpRequestKind.NEED_HELP),
      )
    }
    assertEquals(422, helpEx.httpStatus)
    assertEquals(ErrorCode.VALIDATION_FAILED, helpEx.error.code)
  }
}
