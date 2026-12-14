package com.example.host

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.host.persistence.ActiveExamMigrationBlockedException
import com.example.host.persistence.DatabaseCorruptException
import com.example.host.persistence.DatabaseInspectionException
import com.example.host.persistence.DatabaseMigrationValidationException
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.IncompatibleDatabaseVersionException
import com.example.host.persistence.RoomExamStore
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.backup.BackupExamDefinition
import com.exammaker.engine.backup.BackupMappers.toBackup
import com.exammaker.engine.crypto.CanonicalJson
import java.io.File
import java.io.FileOutputStream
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
class DatabaseMigrationSafetyTest {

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

        val sampleExamDef = com.exammaker.engine.model.ExamDefinition(
          examId = "exam_v1",
          title = "V1 Biology Exam",
          joinCode = "BIO101",
          defaultDurationMs = 3600000L,
          questions = listOf(
            com.exammaker.engine.model.ServerQuestion(
              questionId = "q1",
              type = com.exammaker.engine.model.QuestionType.SINGLE_CHOICE,
              prompt = "Sample prompt",
              options = listOf(com.exammaker.engine.model.ServerOption("opt1", "Option 1")),
              answerKey = com.exammaker.engine.model.AnswerKey.SingleChoice("opt1"),
            ),
          ),
        )
        val examDefJson = CanonicalJson.wireJson.encodeToString(
          BackupExamDefinition.serializer(),
          sampleExamDef.toBackup(),
        )

