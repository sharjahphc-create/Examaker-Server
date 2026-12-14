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
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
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
 * Security guards (`SEC-P2.3-04`, `SEC-P2.3-05`):
 * - [TransportMode.HTTPS_TLS] (default, port 8443) enforces TLSv1.2 and TLSv1.3 using [tlsCertificateProvider].
 * - [TransportMode.DEBUG_HTTP_TEST_ONLY] is strictly forbidden in release builds and never used by
 *   the foreground service.
 * - Release builds reject wildcard (`0.0.0.0`, `::`, `::0`), multicast, loopback, and public/routable
 *   bind addresses, restricting binding strictly to private LAN/hotspot or link-local interfaces.
 * - Netty read/write timeouts, header/request-line bounds, and concurrency limits mitigate slowloris.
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
    validateBindAddress(host = host, isDebugBuild = isDebugBuild)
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
      tcpKeepAlive = true
      requestReadTimeoutSeconds = REQUEST_READ_TIMEOUT_SECONDS
      responseWriteTimeoutSeconds = RESPONSE_WRITE_TIMEOUT_SECONDS
      maxInitialLineLength = MAX_INITIAL_LINE_LENGTH
      maxHeaderSize = MAX_HEADER_SIZE
      runningLimit = MAX_CONCURRENT_REQUESTS_PER_CHANNEL
      if (loadedTls != null) {
        val sslConnector = EngineSSLConnectorBuilder(
          keyStore = loadedTls.keyStore,
          keyAlias = loadedTls.keyAlias,
          keyStorePassword = { loadedTls.keyPassword },
          privateKeyPassword = { loadedTls.keyPassword },
        ).apply {
          this.host = host
          this.port = port
          this.enabledProtocols = ALLOWED_TLS_PROTOCOLS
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
    const val REQUEST_READ_TIMEOUT_SECONDS = 15
    const val RESPONSE_WRITE_TIMEOUT_SECONDS = 30
    const val MAX_INITIAL_LINE_LENGTH = 4096
    const val MAX_HEADER_SIZE = 8192
    const val MAX_CONCURRENT_REQUESTS_PER_CHANNEL = 64
    val ALLOWED_TLS_PROTOCOLS: List<String> = listOf("TLSv1.2", "TLSv1.3")

    init {
      ensurePureJavaNettyTransport()
    }

    /**
     * Validates that [host] is an allowed bind address (`SEC-P2.3-04`).
     *
     * In release builds (`isDebugBuild = false`), binds are strictly restricted to private LAN/hotspot
     * (`10/8`, `172.16/12`, `192.168/16`, IPv6 ULA `fc00::/7`), link-local (`169.254/16`, `fe80::/10`),
     * or loopback (`127.0.0.1`, `::1`) interfaces — rejecting IPv4/IPv6 wildcards (`0.0.0.0`, `::`,
     * `0:0:0:0:0:0:0:0`), multicast, and public/routable cellular addresses.
     */
    fun validateBindAddress(host: String, isDebugBuild: Boolean) {
      val trimmed = host.trim()
      if (trimmed.isEmpty()) {
        throw IllegalArgumentException("Bind address must not be blank.")
      }
      val address = try {
        InetAddress.getByName(trimmed)
      } catch (e: UnknownHostException) {
        throw IllegalArgumentException("Invalid bind address '$trimmed'.", e)
      }

      if (address.isMulticastAddress) {
        throw IllegalStateException("Multicast bind address ($trimmed) is prohibited.")
      }
      if (!isDebugBuild) {
        if (address.isAnyLocalAddress) {
          throw IllegalStateException(
            "Wildcard bind address ($trimmed) is prohibited outside debug builds.",
          )
        }
        val isLocalOrPrivate = address.isSiteLocalAddress ||
          address.isLinkLocalAddress ||
          address.isLoopbackAddress ||
          isIpv6UniqueLocal(address)
        if (!isLocalOrPrivate) {
          throw IllegalStateException(
            "Public/routable bind address ($trimmed) is prohibited outside debug builds.",
          )
        }
      }
    }

    private fun isIpv6UniqueLocal(address: InetAddress): Boolean {
      if (address !is Inet6Address) return false
      val bytes = address.address
      return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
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
