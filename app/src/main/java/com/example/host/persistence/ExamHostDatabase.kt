package com.example.host.persistence

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

class ActiveExamMigrationBlockedException(message: String) : IllegalStateException(message)

class DatabaseInspectionException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class IncompatibleDatabaseVersionException(message: String) : IllegalStateException(message)

class DatabaseCorruptException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class DatabaseMigrationValidationException(message: String) : IllegalStateException(message)

@Database(
  entities = [
    ExamDefinitionEntity::class,
    ExamRuntimeStateEntity::class,
    RosterEntryEntity::class,
    StudentSessionEntity::class,
    AnswerEventEntity::class,
    AcceptedAnswerEntity::class,
    SubmissionEntity::class,
    AuditEntryEntity::class,
    TeacherAlertEntity::class,
    LifecycleEventEntity::class,
    AdminTokenEntity::class,
    HostMetaEntity::class,
    BackupHistoryEntity::class,
    TeacherMessageEntity::class,
    HelpRequestEntity::class,
  ],
  version = ExamHostDatabase.CURRENT_VERSION,
  exportSchema = false,
)
abstract class ExamHostDatabase : RoomDatabase() {
  abstract fun examHostDao(): ExamHostDao

  companion object {
    const val DATABASE_NAME = "exammaker_host.db"
    const val CURRENT_VERSION = 4

    val REQUIRED_TABLES_V4 = setOf(
      "exam_definition",
      "exam_runtime_state",
      "roster_entries",
      "student_sessions",
      "answer_events",
      "accepted_answers",
      "submissions",
      "audit_entries",
      "teacher_alerts",
      "lifecycle_events",
      "admin_tokens",
      "host_meta",
      "backup_history",
      "teacher_messages",
      "help_requests",
    )

    /**
     * Real versioned migration from v1 (initial exam host tables) to v2:
     * - Adds `cleanShutdown`, `lastBackupAtMs`, and `lastCheckpointAtMs` columns to `host_meta`
     *   for crash/process-death detection and checkpoint tracking.
     * - Creates `backup_history` to record automatic and manual encrypted backups.
     *
     * Destructive migration is NEVER enabled: all existing student answers, submissions,
     * and audit chain rows are preserved verbatim.
     */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
      override fun migrate(db: SupportSQLiteDatabase) {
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
      }
    }

