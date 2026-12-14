package com.example.host.persistence

import com.exammaker.engine.backup.BackupExamDefinition
import com.exammaker.engine.backup.BackupMappers.toBackup
import com.exammaker.engine.backup.BackupMappers.toDomain
import com.exammaker.engine.backup.RecoveryReport
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerPayload
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.AuditEntry
import com.exammaker.engine.model.CommittedAnswerEvent
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.Receipt
import com.exammaker.engine.model.RecordedLifecycleEvent
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.SessionRevocationReason
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherAlertType
import com.exammaker.engine.model.TeacherMessageRecord
import com.exammaker.engine.persistence.AdminCredentialRepository
import com.exammaker.engine.persistence.AnswerRepository
import com.exammaker.engine.persistence.AuditChainHasher
import com.exammaker.engine.persistence.AuditRepository
import com.exammaker.engine.persistence.BackupSnapshotPort
import com.exammaker.engine.persistence.ExamRepository
import com.exammaker.engine.persistence.HelpRequestRepository
import com.exammaker.engine.persistence.LifecycleEventRepository
import com.exammaker.engine.persistence.RosterRepository
import com.exammaker.engine.persistence.SessionRepository
import com.exammaker.engine.persistence.SimulatedCommitFailureException
import com.exammaker.engine.persistence.SubmissionRepository
import com.exammaker.engine.persistence.TeacherAlertRepository
import com.exammaker.engine.persistence.TeacherMessageRepository
import com.exammaker.engine.persistence.TransactionRunner
import java.util.concurrent.Callable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Room/SQLite WAL implementation of every `:engine` repository interface.
 *
 * Concurrency & durability guarantees:
 * - Controlled single-writer queue via fair [ReentrantLock] (`fair = true`) serializing write
 *   transactions so concurrent Ktor workers do not thrash SQLite with `SQLITE_BUSY`.
 * - Every engine mutation executes inside a real SQLite transaction (`database.runInTransaction`)
 *   under WAL + `PRAGMA synchronous = FULL` + `PRAGMA foreign_keys = ON`.
 * - Answers and submissions are acknowledged only after the SQLite transaction commits durably.
 * - Supports test-only failure injection before and after durable SQLite commit.
 */
