package com.exammaker.engine.backup

import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.AnswerPayload
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.AuditEntry
import com.exammaker.engine.model.CommittedAnswerEvent
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.LifecycleEventType
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.Receipt
import com.exammaker.engine.model.RecordedLifecycleEvent
import com.exammaker.engine.model.RegradeRecord
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionRevocationReason
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherAlertType
import com.exammaker.engine.model.TeacherMessageRecord
import java.util.Base64
import kotlinx.serialization.Serializable

class BackupCryptoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class BackupStateException(message: String) : RuntimeException(message)

/**
 * Sentinel value placed in restored roster/session hash fields.
 * Backups strictly omit PIN hashes, salts, session token hashes, admin credentials,
 * and private keys (handover Section 4.3). Because this sentinel is not valid hex
 * and never matches any SHA-256 / PBKDF2 output, restored records cannot be logged into
 * until the teacher explicitly resets or re-imports credentials.
 */
const val SCRUBBED_CREDENTIAL_SENTINEL = "SCRUBBED_BACKUP_NO_SECRET"

@Serializable
data class BackupEnvelope(
  val format: String = BACKUP_FORMAT_V1,
  val kdf: String = "PBKDF2WithHmacSHA256",
  val kdfIterations: Int,
  val saltHex: String,
  val ivHex: String,
  val cipher: String = "AES/GCM/NoPadding",
  val ciphertextBase64: String,
  val ciphertextSha256Hex: String,
) {
  companion object {
    const val BACKUP_FORMAT_V1 = "exammaker-backup-v1"
  }
}

@Serializable
internal data class BackupSignedContainer(
  val payloadSha256Hex: String,
  val payload: BackupBundlePayload,
)

@Serializable
data class BackupBundlePayload(
  val backupSchemaVersion: Int = 1,
  val exportedAtMs: Long,
  val reason: String,
  val examDefinition: BackupExamDefinition? = null,
  val runtimeState: BackupExamRuntimeState,
  val roster: List<BackupSanitizedRosterEntry>,
  val sessions: List<BackupSanitizedSession>,
  val answerEvents: List<BackupAnswerEvent>,
  val acceptedAnswers: List<BackupAcceptedAnswer>,
  val submissions: List<BackupSubmissionRecord>,
  val auditEntries: List<BackupAuditEntry>,
  val teacherAlerts: List<BackupTeacherAlert>,
  val lifecycleEvents: List<BackupLifecycleEvent>,
  val teacherMessages: List<BackupTeacherMessage> = emptyList(),
  val helpRequests: List<BackupHelpRequest> = emptyList(),
) {
  companion object {
    const val CURRENT_SCHEMA_VERSION = 2
    val SUPPORTED_SCHEMA_VERSIONS: IntRange = 1..CURRENT_SCHEMA_VERSION
  }
}

@Serializable
data class BackupAnswerKey(
  val kind: String,
  val singleOptionId: String? = null,
  val multipleOptionIds: List<String>? = null,
  val trueFalseValue: Boolean? = null,
  val shortAnswers: List<String>? = null,
)

@Serializable
data class BackupServerOption(
  val optionId: String,
  val text: String,
  val assetId: String? = null,
)

@Serializable
data class BackupServerQuestion(
  val questionId: String,
  val type: QuestionType,
  val prompt: String,
  val points: Double? = null,
  val assetIds: List<String>? = null,
  val options: List<BackupServerOption>? = null,
  val answerKey: BackupAnswerKey? = null,
  val voided: Boolean = false,
)

@Serializable
data class BackupExamAsset(
  val assetId: String,
  val contentType: String,
  val bytesBase64: String,
)

@Serializable
data class BackupExamDefinition(
  val examId: String,
  val title: String,
  val joinCode: String,
  val schemaVersion: Int = 1,
  val instructions: String? = null,
  val defaultDurationMs: Long,
  val shuffleQuestions: Boolean = false,
  val shuffleOptions: Boolean = false,
  val questions: List<BackupServerQuestion>,
  val assets: List<BackupExamAsset> = emptyList(),
  val sectionName: String? = null,
  val isPracticeMode: Boolean = false,
  val parentExamId: String? = null,
  val regradeVersion: Int = 0,
  val regradeHistory: List<RegradeRecord> = emptyList(),
)

