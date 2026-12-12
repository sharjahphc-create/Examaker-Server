package com.example.host

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.host.backup.SafBackupManager
import com.example.host.persistence.ActiveExamMigrationBlockedException
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupCryptoException
import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.backup.SCRUBBED_CREDENTIAL_SENTINEL
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.AuditChainHasher
import com.exammaker.engine.persistence.SimulatedCommitFailureException
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.MakeUpExamRequest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
class RoomPersistenceAndBackupTest {

  private fun createSampleExam(): ExamDefinition = ExamDefinition(
    examId = "exam_wal_2026",
    title = "Chemistry Final",
    joinCode = "CHM900",
    defaultDurationMs = 3_600_000L,
    questions = listOf(
      ServerQuestion(
        questionId = "q1",
        type = QuestionType.SINGLE_CHOICE,
        prompt = "Chemical symbol for Gold?",
        options = listOf(ServerOption("a", "Au"), ServerOption("b", "Ag")),
        answerKey = AnswerKey.SingleChoice("a"),
      ),
      ServerQuestion(
        questionId = "q2",
        type = QuestionType.TRUE_FALSE,
        prompt = "Water boils at 100C at 1 atm.",
        answerKey = AnswerKey.TrueFalse(true),
      ),
    ),
  )

  private fun buildEngineOverRoom(
    store: RoomExamStore,
    clock: MutableTestClock,
    keyProvider: InMemoryReceiptKeyProvider,
  ): ExamEngine = ExamEngine(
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
    receiptKeyProvider = keyProvider,
    clock = clock,
  )

