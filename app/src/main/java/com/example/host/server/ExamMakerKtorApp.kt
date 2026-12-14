package com.example.host.server

import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.HelpRequestCreateRequest
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.ExamControlResponse
import com.exammaker.engine.teacher.ExtendDeadlineRequest
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import com.exammaker.engine.teacher.QuestionCsvParser
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.ResetPinRequest
import com.exammaker.engine.teacher.ReviewDocumentBuilder
import com.exammaker.engine.teacher.ReviewPdfRenderer
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.StudentActionResponse
import com.exammaker.engine.teacher.TeacherLoginRequest
import com.exammaker.engine.teacher.TeacherLoginResponse
import com.exammaker.engine.teacher.TeacherMessageCreate
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

const val MAX_ANSWER_BODY_BYTES = 8 * 1024
const val MAX_STANDARD_JSON_BODY_BYTES = 4 * 1024
const val MAX_TEACHER_JSON_BODY_BYTES = 16 * 1024
const val MAX_TEACHER_CSV_BODY_BYTES = 256 * 1024
const val MAX_QUESTION_CSV_BODY_BYTES = 1_000_000

private val WS_AUTHORIZED_SESSION_KEY = AttributeKey<StudentSession>("wsAuthorizedSession")

private val FORBIDDEN_TOKEN_QUERY_PARAMS_LOWER = setOf(
  "token",
  "access_token",
  "auth",
  "authorization",
  "sessiontoken",
  "session_token",
  "admintoken",
  "admin_token",
  "bearer",
  "pin",
  "password",
)

private fun hasForbiddenTokenQueryParam(call: ApplicationCall): Boolean =
  call.request.queryParameters.names().any { name ->
    name.lowercase() in FORBIDDEN_TOKEN_QUERY_PARAMS_LOWER
  }

/**
 * Enforces strict `Authorization: Bearer <token>` syntax at the HTTP boundary (`SEC-P2.1-07`).
 * Missing headers return `null` so `:engine` returns the appropriate 401 response; headers that
 * omit the `Bearer ` scheme or contain malformed whitespace fail immediately with 401.
 */
private fun extractStrictHttpBearerHeader(call: ApplicationCall): String? {
  val raw = call.request.headers[HttpHeaders.Authorization] ?: return null
  val trimmed = raw.trim()
  if (trimmed.isEmpty()) return null
  if (!trimmed.startsWith("Bearer ", ignoreCase = true)) {
    throw EngineException(
      httpStatus = 401,
      error = ErrorResponse(
        code = ErrorCode.INVALID_CREDENTIALS,
        message = "Authorization header must use Bearer scheme.",
        retryable = false,
      ),
    )
  }
  val token = trimmed.substring(7).trim()
  if (token.isEmpty() || token.any { it.isWhitespace() }) {
    throw EngineException(
      httpStatus = 401,
      error = ErrorResponse(
        code = ErrorCode.INVALID_CREDENTIALS,
        message = "Invalid Bearer token format.",
        retryable = false,
      ),
    )
  }
  return "Bearer $token"
}

private fun payloadTooLargeException(maxBytes: Int): EngineException =
  EngineException(
    httpStatus = 413,
    error = ErrorResponse(
      code = ErrorCode.PAYLOAD_TOO_LARGE,
      message = "Request body exceeds $maxBytes bytes limit.",
      retryable = false,
    ),
  )

/**
 * Reads an HTTP body safely up to [maxBytes] bytes.
 *
 * 1. If [contentLengthHeader] exceeds [maxBytes], fails immediately with 413 PAYLOAD_TOO_LARGE
 *    before pulling any bytes from [channel].
 * 2. For chunked or unknown-length bodies, reads at most [maxBytes] + 1 bytes from [channel]
 *    and aborts immediately with 413 PAYLOAD_TOO_LARGE without buffering the rest of the stream.
 */
