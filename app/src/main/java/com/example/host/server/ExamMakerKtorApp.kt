package com.example.host.server

import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.LifecycleBatchRequest
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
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
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

const val MAX_ANSWER_BODY_BYTES = 8 * 1024
const val MAX_STANDARD_JSON_BODY_BYTES = 4 * 1024

private val WS_AUTHORIZED_SESSION_KEY = AttributeKey<StudentSession>("wsAuthorizedSession")

private val FORBIDDEN_TOKEN_QUERY_PARAMS = listOf(
  "token",
  "access_token",
  "auth",
  "authorization",
  "sessionToken",
  "bearer",
)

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
    exception<Throwable> { call, _ ->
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
      val auth = call.request.headers[HttpHeaders.Authorization]
      call.respond(HttpStatusCode.OK, engine.confirmIdentity(auth))
    }

    post("/v1/session/not-me") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      engine.reportNotMe(auth)
      call.respond(HttpStatusCode.NoContent)
    }

    get("/v1/session/state") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      call.respond(HttpStatusCode.OK, engine.getSessionState(auth))
    }

    get("/v1/exam") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      call.respond(HttpStatusCode.OK, engine.getExam(auth))
    }

    get("/v1/assets/{assetId}") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val assetId = call.parameters["assetId"].orEmpty()
      val asset = engine.getAsset(auth, assetId)
      call.respondBytes(
        bytes = asset.bytes,
        contentType = ContentType.parse(asset.contentType),
        status = HttpStatusCode.OK,
      )
    }

    post("/v1/answers") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val (batch, rawBytes) = readBoundedJson(call, AnswerBatchRequest.serializer(), MAX_ANSWER_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.submitAnswers(auth, rawBytes, batch))
    }

    post("/v1/heartbeat") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val (body, _) = readBoundedJson(call, HeartbeatRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.heartbeat(auth, body))
    }

    post("/v1/submission") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val (body, _) = readBoundedJson(call, SubmissionRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      call.respond(HttpStatusCode.OK, engine.submitExam(auth, body))
    }

    get("/v1/submission") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      call.respond(HttpStatusCode.OK, engine.getSubmission(auth))
    }

    post("/v1/lifecycle-events") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val (body, _) = readBoundedJson(call, LifecycleBatchRequest.serializer(), MAX_STANDARD_JSON_BODY_BYTES)
      engine.recordLifecycleEvents(auth, body)
      call.respond(HttpStatusCode.Accepted)
    }

    val liveWsAuthPlugin = createRouteScopedPlugin("LiveWsAuth") {
      onCall { call ->
        if (FORBIDDEN_TOKEN_QUERY_PARAMS.any { !call.request.queryParameters[it].isNullOrBlank() }) {
          call.respond(
            HttpStatusCode.Unauthorized,
            ErrorResponse(
              code = ErrorCode.INVALID_CREDENTIALS,
              message = "Tokens must be sent in the Authorization header, never in URLs.",
              retryable = false,
            ),
          )
          return@onCall
        }
        val auth = call.request.headers[HttpHeaders.Authorization]
        val clientKey = call.request.origin.remoteHost
        val authorizedSession = try {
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
  }
}