class RoomExamStore(
  private val database: ExamHostDatabase,
  private val adminPasswordReader: () -> AdminPasswordRecord? = { null },
  private val adminPasswordWriter: (AdminPasswordRecord) -> Unit = {},
) : TransactionRunner,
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

  private val dao: ExamHostDao = database.examHostDao()
  private val writeQueueLock = ReentrantLock(true)

  @Volatile var failNextCommitBeforeDurableWrite: Boolean = false
  @Volatile var failNextCommitAfterDurableWrite: Boolean = false

  private val stringListSerializer = ListSerializer(String.serializer())
  private val optionOrdersSerializer = MapSerializer(String.serializer(), stringListSerializer)

  override fun <T> runInTransaction(block: () -> T): T = writeQueueLock.withLock {
    val result = database.runInTransaction(
      Callable {
        val value = block()
        if (failNextCommitBeforeDurableWrite) {
          failNextCommitBeforeDurableWrite = false
          throw SimulatedCommitFailureException("Simulated storage failure before durable commit")
        }
        value
      },
    )
    if (failNextCommitAfterDurableWrite) {
      failNextCommitAfterDurableWrite = false
      throw SimulatedCommitFailureException("Simulated failure after durable commit")
    }
    result
  }

  // --- ExamRepository ---

  override fun getExamDefinition(): ExamDefinition? {
    val row = dao.getExamDefinition() ?: return null
    val dto = CanonicalJson.wireJson.decodeFromString(
      BackupExamDefinition.serializer(),
      row.definitionJson,
    )
    return dto.toDomain()
  }

  override fun saveExamDefinition(exam: ExamDefinition) {
    val json = CanonicalJson.wireJson.encodeToString(
      BackupExamDefinition.serializer(),
      exam.toBackup(),
    )
    dao.upsertExamDefinition(
      ExamDefinitionEntity(
        singletonId = 1,
        examId = exam.examId,
        definitionJson = json,
      ),
    )
  }

  override fun getRuntimeState(): ExamRuntimeState {
    val row = dao.getRuntimeState() ?: return ExamRuntimeState()
    return ExamRuntimeState(
      status = ExamStatus.valueOf(row.status),
      startedAtMs = row.startedAtMs,
      baseDeadlineMs = row.baseDeadlineMs,
      pausedAtMs = row.pausedAtMs,
      totalPausedMs = row.totalPausedMs,
      endedAtMs = row.endedAtMs,
    )
  }

  override fun saveRuntimeState(state: ExamRuntimeState) {
    dao.upsertRuntimeState(
      ExamRuntimeStateEntity(
        singletonId = 1,
        status = state.status.name,
        startedAtMs = state.startedAtMs,
        baseDeadlineMs = state.baseDeadlineMs,
        pausedAtMs = state.pausedAtMs,
        totalPausedMs = state.totalPausedMs,
        endedAtMs = state.endedAtMs,
      ),
    )
  }

  override fun resetForMakeUpExam(newExam: ExamDefinition, newRoster: List<RosterEntry>) {
    // Delete child tables before parents to satisfy PRAGMA foreign_keys = ON.
    // Intentionally preserve audit_entries and admin_tokens so the tamper-evident
    // audit chain and active teacher session remain intact across make-up exams.
    dao.clearLifecycleEvents()
    dao.clearSubmissions()
    dao.clearAnswerEvents()
    dao.clearAcceptedAnswers()
    dao.clearSessions()
    dao.clearAlerts()
    dao.clearTeacherMessages()
    dao.clearHelpRequests()
    dao.clearRoster()
    dao.clearExamDefinition()

    saveExamDefinition(newExam)
    saveRuntimeState(ExamRuntimeState())
    newRoster.forEach { dao.upsertRoster(it.toEntity()) }
  }

  // --- RosterRepository ---

  override fun findByStudentId(studentId: String): RosterEntry? =
    dao.findRosterByStudentId(studentId)?.toDomain()

  override fun listRoster(): List<RosterEntry> =
    dao.listRoster().map { it.toDomain() }

  override fun upsert(entry: RosterEntry) {
    dao.upsertRoster(entry.toEntity())
  }

  // --- SessionRepository ---

  override fun findSessionById(sessionId: String): StudentSession? =
    dao.findSessionById(sessionId)?.toDomain()

  override fun findSessionByTokenHash(tokenHashHex: String): StudentSession? =
    dao.findSessionByTokenHash(tokenHashHex)?.toDomain()

  override fun findActiveSessionByStudentId(studentId: String, nowMs: Long): StudentSession? =
    dao.findActiveSessionByStudentId(studentId, nowMs)?.toDomain()

  override fun listSessions(): List<StudentSession> =
    dao.listSessions().map { it.toDomain() }

  override fun saveSession(session: StudentSession) {
    dao.upsertSession(session.toEntity())
  }

  // --- AnswerRepository ---

  override fun findEvent(sessionId: String, eventId: String): CommittedAnswerEvent? =
    dao.findAnswerEvent(sessionId, eventId)?.toDomain()

  override fun saveEventAndAcceptedAnswer(event: CommittedAnswerEvent) {
    require(event.status == AnswerAckStatus.ACCEPTED) {
      "saveEventAndAcceptedAnswer requires ACCEPTED status"
    }
    val payloadJson = CanonicalJson.wireJson.encodeToString(AnswerPayload.serializer(), event.payload)
    dao.insertAnswerEvent(event.toEntity(payloadJson))
    if (event.payload.cleared == true) {
      dao.deleteAcceptedAnswer(event.examId, event.studentId, event.questionId)
    } else {
      dao.upsertAcceptedAnswer(
        AcceptedAnswerEntity(
          examId = event.examId,
          studentId = event.studentId,
          questionId = event.questionId,
          payloadJson = payloadJson,
          updatedAtMs = event.serverTimestampMs,
        ),
      )
    }
  }

  override fun saveRejectedEvent(event: CommittedAnswerEvent) {
    require(
      event.status == AnswerAckStatus.REJECTED || event.status == AnswerAckStatus.LATE_REJECTED,
    ) { "saveRejectedEvent requires REJECTED or LATE_REJECTED status" }
    val payloadJson = CanonicalJson.wireJson.encodeToString(AnswerPayload.serializer(), event.payload)
    dao.insertAnswerEvent(event.toEntity(payloadJson))
  }

  override fun getAcceptedAnswers(examId: String, studentId: String): List<AcceptedAnswer> =
    dao.getAcceptedAnswers(examId, studentId).map { row ->
      AcceptedAnswer(
        questionId = row.questionId,
        payload = CanonicalJson.wireJson.decodeFromString(AnswerPayload.serializer(), row.payloadJson),
        updatedAtMs = row.updatedAtMs,
      )
    }

  override fun getAnswerHistory(examId: String, studentId: String): List<CommittedAnswerEvent> =
    dao.getAnswerHistory(examId, studentId).map { it.toDomain() }

  // --- SubmissionRepository ---

  override fun findSubmissionByStudent(examId: String, studentId: String): SubmissionRecord? =
    dao.findSubmission(examId, studentId)?.toDomain()

  override fun findSubmissionByIdempotencyKey(
    examId: String,
    studentId: String,
    idempotencyKey: String,
  ): SubmissionRecord? {
    val existing = dao.findSubmission(examId, studentId)?.toDomain()
    return if (existing != null && existing.idempotencyKey == idempotencyKey) existing else null
  }

  override fun saveSubmission(record: SubmissionRecord) {
    dao.upsertSubmission(record.toEntity())
  }

  override fun listSubmissions(examId: String): List<SubmissionRecord> =
    dao.listSubmissionsForExam(examId).map { it.toDomain() }

  // --- AuditRepository ---

  override fun appendAudit(
    timestampMs: Long,
    eventType: String,
    actorType: String,
    actorId: String?,
    summary: String,
  ): AuditEntry = writeQueueLock.withLock {
    val cleanEventType = AuditChainHasher.sanitizeField(eventType)
    val cleanActorType = AuditChainHasher.sanitizeField(actorType)
    val cleanActorId = AuditChainHasher.sanitizeNullableField(actorId)
    val cleanSummary = AuditChainHasher.sanitizeField(summary)
    AuditChainHasher.validateAppendInputs(timestampMs, cleanEventType, cleanActorType)
    database.runInTransaction(
      Callable {
        val last = dao.findLastAuditEntry()
        val nextIndex = if (last == null) 0L else last.entryIndex + 1L
        val prevHash = last?.entryHashHex ?: AuditChainHasher.GENESIS_HASH_HEX
        val entryHash = AuditChainHasher.computeEntryHash(
          index = nextIndex,
          timestampMs = timestampMs,
          eventType = cleanEventType,
          actorType = cleanActorType,
          actorId = cleanActorId,
          summary = cleanSummary,
          previousHashHex = prevHash,
        )
        val entity = AuditEntryEntity(
          entryIndex = nextIndex,
          timestampMs = timestampMs,
          eventType = cleanEventType,
          actorType = cleanActorType,
          actorId = cleanActorId,
          summary = cleanSummary,
          previousHashHex = prevHash,
          entryHashHex = entryHash,
        )
        dao.insertAuditEntry(entity)
        entity.toDomain()
      },
    )
  }

  override fun listAuditEntries(): List<AuditEntry> =
    dao.listAuditEntries().map { it.toDomain() }

  override fun verifyChain(): AuditChainVerificationResult = writeQueueLock.withLock {
    val entries = dao.listAuditEntries().map { it.toDomain() }
    AuditChainHasher.verifyEntries(entries)
  }

  // --- TeacherAlertRepository ---

  override fun saveAlert(alert: TeacherAlert) {
    dao.upsertAlert(alert.toEntity())
  }

  override fun listAlerts(): List<TeacherAlert> =
    dao.listAlerts().map { it.toDomain() }

  override fun resolveAlertsForStudent(studentId: String) {
    dao.resolveAlertsForStudent(studentId)
  }

  // --- LifecycleEventRepository ---

  override fun lifecycleEventExists(sessionId: String, eventId: String): Boolean =
    dao.countLifecycleEvent(sessionId, eventId) > 0

  override fun saveLifecycleEvent(event: RecordedLifecycleEvent) {
    dao.upsertLifecycleEvent(event.toEntity())
  }

  override fun listLifecycleEventsForExam(examId: String): List<RecordedLifecycleEvent> =
    dao.listLifecycleEventsForExam(examId).map { it.toDomain() }

  // --- AdminCredentialRepository ---

  override fun findAdminByTokenHash(tokenHashHex: String): AdminTokenRecord? =
    dao.findAdminToken(tokenHashHex)?.toDomain()

  override fun saveAdminToken(tokenRecord: AdminTokenRecord) {
    dao.upsertAdminToken(
      AdminTokenEntity(
        tokenHashHex = tokenRecord.tokenHashHex,
        adminId = tokenRecord.adminId,
        expiresAtMs = tokenRecord.expiresAtMs,
        revoked = tokenRecord.revoked,
      ),
    )
  }

  override fun revokeAdminToken(tokenHashHex: String) {
    dao.revokeAdminToken(tokenHashHex)
  }

  override fun revokeAllAdminTokens(exceptTokenHashHex: String?) {
    dao.revokeAllAdminTokens(exceptTokenHashHex)
  }

  override fun getAdminPasswordRecord(): AdminPasswordRecord? = adminPasswordReader()

  override fun saveAdminPasswordRecord(record: AdminPasswordRecord) {
    adminPasswordWriter(record)
  }

  // --- TeacherMessageRepository ---

  override fun saveMessage(record: TeacherMessageRecord): TeacherMessageRecord {
    val insertedSeq = dao.insertTeacherMessage(record.toEntity()).toInt()
    return record.copy(messageSeq = insertedSeq)
  }

  override fun listMessagesForExam(examId: String): List<TeacherMessageRecord> =
    dao.listTeacherMessagesForExam(examId).map { it.toDomain() }

  override fun listAllMessages(): List<TeacherMessageRecord> =
    dao.listAllTeacherMessages().map { it.toDomain() }

  // --- HelpRequestRepository ---

  override fun findByRequestId(requestId: String): HelpRequestRecord? =
    dao.findHelpRequestById(requestId)?.toDomain()

  override fun findOpenByStudent(examId: String, studentId: String): HelpRequestRecord? =
    dao.findOpenHelpRequestByStudent(examId, studentId)?.toDomain()

  override fun findLatestByStudent(examId: String, studentId: String): HelpRequestRecord? =
    dao.findLatestHelpRequestByStudent(examId, studentId)?.toDomain()

  override fun saveHelpRequest(record: HelpRequestRecord) {
    dao.upsertHelpRequest(record.toEntity())
  }

  override fun listHelpRequestsForExam(examId: String): List<HelpRequestRecord> =
    dao.listHelpRequestsForExam(examId).map { it.toDomain() }

  override fun listAllHelpRequests(): List<HelpRequestRecord> =
    dao.listAllHelpRequests().map { it.toDomain() }

  override fun resolveAllOpenForExam(examId: String, resolvedAtMs: Long): Int =
    dao.resolveAllOpenHelpRequestsForExam(examId, resolvedAtMs)

  // --- BackupSnapshotPort ---

  override fun exportAllAnswerEvents(): List<CommittedAnswerEvent> =
    dao.getAllAnswerEvents().map { it.toDomain() }

  override fun exportAllAcceptedAnswers(): Map<Pair<String, String>, List<AcceptedAnswer>> {
    val grouped = LinkedHashMap<Pair<String, String>, MutableList<AcceptedAnswer>>()
    dao.getAllAcceptedAnswers().forEach { row ->
      grouped.getOrPut(row.examId to row.studentId) { mutableListOf() }.add(
        AcceptedAnswer(
          questionId = row.questionId,
          payload = CanonicalJson.wireJson.decodeFromString(AnswerPayload.serializer(), row.payloadJson),
          updatedAtMs = row.updatedAtMs,
        ),
      )
    }
    return grouped
  }

  override fun exportAllSubmissions(): List<SubmissionRecord> =
    dao.listAllSubmissions().map { it.toDomain() }

  override fun exportAllLifecycleEvents(): List<RecordedLifecycleEvent> =
    dao.listAllLifecycleEvents().map { it.toDomain() }

  override fun exportAllTeacherMessages(): List<TeacherMessageRecord> =
    dao.listAllTeacherMessages().map { it.toDomain() }

  override fun exportAllHelpRequests(): List<HelpRequestRecord> =
    dao.listAllHelpRequests().map { it.toDomain() }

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
  ) {
    // Delete child tables before parents to satisfy PRAGMA foreign_keys = ON.
    dao.clearLifecycleEvents()
    dao.clearSubmissions()
    dao.clearAnswerEvents()
    dao.clearAcceptedAnswers()
    dao.clearSessions()
    dao.clearRoster()
    dao.clearAuditEntries()
    dao.clearAlerts()
    dao.clearTeacherMessages()
    dao.clearHelpRequests()
    dao.clearExamDefinition()

    if (examDefinition != null) {
      saveExamDefinition(examDefinition)
    }
    saveRuntimeState(runtimeState)
    roster.forEach { dao.upsertRoster(it.toEntity()) }
    sessions.forEach { dao.upsertSession(it.toEntity()) }
    answerEvents.forEach { ev ->
      val payloadJson = CanonicalJson.wireJson.encodeToString(AnswerPayload.serializer(), ev.payload)
      dao.insertAnswerEvent(ev.toEntity(payloadJson))
    }
    acceptedAnswers.forEach { (examStudent, list) ->
      list.forEach { ans ->
        val payloadJson = CanonicalJson.wireJson.encodeToString(AnswerPayload.serializer(), ans.payload)
        dao.upsertAcceptedAnswer(
          AcceptedAnswerEntity(
            examId = examStudent.first,
            studentId = examStudent.second,
            questionId = ans.questionId,
            payloadJson = payloadJson,
            updatedAtMs = ans.updatedAtMs,
          ),
        )
      }
    }
    submissions.forEach { dao.upsertSubmission(it.toEntity()) }
    auditEntries.sortedBy { it.index }.forEach { entry ->
      dao.insertAuditEntry(
        AuditEntryEntity(
          entryIndex = entry.index,
          timestampMs = entry.timestampMs,
          eventType = entry.eventType,
          actorType = entry.actorType,
          actorId = entry.actorId,
          summary = entry.summary,
          previousHashHex = entry.previousHashHex,
          entryHashHex = entry.entryHashHex,
        ),
      )
    }
    alerts.forEach { dao.upsertAlert(it.toEntity()) }
    lifecycleEvents.forEach { dao.upsertLifecycleEvent(it.toEntity()) }
    teacherMessages.sortedBy { it.messageSeq }.forEach { dao.insertTeacherMessage(it.toEntity()) }
    helpRequests.forEach { dao.upsertHelpRequest(it.toEntity()) }
  }

  // --- SQLite WAL Lifecycle, Integrity Check, Checkpoint, Backup History ---

  fun markServerRunningUncleanFlag() = writeQueueLock.withLock {
    val current = dao.getHostMeta() ?: HostMetaEntity()
    dao.upsertHostMeta(current.copy(cleanShutdown = 0))
  }

  fun checkpointAndMarkCleanShutdown(nowMs: Long = System.currentTimeMillis()) = writeQueueLock.withLock {
    val current = dao.getHostMeta() ?: HostMetaEntity()
    dao.upsertHostMeta(current.copy(cleanShutdown = 1, lastCheckpointAtMs = nowMs))
    runWalCheckpointTruncate()
  }

  fun runWalCheckpointTruncate() {
    val sqlite = database.openHelper.writableDatabase
    sqlite.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
      if (cursor.moveToFirst()) {
        // Consume checkpoint status row so SQLite completes truncation.
        cursor.getInt(0)
      }
    }
  }

  fun saveBackupTreeUri(uri: String?) = writeQueueLock.withLock {
    val current = dao.getHostMeta() ?: HostMetaEntity()
    dao.upsertHostMeta(current.copy(backupTreeUri = uri))
  }

  fun getBackupTreeUri(): String? = dao.getHostMeta()?.backupTreeUri

  fun recordBackupEvent(
    kind: String,
    destinationLabel: String,
    payloadSha256Hex: String,
    sizeBytes: Long,
    success: Boolean,
    detail: String,
    nowMs: Long = System.currentTimeMillis(),
  ) = writeQueueLock.withLock {
    dao.insertBackupHistory(
      BackupHistoryEntity(
        createdAtMs = nowMs,
        kind = kind,
        destinationLabel = destinationLabel,
        payloadSha256Hex = payloadSha256Hex,
        sizeBytes = sizeBytes,
        success = success,
        detail = detail,
      ),
    )
    if (success && kind != "RESTORE") {
      val current = dao.getHostMeta() ?: HostMetaEntity()
      dao.upsertHostMeta(current.copy(lastBackupAtMs = nowMs))
    }
  }

  fun listRecentBackupHistory(): List<BackupHistoryEntity> = dao.listRecentBackupHistory()

  fun observeRecentBackupHistory(): Flow<List<BackupHistoryEntity>> = dao.observeRecentBackupHistory()

  fun runIntegrityAndRecoveryCheck(nowMs: Long = System.currentTimeMillis()): RecoveryReport = writeQueueLock.withLock {
    val issues = mutableListOf<String>()
    val sqlite = database.openHelper.writableDatabase

    val integrityRows = mutableListOf<String>()
    sqlite.query("PRAGMA integrity_check").use { cursor ->
      while (cursor.moveToNext()) {
        integrityRows.add(cursor.getString(0))
      }
    }
    val sqliteIntegrityOk = integrityRows.size == 1 && integrityRows[0].equals("ok", ignoreCase = true)
    val sqliteIntegrityDetail = integrityRows.joinToString("; ").ifBlank { "unknown" }
    if (!sqliteIntegrityOk) {
      issues.add("SQLite integrity_check failed: $sqliteIntegrityDetail")
    }

    var fkViolationCount = 0
    sqlite.query("PRAGMA foreign_key_check").use { cursor ->
      while (cursor.moveToNext()) {
        fkViolationCount++
      }
    }
    val foreignKeyCheckOk = fkViolationCount == 0
    if (!foreignKeyCheckOk) {
      issues.add("SQLite foreign_key_check found $fkViolationCount violation(s).")
    }

    val rosterCount = dao.countRoster()
    val sessionCount = dao.countSessions()
    val answerEventCount = dao.countAnswerEvents()
    val submissionCount = dao.countSubmissions()
    val auditEntryCount = dao.countAuditEntries()

    val rawAuditResult = verifyChain()
    val auditResult = if (
      rawAuditResult.valid &&
      auditEntryCount == 0 &&
      (sessionCount > 0 || answerEventCount > 0 || submissionCount > 0)
    ) {
      AuditChainVerificationResult(
        valid = false,
        checkedEntries = 0,
        brokenAtIndex = 0L,
        reason = "Audit log is empty despite recorded exam activity (sessions=$sessionCount, answers=$answerEventCount, submissions=$submissionCount).",
      )
    } else {
      rawAuditResult
    }
    if (!auditResult.valid) {
      issues.add("Audit chain broken at index ${auditResult.brokenAtIndex}: ${auditResult.reason}")
    }

    val meta = dao.getHostMeta()
    val cleanShutdown = (meta?.cleanShutdown ?: 1) != 0
    val examDef = runCatching { getExamDefinition() }.getOrNull()
    val runtime = getRuntimeState()

    RecoveryReport(
      cleanShutdown = cleanShutdown,
      sqliteIntegrityOk = sqliteIntegrityOk,
      sqliteIntegrityDetail = sqliteIntegrityDetail,
      foreignKeyCheckOk = foreignKeyCheckOk,
      auditChainResult = auditResult,
      examId = examDef?.examId,
      examTitle = examDef?.title,
      examStatus = runtime.status,
      rosterCount = rosterCount,
      sessionCount = sessionCount,
      answerEventCount = answerEventCount,
      submissionCount = submissionCount,
      auditEntryCount = auditEntryCount,
      recoveredAtMs = nowMs,
      issues = issues,
    )
  }

  fun close() {
    database.close()
  }

  // --- Entity <-> Domain Mappers ---

  private fun RosterEntryEntity.toDomain() = RosterEntry(
    studentId = studentId,
    displayName = displayName,
    section = section,
    pinHashHex = pinHashHex,
    pinSaltHex = pinSaltHex,
    extraTimeMs = extraTimeMs,
    lockedByNotMe = lockedByNotMe,
    failedLoginAttempts = failedLoginAttempts,
    lockoutUntilMs = lockoutUntilMs,
    replacementApproved = replacementApproved,
  )

  private fun RosterEntry.toEntity() = RosterEntryEntity(
    studentId = studentId,
    displayName = displayName,
    section = section,
    pinHashHex = pinHashHex,
    pinSaltHex = pinSaltHex,
    extraTimeMs = extraTimeMs,
    lockedByNotMe = lockedByNotMe,
    failedLoginAttempts = failedLoginAttempts,
    lockoutUntilMs = lockoutUntilMs,
    replacementApproved = replacementApproved,
  )

  private fun StudentSessionEntity.toDomain() = StudentSession(
    sessionId = sessionId,
    examId = examId,
    studentId = studentId,
    tokenHashHex = tokenHashHex,
    tokenExpiresAtMs = tokenExpiresAtMs,
    createdAtMs = createdAtMs,
    lastHeartbeatAtMs = lastHeartbeatAtMs,
    identityConfirmed = identityConfirmed,
    revokedAtMs = revokedAtMs,
    revocationReason = revocationReason?.let { SessionRevocationReason.valueOf(it) },
    questionOrder = CanonicalJson.wireJson.decodeFromString(stringListSerializer, questionOrderJson),
    optionOrders = CanonicalJson.wireJson.decodeFromString(optionOrdersSerializer, optionOrdersJson),
    lastAcceptedSequence = lastAcceptedSequence,
  )

  private fun StudentSession.toEntity() = StudentSessionEntity(
    sessionId = sessionId,
    examId = examId,
    studentId = studentId,
    tokenHashHex = tokenHashHex,
    tokenExpiresAtMs = tokenExpiresAtMs,
    createdAtMs = createdAtMs,
    lastHeartbeatAtMs = lastHeartbeatAtMs,
    identityConfirmed = identityConfirmed,
    revokedAtMs = revokedAtMs,
    revocationReason = revocationReason?.name,
    questionOrderJson = CanonicalJson.wireJson.encodeToString(stringListSerializer, questionOrder),
    optionOrdersJson = CanonicalJson.wireJson.encodeToString(optionOrdersSerializer, optionOrders),
    lastAcceptedSequence = lastAcceptedSequence,
  )

  private fun AnswerEventEntity.toDomain() = CommittedAnswerEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    questionId = questionId,
    sequenceNumber = sequenceNumber,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    schemaVersion = schemaVersion,
    payload = CanonicalJson.wireJson.decodeFromString(AnswerPayload.serializer(), payloadJson),
    status = AnswerAckStatus.valueOf(status),
    rejectionReason = rejectionReason,
  )

  private fun CommittedAnswerEvent.toEntity(payloadJson: String) = AnswerEventEntity(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    questionId = questionId,
    sequenceNumber = sequenceNumber,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    schemaVersion = schemaVersion,
    payloadJson = payloadJson,
    status = status.name,
    rejectionReason = rejectionReason,
  )

  private fun SubmissionEntity.toDomain() = SubmissionRecord(
    submissionId = submissionId,
    receiptId = receiptId,
    examId = examId,
    studentId = studentId,
    sessionId = sessionId,
    idempotencyKey = idempotencyKey,
    serverTimestampMs = serverTimestampMs,
    answersSha256Hex = answersSha256Hex,
    serverFinalized = serverFinalized,
    receipt = CanonicalJson.wireJson.decodeFromString(Receipt.serializer(), receiptJson),
  )

  private fun SubmissionRecord.toEntity() = SubmissionEntity(
    examId = examId,
    studentId = studentId,
    submissionId = submissionId,
    receiptId = receiptId,
    sessionId = sessionId,
    idempotencyKey = idempotencyKey,
    serverTimestampMs = serverTimestampMs,
    answersSha256Hex = answersSha256Hex,
    serverFinalized = serverFinalized,
    receiptJson = CanonicalJson.wireJson.encodeToString(Receipt.serializer(), receipt),
  )

  private fun AuditEntryEntity.toDomain() = AuditEntry(
    index = entryIndex,
    timestampMs = timestampMs,
    eventType = eventType,
    actorType = actorType,
    actorId = actorId,
    summary = summary,
    previousHashHex = previousHashHex,
    entryHashHex = entryHashHex,
  )

  private fun TeacherAlertEntity.toDomain() = TeacherAlert(
    alertId = alertId,
    type = TeacherAlertType.valueOf(type),
    studentId = studentId,
    sessionId = sessionId,
    message = message,
    createdAtMs = createdAtMs,
    resolved = resolved,
  )

  private fun TeacherAlert.toEntity() = TeacherAlertEntity(
    alertId = alertId,
    type = type.name,
    studentId = studentId,
    sessionId = sessionId,
    message = message,
    createdAtMs = createdAtMs,
    resolved = resolved,
  )

  private fun LifecycleEventEntity.toDomain() = RecordedLifecycleEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    type = LifecycleEventType.valueOf(type),
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    durationMs = durationMs,
  )

  private fun RecordedLifecycleEvent.toEntity() = LifecycleEventEntity(
    sessionId = sessionId,
    eventId = eventId,
    examId = examId,
    studentId = studentId,
    type = type.name,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    durationMs = durationMs,
  )

  private fun AdminTokenEntity.toDomain() = AdminTokenRecord(
    tokenHashHex = tokenHashHex,
    adminId = adminId,
    expiresAtMs = expiresAtMs,
    revoked = revoked,
  )

  private fun TeacherMessageEntity.toDomain() = TeacherMessageRecord(
    messageSeq = messageSeq,
    examId = examId,
    targetType = MessageTargetType.valueOf(targetType),
    targetSection = targetSection,
    targetStudentId = targetStudentId,
    text = text,
    severity = MessageSeverity.valueOf(severity),
    sentAtMs = sentAtMs,
  )

  private fun TeacherMessageRecord.toEntity() = TeacherMessageEntity(
    messageSeq = messageSeq,
    examId = examId,
    targetType = targetType.name,
    targetSection = targetSection,
    targetStudentId = targetStudentId,
    text = text,
    severity = severity.name,
    sentAtMs = sentAtMs,
  )

  private fun HelpRequestEntity.toDomain() = HelpRequestRecord(
    requestId = requestId,
    studentId = studentId,
    examId = examId,
    kind = HelpRequestKind.valueOf(kind),
    status = HelpRequestStatus.valueOf(status),
    createdAtMs = createdAtMs,
    resolvedAtMs = resolvedAtMs,
  )

  private fun HelpRequestRecord.toEntity() = HelpRequestEntity(
    requestId = requestId,
    studentId = studentId,
    examId = examId,
    kind = kind.name,
    status = status.name,
    createdAtMs = createdAtMs,
    resolvedAtMs = resolvedAtMs,
  )
}