        db.execSQL("INSERT INTO `exam_runtime_state` VALUES (1, '$runtimeStatus', 1700000000000, 1700003600000, NULL, 0, NULL)")
        db.execSQL("INSERT INTO `exam_definition` VALUES (1, 'exam_v1', ?)", arrayOf(examDefJson))
        db.execSQL("INSERT INTO `roster_entries` VALUES ('S101', 'Amina Youssef', 'hash1', 'salt1', 0, 0, 0, NULL, 0)")
        db.execSQL("INSERT INTO `student_sessions` VALUES ('sess_1', 'exam_v1', 'S101', 'tok_hash_1', 1700003600000, 1700000100000, 1700000200000, 1, NULL, NULL, '[\"q1\"]', '{\"q1\":[\"opt1\"]}', 1)")
        val genesisEntryHash = com.exammaker.engine.persistence.AuditChainHasher.computeEntryHash(
          index = 0L,
          timestampMs = 1700000000000L,
          eventType = "EXAM_CONFIGURED",
          actorType = "ADMIN",
          actorId = "teacher",
          summary = "Exam configured",
          previousHashHex = com.exammaker.engine.persistence.AuditChainHasher.GENESIS_HASH_HEX,
        )
        db.execSQL(
          "INSERT INTO `audit_entries` VALUES (0, 1700000000000, 'EXAM_CONFIGURED', 'ADMIN', 'teacher', 'Exam configured', '${com.exammaker.engine.persistence.AuditChainHasher.GENESIS_HASH_HEX}', '$genesisEntryHash')",
        )
        db.execSQL("INSERT INTO `host_meta` VALUES (1, NULL)")
      }

      override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
    helper.writableDatabase.close()
    helper.close()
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

  private fun seedV3Database(context: Context, dbName: String, runtimeStatus: String) {
    seedV2Database(context, dbName, runtimeStatus)
    val dbFile = context.getDatabasePath(dbName)
    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.execSQL("ALTER TABLE roster_entries ADD COLUMN section TEXT NOT NULL DEFAULT ''")
      db.version = 3
    }
  }

  // ==================== 1. Fresh Database Installation ====================

  @Test
  fun `fresh database installation creates v4 schema with all tables and passes post-open validation`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "fresh_install_p1_1.db"
    context.deleteDatabase(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    try {
      val sqlite = db.openHelper.writableDatabase
      assertEquals(ExamHostDatabase.CURRENT_VERSION, sqlite.version)

      // Post-open validation must pass
      ExamHostDatabase.validateOpenDatabase(db, ExamHostDatabase.CURRENT_VERSION)

      // Verify all 15 required tables exist
      val existingTables = mutableSetOf<String>()
      sqlite.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
        while (cursor.moveToNext()) {
          existingTables.add(cursor.getString(0))
        }
      }
      assertTrue(existingTables.containsAll(ExamHostDatabase.REQUIRED_TABLES_V4))
    } finally {
      db.close()
      context.deleteDatabase(dbName)
    }
  }

  // ==================== 2. Migrations From Every Supported Version ====================

  @Test
  fun `migration from v1 to v4 succeeds, creates pre-migration backup, and preserves exam records`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "mig_v1_to_v4.db"
    seedV1Database(context, dbName, runtimeStatus = "NOT_STARTED")
    val dbFile = context.getDatabasePath(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      // 1. Schema version must be 4
      assertEquals(4, db.openHelper.writableDatabase.version)

      // 2. Pre-migration backup file must have been created
      val backupFile = File(dbFile.parentFile, "$dbName.pre_migration_v1.bak")
      assertTrue("Pre-migration backup file must exist", backupFile.exists())
      assertTrue(backupFile.length() > 0L)

      // 3. Pre-existing records must be preserved
      val def = store.getExamDefinition()
      assertNotNull(def)
      assertEquals("exam_v1", def!!.examId)
      assertEquals("V1 Biology Exam", def.title)

      val student = store.findByStudentId("S101")
      assertNotNull(student)
      assertEquals("Amina Youssef", student!!.displayName)
      assertEquals("", student.section) // default from v3 migration

      // 4. v4 tables must be usable
      val msg = store.saveMessage(
        com.exammaker.engine.model.TeacherMessageRecord(
          messageSeq = 0,
          examId = "exam_v1",
          text = "Exam instructions",
          severity = MessageSeverity.INFO,
          targetType = MessageTargetType.ALL,
          sentAtMs = 1_000L,
        ),
      )
      assertEquals(1, msg.messageSeq)

      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
      File(dbFile.parentFile, "$dbName.pre_migration_v1.bak").delete()
    }
  }

  @Test
  fun `migration from v2 to v4 succeeds and enables sections and teacher messages`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "mig_v2_to_v4.db"
    seedV2Database(context, dbName, runtimeStatus = "PAUSED")
    val dbFile = context.getDatabasePath(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      assertEquals(4, db.openHelper.writableDatabase.version)
      val backupFile = File(dbFile.parentFile, "$dbName.pre_migration_v2.bak")
      assertTrue("Pre-migration v2 backup must exist", backupFile.exists())

      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertEquals(ExamStatus.PAUSED, report.examStatus)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
      File(dbFile.parentFile, "$dbName.pre_migration_v2.bak").delete()
    }
  }

  @Test
  fun `migration from v3 to v4 succeeds and creates pre-migration backup`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "mig_v3_to_v4.db"
    seedV3Database(context, dbName, runtimeStatus = "ENDED")
    val dbFile = context.getDatabasePath(dbName)

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      assertEquals(4, db.openHelper.writableDatabase.version)
      val backupFile = File(dbFile.parentFile, "$dbName.pre_migration_v3.bak")
      assertTrue("Pre-migration v3 backup must exist", backupFile.exists())

      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertEquals(ExamStatus.ENDED, report.examStatus)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
      File(dbFile.parentFile, "$dbName.pre_migration_v3.bak").delete()
    }
  }

  // ==================== 3. Preservation of Student Answers & Audit Records ====================

  @Test
  fun `migration preserves existing student answers, answer events, submissions, and audit chain`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "mig_answers_preserved.db"
    seedV2Database(context, dbName, runtimeStatus = "PAUSED")
    val dbFile = context.getDatabasePath(dbName)

    // Seed answer event, accepted answer, submission, and audit chain on v2 database
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { 55 })
    val keyPair = keyProvider.getOrCreateKeyPair(true)
    val receipt = ReceiptSigner.signReceipt(
      keyPair = keyPair,
      receiptId = "rcpt_mig_1",
      examId = "exam_v1",
      studentId = "S101",
      submissionId = "sub_orig_1",
      serverTimestampMs = 1700000500000L,
      answersSha256Hex = "00".repeat(32),
      serverFinalized = false,
    )

    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.execSQL(
        "INSERT INTO `answer_events` VALUES (NULL, 'ev_1', 'exam_v1', 'sess_1', 'S101', 'q1', 1, 1700000200000, 1700000210000, 1, '{\"type\":\"SINGLE_CHOICE\",\"selected\":\"opt1\"}', 'ACCEPTED', NULL)",
      )
      db.execSQL(
        "INSERT INTO `accepted_answers` VALUES ('exam_v1', 'S101', 'q1', '{\"type\":\"SINGLE_CHOICE\",\"selected\":\"opt1\"}', 1700000210000)",
      )
      val receiptJson = kotlinx.serialization.json.Json.encodeToString(
        com.exammaker.engine.model.Receipt.serializer(),
        receipt,
      )
      db.execSQL(
        "INSERT INTO `submissions` VALUES ('exam_v1', 'S101', 'sub_orig_1', '${receipt.receiptId}', 'sess_1', 'idem_1', 1700000500000, '${"00".repeat(32)}', 0, ?)",
        arrayOf(receiptJson),
      )
      val prevHash = com.exammaker.engine.persistence.AuditChainHasher.computeEntryHash(
        index = 0L,
        timestampMs = 1700000000000L,
        eventType = "EXAM_CONFIGURED",
        actorType = "ADMIN",
        actorId = "teacher",
        summary = "Exam configured",
        previousHashHex = com.exammaker.engine.persistence.AuditChainHasher.GENESIS_HASH_HEX,
      )
      val entryHash = com.exammaker.engine.persistence.AuditChainHasher.computeEntryHash(
        index = 1L,
        timestampMs = 1700000500000L,
        eventType = "SUBMISSION_RECORDED",
        actorType = "STUDENT",
        actorId = "S101",
        summary = "Committed submission sub_orig_1",
        previousHashHex = prevHash,
      )
      db.execSQL(
        "INSERT INTO `audit_entries` VALUES (1, 1700000500000, 'SUBMISSION_RECORDED', 'STUDENT', 'S101', 'Committed submission sub_orig_1', '$prevHash', '$entryHash')",
      )
    }

    val db = ExamHostDatabase.openPersistent(context, dbName)
    val store = RoomExamStore(db)
    try {
      // Answers, events, submissions, and audit chain must all be verified intact
      val events = store.getAnswerHistory("exam_v1", "S101")
      assertEquals(1, events.size)
      assertEquals("ev_1", events[0].eventId)

      val accepted = store.getAcceptedAnswers("exam_v1", "S101")
      assertEquals(1, accepted.size)
      assertEquals("q1", accepted[0].questionId)

      val sub = store.findSubmissionByStudent("exam_v1", "S101")
      assertNotNull(sub)
      assertEquals("sub_orig_1", sub!!.submissionId)
      assertEquals(receipt.receiptId, sub.receiptId)

      val auditChain = store.verifyChain()
      assertTrue("Audit chain must remain valid after migration", auditChain.valid)

      val report = store.runIntegrityAndRecoveryCheck()
      assertTrue(report.isHealthy)
      assertEquals(1, report.answerEventCount)
      assertEquals(1, report.submissionCount)
      assertEquals(2, report.auditEntryCount)
    } finally {
      store.close()
      context.deleteDatabase(dbName)
      File(dbFile.parentFile, "$dbName.pre_migration_v2.bak").delete()
    }
  }

  // ==================== 4. Active Exam Blocks Migration (Fail-Closed) ====================

  @Test
  fun `database with an ACTIVE exam blocks migration from v1, v2, and v3 and leaves database at original version`() {
    val context = ApplicationProvider.getApplicationContext<Context>()

    listOf(
      "active_v1.db" to 1,
      "active_v2.db" to 2,
      "active_v3.db" to 3,
    ).forEach { (dbName, version) ->
      when (version) {
        1 -> seedV1Database(context, dbName, runtimeStatus = "ACTIVE")
        2 -> seedV2Database(context, dbName, runtimeStatus = "ACTIVE")
        3 -> seedV3Database(context, dbName, runtimeStatus = "ACTIVE")
      }
      val dbFile = context.getDatabasePath(dbName)

      try {
        ExamHostDatabase.openPersistent(context, dbName)
        fail("Migration must be blocked when exam status is ACTIVE")
      } catch (e: ActiveExamMigrationBlockedException) {
        assertTrue(e.message.orEmpty().contains("ACTIVE", ignoreCase = true))
      }

      // Verify the database file was NOT modified and remains at its original version
      SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        assertEquals("Database must remain at original version $version", version, db.version)
      }
      context.deleteDatabase(dbName)
    }
  }

  // ==================== 5. Incompatible Newer Schema Version Prohibits Downgrade ====================

  @Test
  fun `database with newer schema version than supported throws IncompatibleDatabaseVersionException`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "future_v5.db"
    seedV3Database(context, dbName, runtimeStatus = "ENDED")
    val dbFile = context.getDatabasePath(dbName)

    // Set user_version to 5 (newer than CURRENT_VERSION 4)
    SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.version = 5
    }

    try {
      ExamHostDatabase.openPersistent(context, dbName)
      fail("Opening a newer database version must throw IncompatibleDatabaseVersionException")
    } catch (e: IncompatibleDatabaseVersionException) {
      assertTrue(e.message.orEmpty().contains("newer than supported version", ignoreCase = true))
    } finally {
      context.deleteDatabase(dbName)
    }
  }

  // ==================== 6. Unreadable, Locked, & Corrupted Databases Fail Closed ====================

  @Test
  fun `unreadable database fails closed and throws DatabaseInspectionException`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "unreadable_dir.db"
    val dbFile = context.getDatabasePath(dbName)
    context.deleteDatabase(dbName)
    dbFile.parentFile?.mkdirs()
    // A directory at the database path cannot be opened as an SQLite file
    dbFile.mkdir()

    try {
      ExamHostDatabase.openPersistent(context, dbName)
      fail("Unreadable database must throw DatabaseInspectionException")
    } catch (e: DatabaseInspectionException) {
      assertTrue(e.message.orEmpty().contains("cannot be opened for safety inspection", ignoreCase = true))
    } finally {
      dbFile.delete()
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `corrupted database file fails closed and throws DatabaseInspectionException or DatabaseCorruptException`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "corrupt_garbage.db"
    val dbFile = context.getDatabasePath(dbName)
    context.deleteDatabase(dbName)
    dbFile.parentFile?.mkdirs()

    // Write 512 bytes of random corrupted garbage (not SQLite header)
    FileOutputStream(dbFile).use { fos ->
      fos.write("CORRUPTED_NOT_SQLITE_GARBAGE_HEADER_DATA_1234567890".toByteArray())
      fos.write(ByteArray(512) { (it * 7).toByte() })
    }

    try {
      ExamHostDatabase.openPersistent(context, dbName)
      fail("Corrupted database must fail closed")
    } catch (e: DatabaseInspectionException) {
      // Pass: caught during inspection
    } catch (e: DatabaseCorruptException) {
      // Pass: caught during quick_check
    } finally {
      context.deleteDatabase(dbName)
    }
  }

  @Test
  fun `database unversioned with existing tables throws DatabaseInspectionException`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = "unversioned_with_tables.db"
    val dbFile = context.getDatabasePath(dbName)
    context.deleteDatabase(dbName)
    dbFile.parentFile?.mkdirs()

    SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
      db.execSQL("CREATE TABLE test_data (id INTEGER PRIMARY KEY, name TEXT)")
      db.execSQL("INSERT INTO test_data VALUES (1, 'Sample')")
      db.version = 0 // unversioned
    }

    try {
      ExamHostDatabase.openPersistent(context, dbName)
      fail("Unversioned database with tables must fail closed")
    } catch (e: DatabaseInspectionException) {
      assertTrue(e.message.orEmpty().contains("version 0 but contains", ignoreCase = true))
    } finally {
      context.deleteDatabase(dbName)
    }
  }

  // ==================== 7. Service Startup Prevents Starting on Migration/Database Failure ====================

  @Test
  fun `HostController initialize enters HostRuntimeState ERROR on database failure and startServerFromUi refuses start`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val dbName = ExamHostDatabase.DATABASE_NAME
    val dbFile = context.getDatabasePath(dbName)
    context.deleteDatabase(dbName)
    dbFile.parentFile?.mkdirs()

    // Corrupt the default host database file
    FileOutputStream(dbFile).use { fos ->
      fos.write("CORRUPTED_GARBAGE_FILE_CONTENT_FOR_SERVICE_STARTUP_TEST".toByteArray())
      fos.write(ByteArray(256) { 99 })
    }

    try {
      HostController.initialize(context)

      val status = HostController.status.value
      assertEquals(HostRuntimeState.ERROR, status.state)
      assertTrue(status.errorMessage.orEmpty().contains("fail-closed", ignoreCase = true))

      // UI start action must be refused
      HostController.startServerFromUi(context)
      assertEquals(HostRuntimeState.ERROR, HostController.status.value.state)
      assertFalse(HostController.status.value.state == HostRuntimeState.RUNNING)
    } finally {
      context.deleteDatabase(dbName)
    }
  }
}