suspend fun readBoundedBodyBytes(
  channel: ByteReadChannel,
  contentLengthHeader: Long?,
  maxBytes: Int,
): ByteArray {
  if (contentLengthHeader != null && contentLengthHeader > maxBytes.toLong()) {
    throw payloadTooLargeException(maxBytes)
  }
  val scratch = ByteArray(minOf(4096, maxBytes + 1))
  val output = ByteArrayOutputStream(minOf(maxBytes, 1024))
  var totalRead = 0
  while (true) {
    val remainingBudget = (maxBytes + 1) - totalRead
    if (remainingBudget <= 0) {
      throw payloadTooLargeException(maxBytes)
    }
    val toRead = minOf(scratch.size, remainingBudget)
    val read = channel.readAvailable(scratch, 0, toRead)
    if (read < 0) break
    if (read == 0) continue
    totalRead += read
    if (totalRead > maxBytes) {
      throw payloadTooLargeException(maxBytes)
    }
    output.write(scratch, 0, read)
  }
  return output.toByteArray()
}

private suspend fun <T> readBoundedJson(
  call: ApplicationCall,
  serializer: KSerializer<T>,
  maxBytes: Int,
): Pair<T, Int> {
  val rawBytes = readBoundedBodyBytes(
    channel = call.receiveChannel(),
    contentLengthHeader = call.request.contentLength(),
    maxBytes = maxBytes,
  )
  val rawText = rawBytes.toString(Charsets.UTF_8)
  val decoded = CanonicalJson.wireJson.decodeFromString(serializer, rawText)
  return decoded to rawBytes.size
}

/**
 * Configures the OpenAPI `api/openapi.yaml` student routes + WSS `/v1/live` on Ktor.
 * Contains NO exam rules (all domain logic lives in `:engine`) and NEVER logs tokens, PINs, or keys.
 */
