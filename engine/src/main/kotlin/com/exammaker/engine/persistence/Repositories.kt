package com.exammaker.engine.persistence

import com.exammaker.engine.crypto.Sha256
import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.AuditEntry
import com.exammaker.engine.model.CommittedAnswerEvent
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.RecordedLifecycleEvent
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherMessageRecord

interface TransactionRunner {
  fun <T> runInTransaction(block: () -> T): T
}

interface ExamRepository {
  fun getExamDefinition(): ExamDefinition?
  fun saveExamDefinition(exam: ExamDefinition)
  fun getRuntimeState(): ExamRuntimeState
  fun saveRuntimeState(state: ExamRuntimeState)
  fun resetForMakeUpExam(newExam: ExamDefinition, newRoster: List<RosterEntry>)
}

interface RosterRepository {
  fun findByStudentId(studentId: String): RosterEntry?
  fun listRoster(): List<RosterEntry>
  fun upsert(entry: RosterEntry)
}

interface SessionRepository {
  fun findSessionById(sessionId: String): StudentSession?
  fun findSessionByTokenHash(tokenHashHex: String): StudentSession?
  fun findActiveSessionByStudentId(studentId: String, nowMs: Long): StudentSession?
  fun listSessions(): List<StudentSession>
  fun saveSession(session: StudentSession)
}

interface AnswerRepository {
  fun findEvent(sessionId: String, eventId: String): CommittedAnswerEvent?
  fun saveEventAndAcceptedAnswer(event: CommittedAnswerEvent)
  fun saveRejectedEvent(event: CommittedAnswerEvent)
  fun getAcceptedAnswers(examId: String, studentId: String): List<AcceptedAnswer>
  fun getAnswerHistory(examId: String, studentId: String): List<CommittedAnswerEvent>
}

interface SubmissionRepository {
  fun findSubmissionByStudent(examId: String, studentId: String): SubmissionRecord?
  fun findSubmissionByIdempotencyKey(examId: String, studentId: String, idempotencyKey: String): SubmissionRecord?
  fun saveSubmission(record: SubmissionRecord)
  fun listSubmissions(examId: String): List<SubmissionRecord>
}

interface AuditRepository {
  fun appendAudit(
    timestampMs: Long,
    eventType: String,
    actorType: String,
    actorId: String?,
    summary: String,
  ): AuditEntry

  fun listAuditEntries(): List<AuditEntry>
  fun verifyChain(): AuditChainVerificationResult
}

interface TeacherAlertRepository {
  fun saveAlert(alert: TeacherAlert)
  fun listAlerts(): List<TeacherAlert>
  fun resolveAlertsForStudent(studentId: String)
}

interface LifecycleEventRepository {
  fun lifecycleEventExists(sessionId: String, eventId: String): Boolean
  fun saveLifecycleEvent(event: RecordedLifecycleEvent)
  fun listLifecycleEventsForExam(examId: String): List<RecordedLifecycleEvent>
}

interface AdminCredentialRepository {
  fun findAdminByTokenHash(tokenHashHex: String): AdminTokenRecord?
  fun saveAdminToken(tokenRecord: AdminTokenRecord)
  fun revokeAdminToken(tokenHashHex: String)
  fun getAdminPasswordRecord(): AdminPasswordRecord?
  fun saveAdminPasswordRecord(record: AdminPasswordRecord)
}

interface TeacherMessageRepository {
  fun saveMessage(record: TeacherMessageRecord): TeacherMessageRecord
  fun listMessagesForExam(examId: String): List<TeacherMessageRecord>
  fun listAllMessages(): List<TeacherMessageRecord>
}

interface HelpRequestRepository {
  fun findByRequestId(requestId: String): HelpRequestRecord?
  fun findOpenByStudent(examId: String, studentId: String): HelpRequestRecord?
  fun findLatestByStudent(examId: String, studentId: String): HelpRequestRecord?
  fun saveHelpRequest(record: HelpRequestRecord)
  fun listHelpRequestsForExam(examId: String): List<HelpRequestRecord>
  fun listAllHelpRequests(): List<HelpRequestRecord>
  fun resolveAllOpenForExam(examId: String, resolvedAtMs: Long): Int
}

interface BackupSnapshotPort {
  fun exportAllAnswerEvents(): List<CommittedAnswerEvent>
  fun exportAllAcceptedAnswers(): Map<Pair<String, String>, List<AcceptedAnswer>>
  fun exportAllSubmissions(): List<SubmissionRecord>
  fun exportAllLifecycleEvents(): List<RecordedLifecycleEvent>
  fun exportAllTeacherMessages(): List<TeacherMessageRecord> = emptyList()
  fun exportAllHelpRequests(): List<HelpRequestRecord> = emptyList()
  fun replaceAllExamDataFromBackup(
    examDefinition: ExamDefinition?,
    runtimeState: ExamRuntimeState,
    roster: List<RosterEntry>,
    sessions: List<StudentSession>,
    answerEvents: List<CommittedAnswerEvent>,
    acceptedAnswers: Map<Pair<String, String>, List<AcceptedAnswer>>,
    submissions: List<SubmissionRecord>,
    auditEntries: List<AuditEntry>,
    alerts: List<TeacherAlert>,
    lifecycleEvents: List<RecordedLifecycleEvent>,
    teacherMessages: List<TeacherMessageRecord> = emptyList(),
    helpRequests: List<HelpRequestRecord> = emptyList(),
  )
}

object AuditChainHasher {
  val GENESIS_HASH_HEX: String = "0".repeat(64)

  fun computeEntryHash(
    index: Long,
    timestampMs: Long,
    eventType: String,
    actorType: String,
    actorId: String?,
    summary: String,
    previousHashHex: String,
  ): String {
    val canonical = listOf(
      index.toString(),
      timestampMs.toString(),
      eventType,
      actorType,
      actorId.orEmpty(),
      summary,
      previousHashHex,
    ).joinToString(separator = "\n")
    return Sha256.hashUtf8Hex(canonical)
  }
}
