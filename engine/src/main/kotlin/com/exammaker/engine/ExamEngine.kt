package com.exammaker.engine

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminLoginResult
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerAck
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerBatchResponse
import com.exammaker.engine.model.AnswerPayload
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.AuditEntry
import com.exammaker.engine.model.CommittedAnswerEvent
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamPayload
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.ExamSummary
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.HeartbeatResponse
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.HelloResponse
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LiveServerMessage
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.OptionPayload
import com.exammaker.engine.model.QuestionPayload
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RecordedLifecycleEvent
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.RosterStudentStatusEntry
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SessionRevocationReason
import com.exammaker.engine.model.SessionState
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.StudentHelpRequestResponse
import com.exammaker.engine.model.StudentMessageItem
import com.exammaker.engine.model.StudentMessagesResponse
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.StudentSummary
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.SubmissionState
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherAlertType
import com.exammaker.engine.model.TeacherMessageRecord
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.AdminCredentialRepository
import com.exammaker.engine.persistence.AnswerRepository
import com.exammaker.engine.persistence.AuditRepository
import com.exammaker.engine.persistence.ExamRepository
import com.exammaker.engine.persistence.HelpRequestRepository
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.persistence.LifecycleEventRepository
import com.exammaker.engine.persistence.RosterRepository
import com.exammaker.engine.persistence.SessionRepository
import com.exammaker.engine.persistence.SubmissionRepository
import com.exammaker.engine.persistence.TeacherAlertRepository
import com.exammaker.engine.persistence.TeacherMessageRepository
import com.exammaker.engine.persistence.TransactionRunner
import com.exammaker.engine.policy.Clock
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.policy.LateAnswerPolicy
import com.exammaker.engine.policy.RejectAfterDeadlinePolicy
import com.exammaker.engine.policy.SlidingWindowRateLimiter
import com.exammaker.engine.policy.SystemClock
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.ExamGradingEngine
import com.exammaker.engine.teacher.ExamQuestionnaireParser
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.GeneratedStudentPin
import com.exammaker.engine.teacher.HelpRequestList
import com.exammaker.engine.teacher.HelpRequestRow
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.MakeUpExamResult
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import com.exammaker.engine.teacher.QuestionCsvImportResult
import com.exammaker.engine.teacher.QuestionCsvParser
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.ResultsCsvExporter
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.RosterCsvImportResult
import com.exammaker.engine.teacher.RosterCsvParser
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.StudentReviewBuilder
import com.exammaker.engine.teacher.TeacherDashboardBuilder
import com.exammaker.engine.teacher.TeacherMessageCreate
import com.exammaker.engine.teacher.TeacherMessageSent
import com.exammaker.engine.teacher.TeacherSampleExamFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlin.math.ceil

class EngineException(
  val httpStatus: Int,
  val error: ErrorResponse,
  val retryAfterSeconds: Int? = null,
) : RuntimeException(error.message)

sealed class LiveDispatchEvent {
  data class ExamStatusBroadcast(
    val status: ExamStatus,
    val baseDeadlineMs: Long?,
    val serverTimeMs: Long,
  ) : LiveDispatchEvent()

  data class StudentDeadlineUpdated(
    val studentId: String,
    val status: ExamStatus,
    val studentDeadlineMs: Long?,
    val serverTimeMs: Long,
  ) : LiveDispatchEvent()

  data class SessionRevoked(
    val sessionId: String,
    val studentId: String,
    val reason: SessionRevocationReason,
  ) : LiveDispatchEvent()

  data class TeacherMessageBroadcast(
    val record: TeacherMessageRecord,
  ) : LiveDispatchEvent()
}

