package com.example.host.server

import android.util.Log
import com.exammaker.engine.ExamEngine
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer

/**
 * Manages the embedded Ktor CIO server lifecycle.
 *
 * Security guard:
 * Plain HTTP is strictly allowed ONLY when [isDebugBuild] is true (Milestone S2 development mode).
 * In release builds, starting without TLS is impossible and throws [IllegalStateException].
 *
 * TODO(Milestone S3): Switch to TLS connector (`8443`) using Keystore-backed X.509 certificate.
 */
class ExamHttpServer(
  private val examEngine: ExamEngine,
  private val isDebugBuild: Boolean,
) {
  private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

  @Synchronized
  fun start(host: String = "0.0.0.0", port: Int = DEFAULT_DEBUG_HTTP_PORT) {
    if (!isDebugBuild) {
      throw IllegalStateException(
        "Plain HTTP server is disabled in release builds. TLS (Milestone S3) is required.",
      )
    }
    if (server != null) return

    val instance = embeddedServer(CIO, port = port, host = host) {
      configureExamMakerRoutes(examEngine) { logLine ->
        Log.i(TAG, logLine)
      }
    }
    instance.start(wait = false)
    server = instance
  }

  @Synchronized
  fun stopGracefully() {
    val current = server ?: return
    server = null
    try {
      current.stop(gracePeriodMillis = 1_000L, timeoutMillis = 3_000L)
    } catch (e: Exception) {
      Log.w(TAG, "Error during Ktor server shutdown: ${e.javaClass.simpleName}")
    }
  }

  companion object {
    const val TAG = "ExamHostHttp"
    const val DEFAULT_DEBUG_HTTP_PORT = 8080
  }
}