@Serializable
data class BackupExamRuntimeState(
  val status: ExamStatus,
  val startedAtMs: Long? = null,
  val baseDeadlineMs: Long? = null,
  val pausedAtMs: Long? = null,
  val totalPausedMs: Long = 0L,
  val endedAtMs: Long? = null,
)

/**
 * Intentionally omits `pinHashHex` and `pinSaltHex` so no PIN material ever enters backups.
 */
@Serializable
data class BackupSanitizedRosterEntry(
  val studentId: String,
  val displayName: String,
  val extraTimeMs: Long = 0L,
  val lockedByNotMe: Boolean = false,
  val failedLoginAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val replacementApproved: Boolean = false,
  val section: String = "",
)

/**
 * Intentionally omits `tokenHashHex` so no session token material ever enters backups.
 */
@Serializable
data class BackupSanitizedSession(
  val sessionId: String,
  val examId: String,
  val studentId: String,
  val tokenExpiresAtMs: Long,
  val createdAtMs: Long,
  val lastHeartbeatAtMs: Long,
  val identityConfirmed: Boolean,
  val revokedAtMs: Long? = null,
  val revocationReason: SessionRevocationReason? = null,
  val questionOrder: List<String>,
  val optionOrders: Map<String, List<String>>,
  val lastAcceptedSequence: Int = 0,
)

@Serializable
data class BackupAnswerEvent(
  val eventId: String,
  val examId: String,
  val sessionId: String,
  val studentId: String,
  val questionId: String,
  val sequenceNumber: Int,
  val clientTimestampMs: Long,
  val serverTimestampMs: Long,
  val schemaVersion: Int,
  val payload: AnswerPayload,
  val status: AnswerAckStatus,
  val rejectionReason: String? = null,
)

@Serializable
data class BackupAcceptedAnswer(
  val examId: String,
  val studentId: String,
  val questionId: String,
  val payload: AnswerPayload,
  val updatedAtMs: Long,
)

@Serializable
data class BackupSubmissionRecord(
  val submissionId: String,
  val receiptId: String,
  val examId: String,
  val studentId: String,
  val sessionId: String,
  val idempotencyKey: String,
  val serverTimestampMs: Long,
  val answersSha256Hex: String,
  val serverFinalized: Boolean,
  val receipt: Receipt,
)

@Serializable
data class BackupAuditEntry(
  val index: Long,
  val timestampMs: Long,
  val eventType: String,
  val actorType: String,
  val actorId: String? = null,
  val summary: String,
  val previousHashHex: String,
  val entryHashHex: String,
)

@Serializable
data class BackupTeacherAlert(
  val alertId: String,
  val type: TeacherAlertType,
  val studentId: String,
  val sessionId: String? = null,
  val message: String,
  val createdAtMs: Long,
  val resolved: Boolean = false,
)

@Serializable
data class BackupLifecycleEvent(
  val eventId: String,
  val examId: String,
  val sessionId: String,
  val studentId: String,
  val type: LifecycleEventType,
  val clientTimestampMs: Long,
  val serverTimestampMs: Long,
  val durationMs: Long? = null,
)

@Serializable
data class BackupTeacherMessage(
  val messageSeq: Int,
  val examId: String,
  val targetType: MessageTargetType,
  val targetSection: String? = null,
  val targetStudentId: String? = null,
  val text: String,
  val severity: MessageSeverity,
  val sentAtMs: Long,
)

@Serializable
data class BackupHelpRequest(
  val requestId: String,
  val studentId: String,
  val examId: String,
  val kind: HelpRequestKind,
  val status: HelpRequestStatus,
  val createdAtMs: Long,
  val resolvedAtMs: Long? = null,
)

data class BackupExportResult(
  val encryptedBytes: ByteArray,
  val payloadSha256Hex: String,
  val exportedAtMs: Long,
  val examId: String?,
  val rosterCount: Int,
  val sessionCount: Int,
  val answerEventCount: Int,
  val submissionCount: Int,
  val auditEntryCount: Int,
)

