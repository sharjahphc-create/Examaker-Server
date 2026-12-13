package com.exammaker.engine.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Models for WSS `/v1/live` defined in `api/openapi.yaml` (`x-websocket`).
 *
 * TODO(Milestone S3): Implement WSS `/v1/live` over TLS in the server host layer:
 *  - Authenticate the WebSocket upgrade via `Authorization: Bearer <sessionToken>` header
 *    (never in URL or query string).
 *  - Push [LiveServerMessage.ExamStatusChanged], [LiveServerMessage.TimeSync], and
 *    [LiveServerMessage.SessionRevoked] to connected students.
 *  - REST (`GET /v1/session/state` and `POST /v1/heartbeat`) remains the source of truth.
 */
@Serializable
enum class SessionRevocationReason {
  TEACHER_RESET,
  REPLACED,
  EXAM_ENDED,
  NOT_ME,
}

@Serializable
sealed class LiveServerMessage {
  @Serializable
  @SerialName("exam.status")
  data class ExamStatusChanged(
    val status: ExamStatus,
    val studentDeadlineMs: Long?,
    val serverTimeMs: Long,
  ) : LiveServerMessage()

  @Serializable
  @SerialName("time.sync")
  data class TimeSync(
    val serverTimeMs: Long,
  ) : LiveServerMessage()

  @Serializable
  @SerialName("session.revoked")
  data class SessionRevoked(
    val reason: SessionRevocationReason,
  ) : LiveServerMessage()

  @Serializable
  @SerialName("teacher.message")
  data class TeacherMessage(
    val messageSeq: Int,
    val text: String,
    val severity: MessageSeverity,
    val sentAtMs: Long,
  ) : LiveServerMessage()
}
