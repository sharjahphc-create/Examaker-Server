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
import com.exammaker.engine.model.SubmissionRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.SerializationException

/**
 * Configures the OpenAPI `api/openapi.yaml` student routes on Ktor.
 * Contains NO exam rules (all domain logic lives in `:engine`) and NEVER logs tokens, PINs, or keys.
 */
fun Application.configureExamMakerRoutes(
  engine: ExamEngine,
  onStructuredLog: (String) -> Unit = {},
) {
  install(ContentNegotiation) {
    json(CanonicalJson.wireJson)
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
      // Structured log: method, path, status, latency ONLY (never headers, tokens, or bodies).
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
      val body = call.receive<LoginRequest>()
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
      val rawText = call.receiveText()
      val rawBytes = rawText.toByteArray(Charsets.UTF_8).size
      val batch = CanonicalJson.wireJson.decodeFromString(AnswerBatchRequest.serializer(), rawText)
      call.respond(HttpStatusCode.OK, engine.submitAnswers(auth, rawBytes, batch))
    }

    post("/v1/heartbeat") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val body = call.receive<HeartbeatRequest>()
      call.respond(HttpStatusCode.OK, engine.heartbeat(auth, body))
    }

    post("/v1/submission") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val body = call.receive<SubmissionRequest>()
      call.respond(HttpStatusCode.OK, engine.submitExam(auth, body))
    }

    get("/v1/submission") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      call.respond(HttpStatusCode.OK, engine.getSubmission(auth))
    }

    post("/v1/lifecycle-events") {
      val auth = call.request.headers[HttpHeaders.Authorization]
      val body = call.receive<LifecycleBatchRequest>()
      engine.recordLifecycleEvents(auth, body)
      call.respond(HttpStatusCode.Accepted)
    }

    // TODO(Milestone S3): Implement WSS /v1/live over TLS once TLS certificates are added in S3.
    get("/v1/live") {
      call.respond(
        HttpStatusCode.NotImplemented,
        ErrorResponse(
          code = ErrorCode.NOT_FOUND,
          message = "Live WebSocket (/v1/live) requires TLS and is planned for Milestone S3.",
          retryable = false,
        ),
      )
    }
  }
}
