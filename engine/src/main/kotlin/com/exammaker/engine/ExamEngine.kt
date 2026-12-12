package com.exammaker.engine

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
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
import com.exammaker.engine.model.HelloResponse
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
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
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.StudentSummary
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.SubmissionState
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherAlertType
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.persistence.AdminCredentialRepository
import com.exammaker.engine.persistence.AnswerRepository
import com.exammaker.engine.persistence.AuditRepository
import com.exammaker.engine.persistence.ExamRepository
import com.exammaker.engine.persistence.LifecycleEventRepository
import com.exammaker.engine.persistence.RosterRepository
import com.exammaker.engine.persistence.SessionRepository
import com.exammaker.engine.persistence.SubmissionRepository
import com.exammaker.engine.persistence.TeacherAlertRepository
import com.exammaker.engine.persistence.TransactionRunner
import com.exammaker.engine.policy.Clock
import com.exammaker.engine.policy.EngineSecurityConfig
import com.exammaker.engine.policy.LateAnswerPolicy
import com.exammaker.engine.policy.RejectAfterDeadlinePolicy
import com.exammaker.engine.policy.SlidingWindowRateLimiter
import com.exammaker.engine.policy.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlin.math.ceil

class EngineException(
  val httpStatus: Int,
  val error: ErrorResponse,
  val retryAfterSeconds: Int? = null,
) : RuntimeException(error.message)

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
    val studentLimit = loginStudentRateLimiter.checkAndConsume(request.studentId, now)
    if (!studentLimit.allowed) {
      throw rateLimitedException(studentLimit.retryAfterMs)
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

    if (entry.lockedByNotMe) {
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

    return txRunner.runInTransaction {
      val freshEntry = rosterRepository.findByStudentId(request.studentId)
        ?: throw invalidCredentialsException()
      val cleanedEntry = freshEntry.copy(
        failedLoginAttempts = 0,
        lockoutUntilMs = null,
      )

      val existingSession = sessionRepository.findActiveSessionByStudentId(freshEntry.studentId, now)
      if (existingSession != null) {
        if (!freshEntry.replacementApproved) {
          auditRepository.appendAudit(
            timestampMs = now,
            eventType = "LOGIN_CONFLICT_SESSION_EXISTS",
            actorType = "STUDENT",
            actorId = freshEntry.studentId,
            summary = "Login blocked because an active session already exists.",
          )
          throw EngineException(
            httpStatus = 409,
            error = ErrorResponse(
              code = ErrorCode.SESSION_EXISTS,
              message = "A session is already active. Ask your teacher to approve replacement.",
              retryable = false,
            ),
          )
        }
        sessionRepository.saveSession(
          existingSession.copy(
            revokedAtMs = now,
            revocationReason = SessionRevocationReason.REPLACED,
          ),
        )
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

      LoginResponse(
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
    }
  }

  fun confirmIdentity(bearerToken: String?): SessionState {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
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
    txRunner.runInTransaction {
      val current = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      sessionRepository.saveSession(
        current.copy(
          revokedAtMs = now,
          revocationReason = SessionRevocationReason.NOT_ME,
        ),
      )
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
    }
  }

  fun getSessionState(bearerToken: String?): SessionState {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    return buildSessionState(session, now)
  }

  fun getExam(bearerToken: String?): ExamPayload {
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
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
    requireIdentityConfirmed(session)
    if (assetId.isBlank() || assetId.length > 128 || assetId.contains("..") || assetId.contains('/') || assetId.contains('\\')) {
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
    return exam.assets[assetId]
      ?: throw EngineException(
        httpStatus = 404,
        error = ErrorResponse(ErrorCode.NOT_FOUND, "Asset not found.", retryable = false),
      )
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
    if (request.sessionId.isBlank() || request.lastKnownSequence < 0) {
      throw validationFailedException("Invalid heartbeat payload.")
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
    if (request.sessionId != session.sessionId) {
      throw validationFailedException("Session ID mismatch.")
    }
    return txRunner.runInTransaction {
      val freshSession = sessionRepository.findSessionById(session.sessionId)
        ?: throw unauthorizedException(ErrorCode.SESSION_EXPIRED)
      sessionRepository.saveSession(freshSession.copy(lastHeartbeatAtMs = now))
      val runtime = examRepository.getRuntimeState()
      val rosterEntry = rosterRepository.findByStudentId(freshSession.studentId)
      HeartbeatResponse(
        serverTimeMs = now,
        examStatus = runtime.status,
        studentDeadlineMs = computeStudentDeadlineMs(runtime, rosterEntry),
      )
    }
  }

  fun submitExam(bearerToken: String?, request: SubmissionRequest): SubmissionResult {
    if (request.sessionId.isBlank() || request.idempotencyKey.isBlank()) {
      throw validationFailedException("Missing sessionId or idempotencyKey.")
    }
    val now = clock.nowMs()
    val session = authenticateStudent(bearerToken, now)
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
    txRunner.runInTransaction {
      for (event in request.events) {
        if (event.eventId.isBlank()) {
          throw validationFailedException("Lifecycle eventId must not be blank.")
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
  // Teacher / Admin Operations (MUST reject student tokens!)
  // -------------------------------------------------------------------------

  fun startExam(adminToken: String?, durationOverrideMs: Long? = null): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    // Fail closed BEFORE transitioning exam state if the persistent receipt signing key cannot load.
    requireReceiptKeyPair(allowCreate = true)
    return txRunner.runInTransaction {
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
      val next = ExamRuntimeState(
        status = ExamStatus.ACTIVE,
        startedAtMs = now,
        baseDeadlineMs = now + duration,
      )
      examRepository.saveRuntimeState(next)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_STARTED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam ${exam.examId} started with duration ${duration}ms.",
      )
      next
    }
  }

  fun pauseExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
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
      val next = current.copy(status = ExamStatus.PAUSED, pausedAtMs = now)
      examRepository.saveRuntimeState(next)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_PAUSED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam paused.",
      )
      next
    }
  }

  fun resumeExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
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
      val next = current.copy(
        status = ExamStatus.ACTIVE,
        pausedAtMs = null,
        totalPausedMs = current.totalPausedMs + pausedDuration,
        baseDeadlineMs = current.baseDeadlineMs?.plus(pausedDuration),
      )
      examRepository.saveRuntimeState(next)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_RESUMED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam resumed after ${pausedDuration}ms pause.",
      )
      next
    }
  }

  fun endExam(adminToken: String?): ExamRuntimeState {
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
      val exam = examRepository.getExamDefinition()
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "No exam loaded.", retryable = false),
        )
      val current = examRepository.getRuntimeState()
      if (current.status == ExamStatus.ENDED) {
        return@runInTransaction current
      }
      val next = current.copy(status = ExamStatus.ENDED, endedAtMs = now)
      examRepository.saveRuntimeState(next)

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

      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "EXAM_ENDED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Exam ${exam.examId} ended and confirmed unsubmitted students finalized by server.",
      )
      next
    }
  }

  fun extendStudentDeadline(adminToken: String?, studentId: String, additionalMs: Long): RosterEntry {
    require(additionalMs > 0) { "Extension must be positive" }
    val now = clock.nowMs()
    val adminId = authenticateAdmin(adminToken, now)
    return txRunner.runInTransaction {
      val entry = rosterRepository.findByStudentId(studentId)
        ?: throw EngineException(
          httpStatus = 404,
          error = ErrorResponse(ErrorCode.NOT_FOUND, "Student not found.", retryable = false),
        )
      val updated = entry.copy(extraTimeMs = entry.extraTimeMs + additionalMs)
      rosterRepository.upsert(updated)
      auditRepository.appendAudit(
        timestampMs = now,
        eventType = "DEADLINE_EXTENDED",
        actorType = "TEACHER_ADMIN",
        actorId = adminId,
        summary = "Extended deadline for $studentId by ${additionalMs}ms.",
      )
      updated
    }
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
        auditRepository.appendAudit(
          timestampMs = nowMs,
          eventType = "STUDENT_TOKEN_REJECTED_ON_ADMIN",
          actorType = "STUDENT",
          actorId = studentSession.studentId,
          summary = "Rejected student session token on teacher/admin operation.",
        )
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
  }
}
