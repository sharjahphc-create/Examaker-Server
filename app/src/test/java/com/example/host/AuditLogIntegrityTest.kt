package com.example.host

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.backup.BackupBundlePayload
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupCryptoException
import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.AuditChainHasher
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.persistence.SimulatedCommitFailureException
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.TeacherMessageCreate
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

/**
 * Phase 1.5 — Audit Log Integrity Test Suite.
 *
 * Verifies tamper-evident SHA-256 hash chaining, durable security denial logging,
 * tamper/deletion/wipe detection, atomic transaction rollback, multi-threaded append
 * ordering, zero secret leakage, authorization enforcement, fail-closed host startup,
 * make-up exam continuity, and backup export/restore audit verification on real SQLite WAL.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuditLogIntegrityTest {

  private data class AuditHarness(
    val context: Context,
    val dbName: String,
    val db: ExamHostDatabase,
    val store: RoomExamStore,
    val engine: ExamEngine,
    val backupService: ExamBackupService,
    val clock: MutableTestClock,
    val pinHasher: Pbkdf2HmacSha256PinHasher,
    val keyProvider: InMemoryReceiptKeyProvider,
    val adminToken: String,
    val adminPasswordFile: File,
  ) {
    fun closeAndCleanup() {
      store.close()
      context.deleteDatabase(dbName)
      adminPasswordFile.delete()
    }
  }

  private fun createSampleExam(examId: String = "exam_audit_2026"): ExamDefinition = ExamDefinition(
    examId = examId,
    title = "Audit Integrity Physics",
    joinCode = "AUD777",
    defaultDurationMs = 3_600_000L,
    questions = listOf(
      ServerQuestion(
        questionId = "q1",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "SI unit of energy?",
        options = listOf(ServerOption("a", "Joule"), ServerOption("b", "Watt")),
        answerKey = AnswerKey.SingleChoice("a"),
      ),
      ServerQuestion(
        questionId = "q2",
        type = QuestionType.TRUE_FALSE,
        prompt = "Light travels faster than sound.",
        answerKey = AnswerKey.TrueFalse(true),
      ),
    ),
  )

  private fun createHarness(dbName: String): AuditHarness {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.deleteDatabase(dbName)
    val pwFile = File(context.filesDir, "test_admin_pw_$dbName.json").also { it.delete() }
    val pwStore = FileAdminPasswordStore(context, storageFile = pwFile)

    val clock = MutableTestClock(1_765_700_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 41).toByte() })

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(
      database = db,
      adminPasswordReader = { pwStore.read() },
      adminPasswordWriter = { pwStore.write(it) },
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
    val backupService = ExamBackupService(
      txRunner = store,
      examRepository = store,
      rosterRepository = store,
      sessionRepository = store,
      submissionRepository = store,
      auditRepository = store,
      teacherAlertRepository = store,
      lifecycleEventRepository = store,
      snapshotPort = store,
      clock = clock,
      kdfIterations = 2_000,
    )

    store.saveExamDefinition(createSampleExam())
    val s1Salt = pinHasher.newSaltHex()
    val s2Salt = pinHasher.newSaltHex()
    store.upsert(RosterEntry("S101", "Nora Ali", pinHasher.hashPin("654321", s1Salt), s1Salt, section = "A"))
    store.upsert(RosterEntry("S102", "Omar Hadi", pinHasher.hashPin("112233", s2Salt), s2Salt, section = "A"))

    val adminToken = "admin_audit_secret_token_9911"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_audit",
        expiresAtMs = clock.nowMs() + 7_200_000L,
      ),
    )

    return AuditHarness(
      context = context,
      dbName = dbName,
      db = db,
      store = store,
      engine = engine,
      backupService = backupService,
      clock = clock,
      pinHasher = pinHasher,
      keyProvider = keyProvider,
      adminToken = adminToken,
      adminPasswordFile = pwFile,
    )
  }

  private fun populateLifecycleEvents(h: AuditHarness): String {
    h.engine.startExam(h.adminToken)
    val login = h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.10")
    val bearer = "Bearer ${login.sessionToken}"
    h.engine.confirmIdentity(bearer)
    h.engine.submitAnswers(
      bearer,
      512,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("ev-1", "exam_audit_2026", login.sessionId, "q1", 1, h.clock.nowMs() + 100, 1, SingleChoicePayload(selected = "a")),
          AnswerEvent("ev-2", "exam_audit_2026", login.sessionId, "q2", 2, h.clock.nowMs() + 200, 1, TrueFalsePayload(value = true)),
        ),
      ),
    )
    h.engine.submitExam(bearer, SubmissionRequest(login.sessionId, "sub-audit-1"))
    return login.sessionToken
  }

  // 1. Valid lifecycle chain
  @Test
  fun `full exam lifecycle produces contiguous 0-indexed SHA-256 hash chain from genesis`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_valid_chain.db")
    try {
      populateLifecycleEvents(h)
      h.engine.endExam(h.adminToken)

      val entries = h.engine.getAuditEntries(h.adminToken)
      assertTrue("Expected at least 6 lifecycle audit entries", entries.size >= 6)
      assertEquals(0L, entries.first().index)
      assertEquals(AuditChainHasher.GENESIS_HASH_HEX, entries.first().previousHashHex)

      for (i in entries.indices) {
        assertEquals(i.toLong(), entries[i].index)
        if (i > 0) {
          assertEquals(entries[i - 1].entryHashHex, entries[i].previousHashHex)
        }
      }

      val check = h.engine.verifyAuditChain(h.adminToken)
      assertTrue(check.valid)
      assertEquals(entries.size, check.checkedEntries)
      assertTrue(h.store.runIntegrityAndRecoveryCheck().isHealthy)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 2. Security denial audit events commit durably (not rolled back on EngineException)
  @Test
  fun `security denial audit events commit durably on login conflict, failed admin password change, and student token on admin`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_security_denial_commits.db")
    try {
      val setupResult = h.engine.setupAdminPassword("InitialAdminPass#2026")
      val liveAdminToken = setupResult.adminToken
      h.engine.startExam(liveAdminToken)

      val login = h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.11")
      val studentBearer = "Bearer ${login.sessionToken}"

      // A. Login conflict while active session exists must return 409 AND persist LOGIN_CONFLICT_SESSION_EXISTS
      try {
        h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.12")
        fail("Expected 409 SESSION_EXISTS")
      } catch (e: EngineException) {
        assertEquals(409, e.httpStatus)
        assertEquals(ErrorCode.SESSION_EXISTS, e.error.code)
      }

      // B. Wrong current password on changeAdminPassword must return 401 AND persist ADMIN_PASSWORD_CHANGE_FAILED
      try {
        h.engine.changeAdminPassword(liveAdminToken, "WrongCurrentPass#99", "NewStrongPass#2026")
        fail("Expected 401 INVALID_CREDENTIALS")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }

      // C. Student bearer token on admin endpoint must return 403 AND persist STUDENT_TOKEN_REJECTED_ON_ADMIN
      try {
        h.engine.getAuditEntries(studentBearer)
        fail("Expected 403 FORBIDDEN")
      } catch (e: EngineException) {
        assertEquals(403, e.httpStatus)
        assertEquals(ErrorCode.FORBIDDEN, e.error.code)
      }

      val eventTypes = h.store.listAuditEntries().map { it.eventType }
      assertTrue("LOGIN_CONFLICT_SESSION_EXISTS must persist durably", "LOGIN_CONFLICT_SESSION_EXISTS" in eventTypes)
      assertTrue("ADMIN_PASSWORD_CHANGE_FAILED must persist durably", "ADMIN_PASSWORD_CHANGE_FAILED" in eventTypes)
      assertTrue("STUDENT_TOKEN_REJECTED_ON_ADMIN must persist durably", "STUDENT_TOKEN_REJECTED_ON_ADMIN" in eventTypes)
      assertTrue(h.store.verifyChain().valid)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 3. Tampering summary detected at exact index
  @Test
  fun `tampering summary in SQLite breaks verifyChain at exact tampered index`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_tamper_summary.db")
    try {
      populateLifecycleEvents(h)
      val sqlite = h.db.openHelper.writableDatabase
      sqlite.execSQL("UPDATE audit_entries SET summary = 'Altered exam record' WHERE entryIndex = 2")

      val result = h.store.verifyChain()
      assertFalse(result.valid)
      assertEquals(2L, result.brokenAtIndex)
      assertTrue(result.reason!!.contains("Entry hash mismatch"))

      val report = h.store.runIntegrityAndRecoveryCheck()
      assertFalse(report.isHealthy)
      assertFalse(report.auditChainResult.valid)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 4. Tampering metadata fields (timestampMs, eventType, actorType, actorId)
  @Test
  fun `tampering timestampMs, eventType, actorType, or actorId breaks verifyChain at exact index`() = runBlocking(Dispatchers.IO) {
    val mutations = listOf(
      "UPDATE audit_entries SET timestampMs = timestampMs + 1 WHERE entryIndex = 1",
      "UPDATE audit_entries SET eventType = 'FORGED_EVENT' WHERE entryIndex = 1",
      "UPDATE audit_entries SET actorType = 'FORGED_ACTOR' WHERE entryIndex = 1",
      "UPDATE audit_entries SET actorId = 'S999' WHERE entryIndex = 1",
    )
    mutations.forEachIndexed { idx, sql ->
      val h = createHarness("p15_tamper_field_$idx.db")
      try {
        populateLifecycleEvents(h)
        h.db.openHelper.writableDatabase.execSQL(sql)
        val result = h.store.verifyChain()
        assertFalse("Mutation '$sql' must invalidate audit chain", result.valid)
        assertEquals(1L, result.brokenAtIndex)
      } finally {
        h.closeAndCleanup()
      }
    }
  }

  // 5. Tampering genesis previousHashHex or malformed hashes
  @Test
  fun `tampering genesis previousHashHex or writing malformed hex hashes is detected`() = runBlocking(Dispatchers.IO) {
    val h1 = createHarness("p15_tamper_genesis.db")
    try {
      populateLifecycleEvents(h1)
      h1.db.openHelper.writableDatabase.execSQL(
        "UPDATE audit_entries SET previousHashHex = '${"a".repeat(64)}' WHERE entryIndex = 0",
      )
      val check1 = h1.store.verifyChain()
      assertFalse(check1.valid)
      assertEquals(0L, check1.brokenAtIndex)
      assertTrue(check1.reason!!.contains("Previous hash mismatch"))
    } finally {
      h1.closeAndCleanup()
    }

    val h2 = createHarness("p15_malformed_hash.db")
    try {
      populateLifecycleEvents(h2)
      h2.db.openHelper.writableDatabase.execSQL(
        "UPDATE audit_entries SET entryHashHex = 'not-a-valid-sha256' WHERE entryIndex = 2",
      )
      val check2 = h2.store.verifyChain()
      assertFalse(check2.valid)
      assertEquals(2L, check2.brokenAtIndex)
      assertTrue(check2.reason!!.contains("Malformed entry hash"))
    } finally {
      h2.closeAndCleanup()
    }
  }

  // 6. Deleting middle entry detected
  @Test
  fun `deleting a middle audit row creates index discontinuity detected by verifyChain`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_delete_middle.db")
    try {
      populateLifecycleEvents(h)
      h.db.openHelper.writableDatabase.execSQL("DELETE FROM audit_entries WHERE entryIndex = 2")

      val check = h.store.verifyChain()
      assertFalse(check.valid)
      assertEquals(3L, check.brokenAtIndex)
      assertTrue(check.reason!!.contains("Index mismatch"))
    } finally {
      h.closeAndCleanup()
    }
  }

  // 7. Deleting genesis entry (head truncation) detected
  @Test
  fun `deleting audit entry 0 head truncation is detected by verifyChain`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_delete_head.db")
    try {
      populateLifecycleEvents(h)
      h.db.openHelper.writableDatabase.execSQL("DELETE FROM audit_entries WHERE entryIndex = 0")

      val check = h.store.verifyChain()
      assertFalse(check.valid)
      assertEquals(1L, check.brokenAtIndex)
      assertTrue(check.reason!!.contains("Index mismatch"))
    } finally {
      h.closeAndCleanup()
    }
  }

  // 8. Complete audit table wipe detected when exam activity exists
  @Test
  fun `wiping all audit rows while exam activity exists fails runIntegrityAndRecoveryCheck`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_wipe_all_audit.db")
    try {
      populateLifecycleEvents(h)
      h.db.openHelper.writableDatabase.execSQL("DELETE FROM audit_entries")

      val report = h.store.runIntegrityAndRecoveryCheck()
      assertFalse("Wiped audit log with recorded exam activity must fail closed", report.isHealthy)
      assertFalse(report.auditChainResult.valid)
      assertEquals(0, report.auditEntryCount)
      assertTrue(report.issues.any { it.contains("empty despite recorded exam activity") })
    } finally {
      h.closeAndCleanup()
    }
  }

  // 9. Append input validation on both RoomExamStore and InMemoryExamStore
  @Test
  fun `appendAudit rejects blank eventType, blank actorType, and negative timestampMs`() = runBlocking(Dispatchers.IO) {
    val memStore = InMemoryExamStore()
    val h = createHarness("p15_input_validation.db")
    try {
      listOf(memStore, h.store).forEach { repo ->
        try {
          repo.appendAudit(timestampMs = -1L, eventType = "TEST", actorType = "SYSTEM", actorId = null, summary = "bad")
          fail("Expected IllegalArgumentException for negative timestamp")
        } catch (_: IllegalArgumentException) {
          // expected
        }
        try {
          repo.appendAudit(timestampMs = 1_000L, eventType = "  ", actorType = "SYSTEM", actorId = null, summary = "bad")
          fail("Expected IllegalArgumentException for blank eventType")
        } catch (_: IllegalArgumentException) {
          // expected
        }
        try {
          repo.appendAudit(timestampMs = 1_000L, eventType = "TEST", actorType = "", actorId = null, summary = "bad")
          fail("Expected IllegalArgumentException for blank actorType")
        } catch (_: IllegalArgumentException) {
          // expected
        }
      }
      assertEquals(0, memStore.listAuditEntries().size)
      assertEquals(0, h.store.listAuditEntries().size)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 10. Failed database transaction rolls back audit entry atomically
  @Test
  fun `failed transaction before durable commit rolls back audit entry atomically and keeps chain valid`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_tx_rollback.db")
    try {
      h.engine.startExam(h.adminToken)
      val login = h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.20")
      val bearer = "Bearer ${login.sessionToken}"
      h.engine.confirmIdentity(bearer)

      val countBefore = h.store.listAuditEntries().size
      h.store.failNextCommitBeforeDurableWrite = true
      try {
        h.engine.submitAnswers(
          bearer,
          512,
          AnswerBatchRequest(
            listOf(
              AnswerEvent("ev-rb", "exam_audit_2026", login.sessionId, "q1", 1, h.clock.nowMs() + 100, 1, SingleChoicePayload(selected = "a")),
            ),
          ),
        )
        fail("Expected SimulatedCommitFailureException")
      } catch (_: SimulatedCommitFailureException) {
        // expected
      }

      assertEquals("Failed commit must not leave orphaned audit entries", countBefore, h.store.listAuditEntries().size)
      assertTrue(h.store.verifyChain().valid)

      // Subsequent normal commit chains seamlessly at the exact next index
      h.engine.submitAnswers(
        bearer,
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("ev-ok", "exam_audit_2026", login.sessionId, "q1", 1, h.clock.nowMs() + 200, 1, SingleChoicePayload(selected = "a")),
          ),
        ),
      )
      assertEquals(countBefore + 1, h.store.listAuditEntries().size)
      assertTrue(h.store.verifyChain().valid)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 11. Concurrent multi-threaded audit writes stay serialized and unbroken
  @Test
  fun `concurrent multi-threaded mutations produce a strictly ordered unbroken audit chain`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_concurrent_audit.db")
    val pool = Executors.newFixedThreadPool(6)
    try {
      h.engine.startExam(h.adminToken)
      val s1 = h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.31")
      val s2 = h.engine.login(LoginRequest("AUD777", "S102", "112233", 1), "192.168.1.32")
      h.engine.confirmIdentity("Bearer ${s1.sessionToken}")
      h.engine.confirmIdentity("Bearer ${s2.sessionToken}")

      val workerCount = 24
      val startGate = CountDownLatch(1)
      val tasks = (0 until workerCount).map { i ->
        Callable {
          startGate.await(5, TimeUnit.SECONDS)
          when (i % 3) {
            0 -> h.store.appendAudit(
              timestampMs = h.clock.nowMs() + i,
              eventType = "CONCURRENT_DIRECT_$i",
              actorType = "SYSTEM",
              actorId = "worker_$i",
              summary = "Direct concurrent audit entry $i",
            )
            1 -> h.engine.extendStudentDeadline(
              h.adminToken,
              if (i % 2 == 0) "S101" else "S102",
              60_000L,
            )
            else -> try {
              h.engine.getAuditEntries("Bearer ${s1.sessionToken}")
            } catch (_: EngineException) {
              // expected 403 + STUDENT_TOKEN_REJECTED_ON_ADMIN audit append
            }
          }
        }
      }
      val futures = tasks.map { pool.submit(it) }
      startGate.countDown()
      futures.forEach { it.get(15, TimeUnit.SECONDS) }

      val check = h.store.verifyChain()
      assertTrue("Concurrent audit chain must remain unbroken: ${check.reason}", check.valid)
      val entries = h.store.listAuditEntries()
      assertTrue(entries.size >= workerCount + 5)
      assertEquals(entries.indices.map { it.toLong() }, entries.map { it.index })
    } finally {
      pool.shutdownNow()
      h.closeAndCleanup()
    }
  }

  // 12. Zero secret leakage in audit entries
  @Test
  fun `audit log never stores student PINs, admin passwords, bearer tokens, or teacher message text`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_zero_secrets.db")
    try {
      val initialPw = "SuperSecretAdminPw#77"
      val rotatedPw = "RotatedAdminPw#8899"
      val studentNewPin = "987654"
      val secretMessageBody = "CONFIDENTIAL_PROCTOR_TEXT_DO_NOT_AUDIT"

      val setup = h.engine.setupAdminPassword(initialPw)
      val liveAdminToken = setup.adminToken
      h.engine.changeAdminPassword(liveAdminToken, initialPw, rotatedPw)
      h.engine.startExam(liveAdminToken)

      val login = h.engine.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.40")
      val studentToken = login.sessionToken
      val bearer = "Bearer $studentToken"
      h.engine.confirmIdentity(bearer)
      h.engine.createHelpRequest(bearer, HelpRequestCreateRequest(requestId = "help-sec-1", kind = HelpRequestKind.NEED_HELP))
      h.engine.sendTeacherMessage(
        liveAdminToken,
        TeacherMessageCreate(
          text = secretMessageBody,
          severity = MessageSeverity.WARNING,
          target = MessageTarget(MessageTargetType.STUDENT, studentId = "S101"),
        ),
      )
      h.engine.resetStudentPin(liveAdminToken, "S101", studentNewPin)

      val allAuditBlob = h.store.listAuditEntries().joinToString("\n") {
        "${it.eventType}|${it.actorType}|${it.actorId}|${it.summary}"
      }
      val forbiddenSecrets = listOf(
        "654321",
        studentNewPin,
        initialPw,
        rotatedPw,
        liveAdminToken,
        h.adminToken,
        studentToken,
        secretMessageBody,
      )
      forbiddenSecrets.forEach { secret ->
        assertFalse("Audit log leaked forbidden secret!", allAuditBlob.contains(secret))
      }
      assertTrue(h.store.verifyChain().valid)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 13. Student token authorization guard on audit APIs
  @Test
  fun `student tokens are rejected with 403 FORBIDDEN on getAuditEntries and verifyAuditChain`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_authz_guard.db")
    try {
      val studentToken = populateLifecycleEvents(h)
      val studentBearer = "Bearer $studentToken"

      try {
        h.engine.getAuditEntries(studentBearer)
        fail("Expected 403 on getAuditEntries")
      } catch (e: EngineException) {
        assertEquals(403, e.httpStatus)
        assertEquals(ErrorCode.FORBIDDEN, e.error.code)
      }

      try {
        h.engine.verifyAuditChain(studentBearer)
        fail("Expected 403 on verifyAuditChain")
      } catch (e: EngineException) {
        assertEquals(403, e.httpStatus)
        assertEquals(ErrorCode.FORBIDDEN, e.error.code)
      }

      val rejectedAudits = h.engine.getAuditEntries(h.adminToken)
        .filter { it.eventType == "STUDENT_TOKEN_REJECTED_ON_ADMIN" }
      assertEquals(2, rejectedAudits.size)
      assertTrue(h.engine.verifyAuditChain(h.adminToken).valid)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 14. Fail-closed HostController startup on tampered audit log
  @Test
  fun `HostController fails closed into ERROR and blocks server start when audit chain is tampered`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val defaultDbName = ExamHostDatabase.DATABASE_NAME
    val defaultPwFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    HostController.resetForTesting()
    context.deleteDatabase(defaultDbName)
    defaultPwFile.delete()

    val clock = MutableTestClock(1_765_700_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 55).toByte() })

    try {
      // Seed valid exam + audit chain on default DB
      val db1 = ExamHostDatabase.openPersistent(context, defaultDbName)
      val store1 = RoomExamStore(db1)
      try {
        val eng1 = ExamEngine(
          txRunner = store1,
          examRepository = store1,
          rosterRepository = store1,
          sessionRepository = store1,
          answerRepository = store1,
          submissionRepository = store1,
          auditRepository = store1,
          teacherAlertRepository = store1,
          lifecycleEventRepository = store1,
          adminCredentialRepository = store1,
          pinHasher = pinHasher,
          receiptKeyProvider = keyProvider,
          clock = clock,
          teacherMessageRepository = store1,
          helpRequestRepository = store1,
        )
        store1.saveExamDefinition(createSampleExam())
        val salt = pinHasher.newSaltHex()
        store1.upsert(RosterEntry("S101", "Nora Ali", pinHasher.hashPin("654321", salt), salt))
        val adminTok = "admin_hc_tamper_tok"
        store1.saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminTok), "teacher_1", clock.nowMs() + 7_200_000L))
        eng1.startExam(adminTok)
        val login = eng1.login(LoginRequest("AUD777", "S101", "654321", 1), "192.168.1.60")
        eng1.confirmIdentity("Bearer ${login.sessionToken}")

        // Tamper audit entry #1 directly in SQLite
        db1.openHelper.writableDatabase.execSQL(
          "UPDATE audit_entries SET summary = 'TAMPERED_OFFLINE' WHERE entryIndex = 1",
        )
      } finally {
        store1.close()
      }

      // Cold-start HostController -> must fail closed!
      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      val snap = HostController.status.value
      assertEquals(HostRuntimeState.ERROR, snap.state)
      assertFalse("persistenceReady must be false when audit chain is broken", snap.persistenceReady)
      assertNotNull(snap.recoveryReport)
      assertFalse(snap.recoveryReport!!.auditChainResult.valid)
      assertTrue(snap.errorMessage.orEmpty().contains("Audit chain broken"))

      // Attempting to start server must be refused
      HostController.startServerFromUi(context)
      assertEquals(HostRuntimeState.ERROR, HostController.status.value.state)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(defaultDbName)
      defaultPwFile.delete()
    }
  }

  // 15. Audit chain preserved and extended cleanly across make-up exam reset
  @Test
  fun `audit chain remains intact and continues linking across make-up exam reset`() = runBlocking(Dispatchers.IO) {
    val h = createHarness("p15_makeup_continuity.db")
    try {
      populateLifecycleEvents(h)
      h.engine.endExam(h.adminToken)
      val preMakeUpEntries = h.store.listAuditEntries()
      val preMakeUpLastHash = preMakeUpEntries.last().entryHashHex

      h.engine.createMakeUpExam(
        h.adminToken,
        MakeUpExamRequest(
          newTitle = "Audit Make-Up Sitting",
          newJoinCode = "AUD778",
          sectionName = "Make-Up",
          durationMinutes = 45,
        ),
      )

      val postMakeUpEntries = h.store.listAuditEntries()
      assertEquals(preMakeUpEntries.size + 1, postMakeUpEntries.size)
      val makeUpEntry = postMakeUpEntries.last()
      assertEquals("MAKEUP_EXAM_CREATED", makeUpEntry.eventType)
      assertEquals(preMakeUpLastHash, makeUpEntry.previousHashHex)
      assertTrue(h.store.verifyChain().valid)
      assertTrue(h.store.runIntegrityAndRecoveryCheck().isHealthy)
    } finally {
      h.closeAndCleanup()
    }
  }

  // 16. Backup export and restore fail closed on tampered or wiped audit chains
  @Test
  fun `backup export rejects tampered or wiped audit chain and restore rejects tampered backup without corrupting live data`() = runBlocking(Dispatchers.IO) {
    val hSource = createHarness("p15_bak_source.db")
    val hTarget = createHarness("p15_bak_target.db")
    try {
      populateLifecycleEvents(hSource)
      hSource.engine.endExam(hSource.adminToken)

      // Export a clean backup first so we can forge a tampered-audit backup envelope
      val cleanExport = hSource.backupService.exportEncryptedBackup("AuditBackupPass#2026")
      val (cleanPayload, _) = BackupCodec.decryptAndVerify(cleanExport.encryptedBytes, "AuditBackupPass#2026")

      // A. Tamper source SQLite audit chain -> exportEncryptedBackup must fail closed
      hSource.db.openHelper.writableDatabase.execSQL(
        "UPDATE audit_entries SET summary = 'Tampered before export' WHERE entryIndex = 1",
      )
      try {
        hSource.backupService.exportEncryptedBackup("AuditBackupPass#2026")
        fail("Expected BackupCryptoException when exporting tampered audit chain")
      } catch (e: BackupCryptoException) {
        assertTrue(e.message.orEmpty().contains("audit chain is invalid"))
      }

      // B. Wipe source SQLite audit table -> exportEncryptedBackup must fail closed
      hSource.db.openHelper.writableDatabase.execSQL("DELETE FROM audit_entries")
      try {
        hSource.backupService.exportEncryptedBackup("AuditBackupPass#2026")
        fail("Expected BackupCryptoException when exporting wiped audit table")
      } catch (e: BackupCryptoException) {
        assertTrue(e.message.orEmpty().contains("audit log is empty"))
      }

      // C. Seed live data in target (ENDED) and attempt restoring a backup with tampered audit entry
      populateLifecycleEvents(hTarget)
      hTarget.engine.endExam(hTarget.adminToken)
      val targetAuditCountBefore = hTarget.store.listAuditEntries().size
      val targetRosterCountBefore = hTarget.store.listRoster().size

      val tamperedAuditList = cleanPayload.auditEntries.mapIndexed { idx, entry ->
        if (idx == 1) entry.copy(summary = "FORGED_IN_BACKUP") else entry
      }
      val tamperedPayload: BackupBundlePayload = cleanPayload.copy(auditEntries = tamperedAuditList)
      val (tamperedBytes, _) = BackupCodec.encrypt(tamperedPayload, "AuditBackupPass#2026", kdfIterations = 2_000)

      try {
        hTarget.backupService.restoreEncryptedBackup(tamperedBytes, "AuditBackupPass#2026")
        fail("Expected BackupCryptoException when restoring backup with tampered audit chain")
      } catch (e: BackupCryptoException) {
        assertTrue(e.message.orEmpty().contains("audit chain is invalid"))
      }

      // Live target DB must remain completely intact and untouched
      assertEquals(targetAuditCountBefore, hTarget.store.listAuditEntries().size)
      assertEquals(targetRosterCountBefore, hTarget.store.listRoster().size)
      assertTrue(hTarget.store.verifyChain().valid)

      // D. Restore backup with wiped audit entries despite student sessions -> rejected before mutating live data
      val wipedAuditPayload = cleanPayload.copy(auditEntries = emptyList())
      val (wipedBytes, _) = BackupCodec.encrypt(wipedAuditPayload, "AuditBackupPass#2026", kdfIterations = 2_000)
      try {
        hTarget.backupService.restoreEncryptedBackup(wipedBytes, "AuditBackupPass#2026")
        fail("Expected BackupCryptoException when restoring backup with wiped audit log")
      } catch (e: BackupCryptoException) {
        assertTrue(e.message.orEmpty().contains("audit log is empty"))
      }
      assertEquals(targetAuditCountBefore, hTarget.store.listAuditEntries().size)
      assertTrue(hTarget.store.verifyChain().valid)
    } finally {
      hSource.closeAndCleanup()
      hTarget.closeAndCleanup()
    }
  }
}
