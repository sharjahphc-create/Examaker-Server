package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.review.ReviewExportManager
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostController
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.persistence.ExamRepository
import com.exammaker.engine.persistence.InMemoryExamStore
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2.6 Android host security regression suite:
 * - SEC-P2.6-01: Unhandled Ktor exception logs omit cause.message to prevent secret leakage
 * - SEC-P2.6-02: RoomExamStore audit append sanitizes newlines/NULs and preserves chain validity
 * - SEC-P2.6-03: HostController.lockTeacher() deletes cached student review PDFs from cacheDir
 * - SEC-P2.6-04: In-memory auto-backup passphrase CharArray is overwritten with NULs on lock/clear/replace
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP26DataAuditHostTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    HostController.resetForTesting()
    cleanupHostFiles(context)
  }

  @After
  fun tearDown() {
    HostController.resetForTesting()
    cleanupHostFiles(context)
  }

  private fun cleanupHostFiles(ctx: Context) {
    File(ctx.filesDir, "exammaker").deleteRecursively()
    File(ctx.cacheDir, ReviewExportManager.REVIEW_CACHE_SUBDIR).deleteRecursively()
    ctx.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
  }

  @Test
  fun statusPagesUnhandledExceptionLogOmitsCauseMessageSecrets() = testApplication {
    val baseStore = InMemoryExamStore()
    val secretFragment = "SENSITIVE_STUDENT_ANSWER_SECRET_999111"
    val throwingExamRepo = object : ExamRepository by baseStore {
      override fun getExamDefinition(): ExamDefinition? {
        throw IllegalStateException("Unexpected token near $secretFragment")
      }

      override fun getRuntimeState(): ExamRuntimeState {
        throw IllegalStateException("Unexpected token near $secretFragment")
      }

      override fun resetForMakeUpExam(newExam: ExamDefinition, newRoster: List<RosterEntry>) =
        baseStore.resetForMakeUpExam(newExam, newRoster)
    }

    val engine = ExamEngine(
      txRunner = baseStore,
      examRepository = throwingExamRepo,
      rosterRepository = baseStore,
      sessionRepository = baseStore,
      answerRepository = baseStore,
      submissionRepository = baseStore,
      auditRepository = baseStore,
      teacherAlertRepository = baseStore,
      lifecycleEventRepository = baseStore,
      adminCredentialRepository = baseStore,
      pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000),
      receiptKeyProvider = InMemoryReceiptKeyProvider().apply { getOrCreateKeyPair(allowCreate = true) },
    )

    val capturedLogs = mutableListOf<String>()
    application {
      configureExamMakerRoutes(
        engine = engine,
        onStructuredLog = { line -> capturedLogs.add(line) },
      )
    }

    val response = client.post("/v1/login") {
      contentType(ContentType.Application.Json)
      setBody("""{"joinCode":"ABC123","studentId":"S1","pin":"123456","clientApiVersion":1}""")
    }
    assertEquals(HttpStatusCode.InternalServerError, response.status)
    val responseBody = response.bodyAsText()
    assertFalse("HTTP 500 body must not leak exception message", responseBody.contains(secretFragment))

    assertTrue(
      "Structured logs should record the 500 error class name (got $capturedLogs)",
      capturedLogs.any { it.contains("ERROR POST /v1/login -> 500: IllegalStateException") },
    )
    assertTrue(
      "Structured logs must never contain cause.message secret fragments (SEC-P2.6-01)",
      capturedLogs.none { it.contains(secretFragment) },
    )
  }

  @Test
  fun roomExamStoreAppendAuditSanitizesNewlinesAndPreservesValidChain() = runBlocking(Dispatchers.IO) {
    val db = ExamHostDatabase.openPersistent(context, dbName = "p26_audit_sanitize.db")
    try {
      val store = RoomExamStore(db)
      val entry = store.appendAudit(
        timestampMs = 1_765_526_000_000L,
        eventType = "ROSTER\nIMPORT",
        actorType = "TEACHER\r\nHOST",
        actorId = "admin\ninjected",
        summary = "Imported\r\nstudent list\u0000done",
      )

      val persisted = store.listAuditEntries().single()
      assertEquals(entry.entryHashHex, persisted.entryHashHex)
      assertEquals("ROSTER IMPORT", persisted.eventType)
      assertEquals("TEACHER HOST", persisted.actorType)
      assertEquals("admin injected", persisted.actorId)
      assertEquals("Imported student list done", persisted.summary)
      assertFalse(persisted.summary.contains('\n') || persisted.summary.contains('\r') || persisted.summary.contains('\u0000'))
      assertTrue("Room audit chain must remain valid after sanitization", store.verifyChain().valid)
    } finally {
      db.close()
      context.deleteDatabase("p26_audit_sanitize.db")
    }
  }

  @Test
  fun lockTeacherDeletesAllCachedReviewPdfsFromDisk() = runBlocking(Dispatchers.IO) {
    HostController.setReceiptKeyProviderForTesting(
      InMemoryReceiptKeyProvider().apply { getOrCreateKeyPair(allowCreate = true) },
    )
    HostController.initialize(context)
    assertTrue(HostController.setupAdminPassword(context, "TeacherPass#2026"))
    assertTrue(HostController.status.value.isTeacherUnlocked)

    val cacheDir = ReviewExportManager.reviewCacheDir(context)
    val pdf1 = File(cacheDir, "review_S001_1000.pdf").apply { writeText("%PDF-1.4 secret answers") }
    val pdf2 = File(cacheDir, "review_S002_2000.pdf").apply { writeText("%PDF-1.4 more secret answers") }
    assertTrue(pdf1.exists())
    assertTrue(pdf2.exists())

    // Calling lockTeacher() with no explicit context must still clean cache via stored appContext
    HostController.lockTeacher()

    assertFalse("Teacher should be locked", HostController.status.value.isTeacherUnlocked)
    assertNull("cachedReviewPdfPath must be cleared", HostController.status.value.cachedReviewPdfPath)
    assertFalse("First cached review PDF must be deleted on lockTeacher (SEC-P2.6-03)", pdf1.exists())
    assertFalse("Second cached review PDF must be deleted on lockTeacher (SEC-P2.6-03)", pdf2.exists())
    assertEquals(0, cacheDir.listFiles()?.size ?: 0)
  }

  @Test
  fun lockTeacherAndReplacePassphraseZeroOutBackingCharArrayInPlace() = runBlocking(Dispatchers.IO) {
    HostController.setReceiptKeyProviderForTesting(
      InMemoryReceiptKeyProvider().apply { getOrCreateKeyPair(allowCreate = true) },
    )
    HostController.initialize(context)
    assertTrue(HostController.setupAdminPassword(context, "TeacherPass#2026"))

    val firstInput = "FirstBackupPass#2026".toCharArray()
    assertTrue(HostController.setAutoBackupPassphrase(firstInput))
    firstInput.fill('\u0000')

    val firstBuffer = HostController.peekAutoBackupPassphraseBufferForTesting()
    assertNotNull("Auto-backup passphrase buffer should be armed", firstBuffer)
    assertEquals("FirstBackupPass#2026", String(firstBuffer!!))
    assertTrue(HostController.status.value.hasAutoBackupPassphrase)

    // Replacing passphrase must zero the previous backing CharArray in place
    val secondInput = "SecondBackupPass#9999".toCharArray()
    assertTrue(HostController.setAutoBackupPassphrase(secondInput))
    secondInput.fill('\u0000')
    assertTrue(
      "Replaced auto-backup passphrase CharArray must be zeroed in place (SEC-P2.6-04)",
      firstBuffer.all { it == '\u0000' },
    )

    val secondBuffer = HostController.peekAutoBackupPassphraseBufferForTesting()
    assertNotNull(secondBuffer)
    assertEquals("SecondBackupPass#9999", String(secondBuffer!!))

    // Locking teacher controls must zero the active backing CharArray and clear state
    HostController.lockTeacher()
    assertNull(HostController.peekAutoBackupPassphraseBufferForTesting())
    assertFalse(HostController.status.value.hasAutoBackupPassphrase)
    assertTrue(
      "Active auto-backup passphrase CharArray must be zeroed in place on lockTeacher (SEC-P2.6-04)",
      secondBuffer.all { it == '\u0000' },
    )
  }
}
