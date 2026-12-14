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
  fun revokeAllAdminTokens(exceptTokenHashHex: String? = null)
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
  private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$")
  private val FIELD_DELIMITER_CONTROL_REGEX = Regex("[\r\n\u0000]+")

  /**
   * Normalizes line breaks and NUL bytes inside audit fields to a single space so newly
   * appended entries cannot introduce delimiter-boundary ambiguity against `\n`-joined hashes
   * (SEC-P2.6-02), while remaining 100% backward compatible with existing verified chains.
   */
  fun sanitizeField(raw: String): String =
    FIELD_DELIMITER_CONTROL_REGEX.replace(raw, " ")

  fun sanitizeNullableField(raw: String?): String? =
    raw?.let { sanitizeField(it) }

  fun validateAppendInputs(
    timestampMs: Long,
    eventType: String,
    actorType: String,
  ) {
    require(timestampMs >= 0L) { "Audit entry timestampMs must be non-negative (was $timestampMs)." }
    require(sanitizeField(eventType).isNotBlank()) { "Audit entry eventType must not be blank." }
    require(sanitizeField(actorType).isNotBlank()) { "Audit entry actorType must not be blank." }
  }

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

  /**
   * Verifies every structural and cryptographic invariant of an ordered audit log:
   * - Strict contiguous 0-based indexing (no gaps, duplicates, or head truncation)
   * - Non-negative timestamps and non-blank eventType/actorType
   * - Well-formed 64-character lowercase SHA-256 hex digests
   * - Exact previousHashHex chaining starting from [GENESIS_HASH_HEX]
   * - Exact recomputed SHA-256 entryHashHex match for every entry
   */
  fun verifyEntries(entries: List<AuditEntry>): AuditChainVerificationResult {
    var expectedPrev = GENESIS_HASH_HEX
    for ((i, entry) in entries.withIndex()) {
      if (entry.index != i.toLong()) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Index mismatch at position $i (found ${entry.index})",
        )
      }
      if (entry.timestampMs < 0L) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Invalid negative timestamp at index ${entry.index}",
        )
      }
      if (entry.eventType.isBlank()) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Blank eventType at index ${entry.index}",
        )
      }
      if (entry.actorType.isBlank()) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Blank actorType at index ${entry.index}",
        )
      }
      if (!HEX_64_REGEX.matches(entry.previousHashHex)) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Malformed previous hash at index ${entry.index}",
        )
      }
      if (entry.previousHashHex != expectedPrev) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Previous hash mismatch at index ${entry.index}",
        )
      }
      if (!HEX_64_REGEX.matches(entry.entryHashHex)) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Malformed entry hash at index ${entry.index}",
        )
      }
      val recomputed = computeEntryHash(
        index = entry.index,
        timestampMs = entry.timestampMs,
        eventType = entry.eventType,
        actorType = entry.actorType,
        actorId = entry.actorId,
        summary = entry.summary,
        previousHashHex = entry.previousHashHex,
      )
      if (recomputed != entry.entryHashHex) {
        return AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Entry hash mismatch at index ${entry.index}",
        )
      }
      expectedPrev = entry.entryHashHex
    }
    return AuditChainVerificationResult(valid = true, checkedEntries = entries.size)
  }
}
