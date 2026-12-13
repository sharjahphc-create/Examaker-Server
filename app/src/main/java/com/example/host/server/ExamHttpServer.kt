package com.example.host.server

import android.util.Log
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.policy.TlsCertificateProvider
import com.exammaker.engine.teacher.ReviewPdfRenderer
import io.ktor.events.Events
import io.ktor.events.raiseCatching
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStarting
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.EngineSSLConnectorBuilder
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking

enum class TransportMode {
  HTTPS_TLS,
  DEBUG_HTTP_TEST_ONLY,
}

/**
 * Manages the Ktor Netty server lifecycle directly via [Netty.create] and [Application]
 * rather than `embeddedServer(...)`.
 *
 * Why Netty instead of CIO:
 * `CIOApplicationEngine` in Ktor 3.1.2 throws `UnsupportedOperationException` on HTTPS connectors.
 * Netty natively supports TLS 1.2 / 1.3 (`EngineSSLConnectorBuilder`) and WSS WebSockets.
 *
 * Why direct [NettyApplicationEngine] instead of `embeddedServer`:
 * Ktor's `EmbeddedServer` holds a lazy `java.nio.file.WatchService` whose finalizer throws
 * `ClosedWatchServiceException` on Android ART. Constructing [NettyApplicationEngine] directly
 * avoids `WatchService` completely.
 *
 * Security guards:
 * - [TransportMode.HTTPS_TLS] (default, port 8443) enforces TLSv1.2 and TLSv1.3 using [tlsCertificateProvider].
 * - [TransportMode.DEBUG_HTTP_TEST_ONLY] is strictly forbidden in release builds and never used by
 *   the foreground service.
 */
class ExamHttpServer(
  private val examEngine: ExamEngine,
  private val isDebugBuild: Boolean,
  private val tlsCertificateProvider: TlsCertificateProvider? = null,
  private val liveHub: LiveWebSocketHub = LiveWebSocketHub(examEngine),
  private val logger: (String) -> Unit = { message -> Log.i(TAG, message) },
  private val reviewPdfRenderer: ReviewPdfRenderer? = null,
) {
  init {
    ensurePureJavaNettyTransport()
  }

  private var engineInstance: NettyApplicationEngine? = null
  private var applicationInstance: Application? = null
  private var monitorInstance: Events? = null

  @Volatile
  var boundPort: Int = DEFAULT_HTTPS_PORT
    private set

  @Synchronized
  fun start(
    host: String,
    port: Int = DEFAULT_HTTPS_PORT,
    mode: TransportMode = TransportMode.HTTPS_TLS,
    allowCreateTlsCert: Boolean = true,
  ) {
    if (mode == TransportMode.DEBUG_HTTP_TEST_ONLY && !isDebugBuild) {
      throw IllegalStateException(
        "Plain HTTP server is disabled in release builds. HTTPS TLS is required.",
      )
    }
    if (host == "0.0.0.0" && !isDebugBuild) {
      throw IllegalStateException(
        "Wildcard 0.0.0.0 bind is prohibited outside debug builds.",
      )
    }
    if (engineInstance != null) return

    ensurePureJavaNettyTransport()
    logger("Binding ExamHttpServer (${mode.name}) to $host:$port (isDebugBuild=$isDebugBuild)")
    val environment = applicationEnvironment()
    val monitor = Events()

    val loadedTls = if (mode == TransportMode.HTTPS_TLS) {
      val provider = tlsCertificateProvider
        ?: throw TlsException("TlsCertificateProvider is required for HTTPS TLS serving.")
      provider.loadOrCreateKeyStore(allowCreate = allowCreateTlsCert)
    } else {
      null
    }

    val config = Netty.configuration {
      // HTTP/1.1 + WebSockets over TLS works cleanly on all Android API levels without ALPN agents.
      enableHttp2 = false
      if (loadedTls != null) {
        val sslConnector = EngineSSLConnectorBuilder(
          keyStore = loadedTls.keyStore,
          keyAlias = loadedTls.keyAlias,
          keyStorePassword = { loadedTls.keyPassword },
          privateKeyPassword = { loadedTls.keyPassword },
        ).apply {
          this.host = host
          this.port = port
          this.enabledProtocols = listOf("TLSv1.2", "TLSv1.3")
        }
        connectors.add(sslConnector)
      } else {
        connectors.add(
          EngineConnectorBuilder(ConnectorType.HTTP).apply {
            this.host = host
            this.port = port
          },
        )
      }
    }

    var createdEngine: NettyApplicationEngine? = null
    val app = createApplication(
      environment = environment,
      developmentMode = false,
      rootPath = "",
      monitor = monitor,
      parentCoroutineContext = SupervisorJob() + Dispatchers.IO,
      engineProvider = {
        checkNotNull(createdEngine) { "NettyApplicationEngine is not initialized yet." }
      },
    )

    createdEngine = Netty.create(
      environment = environment,
      monitor = monitor,
      developmentMode = false,
      configuration = config,
      applicationProvider = { app },
    )

    monitor.raiseCatching(ApplicationStarting, app, environment.log)
    app.configureExamMakerRoutes(
      engine = examEngine,
      onStructuredLog = logger,
      liveHub = liveHub,
      reviewPdfRenderer = reviewPdfRenderer,
    )
    monitor.raiseCatching(ApplicationStarted, app, environment.log)

    createdEngine.start(wait = false)
    val resolvedPort = runCatching {
      runBlocking { createdEngine.resolvedConnectors().firstOrNull()?.port }
    }.getOrNull()
    boundPort = resolvedPort ?: port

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

    liveHub.closeAll()

    if (currentEngine != null) {
      try {
        currentEngine.stop(gracePeriodMillis = 1_000L, timeoutMillis = 3_000L)
      } catch (e: Exception) {
        safeWarn("Error during Ktor Netty server shutdown: ${e.javaClass.simpleName}")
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
    const val DEFAULT_HTTPS_PORT = 8443
    const val DEFAULT_DEBUG_HTTP_PORT = 8080

    init {
      ensurePureJavaNettyTransport()
    }

    fun ensurePureJavaNettyTransport() {
      // Prevent Netty KQueue/Epoll static initializers from invoking desktop JNI methods
      // (sizeofKEvent / offsetofEpollData) on Android ART; forces pure-Java NIO sockets.
      if (System.getProperty("io.netty.transport.noNative").isNullOrBlank()) {
        System.setProperty("io.netty.transport.noNative", "true")
      }
    }
  }
}
