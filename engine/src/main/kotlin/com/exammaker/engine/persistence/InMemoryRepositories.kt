package com.exammaker.engine.persistence

import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.AuditEntry
import com.exammaker.engine.model.CommittedAnswerEvent
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.RecordedLifecycleEvent
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherMessageRecord
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SimulatedCommitFailureException(message: String) : RuntimeException(message)

/**
 * Thread-safe, transactional in-memory persistence store implementing all repository interfaces.
 * Supports failure injection before and after durable commit for testing ack-after-commit rules.
 */
class InMemoryExamStore :
  TransactionRunner,
  ExamRepository,
  RosterRepository,
  SessionRepository,
  AnswerRepository,
  SubmissionRepository,
  AuditRepository,
  TeacherAlertRepository,
  LifecycleEventRepository,
  AdminCredentialRepository,
  TeacherMessageRepository,
  HelpRequestRepository,
  BackupSnapshotPort {

  private val lock = ReentrantLock()

  private var examDefinition: ExamDefinition? = null
  private var runtimeState: ExamRuntimeState = ExamRuntimeState()
  private val roster = LinkedHashMap<String, RosterEntry>()
  private val sessionsById = LinkedHashMap<String, StudentSession>()
  private val committedEvents = LinkedHashMap<Pair<String, String>, CommittedAnswerEvent>()
  private val answerHistory = mutableListOf<CommittedAnswerEvent>()
  private val acceptedAnswers = LinkedHashMap<Pair<String, String>, LinkedHashMap<String, AcceptedAnswer>>()
  private val submissions = LinkedHashMap<Pair<String, String>, SubmissionRecord>()
  private val auditEntries = mutableListOf<AuditEntry>()
  private val teacherAlerts = LinkedHashMap<String, TeacherAlert>()
  private val lifecycleEvents = LinkedHashMap<Pair<String, String>, RecordedLifecycleEvent>()
  private val adminTokens = LinkedHashMap<String, AdminTokenRecord>()
  private var adminPasswordRecord: AdminPasswordRecord? = null
  private val teacherMessages = mutableListOf<TeacherMessageRecord>()
  private var nextMessageSeq: Int = 1
  private val helpRequests = LinkedHashMap<String, HelpRequestRecord>()

  @Volatile var failNextCommitBeforeDurableWrite: Boolean = false
  @Volatile var failNextCommitAfterDurableWrite: Boolean = false

  private data class Snapshot(
    val examDefinition: ExamDefinition?,
    val runtimeState: ExamRuntimeState,
    val roster: LinkedHashMap<String, RosterEntry>,
    val sessionsById: LinkedHashMap<String, StudentSession>,
    val committedEvents: LinkedHashMap<Pair<String, String>, CommittedAnswerEvent>,
    val answerHistory: MutableList<CommittedAnswerEvent>,
    val acceptedAnswers: LinkedHashMap<Pair<String, String>, LinkedHashMap<String, AcceptedAnswer>>,
    val submissions: LinkedHashMap<Pair<String, String>, SubmissionRecord>,
    val auditEntries: MutableList<AuditEntry>,
    val teacherAlerts: LinkedHashMap<String, TeacherAlert>,
    val lifecycleEvents: LinkedHashMap<Pair<String, String>, RecordedLifecycleEvent>,
    val adminTokens: LinkedHashMap<String, AdminTokenRecord>,
    val adminPasswordRecord: AdminPasswordRecord?,
    val teacherMessages: MutableList<TeacherMessageRecord>,
    val nextMessageSeq: Int,
    val helpRequests: LinkedHashMap<String, HelpRequestRecord>,
  )

  private fun takeSnapshot(): Snapshot =
    Snapshot(
      examDefinition = examDefinition,
      runtimeState = runtimeState,
      roster = LinkedHashMap(roster),
      sessionsById = LinkedHashMap(sessionsById),
      committedEvents = LinkedHashMap(committedEvents),
      answerHistory = answerHistory.toMutableList(),
      acceptedAnswers = LinkedHashMap<Pair<String, String>, LinkedHashMap<String, AcceptedAnswer>>().apply {
        acceptedAnswers.forEach { (k, v) -> put(k, LinkedHashMap(v)) }
      },
      submissions = LinkedHashMap(submissions),
      auditEntries = auditEntries.toMutableList(),
      teacherAlerts = LinkedHashMap(teacherAlerts),
      lifecycleEvents = LinkedHashMap(lifecycleEvents),
      adminTokens = LinkedHashMap(adminTokens),
      adminPasswordRecord = adminPasswordRecord,
      teacherMessages = teacherMessages.toMutableList(),
      nextMessageSeq = nextMessageSeq,
      helpRequests = LinkedHashMap(helpRequests),
    )

  private fun restoreSnapshot(s: Snapshot) {
    examDefinition = s.examDefinition
    runtimeState = s.runtimeState
    roster.clear(); roster.putAll(s.roster)
    sessionsById.clear(); sessionsById.putAll(s.sessionsById)
    committedEvents.clear(); committedEvents.putAll(s.committedEvents)
    answerHistory.clear(); answerHistory.addAll(s.answerHistory)
    acceptedAnswers.clear(); acceptedAnswers.putAll(s.acceptedAnswers)
    submissions.clear(); submissions.putAll(s.submissions)
    auditEntries.clear(); auditEntries.addAll(s.auditEntries)
    teacherAlerts.clear(); teacherAlerts.putAll(s.teacherAlerts)
    lifecycleEvents.clear(); lifecycleEvents.putAll(s.lifecycleEvents)
    adminTokens.clear(); adminTokens.putAll(s.adminTokens)
    adminPasswordRecord = s.adminPasswordRecord
    teacherMessages.clear(); teacherMessages.addAll(s.teacherMessages)
    nextMessageSeq = s.nextMessageSeq
    helpRequests.clear(); helpRequests.putAll(s.helpRequests)
  }

  override fun <T> runInTransaction(block: () -> T): T = lock.withLock {
    val snapshot = takeSnapshot()
    try {
      val result = block()
      if (failNextCommitBeforeDurableWrite) {
        failNextCommitBeforeDurableWrite = false
        throw SimulatedCommitFailureException("Simulated storage failure before durable commit")
      }
      if (failNextCommitAfterDurableWrite) {
        failNextCommitAfterDurableWrite = false
        throw SimulatedCommitFailureException("Simulated failure after durable commit")
      }
      result
    } catch (e: SimulatedCommitFailureException) {
      if (e.message?.contains("before durable commit") == true) {
        restoreSnapshot(snapshot)
      }
      throw e
    } catch (t: Throwable) {
      restoreSnapshot(snapshot)
      throw t
    }
  }

  override fun getExamDefinition(): ExamDefinition? = lock.withLock { examDefinition }

  override fun saveExamDefinition(exam: ExamDefinition) = lock.withLock {
    examDefinition = exam
  }

  override fun getRuntimeState(): ExamRuntimeState = lock.withLock { runtimeState }

  override fun saveRuntimeState(state: ExamRuntimeState) = lock.withLock {
    runtimeState = state
  }

  override fun resetForMakeUpExam(newExam: ExamDefinition, newRoster: List<RosterEntry>) = lock.withLock {
    examDefinition = newExam
    runtimeState = ExamRuntimeState()
    sessionsById.clear()
    committedEvents.clear()
    answerHistory.clear()
    acceptedAnswers.clear()
    submissions.clear()
    teacherAlerts.clear()
    lifecycleEvents.clear()
    teacherMessages.clear()
    helpRequests.clear()
    roster.clear()
    newRoster.forEach { roster[it.studentId] = it }
  }

  override fun findByStudentId(studentId: String): RosterEntry? = lock.withLock {
    roster[studentId]
  }

  override fun listRoster(): List<RosterEntry> = lock.withLock {
    roster.values.toList()
  }

  override fun upsert(entry: RosterEntry) = lock.withLock {
    roster[entry.studentId] = entry
  }

  override fun findSessionById(sessionId: String): StudentSession? = lock.withLock {
    sessionsById[sessionId]
  }

  override fun findSessionByTokenHash(tokenHashHex: String): StudentSession? = lock.withLock {
    sessionsById.values.firstOrNull { it.tokenHashHex == tokenHashHex }
  }

  override fun findActiveSessionByStudentId(studentId: String, nowMs: Long): StudentSession? = lock.withLock {
    sessionsById.values.firstOrNull {
      it.studentId == studentId && it.revokedAtMs == null && it.tokenExpiresAtMs > nowMs
    }
  }

  override fun listSessions(): List<StudentSession> = lock.withLock {
    sessionsById.values.toList()
  }

  override fun saveSession(session: StudentSession) = lock.withLock {
    sessionsById[session.sessionId] = session
  }

  override fun findEvent(sessionId: String, eventId: String): CommittedAnswerEvent? = lock.withLock {
    committedEvents[sessionId to eventId]
  }

  override fun saveEventAndAcceptedAnswer(event: CommittedAnswerEvent): Unit = lock.withLock {
    require(event.status == com.exammaker.engine.model.AnswerAckStatus.ACCEPTED) {
      "saveEventAndAcceptedAnswer requires ACCEPTED status"
    }
    committedEvents[event.sessionId to event.eventId] = event
    answerHistory.add(event)
    val key = event.examId to event.studentId
    val map = acceptedAnswers.getOrPut(key) { LinkedHashMap() }
    if (event.payload.cleared == true) {
      map.remove(event.questionId)
    } else {
      map[event.questionId] = AcceptedAnswer(
        questionId = event.questionId,
        payload = event.payload,
        updatedAtMs = event.serverTimestampMs,
      )
    }
  }

  override fun saveRejectedEvent(event: CommittedAnswerEvent): Unit = lock.withLock {
    require(
      event.status == com.exammaker.engine.model.AnswerAckStatus.REJECTED ||
        event.status == com.exammaker.engine.model.AnswerAckStatus.LATE_REJECTED,
    ) { "saveRejectedEvent requires REJECTED or LATE_REJECTED status" }
    committedEvents[event.sessionId to event.eventId] = event
    answerHistory.add(event)
  }

  override fun getAcceptedAnswers(examId: String, studentId: String): List<AcceptedAnswer> = lock.withLock {
    acceptedAnswers[examId to studentId]?.values?.toList().orEmpty()
  }

  override fun getAnswerHistory(examId: String, studentId: String): List<CommittedAnswerEvent> = lock.withLock {
    answerHistory.filter { it.examId == examId && it.studentId == studentId }
  }

  override fun findSubmissionByStudent(examId: String, studentId: String): SubmissionRecord? = lock.withLock {
    submissions[examId to studentId]
  }

  override fun findSubmissionByIdempotencyKey(
    examId: String,
    studentId: String,
    idempotencyKey: String,
  ): SubmissionRecord? = lock.withLock {
    val existing = submissions[examId to studentId]
    if (existing != null && existing.idempotencyKey == idempotencyKey) existing else null
  }

  override fun saveSubmission(record: SubmissionRecord) = lock.withLock {
    submissions[record.examId to record.studentId] = record
  }

  override fun listSubmissions(examId: String): List<SubmissionRecord> = lock.withLock {
    submissions.values.filter { it.examId == examId }
  }

  override fun appendAudit(
    timestampMs: Long,
    eventType: String,
    actorType: String,
    actorId: String?,
    summary: String,
  ): AuditEntry = lock.withLock {
    val index = auditEntries.size.toLong()
    val prevHash = auditEntries.lastOrNull()?.entryHashHex ?: AuditChainHasher.GENESIS_HASH_HEX
    val entryHash = AuditChainHasher.computeEntryHash(
      index = index,
      timestampMs = timestampMs,
      eventType = eventType,
      actorType = actorType,
      actorId = actorId,
      summary = summary,
      previousHashHex = prevHash,
    )
    val entry = AuditEntry(
      index = index,
      timestampMs = timestampMs,
      eventType = eventType,
      actorType = actorType,
      actorId = actorId,
      summary = summary,
      previousHashHex = prevHash,
      entryHashHex = entryHash,
    )
    auditEntries.add(entry)
    entry
  }

  override fun listAuditEntries(): List<AuditEntry> = lock.withLock {
    auditEntries.toList()
  }

  override fun verifyChain(): AuditChainVerificationResult = lock.withLock {
    var expectedPrev = AuditChainHasher.GENESIS_HASH_HEX
    for ((i, entry) in auditEntries.withIndex()) {
      if (entry.index != i.toLong()) {
        return@withLock AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Index mismatch at position $i",
        )
      }
      if (entry.previousHashHex != expectedPrev) {
        return@withLock AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Previous hash mismatch at index ${entry.index}",
        )
      }
      val recomputed = AuditChainHasher.computeEntryHash(
        index = entry.index,
        timestampMs = entry.timestampMs,
        eventType = entry.eventType,
        actorType = entry.actorType,
        actorId = entry.actorId,
        summary = entry.summary,
        previousHashHex = entry.previousHashHex,
      )
      if (recomputed != entry.entryHashHex) {
        return@withLock AuditChainVerificationResult(
          valid = false,
          checkedEntries = i + 1,
          brokenAtIndex = entry.index,
          reason = "Entry hash mismatch at index ${entry.index}",
        )
      }
      expectedPrev = entry.entryHashHex
    }
    AuditChainVerificationResult(valid = true, checkedEntries = auditEntries.size)
  }

  fun tamperAuditEntryForTest(index: Int, transform: (AuditEntry) -> AuditEntry) = lock.withLock {
    auditEntries[index] = transform(auditEntries[index])
  }

  override fun saveAlert(alert: TeacherAlert) = lock.withLock {
    teacherAlerts[alert.alertId] = alert
  }

  override fun listAlerts(): List<TeacherAlert> = lock.withLock {
    teacherAlerts.values.toList()
  }

  override fun resolveAlertsForStudent(studentId: String) = lock.withLock {
    teacherAlerts.entries.forEach { (id, alert) ->
      if (alert.studentId == studentId && !alert.resolved) {
        teacherAlerts[id] = alert.copy(resolved = true)
      }
    }
  }

  override fun lifecycleEventExists(sessionId: String, eventId: String): Boolean = lock.withLock {
    lifecycleEvents.containsKey(sessionId to eventId)
  }

  override fun saveLifecycleEvent(event: RecordedLifecycleEvent) = lock.withLock {
    lifecycleEvents[event.sessionId to event.eventId] = event
  }

  override fun listLifecycleEventsForExam(examId: String): List<RecordedLifecycleEvent> = lock.withLock {
    lifecycleEvents.values.filter { it.examId == examId }
  }

  override fun findAdminByTokenHash(tokenHashHex: String): AdminTokenRecord? = lock.withLock {
    adminTokens[tokenHashHex]
  }

  override fun saveAdminToken(tokenRecord: AdminTokenRecord) = lock.withLock {
    adminTokens[tokenRecord.tokenHashHex] = tokenRecord
  }

  override fun revokeAdminToken(tokenHashHex: String) = lock.withLock {
    val existing = adminTokens[tokenHashHex] ?: return@withLock
    adminTokens[tokenHashHex] = existing.copy(revoked = true)
  }

  override fun getAdminPasswordRecord(): AdminPasswordRecord? = lock.withLock {
    adminPasswordRecord
  }

  override fun saveAdminPasswordRecord(record: AdminPasswordRecord) = lock.withLock {
    adminPasswordRecord = record
  }

  override fun saveMessage(record: TeacherMessageRecord): TeacherMessageRecord = lock.withLock {
    val seq = if (record.messageSeq > 0) {
      if (record.messageSeq >= nextMessageSeq) nextMessageSeq = record.messageSeq + 1
      record.messageSeq
    } else {
      nextMessageSeq++
    }
    val saved = record.copy(messageSeq = seq)
    teacherMessages.add(saved)
    saved
  }

  override fun listMessagesForExam(examId: String): List<TeacherMessageRecord> = lock.withLock {
    teacherMessages.filter { it.examId == examId }.sortedBy { it.messageSeq }
  }

  override fun listAllMessages(): List<TeacherMessageRecord> = lock.withLock {
    teacherMessages.sortedBy { it.messageSeq }
  }

  override fun findByRequestId(requestId: String): HelpRequestRecord? = lock.withLock {
    helpRequests[requestId]
  }

  override fun findOpenByStudent(examId: String, studentId: String): HelpRequestRecord? = lock.withLock {
    helpRequests.values.firstOrNull {
      it.examId == examId && it.studentId == studentId && it.status == HelpRequestStatus.OPEN
    }
  }

  override fun findLatestByStudent(examId: String, studentId: String): HelpRequestRecord? = lock.withLock {
    helpRequests.values
      .filter { it.examId == examId && it.studentId == studentId }
      .maxByOrNull { it.createdAtMs }
  }

  override fun saveHelpRequest(record: HelpRequestRecord) = lock.withLock {
    helpRequests[record.requestId] = record
  }

  override fun listHelpRequestsForExam(examId: String): List<HelpRequestRecord> = lock.withLock {
    helpRequests.values
      .filter { it.examId == examId }
      .sortedWith(compareBy<HelpRequestRecord> { it.createdAtMs }.thenBy { it.requestId })
  }

  override fun listAllHelpRequests(): List<HelpRequestRecord> = lock.withLock {
    helpRequests.values.sortedWith(compareBy<HelpRequestRecord> { it.createdAtMs }.thenBy { it.requestId })
  }

  override fun resolveAllOpenForExam(examId: String, resolvedAtMs: Long): Int = lock.withLock {
    var count = 0
    helpRequests.entries.forEach { (id, req) ->
      if (req.examId == examId && req.status == HelpRequestStatus.OPEN) {
        helpRequests[id] = req.copy(status = HelpRequestStatus.RESOLVED, resolvedAtMs = resolvedAtMs)
        count++
      }
    }
    count
  }

  override fun exportAllAnswerEvents(): List<CommittedAnswerEvent> = lock.withLock {
    answerHistory.toList()
  }

  override fun exportAllAcceptedAnswers(): Map<Pair<String, String>, List<AcceptedAnswer>> = lock.withLock {
    acceptedAnswers.mapValues { (_, v) -> v.values.toList() }
  }

  override fun exportAllSubmissions(): List<SubmissionRecord> = lock.withLock {
    submissions.values.toList()
  }

  override fun exportAllLifecycleEvents(): List<RecordedLifecycleEvent> = lock.withLock {
    lifecycleEvents.values.toList()
  }

  override fun exportAllTeacherMessages(): List<TeacherMessageRecord> = lock.withLock {
    teacherMessages.sortedBy { it.messageSeq }
  }

  override fun exportAllHelpRequests(): List<HelpRequestRecord> = lock.withLock {
    helpRequests.values.sortedWith(compareBy<HelpRequestRecord> { it.createdAtMs }.thenBy { it.requestId })
  }

  override fun replaceAllExamDataFromBackup(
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
    teacherMessages: List<TeacherMessageRecord>,
    helpRequests: List<HelpRequestRecord>,
  ) = lock.withLock {
    this.examDefinition = examDefinition
    this.runtimeState = runtimeState
    this.roster.clear()
    roster.forEach { this.roster[it.studentId] = it }
    this.sessionsById.clear()
    sessions.forEach { this.sessionsById[it.sessionId] = it }
    this.committedEvents.clear()
    this.answerHistory.clear()
    answerEvents.forEach { ev ->
      this.committedEvents[ev.sessionId to ev.eventId] = ev
      this.answerHistory.add(ev)
    }
    this.acceptedAnswers.clear()
    acceptedAnswers.forEach { (key, list) ->
      val map = LinkedHashMap<String, AcceptedAnswer>()
      list.forEach { map[it.questionId] = it }
      this.acceptedAnswers[key] = map
    }
    this.submissions.clear()
    submissions.forEach { this.submissions[it.examId to it.studentId] = it }
    this.auditEntries.clear()
    this.auditEntries.addAll(auditEntries.sortedBy { it.index })
    this.teacherAlerts.clear()
    alerts.forEach { this.teacherAlerts[it.alertId] = it }
    this.lifecycleEvents.clear()
    lifecycleEvents.forEach { this.lifecycleEvents[it.sessionId to it.eventId] = it }
    this.teacherMessages.clear()
    this.teacherMessages.addAll(teacherMessages.sortedBy { it.messageSeq })
    this.nextMessageSeq = (this.teacherMessages.maxOfOrNull { it.messageSeq } ?: 0) + 1
    this.helpRequests.clear()
    helpRequests.forEach { this.helpRequests[it.requestId] = it }
  }
}