  private fun seedV1Database(context: Context, dbName: String, runtimeStatus: String) {
    context.deleteDatabase(dbName)
    val helper = object : SQLiteOpenHelper(context, dbName, null, 1) {
      override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("PRAGMA foreign_keys = ON")
        db.execSQL(
          """
          CREATE TABLE `exam_definition` (
            `singletonId` INTEGER NOT NULL,
            `examId` TEXT NOT NULL,
            `definitionJson` TEXT NOT NULL,
            PRIMARY KEY(`singletonId`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `exam_runtime_state` (
            `singletonId` INTEGER NOT NULL,
            `status` TEXT NOT NULL,
            `startedAtMs` INTEGER,
            `baseDeadlineMs` INTEGER,
            `pausedAtMs` INTEGER,
            `totalPausedMs` INTEGER NOT NULL,
            `endedAtMs` INTEGER,
            PRIMARY KEY(`singletonId`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `roster_entries` (
            `studentId` TEXT NOT NULL,
            `displayName` TEXT NOT NULL,
            `pinHashHex` TEXT NOT NULL,
            `pinSaltHex` TEXT NOT NULL,
            `extraTimeMs` INTEGER NOT NULL,
            `lockedByNotMe` INTEGER NOT NULL,
            `failedLoginAttempts` INTEGER NOT NULL,
            `lockoutUntilMs` INTEGER,
            `replacementApproved` INTEGER NOT NULL,
            PRIMARY KEY(`studentId`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `student_sessions` (
            `sessionId` TEXT NOT NULL,
            `examId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `tokenHashHex` TEXT NOT NULL,
            `tokenExpiresAtMs` INTEGER NOT NULL,
            `createdAtMs` INTEGER NOT NULL,
            `lastHeartbeatAtMs` INTEGER NOT NULL,
            `identityConfirmed` INTEGER NOT NULL,
            `revokedAtMs` INTEGER,
            `revocationReason` TEXT,
            `questionOrderJson` TEXT NOT NULL,
            `optionOrdersJson` TEXT NOT NULL,
            `lastAcceptedSequence` INTEGER NOT NULL,
            PRIMARY KEY(`sessionId`),
            FOREIGN KEY(`studentId`) REFERENCES `roster_entries`(`studentId`) ON UPDATE NO ACTION ON DELETE RESTRICT
          )
          """.trimIndent(),
        )
        db.execSQL("CREATE INDEX `index_student_sessions_studentId` ON `student_sessions` (`studentId`)")
        db.execSQL("CREATE UNIQUE INDEX `index_student_sessions_tokenHashHex` ON `student_sessions` (`tokenHashHex`)")
        db.execSQL(
          """
          CREATE TABLE `answer_events` (
            `rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `eventId` TEXT NOT NULL,
            `examId` TEXT NOT NULL,
            `sessionId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `questionId` TEXT NOT NULL,
            `sequenceNumber` INTEGER NOT NULL,
            `clientTimestampMs` INTEGER NOT NULL,
            `serverTimestampMs` INTEGER NOT NULL,
            `schemaVersion` INTEGER NOT NULL,
            `payloadJson` TEXT NOT NULL,
            `status` TEXT NOT NULL,
            `rejectionReason` TEXT,
            FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT
          )
          """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX `index_answer_events_sessionId_eventId` ON `answer_events` (`sessionId`, `eventId`)")
        db.execSQL("CREATE INDEX `index_answer_events_examId_studentId` ON `answer_events` (`examId`, `studentId`)")
        db.execSQL("CREATE INDEX `index_answer_events_sessionId` ON `answer_events` (`sessionId`)")
        db.execSQL(
          """
          CREATE TABLE `accepted_answers` (
            `examId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `questionId` TEXT NOT NULL,
            `payloadJson` TEXT NOT NULL,
            `updatedAtMs` INTEGER NOT NULL,
            PRIMARY KEY(`examId`, `studentId`, `questionId`),
            FOREIGN KEY(`studentId`) REFERENCES `roster_entries`(`studentId`) ON UPDATE NO ACTION ON DELETE RESTRICT
          )
          """.trimIndent(),
        )
        db.execSQL("CREATE INDEX `index_accepted_answers_studentId` ON `accepted_answers` (`studentId`)")
        db.execSQL(
          """
          CREATE TABLE `submissions` (
            `examId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `submissionId` TEXT NOT NULL,
            `receiptId` TEXT NOT NULL,
            `sessionId` TEXT NOT NULL,
            `idempotencyKey` TEXT NOT NULL,
            `serverTimestampMs` INTEGER NOT NULL,
            `answersSha256Hex` TEXT NOT NULL,
            `serverFinalized` INTEGER NOT NULL,
            `receiptJson` TEXT NOT NULL,
            PRIMARY KEY(`examId`, `studentId`),
            FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT
          )
          """.trimIndent(),
        )
        db.execSQL("CREATE INDEX `index_submissions_sessionId` ON `submissions` (`sessionId`)")
        db.execSQL(
          """
          CREATE TABLE `audit_entries` (
            `entryIndex` INTEGER NOT NULL,
            `timestampMs` INTEGER NOT NULL,
            `eventType` TEXT NOT NULL,
            `actorType` TEXT NOT NULL,
            `actorId` TEXT,
            `summary` TEXT NOT NULL,
            `previousHashHex` TEXT NOT NULL,
            `entryHashHex` TEXT NOT NULL,
            PRIMARY KEY(`entryIndex`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `teacher_alerts` (
            `alertId` TEXT NOT NULL,
            `type` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `sessionId` TEXT,
            `message` TEXT NOT NULL,
            `createdAtMs` INTEGER NOT NULL,
            `resolved` INTEGER NOT NULL,
            PRIMARY KEY(`alertId`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `lifecycle_events` (
            `sessionId` TEXT NOT NULL,
            `eventId` TEXT NOT NULL,
            `examId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `type` TEXT NOT NULL,
            `clientTimestampMs` INTEGER NOT NULL,
            `serverTimestampMs` INTEGER NOT NULL,
            `durationMs` INTEGER,
            PRIMARY KEY(`sessionId`, `eventId`),
            FOREIGN KEY(`sessionId`) REFERENCES `student_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE RESTRICT
          )
          """.trimIndent(),
        )
        db.execSQL("CREATE INDEX `index_lifecycle_events_examId` ON `lifecycle_events` (`examId`)")
        db.execSQL("CREATE INDEX `index_lifecycle_events_sessionId` ON `lifecycle_events` (`sessionId`)")
        db.execSQL(
          """
          CREATE TABLE `admin_tokens` (
            `tokenHashHex` TEXT NOT NULL,
            `adminId` TEXT NOT NULL,
            `expiresAtMs` INTEGER NOT NULL,
            `revoked` INTEGER NOT NULL,
            PRIMARY KEY(`tokenHashHex`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE TABLE `host_meta` (
            `singletonId` INTEGER NOT NULL,
            `backupTreeUri` TEXT,
            PRIMARY KEY(`singletonId`)
          )
          """.trimIndent(),
        )

        // Populate v1 rows
        db.execSQL(
          "INSERT INTO exam_runtime_state VALUES (1, ?, 1765526000000, 1765529600000, NULL, 0, NULL)",
          arrayOf(runtimeStatus),
        )
        db.execSQL(
          "INSERT INTO roster_entries VALUES ('S9001', 'Nadia Ali', 'hash1', 'salt1', 0, 0, 0, NULL, 0)",
        )
        db.execSQL(
          "INSERT INTO student_sessions VALUES ('sess_v1', 'exam_v1', 'S9001', 'tokhash_v1', 1765536000000, 1765526001000, 1765526002000, 1, NULL, NULL, '[\"q1\"]', '{}', 1)",
        )
        db.execSQL(
          "INSERT INTO answer_events (eventId, examId, sessionId, studentId, questionId, sequenceNumber, clientTimestampMs, serverTimestampMs, schemaVersion, payloadJson, status, rejectionReason) " +
            "VALUES ('ev_v1', 'exam_v1', 'sess_v1', 'S9001', 'q1', 1, 1765526010000, 1765526010100, 1, '{\"type\":\"SINGLE_CHOICE\",\"selected\":\"a\"}', 'ACCEPTED', NULL)",
        )
        db.execSQL(
          "INSERT INTO accepted_answers VALUES ('exam_v1', 'S9001', 'q1', '{\"type\":\"SINGLE_CHOICE\",\"selected\":\"a\"}', 1765526010100)",
        )
        val genesisHash = AuditChainHasher.computeEntryHash(
          index = 0L,
          timestampMs = 1765526000000L,
          eventType = "EXAM_STARTED",
          actorType = "TEACHER",
          actorId = "teacher_1",
          summary = "v1 exam started",
          previousHashHex = AuditChainHasher.GENESIS_HASH_HEX,
        )
        db.execSQL(
          "INSERT INTO audit_entries VALUES (0, 1765526000000, 'EXAM_STARTED', 'TEACHER', 'teacher_1', 'v1 exam started', ?, ?)",
          arrayOf(AuditChainHasher.GENESIS_HASH_HEX, genesisHash),
        )
        db.execSQL("INSERT INTO host_meta VALUES (1, 'content://com.android.externalstorage/tree/primary%3ABackups')")
      }

      override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
    helper.writableDatabase.close()
    helper.close()
  }

  @Test
  fun `SQLite WAL pragmas, unclean process-death recovery, and graceful WAL checkpoint work end-to-end`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s4_recovery_test.db"
    context.deleteDatabase(dbName)

    val clock = MutableTestClock(1_765_526_000_000L)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 11).toByte() })
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    val db1 = ExamHostDatabase.openPersistent(context, dbName)
    val store1 = RoomExamStore(db1)

    // Verify SQLite WAL, foreign_keys=ON, synchronous=FULL
    val sqlite = db1.openHelper.writableDatabase
    val journalMode = sqlite.query("PRAGMA journal_mode").use { it.moveToFirst(); it.getString(0) }
    val foreignKeys = sqlite.query("PRAGMA foreign_keys").use { it.moveToFirst(); it.getInt(0) }
    val synchronous = sqlite.query("PRAGMA synchronous").use { it.moveToFirst(); it.getInt(0) }
    assertEquals("wal", journalMode.lowercase())
    assertEquals(1, foreignKeys)
    assertEquals(2, synchronous)

    val engine1 = buildEngineOverRoom(store1, clock, keyProvider)
    store1.saveExamDefinition(createSampleExam())
    val salt = pinHasher.newSaltHex()
    store1.upsert(
      RosterEntry(
        studentId = "S3001",
        displayName = "Tariq Mansour",
        pinSaltHex = salt,
        pinHashHex = pinHasher.hashPin("552211", salt),
      ),
    )
    val adminToken = "admin_s4_tok"
    store1.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )

    store1.markServerRunningUncleanFlag()
    engine1.startExam(adminToken)

    val login = engine1.login(LoginRequest("CHM900", "S3001", "552211", 1), "192.168.1.30")
    val bearer = "Bearer ${login.sessionToken}"
    engine1.confirmIdentity(bearer)

    val batch = engine1.submitAnswers(
      bearer,
      1024,
      AnswerBatchRequest(
        listOf(
          AnswerEvent("e1", "exam_wal_2026", login.sessionId, "q1", 1, clock.nowMs() + 100, 1, SingleChoicePayload(selected = "a")),
          AnswerEvent("e2", "exam_wal_2026", login.sessionId, "q2", 2, clock.nowMs() + 200, 1, TrueFalsePayload(value = true)),
        ),
      ),
    )
    assertEquals(2, batch.lastAcceptedSequence)
    val sub = engine1.submitExam(bearer, SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "sub-idemp-1"))
    assertNotNull(sub.receipt)

    // Simulate abrupt process death (close DB without calling checkpointAndMarkCleanShutdown)
    store1.close()

    // Cold-start reopen on the exact same SQLite file
    val db2 = ExamHostDatabase.openPersistent(context, dbName)
    val store2 = RoomExamStore(db2)
    val engine2 = buildEngineOverRoom(store2, clock, keyProvider)
    try {
      val report = store2.runIntegrityAndRecoveryCheck()
      assertFalse("Cold start after process kill must flag unclean shutdown", report.cleanShutdown)
      assertTrue(report.isHealthy)
      assertTrue(report.sqliteIntegrityOk)
      assertTrue(report.foreignKeyCheckOk)
      assertTrue(report.auditChainResult.valid)
      assertEquals(ExamStatus.ACTIVE, report.examStatus)
      assertEquals(2, report.answerEventCount)
      assertEquals(1, report.submissionCount)

      // No acknowledged answer lost; receipt still verifies cryptographically
      val recoveredSub = store2.findSubmissionByStudent("exam_wal_2026", "S3001")
      assertNotNull(recoveredSub)
      assertEquals(sub.receipt!!.signature, recoveredSub!!.receipt.signature)
      assertTrue(
        ReceiptSigner.verifyReceipt(
          recoveredSub.receipt,
          keyProvider.getOrCreateKeyPair(false).publicKeyBase64Url(),
        ),
      )

      // Graceful shutdown marks clean_shutdown = 1 and checkpoints WAL
      store2.checkpointAndMarkCleanShutdown()
      val cleanReport = store2.runIntegrityAndRecoveryCheck()
      assertTrue(cleanReport.cleanShutdown)
      assertTrue(cleanReport.isHealthy)
    } finally {
      store2.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `real SQLite MIGRATION_1_2 preserves all v1 rows and passes integrity checks`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s4_migration_v1_v2.db"
    seedV1Database(context, dbName, runtimeStatus = "PAUSED")

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue("Migrated DB must pass integrity + foreign key + audit chain checks", report.isHealthy)
      assertEquals(ExamStatus.PAUSED, report.examStatus)
      assertEquals(1, report.rosterCount)
      assertEquals(1, report.sessionCount)
      assertEquals(1, report.answerEventCount)
      assertEquals(1, report.auditEntryCount)
      assertTrue(report.cleanShutdown)
      assertEquals(
        "content://com.android.externalstorage/tree/primary%3ABackups",
        store.getBackupTreeUri(),
      )

      // Verify new v2 backup_history table works
      store.recordBackupEvent(
        kind = "MANUAL_EXPORT",
        destinationLabel = "test.exmbak",
        payloadSha256Hex = "a".repeat(64),
        sizeBytes = 2048L,
        success = true,
        detail = "Post-migration backup",
      )
      assertEquals(1, store.listRecentBackupHistory().size)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test(expected = ActiveExamMigrationBlockedException::class)
  fun `migration is strictly blocked when existing v1 database has ACTIVE exam`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s4_migration_blocked_active.db"
    seedV1Database(context, dbName, runtimeStatus = "ACTIVE")
    try {
      ExamHostDatabase.openPersistent(context, dbName)
    } finally {
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `ack-after-commit rolls back before commit and preserves idempotency after commit on SQLite`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s4_rollback_test.db"
    context.deleteDatabase(dbName)

    val clock = MutableTestClock(1_765_526_000_000L)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 3).toByte() })
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    val engine = buildEngineOverRoom(store, clock, keyProvider)
    try {
      store.saveExamDefinition(createSampleExam())
      val salt = pinHasher.newSaltHex()
      store.upsert(RosterEntry("S4001", "Hana", pinHasher.hashPin("112233", salt), salt))
      val adminToken = "admin_rb_tok"
      store.saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminToken), "teacher_1", clock.nowMs() + 3_600_000L))
      engine.startExam(adminToken)

      val login = engine.login(LoginRequest("CHM900", "S4001", "112233", 1), "192.168.1.40")
      val bearer = "Bearer ${login.sessionToken}"
      engine.confirmIdentity(bearer)

      val ev1 = AnswerEvent("ev-rb-1", "exam_wal_2026", login.sessionId, "q1", 1, clock.nowMs() + 500, 1, SingleChoicePayload(selected = "a"))

      // 1. Failure BEFORE durable commit -> SQLite rolls back completely
      store.failNextCommitBeforeDurableWrite = true
      try {
        engine.submitAnswers(bearer, 400, AnswerBatchRequest(listOf(ev1)))
        fail("Expected SimulatedCommitFailureException before commit")
      } catch (_: SimulatedCommitFailureException) {
        // expected
      }
      assertEquals(0, store.getAnswerHistory("exam_wal_2026", "S4001").size)
      assertEquals(0, store.findSessionById(login.sessionId)!!.lastAcceptedSequence)

      // 2. Failure AFTER durable commit -> SQLite kept committed row; retry returns DUPLICATE
      store.failNextCommitAfterDurableWrite = true
      try {
        engine.submitAnswers(bearer, 400, AnswerBatchRequest(listOf(ev1)))
        fail("Expected SimulatedCommitFailureException after commit")
      } catch (_: SimulatedCommitFailureException) {
        // expected
      }
      assertEquals(1, store.getAnswerHistory("exam_wal_2026", "S4001").size)
      val retry = engine.submitAnswers(bearer, 400, AnswerBatchRequest(listOf(ev1)))
      assertEquals(AnswerAckStatus.DUPLICATE, retry.acks.single().status)
      assertEquals(AnswerAckStatus.ACCEPTED, retry.acks.single().originalStatus)
      assertEquals(1, retry.lastAcceptedSequence)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `encrypted backup export and clean-install restore preserves answers, receipts, and audit chain with zero secrets`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val sourceDbName = "s4_backup_source.db"
    val cleanDbName = "s4_backup_clean_install.db"
    context.deleteDatabase(sourceDbName)
    context.deleteDatabase(cleanDbName)

    val clock = MutableTestClock(1_765_526_000_000L)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 19).toByte() })
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    val sourceDb = ExamHostDatabase.openPersistent(context, sourceDbName)
    val sourceStore = RoomExamStore(sourceDb)
    val cleanDb = ExamHostDatabase.openPersistent(context, cleanDbName)
    val cleanStore = RoomExamStore(cleanDb)

    try {
      val engine = buildEngineOverRoom(sourceStore, clock, keyProvider)
      sourceStore.saveExamDefinition(createSampleExam())
      val salt = pinHasher.newSaltHex()
      val pinHash = pinHasher.hashPin("884422", salt)
      sourceStore.upsert(RosterEntry("S5001", "Yusuf", pinHash, salt))
      val adminToken = "admin_bak_tok"
      sourceStore.saveAdminToken(AdminTokenRecord(TokenGenerator.hashTokenHex(adminToken), "teacher_1", clock.nowMs() + 3_600_000L))
      engine.startExam(adminToken)

      val login = engine.login(LoginRequest("CHM900", "S5001", "884422", 1), "192.168.1.55")
      val bearer = "Bearer ${login.sessionToken}"
      engine.confirmIdentity(bearer)
      engine.submitAnswers(
        bearer,
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("bak-e1", "exam_wal_2026", login.sessionId, "q1", 1, clock.nowMs() + 100, 1, SingleChoicePayload(selected = "a")),
          ),
        ),
      )
      val sub = engine.submitExam(bearer, SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "bak-sub-1"))
      engine.endExam(adminToken)

      val sourceBackupService = ExamBackupService(
        txRunner = sourceStore,
        examRepository = sourceStore,
        rosterRepository = sourceStore,
        sessionRepository = sourceStore,
        submissionRepository = sourceStore,
        auditRepository = sourceStore,
        teacherAlertRepository = sourceStore,
        lifecycleEventRepository = sourceStore,
        snapshotPort = sourceStore,
        clock = clock,
        kdfIterations = 2_000,
      )

      val out = ByteArrayOutputStream()
      val exportRes = SafBackupManager.exportToStream(
        outputStream = out,
        passphrase = "CleanInstall#Pass2026",
        reason = "MANUAL_EXPORT",
        destinationLabel = "classroom_backup.exmbak",
        backupService = sourceBackupService,
        roomStore = sourceStore,
      )
      val encryptedBytes = out.toByteArray()
      assertTrue(encryptedBytes.isNotEmpty())
      assertEquals(1, sourceStore.listRecentBackupHistory().size)

      // Confirm zero secrets leaked into encrypted envelope or decrypted JSON
      val (decrypted, _) = BackupCodec.decryptAndVerify(encryptedBytes, "CleanInstall#Pass2026")
      val decryptedStr = decrypted.toString()
      assertFalse(decryptedStr.contains("884422"))
      assertFalse(decryptedStr.contains(pinHash))
      assertFalse(decryptedStr.contains(login.sessionToken))

      val cleanBackupService = ExamBackupService(
        txRunner = cleanStore,
        examRepository = cleanStore,
        rosterRepository = cleanStore,
        sessionRepository = cleanStore,
        submissionRepository = cleanStore,
        auditRepository = cleanStore,
        teacherAlertRepository = cleanStore,
        lifecycleEventRepository = cleanStore,
        snapshotPort = cleanStore,
        clock = clock,
        kdfIterations = 2_000,
      )

      // Wrong passphrase must fail closed and leave clean DB untouched
      try {
        SafBackupManager.restoreFromStream(
          inputStream = ByteArrayInputStream(encryptedBytes),
          passphrase = "WrongPassphrase99",
          sourceLabel = "classroom_backup.exmbak",
          backupService = cleanBackupService,
          roomStore = cleanStore,
        )
        fail("Expected BackupCryptoException on wrong passphrase")
      } catch (_: BackupCryptoException) {
        // expected
      }
      assertEquals(0, cleanStore.listRoster().size)

      // Valid restore on clean install
      val restoreRes = SafBackupManager.restoreFromStream(
        inputStream = ByteArrayInputStream(encryptedBytes),
        passphrase = "CleanInstall#Pass2026",
        sourceLabel = "classroom_backup.exmbak",
        backupService = cleanBackupService,
        roomStore = cleanStore,
      )
      assertEquals("exam_wal_2026", restoreRes.examId)
      assertEquals(1, restoreRes.answerEventCount)
      assertEquals(1, restoreRes.submissionCount)
      assertEquals(exportRes.payloadSha256Hex, restoreRes.payloadSha256Hex)
      assertTrue(restoreRes.auditChainResult.valid)

      val cleanReport = cleanStore.runIntegrityAndRecoveryCheck()
      assertTrue(cleanReport.isHealthy)
      assertEquals(1, cleanReport.answerEventCount)
      assertEquals(1, cleanReport.submissionCount)
      assertEquals(SCRUBBED_CREDENTIAL_SENTINEL, cleanStore.findByStudentId("S5001")!!.pinHashHex)

      val restoredSub = cleanStore.findSubmissionByStudent("exam_wal_2026", "S5001")
      assertNotNull(restoredSub)
      assertEquals(sub.receipt!!.signature, restoredSub!!.receipt.signature)
      assertTrue(
        ReceiptSigner.verifyReceipt(
          restoredSub.receipt,
          keyProvider.getOrCreateKeyPair(false).publicKeyBase64Url(),
        ),
      )
    } finally {
      sourceStore.close()
      cleanStore.close()
      context.deleteDatabase(sourceDbName)
      context.deleteDatabase(cleanDbName)
    }
  }

  private fun seedV2Database(context: Context, dbName: String, runtimeStatus: String) {
    seedV1Database(context, dbName, runtimeStatus)
    val dbFile = context.getDatabasePath(dbName)
    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.execSQL("ALTER TABLE host_meta ADD COLUMN cleanShutdown INTEGER NOT NULL DEFAULT 1")
      db.execSQL("ALTER TABLE host_meta ADD COLUMN lastBackupAtMs INTEGER")
      db.execSQL("ALTER TABLE host_meta ADD COLUMN lastCheckpointAtMs INTEGER")
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS `backup_history` (
          `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
          `createdAtMs` INTEGER NOT NULL,
          `kind` TEXT NOT NULL,
          `destinationLabel` TEXT NOT NULL,
          `payloadSha256Hex` TEXT NOT NULL,
          `sizeBytes` INTEGER NOT NULL,
          `success` INTEGER NOT NULL,
          `detail` TEXT NOT NULL
        )
        """.trimIndent(),
      )
      db.version = 2
    }
  }

  @Test
  fun `S6 real SQLite MIGRATION_2_3 preserves v2 rows, adds section column, and passes integrity checks`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s6_migration_v2_v3.db"
    seedV2Database(context, dbName, runtimeStatus = "PAUSED")

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertEquals(ExamStatus.PAUSED, report.examStatus)
      val migratedStudent = store.findByStudentId("S9001")
      assertNotNull(migratedStudent)
      assertEquals("", migratedStudent!!.section)

      // Updating section persists cleanly on v3 schema
      store.upsert(migratedStudent.copy(section = "Section-B"))
      assertEquals("Section-B", store.findByStudentId("S9001")!!.section)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
    }
  }

  @Test(expected = ActiveExamMigrationBlockedException::class)
  fun `S6 migration from v2 to v3 is blocked when existing database has ACTIVE exam`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s6_migration_v2_v3_blocked_active.db"
    seedV2Database(context, dbName, runtimeStatus = "ACTIVE")
    try {
      ExamHostDatabase.openPersistent(context, dbName)
    } finally {
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `S6 RoomExamStore resetForMakeUpExam clears child rows under ON DELETE RESTRICT while preserving audit chain and admin tokens`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "s6_makeup_room_test.db"
    context.deleteDatabase(dbName)

    val clock = MutableTestClock(1_765_526_000_000L)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 29).toByte() })
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    val engine = buildEngineOverRoom(store, clock, keyProvider)

    try {
      store.saveExamDefinition(createSampleExam())
      val s1Salt = pinHasher.newSaltHex()
      val s2Salt = pinHasher.newSaltHex()
      store.upsert(RosterEntry("S1", "Present", pinHasher.hashPin("1111", s1Salt), s1Salt, section = "A"))
      store.upsert(RosterEntry("S2", "Absent", pinHasher.hashPin("2222", s2Salt), s2Salt, section = "A"))

      val adminToken = "admin_s6_room_tok"
      store.saveAdminToken(
        AdminTokenRecord(TokenGenerator.hashTokenHex(adminToken), "teacher_1", clock.nowMs() + 7_200_000L),
      )

      engine.startExam(adminToken)
      val login = engine.login(LoginRequest("CHM900", "S1", "1111", 1), "192.168.1.90")
      val bearer = "Bearer ${login.sessionToken}"
      engine.confirmIdentity(bearer)
      engine.submitAnswers(
        bearer,
        512,
        AnswerBatchRequest(
          listOf(
            AnswerEvent("mk-e1", "exam_wal_2026", login.sessionId, "q1", 1, clock.nowMs() + 50, 1, SingleChoicePayload(selected = "a")),
          ),
        ),
      )
      engine.submitExam(bearer, SubmissionRequest(login.sessionId, "mk-sub-1"))
      engine.endExam(adminToken)

      val auditCountBefore = store.listAuditEntries().size

      val makeUp = engine.createMakeUpExam(
        adminToken,
        MakeUpExamRequest(
          newTitle = "Chemistry Make-Up",
          newJoinCode = "CHM901",
          sectionName = "Make-Up",
          durationMinutes = 45,
        ),
      )
      assertEquals(1, makeUp.studentCount)
      assertEquals("S2", makeUp.generatedPins.single().studentId)

      // Database integrity, foreign keys, audit chain, and teacher token remain healthy and intact
      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertEquals(ExamStatus.NOT_STARTED, report.examStatus)
      assertEquals(1, report.rosterCount)
      assertEquals(0, report.sessionCount)
      assertEquals(0, report.answerEventCount)
      assertTrue(report.auditEntryCount > auditCountBefore)
      assertNotNull(store.findAdminByTokenHash(TokenGenerator.hashTokenHex(adminToken)))
    } finally {
      store.close()
      context.deleteDatabase(dbName)
    }
  }
}