data class BackupRestoreResult(
  val examId: String?,
  val examTitle: String?,
  val examStatus: ExamStatus,
  val rosterCount: Int,
  val sessionCount: Int,
  val answerEventCount: Int,
  val submissionCount: Int,
  val auditEntryCount: Int,
  val auditChainResult: AuditChainVerificationResult,
  val payloadSha256Hex: String,
)

data class RecoveryReport(
  val cleanShutdown: Boolean,
  val sqliteIntegrityOk: Boolean,
  val sqliteIntegrityDetail: String,
  val foreignKeyCheckOk: Boolean,
  val auditChainResult: AuditChainVerificationResult,
  val examId: String?,
  val examTitle: String?,
  val examStatus: ExamStatus,
  val rosterCount: Int,
  val sessionCount: Int,
  val answerEventCount: Int,
  val submissionCount: Int,
  val auditEntryCount: Int,
  val recoveredAtMs: Long,
  val issues: List<String>,
) {
  val isHealthy: Boolean
    get() = sqliteIntegrityOk && foreignKeyCheckOk && auditChainResult.valid && issues.isEmpty()
}

object BackupMappers {
  fun AnswerKey.toBackup(): BackupAnswerKey = when (this) {
    is AnswerKey.SingleChoice -> BackupAnswerKey(kind = "SINGLE_CHOICE", singleOptionId = correctOptionId)
    is AnswerKey.MultipleSelect -> BackupAnswerKey(
      kind = "MULTIPLE_SELECT",
      multipleOptionIds = correctOptionIds.sorted(),
    )
    is AnswerKey.TrueFalse -> BackupAnswerKey(kind = "TRUE_FALSE", trueFalseValue = correctValue)
    is AnswerKey.ShortAnswer -> BackupAnswerKey(
      kind = "SHORT_ANSWER",
      shortAnswers = acceptedAnswers.sorted(),
    )
  }

  fun BackupAnswerKey.toDomain(): AnswerKey = when (kind) {
    "SINGLE_CHOICE" -> AnswerKey.SingleChoice(
      requireNotNull(singleOptionId) { "Missing singleOptionId" },
    )
    "MULTIPLE_SELECT" -> AnswerKey.MultipleSelect(multipleOptionIds.orEmpty().toSet())
    "TRUE_FALSE" -> AnswerKey.TrueFalse(
      requireNotNull(trueFalseValue) { "Missing trueFalseValue" },
    )
    "SHORT_ANSWER" -> AnswerKey.ShortAnswer(shortAnswers.orEmpty().toSet())
    else -> throw BackupCryptoException("Unknown backup answer key kind: $kind")
  }

  fun ExamDefinition.toBackup(): BackupExamDefinition = BackupExamDefinition(
    examId = examId,
    title = title,
    joinCode = joinCode,
    schemaVersion = schemaVersion,
    instructions = instructions,
    defaultDurationMs = defaultDurationMs,
    shuffleQuestions = shuffleQuestions,
    shuffleOptions = shuffleOptions,
    questions = questions.map { q ->
      BackupServerQuestion(
        questionId = q.questionId,
        type = q.type,
        prompt = q.prompt,
        points = q.points,
        assetIds = q.assetIds,
        options = q.options?.map { o -> BackupServerOption(o.optionId, o.text, o.assetId) },
        answerKey = q.answerKey?.toBackup(),
        voided = q.voided,
      )
    },
    assets = assets.values.sortedBy { it.assetId }.map { a ->
      BackupExamAsset(
        assetId = a.assetId,
        contentType = a.contentType,
        bytesBase64 = Base64.getEncoder().encodeToString(a.bytes),
      )
    },
    sectionName = sectionName,
    isPracticeMode = isPracticeMode,
    parentExamId = parentExamId,
    regradeVersion = regradeVersion,
    regradeHistory = regradeHistory,
  )

