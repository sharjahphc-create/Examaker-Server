package com.example.host.persistence

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "exam_definition")
data class ExamDefinitionEntity(
  @PrimaryKey val singletonId: Int = 1,
  val examId: String,
  val definitionJson: String,
)

@Entity(tableName = "exam_runtime_state")
data class ExamRuntimeStateEntity(
  @PrimaryKey val singletonId: Int = 1,
  val status: String,
  val startedAtMs: Long? = null,
  val baseDeadlineMs: Long? = null,
  val pausedAtMs: Long? = null,
  val totalPausedMs: Long = 0L,
  val endedAtMs: Long? = null,
)

@Entity(tableName = "roster_entries")
data class RosterEntryEntity(
  @PrimaryKey val studentId: String,
  val displayName: String,
  @ColumnInfo(defaultValue = "") val section: String = "",
  val pinHashHex: String,
  val pinSaltHex: String,
  val extraTimeMs: Long = 0L,
  val lockedByNotMe: Boolean = false,
  val failedLoginAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val replacementApproved: Boolean = false,
)

@Entity(
  tableName = "student_sessions",
  foreignKeys = [
    ForeignKey(
      entity = RosterEntryEntity::class,
      parentColumns = ["studentId"],
      childColumns = ["studentId"],
      onDelete = ForeignKey.RESTRICT,
    ),
  ],
  indices = [
    Index(value = ["studentId"]),
    Index(value = ["tokenHashHex"], unique = true),
  ],
)
data class StudentSessionEntity(
  @PrimaryKey val sessionId: String,
  val examId: String,
  val studentId: String,
  val tokenHashHex: String,
  val tokenExpiresAtMs: Long,
  val createdAtMs: Long,
  val lastHeartbeatAtMs: Long,
  val identityConfirmed: Boolean,
  val revokedAtMs: Long? = null,
  val revocationReason: String? = null,
  val questionOrderJson: String,
  val optionOrdersJson: String,
  val lastAcceptedSequence: Int = 0,
)

@Entity(
  tableName = "answer_events",
  foreignKeys = [
    ForeignKey(
      entity = StudentSessionEntity::class,
      parentColumns = ["sessionId"],
      childColumns = ["sessionId"],
      onDelete = ForeignKey.RESTRICT,
    ),
  ],
  indices = [
    Index(value = ["sessionId", "eventId"], unique = true),
    Index(value = ["examId", "studentId"]),
    Index(value = ["sessionId"]),
  ],
)
data class AnswerEventEntity(
  @PrimaryKey(autoGenerate = true) val rowId: Long = 0L,
  val eventId: String,
  val examId: String,
  val sessionId: String,
  val studentId: String,
  val questionId: String,
  val sequenceNumber: Int,
  val clientTimestampMs: Long,
  val serverTimestampMs: Long,
  val schemaVersion: Int,
  val payloadJson: String,
  val status: String,
  val rejectionReason: String? = null,
)

@Entity(
  tableName = "accepted_answers",
  primaryKeys = ["examId", "studentId", "questionId"],
  foreignKeys = [
    ForeignKey(
      entity = RosterEntryEntity::class,
      parentColumns = ["studentId"],
      childColumns = ["studentId"],
      onDelete = ForeignKey.RESTRICT,
    ),
  ],
  indices = [
    Index(value = ["studentId"]),
  ],
)
data class AcceptedAnswerEntity(
  val examId: String,
  val studentId: String,
  val questionId: String,
  val payloadJson: String,
  val updatedAtMs: Long,
)

@Entity(
  tableName = "submissions",
  primaryKeys = ["examId", "studentId"],
  foreignKeys = [
    ForeignKey(
      entity = StudentSessionEntity::class,
      parentColumns = ["sessionId"],
      childColumns = ["sessionId"],
      onDelete = ForeignKey.RESTRICT,
    ),
  ],
  indices = [
    Index(value = ["sessionId"]),
  ],
)
data class SubmissionEntity(
  val examId: String,
  val studentId: String,
  val submissionId: String,
  val receiptId: String,
  val sessionId: String,
  val idempotencyKey: String,
  val serverTimestampMs: Long,
  val answersSha256Hex: String,
  val serverFinalized: Boolean,
  val receiptJson: String,
)

@Entity(tableName = "audit_entries")
data class AuditEntryEntity(
  @PrimaryKey val entryIndex: Long,
  val timestampMs: Long,
  val eventType: String,
  val actorType: String,
  val actorId: String? = null,
  val summary: String,
  val previousHashHex: String,
  val entryHashHex: String,
)

@Entity(tableName = "teacher_alerts")
data class TeacherAlertEntity(
  @PrimaryKey val alertId: String,
  val type: String,
  val studentId: String,
  val sessionId: String? = null,
  val message: String,
  val createdAtMs: Long,
  val resolved: Boolean = false,
)

@Entity(
  tableName = "lifecycle_events",
  primaryKeys = ["sessionId", "eventId"],
  foreignKeys = [
    ForeignKey(
      entity = StudentSessionEntity::class,
      parentColumns = ["sessionId"],
      childColumns = ["sessionId"],
      onDelete = ForeignKey.RESTRICT,
    ),
  ],
  indices = [
    Index(value = ["examId"]),
    Index(value = ["sessionId"]),
  ],
)
data class LifecycleEventEntity(
  val sessionId: String,
  val eventId: String,
  val examId: String,
  val studentId: String,
  val type: String,
  val clientTimestampMs: Long,
  val serverTimestampMs: Long,
  val durationMs: Long? = null,
)

@Entity(tableName = "admin_tokens")
data class AdminTokenEntity(
  @PrimaryKey val tokenHashHex: String,
  val adminId: String,
  val expiresAtMs: Long,
  val revoked: Boolean = false,
)

@Entity(tableName = "host_meta")
data class HostMetaEntity(
  @PrimaryKey val singletonId: Int = 1,
  val backupTreeUri: String? = null,
  @ColumnInfo(defaultValue = "1") val cleanShutdown: Int = 1,
  val lastBackupAtMs: Long? = null,
  val lastCheckpointAtMs: Long? = null,
)

@Entity(tableName = "backup_history")
data class BackupHistoryEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val createdAtMs: Long,
  val kind: String,
  val destinationLabel: String,
  val payloadSha256Hex: String,
  val sizeBytes: Long,
  val success: Boolean,
  val detail: String,
)

@Entity(
  tableName = "teacher_messages",
  indices = [
    Index(value = ["examId"]),
  ],
)
data class TeacherMessageEntity(
  @PrimaryKey(autoGenerate = true) val messageSeq: Int = 0,
  val examId: String,
  val targetType: String,
  val targetSection: String? = null,
  val targetStudentId: String? = null,
  val text: String,
  val severity: String,
  val sentAtMs: Long,
)

@Entity(
  tableName = "help_requests",
  indices = [
    Index(value = ["examId", "status"]),
    Index(value = ["examId", "studentId"]),
  ],
)
data class HelpRequestEntity(
  @PrimaryKey val requestId: String,
  val studentId: String,
  val examId: String,
  val kind: String,
  val status: String,
  val createdAtMs: Long,
  val resolvedAtMs: Long? = null,
)