    /**
     * Real versioned migration from v2 to v3 (Milestone S6):
     * - Adds `section` column (default empty string) to `roster_entries` for classroom sections.
     *
     * Destructive migration is NEVER enabled: all existing answers, submissions, and audit rows
     * remain intact.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE roster_entries ADD COLUMN section TEXT NOT NULL DEFAULT ''")
      }
    }

    /**
     * Real versioned migration from v3 to v4 (Tier 1 features):
     * - Creates `teacher_messages` table for targeted/broadcast classroom announcements.
     * - Creates `help_requests` table for student help requests.
     *
     * Destructive migration is NEVER enabled: all existing roster, session, answer, submission,
     * and audit rows remain completely intact.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
          """
          CREATE TABLE IF NOT EXISTS `teacher_messages` (
            `messageSeq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `examId` TEXT NOT NULL,
            `targetType` TEXT NOT NULL,
            `targetSection` TEXT,
            `targetStudentId` TEXT,
            `text` TEXT NOT NULL,
            `severity` TEXT NOT NULL,
            `sentAtMs` INTEGER NOT NULL
          )
          """.trimIndent(),
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_teacher_messages_examId` ON `teacher_messages` (`examId`)",
        )
        db.execSQL(
          """
          CREATE TABLE IF NOT EXISTS `help_requests` (
            `requestId` TEXT NOT NULL,
            `studentId` TEXT NOT NULL,
            `examId` TEXT NOT NULL,
            `kind` TEXT NOT NULL,
            `status` TEXT NOT NULL,
            `createdAtMs` INTEGER NOT NULL,
            `resolvedAtMs` INTEGER,
            PRIMARY KEY(`requestId`)
          )
          """.trimIndent(),
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_help_requests_examId_status` ON `help_requests` (`examId`, `status`)",
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_help_requests_examId_studentId` ON `help_requests` (`examId`, `studentId`)",
        )
      }
    }

    /**
     * Guards against running SQLite schema migrations while an exam is ACTIVE
     * and ensures fail-closed inspection of any existing database file.
     *
     * Rules enforced:
     * 1. Inspection failures fail closed: unreadable, locked, or corrupt databases throw specific exceptions.
     * 2. An unreadable, locked, or corrupted database is NEVER treated as safe.
     * 3. Downgrades (existingVersion > targetVersion) are prohibited.
     * 4. Unversioned databases (version 0) with existing user tables are prohibited.
     * 5. When migration is required (existingVersion in 1 until targetVersion), verifies exam_runtime_state.
     *    If query fails or exam is ACTIVE, migration is blocked immediately.
     *
     * Returns the detected existing schema version, or null for a fresh installation.
     */
    fun assertMigrationSafe(dbFile: File, targetVersion: Int = CURRENT_VERSION): Int? {
      if (!dbFile.exists() || dbFile.length() == 0L) return null

      val raw = try {
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
      } catch (e: Exception) {
        throw DatabaseInspectionException(
          "Database at '${dbFile.name}' exists (${dbFile.length()} bytes) but cannot be opened for safety inspection (fail-closed): ${e.message}",
          e,
        )
      }

      raw.use { sqlite ->
        // Run quick_check before deciding migration safety
        try {
          sqlite.rawQuery("PRAGMA quick_check(1)", null).use { cursor ->
            if (cursor.moveToFirst()) {
              val checkResult = cursor.getString(0)
              if (!checkResult.equals("ok", ignoreCase = true)) {
                throw DatabaseCorruptException(
                  "Database at '${dbFile.name}' failed pre-migration quick_check: $checkResult",
                )
              }
            }
          }
        } catch (e: DatabaseCorruptException) {
          throw e
        } catch (e: Exception) {
          throw DatabaseInspectionException(
            "Database at '${dbFile.name}' inspection failed during PRAGMA quick_check: ${e.message}",
            e,
          )
        }

        val existingVersion = sqlite.version

        if (existingVersion > targetVersion) {
          throw IncompatibleDatabaseVersionException(
            "Database schema version $existingVersion is newer than supported version $targetVersion. Downgrade is prohibited to prevent data loss.",
          )
        }

        if (existingVersion == 0) {
          val tableCount = try {
            sqlite.rawQuery(
              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'android_%' AND name NOT LIKE 'sqlite_%'",
              null,
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
          } catch (e: Exception) {
            throw DatabaseInspectionException("Failed to inspect tables in unversioned database: ${e.message}", e)
          }
          if (tableCount > 0) {
            throw DatabaseInspectionException(
              "Database has version 0 but contains $tableCount existing tables. Unversioned database with data cannot be safely migrated.",
            )
          }
        }

        if (existingVersion in 1 until targetVersion) {
          val status = try {
            sqlite.rawQuery(
              "SELECT status FROM exam_runtime_state WHERE singletonId = 1 LIMIT 1",
              null,
            ).use { cursor ->
              if (cursor.moveToFirst()) cursor.getString(0) else null
            }
          } catch (e: Exception) {
            throw DatabaseInspectionException(
              "Database inspection failed while verifying exam_runtime_state before migration from v$existingVersion to v$targetVersion: ${e.message}",
              e,
            )
          }
          if (status == "ACTIVE") {
            throw ActiveExamMigrationBlockedException(
              "Database migration from v$existingVersion to v$targetVersion is blocked while an exam is ACTIVE. " +
                "Pause or end the exam before upgrading.",
            )
          }
        }

        return existingVersion
      }
    }

    /**
     * Preserves a full copy of the original pre-migration database files on disk
     * before running any schema migration.
     */
    fun createPreMigrationBackup(dbFile: File, fromVersion: Int): File {
      val backupFile = File(dbFile.parentFile, "${dbFile.name}.pre_migration_v${fromVersion}.bak")
      dbFile.copyTo(backupFile, overwrite = true)
      val walFile = File(dbFile.path + "-wal")
      if (walFile.exists() && walFile.length() > 0L) {
        val walBackup = File(dbFile.parentFile, "${dbFile.name}-wal.pre_migration_v${fromVersion}.bak")
        walFile.copyTo(walBackup, overwrite = true)
      }
      val shmFile = File(dbFile.path + "-shm")
      if (shmFile.exists() && shmFile.length() > 0L) {
        val shmBackup = File(dbFile.parentFile, "${dbFile.name}-shm.pre_migration_v${fromVersion}.bak")
        shmFile.copyTo(shmBackup, overwrite = true)
      }
      return backupFile
    }

    /**
     * Validates database schema, integrity, and foreign keys immediately after opening or migrating.
     */
    fun validateOpenDatabase(db: ExamHostDatabase, targetVersion: Int = CURRENT_VERSION) {
      val sqlite = db.openHelper.writableDatabase
      val actualVersion = sqlite.version
      if (actualVersion != targetVersion) {
        throw DatabaseMigrationValidationException(
          "Post-migration validation failed: expected database version $targetVersion but found $actualVersion",
        )
      }

      sqlite.query("PRAGMA quick_check(1)").use { cursor ->
        if (cursor.moveToFirst()) {
          val res = cursor.getString(0)
          if (!res.equals("ok", ignoreCase = true)) {
            throw DatabaseCorruptException("Post-migration quick_check failed: $res")
          }
        }
      }

      val existingTables = mutableSetOf<String>()
      sqlite.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
        while (cursor.moveToNext()) {
          existingTables.add(cursor.getString(0))
        }
      }
      val missing = REQUIRED_TABLES_V4 - existingTables
      if (missing.isNotEmpty()) {
        throw DatabaseMigrationValidationException(
          "Post-migration schema validation failed: missing required tables $missing",
        )
      }

      var fkViolations = 0
      sqlite.query("PRAGMA foreign_key_check").use { cursor ->
        while (cursor.moveToNext()) {
          fkViolations++
        }
      }
      if (fkViolations > 0) {
        throw DatabaseMigrationValidationException(
          "Post-migration validation detected $fkViolations foreign key violation(s).",
        )
      }
    }

    fun openPersistent(
      context: Context,
      dbName: String = DATABASE_NAME,
    ): ExamHostDatabase {
      val appCtx = context.applicationContext
      val dbFile = appCtx.getDatabasePath(dbName)
      val preMigrationVersion = assertMigrationSafe(dbFile, CURRENT_VERSION)

      if (preMigrationVersion != null && preMigrationVersion in 1 until CURRENT_VERSION) {
        createPreMigrationBackup(dbFile, preMigrationVersion)
      }

      val db = Room.databaseBuilder(appCtx, ExamHostDatabase::class.java, dbName)
        .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
        .addCallback(sqlitePragmasCallback())
        .build()

      try {
        validateOpenDatabase(db, CURRENT_VERSION)
      } catch (e: Exception) {
        try {
          db.close()
        } catch (_: Exception) {
        }
        throw e
      }

      return db
    }

    private fun sqlitePragmasCallback(): Callback = object : Callback() {
      override fun onOpen(db: SupportSQLiteDatabase) {
        super.onOpen(db)
        db.execSQL("PRAGMA foreign_keys = ON")
        db.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() }
        db.execSQL("PRAGMA synchronous = FULL")
      }
    }
  }
}
