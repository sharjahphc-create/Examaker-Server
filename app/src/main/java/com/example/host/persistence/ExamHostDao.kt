package com.example.host.persistence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ExamHostDao {

  // --- Exam Definition & Runtime State ---

  @Query("SELECT * FROM exam_definition WHERE singletonId = 1 LIMIT 1")
  fun getExamDefinition(): ExamDefinitionEntity?

  @Upsert
  fun upsertExamDefinition(entity: ExamDefinitionEntity)

  @Query("DELETE FROM exam_definition")
  fun clearExamDefinition()

  @Query("SELECT * FROM exam_runtime_state WHERE singletonId = 1 LIMIT 1")
  fun getRuntimeState(): ExamRuntimeStateEntity?

  @Upsert
  fun upsertRuntimeState(entity: ExamRuntimeStateEntity)

  // --- Roster ---

  @Query("SELECT * FROM roster_entries WHERE studentId = :studentId LIMIT 1")
  fun findRosterByStudentId(studentId: String): RosterEntryEntity?

  @Query("SELECT * FROM roster_entries ORDER BY studentId ASC")
  fun listRoster(): List<RosterEntryEntity>

  @Upsert
  fun upsertRoster(entity: RosterEntryEntity)

  @Query("DELETE FROM roster_entries")
  fun clearRoster()

  // --- Sessions ---

  @Query("SELECT * FROM student_sessions WHERE sessionId = :sessionId LIMIT 1")
  fun findSessionById(sessionId: String): StudentSessionEntity?

  @Query("SELECT * FROM student_sessions WHERE tokenHashHex = :tokenHashHex LIMIT 1")
  fun findSessionByTokenHash(tokenHashHex: String): StudentSessionEntity?

  @Query(
    """
    SELECT * FROM student_sessions
    WHERE studentId = :studentId AND revokedAtMs IS NULL AND tokenExpiresAtMs > :nowMs
    ORDER BY createdAtMs DESC LIMIT 1
    """,
  )
  fun findActiveSessionByStudentId(studentId: String, nowMs: Long): StudentSessionEntity?

  @Query("SELECT * FROM student_sessions ORDER BY createdAtMs ASC, sessionId ASC")
  fun listSessions(): List<StudentSessionEntity>

  @Upsert
  fun upsertSession(entity: StudentSessionEntity)

  @Query("DELETE FROM student_sessions")
  fun clearSessions()

  // --- Answer Events & Accepted Answers ---

  @Query("SELECT * FROM answer_events WHERE sessionId = :sessionId AND eventId = :eventId LIMIT 1")
  fun findAnswerEvent(sessionId: String, eventId: String): AnswerEventEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  fun insertAnswerEvent(entity: AnswerEventEntity)

  @Query("SELECT * FROM answer_events WHERE examId = :examId AND studentId = :studentId ORDER BY rowId ASC")
  fun getAnswerHistory(examId: String, studentId: String): List<AnswerEventEntity>

  @Query("SELECT * FROM answer_events ORDER BY rowId ASC")
  fun getAllAnswerEvents(): List<AnswerEventEntity>

  @Query("DELETE FROM answer_events")
  fun clearAnswerEvents()

  @Upsert
  fun upsertAcceptedAnswer(entity: AcceptedAnswerEntity)

  @Query(
    """
    DELETE FROM accepted_answers
    WHERE examId = :examId AND studentId = :studentId AND questionId = :questionId
    """,
  )
  fun deleteAcceptedAnswer(examId: String, studentId: String, questionId: String)

  @Query("SELECT * FROM accepted_answers WHERE examId = :examId AND studentId = :studentId ORDER BY questionId ASC")
  fun getAcceptedAnswers(examId: String, studentId: String): List<AcceptedAnswerEntity>

  @Query("SELECT * FROM accepted_answers ORDER BY examId ASC, studentId ASC, questionId ASC")
  fun getAllAcceptedAnswers(): List<AcceptedAnswerEntity>

  @Query("DELETE FROM accepted_answers")
  fun clearAcceptedAnswers()

  // --- Submissions ---

  @Query("SELECT * FROM submissions WHERE examId = :examId AND studentId = :studentId LIMIT 1")
  fun findSubmission(examId: String, studentId: String): SubmissionEntity?

  @Upsert
  fun upsertSubmission(entity: SubmissionEntity)

  @Query("SELECT * FROM submissions WHERE examId = :examId ORDER BY studentId ASC")
  fun listSubmissionsForExam(examId: String): List<SubmissionEntity>

  @Query("SELECT * FROM submissions ORDER BY examId ASC, studentId ASC")
  fun listAllSubmissions(): List<SubmissionEntity>

  @Query("DELETE FROM submissions")
  fun clearSubmissions()

  // --- Audit Chain ---

  @Query("SELECT * FROM audit_entries ORDER BY entryIndex ASC")
  fun listAuditEntries(): List<AuditEntryEntity>

  @Query("SELECT * FROM audit_entries ORDER BY entryIndex DESC LIMIT 1")
  fun findLastAuditEntry(): AuditEntryEntity?

  @Insert(onConflict = OnConflictStrategy.ABORT)
  fun insertAuditEntry(entity: AuditEntryEntity)

  @Query("DELETE FROM audit_entries")
  fun clearAuditEntries()

  // --- Teacher Alerts ---

  @Upsert
  fun upsertAlert(entity: TeacherAlertEntity)

  @Query("SELECT * FROM teacher_alerts ORDER BY createdAtMs ASC, alertId ASC")
  fun listAlerts(): List<TeacherAlertEntity>

  @Query("UPDATE teacher_alerts SET resolved = 1 WHERE studentId = :studentId AND resolved = 0")
  fun resolveAlertsForStudent(studentId: String)

  @Query("DELETE FROM teacher_alerts")
  fun clearAlerts()

  // --- Lifecycle Events ---

  @Query("SELECT COUNT(*) FROM lifecycle_events WHERE sessionId = :sessionId AND eventId = :eventId")
  fun countLifecycleEvent(sessionId: String, eventId: String): Int

  @Upsert
  fun upsertLifecycleEvent(entity: LifecycleEventEntity)

  @Query("SELECT * FROM lifecycle_events WHERE examId = :examId ORDER BY serverTimestampMs ASC, eventId ASC")
  fun listLifecycleEventsForExam(examId: String): List<LifecycleEventEntity>

  @Query("SELECT * FROM lifecycle_events ORDER BY serverTimestampMs ASC, eventId ASC")
  fun listAllLifecycleEvents(): List<LifecycleEventEntity>

  @Query("DELETE FROM lifecycle_events")
  fun clearLifecycleEvents()

  // --- Admin Tokens ---

  @Query("SELECT * FROM admin_tokens WHERE tokenHashHex = :tokenHashHex LIMIT 1")
  fun findAdminToken(tokenHashHex: String): AdminTokenEntity?

  @Upsert
  fun upsertAdminToken(entity: AdminTokenEntity)

  @Query("UPDATE admin_tokens SET revoked = 1 WHERE tokenHashHex = :tokenHashHex")
  fun revokeAdminToken(tokenHashHex: String)

  @Query(
    """
    UPDATE admin_tokens
    SET revoked = 1
    WHERE (:exceptTokenHashHex IS NULL OR tokenHashHex != :exceptTokenHashHex)
    """,
  )
  fun revokeAllAdminTokens(exceptTokenHashHex: String?)

  // --- Host Metadata & Backup History ---

  @Query("SELECT * FROM host_meta WHERE singletonId = 1 LIMIT 1")
  fun getHostMeta(): HostMetaEntity?

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  fun upsertHostMeta(entity: HostMetaEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  fun insertBackupHistory(entity: BackupHistoryEntity)

  @Query("SELECT * FROM backup_history ORDER BY createdAtMs DESC, id DESC LIMIT 20")
  fun listRecentBackupHistory(): List<BackupHistoryEntity>

  @Query("SELECT * FROM backup_history ORDER BY createdAtMs DESC, id DESC LIMIT 20")
  fun observeRecentBackupHistory(): Flow<List<BackupHistoryEntity>>

  // --- Fast Counts for Recovery & Status ---

  @Query("SELECT COUNT(*) FROM roster_entries")
  fun countRoster(): Int

  @Query("SELECT COUNT(*) FROM student_sessions")
  fun countSessions(): Int

  @Query("SELECT COUNT(*) FROM answer_events")
  fun countAnswerEvents(): Int

  @Query("SELECT COUNT(*) FROM submissions")
  fun countSubmissions(): Int

  @Query("SELECT COUNT(*) FROM audit_entries")
  fun countAuditEntries(): Int

  // --- Teacher Broadcast Messages (Room v4) ---

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  fun insertTeacherMessage(entity: TeacherMessageEntity): Long

  @Query("SELECT * FROM teacher_messages WHERE examId = :examId ORDER BY messageSeq ASC")
  fun listTeacherMessagesForExam(examId: String): List<TeacherMessageEntity>

  @Query("SELECT * FROM teacher_messages ORDER BY messageSeq ASC")
  fun listAllTeacherMessages(): List<TeacherMessageEntity>

  @Query("DELETE FROM teacher_messages")
  fun clearTeacherMessages()

  // --- Student Help Requests (Room v4) ---

  @Query("SELECT * FROM help_requests WHERE requestId = :requestId LIMIT 1")
  fun findHelpRequestById(requestId: String): HelpRequestEntity?

  @Query(
    """
    SELECT * FROM help_requests
    WHERE examId = :examId AND studentId = :studentId AND status = 'OPEN'
    ORDER BY createdAtMs DESC, requestId DESC LIMIT 1
    """,
  )
  fun findOpenHelpRequestByStudent(examId: String, studentId: String): HelpRequestEntity?

  @Query(
    """
    SELECT * FROM help_requests
    WHERE examId = :examId AND studentId = :studentId
    ORDER BY createdAtMs DESC, requestId DESC LIMIT 1
    """,
  )
  fun findLatestHelpRequestByStudent(examId: String, studentId: String): HelpRequestEntity?

  @Upsert
  fun upsertHelpRequest(entity: HelpRequestEntity)

  @Query("SELECT * FROM help_requests WHERE examId = :examId ORDER BY createdAtMs ASC, requestId ASC")
  fun listHelpRequestsForExam(examId: String): List<HelpRequestEntity>

  @Query("SELECT * FROM help_requests ORDER BY createdAtMs ASC, requestId ASC")
  fun listAllHelpRequests(): List<HelpRequestEntity>

  @Query(
    """
    UPDATE help_requests
    SET status = 'RESOLVED', resolvedAtMs = :resolvedAtMs
    WHERE examId = :examId AND status = 'OPEN'
    """,
  )
  fun resolveAllOpenHelpRequestsForExam(examId: String, resolvedAtMs: Long): Int

  @Query("DELETE FROM help_requests")
  fun clearHelpRequests()
}