  fun BackupExamDefinition.toDomain(): ExamDefinition = ExamDefinition(
    examId = examId,
    title = title,
    joinCode = joinCode,
    schemaVersion = schemaVersion,
    instructions = instructions,
    defaultDurationMs = defaultDurationMs,
    shuffleQuestions = shuffleQuestions,
    shuffleOptions = shuffleOptions,
    questions = questions.map { q ->
      ServerQuestion(
        questionId = q.questionId,
        type = q.type,
        prompt = q.prompt,
        points = q.points,
        assetIds = q.assetIds,
        options = q.options?.map { o -> ServerOption(o.optionId, o.text, o.assetId) },
        answerKey = q.answerKey?.toDomain(),
        voided = q.voided,
      )
    },
    assets = assets.associate { a ->
      a.assetId to ExamAsset(
        assetId = a.assetId,
        contentType = a.contentType,
        bytes = Base64.getDecoder().decode(a.bytesBase64),
      )
    },
    sectionName = sectionName,
    isPracticeMode = isPracticeMode,
    parentExamId = parentExamId,
    regradeVersion = regradeVersion,
    regradeHistory = regradeHistory,
  )

  fun ExamRuntimeState.toBackup(): BackupExamRuntimeState = BackupExamRuntimeState(
    status = status,
    startedAtMs = startedAtMs,
    baseDeadlineMs = baseDeadlineMs,
    pausedAtMs = pausedAtMs,
    totalPausedMs = totalPausedMs,
    endedAtMs = endedAtMs,
  )

  fun BackupExamRuntimeState.toDomain(): ExamRuntimeState = ExamRuntimeState(
    status = status,
    startedAtMs = startedAtMs,
    baseDeadlineMs = baseDeadlineMs,
    pausedAtMs = pausedAtMs,
    totalPausedMs = totalPausedMs,
    endedAtMs = endedAtMs,
  )

  fun RosterEntry.toBackup(): BackupSanitizedRosterEntry = BackupSanitizedRosterEntry(
    studentId = studentId,
    displayName = displayName,
    extraTimeMs = extraTimeMs,
    lockedByNotMe = lockedByNotMe,
    failedLoginAttempts = failedLoginAttempts,
    lockoutUntilMs = lockoutUntilMs,
    replacementApproved = replacementApproved,
    section = section,
  )

  fun BackupSanitizedRosterEntry.toDomain(): RosterEntry = RosterEntry(
    studentId = studentId,
    displayName = displayName,
    pinHashHex = SCRUBBED_CREDENTIAL_SENTINEL,
    pinSaltHex = SCRUBBED_CREDENTIAL_SENTINEL,
    extraTimeMs = extraTimeMs,
    lockedByNotMe = lockedByNotMe,
    failedLoginAttempts = failedLoginAttempts,
    lockoutUntilMs = lockoutUntilMs,
    replacementApproved = replacementApproved,
    section = section,
  )

  fun StudentSession.toBackup(): BackupSanitizedSession = BackupSanitizedSession(
    sessionId = sessionId,
    examId = examId,
    studentId = studentId,
    tokenExpiresAtMs = tokenExpiresAtMs,
    createdAtMs = createdAtMs,
    lastHeartbeatAtMs = lastHeartbeatAtMs,
    identityConfirmed = identityConfirmed,
    revokedAtMs = revokedAtMs,
    revocationReason = revocationReason,
    questionOrder = questionOrder,
    optionOrders = optionOrders,
    lastAcceptedSequence = lastAcceptedSequence,
  )

  fun BackupSanitizedSession.toDomain(): StudentSession = StudentSession(
    sessionId = sessionId,
    examId = examId,
    studentId = studentId,
    tokenHashHex = "${SCRUBBED_CREDENTIAL_SENTINEL}_$sessionId",
    tokenExpiresAtMs = tokenExpiresAtMs,
    createdAtMs = createdAtMs,
    lastHeartbeatAtMs = lastHeartbeatAtMs,
    identityConfirmed = identityConfirmed,
    revokedAtMs = revokedAtMs,
    revocationReason = revocationReason,
    questionOrder = questionOrder,
    optionOrders = optionOrders,
    lastAcceptedSequence = lastAcceptedSequence,
  )

