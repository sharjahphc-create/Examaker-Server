package com.exammaker.engine.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HelloResponse(
  val apiVersion: Int,
  val minClientApiVersion: Int,
  val serverName: String? = null,
)

@Serializable
data class LoginRequest(
  val joinCode: String,
  val studentId: String,
  val pin: String,
  val clientApiVersion: Int,
  val appVersion: String? = null,
)

@Serializable
data class StudentSummary(
  val studentId: String,
  val displayName: String,
)

@Serializable
data class ExamSummary(
  val examId: String,
  val title: String,
)

@Serializable
data class LoginResponse(
  val sessionId: String,
  val sessionToken: String,
  val tokenExpiresAtMs: Long,
  val student: StudentSummary,
  val exam: ExamSummary,
  val serverTimeMs: Long,
  val identityConfirmed: Boolean,
  val receiptPublicKey: String,
)

@Serializable
enum class ExamStatus {
  NOT_STARTED,
  ACTIVE,
  PAUSED,
  ENDED,
}

@Serializable
data class AcceptedAnswer(
  val questionId: String,
  val payload: AnswerPayload,
  val updatedAtMs: Long,
)

@Serializable
data class SessionState(
  val sessionId: String,
  val identityConfirmed: Boolean,
  val examStatus: ExamStatus,
  val serverTimeMs: Long,
  val studentDeadlineMs: Long? = null,
  val lastAcceptedSequence: Int,
  val acceptedAnswers: List<AcceptedAnswer> = emptyList(),
  val submission: SubmissionResult? = null,
)

@Serializable
enum class QuestionType {
  SINGLE_CHOICE,
  MULTIPLE_SELECT,
  TRUE_FALSE,
  SHORT_ANSWER,
}

@Serializable
data class OptionPayload(
  val optionId: String,
  val text: String,
  val assetId: String? = null,
)

@Serializable
data class QuestionPayload(
  val questionId: String,
  val type: QuestionType,
  val prompt: String,
  val points: Double? = null,
  val assetIds: List<String>? = null,
  val options: List<OptionPayload>? = null,
)

@Serializable
data class ExamPayload(
  val examId: String,
  val title: String,
  val schemaVersion: Int,
  val instructions: String? = null,
  val questions: List<QuestionPayload>,
)

@Serializable
sealed class AnswerPayload {
  abstract val cleared: Boolean?
}

@Serializable
@SerialName("SINGLE_CHOICE")
data class SingleChoicePayload(
  val selected: String? = null,
  override val cleared: Boolean? = null,
) : AnswerPayload()

@Serializable
@SerialName("MULTIPLE_SELECT")
data class MultipleSelectPayload(
  val selected: List<String>? = null,
  override val cleared: Boolean? = null,
) : AnswerPayload()

@Serializable
@SerialName("TRUE_FALSE")
data class TrueFalsePayload(
  val value: Boolean? = null,
  override val cleared: Boolean? = null,
) : AnswerPayload()

@Serializable
@SerialName("SHORT_ANSWER")
data class ShortAnswerPayload(
  val text: String? = null,
  override val cleared: Boolean? = null,
) : AnswerPayload()

@Serializable
data class AnswerEvent(
  val eventId: String,
  val examId: String,
  val sessionId: String,
  val questionId: String,
  val sequenceNumber: Int,
  val clientTimestampMs: Long,
  val schemaVersion: Int,
  val payload: AnswerPayload,
)

@Serializable
data class AnswerBatchRequest(
  val events: List<AnswerEvent>,
)

@Serializable
enum class AnswerAckStatus {
  ACCEPTED,
  DUPLICATE,
  SEQUENCE_GAP,
  REJECTED,
  LATE_REJECTED,
}

@Serializable
data class AnswerAck(
  val eventId: String,
  val status: AnswerAckStatus,
  val originalStatus: AnswerAckStatus? = null,
  val expectedSequence: Int? = null,
  val reason: String? = null,
)

@Serializable
data class AnswerBatchResponse(
  val acks: List<AnswerAck>,
  val lastAcceptedSequence: Int,
  val serverTimeMs: Long,
)

@Serializable
data class HeartbeatRequest(
  val sessionId: String,
  val lastKnownSequence: Int,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class HeartbeatResponse(
  val serverTimeMs: Long,
  val examStatus: ExamStatus,
  val studentDeadlineMs: Long? = null,
  @EncodeDefault(EncodeDefault.Mode.ALWAYS)
  val latestMessageSeq: Int = 0,
  @EncodeDefault(EncodeDefault.Mode.ALWAYS)
  val helpRequestOpen: Boolean = false,
)

@Serializable
data class SubmissionRequest(
  val sessionId: String,
  val idempotencyKey: String,
)

@Serializable
enum class SubmissionState {
  NOT_SUBMITTED,
  SUBMITTED,
}

@Serializable
data class Receipt(
  val receiptVersion: String = RECEIPT_VERSION,
  val receiptId: String,
  val examId: String,
  val studentId: String,
  val submissionId: String,
  val serverTimestampMs: Long,
  val answersSha256Hex: String,
  val serverFinalized: Boolean,
  val signatureAlgorithm: String = SIGNATURE_ALGORITHM,
  val signature: String,
) {
  companion object {
    const val RECEIPT_VERSION = "exammaker-receipt-v1"
    const val SIGNATURE_ALGORITHM = "Ed25519"
  }
}

@Serializable
data class SubmissionResult(
  val state: SubmissionState,
  val receipt: Receipt? = null,
)

@Serializable
enum class LifecycleEventType {
  APP_BACKGROUNDED,
  APP_FOREGROUNDED,
  SCREEN_PROTECTION_UNAVAILABLE,
  LOW_BATTERY,
  LOW_STORAGE,
}

@Serializable
data class LifecycleEvent(
  val eventId: String,
  val type: LifecycleEventType,
  val clientTimestampMs: Long,
  val durationMs: Long? = null,
)

@Serializable
data class LifecycleBatchRequest(
  val events: List<LifecycleEvent>,
)

@Serializable
data class StudentMessageItem(
  val messageSeq: Int,
  val text: String,
  val severity: MessageSeverity,
  val sentAtMs: Long,
)

@Serializable
data class StudentMessagesResponse(
  val messages: List<StudentMessageItem>,
  val latestMessageSeq: Int,
  val hasMore: Boolean,
)

@Serializable
data class HelpRequestCreateRequest(
  val requestId: String,
  val kind: HelpRequestKind,
)

@Serializable
data class StudentHelpRequestResponse(
  val requestId: String,
  val kind: HelpRequestKind,
  val status: HelpRequestStatus,
  val createdAtMs: Long,
  val resolvedAtMs: Long? = null,
)

@Serializable
enum class ErrorCode {
  INVALID_CREDENTIALS,
  FORBIDDEN,
  ACCOUNT_LOCKED,
  SESSION_EXISTS,
  RATE_LIMITED,
  SESSION_EXPIRED,
  SESSION_REVOKED,
  IDENTITY_NOT_CONFIRMED,
  EXAM_NOT_STARTED,
  EXAM_PAUSED,
  EXAM_ENDED,
  SEQUENCE_GAP,
  PAYLOAD_TOO_LARGE,
  VALIDATION_FAILED,
  UNSUPPORTED_CLIENT_VERSION,
  NOT_FOUND,
  INTERNAL,
}

@Serializable
data class ErrorResponse(
  val code: ErrorCode,
  val message: String,
  val retryable: Boolean,
  val retryAfterMs: Long? = null,
  val details: Map<String, String>? = null,
)