fun Application.configureExamMakerRoutes(
  engine: ExamEngine,
  liveHub: LiveWebSocketHub = LiveWebSocketHub(engine),
  reviewPdfRenderer: ReviewPdfRenderer? = null,
  onStructuredLog: (String) -> Unit = {},
) {
  install(ContentNegotiation) {
    json(CanonicalJson.wireJson)
  }

  install(WebSockets) {
    pingPeriodMillis = 15_000L
    timeoutMillis = 30_000L
    maxFrameSize = 4096L
    masking = false
  }

  install(StatusPages) {
    exception<EngineException> { call, cause ->
      cause.retryAfterSeconds?.let { seconds ->
        call.response.header(HttpHeaders.RetryAfter, seconds.toString())
      }
      call.respond(HttpStatusCode.fromValue(cause.httpStatus), cause.error)
    }
    exception<SerializationException> { call, _ ->
      call.respond(
        HttpStatusCode.UnprocessableEntity,
        ErrorResponse(
          code = ErrorCode.VALIDATION_FAILED,
          message = "Request body could not be parsed.",
          retryable = false,
        ),
      )
    }
    exception<Throwable> { call, cause ->
      // Never log cause.message (may quote untrusted request payloads, tokens, or answers — SEC-P2.6-01).
      onStructuredLog("ERROR ${call.request.httpMethod.value} ${call.request.path()} -> 500: ${cause.javaClass.simpleName}")
      call.respond(
        HttpStatusCode.InternalServerError,
        ErrorResponse(
          code = ErrorCode.INTERNAL,
          message = "An internal server error occurred.",
          retryable = true,
        ),
      )
    }
  }

  intercept(ApplicationCallPipeline.Monitoring) {
    val startNs = System.nanoTime()
    try {
      proceed()
    } finally {
      val durationMs = (System.nanoTime() - startNs) / 1_000_000L
      val status = call.response.status()?.value ?: 0
      // Structured log: method, path, status, latency ONLY (never headers, query params, tokens, or bodies).
      onStructuredLog("${call.request.httpMethod.value} ${call.request.path()} -> $status (${durationMs}ms)")
    }
  }

  // Global security headers + case-insensitive token/credential query-parameter guard (SEC-P2.1-01, SEC-P2.3-05).
  intercept(ApplicationCallPipeline.Plugins) {
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.response.header(HttpHeaders.Pragma, "no-cache")
    call.response.header("X-Content-Type-Options", "nosniff")
    call.response.header("X-Frame-Options", "DENY")
    call.response.header("Referrer-Policy", "no-referrer")

    if (hasForbiddenTokenQueryParam(call)) {
      call.respond(
        HttpStatusCode.Unauthorized,
        ErrorResponse(
          code = ErrorCode.INVALID_CREDENTIALS,
          message = "Tokens must be sent in the Authorization header, never in URLs.",
          retryable = false,
        ),
      )
      finish()
    }
  }

  routing {
    get("/v1/hello") {
      val clientKey = call.request.origin.remoteHost
      call.respond(HttpStatusCode.OK, engine.hello(clientKey))
    }

    post("/v1/login") {
      val clientKey = call.request.origin.remoteHost
      val (body, _) = readBoundedJson(call, LoginRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.login(body, clientKey))
    }

    post("/v1/session/confirm") {
      val auth = extractStrictHttpBearerHeader(call)
      call.respond(HttpStatusCode.OK, engine.confirmIdentity(auth))
    }

    post("/v1/session/not-me") {
      val auth = extractStrictHttpBearerHeader(call)
      engine.reportNotMe(auth)
      call.respond(HttpStatusCode.NoContent)
    }

    get("/v1/session/state") {
      val auth = extractStrictHttpBearerHeader(call)
      call.respond(HttpStatusCode.OK, engine.getSessionState(auth))
    }

    get("/v1/exam") {
      val auth = extractStrictHttpBearerHeader(call)
      call.respond(HttpStatusCode.OK, engine.getExam(auth))
    }

    get("/v1/assets/{assetId}") {
      val auth = extractStrictHttpBearerHeader(call)
      val assetId = call.parameters["assetId"].orEmpty()
      val asset = engine.getAsset(auth, assetId)
      val safeMime = ExamEngine.normalizeAllowedAssetMimeType(asset.contentType)
        ?: throw EngineException(
          httpStatus = 422,
          error = ErrorResponse(
            code = ErrorCode.VALIDATION_FAILED,
            message = "Unsupported asset media type.",
            retryable = false,
          ),
        )
      call.respondBytes(
        bytes = asset.bytes,
        contentType = ContentType.parse(safeMime),
        status = HttpStatusCode.OK,
      )
    }

    post("/v1/answers") {
      val auth = extractStrictHttpBearerHeader(call)
      val (batch, rawBytes) = readBoundedJson(call, AnswerBatchRequest.serializer(), MAX_ANSWER_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.submitAnswers(auth, rawBytes, batch))
    }

    post("/v1/heartbeat") {
      val auth = extractStrictHttpBearerHeader(call)
      val (body, _) = readBoundedJson(call, HeartbeatRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.heartbeat(auth, body))
    }

    post("/v1/submission") {
      val auth = extractStrictHttpBearerHeader(call)
      val (body, _) = readBoundedJson(call, SubmissionRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.submitExam(auth, body))
    }

    get("/v1/submission") {
      val auth = extractStrictHttpBearerHeader(call)
      call.respond(HttpStatusCode.OK, engine.getSubmission(auth))
    }

    post("/v1/lifecycle-events") {
      val auth = extractStrictHttpBearerHeader(call)
      val (body, _) = readBoundedJson(call, LifecycleBatchRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      engine.recordLifecycleEvents(auth, body)
      call.respond(HttpStatusCode.Accepted)
    }

    get("/v1/messages") {
      val auth = extractStrictHttpBearerHeader(call)
      val rawAfter = call.request.queryParameters["after"]
      val afterSeq = if (rawAfter == null) {
        0
      } else {
        rawAfter.toIntOrNull() ?: throw EngineException(
          httpStatus = 422,
          error = ErrorResponse(
            code = ErrorCode.VALIDATION_FAILED,
            message = "Query parameter 'after' must be an integer.",
            retryable = false,
          ),
        )
      }
      call.respond(HttpStatusCode.OK, engine.getStudentMessages(auth, afterSeq))
    }

    post("/v1/help-request") {
      val auth = extractStrictHttpBearerHeader(call)
      val (body, _) = readBoundedJson(call, HelpRequestCreateRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.createHelpRequest(auth, body))
    }

    get("/v1/help-request") {
      val auth = extractStrictHttpBearerHeader(call)
      call.respond(HttpStatusCode.OK, engine.getStudentHelpRequest(auth))
    }

    val liveWsAuthPlugin = createRouteScopedPlugin("LiveWsAuth") {
      onCall { call ->
        val clientKey = call.request.origin.remoteHost
        val authorizedSession = try {
          val auth = extractStrictHttpBearerHeader(call)
          engine.authorizeLiveWebSocket(auth, clientKey)
        } catch (e: EngineException) {
          e.retryAfterSeconds?.let { seconds ->
            call.response.header(HttpHeaders.RetryAfter, seconds.toString())
          }
          call.respond(HttpStatusCode.fromValue(e.httpStatus), e.error)
          return@onCall
        }
        call.attributes.put(WS_AUTHORIZED_SESSION_KEY, authorizedSession)
      }
    }

    route("/v1/live") {
      install(liveWsAuthPlugin)

      webSocket {
        val session = call.attributes[WS_AUTHORIZED_SESSION_KEY]
        liveHub.handleConnection(session, this)
      }

      get {
        call.respond(
          HttpStatusCode.UpgradeRequired,
          ErrorResponse(
            code = ErrorCode.VALIDATION_FAILED,
            message = "WebSocket upgrade required.",
            retryable = false,
          ),
        )
      }
    }

    // -----------------------------------------------------------------------
    // Milestone S6 — Dedicated Teacher API (/v1/teacher/*, api/teacher-openapi.yaml)
    // Strictly separated from student tokens: student Bearer tokens always get 403 FORBIDDEN.
    // -----------------------------------------------------------------------
    route("/v1/teacher") {
      post("/login") {
        val clientKey = call.request.origin.remoteHost
        val (body, _) = readBoundedJson(call, TeacherLoginRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
        val result = engine.loginAdmin(body.password, clientKey)
        call.respond(
          HttpStatusCode.OK,
          TeacherLoginResponse(
            adminToken = result.adminToken,
            adminId = result.adminId,
            expiresAtMs = result.expiresAtMs,
          ),
        )
      }

      post("/logout") {
        val auth = extractStrictHttpBearerHeader(call)
        engine.logoutAdmin(auth)
        call.respond(HttpStatusCode.NoContent)
      }

      get("/dashboard") {
        val auth = extractStrictHttpBearerHeader(call)
        val section = call.request.queryParameters["section"]?.trim()?.takeIf { it.isNotEmpty() }
        call.respond(HttpStatusCode.OK, engine.getLiveDashboard(auth, section))
      }

      post("/exam/configure") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, ConfigureExamRequest.serializer(), MAX_TEACHER_JSON_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.configureExam(auth, body))
      }

      post("/exam/start") {
        val auth = extractStrictHttpBearerHeader(call)
        call.respond(HttpStatusCode.OK, engine.startExam(auth).toControlResponse())
      }

      post("/exam/pause") {
        val auth = extractStrictHttpBearerHeader(call)
        call.respond(HttpStatusCode.OK, engine.pauseExam(auth).toControlResponse())
      }

      post("/exam/resume") {
        val auth = extractStrictHttpBearerHeader(call)
        call.respond(HttpStatusCode.OK, engine.resumeExam(auth).toControlResponse())
      }

      post("/exam/end") {
        val auth = extractStrictHttpBearerHeader(call)
        call.respond(HttpStatusCode.OK, engine.endExam(auth).toControlResponse())
      }

      post("/roster/import") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, RosterCsvImportRequest.serializer(), MAX_TEACHER_CSV_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.importRosterCsv(auth, body))
      }

      post("/students/{studentId}/extend") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        val (body, _) = readBoundedJson(call, ExtendDeadlineRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
        if (body.additionalMinutes !in 1..180) {
          throw EngineException(
            httpStatus = 422,
            error = ErrorResponse(
              code = ErrorCode.VALIDATION_FAILED,
              message = "Extension must be between 1 and 180 minutes.",
              retryable = false,
            ),
          )
        }
        engine.extendStudentDeadline(auth, studentId, body.additionalMinutes * 60_000L)
        call.respond(
          HttpStatusCode.OK,
          StudentActionResponse(
            studentId = studentId,
            summary = "Extended deadline by ${body.additionalMinutes} minutes.",
          ),
        )
      }

      post("/students/{studentId}/approve-replacement") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        engine.approveSessionReplacement(auth, studentId)
        call.respond(
          HttpStatusCode.OK,
          StudentActionResponse(
            studentId = studentId,
            summary = "Approved session replacement.",
          ),
        )
      }

      post("/students/{studentId}/unlock") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        engine.unlockStudentAccount(auth, studentId)
        call.respond(
          HttpStatusCode.OK,
          StudentActionResponse(
            studentId = studentId,
            summary = "Unlocked student account.",
          ),
        )
      }

      post("/students/{studentId}/clear-not-me") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        engine.clearNotMeLock(auth, studentId)
        call.respond(
          HttpStatusCode.OK,
          StudentActionResponse(
            studentId = studentId,
            summary = "Cleared Not Me lock.",
          ),
        )
      }

      post("/students/{studentId}/reset-pin") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        val (body, _) = readBoundedJson(call, ResetPinRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
        engine.resetStudentPin(auth, studentId, body.newPin)
        call.respond(
          HttpStatusCode.OK,
          StudentActionResponse(
            studentId = studentId,
            summary = "Reset student PIN and revoked active sessions.",
          ),
        )
      }

      get("/results") {
        val auth = extractStrictHttpBearerHeader(call)
        engine.checkTeacherHeavyHttpRateLimit(auth, call.request.origin.remoteHost)
        val section = call.request.queryParameters["section"]?.trim()?.takeIf { it.isNotEmpty() }
        call.respond(HttpStatusCode.OK, engine.getResultsReport(auth, section))
      }

      post("/regrade") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, RegradeRequest.serializer(), MAX_TEACHER_JSON_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.regradeQuestion(auth, body))
      }

      get("/results/export") {
        val auth = extractStrictHttpBearerHeader(call)
        engine.checkTeacherHeavyHttpRateLimit(auth, call.request.origin.remoteHost)
        val section = call.request.queryParameters["section"]?.trim()?.takeIf { it.isNotEmpty() }
        val csv = engine.exportResultsCsv(auth, section)
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"exam_results.csv\"")
        call.respondText(
          text = csv,
          contentType = ContentType.Text.CSV.withCharset(Charsets.UTF_8),
          status = HttpStatusCode.OK,
        )
      }

      post("/makeup") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, MakeUpExamRequest.serializer(), MAX_TEACHER_JSON_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.createMakeUpExam(auth, body))
      }

      // --- Tier 1 Teacher Routes (api/teacher-openapi.yaml 0.2.0-draft) ---

      post("/messages") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, TeacherMessageCreate.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.sendTeacherMessage(auth, body))
      }

      get("/help-requests") {
        val auth = extractStrictHttpBearerHeader(call)
        val status = call.request.queryParameters["status"]?.trim()?.takeIf { it.isNotEmpty() } ?: "OPEN"
        call.respond(HttpStatusCode.OK, engine.listHelpRequests(auth, status))
      }

      post("/help-requests/{requestId}/resolve") {
        val auth = extractStrictHttpBearerHeader(call)
        val requestId = call.parameters["requestId"].orEmpty()
        call.respond(HttpStatusCode.OK, engine.resolveHelpRequest(auth, requestId))
      }

      get("/students/{studentId}/review") {
        val auth = extractStrictHttpBearerHeader(call)
        val studentId = call.parameters["studentId"].orEmpty()
        val includeCorrect = parseBooleanQueryParam(call.request.queryParameters["includeCorrectAnswers"], "includeCorrectAnswers")
        val includeScore = parseBooleanQueryParam(call.request.queryParameters["includeScore"], "includeScore")
        call.respond(
          HttpStatusCode.OK,
          engine.getStudentReview(
            adminToken = auth,
            studentId = studentId,
            includeCorrectAnswers = includeCorrect,
            includeScore = includeScore,
          ),
        )
      }

      get("/students/{studentId}/review.pdf") {
        val auth = extractStrictHttpBearerHeader(call)
        engine.checkTeacherHeavyHttpRateLimit(auth, call.request.origin.remoteHost)
        val studentId = call.parameters["studentId"].orEmpty()
        val includeCorrect = parseBooleanQueryParam(call.request.queryParameters["includeCorrectAnswers"], "includeCorrectAnswers")
        val includeScore = parseBooleanQueryParam(call.request.queryParameters["includeScore"], "includeScore")
        val review = engine.getStudentReview(
          adminToken = auth,
          studentId = studentId,
          includeCorrectAnswers = includeCorrect,
          includeScore = includeScore,
        )
        val renderer = reviewPdfRenderer ?: throw EngineException(
          httpStatus = 500,
          error = ErrorResponse(
            code = ErrorCode.INTERNAL,
            message = "PDF renderer is not configured on this server.",
            retryable = false,
          ),
        )
        val pdfBytes = withContext(Dispatchers.Default) {
          renderer.renderToPdfBytes(ReviewDocumentBuilder.build(review))
        }
        val safeId = studentId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { "student" }
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"review_${safeId}.pdf\"")
        call.respondBytes(
          bytes = pdfBytes,
          contentType = ContentType.Application.Pdf,
          status = HttpStatusCode.OK,
        )
      }

      get("/exam/questions/template") {
        val auth = extractStrictHttpBearerHeader(call)
        val csv = engine.getQuestionCsvTemplate(auth)
        call.response.header(
          HttpHeaders.ContentDisposition,
          "attachment; filename=\"${QuestionCsvParser.DEFAULT_TEMPLATE_FILENAME}\"",
        )
        call.respondText(
          text = csv,
          contentType = ContentType.Text.CSV.withCharset(Charsets.UTF_8),
          status = HttpStatusCode.OK,
        )
      }

      post("/exam/questions/import") {
        val auth = extractStrictHttpBearerHeader(call)
        val (body, _) = readBoundedJson(call, QuestionCsvImportRequest.serializer(), MAX_QUESTION_CSV_BODY_BYTES)
        call.respond(HttpStatusCode.OK, engine.importQuestionsCsv(auth, body))
      }
    }
  }
}

private fun parseBooleanQueryParam(raw: String?, name: String): Boolean {
  if (raw == null || raw.isBlank()) return false
  return when (raw.trim().lowercase()) {
    "true" -> true
    "false" -> false
    else -> throw EngineException(
      httpStatus = 422,
      error = ErrorResponse(
        code = ErrorCode.VALIDATION_FAILED,
        message = "Query parameter '$name' must be true or false.",
        retryable = false,
      ),
    )
  }
}

private fun ExamRuntimeState.toControlResponse() = ExamControlResponse(
  status = status,
  startedAtMs = startedAtMs,
  baseDeadlineMs = baseDeadlineMs,
  pausedAtMs = pausedAtMs,
  totalPausedMs = totalPausedMs,
  endedAtMs = endedAtMs,
)

