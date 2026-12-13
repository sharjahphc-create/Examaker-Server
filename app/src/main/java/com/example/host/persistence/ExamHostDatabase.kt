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
     * (handover Section 4.4: "Never run migrations while an exam is active").
     */
    fun assertMigrationSafe(dbFile: File, targetVersion: Int = CURRENT_VERSION) {
      if (!dbFile.exists() || dbFile.length() == 0L) return
      val raw = try {
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
      } catch (_: Exception) {
        return
      }
      raw.use { sqlite ->
        val existingVersion = sqlite.version
        if (existingVersion in 1 until targetVersion) {
          val status = runCatching {
            sqlite.rawQuery(
              "SELECT status FROM exam_runtime_state WHERE singletonId = 1 LIMIT 1",
              null,
            ).use { cursor ->
              if (cursor.moveToFirst()) cursor.getString(0) else null
            }
          }.getOrNull()
          if (status == "ACTIVE") {
            throw ActiveExamMigrationBlockedException(
              "Database migration from v$existingVersion to v$targetVersion is blocked while an exam is ACTIVE. " +
                "Pause or end the exam before upgrading.",
            )
          }
        }
      }
    }

    fun openPersistent(
      context: Context,
      dbName: String = DATABASE_NAME,
    ): ExamHostDatabase {
      val appCtx = context.applicationContext
      val dbFile = appCtx.getDatabasePath(dbName)
      assertMigrationSafe(dbFile, CURRENT_VERSION)

      return Room.databaseBuilder(appCtx, ExamHostDatabase::class.java, dbName)
        .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
        .addCallback(sqlitePragmasCallback())
        .build()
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