class ExamEngine(
  private val txRunner: TransactionRunner,
  private val examRepository: ExamRepository,
  private val rosterRepository: RosterRepository,
  private val sessionRepository: SessionRepository,
  private val answerRepository: AnswerRepository,
  private val submissionRepository: SubmissionRepository,
  private val auditRepository: AuditRepository,
  private val teacherAlertRepository: TeacherAlertRepository,
  private val lifecycleEventRepository: LifecycleEventRepository,
  private val adminCredentialRepository: AdminCredentialRepository,
  private val pinHasher: PinHasher,
  private val receiptKeyProvider: ReceiptKeyProvider,
  private val clock: Clock = SystemClock,
  private val lateAnswerPolicy: LateAnswerPolicy = RejectAfterDeadlinePolicy,
  private val config: EngineSecurityConfig = EngineSecurityConfig(),
  private val secureRandom: SecureRandom = SecureRandom(),
  private val onLiveEvent: (LiveDispatchEvent) -> Unit = {},
  private val teacherMessageRepository: TeacherMessageRepository =
    (examRepository as? TeacherMessageRepository) ?: InMemoryExamStore(),
  private val helpRequestRepository: HelpRequestRepository =
    (examRepository as? HelpRequestRepository) ?: InMemoryExamStore(),
  private val adminPasswordHasher: Pbkdf2HmacSha256PinHasher = Pbkdf2HmacSha256PinHasher(
    iterations = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS,
    secureRandom = secureRandom,
  ),
) {
  private val helloRateLimiter =
    SlidingWindowRateLimiter(config.helloMaxPerClientPerMinute, 60_000L)
  private val loginClientRateLimiter =
    SlidingWindowRateLimiter(config.loginMaxPerClientPerMinute, 60_000L)
  private val failedLoginClientLimiter =
    SlidingWindowRateLimiter(config.maxFailedLoginsPerClientPerMinute, 60_000L)
  private val loginStudentRateLimiter =
    SlidingWindowRateLimiter(config.loginMaxPerStudentPerMinute, 60_000L)
  private val answersSessionRateLimiter =
    SlidingWindowRateLimiter(config.answersMaxPerSessionPerMinute, 60_000L)
  private val wsConnectRateLimiter =
    SlidingWindowRateLimiter(config.wsConnectMaxPerClientPerMinute, 60_000L)
  private val adminLoginClientLimiter =
    SlidingWindowRateLimiter(config.adminLoginMaxPerClientPerMinute, 60_000L)
  private val adminFailedClientLimiter =
    SlidingWindowRateLimiter(config.maxFailedLoginsPerClientPerMinute, 60_000L)
  private val teacherMessageRateLimiter =
    SlidingWindowRateLimiter(1, 5_000L)
  private val helpRequestStudentRateLimiter =
    SlidingWindowRateLimiter(1, 30_000L)
  private val lifecycleEventsRateLimiter =
    SlidingWindowRateLimiter(config.lifecycleEventsMaxPerSessionPerMinute, 60_000L)
  private val heartbeatRateLimiter =
    SlidingWindowRateLimiter(config.heartbeatMaxPerSessionPerMinute, 60_000L)
  private val examFetchRateLimiter =
    SlidingWindowRateLimiter(config.examFetchMaxPerSessionPerMinute, 60_000L)
  private val assetFetchRateLimiter =
    SlidingWindowRateLimiter(config.assetFetchMaxPerSessionPerMinute, 60_000L)
  private val submissionRateLimiter =
    SlidingWindowRateLimiter(config.submissionMaxPerSessionPerMinute, 60_000L)
  private val messagesFetchRateLimiter =
    SlidingWindowRateLimiter(config.messagesFetchMaxPerSessionPerMinute, 60_000L)
  private val sessionMutationRateLimiter =
    SlidingWindowRateLimiter(config.sessionMutationMaxPerSessionPerMinute, 60_000L)
  private val adminPasswordChangeRateLimiter =
    SlidingWindowRateLimiter(config.adminPasswordChangeMaxPerAdminPerMinute, 60_000L)
  private val teacherHeavyReadRateLimiter =
    SlidingWindowRateLimiter(config.teacherHeavyReadMaxPerAdminPerMinute, 60_000L)

  fun trackedLoginStudentRateLimitKeyCount(): Int = loginStudentRateLimiter.trackedKeyCount()

  fun currentTimeMs(): Long = clock.nowMs()

  fun receiptPublicKeyBase64Url(): String {
    val runtime = examRepository.getRuntimeState()
    return requireReceiptKeyPair(allowCreate = runtime.status == ExamStatus.NOT_STARTED).publicKeyBase64Url()
  }

  private fun requireReceiptKeyPair(allowCreate: Boolean): Ed25519KeyPair =
    try {
      receiptKeyProvider.getOrCreateKeyPair(allowCreate = allowCreate)
    } catch (e: ReceiptKeyException) {
      throw EngineException(
        httpStatus = 500,
        error = ErrorResponse(
          code = ErrorCode.INTERNAL,
          message = e.message ?: "Receipt signing key unavailable.",
          retryable = false,
        ),
      )
    }

  // -------------------------------------------------------------------------
  // Student API Routes (matching api/openapi.yaml 0.1.0-draft)
  // -------------------------------------------------------------------------

  fun hello(clientKey: String = "default"): HelloResponse {
    val now = clock.nowMs()
    val decision = helloRateLimiter.checkAndConsume(clientKey, now)
    if (!decision.allowed) {
      throw rateLimitedException(decision.retryAfterMs)
    }
    return HelloResponse(
      apiVersion = config.apiVersion,
      minClientApiVersion = config.minClientApiVersion,
      serverName = config.serverName,
    )
  }

  fun login(request: LoginRequest, clientKey: String = "default"): LoginResponse {
    validateLoginRequest(request)

    if (request.clientApiVersion < config.minClientApiVersion) {
      throw EngineException(
        httpStatus = 426,
        error = ErrorResponse(
          code = ErrorCode.UNSUPPORTED_CLIENT_VERSION,
          message = "Please update ExamMaker before joining.",
          retryable = false,
        ),
      )
    }

    val now = clock.nowMs()
    val clientLimit = loginClientRateLimiter.checkAndConsume(clientKey, now)
    if (!clientLimit.allowed) {
      throw rateLimitedException(clientLimit.retryAfterMs)
    }
    val failedClientLimit = failedLoginClientLimiter.checkAllowed(clientKey, now)
    if (!failedClientLimit.allowed) {
      throw rateLimitedException(failedClientLimit.retryAfterMs)
    }

    val exam = examRepository.getExamDefinition()
    val joinCodeMatches = exam != null && constantTimeEquals(request.joinCode, exam.joinCode)
    if (exam == null || !joinCodeMatches) {
      pinHasher.verifyPin(request.pin, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      failedLoginClientLimiter.record(clientKey, now)
      throw invalidCredentialsException()
    }

    val entry = rosterRepository.findByStudentId(request.studentId)
    if (entry == null) {
      pinHasher.verifyPin(request.pin, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      failedLoginClientLimiter.record(clientKey, now)
      throw invalidCredentialsException()
    }

    // Only track verified roster IDs in loginStudentRateLimiter so unknown studentId probes
    // cannot pollute heap buckets (SEC-P2.1-03).
    val studentLimit = loginStudentRateLimiter.checkAndConsume(entry.studentId, now)
    if (!studentLimit.allowed) {
      throw rateLimitedException(studentLimit.retryAfterMs)
    }

    if (entry.lockedByNotMe) {
      pinHasher.verifyPin(request.pin, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      failedLoginClientLimiter.record(clientKey, now)
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.ACCOUNT_LOCKED,
          message = "Please ask your teacher for help.",
          retryable = false,
        ),
      )
    }

    val lockoutUntil = entry.lockoutUntilMs
    if (lockoutUntil != null && now < lockoutUntil) {
      pinHasher.verifyPin(request.pin, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      failedLoginClientLimiter.record(clientKey, now)
      val remainingMs = (lockoutUntil - now).coerceAtLeast(1L)
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.ACCOUNT_LOCKED,
          message = "Too many incorrect attempts. Try again later or ask your teacher.",
          retryable = true,
          retryAfterMs = remainingMs,
        ),
      )
    }

    val pinValid = pinHasher.verifyPin(request.pin, entry.pinSaltHex, entry.pinHashHex)
    if (!pinValid) {
      handleFailedPinAttempt(entry, now, clientKey)
    }

    val (response, replacedSession) = txRunner.runInTransaction {
      val freshEntry = rosterRepository.findByStudentId(request.studentId)
        ?: throw invalidCredentialsException()
      val cleanedEntry = freshEntry.copy(
        failedLoginAttempts = 0,
        lockoutUntilMs = null,
      )

      val existingSession = sessionRepository.findActiveSessionByStudentId(freshEntry.studentId, now)
      var replaced: StudentSession? = null
      if (existingSession != null) {
        if (!freshEntry.replacementApproved) {
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "LOGIN_CONFLICT_SESSION_EXISTS",
            actorType = "STUDENT",
            actorId = freshEntry.studentId,
            summary = "Login blocked because an active session already exists.",
          )
          return@runInTransaction null to null
        }
        val revokedOld = existingSession.copy(
          revokedAtMs = now,
          revocationReason = SessionRevocationReason.REPLACED,
        )
        sessionRepository.saveSession(revokedOld)
        replaced = revokedOld
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = "SESSION_REPLACED",
          actorType = "TEACHER_APPROVED",
          actorId = freshEntry.studentId,
          summary = "Previous session ${existingSession.sessionId} replaced after teacher approval.",
        )
      }

      rosterRepository.upsert(cleanedEntry.copy(replacementApproved = false))

      val rawToken = TokenGenerator.generateRandomToken(secureRandom)
      val tokenHash = TokenGenerator.hashTokenHex(rawToken)
      val sessionId = "ses_${UUID.randomUUID().toString().replace("-", "").take(12)}"
      val expiresAtMs = now + config.sessionTokenTtlMs

      val (questionOrder, optionOrders) = if (existingSession != null) {
        existingSession.questionOrder to existingSession.optionOrders
      } else {
        computeStudentOrder(exam)
      }

      val newSession = StudentSession(
        sessionId = sessionId,
        examId = exam.examId,
        studentId = freshEntry.studentId,
        tokenHashHex = tokenHash,
        tokenExpiresAtMs = expiresAtMs,
        createdAtMs = now,
        lastHeartbeatAtMs = now,
        identityConfirmed = false,
        questionOrder = questionOrder,
        optionOrders = optionOrders,
        lastAcceptedSequence = 0,
      )
      sessionRepository.saveSession(newSession)

      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "LOGIN_SUCCEEDED",
        actorType = "STUDENT",
        actorId = freshEntry.studentId,
        summary = "Session $sessionId created (identityConfirmed=false).",
      )

      val runtime = examRepository.getRuntimeState()
      val receiptPublicKey = requireReceiptKeyPair(
        allowCreate = runtime.status == ExamStatus.NOT_STARTED,
      ).publicKeyBase64Url()

      val loginResp = LoginResponse(
        sessionId = sessionId,
        sessionToken = rawToken,
        tokenExpiresAtMs = expiresAtMs,
        student = StudentSummary(
          studentId = freshEntry.studentId,
          displayName = freshEntry.displayName,
        ),
        exam = ExamSummary(
          examId = exam.examId,
          title = exam.title,
        ),
        serverTimeMs = now,
        identityConfirmed = false,
        receiptPublicKey = receiptPublicKey,
      )
      loginResp to replaced
    }
    if (response == null) {
      throw EngineException(
        httpStatus = 409,
        error = ErrorResponse(
          code = ErrorCode.SESSION_EXISTS,
          message = "A session is already active. Ask your teacher to approve replacement.",
          retryable = false,
        ),
      )
    }
    if (replacedSession != null) {
      onLiveEvent(
        LiveDispatchEvent.SessionRevoked(
          sessionId = replacedSession.sessionId,
          studentId = replacedSession.studentId,
          reason = SessionRevocationReason.REPLACED,
        ),
      )
    }
    return response
  }

  fun confirmIdentity(bearerToken: String?): SessionState {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = sessionMutationRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    return txRunner.runInTransaction {
      val current = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      val updated = if (!current.identityConfirmed) {
        current.copy(identityConfirmed = true).also {
          sessionRepository.saveSession(it)
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "IDENTITY_CONFIRMED",
            actorType = "STUDENT",
            actorId = it.studentId,
            summary = "Student confirmed identity for session ${it.sessionId}.",
          )
        }
      } else {
        current
      }
      buildSessionState(updated, now)
    }
  }

  fun reportNotMe(bearerToken: String?) {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = sessionMutationRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    val revoked = txRunner.runInTransaction {
      val current = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      val next = current.copy(
        revokedAtMs = now,
        revocationReason = SessionRevocationReason.NOT_ME,
      )
      sessionRepository.saveSession(next)
      val rosterEntry = rosterRepository.findByStudentId(current.studentId)
      if (rosterEntry != null) {
        rosterRepository.upsert(rosterEntry.copy(lockedByNotMe = true))
      }
      teacherAlertRepository.saveAlert(
        TeacherAlert(
          alertId = "alt_${UUID.randomUUID().toString().replace("-", "").take(12)}",
          type = TeacherAlertType.NOT_ME_REPORTED,
          studentId = current.studentId,
          sessionId = current.sessionId,
          message = "Student reported 'Not me' on identity confirmation; login locked.",
          createdAtMs = now,
        ),
      )
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "NOT_ME_REPORTED",
        actorType = "STUDENT",
        actorId = current.studentId,
        summary = "Session ${current.sessionId} revoked and studentId locked after Not Me report.",
      )
      next
    }
    onLiveEvent(
      LiveDispatchEvent.SessionRevoked(
        sessionId = revoked.sessionId,
        studentId = revoked.studentId,
        reason = SessionRevocationReason.NOT_ME,
      ),
    )
  }

  fun getSessionState(bearerToken: String?): SessionState {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = sessionMutationRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    return buildSessionState(session, now)
  }

  fun getExam(bearerToken: String?): ExamPayload {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = examFetchRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    requireIdentityConfirmed(session)
    val runtime = examRepository.getRuntimeState()
    requireExamEligibleForQuestions(runtime.status)

    val exam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Exam not found.", retryable = false),
      )
    val questionsById = exam.questions.associateBy { it.questionId }
    val orderedQuestions = session.questionOrder.mapNotNull { qId ->
      questionsById[qId]?.toStudentQuestionPayload(session.optionOrders[qId])
    }
    return ExamPayload(
      examId = exam.examId,
      title = exam.title,
      schemaVersion = exam.schemaVersion,
      instructions = exam.instructions,
      questions = orderedQuestions,
    )
  }

  fun getAsset(bearerToken: String?, assetId: String): ExamAsset {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = assetFetchRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    requireIdentityConfirmed(session)
    // SEC-P2.4-01: Prevent premature asset disclosure before exam start or while paused/ended.
    val runtime = examRepository.getRuntimeState()
    requireExamEligibleForQuestions(runtime.status)

    if (!isValidBoundedIdentifier(assetId) || assetId.contains("..") || assetId.contains('/') || assetId.contains('\\')) {
      throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Asset not found.", retryable = false),
      )
    }
    val exam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Asset not found.", retryable = false),
      )
    val asset = exam.assets[assetId]
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Asset not found.", retryable = false),
      )
    // SEC-P2.4-03: Allowlist safe raster image MIME types matching OpenAPI contract.
    val safeMime = normalizeAllowedAssetMimeType(asset.contentType)
      ?: throw validationFailedException("Unsupported asset media type.")
    return if (safeMime == asset.contentType) asset else asset.copy(contentType = safeMime)
  }

  fun submitAnswers(
    bearerToken: String?,
    rawBodyBytes: Int,
    request: AnswerBatchRequest,
  ): AnswerBatchResponse {
    if (rawBodyBytes > config.maxAnswerPayloadBytes) {
      throw EngineException(
        httpStatus = 413,
        error = ErrorResponse(
          code = ErrorCode.PAYLOAD_TOO_LARGE,
          message = "Answer payload exceeds size limit.",
          retryable = false,
        ),
      )
    }
    if (request.events.isEmpty() || request.events.size > config.maxAnswerBatchEvents) {
      throw EngineException(
        httpStatus = 422,
        error = ErrorResponse(
          code = ErrorCode.VALIDATION_FAILED,
          message = "Batch must contain between 1 and ${config.maxAnswerBatchEvents} events.",
          retryable = false,
        ),
      )
    }
    // SEC-P2.4-03: Enforce identifier length and printable-character bounds before DB writes.
    for (event in request.events) {
      if (!isValidBoundedIdentifier(event.eventId) || !isValidBoundedIdentifier(event.questionId)) {
        throw validationFailedException(
          "eventId and questionId must be 1..$MAX_IDENTIFIER_LENGTH printable characters without control characters.",
        )
      }
    }

    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    requireIdentityConfirmed(session)

    val rateDecision = answersSessionRateLimiter.checkAndConsume(session.sessionId, now)
    if (!rateDecision.allowed) {
      throw rateLimitedException(rateDecision.retryAfterMs)
    }

    val runtime = examRepository.getRuntimeState()
    requireExamAcceptingAnswers(runtime.status)

    val exam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Exam not found.", retryable = false),
      )

    return txRunner.runInTransaction {
      val freshSession = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      val freshRuntime = examRepository.getRuntimeState()
      requireExamAcceptingAnswers(freshRuntime.status)

      val existingSubmission = submissionRepository.findSubmissionByStudent(exam.examId, freshSession.studentId)
      if (existingSubmission != null) {
        val allDuplicates = request.events.all { ev ->
          answerRepository.findEvent(freshSession.sessionId, ev.eventId) != null
        }
        if (!allDuplicates) {
          throw examStateException(ErrorCode.EXAM_ENDED, "Exam has already been submitted for this student.")
        }
      }

      val rosterEntry = rosterRepository.findByStudentId(freshSession.studentId)
      val studentDeadlineMs = computeStudentDeadlineMs(freshRuntime, rosterEntry)
      val questionsById = exam.questions.associateBy { it.questionId }

      var currentSequence = freshSession.lastAcceptedSequence
      val acks = ArrayList<AnswerAck>(request.events.size)

      for (event in request.events) {
        if (event.eventId.isBlank() || event.sequenceNumber < 1 || event.schemaVersion < 1) {
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.REJECTED,
              reason = "Invalid event metadata",
            ),
          )
          continue
        }
        if (event.examId != exam.examId || event.sessionId != freshSession.sessionId) {
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.REJECTED,
              reason = "Exam or session mismatch",
            ),
          )
          continue
        }

        val existing = answerRepository.findEvent(freshSession.sessionId, event.eventId)
        if (existing != null) {
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.DUPLICATE,
              originalStatus = existing.status,
            ),
          )
          continue
        }

        val expectedSequence = currentSequence + 1
        if (event.sequenceNumber > expectedSequence) {
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.SEQUENCE_GAP,
              expectedSequence = expectedSequence,
            ),
          )
          continue
        }
        if (event.sequenceNumber < expectedSequence) {
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.REJECTED,
              reason = "Stale sequence number",
            ),
          )
          continue
        }

        if (!lateAnswerPolicy.isLateAnswerAllowed(now, studentDeadlineMs)) {
          val lateReason = "Answer received after student deadline"
          val lateEvent = CommittedAnswerEvent(
            eventId = event.eventId,
            examId = exam.examId,
            sessionId = freshSession.sessionId,
            studentId = freshSession.studentId,
            questionId = event.questionId,
            sequenceNumber = event.sequenceNumber,
            clientTimestampMs = event.clientTimestampMs,
            serverTimestampMs = now,
            schemaVersion = event.schemaVersion,
            payload = event.payload,
            status = AnswerAckStatus.LATE_REJECTED,
            rejectionReason = lateReason,
          )
          answerRepository.saveRejectedEvent(lateEvent)
          currentSequence = expectedSequence
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "ANSWER_LATE_REJECTED",
            actorType = "STUDENT",
            actorId = freshSession.studentId,
            summary = "Late rejected seq=$expectedSequence questionId=${event.questionId}.",
          )
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.LATE_REJECTED,
              reason = lateReason,
            ),
          )
          continue
        }

        val question = questionsById[event.questionId]
        val payloadError = validateAnswerPayload(question, event.payload)
        if (payloadError != null) {
          val rejectedEvent = CommittedAnswerEvent(
            eventId = event.eventId,
            examId = exam.examId,
            sessionId = freshSession.sessionId,
            studentId = freshSession.studentId,
            questionId = event.questionId,
            sequenceNumber = event.sequenceNumber,
            clientTimestampMs = event.clientTimestampMs,
            serverTimestampMs = now,
            schemaVersion = event.schemaVersion,
            payload = event.payload,
            status = AnswerAckStatus.REJECTED,
            rejectionReason = payloadError,
          )
          answerRepository.saveRejectedEvent(rejectedEvent)
          currentSequence = expectedSequence
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "ANSWER_REJECTED",
            actorType = "STUDENT",
            actorId = freshSession.studentId,
            summary = "Rejected seq=$expectedSequence questionId=${event.questionId}: $payloadError.",
          )
          acks.add(
            AnswerAck(
              eventId = event.eventId,
              status = AnswerAckStatus.REJECTED,
              reason = payloadError,
            ),
          )
          continue
        }

        val committed = CommittedAnswerEvent(
          eventId = event.eventId,
          examId = exam.examId,
          sessionId = freshSession.sessionId,
          studentId = freshSession.studentId,
          questionId = event.questionId,
          sequenceNumber = event.sequenceNumber,
          clientTimestampMs = event.clientTimestampMs,
          serverTimestampMs = now,
          schemaVersion = event.schemaVersion,
          payload = event.payload,
          status = AnswerAckStatus.ACCEPTED,
        )
        answerRepository.saveEventAndAcceptedAnswer(committed)
        currentSequence = expectedSequence
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = "ANSWER_ACCEPTED",
          actorType = "STUDENT",
          actorId = freshSession.studentId,
          summary = "Accepted seq=$expectedSequence questionId=${event.questionId} cleared=${event.payload.cleared == true}.",
        )
        acks.add(AnswerAck(eventId = event.eventId, status = AnswerAckStatus.ACCEPTED))
      }

      if (currentSequence != freshSession.lastAcceptedSequence) {
        sessionRepository.saveSession(freshSession.copy(lastAcceptedSequence = currentSequence))
      }

      AnswerBatchResponse(
        acks = acks,
        lastAcceptedSequence = currentSequence,
        serverTimeMs = now,
      )
    }
  }

  fun heartbeat(bearerToken: String?, request: HeartbeatRequest): HeartbeatResponse {
    if (!isValidBoundedIdentifier(request.sessionId) || request.lastKnownSequence < 0) {
      throw validationFailedException("Invalid heartbeat payload.")
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = heartbeatRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    if (request.sessionId != session.sessionId) {
      throw validationFailedException("Session ID mismatch.")
    }
    return txRunner.runInTransaction {
      val freshSession = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      sessionRepository.saveSession(freshSession.copy(lastHeartbeatAtMs = now))
      val runtime = examRepository.getRuntimeState()
      val rosterEntry = rosterRepository.findByStudentId(freshSession.studentId)
      val latestMessageSeq = teacherMessageRepository.listMessagesForExam(freshSession.examId)
        .filter { isMessageVisibleToRosterEntry(it, freshSession.studentId, rosterEntry) }
        .maxOfOrNull { it.messageSeq } ?: 0
      val helpRequestOpen =
        helpRequestRepository.findOpenByStudent(freshSession.examId, freshSession.studentId) != null
      HeartbeatResponse(
        serverTimeMs = now,
        examStatus = runtime.status,
        studentDeadlineMs = computeStudentDeadlineMs(runtime, rosterEntry),
        latestMessageSeq = latestMessageSeq,
        helpRequestOpen = helpRequestOpen,
      )
    }
  }

  fun submitExam(bearerToken: String?, request: SubmissionRequest): SubmissionResult {
    if (!isValidBoundedIdentifier(request.sessionId) || !isValidBoundedIdentifier(request.idempotencyKey)) {
      throw validationFailedException(
        "sessionId and idempotencyKey must be 1..$MAX_IDENTIFIER_LENGTH printable characters without control characters.",
      )
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = submissionRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    if (request.sessionId != session.sessionId) {
      throw validationFailedException("Session ID mismatch.")
    }

    return txRunner.runInTransaction {
      val freshSession = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      val existing = submissionRepository.findSubmissionByStudent(freshSession.examId, freshSession.studentId)
      if (existing != null) {
        return@runInTransaction SubmissionResult(
          state = SubmissionState.SUBMITTED,
          receipt = existing.receipt,
        )
      }

      val runtime = examRepository.getRuntimeState()
      if (runtime.status == ExamStatus.ENDED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(ErrorCode.EXAM_ENDED, "Exam has already ended.", retryable = false),
        )
      }
      requireIdentityConfirmed(freshSession)
      requireExamAcceptingAnswers(runtime.status)

      val record = createAndCommitSubmission(
        examId = freshSession.examId,
        studentId = freshSession.studentId,
        sessionId = freshSession.sessionId,
        idempotencyKey = request.idempotencyKey,
        nowMs = now,
        serverFinalized = false,
      )
      SubmissionResult(
        state = SubmissionState.SUBMITTED,
        receipt = record.receipt,
      )
    }
  }

  fun getSubmission(bearerToken: String?): SubmissionResult {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = submissionRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    val existing = submissionRepository.findSubmissionByStudent(session.examId, session.studentId)
    return if (existing == null) {
      SubmissionResult(state = SubmissionState.NOT_SUBMITTED, receipt = null)
    } else {
      SubmissionResult(state = SubmissionState.SUBMITTED, receipt = existing.receipt)
    }
  }

  fun recordLifecycleEvents(bearerToken: String?, request: LifecycleBatchRequest) {
    if (request.events.isEmpty() || request.events.size > config.maxLifecycleBatchEvents) {
      throw validationFailedException(
        "Lifecycle batch must contain between 1 and ${config.maxLifecycleBatchEvents} events.",
      )
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = lifecycleEventsRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    txRunner.runInTransaction {
      for (event in request.events) {
        if (!isValidBoundedIdentifier(event.eventId)) {
          throw validationFailedException(
            "Lifecycle eventId must be 1..$MAX_IDENTIFIER_LENGTH printable characters without control characters.",
          )
        }
        if ((event.durationMs ?: 0L) < 0L) {
          throw validationFailedException("Lifecycle durationMs must be >= 0.")
        }
        if (!lifecycleEventRepository.lifecycleEventExists(session.sessionId, event.eventId)) {
          val recorded = RecordedLifecycleEvent(
            eventId = event.eventId,
            examId = session.examId,
            sessionId = session.sessionId,
            studentId = session.studentId,
            type = event.type,
            clientTimestampMs = event.clientTimestampMs,
            serverTimestampMs = now,
            durationMs = event.durationMs,
          )
          lifecycleEventRepository.saveLifecycleEvent(recorded)
          teacherAlertRepository.saveAlert(
            TeacherAlert(
              alertId = "alt_${UUID.randomUUID().toString().replace("-", "").take(12)}",
              type = TeacherAlertType.LIFECYCLE_EVENT,
              studentId = session.studentId,
              sessionId = session.sessionId,
              message = "Observable lifecycle event: ${event.type}",
              createdAtMs = now,
            ),
          )
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "LIFECYCLE_EVENT",
            actorType = "STUDENT",
            actorId = session.studentId,
            summary = "Recorded ${event.type} for session ${session.sessionId}.",
          )
        }
      }
    }
  }

  // -------------------------------------------------------------------------
  // Tier 1 Student Routes: Broadcast Messages & Help Requests
  // -------------------------------------------------------------------------

  fun getStudentMessages(bearerToken: String?, afterSeq: Int = 0): StudentMessagesResponse {
    if (afterSeq < 0) {
      throw validationFailedException("Query parameter 'after' must be 0 or greater.")
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val limit = messagesFetchRateLimiter.checkAndConsume(session.sessionId, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    val rosterEntry = rosterRepository.findByStudentId(session.studentId)
    val allVisible = teacherMessageRepository.listMessagesForExam(session.examId)
      .filter { isMessageVisibleToRosterEntry(it, session.studentId, rosterEntry) }
      .sortedBy { it.messageSeq }
    val latestSeq = allVisible.lastOrNull()?.messageSeq ?: 0
    val newer = allVisible.filter { it.messageSeq > afterSeq }
    val page = newer.take(MAX_STUDENT_MESSAGES_PAGE)
    val hasMore = newer.size > MAX_STUDENT_MESSAGES_PAGE
    return StudentMessagesResponse(
      messages = page.map {
        StudentMessageItem(
          messageSeq = it.messageSeq,
          text = it.text,
          severity = it.severity,
          sentAtMs = it.sentAtMs,
        )
      },
      latestMessageSeq = latestSeq,
      hasMore = hasMore,
    )
  }

  fun createHelpRequest(
    bearerToken: String?,
    request: HelpRequestCreateRequest,
  ): StudentHelpRequestResponse {
    if (request.requestId.any { ch -> ch.code < 0x20 || ch.code == 0x7F }) {
      throw validationFailedException("requestId must not contain control characters or newlines.")
    }
    val cleanRequestId = request.requestId.trim()
    if (!isValidBoundedIdentifier(cleanRequestId, maxLength = 64)) {
      throw validationFailedException("requestId must be between 1 and 64 printable characters.")
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    requireIdentityConfirmed(session)

    return txRunner.runInTransaction {
      val existingById = helpRequestRepository.findByRequestId(cleanRequestId)
      if (existingById != null) {
        if (existingById.studentId != session.studentId || existingById.examId != session.examId) {
          throw EngineException(
            httpStatus = 409,
            error = ErrorResponse(
              code = ErrorCode.VALIDATION_FAILED,
              message = "Help request ID already exists for another session.",
              retryable = false,
            ),
          )
        }
        return@runInTransaction existingById.toStudentHelpResponse()
      }

      val runtime = examRepository.getRuntimeState()
      when (runtime.status) {
        ExamStatus.NOT_STARTED ->
          throw examStateException(ErrorCode.EXAM_NOT_STARTED, "Exam has not started yet.")
        ExamStatus.ENDED ->
          throw examStateException(ErrorCode.EXAM_ENDED, "Exam has already ended.")
        ExamStatus.ACTIVE, ExamStatus.PAUSED -> Unit
      }

      val openExisting = helpRequestRepository.findOpenByStudent(session.examId, session.studentId)
      if (openExisting != null) {
        return@runInTransaction openExisting.toStudentHelpResponse()
      }

      val rateDecision = helpRequestStudentRateLimiter.checkAndConsume(session.studentId, now)
      if (!rateDecision.allowed) {
        throw rateLimitedException(rateDecision.retryAfterMs)
      }

      val record = HelpRequestRecord(
        requestId = cleanRequestId,
        studentId = session.studentId,
        examId = session.examId,
        kind = request.kind,
        status = HelpRequestStatus.OPEN,
        createdAtMs = now,
        resolvedAtMs = null,
      )
      helpRequestRepository.saveHelpRequest(record)
      teacherAlertRepository.saveAlert(
        TeacherAlert(
          alertId = "alt_${UUID.randomUUID().toString().replace("-", "").take(12)}",
          type = TeacherAlertType.HELP_REQUEST,
          studentId = session.studentId,
          sessionId = session.sessionId,
          message = "Student requested help (${request.kind.name}).",
          createdAtMs = now,
          resolved = false,
        ),
      )
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "HELP_REQUEST_CREATED",
        actorType = "STUDENT",
        actorId = session.studentId,
        summary = "Created help request $cleanRequestId (${request.kind.name}).",
      )
      record.toStudentHelpResponse()
    }
  }

  fun getStudentHelpRequest(bearerToken: String?): StudentHelpRequestResponse {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    val latest = helpRequestRepository.findLatestByStudent(session.examId, session.studentId)
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "No help request found.", retryable = false),
      )
    return latest.toStudentHelpResponse()
  }

  fun isMessageVisibleToStudent(record: TeacherMessageRecord, studentId: String): Boolean {
    val rosterEntry = rosterRepository.findByStudentId(studentId)
    return isMessageVisibleToRosterEntry(record, studentId, rosterEntry)
  }

  private fun isMessageVisibleToRosterEntry(
    record: TeacherMessageRecord,
    studentId: String,
    rosterEntry: RosterEntry?,
  ): Boolean = when (record.targetType) {
    MessageTargetType.ALL -> true
    MessageTargetType.STUDENT -> record.targetStudentId == studentId
    MessageTargetType.SECTION -> {
      val targetSec = record.targetSection?.trim().orEmpty()
      val studentSec = rosterEntry?.section?.trim().orEmpty()
      targetSec.isNotEmpty() && studentSec.equals(targetSec, ignoreCase = true)
    }
  }

  private fun HelpRequestRecord.toStudentHelpResponse() = StudentHelpRequestResponse(
    requestId = requestId,
    kind = kind,
    status = status,
    createdAtMs = createdAtMs,
    resolvedAtMs = resolvedAtMs,
  )

  // -------------------------------------------------------------------------
  // WSS /v1/live Authorization & Snapshot Helpers (S3)
  // -------------------------------------------------------------------------

  fun authorizeLiveWebSocket(bearerToken: String?, clientKey: String = "default"): StudentSession {
    val now = clock.nowMs()
    val limit = wsConnectRateLimiter.checkAndConsume(clientKey, now)
    if (!limit.allowed) {
      throw rateLimitedException(limit.retryAfterMs)
    }
    return authenticateStudent(bearerToken, now)
  }

  fun buildLiveInitialMessages(session: StudentSession): List<LiveServerMessage> {
    val now = clock.nowMs()
    val runtime = examRepository.getRuntimeState()
    val rosterEntry = rosterRepository.findByStudentId(session.studentId)
    return listOf(
      LiveServerMessage.TimeSync(serverTimeMs = now),
      LiveServerMessage.ExamStatusChanged(
        status = runtime.status,
        studentDeadlineMs = computeStudentDeadlineMs(runtime, rosterEntry),
        serverTimeMs = now,
      ),
    )
  }

  fun resolveStudentDeadlineMs(studentId: String): Long? {
    val runtime = examRepository.getRuntimeState()
    val rosterEntry = rosterRepository.findByStudentId(studentId)
    return computeStudentDeadlineMs(runtime, rosterEntry)
  }

  fun isLiveSessionActive(sessionId: String, nowMs: Long = clock.nowMs()): Boolean {
    val session = sessionRepository.findSessionById(sessionId) ?: return false
    return session.revokedAtMs == null && session.tokenExpiresAtMs > nowMs
  }

  fun isSessionIdentityConfirmed(sessionId: String): Boolean {
    val session = sessionRepository.findSessionById(sessionId) ?: return false
    return session.identityConfirmed && session.revokedAtMs == null && session.tokenExpiresAtMs > clock.nowMs()
  }

  fun checkTeacherHeavyHttpRateLimit(adminToken: String?, clientKey: String = "default") {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val decision = teacherHeavyReadRateLimiter.checkAndConsume("$adminId:$clientKey", now)
    if (!decision.allowed) {
      throw rateLimitedException(decision.retryAfterMs)
    }
  }

  // -------------------------------------------------------------------------
  // Teacher / Admin Authentication & Lifecycle (S3)
  // -------------------------------------------------------------------------

  fun isAdminPasswordConfigured(): Boolean =
    adminCredentialRepository.getAdminPasswordRecord() != null

  fun setupAdminPassword(password: String, adminId: String = "teacher_1"): AdminLoginResult {
    validateAdminPasswordStrength(password)
    val now = clock.nowMs()
    return txRunner.runInTransaction {
      if (adminCredentialRepository.getAdminPasswordRecord() != null) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            code = ErrorCode.VALIDATION_FAILED,
            message = "Admin password is already configured.",
            retryable = false,
          ),
        )
      }
      val salt = adminPasswordHasher.newSaltHex()
      val hash = adminPasswordHasher.hashPin(password, salt)
      adminCredentialRepository.saveAdminPasswordRecord(
        AdminPasswordRecord(
          adminId = adminId,
          passwordSaltHex = salt,
          passwordHashHex = hash,
          failedAttempts = 0,
          lockoutUntilMs = null,
          updatedAtMs = now,
          kdfAlgorithm = Pbkdf2HmacSha256PinHasher.ALGORITHM_ID,
          kdfIterations = adminPasswordHasher.iterations,
        ),
      )
      val rawToken = TokenGenerator.generateRandomToken(secureRandom)
      val expiresAtMs = now + config.sessionTokenTtlMs
      adminCredentialRepository.saveAdminToken(
        AdminTokenRecord(
          tokenHashHex = TokenGenerator.hashTokenHex(rawToken),
          adminId = adminId,
          expiresAtMs = expiresAtMs,
        ),
      )
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ADMIN_PASSWORD_CONFIGURED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Configured teacher admin password.",
      )
      AdminLoginResult(adminToken = rawToken, adminId = adminId, expiresAtMs = expiresAtMs)
    }
  }

  fun loginAdmin(password: String, clientKey: String = "default"): AdminLoginResult {
    if (password.isBlank() || password.length > 128) {
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Incorrect teacher password.",
          retryable = false,
        ),
      )
    }
    val now = clock.nowMs()
    val clientLimit = adminLoginClientLimiter.checkAndConsume(clientKey, now)
    if (!clientLimit.allowed) {
      throw rateLimitedException(clientLimit.retryAfterMs)
    }
    val failedLimit = adminFailedClientLimiter.checkAllowed(clientKey, now)
    if (!failedLimit.allowed) {
      throw rateLimitedException(failedLimit.retryAfterMs)
    }

    val record = adminCredentialRepository.getAdminPasswordRecord()
    if (record == null) {
      adminPasswordHasher.verifyPin(password, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      adminFailedClientLimiter.record(clientKey, now)
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Incorrect teacher password.",
          retryable = false,
        ),
      )
    }

    val lockoutUntil = record.lockoutUntilMs
    if (lockoutUntil != null && now < lockoutUntil) {
      adminPasswordHasher.verifyPin(password, DUMMY_SALT_HEX, DUMMY_HASH_HEX)
      adminFailedClientLimiter.record(clientKey, now)
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.ACCOUNT_LOCKED,
          message = "Too many incorrect password attempts. Try again later.",
          retryable = true,
          retryAfterMs = (lockoutUntil - now).coerceAtLeast(1L),
        ),
      )
    }

    val valid = verifyAdminPasswordRecord(password, record)
    if (!valid) {
      adminFailedClientLimiter.record(clientKey, now)
      val updated = txRunner.runInTransaction {
        val fresh = adminCredentialRepository.getAdminPasswordRecord() ?: record
        val attempts = fresh.failedAttempts + 1
        val nextLockout = if (attempts >= config.maxFailedPinAttempts) {
          now + config.accountLockoutDurationMs
        } else {
          null
        }
        val nextRec = fresh.copy(
          failedAttempts = attempts,
          lockoutUntilMs = nextLockout,
          updatedAtMs = now,
        )
        adminCredentialRepository.saveAdminPasswordRecord(nextRec)
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = if (nextLockout != null) "ADMIN_LOGIN_LOCKED" else "ADMIN_LOGIN_FAILED",
          actorType = "TEACHER_ADMIN",
          actorId = fresh.adminId,
          summary = if (nextLockout != null) {
            "Teacher login locked after $attempts failed attempts from $clientKey."
          } else {
            "Failed teacher login attempt ($attempts/${config.maxFailedPinAttempts}) from $clientKey."
          },
        )
        nextRec
      }
      if (updated.lockoutUntilMs != null) {
        throw EngineException(
          httpStatus = 401,
          error = ErrorResponse(
            code = ErrorCode.ACCOUNT_LOCKED,
            message = "Too many incorrect password attempts. Try again later.",
            retryable = true,
            retryAfterMs = config.accountLockoutDurationMs,
          ),
        )
      }
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Incorrect teacher password.",
          retryable = false,
        ),
      )
    }

    val needsKdfUpgrade =
      record.kdfAlgorithm != Pbkdf2HmacSha256PinHasher.ALGORITHM_ID ||
        record.kdfIterations < adminPasswordHasher.iterations
    val upgradedCredentials = if (needsKdfUpgrade) {
      val upgradedSalt = adminPasswordHasher.newSaltHex()
      val upgradedHash = adminPasswordHasher.hashPin(password, upgradedSalt)
      upgradedSalt to upgradedHash
    } else {
      null
    }

    return txRunner.runInTransaction {
      val fresh = adminCredentialRepository.getAdminPasswordRecord() ?: record
      val updatedRecord = if (upgradedCredentials != null) {
        fresh.copy(
          passwordSaltHex = upgradedCredentials.first,
          passwordHashHex = upgradedCredentials.second,
          failedAttempts = 0,
          lockoutUntilMs = null,
          updatedAtMs = now,
          kdfAlgorithm = Pbkdf2HmacSha256PinHasher.ALGORITHM_ID,
          kdfIterations = adminPasswordHasher.iterations,
        )
      } else {
        fresh.copy(failedAttempts = 0, lockoutUntilMs = null, updatedAtMs = now)
      }
      adminCredentialRepository.saveAdminPasswordRecord(updatedRecord)
      val rawToken = TokenGenerator.generateRandomToken(secureRandom)
      val expiresAtMs = now + config.sessionTokenTtlMs
      adminCredentialRepository.saveAdminToken(
        AdminTokenRecord(
          tokenHashHex = TokenGenerator.hashTokenHex(rawToken),
          adminId = fresh.adminId,
          expiresAtMs = expiresAtMs,
        ),
      )
      if (upgradedCredentials != null) {
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = "ADMIN_PASSWORD_KDF_UPGRADED",
          actorType = "TEACHER_ADMIN",
          actorId = fresh.adminId,
          summary = "Upgraded teacher admin password KDF to ${Pbkdf2HmacSha256PinHasher.ALGORITHM_ID} (${adminPasswordHasher.iterations} iterations).",
        )
      }
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ADMIN_LOGIN_SUCCEEDED",
        actorType = "TEACHER_ADMIN",
        actorId = fresh.adminId,
        summary = "Teacher admin signed in.",
      )
      AdminLoginResult(adminToken = rawToken, adminId = fresh.adminId, expiresAtMs = expiresAtMs)
    }
  }

  fun changeAdminPassword(adminToken: String?, currentPassword: String, newPassword: String) {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val changeLimit = adminPasswordChangeRateLimiter.checkAndConsume(adminId, now)
    if (!changeLimit.allowed) {
      throw rateLimitedException(changeLimit.retryAfterMs)
    }
    validateAdminPasswordStrength(newPassword)
    val currentTokenHash = extractBearerToken(adminToken)?.let { TokenGenerator.hashTokenHex(it) }
    val changed = txRunner.runInTransaction {
      val existing = adminCredentialRepository.getAdminPasswordRecord()
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Admin password is not configured.", retryable = false),
        )
      if (!verifyAdminPasswordRecord(currentPassword, existing)) {
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = "ADMIN_PASSWORD_CHANGE_FAILED",
          actorType = "TEACHER_ADMIN",
          actorId = adminId,
          summary = "Rejected admin password change due to incorrect current password.",
        )
        return@runInTransaction false
      }
      val newSalt = adminPasswordHasher.newSaltHex()
      val newHash = adminPasswordHasher.hashPin(newPassword, newSalt)
      adminCredentialRepository.saveAdminPasswordRecord(
        existing.copy(
          passwordSaltHex = newSalt,
          passwordHashHex = newHash,
          failedAttempts = 0,
          lockoutUntilMs = null,
          updatedAtMs = now,
          kdfAlgorithm = Pbkdf2HmacSha256PinHasher.ALGORITHM_ID,
          kdfIterations = adminPasswordHasher.iterations,
        ),
      )
      // Revoke all other previously issued admin sessions so stolen/stale tokens cannot persist (SEC-P2.1-06).
      adminCredentialRepository.revokeAllAdminTokens(exceptTokenHashHex = currentTokenHash)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ADMIN_PASSWORD_CHANGED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Teacher admin password updated and other active admin sessions revoked.",
      )
      true
    }
    if (!changed) {
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Current password is not correct.",
          retryable = false,
        ),
      )
    }
  }

  fun logoutAdmin(adminToken: String?) {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val raw = extractBearerToken(adminToken) ?: return
    val hash = TokenGenerator.hashTokenHex(raw)
    txRunner.runInTransaction {
      adminCredentialRepository.revokeAdminToken(hash)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ADMIN_LOGOUT",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Teacher admin locked session.",
      )
    }
  }

  private fun verifyAdminPasswordRecord(password: String, record: AdminPasswordRecord): Boolean {
    if (record.kdfAlgorithm != Pbkdf2HmacSha256PinHasher.ALGORITHM_ID) {
      return false
    }
    return adminPasswordHasher.verifyWithIterations(
      secret = password,
      saltHex = record.passwordSaltHex,
      expectedHashHex = record.passwordHashHex,
      iterationsOverride = record.kdfIterations,
    )
  }

  private fun validateAdminPasswordStrength(password: String) {
    if (password.length < 8 || password.length > 128) {
      throw validationFailedException("Teacher password must be between 8 and 128 characters.")
    }
  }

  // -------------------------------------------------------------------------
  // Teacher / Admin Operations (MUST reject student tokens!)
  // -------------------------------------------------------------------------

  fun startExam(adminToken: String?, durationOverrideMs: Long? = null): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    // Fail closed BEFORE transitioning exam state if the persistent receipt signing key cannot load.
    requireReceiptKeyPair(allowCreate = true)
    val next = txRunner.runInTransaction {
      val exam = examRepository.getExamDefinition()
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
        )
      val current = examRepository.getRuntimeState()
      if (current.status != ExamStatus.NOT_STARTED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Exam can only start from NOT_STARTED (current=${current.status}).",
            retryable = false,
          ),
        )
      }
      val duration = durationOverrideMs ?: exam.defaultDurationMs
      val state = ExamRuntimeState(
        status = ExamStatus.ACTIVE,
        startedAtMs = now,
        baseDeadlineMs = now + duration,
      )
      examRepository.saveRuntimeState(state)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_STARTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam ${exam.examId} started with duration ${duration}ms.",
      )
      state
    }
    onLiveEvent(LiveDispatchEvent.ExamStatusBroadcast(next.status, next.baseDeadlineMs, now))
    return next
  }

  fun pauseExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val next = txRunner.runInTransaction {
      val current = examRepository.getRuntimeState()
      if (current.status != ExamStatus.ACTIVE) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Exam can only be paused when ACTIVE.",
            retryable = false,
          ),
        )
      }
      val state = current.copy(status = ExamStatus.PAUSED, pausedAtMs = now)
      examRepository.saveRuntimeState(state)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_PAUSED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam paused.",
      )
      state
    }
    onLiveEvent(LiveDispatchEvent.ExamStatusBroadcast(next.status, next.baseDeadlineMs, now))
    return next
  }

  fun resumeExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val next = txRunner.runInTransaction {
      val current = examRepository.getRuntimeState()
      if (current.status != ExamStatus.PAUSED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Exam can only be resumed when PAUSED.",
            retryable = false,
          ),
        )
      }
      val pausedDuration = current.pausedAtMs?.let { (now - it).coerceAtLeast(0L) } ?: 0L
      val state = current.copy(
        status = ExamStatus.ACTIVE,
        pausedAtMs = null,
        totalPausedMs = current.totalPausedMs + pausedDuration,
        baseDeadlineMs = current.baseDeadlineMs?.plus(pausedDuration),
      )
      examRepository.saveRuntimeState(state)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_RESUMED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam resumed after ${pausedDuration}ms pause.",
      )
      state
    }
    onLiveEvent(LiveDispatchEvent.ExamStatusBroadcast(next.status, next.baseDeadlineMs, now))
    return next
  }

  fun endExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val (next, changed) = txRunner.runInTransaction {
      val exam = examRepository.getExamDefinition()
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
        )
      val current = examRepository.getRuntimeState()
      if (current.status == ExamStatus.ENDED) {
        return@runInTransaction current to false
      }
      val state = current.copy(status = ExamStatus.ENDED, endedAtMs = now)
      examRepository.saveRuntimeState(state)

      val roster = rosterRepository.listRoster()
      val sessions = sessionRepository.listSessions()
      for (entry in roster) {
        val existing = submissionRepository.findSubmissionByStudent(exam.examId, entry.studentId)
        if (existing == null) {
          val confirmedSession = sessions.lastOrNull {
            it.studentId == entry.studentId && it.identityConfirmed
          }
          if (confirmedSession != null) {
            createAndCommitSubmission(
              examId = exam.examId,
              studentId = entry.studentId,
              sessionId = confirmedSession.sessionId,
              idempotencyKey = "server-finalized:${exam.examId}:${entry.studentId}",
              nowMs = now,
              serverFinalized = true,
            )
          }
        }
      }

      val resolvedHelpCount = helpRequestRepository.resolveAllOpenForExam(exam.examId, now)
      if (resolvedHelpCount > 0) {
        teacherAlertRepository.listAlerts()
          .filter { it.type == TeacherAlertType.HELP_REQUEST && !it.resolved }
          .forEach { teacherAlertRepository.saveAlert(it.copy(resolved = true)) }
      }

      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_ENDED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam ${exam.examId} ended, confirmed unsubmitted students finalized, and $resolvedHelpCount open help request(s) auto-resolved.",
      )
      state to true
    }
    if (changed) {
      onLiveEvent(LiveDispatchEvent.ExamStatusBroadcast(next.status, next.baseDeadlineMs, now))
    }
    return next
  }

  fun extendStudentDeadline(adminToken: String?, studentId: String, additionalMs: Long): RosterEntry {
    require(additionalMs > 0) { "Extension must be positive" }
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val (updated, runtimeStatus, newDeadlineMs) = txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val nextEntry = entry.copy(extraTimeMs = entry.extraTimeMs + additionalMs)
      rosterRepository.upsert(nextEntry)
      val runtime = examRepository.getRuntimeState()
      val studentDeadline = computeStudentDeadlineMs(runtime, nextEntry)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "DEADLINE_EXTENDED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Extended deadline for $studentId by ${additionalMs}ms.",
      )
      Triple(nextEntry, runtime.status, studentDeadline)
    }
    onLiveEvent(
      LiveDispatchEvent.StudentDeadlineUpdated(
        studentId = studentId,
        status = runtimeStatus,
        studentDeadlineMs = newDeadlineMs,
        serverTimeMs = now,
      ),
    )
    return updated
  }

  fun approveSessionReplacement(adminToken: String?, studentId: String): RosterEntry {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val updated = entry.copy(replacementApproved = true)
      rosterRepository.upsert(updated)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "SESSION_REPLACEMENT_APPROVED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Approved session replacement for $studentId.",
      )
      updated
    }
  }

  fun clearNotMeLock(adminToken: String?, studentId: String): RosterEntry {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val updated = entry.copy(lockedByNotMe = false, failedLoginAttempts = 0, lockoutUntilMs = null)
      rosterRepository.upsert(updated)
      teacherAlertRepository.resolveAlertsForStudent(studentId)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "NOT_ME_LOCK_CLEARED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Cleared Not Me lock for $studentId.",
      )
      updated
    }
  }

  fun unlockStudentAccount(adminToken: String?, studentId: String): RosterEntry {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val updated = entry.copy(failedLoginAttempts = 0, lockoutUntilMs = null)
      rosterRepository.upsert(updated)
      teacherAlertRepository.resolveAlertsForStudent(studentId)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ACCOUNT_UNLOCKED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Unlocked login for $studentId.",
      )
      updated
    }
  }

  fun getAlerts(adminToken: String?): List<TeacherAlert> {
    authenticateAdmin(adminToken, clock.nowMs())
    return teacherAlertRepository.listAlerts()
  }

  fun getAuditEntries(adminToken: String?): List<AuditEntry> {
    authenticateAdmin(adminToken, clock.nowMs())
    return auditRepository.listAuditEntries()
  }

  fun verifyAuditChain(adminToken: String?): AuditChainVerificationResult {
    authenticateAdmin(adminToken, clock.nowMs())
    return auditRepository.verifyChain()
  }

  fun getRosterStatuses(adminToken: String?): List<RosterStudentStatusEntry> {
    authenticateAdmin(adminToken, clock.nowMs())
    val exam = examRepository.getExamDefinition()
    val roster = rosterRepository.listRoster()
    val sessionsByStudent = sessionRepository.listSessions().groupBy { it.studentId }
    val submissionsByStudent = if (exam != null) {
      submissionRepository.listSubmissions(exam.examId).associateBy { it.studentId }
    } else {
      emptyMap()
    }
    return roster.map { entry ->
      val submission = submissionsByStudent[entry.studentId]
      val status = when {
        submission != null && submission.serverFinalized -> RosterStudentStatus.SERVER_FINALIZED
        submission != null -> RosterStudentStatus.SUBMITTED
        !sessionsByStudent[entry.studentId].isNullOrEmpty() -> RosterStudentStatus.LOGGED_IN
        else -> RosterStudentStatus.NOT_LOGGED_IN
      }
      RosterStudentStatusEntry(
        studentId = entry.studentId,
        displayName = entry.displayName,
        status = status,
      )
    }
  }

  fun getDisconnectedStudents(adminToken: String?): List<String> {
    val now = clock.nowMs()
    authenticateAdmin(adminToken, now)
    return sessionRepository.listSessions()
      .filter { it.revokedAtMs == null && it.tokenExpiresAtMs > now }
      .filter { now - it.lastHeartbeatAtMs > config.heartbeatDisconnectThresholdMs }
      .map { it.studentId }
      .distinct()
  }

  // -------------------------------------------------------------------------
  // Milestone S6 — Teacher Features (all strictly gated by authenticateAdmin)
  // -------------------------------------------------------------------------

  fun configureExam(adminToken: String?, request: ConfigureExamRequest): LiveDashboardSummary {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val cleanTitle = request.title.trim()
    val cleanJoinCode = request.joinCode.trim().uppercase().filter { it.isLetterOrDigit() }
    val cleanSection = request.sectionName?.trim()?.take(64)?.takeIf { it.isNotEmpty() }

    if (cleanTitle.length !in 2..120) {
      throw validationFailedException("Exam title must be between 2 and 120 characters.")
    }
    if (cleanJoinCode.length !in 4..16) {
      throw validationFailedException("Join code must be 4-16 alphanumeric characters.")
    }
    if (request.durationMinutes !in 1..480) {
      throw validationFailedException("Exam duration must be between 1 and 480 minutes.")
    }

    txRunner.runInTransaction {
      val runtime = examRepository.getRuntimeState()
      if (runtime.status != ExamStatus.NOT_STARTED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Exam settings can only be changed while status is NOT_STARTED.",
            retryable = false,
          ),
        )
      }
      val existing = examRepository.getExamDefinition()
      val updated = if (existing != null) {
        existing.copy(
          title = cleanTitle,
          joinCode = cleanJoinCode,
          sectionName = cleanSection,
          isPracticeMode = request.isPracticeMode,
          defaultDurationMs = request.durationMinutes * 60_000L,
          shuffleQuestions = request.shuffleQuestions,
          shuffleOptions = request.shuffleOptions,
        )
      } else {
        val examId = if (request.isPracticeMode) {
          "practice_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        } else {
          "exam_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        }
        TeacherSampleExamFactory.createTemplate(
          examId = examId,
          title = cleanTitle,
          joinCode = cleanJoinCode,
          sectionName = cleanSection,
          isPracticeMode = request.isPracticeMode,
          durationMinutes = request.durationMinutes,
          shuffleQuestions = request.shuffleQuestions,
          shuffleOptions = request.shuffleOptions,
        )
      }
      examRepository.saveExamDefinition(updated)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_CONFIGURED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Configured exam ${updated.examId} (practice=${updated.isPracticeMode}, section=${updated.sectionName ?: "ALL"}, durationMin=${request.durationMinutes}).",
      )
    }
    return getLiveDashboard(adminToken)
  }

  fun importExamQuestionnaireJson(adminToken: String?, rawJson: String): LiveDashboardSummary {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val fallbackExamId = "exam_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    val parsedExam = ExamQuestionnaireParser.parse(rawJson = rawJson, fallbackExamId = fallbackExamId)

    txRunner.runInTransaction {
      val runtime = examRepository.getRuntimeState()
      if (runtime.status != ExamStatus.NOT_STARTED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Exam questionnaire can only be imported before the exam starts (status must be NOT_STARTED).",
            retryable = false,
          ),
        )
      }
      examRepository.saveExamDefinition(parsedExam)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_QUESTIONNAIRE_IMPORTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Imported exam questionnaire ${parsedExam.examId} ('${parsedExam.title}', ${parsedExam.questions.size} questions, durationMin=${parsedExam.defaultDurationMs / 60_000L}).",
      )
    }
    return getLiveDashboard(adminToken)
  }

  fun importRosterCsv(adminToken: String?, request: RosterCsvImportRequest): RosterCsvImportResult {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val parsed = RosterCsvParser.parse(request.csvText, request.defaultSection)
    if (parsed.rows.isEmpty() && parsed.errors.isNotEmpty()) {
      throw validationFailedException(parsed.errors.first())
    }

    val generatedPins = mutableListOf<GeneratedStudentPin>()
    var importedCount = 0
    var updatedCount = 0

    // Hash PINs outside or inside transaction — pre-hash before locking write queue so DB lock stays brief.
    val prepared = parsed.rows.map { row ->
      val pinToUse = row.pin ?: generateRandomNumericPin(6)
      val saltHex = pinHasher.newSaltHex()
      val hashHex = pinHasher.hashPin(pinToUse, saltHex)
      if (row.pin == null) {
        generatedPins.add(
          GeneratedStudentPin(
            studentId = row.studentId,
            displayName = row.displayName,
            section = row.section,
            pin = pinToUse,
          ),
        )
      }
      Triple(row, saltHex, hashHex)
    }

    txRunner.runInTransaction {
      for ((row, saltHex, hashHex) in prepared) {
        val existing = rosterRepository.findByStudentId(row.studentId)
        if (existing == null) {
          rosterRepository.upsert(
            RosterEntry(
              studentId = row.studentId,
              displayName = row.displayName,
              pinHashHex = hashHex,
              pinSaltHex = saltHex,
              section = row.section,
            ),
          )
          importedCount++
        } else {
          rosterRepository.upsert(
            existing.copy(
              displayName = row.displayName,
              section = row.section,
              pinHashHex = hashHex,
              pinSaltHex = saltHex,
              lockedByNotMe = false,
              failedLoginAttempts = 0,
              lockoutUntilMs = null,
            ),
          )
          updatedCount++
        }
      }
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "ROSTER_CSV_IMPORTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Imported roster CSV: created=$importedCount, updated=$updatedCount, skipped=${parsed.errors.size}.",
      )
    }

    val sections = rosterRepository.listRoster()
      .map { it.section.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .sorted()

    return RosterCsvImportResult(
      importedCount = importedCount,
      updatedCount = updatedCount,
      skippedCount = parsed.errors.size,
      errors = parsed.errors,
      sectionsDetected = sections,
      generatedPins = generatedPins,
    )
  }

  fun getLiveDashboard(adminToken: String?, sectionFilter: String? = null): LiveDashboardSummary {
    val now = clock.nowMs()
    authenticateAdmin(adminToken, now)
    val exam = examRepository.getExamDefinition()
    val runtime = examRepository.getRuntimeState()
    val roster = rosterRepository.listRoster()
    val sessions = sessionRepository.listSessions()
    val submissions = if (exam != null) submissionRepository.listSubmissions(exam.examId) else emptyList()
    val alerts = teacherAlertRepository.listAlerts()
    val answeredCounts = if (exam != null) {
      roster.associate { entry ->
        val count = answerRepository.getAcceptedAnswers(exam.examId, entry.studentId)
          .count { it.payload.cleared != true }
        entry.studentId to count
      }
    } else {
      emptyMap()
    }
    val openHelpRequests = if (exam != null) {
      helpRequestRepository.listHelpRequestsForExam(exam.examId)
        .filter { it.status == HelpRequestStatus.OPEN }
    } else {
      emptyList()
    }
    return TeacherDashboardBuilder.buildDashboard(
      exam = exam,
      runtime = runtime,
      roster = roster,
      sessions = sessions,
      submissions = submissions,
      alerts = alerts,
      answeredCountByStudent = answeredCounts,
      nowMs = now,
      disconnectThresholdMs = config.heartbeatDisconnectThresholdMs,
      sectionFilter = sectionFilter,
      openHelpRequests = openHelpRequests,
    )
  }

  fun resetStudentPin(adminToken: String?, studentId: String, newPin: String): RosterEntry {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val trimmedPin = newPin.trim()
    if (trimmedPin.length !in 4..16) {
      throw validationFailedException("New student PIN must be 4-16 characters.")
    }
    val saltHex = pinHasher.newSaltHex()
    val hashHex = pinHasher.hashPin(trimmedPin, saltHex)

    val (updated, revokedSessions) = txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val nextEntry = entry.copy(
        pinSaltHex = saltHex,
        pinHashHex = hashHex,
        lockedByNotMe = false,
        failedLoginAttempts = 0,
        lockoutUntilMs = null,
        replacementApproved = true,
      )
      rosterRepository.upsert(nextEntry)
      teacherAlertRepository.resolveAlertsForStudent(studentId)

      val revoked = mutableListOf<StudentSession>()
      sessionRepository.listSessions()
        .filter { it.studentId == studentId && it.revokedAtMs == null }
        .forEach { sess ->
          val rev = sess.copy(revokedAtMs = now, revocationReason = SessionRevocationReason.TEACHER_RESET)
          sessionRepository.saveSession(rev)
          revoked.add(rev)
        }

      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "STUDENT_PIN_RESET",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Reset hashed PIN and revoked ${revoked.size} active session(s) for $studentId.",
      )
      nextEntry to revoked
    }

    revokedSessions.forEach { sess ->
      onLiveEvent(
        LiveDispatchEvent.SessionRevoked(
          sessionId = sess.sessionId,
          studentId = sess.studentId,
          reason = SessionRevocationReason.TEACHER_RESET,
        ),
      )
    }
    return updated
  }

  fun getResultsReport(adminToken: String?, sectionFilter: String? = null): ExamResultsReport {
    val now = clock.nowMs()
    authenticateAdmin(adminToken, now)
    val exam = examRepository.getExamDefinition()
    val roster = rosterRepository.listRoster()
    val sessions = sessionRepository.listSessions()
    val acceptedByStudent = if (exam != null) {
      roster.associate { entry ->
        entry.studentId to answerRepository.getAcceptedAnswers(exam.examId, entry.studentId)
      }
    } else {
      emptyMap()
    }
    val submissionsByStudent = if (exam != null) {
      submissionRepository.listSubmissions(exam.examId).associateBy { it.studentId }
    } else {
      emptyMap()
    }
    return ExamGradingEngine.grade(
      exam = exam,
      roster = roster,
      sessions = sessions,
      acceptedAnswersByStudent = acceptedByStudent,
      submissionsByStudent = submissionsByStudent,
      gradedAtMs = now,
      sectionFilter = sectionFilter,
    )
  }

  fun regradeQuestion(adminToken: String?, request: RegradeRequest): ExamResultsReport {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    txRunner.runInTransaction {
      val exam = examRepository.getExamDefinition()
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
        )
      val (updatedExam, record) = try {
        TeacherDashboardBuilder.applyRegrade(exam, request, adminId, now)
      } catch (e: IllegalArgumentException) {
        throw validationFailedException(e.message ?: "Invalid regrade request.")
      }
      examRepository.saveExamDefinition(updatedExam)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_REGRADED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Regrade v${record.version} on ${record.questionId} (${record.action.name}): ${record.reason}",
      )
    }
    return getResultsReport(adminToken)
  }

  fun exportResultsCsv(adminToken: String?, sectionFilter: String? = null): String {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val report = getResultsReport(adminToken, sectionFilter)
    val csv = ResultsCsvExporter.exportResultsCsv(report)
    txRunner.runInTransaction {
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "RESULTS_CSV_EXPORTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exported results CSV for exam=${report.examId ?: "none"} rows=${report.studentResults.size} regradeV=${report.regradeVersion}.",
      )
    }
    return csv
  }

  fun createMakeUpExam(adminToken: String?, request: MakeUpExamRequest): MakeUpExamResult {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val cleanTitle = request.newTitle.trim()
    val cleanJoinCode = request.newJoinCode.trim().uppercase().filter { it.isLetterOrDigit() }
    val cleanSection = request.sectionName?.trim()?.take(64)?.takeIf { it.isNotEmpty() }

    if (cleanTitle.length !in 2..120) {
      throw validationFailedException("Make-up exam title must be 2-120 characters.")
    }
    if (cleanJoinCode.length !in 4..16) {
      throw validationFailedException("Make-up join code must be 4-16 alphanumeric characters.")
    }
    if (request.durationMinutes !in 1..480) {
      throw validationFailedException("Make-up duration must be 1-480 minutes.")
    }

    val existingExam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "No source exam loaded for make-up creation.", retryable = false),
      )
    val runtime = examRepository.getRuntimeState()
    if (runtime.status == ExamStatus.ACTIVE || runtime.status == ExamStatus.PAUSED) {
      throw EngineException(
        httpStatus = 409,
        error = ErrorResponse(
          ErrorCode.VALIDATION_FAILED,
          "End the active exam before creating a make-up session.",
          retryable = false,
        ),
      )
    }

    val existingRoster = rosterRepository.listRoster()
    val submissions = submissionRepository.listSubmissions(existingExam.examId)
      .map { it.studentId }
      .toSet()

    val selectedStudents: List<RosterEntry> = if (request.studentIds.isNotEmpty()) {
      val requestedSet = request.studentIds.map { it.trim() }.toSet()
      existingRoster.filter { it.studentId in requestedSet }
    } else {
      // Default to absent / unsubmitted students from the previous sitting.
      existingRoster.filter { it.studentId !in submissions }
    }

    if (selectedStudents.isEmpty()) {
      throw validationFailedException(
        "No eligible students found for make-up exam (provide studentIds or ensure at least one student did not submit).",
      )
    }

    val generatedPins = mutableListOf<GeneratedStudentPin>()
    val freshRoster = selectedStudents.map { entry ->
      val pin = generateRandomNumericPin(6)
      val saltHex = pinHasher.newSaltHex()
      val hashHex = pinHasher.hashPin(pin, saltHex)
      val targetSection = cleanSection ?: entry.section
      generatedPins.add(
        GeneratedStudentPin(
          studentId = entry.studentId,
          displayName = entry.displayName,
          section = targetSection,
          pin = pin,
        ),
      )
      RosterEntry(
        studentId = entry.studentId,
        displayName = entry.displayName,
        pinHashHex = hashHex,
        pinSaltHex = saltHex,
        section = targetSection,
      )
    }

    val newExamId = request.newExamId?.trim()?.takeIf { it.isNotEmpty() }
      ?: "${existingExam.examId}_makeup_${UUID.randomUUID().toString().replace("-", "").take(6)}"

    val makeUpExam = existingExam.copy(
      examId = newExamId,
      title = cleanTitle,
      joinCode = cleanJoinCode,
      defaultDurationMs = request.durationMinutes * 60_000L,
      shuffleQuestions = request.shuffleQuestions,
      shuffleOptions = request.shuffleOptions,
      sectionName = cleanSection,
      isPracticeMode = request.isPracticeMode,
      parentExamId = existingExam.examId,
      regradeVersion = 0,
      regradeHistory = emptyList(),
    )

    txRunner.runInTransaction {
      examRepository.resetForMakeUpExam(makeUpExam, freshRoster)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "MAKEUP_EXAM_CREATED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Created make-up exam $newExamId from ${existingExam.examId} for ${freshRoster.size} student(s).",
      )
    }

    onLiveEvent(LiveDispatchEvent.ExamStatusBroadcast(ExamStatus.NOT_STARTED, null, now))

    return MakeUpExamResult(
      examId = makeUpExam.examId,
      title = makeUpExam.title,
      joinCode = makeUpExam.joinCode,
      sectionName = makeUpExam.sectionName,
      parentExamId = makeUpExam.parentExamId,
      studentCount = freshRoster.size,
      generatedPins = generatedPins,
    )
  }

  // -------------------------------------------------------------------------
  // Tier 1 Teacher Operations (all strictly gated by authenticateAdmin)
  // -------------------------------------------------------------------------

  fun getStudentReview(
    adminToken: String?,
    studentId: String,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ): StudentReview {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val exam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
      )
    val student = rosterRepository.findByStudentId(studentId)
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
      )
    val submission = submissionRepository.findSubmissionByStudent(exam.examId, studentId)
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Student has no submission yet.", retryable = false),
      )
    val acceptedAnswers = answerRepository.getAcceptedAnswers(exam.examId, studentId)
    val review = StudentReviewBuilder.buildStudentReview(
      exam = exam,
      student = student,
      submission = submission,
      acceptedAnswers = acceptedAnswers,
      includeCorrectAnswers = includeCorrectAnswers,
      includeScore = includeScore,
    )
    txRunner.runInTransaction {
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "STUDENT_REVIEW_VIEWED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Prepared review for $studentId (includeCorrect=$includeCorrectAnswers, includeScore=$includeScore).",
      )
    }
    return review
  }

  fun sendTeacherMessage(
    adminToken: String?,
    request: TeacherMessageCreate,
  ): TeacherMessageSent {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)

    // Strip ISO control characters and trim; preserve plain text literally (never interpret HTML/Markdown).
    val sanitizedText = buildString(request.text.length) {
      for (ch in request.text) {
        if (!ch.isISOControl()) {
          append(ch)
        }
      }
    }.trim()
    if (sanitizedText.isEmpty() || sanitizedText.length > MAX_TEACHER_MESSAGE_LENGTH) {
      throw validationFailedException(
        "Message text must be between 1 and $MAX_TEACHER_MESSAGE_LENGTH plain-text characters.",
      )
    }

    val exam = examRepository.getExamDefinition()
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
      )
    val runtime = examRepository.getRuntimeState()
    when (runtime.status) {
      ExamStatus.ENDED ->
        throw examStateException(ErrorCode.EXAM_ENDED, "Cannot send messages after the exam has ended.")
      ExamStatus.NOT_STARTED ->
        throw examStateException(ErrorCode.EXAM_NOT_STARTED, "Start the exam before sending student messages.")
      ExamStatus.ACTIVE, ExamStatus.PAUSED -> Unit
    }

    val roster = rosterRepository.listRoster()
    val targetSection: String?
    val targetStudentId: String?
    val recipientCount: Int
    val targetAuditLabel: String

    when (request.target.type) {
      MessageTargetType.ALL -> {
        targetSection = null
        targetStudentId = null
        recipientCount = roster.size
        targetAuditLabel = "ALL"
      }
      MessageTargetType.SECTION -> {
        val rawSec = request.target.section?.trim().orEmpty()
        if (rawSec.isEmpty()) {
          throw validationFailedException("Target section is required when target type is SECTION.")
        }
        val matching = roster.filter { it.section.trim().equals(rawSec, ignoreCase = true) }
        if (matching.isEmpty()) {
          throw validationFailedException("Section '$rawSec' was not found in the roster.")
        }
        targetSection = matching.first().section.trim()
        targetStudentId = null
        recipientCount = matching.size
        targetAuditLabel = "SECTION:$targetSection"
      }
      MessageTargetType.STUDENT -> {
        val rawSid = request.target.studentId?.trim().orEmpty()
        if (rawSid.isEmpty()) {
          throw validationFailedException("Target studentId is required when target type is STUDENT.")
        }
        val student = roster.firstOrNull { it.studentId == rawSid }
          ?: throw validationFailedException("Student '$rawSid' was not found in the roster.")
        targetSection = null
        targetStudentId = student.studentId
        recipientCount = 1
        targetAuditLabel = "STUDENT:${student.studentId}"
      }
    }

    val rateDecision = teacherMessageRateLimiter.checkAndConsume("teacher_broadcast", now)
    if (!rateDecision.allowed) {
      throw rateLimitedException(rateDecision.retryAfterMs)
    }

    val saved = txRunner.runInTransaction {
      val freshRuntime = examRepository.getRuntimeState()
      if (freshRuntime.status == ExamStatus.ENDED) {
        throw examStateException(ErrorCode.EXAM_ENDED, "Cannot send messages after the exam has ended.")
      }
      if (freshRuntime.status == ExamStatus.NOT_STARTED) {
        throw examStateException(ErrorCode.EXAM_NOT_STARTED, "Start the exam before sending student messages.")
      }
      val stored = teacherMessageRepository.saveMessage(
        TeacherMessageRecord(
          messageSeq = 0,
          examId = exam.examId,
          targetType = request.target.type,
          targetSection = targetSection,
          targetStudentId = targetStudentId,
          text = sanitizedText,
          severity = request.severity,
          sentAtMs = now,
        ),
      )
      // Audit stores sequence number and target only — never message text.
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "TEACHER_MESSAGE_SENT",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Sent messageSeq=${stored.messageSeq} severity=${stored.severity.name} target=$targetAuditLabel recipients=$recipientCount.",
      )
      stored
    }

    onLiveEvent(LiveDispatchEvent.TeacherMessageBroadcast(saved))

    return TeacherMessageSent(
      messageSeq = saved.messageSeq,
      recipientCount = recipientCount,
    )
  }

  fun listHelpRequests(
    adminToken: String?,
    statusFilter: String = "OPEN",
  ): HelpRequestList {
    val now = clock.nowMs()
    authenticateAdmin(adminToken, now)
    val normalized = statusFilter.trim().uppercase()
    if (normalized !in setOf("OPEN", "RESOLVED", "ALL")) {
      throw validationFailedException("Invalid help request status filter '$statusFilter'. Use OPEN, RESOLVED, or ALL.")
    }
    val exam = examRepository.getExamDefinition() ?: return HelpRequestList(emptyList())
    val rosterById = rosterRepository.listRoster().associateBy { it.studentId }
    val rows = helpRequestRepository.listHelpRequestsForExam(exam.examId)
      .filter { rec ->
        when (normalized) {
          "OPEN" -> rec.status == HelpRequestStatus.OPEN
          "RESOLVED" -> rec.status == HelpRequestStatus.RESOLVED
          else -> true
        }
      }
      .sortedWith(compareBy<HelpRequestRecord> { it.createdAtMs }.thenBy { it.requestId })
      .map { rec ->
        val student = rosterById[rec.studentId]
        HelpRequestRow(
          requestId = rec.requestId,
          studentId = rec.studentId,
          displayName = student?.displayName ?: rec.studentId,
          section = student?.section.orEmpty(),
          kind = rec.kind,
          status = rec.status,
          createdAtMs = rec.createdAtMs,
          resolvedAtMs = rec.resolvedAtMs,
        )
      }
    return HelpRequestList(requests = rows)
  }

  fun resolveHelpRequest(adminToken: String?, requestId: String): HelpRequestRow {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    val cleanId = requestId.trim()
    return txRunner.runInTransaction {
      val existing = helpRequestRepository.findByRequestId(cleanId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Help request not found.", retryable = false),
        )
      val updated = if (existing.status == HelpRequestStatus.RESOLVED) {
        existing
      } else {
        teacherAlertRepository.listAlerts()
          .filter { it.studentId == existing.studentId && it.type == TeacherAlertType.HELP_REQUEST && !it.resolved }
          .forEach { teacherAlertRepository.saveAlert(it.copy(resolved = true)) }
        auditRepository.appendAudit(
          timestampMs = now,
          eventType = "HELP_REQUEST_RESOLVED",
          actorType = "TEACHER_ADMIN",
          actorId = adminId,
          summary = "Resolved help request ${existing.requestId} for ${existing.studentId}.",
        )
        existing.copy(status = HelpRequestStatus.RESOLVED, resolvedAtMs = now).also {
          helpRequestRepository.saveHelpRequest(it)
        }
      }
      val student = rosterRepository.findByStudentId(existing.studentId)
      HelpRequestRow(
        requestId = updated.requestId,
        studentId = updated.studentId,
        displayName = student?.displayName ?: updated.studentId,
        section = student?.section.orEmpty(),
        kind = updated.kind,
        status = updated.status,
        createdAtMs = updated.createdAtMs,
        resolvedAtMs = updated.resolvedAtMs,
      )
    }
  }

  fun getQuestionCsvTemplate(adminToken: String?): String {
    authenticateAdmin(adminToken, clock.nowMs())
    return QuestionCsvParser.sampleQuestionTemplateCsv()
  }

  fun importQuestionsCsv(
    adminToken: String?,
    request: QuestionCsvImportRequest,
  ): QuestionCsvImportResult {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)

    val currentRuntime = examRepository.getRuntimeState()
    if (currentRuntime.status != ExamStatus.NOT_STARTED) {
      throw EngineException(
        httpStatus = 409,
        error = ErrorResponse(
          ErrorCode.VALIDATION_FAILED,
          "Questions can only be imported before the exam starts (status must be NOT_STARTED).",
          retryable = false,
        ),
      )
    }

    val parsed = QuestionCsvParser.parse(request.csvText)
    if (parsed.errors.isNotEmpty()) {
      return QuestionCsvImportResult(
        dryRun = request.dryRun,
        importedCount = 0,
        errors = parsed.errors,
        warnings = parsed.warnings,
      )
    }

    if (request.dryRun) {
      return QuestionCsvImportResult(
        dryRun = true,
        importedCount = parsed.questions.size,
        errors = emptyList(),
        warnings = parsed.warnings,
      )
    }

    txRunner.runInTransaction {
      val freshRuntime = examRepository.getRuntimeState()
      if (freshRuntime.status != ExamStatus.NOT_STARTED) {
        throw EngineException(
          httpStatus = 409,
          error = ErrorResponse(
            ErrorCode.VALIDATION_FAILED,
            "Questions can only be imported before the exam starts (status must be NOT_STARTED).",
            retryable = false,
          ),
        )
      }
      val existing = examRepository.getExamDefinition()
      val updatedExam = if (existing != null) {
        existing.copy(questions = parsed.questions)
      } else {
        ExamDefinition(
          examId = "exam_${UUID.randomUUID().toString().replace("-", "").take(8)}",
          title = "Imported Exam",
          joinCode = generateRandomJoinCode(DEFAULT_JOIN_CODE_LENGTH, secureRandom),
          defaultDurationMs = 60 * 60_000L,
          questions = parsed.questions,
        )
      }
      examRepository.saveExamDefinition(updatedExam)
      // Audit records only question count and exam ID — never CSV file contents or answer keys.
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "QUESTIONS_CSV_IMPORTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Imported ${parsed.questions.size} question(s) from CSV into exam ${updatedExam.examId}.",
      )
    }

    return QuestionCsvImportResult(
      dryRun = false,
      importedCount = parsed.questions.size,
      errors = emptyList(),
      warnings = parsed.warnings,
    )
  }

  private fun generateRandomNumericPin(digits: Int): String {
    val sb = StringBuilder(digits)
    repeat(digits) {
      sb.append(secureRandom.nextInt(10))
    }
    return sb.toString()
  }

  // -------------------------------------------------------------------------
  // Internal helpers
  // -------------------------------------------------------------------------

  private fun authenticateStudent(bearerToken: String?, nowMs: Long): StudentSession {
    val rawToken = extractBearerToken(bearerToken)
      ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
    val tokenHash = TokenGenerator.hashTokenHex(rawToken)

    if (adminCredentialRepository.findAdminByTokenHash(tokenHash) != null) {
      throw EngineException(
        httpStatus = 403,
        error = ErrorResponse(
          code = ErrorCode.FORBIDDEN,
          message = "Student token required.",
          retryable = false,
        ),
      )
    }

    val session = sessionRepository.findSessionByTokenHash(tokenHash)
      ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)

    if (session.revokedAtMs != null) {
      throw unauthorizedException(ErrorCode.SESSION_REVOKED)
    }
    if (session.tokenExpiresAtMs <= nowMs) {
      throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
    }
    return session
  }

  private fun authenticateAdmin(bearerToken: String?, nowMs: Long): String {
    val rawToken = extractBearerToken(bearerToken)
      ?: throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Teacher authorization required.",
          retryable = false,
        ),
      )
    val tokenHash = TokenGenerator.hashTokenHex(rawToken)

    val adminRecord = adminCredentialRepository.findAdminByTokenHash(tokenHash)
    if (adminRecord == null) {
      val studentSession = sessionRepository.findSessionByTokenHash(tokenHash)
      if (studentSession != null) {
        txRunner.runInTransaction {
          auditRepository.appendAudit(
            timestampMs = nowMs,
            eventType = "STUDENT_TOKEN_REJECTED_ON_ADMIN",
            actorType = "STUDENT",
            actorId = studentSession.studentId,
            summary = "Rejected student session token on teacher/admin operation.",
          )
        }
      }
      throw EngineException(
        httpStatus = 403,
        error = ErrorResponse(
          code = ErrorCode.FORBIDDEN,
          message = "Teacher authorization required.",
          retryable = false,
        ),
      )
    }
    if (adminRecord.revoked || adminRecord.expiresAtMs <= nowMs) {
      throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
    }
    return adminRecord.adminId
  }

  private fun extractBearerToken(headerOrToken: String?): String? {
    if (headerOrToken.isNullOrBlank()) return null
    val trimmed = headerOrToken.trim()
    return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
      trimmed.substring(7).trim().takeIf { it.isNotEmpty() }
    } else {
      trimmed
    }
  }

  private fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

  private fun handleFailedPinAttempt(entry: RosterEntry, nowMs: Long, clientKey: String): Nothing {
    failedLoginClientLimiter.record(clientKey, nowMs)
    val updated = txRunner.runInTransaction {
      val fresh = rosterRepository.findByStudentId(entry.studentId) ?: entry
      val attempts = fresh.failedLoginAttempts + 1
      val lockedUntil = if (attempts >= config.maxFailedPinAttempts) {
        nowMs + config.accountLockoutDurationMs
      } else {
        null
      }
      val nextEntry = fresh.copy(
        failedLoginAttempts = attempts,
        lockoutUntilMs = lockedUntil,
      )
      rosterRepository.upsert(nextEntry)
      if (lockedUntil != null) {
        teacherAlertRepository.saveAlert(
          TeacherAlert(
            alertId = "alt_${UUID.randomUUID().toString().replace("-", "").take(12)}",
            type = TeacherAlertType.ACCOUNT_LOCKED,
            studentId = fresh.studentId,
            message = "Student ${fresh.studentId} login temporarily locked after $attempts failed PIN attempts from client $clientKey.",
            createdAtMs = nowMs,
          ),
        )
        auditRepository.appendAudit(
          timestampMs = nowMs,
          eventType = "LOGIN_LOCKED",
          actorType = "STUDENT",
          actorId = fresh.studentId,
          summary = "Account locked after $attempts failed attempts from client $clientKey.",
        )
      } else {
        auditRepository.appendAudit(
          timestampMs = nowMs,
          eventType = "LOGIN_FAILED",
          actorType = "STUDENT",
          actorId = fresh.studentId,
          summary = "Failed login attempt ($attempts/${config.maxFailedPinAttempts}) from client $clientKey.",
        )
      }
      nextEntry
    }

    if (updated.lockoutUntilMs != null) {
      throw EngineException(
        httpStatus = 401,
        error = ErrorResponse(
          code = ErrorCode.ACCOUNT_LOCKED,
          message = "Too many incorrect attempts. Try again later or ask your teacher.",
          retryable = true,
          retryAfterMs = config.accountLockoutDurationMs,
        ),
      )
    }
    throw invalidCredentialsException()
  }

  private fun createAndCommitSubmission(
    examId: String,
    studentId: String,
    sessionId: String,
    idempotencyKey: String,
    nowMs: Long,
    serverFinalized: Boolean,
  ): SubmissionRecord {
    val acceptedList = answerRepository.getAcceptedAnswers(examId, studentId)
    val acceptedMap = acceptedList.associate { it.questionId to it.payload }
    val answersSha256Hex = CanonicalJson.computeAnswersSha256Hex(acceptedMap)
    val submissionId = "sub_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val receiptId = "rcpt_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val signingKeyPair = requireReceiptKeyPair(allowCreate = false)
    val receipt = ReceiptSigner.signReceipt(
      keyPair = signingKeyPair,
      receiptId = receiptId,
      examId = examId,
      studentId = studentId,
      submissionId = submissionId,
      serverTimestampMs = nowMs,
      answersSha256Hex = answersSha256Hex,
      serverFinalized = serverFinalized,
    )
    val record = SubmissionRecord(
      submissionId = submissionId,
      receiptId = receiptId,
      examId = examId,
      studentId = studentId,
      sessionId = sessionId,
      idempotencyKey = idempotencyKey,
      serverTimestampMs = nowMs,
      answersSha256Hex = answersSha256Hex,
      serverFinalized = serverFinalized,
      receipt = receipt,
    )
    submissionRepository.saveSubmission(record)
    auditRepository.appendAudit(
      timestampMs = nowMs,
      eventType = if (serverFinalized) "SERVER_FINALIZED_SUBMISSION" else "SUBMISSION_RECORDED",
      actorType = if (serverFinalized) "SERVER" else "STUDENT",
      actorId = studentId,
      summary = "Committed submission $submissionId receipt $receiptId serverFinalized=$serverFinalized.",
    )
    return record
  }

  private fun buildSessionState(session: StudentSession, nowMs: Long): SessionState {
    val runtime = examRepository.getRuntimeState()
    val rosterEntry = rosterRepository.findByStudentId(session.studentId)
    val accepted = answerRepository.getAcceptedAnswers(session.examId, session.studentId)
    val submissionRecord = submissionRepository.findSubmissionByStudent(session.examId, session.studentId)
    val submissionResult = submissionRecord?.let {
      SubmissionResult(state = SubmissionState.SUBMITTED, receipt = it.receipt)
    }
    return SessionState(
      sessionId = session.sessionId,
      identityConfirmed = session.identityConfirmed,
      examStatus = runtime.status,
      serverTimeMs = nowMs,
      studentDeadlineMs = computeStudentDeadlineMs(runtime, rosterEntry),
      lastAcceptedSequence = session.lastAcceptedSequence,
      acceptedAnswers = accepted,
      submission = submissionResult,
    )
  }

  private fun computeStudentDeadlineMs(
    runtime: ExamRuntimeState,
    rosterEntry: RosterEntry?,
  ): Long? {
    val base = runtime.baseDeadlineMs ?: return null
    val extra = rosterEntry?.extraTimeMs ?: 0L
    return base + extra
  }

  private fun computeStudentOrder(exam: ExamDefinition): Pair<List<String>, Map<String, List<String>>> {
    val qIds = exam.questions.map { it.questionId }
    val questionOrder = if (exam.shuffleQuestions) qIds.shuffled(secureRandom) else qIds
    val optionOrders = LinkedHashMap<String, List<String>>()
    for (q in exam.questions) {
      val optIds = q.options?.map { it.optionId } ?: emptyList()
      if (optIds.isNotEmpty()) {
        optionOrders[q.questionId] =
          if (exam.shuffleOptions) optIds.shuffled(secureRandom) else optIds
      }
    }
    return questionOrder to optionOrders
  }

  private fun ServerQuestion.toStudentQuestionPayload(optionOrder: List<String>?): QuestionPayload {
    val orderedOptions = if (options == null) {
      null
    } else if (optionOrder != null) {
      val byId = options.associateBy { it.optionId }
      optionOrder.mapNotNull { byId[it] }.map {
        OptionPayload(optionId = it.optionId, text = it.text, assetId = it.assetId)
      }
    } else {
      options.map {
        OptionPayload(optionId = it.optionId, text = it.text, assetId = it.assetId)
      }
    }
    return QuestionPayload(
      questionId = questionId,
      type = type,
      prompt = prompt,
      points = points,
      assetIds = assetIds,
      options = orderedOptions,
    )
  }

  private fun validateLoginRequest(request: LoginRequest) {
    if (request.joinCode.length !in 4..16 ||
      request.studentId.isBlank() || request.studentId.length > 64 ||
      request.pin.length !in 4..16 ||
      request.clientApiVersion < 1 ||
      (request.appVersion != null && request.appVersion.length > 32)
    ) {
      throw validationFailedException("Login request failed validation.")
    }
  }

  private fun validateAnswerPayload(question: ServerQuestion?, payload: AnswerPayload): String? {
    if (question == null) return "Unknown questionId"
    val cleared = payload.cleared == true
    return when (payload) {
      is SingleChoicePayload -> {
        if (question.type != QuestionType.SINGLE_CHOICE) return "Question type mismatch"
        if (cleared) return null
        val selected = payload.selected ?: return "Missing selected option"
        val validIds = question.options?.map { it.optionId }?.toSet().orEmpty()
        if (selected !in validIds) "Unknown optionId" else null
      }
      is MultipleSelectPayload -> {
        if (question.type != QuestionType.MULTIPLE_SELECT) return "Question type mismatch"
        if (cleared) return null
        val selected = payload.selected ?: return "Missing selected options"
        if (selected.distinct().size != selected.size) return "Duplicate optionIds"
        val validIds = question.options?.map { it.optionId }?.toSet().orEmpty()
        if (selected.any { it !in validIds }) "Unknown optionId" else null
      }
      is TrueFalsePayload -> {
        if (question.type != QuestionType.TRUE_FALSE) return "Question type mismatch"
        if (cleared) return null
        if (payload.value == null) "Missing boolean value" else null
      }
      is ShortAnswerPayload -> {
        if (question.type != QuestionType.SHORT_ANSWER) return "Question type mismatch"
        if (cleared) return null
        val text = payload.text ?: return "Missing text"
        if (text.length > 5000) "Short answer exceeds 5000 characters" else null
      }
    }
  }

  private fun requireIdentityConfirmed(session: StudentSession) {
    if (!session.identityConfirmed) {
      throw EngineException(
        httpStatus = 403,
        error = ErrorResponse(
          code = ErrorCode.IDENTITY_NOT_CONFIRMED,
          message = "Please confirm your identity first.",
          retryable = false,
        ),
      )
    }
  }

  private fun requireExamEligibleForQuestions(status: ExamStatus) {
    when (status) {
      ExamStatus.NOT_STARTED -> throw examStateException(ErrorCode.EXAM_NOT_STARTED, "Exam has not started yet.")
      ExamStatus.PAUSED -> throw examStateException(ErrorCode.EXAM_PAUSED, "Exam is currently paused.")
      ExamStatus.ENDED -> throw examStateException(ErrorCode.EXAM_ENDED, "Exam has ended.")
      ExamStatus.ACTIVE -> Unit
    }
  }

  private fun requireExamAcceptingAnswers(status: ExamStatus) {
    requireExamEligibleForQuestions(status)
  }

  private fun examStateException(code: ErrorCode, message: String) =
    EngineException(
      httpStatus = 409,
      error = ErrorResponse(code = code, message = message, retryable = code == ErrorCode.EXAM_PAUSED),
    )

  private fun invalidCredentialsException() =
    EngineException(
      httpStatus = 401,
      error = ErrorResponse(
        code = ErrorCode.INVALID_CREDENTIALS,
        message = "Student ID or PIN is not correct.",
        retryable = false,
      ),
    )

  private fun unauthorizedException(code: ErrorCode) =
    EngineException(
      httpStatus = 401,
      error = ErrorResponse(
        code = code,
        message = "Please sign in again.",
        retryable = false,
      ),
    )

  private fun validationFailedException(message: String) =
    EngineException(
      httpStatus = 422,
      error = ErrorResponse(
        code = ErrorCode.VALIDATION_FAILED,
        message = message,
        retryable = false,
      ),
    )

  private fun rateLimitedException(retryAfterMs: Long): EngineException {
    val seconds = ceil(retryAfterMs / 1000.0).toInt().coerceAtLeast(1)
    return EngineException(
      httpStatus = 429,
      error = ErrorResponse(
        code = ErrorCode.RATE_LIMITED,
        message = "Too many requests. Please wait a moment and try again.",
        retryable = true,
        retryAfterMs = retryAfterMs,
      ),
      retryAfterSeconds = seconds,
    )
  }

  companion object {
    private const val DUMMY_SALT_HEX = "00112233445566778899aabbccddeeff"
    private const val DUMMY_HASH_HEX = "0000000000000000000000000000000000000000000000000000000000000000"
    private const val JOIN_CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val DEFAULT_JOIN_CODE_LENGTH = 6
    const val MAX_IDENTIFIER_LENGTH = 128
    const val MAX_STUDENT_MESSAGES_PAGE = 50
    const val MAX_TEACHER_MESSAGE_LENGTH = 280
    val ALLOWED_ASSET_MIME_TYPES: Set<String> = setOf("image/png", "image/jpeg", "image/webp")

    fun generateRandomJoinCode(
      length: Int = DEFAULT_JOIN_CODE_LENGTH,
      random: SecureRandom = SecureRandom(),
    ): String {
      require(length in 4..16) { "Join code length must be between 4 and 16." }
      val sb = StringBuilder(length)
      repeat(length) {
        sb.append(JOIN_CODE_ALPHABET[random.nextInt(JOIN_CODE_ALPHABET.length)])
      }
      return sb.toString()
    }

    fun normalizeAllowedAssetMimeType(rawContentType: String?): String? {
      val normalized = rawContentType?.substringBefore(';')?.trim()?.lowercase() ?: return null
      return normalized.takeIf { it in ALLOWED_ASSET_MIME_TYPES }
    }

    fun isValidBoundedIdentifier(
      value: String,
      maxLength: Int = MAX_IDENTIFIER_LENGTH,
    ): Boolean {
      if (value.isBlank() || value.length > maxLength) return false
      return value.none { ch -> ch.code < 0x20 || ch.code == 0x7F }
    }
  }
}
