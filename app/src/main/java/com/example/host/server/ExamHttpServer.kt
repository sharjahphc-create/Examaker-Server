package com.example.host.server

import android.util.Log
import com.exammaker.engine.ExamEngine
import io.ktor.events.Events
import io.ktor.events.raiseCatching
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStarting
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.applicationEnvironment
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Manages the Ktor CIO server lifecycle directly via [CIO.create] and [Application]
 * rather than `embeddedServer(...)`.
 *
 * Why direct [CIOApplicationEngine] instead of `embeddedServer`:
 * Ktor's `EmbeddedServer` holds a lazy `java.nio.file.WatchService` for hot-reloading and
 * instantiates + closes it inside `EmbeddedServer.stop()`, which triggers an uncaught
 * `ClosedWatchServiceException` in Android's `LinuxWatchService$Poller.finalize()` daemon.
 * Creating [CIOApplicationEngine] directly avoids `WatchService` altogether.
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
  private val logger: (String) -> Unit = { message -> Log.i(TAG, message) },
) {
  private var engineInstance: CIOApplicationEngine? = null
  private var applicationInstance: Application? = null
  private var monitorInstance: Events? = null

  @Synchronized
  fun start(host: String, port: Int = DEFAULT_DEBUG_HTTP_PORT) {
    if (!isDebugBuild) {
      throw IllegalStateException(
        "Plain HTTP server is disabled in release builds. TLS (Milestone S3) is required.",
      )
    }
    if (host == "0.0.0.0" && !isDebugBuild) {
      throw IllegalStateException(
        "Wildcard 0.0.0.0 bind is prohibited outside debug builds.",
      )
    }
    if (engineInstance != null) return

    logger("Binding ExamHttpServer to $host:$port (isDebugBuild=$isDebugBuild)")
    val environment = applicationEnvironment()
    val monitor = Events()
    val config = CIO.configuration {
      connectors.add(
        EngineConnectorBuilder(ConnectorType.HTTP).apply {
          this.host = host
          this.port = port
        },
      )
    }

    var createdEngine: CIOApplicationEngine? = null
    val app = createApplication(
      environment = environment,
      developmentMode = false,
      rootPath = "",
      monitor = monitor,
      parentCoroutineContext = SupervisorJob() + Dispatchers.IO,
      engineProvider = {
        checkNotNull(createdEngine) { "CIOApplicationEngine is not initialized yet." }
      },
    )

    createdEngine = CIO.create(
      environment = environment,
      monitor = monitor,
      developmentMode = false,
      configuration = config,
      applicationProvider = { app },
    )

    // BaseApplicationEngine subscribes to ApplicationStarting on `monitor` during CIO.create(...)
    // to merge receive/send pipelines and install default Ktor interceptors & transformations.
    monitor.raiseCatching(ApplicationStarting, app, environment.log)
    app.configureExamMakerRoutes(examEngine, logger)
    monitor.raiseCatching(ApplicationStarted, app, environment.log)

    createdEngine.start(wait = false)
    applicationInstance = app
    engineInstance = createdEngine
    monitorInstance = monitor
  }

  @Synchronized
  fun stopGracefully() {
    val currentEngine = engineInstance
    val currentApp = applicationInstance
    val currentMonitor = monitorInstance
    engineInstance = null
    applicationInstance = null
    monitorInstance = null

    if (currentEngine != null) {
      try {
        currentEngine.stop(gracePeriodMillis = 1_000L, timeoutMillis = 3_000L)
      } catch (e: Exception) {
        safeWarn("Error during Ktor server shutdown: ${e.javaClass.simpleName}")
      }
    }
    if (currentApp != null) {
      if (currentMonitor != null) {
        try {
          currentMonitor.raiseCatching(ApplicationStopping, currentApp)
        } catch (_: Exception) {
        }
      }
      try {
        currentApp.dispose()
      } catch (e: Exception) {
        safeWarn("Error disposing Ktor application: ${e.javaClass.simpleName}")
      }
      if (currentMonitor != null) {
        try {
          currentMonitor.raiseCatching(ApplicationStopped, currentApp)
        } catch (_: Exception) {
        }
      }
    }
  }

  private fun safeWarn(message: String) {
    try {
      Log.w(TAG, message)
    } catch (_: RuntimeException) {
      logger(message)
    }
  }

  private fun createApplication(
    environment: ApplicationEnvironment,
    developmentMode: Boolean,
    rootPath: String,
    monitor: Events,
    parentCoroutineContext: CoroutineContext,
    engineProvider: () -> ApplicationEngine,
  ): Application {
    // Application's constructor is `public` in JVM bytecode but marked `internal` in Kotlin metadata.
    // Constructing it directly avoids EmbeddedServer and its lazy WatchService on Android.
    val constructor = Application::class.java.getConstructor(
      ApplicationEnvironment::class.java,
      Boolean::class.javaPrimitiveType,
      String::class.java,
      Events::class.java,
      CoroutineContext::class.java,
      Function0::class.java,
    )
    return constructor.newInstance(
      environment,
      developmentMode,
      rootPath,
      monitor,
      parentCoroutineContext,
      engineProvider,
    )
  }

  companion object {
    const val TAG = "ExamHostHttp"
    const val DEFAULT_DEBUG_HTTP_PORT = 8080
  }
}
