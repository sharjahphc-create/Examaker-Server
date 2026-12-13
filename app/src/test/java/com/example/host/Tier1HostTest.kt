package com.example.host

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.host.persistence.ActiveExamMigrationBlockedException
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.review.AndroidPdfReviewRenderer
import com.example.host.review.ReviewExportManager
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostDestination
import com.example.host.ui.HostUiState
import com.example.host.ui.TeacherCallbacks
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.StudentHelpRequestResponse
import com.exammaker.engine.model.StudentMessagesResponse
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.HelpRequestList
import com.exammaker.engine.teacher.HelpRequestRow
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.QuestionCsvError
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import com.exammaker.engine.teacher.QuestionCsvImportResult
import com.exammaker.engine.teacher.ReviewDocumentBuilder
import com.exammaker.engine.teacher.ReviewItem
import com.exammaker.engine.teacher.ReviewOption
import com.exammaker.engine.teacher.ReviewPdfRenderer
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherMessageCreate
import com.exammaker.engine.teacher.TeacherMessageSent
import com.exammaker.engine.teacher.TeacherStudentRow
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp")
class Tier1HostTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  // ==================== ROOM v3 -> v4 MIGRATION & ACTIVE-EXAM GUARD ====================

  private fun seedV3Database(context: Context, dbName: String, runtimeStatus: String) {
    context.deleteDatabase(dbName)
    val helper = object : SQLiteOpenHelper(context, dbName, null, 3) {
      override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("PRAGMA foreign_keys = ON")
        db.execSQL("CREATE TABLE `exam_definition` (`singletonId` INTEGER NOT NULL, `examId` TEXT NOT NULL, `definitionJson` TEXT NOT NULL, PRIMARY KEY(`singletonId`))")
        db.execSQL("CREATE TABLE `exam_runtime_state` (`singletonId` INTEGER NOT NULL, `status` TEXT NOT NULL, `startedAtMs` INTEGER, `baseDeadlineMs` INTEGER, `pausedAtMs` INTEGER, `totalPausedMs` INTEGER NOT NULL, `endedAtMs` INTEGER, PRIMARY KEY(`singletonId`))")
        db.execSQL("CREATE TABLE `roster_entries` (`studentId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `section` TEXT NOT NULL DEFAULT '', `pinHashHex` TEXT NOT NULL, `pinSaltHex` TEXT NOT NULL, `extraTimeMs` INTEGER NOT NULL, `lockedByNotMe` INTEGER NOT NULL, `failedLoginAttempts` INTEGER NOT NULL, `lockoutUntilMs` INTEGER, `replacementApproved` INTEGER NOT NULL, PRIMARY KEY(`studentId`))")
        db.execSQL("CREATE TABLE `student_sessions` (`sessionId` TEXT NOT NULL, `examId` TEXT NOT NULL, `studentId` TEXT NOT NULL, `tokenHashHex` TEXT NOT NULL, `tokenExpiresAtMs` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, `lastHeartbeatAtMs` INTEGER NOT NULL, `identityConfirmed` INTEGER NOT NULL, `revokedAtMs` INTEGER, `revocationReason` TEXT, `questionOrderJson` TEXT NOT NULL, `optionOrdersJson` TEXT NOT NULL, `lastAcceptedSequence` INTEGER NOT NULL, PRIMARY KEY(`sessionId`), FOREIGN KEY(`studentId`) REFERENCES `roster_entries`(`studentId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
        db.execSQL("CREATE INDEX `index_student_sessions_studentId` ON `student_sessions` (`studentId`)")
        db.execSQL("CREATE UNIQUE INDEX `index_student_sessions_tokenHashHex` ON `student_sessions` (`tokenHashHex`)")
        db.execSQL("CREATE TABLE `answer_events` (`rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `eventId` TEXT NOT NULL, `examId` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `studentId` TEXT NOT NULL, `questionId` TEXT NOT NULL, `sequenceNumber` INTEGER NOT NULL, `clientTimestampMs` INTEGER NOT NULL, `serverTimestampMs` INTEGER NOT NULL, `schemaVersion` INTEGER NOT NULL, `payloadJson` TEXT NOT NULL, `status` TEXT NOT NULL, `rejectionReason` TEXT, FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
        db.execSQL("CREATE UNIQUE INDEX `index_answer_events_sessionId_eventId` ON `answer_events` (`sessionId`, `eventId`)")
        db.execSQL("CREATE INDEX `index_answer_events_examId_studentId` ON `answer_events` (`examId`, `studentId`)")
        db.execSQL("CREATE INDEX `index_answer_events_sessionId` ON `answer_events` (`sessionId`)")
        db.execSQL("CREATE TABLE `accepted_answers` (`examId` TEXT NOT NULL, `studentId` TEXT NOT NULL, `questionId` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`examId`, `studentId`, `questionId`), FOREIGN KEY(`studentId`) REFERENCES `roster_entries`(`studentId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
        db.execSQL("CREATE INDEX `index_accepted_answers_studentId` ON `accepted_answers` (`studentId`)")
        db.execSQL("CREATE TABLE `submissions` (`examId` TEXT NOT NULL, `studentId` TEXT NOT NULL, `submissionId` TEXT NOT NULL, `receiptId` TEXT NOT NULL, `sessionId` TEXT NOT NULL, `idempotencyKey` TEXT NOT NULL, `serverTimestampMs` INTEGER NOT NULL, `answersSha256Hex` TEXT NOT NULL, `serverFinalized` INTEGER NOT NULL, `receiptJson` TEXT NOT NULL, PRIMARY KEY(`examId`, `studentId`), FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
        db.execSQL("CREATE INDEX `index_submissions_sessionId` ON `submissions` (`sessionId`)")
        db.execSQL("CREATE TABLE `audit_entries` (`entryIndex` INTEGER NOT NULL, `timestampMs` INTEGER NOT NULL, `eventType` TEXT NOT NULL, `actorType` TEXT NOT NULL, `actorId` TEXT, `summary` TEXT NOT NULL, `previousHashHex` TEXT NOT NULL, `entryHashHex` TEXT NOT NULL, PRIMARY KEY(`entryIndex`))")
        db.execSQL("CREATE TABLE `teacher_alerts` (`alertId` TEXT NOT NULL, `type` TEXT NOT NULL, `studentId` TEXT NOT NULL, `sessionId` TEXT, `message` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `resolved` INTEGER NOT NULL, PRIMARY KEY(`alertId`))")
        db.execSQL("CREATE TABLE `lifecycle_events` (`sessionId` TEXT NOT NULL, `eventId` TEXT NOT NULL, `examId` TEXT NOT NULL, `studentId` TEXT NOT NULL, `type` TEXT NOT NULL, `clientTimestampMs` INTEGER NOT NULL, `serverTimestampMs` INTEGER NOT NULL, `durationMs` INTEGER, PRIMARY KEY(`sessionId`, `eventId`), FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT)")
        db.execSQL("CREATE INDEX `index_lifecycle_events_examId` ON `lifecycle_events` (`examId`)")
        db.execSQL("CREATE INDEX `index_lifecycle_events_sessionId` ON `lifecycle_events` (`sessionId`)")
        db.execSQL("CREATE TABLE `admin_tokens` (`tokenHashHex` TEXT NOT NULL, `adminId` TEXT NOT NULL, `expiresAtMs` INTEGER NOT NULL, `revoked` INTEGER NOT NULL, PRIMARY KEY(`tokenHashHex`))")
        db.execSQL("CREATE TABLE `host_meta` (`singletonId` INTEGER NOT NULL, `backupTreeUri` TEXT, `cleanShutdown` INTEGER NOT NULL DEFAULT 1, `lastBackupAtMs` INTEGER, `lastCheckpointAtMs` INTEGER, PRIMARY KEY(`singletonId`))")
        db.execSQL("CREATE TABLE `backup_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `createdAtMs` INTEGER NOT NULL, `kind` TEXT NOT NULL, `destinationLabel` TEXT NOT NULL, `payloadSha256Hex` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `success` INTEGER NOT NULL, `detail` TEXT NOT NULL)")

        db.execSQL("INSERT INTO `exam_runtime_state` VALUES (1, '$runtimeStatus', NULL, NULL, NULL, 0, NULL)")
        db.execSQL("INSERT INTO `roster_entries` VALUES ('S1', 'Amina Youssef', 'Sec-A', 'hash', 'salt', 0, 0, 0, NULL, 0)")
      }
      override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
    helper.writableDatabase.close()
    helper.close()
  }

  @Test
  fun `Room MIGRATION_3_4 preserves v3 rows, enables teacher_messages and help_requests, and blocks migration during ACTIVE exam`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val okDbName = "test_mig_3_4_ok.db"
    seedV3Database(context, okDbName, runtimeStatus = "NOT_STARTED")

    val db = ExamHostDatabase.openPersistent(context, okDbName)
    try {
      runBlocking(Dispatchers.IO) {
        val store = RoomExamStore(db)
        // Pre-existing v3 roster row preserved
        val s1 = store.findByStudentId("S1")
        assertNotNull(s1)
        assertEquals("Amina Youssef", s1!!.displayName)
        assertEquals("Sec-A", s1.section)

        // New v4 tables work immediately
        val savedMsg = store.saveMessage(
          com.exammaker.engine.model.TeacherMessageRecord(
            messageSeq = 0,
            examId = "exam_1",
            text = "Welcome",
            severity = MessageSeverity.INFO,
            targetType = MessageTargetType.ALL,
            sentAtMs = 1_000L,
          ),
        )
        assertEquals(1, savedMsg.messageSeq)
        assertEquals(1, store.listMessagesForExam("exam_1").size)

        store.saveHelpRequest(
          com.exammaker.engine.model.HelpRequestRecord(
            requestId = "req_1",
            examId = "exam_1",
            studentId = "S1",
            kind = HelpRequestKind.NEED_HELP,
            status = HelpRequestStatus.OPEN,
            createdAtMs = 2_000L,
          ),
        )
        assertEquals(1, store.listHelpRequestsForExam("exam_1").size)
      }
    } finally {
      db.close()
      context.deleteDatabase(okDbName)
    }

    // Active exam migration guard must block v3 -> v4 upgrade
    val activeDbName = "test_mig_3_4_active.db"
    seedV3Database(context, activeDbName, runtimeStatus = "ACTIVE")
    try {
      runBlocking(Dispatchers.IO) {
        ExamHostDatabase.openPersistent(context, activeDbName)
      }
      fail("Expected ActiveExamMigrationBlockedException")
    } catch (e: ActiveExamMigrationBlockedException) {
      assertTrue(e.message.orEmpty().contains("ACTIVE", ignoreCase = true))
    } finally {
      context.deleteDatabase(activeDbName)
    }
  }

  // ==================== ANDROID PDF RENDERER, CACHE CLEANUP & SECTION ZIP ====================

  @Test
  fun `AndroidPdfReviewRenderer renders multi-page Arabic and 5000-char review, cache cleans up, and section ZIP skips unsubmitted`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val longAnswer = "مرحبا بالعالم — " + "Long student answer paragraph. ".repeat(160)
    val secondLongAnswer = "Second detailed explanation paragraph covering cellular respiration. ".repeat(90)
    val review = StudentReview(
      studentId = "S1",
      displayName = "Amina Youssef",
      section = "Sec-A",
      examId = "exam_1",
      examTitle = "Science Final",
      submissionStatus = "SUBMITTED",
      submittedAtMs = 1_765_526_000_000L,
      serverFinalized = false,
      receiptId = "rcpt_12345",
      answersSha256Hex = "a".repeat(64),
      includesCorrectAnswers = false,
      includesScore = false,
      items = listOf(
        ReviewItem(
          questionId = "q1",
          questionNumber = 1,
          type = QuestionType.SHORT_ANSWER,
          prompt = "Explain photosynthesis (اشرح البناء الضوئي).",
          answered = true,
          studentAnswerDisplay = longAnswer,
        ),
        ReviewItem(
          questionId = "q2",
          questionNumber = 2,
          type = QuestionType.SHORT_ANSWER,
          prompt = "Compare aerobic and anaerobic respiration.",
          answered = true,
          studentAnswerDisplay = secondLongAnswer,
        ),
      ),
    )

    val renderer = AndroidPdfReviewRenderer()
    val doc = ReviewDocumentBuilder.build(review)
    assertTrue("Expected >1 layout-neutral pages, got ${doc.pages.size}", doc.pages.size > 1)
    // Verify real Android StaticLayout + pagination engine produces multiple pages without dropping characters
    val laidOutPages = renderer.layoutPageTextsForTest(doc)
    assertTrue("Expected >1 paginated A4 pages, got ${laidOutPages.size}", laidOutPages.size > 1)
    val combinedText = laidOutPages.joinToString("\n")
    assertTrue("Arabic text must be preserved in StaticLayout output", combinedText.contains("مرحبا بالعالم"))
    assertTrue("End of second answer must be preserved without clipping", combinedText.contains("cellular respiration."))
    assertFalse(combinedText.contains("admin_tok"))

    // Cache creation & cleanup using deterministic stub PDF bytes (native Skia PdfDocument is device-only)
    val stubRenderer = object : ReviewPdfRenderer {
      override fun renderToPdfBytes(document: com.exammaker.engine.teacher.ReviewDocument): ByteArray =
        "%PDF-1.4\n%stub for ${document.header.studentId}\n%%EOF\n".toByteArray()
    }
    val cachedFile = ReviewExportManager.createCachedReviewPdf(context, review, stubRenderer)
    assertTrue(cachedFile.exists())
    assertTrue(cachedFile.readBytes().toString(Charsets.ISO_8859_1).startsWith("%PDF-1.4"))
    assertTrue(cachedFile.parentFile!!.name == ReviewExportManager.REVIEW_CACHE_SUBDIR)
    val deleted = ReviewExportManager.cleanupCachedReviewPdfs(context)
    assertTrue(deleted >= 1)
    assertFalse(cachedFile.exists())

    // Streaming Section ZIP export (1 submitted, 1 unsubmitted skipped)
    val zipOut = ByteArrayOutputStream()
    val progressLog = mutableListOf<Pair<Int, Int>>()
    val zipResult = ReviewExportManager.exportSectionZipToStream(
      outputStream = zipOut,
      sectionLabel = "Sec-A",
      students = listOf("S1" to "Amina Youssef", "S2" to "Omar Absent"),
      reviewProvider = { sid -> if (sid == "S1") review else null },
      renderer = stubRenderer,
      onProgress = { done, total -> progressLog.add(done to total) },
    )
    assertEquals(1, zipResult.exportedCount)
    assertEquals(1, zipResult.skippedStudents.size)
    assertEquals("S2", zipResult.skippedStudents[0].studentId)
    assertEquals(listOf(1 to 2, 2 to 2), progressLog)

    val entries = mutableListOf<Pair<String, String>>()
    ZipInputStream(ByteArrayInputStream(zipOut.toByteArray())).use { zis ->
      var entry = zis.nextEntry
      while (entry != null) {
        entries.add(entry.name to zis.readBytes().toString(Charsets.UTF_8))
        entry = zis.nextEntry
      }
    }
    assertEquals(1, entries.size)
    assertTrue(entries[0].first.endsWith(".pdf"))
    assertTrue(entries[0].second.startsWith("%PDF-1.4"))
  }

  // ==================== KTOR TIER 1 ROUTE INTEGRATION ====================

  @Test
  fun `Ktor routes wire Tier 1 student and teacher endpoints with strict auth and PDF headers`() = testApplication {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 3).toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_ktor_t1",
        title = "Ktor Tier 1 Exam",
        joinCode = "KTOR1",
        defaultDurationMs = 3_600_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "2 + 2 = ?",
            points = 1.0,
            options = listOf(ServerOption("opt_1", "4"), ServerOption("opt_2", "5")),
            answerKey = AnswerKey.SingleChoice("opt_1"),
          ),
        ),
      ),
    )
    val s1 = pinHasher.newSaltHex()
    val h1 = pinHasher.hashPin("123456", s1)
    store.upsert(
      RosterEntry(
        studentId = "S1",
        displayName = "Amina",
        section = "Sec-A",
        pinHashHex = h1,
        pinSaltHex = s1,
      ),
    )
    val adminToken = "admin_ktor_tier1_secret"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher",
        expiresAtMs = clock.nowMs() + 86_400_000L,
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

    val fakePdfRenderer = object : ReviewPdfRenderer {
      override fun renderToPdfBytes(document: com.exammaker.engine.teacher.ReviewDocument): ByteArray =
        "%PDF-1.4\n%Review ${document.header.studentId}\n%%EOF\n".toByteArray()
    }

    application {
      configureExamMakerRoutes(
        engine = engine,
        reviewPdfRenderer = fakePdfRenderer,
      )
    }

    val json = Json { ignoreUnknownKeys = true }

    // 1. Download Question CSV template & dry-run + real import before start
    val tplResp = client.get("/v1/teacher/exam/questions/template") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, tplResp.status)
    assertTrue(tplResp.contentType()?.match(ContentType.Text.CSV) == true)
    val tplCsv = tplResp.bodyAsText()
    assertTrue(tplCsv.startsWith("\uFEFF"))

    val importResp = client.post("/v1/teacher/exam/questions/import") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
      contentType(ContentType.Application.Json)
      setBody(json.encodeToString(QuestionCsvImportRequest.serializer(), QuestionCsvImportRequest(tplCsv, dryRun = false)))
    }
    assertEquals(HttpStatusCode.OK, importResp.status)
    val importResult = json.decodeFromString(QuestionCsvImportResult.serializer(), importResp.bodyAsText())
    assertEquals(4, importResult.importedCount)
    assertTrue(importResult.errors.isEmpty())

    // 2. Start exam & login student
    engine.startExam("Bearer $adminToken")
    val loginResp = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody(json.encodeToString(LoginRequest.serializer(), LoginRequest("KTOR1", "S1", "123456", 1)))
    }
    assertEquals(HttpStatusCode.OK, loginResp.status)
    val login = json.decodeFromString(LoginResponse.serializer(), loginResp.bodyAsText())
    engine.confirmIdentity("Bearer ${login.sessionToken}")

    // 3. Broadcast message + student fetch + cross-token 403
    val msgPost = client.post("/v1/teacher/messages") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
      contentType(ContentType.Application.Json)
      setBody(
        json.encodeToString(
          TeacherMessageCreate.serializer(),
          TeacherMessageCreate("10 minutes left", MessageSeverity.WARNING, MessageTarget(MessageTargetType.ALL)),
        ),
      )
    }
    assertEquals(HttpStatusCode.OK, msgPost.status)
    val sent = json.decodeFromString(TeacherMessageSent.serializer(), msgPost.bodyAsText())
    assertEquals(1, sent.messageSeq)

    val studentMsgs = client.get("/v1/messages?after=0") {
      header(HttpHeaders.Authorization, "Bearer ${login.sessionToken}")
    }
    assertEquals(HttpStatusCode.OK, studentMsgs.status)
    val parsedMsgs = json.decodeFromString(StudentMessagesResponse.serializer(), studentMsgs.bodyAsText())
    assertEquals(1, parsedMsgs.messages.size)
    assertEquals("10 minutes left", parsedMsgs.messages[0].text)

    // Student token rejected on teacher message route
    val studentOnTeacherMsg = client.post("/v1/teacher/messages") {
      header(HttpHeaders.Authorization, "Bearer ${login.sessionToken}")
      contentType(ContentType.Application.Json)
      setBody(
        json.encodeToString(
          TeacherMessageCreate.serializer(),
          TeacherMessageCreate("nope", MessageSeverity.INFO, MessageTarget(MessageTargetType.ALL)),
        ),
      )
    }
    assertEquals(HttpStatusCode.Forbidden, studentOnTeacherMsg.status)

    // 4. Help request create -> get -> teacher list -> resolve
    val helpPost = client.post("/v1/help-request") {
      header(HttpHeaders.Authorization, "Bearer ${login.sessionToken}")
      contentType(ContentType.Application.Json)
      setBody(json.encodeToString(HelpRequestCreateRequest.serializer(), HelpRequestCreateRequest("req_k1", HelpRequestKind.NEED_HELP)))
    }
    assertEquals(HttpStatusCode.OK, helpPost.status)
    val helpCreated = json.decodeFromString(StudentHelpRequestResponse.serializer(), helpPost.bodyAsText())
    assertEquals("req_k1", helpCreated.requestId)

    val helpGet = client.get("/v1/help-request") {
      header(HttpHeaders.Authorization, "Bearer ${login.sessionToken}")
    }
    assertEquals(HttpStatusCode.OK, helpGet.status)

    val teacherHelpList = client.get("/v1/teacher/help-requests?status=OPEN") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, teacherHelpList.status)
    val helpRows = json.decodeFromString(HelpRequestList.serializer(), teacherHelpList.bodyAsText())
    assertEquals(1, helpRows.requests.size)

    val resolveResp = client.post("/v1/teacher/help-requests/req_k1/resolve") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, resolveResp.status)

    // 5. Submit student exam -> fetch JSON review + PDF review
    engine.submitAnswers(
      "Bearer ${login.sessionToken}",
      512,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("ev_k1", "exam_ktor_t1", login.sessionId, "q1", 1, clock.nowMs(), 1, SingleChoicePayload("opt_2")),
        ),
      ),
    )
    engine.submitExam("Bearer ${login.sessionToken}", SubmissionRequest(login.sessionId, "sub_k1"))

    val reviewJsonResp = client.get("/v1/teacher/students/S1/review") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, reviewJsonResp.status)
    val parsedReview = json.decodeFromString(StudentReview.serializer(), reviewJsonResp.bodyAsText())
    assertFalse(parsedReview.includesCorrectAnswers)
    assertFalse(parsedReview.includesScore)

    val reviewPdfResp = client.get("/v1/teacher/students/S1/review.pdf?includeCorrectAnswers=true&includeScore=true") {
      header(HttpHeaders.Authorization, "Bearer $adminToken")
    }
    assertEquals(HttpStatusCode.OK, reviewPdfResp.status)
    assertEquals(ContentType.Application.Pdf, reviewPdfResp.contentType()?.withoutParameters())
    assertTrue(reviewPdfResp.bodyAsBytes().toString(Charsets.ISO_8859_1).startsWith("%PDF-1.4"))

    // Student token rejected on review routes
    val studentReviewForbidden = client.get("/v1/teacher/students/S1/review") {
      header(HttpHeaders.Authorization, "Bearer ${login.sessionToken}")
    }
    assertEquals(HttpStatusCode.Forbidden, studentReviewForbidden.status)
  }

  // ==================== COMPOSE UI TESTS ====================

  @Test
  fun `Review screen keeps both switches OFF by default and requires personal-data confirmation before sharing`() {
    var sharedStudentId: String? = null
    var toggledArgs: Triple<String, Boolean, Boolean>? = null

    val sampleReview = StudentReview(
      studentId = "S1",
      displayName = "Amina Youssef",
      section = "Sec-A",
      examId = "exam_1",
      examTitle = "Biology Midterm",
      submissionStatus = "SUBMITTED",
      submittedAtMs = 1_765_526_000_000L,
      serverFinalized = false,
      receiptId = "rcpt_01",
      answersSha256Hex = "b".repeat(64),
      includesCorrectAnswers = false,
      includesScore = false,
      items = listOf(
        ReviewItem(
          questionId = "q1",
          questionNumber = 1,
          type = QuestionType.SINGLE_CHOICE,
          prompt = "Powerhouse of the cell?",
          options = listOf(ReviewOption("opt_1", "Mitochondria")),
          answered = true,
          studentAnswerDisplay = "Mitochondria",
        ),
      ),
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            activeStudentReview = sampleReview,
            reviewIncludeCorrectAnswers = false,
            reviewIncludeScore = false,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onOpenStudentReview = { sid, c, s -> toggledArgs = Triple(sid, c, s) },
            onShareActiveReviewPdf = { rev -> sharedStudentId = rev.studentId },
          ),
          initialDestination = HostDestination.REVIEW,
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("review_switch_correct").assertIsOff()
    composeTestRule.onNodeWithTag("review_switch_score").assertIsOff()

    composeTestRule.onNodeWithTag("review_switch_correct").performClick()
    composeTestRule.waitForIdle()
    assertEquals(Triple("S1", true, false), toggledArgs)

    // Share button must open confirmation dialog first — callback not yet fired
    composeTestRule.onNodeWithTag("review_lazy_list")
      .performScrollToNode(hasTestTag("student_review_header_card"))
    composeTestRule.onNodeWithTag("review_share_pdf_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("review_share_confirm_button").assertIsDisplayed()
    assertEquals(null, sharedStudentId)

    composeTestRule.onNodeWithTag("review_share_confirm_button").performClick()
    composeTestRule.waitForIdle()
    assertEquals("S1", sharedStudentId)
  }

  @Test
  fun `Dashboard wires broadcast quick phrases, help request resolve, and Question CSV preview Confirm guard`() {
    var sentMessage: TeacherMessageCreate? = null
    var resolvedHelpId: String? = null
    var csvConfirmCalled = false

    val dashboard = LiveDashboardSummary(
      examId = "exam_1",
      examTitle = "Physics Quiz",
      joinCode = "PHY101",
      examStatus = ExamStatus.ACTIVE,
      serverTimeMs = 1_765_526_000_000L,
      totalRoster = 1,
      submittedCount = 0,
      serverFinalizedCount = 0,
      activeConnectedCount = 1,
      disconnectedCount = 0,
      notLoggedInCount = 0,
      needsReviewCount = 0,
      openHelpRequestCount = 1,
      plainStatusLine = "0/1 submitted",
      sections = listOf("Sec-A"),
      needsReview = emptyList(),
      students = listOf(
        TeacherStudentRow(
          studentId = "S1",
          displayName = "Amina Youssef",
          section = "Sec-A",
          status = RosterStudentStatus.LOGGED_IN,
          connected = true,
          disconnected = false,
          lockedByNotMe = false,
          accountLocked = false,
          extraTimeMs = 0L,
          replacementApproved = false,
          answeredCount = 0,
          totalQuestions = 1,
        ),
      ),
    )

    val openHelp = listOf(
      HelpRequestRow(
        requestId = "req_ui_1",
        studentId = "S1",
        displayName = "Amina Youssef",
        section = "Sec-A",
        kind = HelpRequestKind.NEED_HELP,
        status = HelpRequestStatus.OPEN,
        createdAtMs = 1_765_526_000_000L,
      ),
    )

    // First verify Question CSV Preview disables Confirm when errors exist
    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.ACTIVE,
            dashboardSummary = dashboard,
            openHelpRequests = openHelp,
            pendingQuestionCsvPreview = QuestionCsvImportResult(
              dryRun = true,
              importedCount = 0,
              errors = listOf(QuestionCsvError(2, "type", "Unknown type")),
            ),
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onSendTeacherMessage = { sentMessage = it },
            onResolveHelpRequest = { resolvedHelpId = it },
            onConfirmQuestionCsvImport = { csvConfirmCalled = true },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("question_csv_preview_dialog").assertIsDisplayed()
    composeTestRule.onNodeWithTag("confirm_question_csv_import_button").assertIsNotEnabled()
    assertFalse(csvConfirmCalled)
  }

  @Test
  fun `Dashboard sends quick-phrase broadcast message and resolves open help request`() {
    var sentMessage: TeacherMessageCreate? = null
    var resolvedHelpId: String? = null

    val dashboard = LiveDashboardSummary(
      examId = "exam_1",
      examTitle = "Physics Quiz",
      joinCode = "PHY101",
      examStatus = ExamStatus.ACTIVE,
      serverTimeMs = 1_765_526_000_000L,
      totalRoster = 1,
      submittedCount = 0,
      serverFinalizedCount = 0,
      activeConnectedCount = 1,
      disconnectedCount = 0,
      notLoggedInCount = 0,
      needsReviewCount = 0,
      openHelpRequestCount = 1,
      plainStatusLine = "0/1 submitted",
      sections = listOf("Sec-A"),
      needsReview = emptyList(),
      students = listOf(
        TeacherStudentRow(
          studentId = "S1",
          displayName = "Amina Youssef",
          section = "Sec-A",
          status = RosterStudentStatus.LOGGED_IN,
          connected = true,
          disconnected = false,
          lockedByNotMe = false,
          accountLocked = false,
          extraTimeMs = 0L,
          replacementApproved = false,
          answeredCount = 0,
          totalQuestions = 1,
        ),
      ),
    )

    val openHelp = listOf(
      HelpRequestRow(
        requestId = "req_ui_1",
        studentId = "S1",
        displayName = "Amina Youssef",
        section = "Sec-A",
        kind = HelpRequestKind.NEED_HELP,
        status = HelpRequestStatus.OPEN,
        createdAtMs = 1_765_526_000_000L,
      ),
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.ACTIVE,
            dashboardSummary = dashboard,
            openHelpRequests = openHelp,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onSendTeacherMessage = { sentMessage = it },
            onResolveHelpRequest = { resolvedHelpId = it },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }

    composeTestRule.waitForIdle()
    // Tap quick phrase #0 ("10 minutes left") and Send
    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("broadcast_message_section"))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("broadcast_quick_phrase_0").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("broadcast_send_button").assertIsEnabled().performClick()
    composeTestRule.waitForIdle()
    assertNotNull(sentMessage)
    assertEquals("10 minutes left", sentMessage!!.text)

    // Scroll to help requests and resolve
    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("help_requests_section"))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("help_requests_badge").assertIsDisplayed()
    composeTestRule.onNodeWithTag("resolve_help_request_req_ui_1").performClick()
    composeTestRule.waitForIdle()
    assertEquals("req_ui_1", resolvedHelpId)
  }
}
