package com.exammaker.engine.model

import kotlinx.serialization.Serializable

/**
 * Server-only answer key. NEVER serialized to any student endpoint before authorized release.
 */
sealed class AnswerKey {
  data class SingleChoice(val correctOptionId: String) : AnswerKey()
  data class MultipleSelect(val correctOptionIds: Set<String>) : AnswerKey()
  data class TrueFalse(val correctValue: Boolean) : AnswerKey()
  data class ShortAnswer(val acceptedAnswers: Set<String>) : AnswerKey()
}

@Serializable
enum class RegradeAction {
  UPDATE_ANSWER_KEY,
  VOID_QUESTION,
  UNVOID_QUESTION,
  UPDATE_POINTS,
}

@Serializable
data class RegradeRecord(
  val version: Int,
  val timestampMs: Long,
  val adminId: String,
  val questionId: String,
  val action: RegradeAction,
  val reason: String,
)

data class ServerOption(
  val optionId: String,
  val text: String,
  val assetId: String? = null,
)

data class ServerQuestion(
  val questionId: String,
  val type: QuestionType,
  val prompt: String,
  val points: Double? = null,
  val assetIds: List<String>? = null,
  val options: List<ServerOption>? = null,
  val answerKey: AnswerKey? = null,
  val voided: Boolean = false,
)

data class ExamAsset(
  val assetId: String,
  val contentType: String,
  val bytes: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is ExamAsset) return false
    return assetId == other.assetId && contentType == other.contentType && bytes.contentEquals(other.bytes)
  }

  override fun hashCode(): Int {
    var result = assetId.hashCode()
    result = 31 * result + contentType.hashCode()
    result = 31 * result + bytes.contentHashCode()
    return result
  }
}

data class ExamDefinition(
  val examId: String,
  val title: String,
  val joinCode: String,
  val schemaVersion: Int = 1,
  val instructions: String? = null,
  val defaultDurationMs: Long,
  val shuffleQuestions: Boolean = false,
  val shuffleOptions: Boolean = false,
  val questions: List<ServerQuestion>,
  val assets: Map<String, ExamAsset> = emptyMap(),
  val sectionName: String? = null,
  val isPracticeMode: Boolean = false,
  val parentExamId: String? = null,
  val regradeVersion: Int = 0,
  val regradeHistory: List<RegradeRecord> = emptyList(),
)

data class ExamRuntimeState(
  val status: ExamStatus = ExamStatus.NOT_STARTED,
  val startedAtMs: Long? = null,
  val baseDeadlineMs: Long? = null,
  val pausedAtMs: Long? = null,
  val totalPausedMs: Long = 0L,
  val endedAtMs: Long? = null,
)

data class RosterEntry(
  val studentId: String,
  val displayName: String,
  val pinHashHex: String,
  val pinSaltHex: String,
  val extraTimeMs: Long = 0L,
  val lockedByNotMe: Boolean = false,
  val failedLoginAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val replacementApproved: Boolean = false,
  val section: String = "",
)

data class StudentSession(
  val sessionId: String,
  val examId: String,
  val studentId: String,
  val tokenHashHex: String,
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

data class CommittedAnswerEvent(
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
  val status: AnswerAckStatus = AnswerAckStatus.ACCEPTED,
  val rejectionReason: String? = null,
)

data class SubmissionRecord(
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

enum class TeacherAlertType {
  NOT_ME_REPORTED,
  ACCOUNT_LOCKED,
  LIFECYCLE_EVENT,
  HELP_REQUEST,
}

data class TeacherAlert(
  val alertId: String,
  val type: TeacherAlertType,
  val studentId: String,
  val sessionId: String? = null,
  val message: String,
  val createdAtMs: Long,
  val resolved: Boolean = false,
)

@Serializable
enum class MessageTargetType {
  ALL,
  SECTION,
  STUDENT,
}

@Serializable
enum class MessageSeverity {
  INFO,
  WARNING,
}

data class TeacherMessageRecord(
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
enum class HelpRequestKind {
  NEED_HELP,
  TECHNICAL_PROBLEM,
}

@Serializable
enum class HelpRequestStatus {
  OPEN,
  RESOLVED,
}

data class HelpRequestRecord(
  val requestId: String,
  val studentId: String,
  val examId: String,
  val kind: HelpRequestKind,
  val status: HelpRequestStatus,
  val createdAtMs: Long,
  val resolvedAtMs: Long? = null,
)

data class RecordedLifecycleEvent(
  val eventId: String,
  val examId: String,
  val sessionId: String,
  val studentId: String,
  val type: LifecycleEventType,
  val clientTimestampMs: Long,
  val serverTimestampMs: Long,
  val durationMs: Long? = null,
)

data class AuditEntry(
  val index: Long,
  val timestampMs: Long,
  val eventType: String,
  val actorType: String,
  val actorId: String?,
  val summary: String,
  val previousHashHex: String,
  val entryHashHex: String,
)

data class AuditChainVerificationResult(
  val valid: Boolean,
  val checkedEntries: Int,
  val brokenAtIndex: Long? = null,
  val reason: String? = null,
)

enum class TokenType {
  STUDENT,
  TEACHER_ADMIN,
}

data class AdminTokenRecord(
  val tokenHashHex: String,
  val adminId: String,
  val expiresAtMs: Long,
  val revoked: Boolean = false,
)

data class AdminPasswordRecord(
  val adminId: String = "teacher_1",
  val passwordSaltHex: String,
  val passwordHashHex: String,
  val failedAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val updatedAtMs: Long,
  val kdfAlgorithm: String = DEFAULT_KDF_ALGORITHM,
  val kdfIterations: Int = LEGACY_KDF_ITERATIONS,
) {
  companion object {
    const val DEFAULT_KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
    const val LEGACY_KDF_ITERATIONS = 20_000
  }
}

data class AdminLoginResult(
  val adminToken: String,
  val adminId: String,
  val expiresAtMs: Long,
)

enum class RosterStudentStatus {
  NOT_LOGGED_IN,
  LOGGED_IN,
  SUBMITTED,
  SERVER_FINALIZED,
}

data class RosterStudentStatusEntry(
  val studentId: String,
  val displayName: String,
  val status: RosterStudentStatus,
)
