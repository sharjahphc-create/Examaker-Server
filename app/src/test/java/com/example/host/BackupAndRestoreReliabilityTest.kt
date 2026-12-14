package com.example.host

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.host.backup.SafBackupManager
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
import com.exammaker.engine.backup.BackupEnvelope
import com.exammaker.engine.backup.BackupStateException
import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.backup.SCRUBBED_CREDENTIAL_SENTINEL
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LifecycleEvent
import com.exammaker.engine.model.LifecycleEventType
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
import com.exammaker.engine.persistence.SimulatedCommitFailureException
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.TeacherMessageCreate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 1.6 — Backup and Restore Reliability Test Suite.
 *
 * Verifies full-fidelity encrypted export/restore across clean installs, v1 compatibility,
 * future schema rejection, zero secret leakage, corruption/tampering/size/passphrase fail-closed
 * handling, pre-write referential integrity validation, active-exam protection, atomic file writes,
 * IOException history recording, transactional rollback on restore commit failure, AES-GCM
 * salt/IV uniqueness, post-restore grading fidelity, post-restore exam continuation, and
 * HostController error recovery via restore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupAndRestoreReliabilityTest {

  private data class BackupHarness(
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
    val adminPwFile: File,
  ) {
    fun closeAndCleanup() {
      store.close()
      context.deleteDatabase(dbName)
      adminPwFile.delete()
    }
  }

  private fun createRichExam(examId: String = "exam_bak_2026"): ExamDefinition = ExamDefinition(
    examId = examId,
    title = "Backup Reliability Math",
    joinCode = "BAK555",
    defaultDurationMs = 3_600_000L,
    questions = listOf(
      ServerQuestion(
        questionId = "q1",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "What is 6 * 7?",
        points = 2.0,
        options = listOf(ServerOption("a", "42"), ServerOption("b", "36")),
        answerKey = AnswerKey.SingleChoice("a"),
      ),
      ServerQuestion(
        questionId = "q2",
        type = QuestionType.TRUE_FALSE,
        prompt = "17 is a prime number.",
        points = 1.0,
        answerKey = AnswerKey.TrueFalse(true),
      ),
    ),
    assets = mapOf(
      "fig1" to ExamAsset("fig1", "image/png", byteArrayOf(10, 20, 30, 40, 50)),
    ),
  )

  private fun createHarness(
    dbName: String,
    seedExam: Boolean = true,
    keySeedOffset: Int = 61,
  ): BackupHarness {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.deleteDatabase(dbName)
    val pwFile = File(context.filesDir, "bak_pw_$dbName.json").also { it.delete() }
    val pwStore = FileAdminPasswordStore(context, storageFile = pwFile)

    val clock = MutableTestClock(1_765_800_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + keySeedOffset).toByte() })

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

    val adminToken = "admin_bak_secret_tok_987"
    if (seedExam) {
      store.saveExamDefinition(createRichExam())
      val s1Salt = pinHasher.newSaltHex()
      val s2Salt = pinHasher.newSaltHex()
      store.upsert(RosterEntry("S101", "Leila Mansour", pinHasher.hashPin("314159", s1Salt), s1Salt, section = "Sec-1"))
      store.upsert(RosterEntry("S102", "Karim Farah", pinHasher.hashPin("271828", s2Salt), s2Salt, section = "Sec-2"))
    }
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_bak",
        expiresAtMs = clock.nowMs() + 7_200_000L,
      ),
    )

    return BackupHarness(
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
      adminPwFile = pwFile,
    )
  }

  private data class PopulatedRun(
    val s1Token: String,
    val s1SessionId: String,
    val s1ReceiptSignature: String,
    val s2Token: String,
    val s2SessionId: String,
  )

  private fun populateRichExamActivity(h: BackupHarness, endExam: Boolean = true): PopulatedRun {
    h.engine.startExam(h.adminToken)
    val s1 = h.engine.login(LoginRequest("BAK555", "S101", "314159", 1), "192.168.1.101")
    val s1Bearer = "Bearer ${s1.sessionToken}"
    h.engine.confirmIdentity(s1Bearer)
    h.engine.extendStudentDeadline(h.adminToken, "S101", 300_000L)
    h.engine.submitAnswers(
      s1Bearer,
      512,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("ev-s1-1", "exam_bak_2026", s1.sessionId, "q1", 1, h.clock.nowMs() + 100, 1, SingleChoicePayload(selected = "a")),
          AnswerEvent("ev-s1-2", "exam_bak_2026", s1.sessionId, "q2", 2, h.clock.nowMs() + 200, 1, TrueFalsePayload(value = true)),
        ),
      ),
    )
    h.engine.recordLifecycleEvents(
      s1Bearer,
      LifecycleBatchRequest(
        listOf(
          LifecycleEvent("lc-1", LifecycleEventType.APP_BACKGROUNDED, h.clock.nowMs() + 250, 2_000L),
        ),
      ),
    )
    val sub = h.engine.submitExam(s1Bearer, SubmissionRequest(s1.sessionId, "sub-s1-idemp"))

    val s2 = h.engine.login(LoginRequest("BAK555", "S102", "271828", 1), "192.168.1.102")
    val s2Bearer = "Bearer ${s2.sessionToken}"
    h.engine.confirmIdentity(s2Bearer)
    h.engine.submitAnswers(
      s2Bearer,
      512,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("ev-s2-1", "exam_bak_2026", s2.sessionId, "q1", 1, h.clock.nowMs() + 300, 1, SingleChoicePayload(selected = "b")),
        ),
      ),
    )
    h.engine.createHelpRequest(s2Bearer, HelpRequestCreateRequest("help-bak-1", HelpRequestKind.NEED_HELP))
    h.engine.sendTeacherMessage(
      h.adminToken,
      TeacherMessageCreate(
        text = "Five minutes remaining.",
        severity = MessageSeverity.INFO,
        target = MessageTarget(MessageTargetType.ALL),
      ),
    )

    if (endExam) {
      h.engine.endExam(h.adminToken)
    } else {
      h.engine.pauseExam(h.adminToken)
    }
    return PopulatedRun(
      s1Token = s1.sessionToken,
      s1SessionId = s1.sessionId,
      s1ReceiptSignature = sub.receipt!!.signature,
      s2Token = s2.sessionToken,
      s2SessionId = s2.sessionId,
    )
  }

  // 1. Full-fidelity v2 backup round-trip across clean install
  @Test
  fun `full-fidelity v2 export and clean-install restore preserves all tables, receipts, messages, help requests, and assets`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_full_src.db")
    val dst = createHarness("p16_full_dst.db", seedExam = false)
    try {
      val run = populateRichExamActivity(src, endExam = true)
      val out = ByteArrayOutputStream()
      val exportRes = SafBackupManager.exportToStream(
        outputStream = out,
        passphrase = "StrongBackup#2026",
        reason = "MANUAL_EXPORT",
        destinationLabel = "math_full.exmbak",
        backupService = src.backupService,
        roomStore = src.store,
      )
      val bytes = out.toByteArray()

      val restoreRes = SafBackupManager.restoreFromStream(
        inputStream = ByteArrayInputStream(bytes),
        passphrase = "StrongBackup#2026",
        sourceLabel = "math_full.exmbak",
        backupService = dst.backupService,
        roomStore = dst.store,
      )

      assertEquals("exam_bak_2026", restoreRes.examId)
      assertEquals(ExamStatus.ENDED, restoreRes.examStatus)
      assertEquals(exportRes.payloadSha256Hex, restoreRes.payloadSha256Hex)
      assertEquals(2, restoreRes.rosterCount)
      assertEquals(2, restoreRes.sessionCount)
      assertEquals(3, restoreRes.answerEventCount)
      assertEquals(2, restoreRes.submissionCount) // S101 submitted + S102 auto-finalized on endExam
      assertTrue(restoreRes.auditChainResult.valid)
      assertEquals(exportRes.auditEntryCount + 1, restoreRes.auditEntryCount) // + BACKUP_RESTORED

      // Verify exam binary asset restored bit-for-bit
      val restoredExam = dst.store.getExamDefinition()!!
      assertArrayEquals(byteArrayOf(10, 20, 30, 40, 50), restoredExam.assets["fig1"]!!.bytes)

      // Verify section & extraTimeMs preserved
      val s1 = dst.store.findByStudentId("S101")!!
      assertEquals("Sec-1", s1.section)
      assertEquals(300_000L, s1.extraTimeMs)

      // Verify lifecycle events, teacher messages (with exact messageSeq), and help requests preserved
      assertEquals(1, dst.store.listLifecycleEventsForExam("exam_bak_2026").size)
      val msgs = dst.store.listMessagesForExam("exam_bak_2026")
      assertEquals(1, msgs.size)
      assertEquals(1, msgs.single().messageSeq)
      assertEquals("Five minutes remaining.", msgs.single().text)
      assertEquals(1, dst.store.listHelpRequestsForExam("exam_bak_2026").size)

      // Verify Ed25519 receipt signature still verifies against exam public key
      val restoredSub = dst.store.findSubmissionByStudent("exam_bak_2026", "S101")!!
      assertEquals(run.s1ReceiptSignature, restoredSub.receipt.signature)
      assertTrue(
        ReceiptSigner.verifyReceipt(
          restoredSub.receipt,
          src.keyProvider.getOrCreateKeyPair(false).publicKeyBase64Url(),
        ),
      )

      // Verify post-restore SQLite integrity, FKs, and audit chain are completely healthy
      val report = dst.store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertTrue(report.sqliteIntegrityOk)
      assertTrue(report.foreignKeyCheckOk)
      assertTrue(report.auditChainResult.valid)
      assertEquals("BACKUP_RESTORED", dst.store.listAuditEntries().last().eventType)
      assertTrue(dst.store.listRecentBackupHistory().first().success)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 2. Schema v1 backward compatibility
  @Test
  fun `restoring schema v1 backup without messages or help requests succeeds cleanly`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_v1_src.db")
    val dst = createHarness("p16_v1_dst.db", seedExam = false)
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("CompatPass#2026")
      val (payload, _) = BackupCodec.decryptAndVerify(exported.encryptedBytes, "CompatPass#2026")

      // Simulate schema v1 backup payload (no teacherMessages or helpRequests)
      val v1Payload = payload.copy(
        backupSchemaVersion = 1,
        teacherMessages = emptyList(),
        helpRequests = emptyList(),
      )
      val (v1Bytes, _) = BackupCodec.encrypt(v1Payload, "CompatPass#2026", kdfIterations = 2_000)

      val restored = dst.backupService.restoreEncryptedBackup(v1Bytes, "CompatPass#2026")
      assertEquals("exam_bak_2026", restored.examId)
      assertEquals(3, restored.answerEventCount)
      assertTrue(dst.store.runIntegrityAndRecoveryCheck().isHealthy)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 3. Unknown future or invalid schema version fails closed without mutating live data
  @Test
  fun `unsupported future or zero backup schema version fails closed without touching live database`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_schema_src.db")
    val dst = createHarness("p16_schema_dst.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("SchemaPass#2026")
      val (payload, _) = BackupCodec.decryptAndVerify(exported.encryptedBytes, "SchemaPass#2026")

      // Put distinct live state in dst (PAUSED)
      dst.engine.startExam(dst.adminToken)
      dst.engine.pauseExam(dst.adminToken)
      val dstAuditBefore = dst.store.listAuditEntries().size

      listOf(0, -1, 3, 99).forEach { badVersion ->
        val badPayload = payload.copy(backupSchemaVersion = badVersion)
        val (badBytes, _) = BackupCodec.encrypt(badPayload, "SchemaPass#2026", kdfIterations = 2_000)
        try {
          dst.backupService.restoreEncryptedBackup(badBytes, "SchemaPass#2026")
          fail("Expected BackupCryptoException for backupSchemaVersion=$badVersion")
        } catch (e: BackupCryptoException) {
          assertTrue(e.message.orEmpty().contains("Unsupported backup schema version"))
        }
      }

      assertEquals(ExamStatus.PAUSED, dst.store.getRuntimeState().status)
      assertEquals(dstAuditBefore, dst.store.listAuditEntries().size)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 4. Zero secret leakage & restored scrubbed credentials cannot authenticate
  @Test
  fun `backups scrub all secrets and restored student PINs and session tokens cannot authenticate`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_sec_src.db")
    val dst = createHarness("p16_sec_dst.db", seedExam = false)
    try {
      val adminPw = "TeacherAdminSecret#99"
      src.engine.setupAdminPassword(adminPw)
      val run = populateRichExamActivity(src, endExam = false) // PAUSED
      val exported = src.backupService.exportEncryptedBackup("ZeroSecret#2026")

      val (payload, _) = BackupCodec.decryptAndVerify(exported.encryptedBytes, "ZeroSecret#2026")
      val decryptedJson = CanonicalJson.wireJson.encodeToString(BackupBundlePayload.serializer(), payload)
      val encryptedText = exported.encryptedBytes.toString(Charsets.UTF_8)
      val s1Entry = src.store.findByStudentId("S101")!!

      listOf("314159", "271828", s1Entry.pinHashHex, s1Entry.pinSaltHex, run.s1Token, run.s2Token, src.adminToken, adminPw)
        .forEach { secret ->
          assertFalse("Encrypted backup leaked secret", encryptedText.contains(secret))
          assertFalse("Decrypted backup leaked secret", decryptedJson.contains(secret))
        }

      dst.backupService.restoreEncryptedBackup(exported.encryptedBytes, "ZeroSecret#2026")
      dst.engine.resumeExam(dst.adminToken)

      // Old PIN must NOT work after restore (scrubbed sentinel)
      assertEquals(SCRUBBED_CREDENTIAL_SENTINEL, dst.store.findByStudentId("S101")!!.pinHashHex)
      try {
        dst.engine.login(LoginRequest("BAK555", "S101", "314159", 1), "192.168.1.10")
        fail("Scrubbed PIN must not authenticate")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
        assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
      }

      // Old session bearer token must NOT work after restore
      try {
        dst.engine.getSessionState("Bearer ${run.s2Token}")
        fail("Scrubbed session token must not authenticate")
      } catch (e: EngineException) {
        assertEquals(401, e.httpStatus)
      }
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 5. Corrupted, truncated, empty, wrong passphrase, tampered ciphertext/AAD fail closed & record history
  @Test
  fun `empty, truncated, garbage, wrong passphrase, and tampered backup files fail closed and log failure history`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_corrupt_src.db")
    val dst = createHarness("p16_corrupt_dst.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("ValidPass#2026")
      val validBytes = exported.encryptedBytes

      // Seed baseline state on dst to confirm it stays untouched
      dst.engine.startExam(dst.adminToken)
      dst.engine.endExam(dst.adminToken)
      val dstAuditBefore = dst.store.listAuditEntries().size

      val env = CanonicalJson.wireJson.decodeFromString(BackupEnvelope.serializer(), validBytes.toString(Charsets.UTF_8))
      val flippedCipher = Base64.getDecoder().decode(env.ciphertextBase64).also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
      val badCipherBytes = CanonicalJson.wireJson.encodeToString(
        BackupEnvelope.serializer(),
        env.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(flippedCipher)),
      ).toByteArray()
      val badAadBytes = CanonicalJson.wireJson.encodeToString(
        BackupEnvelope.serializer(),
        env.copy(kdfIterations = env.kdfIterations + 100),
      ).toByteArray()

      val badCases = listOf(
        "empty" to (ByteArray(0) to "ValidPass#2026"),
        "truncated" to (validBytes.copyOf(validBytes.size / 2) to "ValidPass#2026"),
        "garbage" to ("not-json-at-all".toByteArray() to "ValidPass#2026"),
        "wrong_passphrase" to (validBytes to "WrongPass#2026"),
        "tampered_cipher" to (badCipherBytes to "ValidPass#2026"),
        "tampered_aad" to (badAadBytes to "ValidPass#2026"),
      )

      badCases.forEach { (label, pair) ->
        try {
          SafBackupManager.restoreFromStream(
            inputStream = ByteArrayInputStream(pair.first),
            passphrase = pair.second,
            sourceLabel = "$label.exmbak",
            backupService = dst.backupService,
            roomStore = dst.store,
          )
          fail("Expected BackupCryptoException for case=$label")
        } catch (_: BackupCryptoException) {
          // expected
        }
      }

      // Live target DB completely untouched and every failure recorded in backup_history
      assertEquals(dstAuditBefore, dst.store.listAuditEntries().size)
      val history = dst.store.listRecentBackupHistory()
      assertEquals(badCases.size, history.size)
      assertTrue(history.all { !it.success && it.kind == "RESTORE" })
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 6. Pre-write referential integrity validation rejects broken relationships before touching DB
  @Test
  fun `restore rejects orphaned sessions, orphaned answer events, duplicate roster, and missing exam definition before touching DB`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_ref_src.db")
    val dst = createHarness("p16_ref_dst.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("RefIntegrity#2026")
      val (cleanPayload, _) = BackupCodec.decryptAndVerify(exported.encryptedBytes, "RefIntegrity#2026")

      dst.engine.startExam(dst.adminToken)
      dst.engine.endExam(dst.adminToken)
      val dstAuditBefore = dst.store.listAuditEntries().size

      val invalidPayloads = listOf(
        "orphan_session" to cleanPayload.copy(
          sessions = cleanPayload.sessions.mapIndexed { i, s -> if (i == 0) s.copy(studentId = "S_GHOST") else s },
        ),
        "orphan_answer_event" to cleanPayload.copy(
          answerEvents = cleanPayload.answerEvents.mapIndexed { i, e -> if (i == 0) e.copy(sessionId = "ses_ghost") else e },
        ),
        "orphan_submission" to cleanPayload.copy(
          submissions = cleanPayload.submissions.mapIndexed { i, s -> if (i == 0) s.copy(sessionId = "ses_ghost") else s },
        ),
        "duplicate_roster" to cleanPayload.copy(
          roster = cleanPayload.roster + cleanPayload.roster.first(),
        ),
        "missing_exam_def" to cleanPayload.copy(
          examDefinition = null,
        ),
      )

      invalidPayloads.forEach { (caseName, badPayload) ->
        val (bytes, _) = BackupCodec.encrypt(badPayload, "RefIntegrity#2026", kdfIterations = 2_000)
        try {
          dst.backupService.restoreEncryptedBackup(bytes, "RefIntegrity#2026")
          fail("Expected BackupCryptoException for invalid payload '$caseName'")
        } catch (_: BackupCryptoException) {
          // expected
        }
      }

      // Live target DB completely unchanged
      assertEquals(dstAuditBefore, dst.store.listAuditEntries().size)
      assertTrue(dst.store.runIntegrityAndRecoveryCheck().isHealthy)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 7. Restore strictly blocked while target exam is ACTIVE
  @Test
  fun `restore fails closed with BackupStateException while target exam is ACTIVE and preserves live answers`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_active_src.db")
    val dst = createHarness("p16_active_dst.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("ActiveGuard#2026")

      // Target has an ACTIVE exam with live student answer
      dst.engine.startExam(dst.adminToken)
      val login = dst.engine.login(LoginRequest("BAK555", "S101", "314159", 1), "192.168.1.50")
      val bearer = "Bearer ${login.sessionToken}"
      dst.engine.confirmIdentity(bearer)
      dst.engine.submitAnswers(
        bearer,
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("live-ev-1", "exam_bak_2026", login.sessionId, "q1", 1, dst.clock.nowMs() + 50, 1, SingleChoicePayload(selected = "b")),
          ),
        ),
      )

      try {
        dst.backupService.restoreEncryptedBackup(exported.encryptedBytes, "ActiveGuard#2026")
        fail("Expected BackupStateException when restoring over ACTIVE exam")
      } catch (_: BackupStateException) {
        // expected
      }

      assertEquals(ExamStatus.ACTIVE, dst.store.getRuntimeState().status)
      val liveAnswers = dst.store.getAcceptedAnswers("exam_bak_2026", "S101")
      assertEquals(1, liveAnswers.size)
      assertEquals(SingleChoicePayload(selected = "b"), liveAnswers.single().payload)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 8. Atomic local file export succeeds cleanly and protects pre-existing file on failure
  @Test
  fun `exportToFileAtomically writes verified file cleanly and leaves existing file untouched on export failure`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_atomic_file.db")
    val backupDir = File(src.context.cacheDir, "p16_atomic_backups").apply {
      deleteRecursively()
      mkdirs()
    }
    val targetFile = File(backupDir, "exam_backup.exmbak")
    try {
      populateRichExamActivity(src, endExam = true)

      val res = SafBackupManager.exportToFileAtomically(
        targetFile = targetFile,
        passphrase = "AtomicPass#2026",
        reason = "MANUAL_EXPORT",
        backupService = src.backupService,
        roomStore = src.store,
      )
      assertTrue(targetFile.exists())
      assertEquals(res.encryptedBytes.size.toLong(), targetFile.length())
      assertEquals("No leftover .tmp files allowed", 1, backupDir.listFiles()?.size ?: 0)
      val originalBytes = targetFile.readBytes()

      // Attempt failing export (short passphrase) targeting the exact same file -> must NOT overwrite/corrupt original!
      try {
        SafBackupManager.exportToFileAtomically(
          targetFile = targetFile,
          passphrase = "short",
          reason = "MANUAL_EXPORT",
          backupService = src.backupService,
          roomStore = src.store,
        )
        fail("Expected BackupCryptoException for short passphrase")
      } catch (_: BackupCryptoException) {
        // expected
      }

      assertArrayEquals("Pre-existing backup file must remain intact on failed export", originalBytes, targetFile.readBytes())
      assertEquals("No leftover .tmp files allowed after failure", 1, backupDir.listFiles()?.size ?: 0)
      val history = src.store.listRecentBackupHistory()
      assertEquals(2, history.size)
      assertFalse(history.first().success)
      assertTrue(history.last().success)
    } finally {
      backupDir.deleteRecursively()
      src.closeAndCleanup()
    }
  }

  // 9. Mid-stream IOException during export propagates and records failure in backup_history
  @Test
  fun `mid-stream IOException during export propagates and records failure in backup history`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_io_fail.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val failingStream = object : OutputStream() {
        override fun write(b: Int) {
          throw IOException("Simulated disk full")
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
          throw IOException("Simulated disk full")
        }
      }

      try {
        SafBackupManager.exportToStream(
          outputStream = failingStream,
          passphrase = "DiskFullTest#2026",
          reason = "AUTO_PERIODIC",
          destinationLabel = "usb_full.exmbak",
          backupService = src.backupService,
          roomStore = src.store,
        )
        fail("Expected IOException")
      } catch (e: IOException) {
        assertTrue(e.message.orEmpty().contains("Simulated disk full"))
      }

      val lastHistory = src.store.listRecentBackupHistory().first()
      assertFalse(lastHistory.success)
      assertEquals("AUTO_PERIODIC", lastHistory.kind)
      assertTrue(lastHistory.detail.contains("Simulated disk full"))
    } finally {
      src.closeAndCleanup()
    }
  }

  // 10. Transactional rollback during restore commit leaves existing target DB completely intact
  @Test
  fun `storage failure during restore transaction rolls back completely and preserves pre-existing target data`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_rb_src.db")
    val dst = createHarness("p16_rb_dst.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val exported = src.backupService.exportEncryptedBackup("RollbackPass#2026")

      // Put distinct pre-existing data into dst (PAUSED with its own roster/answer)
      dst.engine.startExam(dst.adminToken)
      val login = dst.engine.login(LoginRequest("BAK555", "S102", "271828", 1), "192.168.1.99")
      dst.engine.confirmIdentity("Bearer ${login.sessionToken}")
      dst.engine.submitAnswers(
        "Bearer ${login.sessionToken}",
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("dst-only-ev", "exam_bak_2026", login.sessionId, "q2", 1, dst.clock.nowMs() + 50, 1, TrueFalsePayload(value = false)),
          ),
        ),
      )
      dst.engine.pauseExam(dst.adminToken)
      val dstAuditBefore = dst.store.listAuditEntries().size

      // Inject SQLite commit failure during restore
      dst.store.failNextCommitBeforeDurableWrite = true
      try {
        dst.backupService.restoreEncryptedBackup(exported.encryptedBytes, "RollbackPass#2026")
        fail("Expected SimulatedCommitFailureException")
      } catch (_: SimulatedCommitFailureException) {
        // expected
      }

      // Pre-existing target state must be 100% preserved!
      assertEquals(ExamStatus.PAUSED, dst.store.getRuntimeState().status)
      assertEquals(dstAuditBefore, dst.store.listAuditEntries().size)
      val s2Answers = dst.store.getAcceptedAnswers("exam_bak_2026", "S102")
      assertEquals(1, s2Answers.size)
      assertEquals(TrueFalsePayload(value = false), s2Answers.single().payload)
      assertTrue(dst.store.runIntegrityAndRecoveryCheck().isHealthy)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 11. Consecutive backup exports use fresh random salt and IV (zero AES-GCM nonce reuse)
  @Test
  fun `consecutive backup exports generate unique random salts and IVs with identical payload hash`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_nonce_unique.db")
    try {
      populateRichExamActivity(src, endExam = true)
      val e1 = src.backupService.exportEncryptedBackup("SamePass#2026")
      val e2 = src.backupService.exportEncryptedBackup("SamePass#2026")

      assertEquals(e1.payloadSha256Hex, e2.payloadSha256Hex)
      val env1 = CanonicalJson.wireJson.decodeFromString(BackupEnvelope.serializer(), e1.encryptedBytes.toString(Charsets.UTF_8))
      val env2 = CanonicalJson.wireJson.decodeFromString(BackupEnvelope.serializer(), e2.encryptedBytes.toString(Charsets.UTF_8))

      assertNotEquals("Salts must be freshly randomized per export", env1.saltHex, env2.saltHex)
      assertNotEquals("GCM IVs must NEVER repeat across exports", env1.ivHex, env2.ivHex)
      assertNotEquals(env1.ciphertextBase64, env2.ciphertextBase64)
    } finally {
      src.closeAndCleanup()
    }
  }

  // 12. Grading report and CSV export match identically after clean-install restore
  @Test
  fun `grading results report and exported CSV match identically after clean-install restore`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_grade_src.db")
    val dst = createHarness("p16_grade_dst.db", seedExam = false)
    try {
      populateRichExamActivity(src, endExam = true)
      val srcReport = src.engine.getResultsReport(src.adminToken)
      val srcCsv = src.engine.exportResultsCsv(src.adminToken)

      val exported = src.backupService.exportEncryptedBackup("GradingPass#2026")
      dst.backupService.restoreEncryptedBackup(exported.encryptedBytes, "GradingPass#2026")

      val dstReport = dst.engine.getResultsReport(dst.adminToken)
      val dstCsv = dst.engine.exportResultsCsv(dst.adminToken)

      assertEquals(srcReport.studentResults.size, dstReport.studentResults.size)
      assertEquals(srcReport.studentResults.map { it.studentId to it.earnedPoints }, dstReport.studentResults.map { it.studentId to it.earnedPoints })
      assertEquals(srcCsv, dstCsv)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 13. Post-restore exam continuation: resume PAUSED exam, reset PIN, accept new answers, end exam
  @Test
  fun `restored PAUSED exam can be resumed, student PIN reset, answers continued, and ended with unbroken audit chain`() = runBlocking(Dispatchers.IO) {
    val src = createHarness("p16_cont_src.db")
    val dst = createHarness("p16_cont_dst.db", seedExam = false)
    try {
      populateRichExamActivity(src, endExam = false) // PAUSED
      val exported = src.backupService.exportEncryptedBackup("ContinuePass#2026")
      dst.backupService.restoreEncryptedBackup(exported.encryptedBytes, "ContinuePass#2026")

      assertEquals(ExamStatus.PAUSED, dst.store.getRuntimeState().status)

      // Teacher resets S102's scrubbed PIN and resumes the exam on the new host
      dst.engine.resetStudentPin(dst.adminToken, "S102", "445566")
      dst.engine.resumeExam(dst.adminToken)

      // S102 logs in on the new host (old scrubbed session was revoked by resetStudentPin)
      val newLogin = dst.engine.login(LoginRequest("BAK555", "S102", "445566", 1), "192.168.1.200")
      val bearer = "Bearer ${newLogin.sessionToken}"
      dst.engine.confirmIdentity(bearer)
      dst.engine.submitAnswers(
        bearer,
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("post-restore-q2", "exam_bak_2026", newLogin.sessionId, "q2", 1, dst.clock.nowMs() + 1_000, 1, TrueFalsePayload(value = true)),
          ),
        ),
      )
      dst.engine.submitExam(bearer, SubmissionRequest(newLogin.sessionId, "sub-s2-post-restore"))
      dst.engine.endExam(dst.adminToken)

      // Both pre-restore answer (q1) and post-restore answer (q2) are preserved!
      val s2Accepted = dst.store.getAcceptedAnswers("exam_bak_2026", "S102")
      assertEquals(setOf("q1", "q2"), s2Accepted.map { it.questionId }.toSet())
      assertTrue(dst.store.runIntegrityAndRecoveryCheck().isHealthy)
      assertTrue(dst.store.verifyChain().valid)
    } finally {
      src.closeAndCleanup()
      dst.closeAndCleanup()
    }
  }

  // 14. HostController refuses locked export/restore and recovers from ERROR state via verified restore
  @Test
  fun `HostController blocks locked backup actions and recovers from ERROR state when healthy backup is restored`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val defaultDbName = ExamHostDatabase.DATABASE_NAME
    val defaultPwFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    val backupFile = File(context.cacheDir, "p16_hc_recovery_backup.exmbak").also { it.delete() }
    HostController.resetForTesting()
    context.deleteDatabase(defaultDbName)
    defaultPwFile.delete()

    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 77).toByte() })
    val src = createHarness("p16_hc_src.db", keySeedOffset = 77)

    try {
      // Export a verified healthy backup from src to a local file URI
      populateRichExamActivity(src, endExam = true)
      SafBackupManager.exportToFileAtomically(
        targetFile = backupFile,
        passphrase = "HostRecover#2026",
        reason = "MANUAL_EXPORT",
        backupService = src.backupService,
        roomStore = src.store,
      )

      // Seed default DB and tamper its audit table so HostController starts in ERROR state
      val badDb = ExamHostDatabase.openPersistent(context, defaultDbName)
      val badStore = RoomExamStore(badDb)
      try {
        badStore.appendAudit(1_765_800_000_000L, "EXAM_STARTED", "TEACHER_ADMIN", "t1", "started")
        badDb.openHelper.writableDatabase.execSQL("UPDATE audit_entries SET summary = 'CORRUPTED' WHERE entryIndex = 0")
      } finally {
        badStore.close()
      }

      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      assertEquals(HostRuntimeState.ERROR, HostController.status.value.state)
      assertFalse(HostController.status.value.persistenceReady)

      // Locked teacher controls must reject export and restore
      val fileUri = Uri.fromFile(backupFile)
      assertTrue(HostController.exportBackupToUri(context, fileUri, "HostRecover#2026").isFailure)
      assertTrue(HostController.restoreBackupFromUri(context, fileUri, "HostRecover#2026").isFailure)

      // Unlock teacher controls via password setup and restore the healthy backup
      assertTrue(HostController.setupAdminPassword(context, "TeacherUnlock#2026"))
      val restoreResult = HostController.restoreBackupFromUri(context, fileUri, "HostRecover#2026")
      assertTrue("Restore from healthy backup should succeed: ${restoreResult.exceptionOrNull()}", restoreResult.isSuccess)

      // HostController must recover out of ERROR into STOPPED with persistenceReady = true!
      val recoveredSnap = HostController.status.value
      assertEquals(HostRuntimeState.STOPPED, recoveredSnap.state)
      assertTrue(recoveredSnap.persistenceReady)
      assertNull(recoveredSnap.errorMessage)
      assertNull(recoveredSnap.backupErrorMessage)
      assertEquals(ExamStatus.ENDED, recoveredSnap.examStatus)
      assertTrue(recoveredSnap.recoveryReport!!.isHealthy)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(defaultDbName)
      defaultPwFile.delete()
      backupFile.delete()
      src.closeAndCleanup()
    }
  }
}