  fun CommittedAnswerEvent.toBackup(): BackupAnswerEvent = BackupAnswerEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    questionId = questionId,
    sequenceNumber = sequenceNumber,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    schemaVersion = schemaVersion,
    payload = payload,
    status = status,
    rejectionReason = rejectionReason,
  )

  fun BackupAnswerEvent.toDomain(): CommittedAnswerEvent = CommittedAnswerEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    questionId = questionId,
    sequenceNumber = sequenceNumber,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    schemaVersion = schemaVersion,
    payload = payload,
    status = status,
    rejectionReason = rejectionReason,
  )

  fun SubmissionRecord.toBackup(): BackupSubmissionRecord = BackupSubmissionRecord(
    submissionId = submissionId,
    receiptId = receiptId,
    examId = examId,
    studentId = studentId,
    sessionId = sessionId,
    idempotencyKey = idempotencyKey,
    serverTimestampMs = serverTimestampMs,
    answersSha256Hex = answersSha256Hex,
    serverFinalized = serverFinalized,
    receipt = receipt,
  )

  fun BackupSubmissionRecord.toDomain(): SubmissionRecord = SubmissionRecord(
    submissionId = submissionId,
    receiptId = receiptId,
    examId = examId,
    studentId = studentId,
    sessionId = sessionId,
    idempotencyKey = idempotencyKey,
    serverTimestampMs = serverTimestampMs,
    answersSha256Hex = answersSha256Hex,
    serverFinalized = serverFinalized,
    receipt = receipt,
  )

  fun AuditEntry.toBackup(): BackupAuditEntry = BackupAuditEntry(
    index = index,
    timestampMs = timestampMs,
    eventType = eventType,
    actorType = actorType,
    actorId = actorId,
    summary = summary,
    previousHashHex = previousHashHex,
    entryHashHex = entryHashHex,
  )

  fun BackupAuditEntry.toDomain(): AuditEntry = AuditEntry(
    index = index,
    timestampMs = timestampMs,
    eventType = eventType,
    actorType = actorType,
    actorId = actorId,
    summary = summary,
    previousHashHex = previousHashHex,
    entryHashHex = entryHashHex,
  )

  fun TeacherAlert.toBackup(): BackupTeacherAlert = BackupTeacherAlert(
    alertId = alertId,
    type = type,
    studentId = studentId,
    sessionId = sessionId,
    message = message,
    createdAtMs = createdAtMs,
    resolved = resolved,
  )

  fun BackupTeacherAlert.toDomain(): TeacherAlert = TeacherAlert(
    alertId = alertId,
    type = type,
    studentId = studentId,
    sessionId = sessionId,
    message = message,
    createdAtMs = createdAtMs,
    resolved = resolved,
  )

  fun RecordedLifecycleEvent.toBackup(): BackupLifecycleEvent = BackupLifecycleEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    type = type,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    durationMs = durationMs,
  )

  fun BackupLifecycleEvent.toDomain(): RecordedLifecycleEvent = RecordedLifecycleEvent(
    eventId = eventId,
    examId = examId,
    sessionId = sessionId,
    studentId = studentId,
    type = type,
    clientTimestampMs = clientTimestampMs,
    serverTimestampMs = serverTimestampMs,
    durationMs = durationMs,
  )

  fun TeacherMessageRecord.toBackup(): BackupTeacherMessage = BackupTeacherMessage(
    messageSeq = messageSeq,
    examId = examId,
    targetType = targetType,
    targetSection = targetSection,
    targetStudentId = targetStudentId,
    text = text,
    severity = severity,
    sentAtMs = sentAtMs,
  )

  fun BackupTeacherMessage.toDomain(): TeacherMessageRecord = TeacherMessageRecord(
    messageSeq = messageSeq,
    examId = examId,
    targetType = targetType,
    targetSection = targetSection,
    targetStudentId = targetStudentId,
    text = text,
    severity = severity,
    sentAtMs = sentAtMs,
  )

  fun HelpRequestRecord.toBackup(): BackupHelpRequest = BackupHelpRequest(
    requestId = requestId,
    studentId = studentId,
    examId = examId,
    kind = kind,
    status = status,
    createdAtMs = createdAtMs,
    resolvedAtMs = resolvedAtMs,
  )

  fun BackupHelpRequest.toDomain(): HelpRequestRecord = HelpRequestRecord(
    requestId = requestId,
    studentId = studentId,
    examId = examId,
    kind = kind,
    status = status,
    createdAtMs = createdAtMs,
    resolvedAtMs = resolvedAtMs,
  )
}
