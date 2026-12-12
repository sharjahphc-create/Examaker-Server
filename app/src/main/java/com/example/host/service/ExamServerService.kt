package com.example.host.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.BuildConfig
import com.example.MainActivity
import com.example.R
import com.example.host.crypto.AndroidKeystoreReceiptKeyProvider
import com.example.host.network.LocalNetworkMonitor
import com.example.host.server.ExamHttpServer
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.persistence.InMemoryExamStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HostRuntimeState {
  STOPPED,
  STARTING,
  RUNNING,
  STOPPING,
  ERROR,
}

data class ServerStatusSnapshot(
  val state: HostRuntimeState = HostRuntimeState.STOPPED,
  val address: String? = null,
  val port: Int = ExamHttpServer.DEFAULT_DEBUG_HTTP_PORT,
  val startedAtMs: Long? = null,
  val isDebugBuild: Boolean = BuildConfig.DEBUG,
  val errorMessage: String? = null,
)

/**
 * Holds the process-scoped server engine and reactive status snapshot.
 *
 * TODO(Milestone S4): Replace [InMemoryExamStore] with SQLite WAL persistence and crash recovery.
 */
object HostController {
  private val store = InMemoryExamStore()
  private val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 20_000)

  private class ContextBoundReceiptKeyProvider : ReceiptKeyProvider {
    @Volatile
    var delegate: AndroidKeystoreReceiptKeyProvider? = null

    override fun getOrCreateKeyPair(allowCreate: Boolean): Ed25519KeyPair {
      val target = delegate ?: throw ReceiptKeyException(
        "Host storage context is not initialized yet.",
      )
      return target.getOrCreateKeyPair(allowCreate = allowCreate)
    }
  }

  private val receiptKeyProviderProxy = ContextBoundReceiptKeyProvider()

  val engine: ExamEngine = ExamEngine(
    txRunner = store,
    examRepository = store,
    rosterRepository = store,
    sessionRepository = store,
    answerRepository = store,
    submissionRepository = store,
    auditRepository = store,
    teacherAlertRepository = store,
    lifecycleEventRepository = store,
    adminCredentialRepository = store,
    pinHasher = pinHasher,
    receiptKeyProvider = receiptKeyProviderProxy,
  )

  private val _status = MutableStateFlow(ServerStatusSnapshot())
  val status: StateFlow<ServerStatusSnapshot> = _status.asStateFlow()

  @Synchronized
  fun initialize(context: Context) {
    if (receiptKeyProviderProxy.delegate == null) {
      receiptKeyProviderProxy.delegate = AndroidKeystoreReceiptKeyProvider(context.applicationContext)
    }
    val provider = receiptKeyProviderProxy.delegate ?: return
    if (provider.hasPersistedKey()) {
      try {
        provider.getOrCreateKeyPair(allowCreate = false)
      } catch (e: ReceiptKeyException) {
        reportReceiptKeyFailure(e)
      }
    }
  }

  /**
   * Fail-closed startup guard for the receipt signing key.
   * Allows initial key generation only when no exam is active/ended yet and no key file exists;
   * otherwise validates decryption of the persisted key and refuses to start if corrupt/missing.
   */
  @Throws(ReceiptKeyException::class)
  fun ensureReceiptKeyReady(context: Context) {
    initialize(context)
    val examStatus = store.getRuntimeState().status
    val allowCreate = examStatus == ExamStatus.NOT_STARTED
    receiptKeyProviderProxy.getOrCreateKeyPair(allowCreate = allowCreate)
  }

  private fun reportReceiptKeyFailure(e: ReceiptKeyException) {
    val current = _status.value
    _status.value = current.copy(
      state = HostRuntimeState.ERROR,
      errorMessage = "Signing key error (fail-closed): ${e.message}",
    )
  }

  internal fun updateStatus(snapshot: ServerStatusSnapshot) {
    _status.value = snapshot
  }

  fun startServerFromUi(context: Context) {
    try {
      ensureReceiptKeyReady(context)
    } catch (e: ReceiptKeyException) {
      reportReceiptKeyFailure(e)
      return
    }
    val intent = Intent(context, ExamServerService::class.java).apply {
      action = ExamServerService.ACTION_START
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.startForegroundService(intent)
    } else {
      context.startService(intent)
    }
  }

  fun stopServerFromUi(context: Context) {
    val intent = Intent(context, ExamServerService::class.java).apply {
      action = ExamServerService.ACTION_STOP
    }
    context.startService(intent)
  }
}

class ExamServerService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  @Volatile private var httpServer: ExamHttpServer? = null
  @Volatile private var isStartingOrRunning = false

  override fun onCreate() {
    super.onCreate()
    HostController.initialize(this)
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopServerAndService()
      }
      ACTION_START, null -> {
        startServerForeground()
      }
    }
    return START_NOT_STICKY
  }

  private fun startServerForeground() {
    if (isStartingOrRunning) return
    isStartingOrRunning = true

    ensureNotificationChannel()
    val lanIp = LocalNetworkMonitor.resolveLocalLanIpv4Address(this)
    val port = ExamHttpServer.DEFAULT_DEBUG_HTTP_PORT

    HostController.updateStatus(
      ServerStatusSnapshot(
        state = HostRuntimeState.STARTING,
        address = lanIp,
        port = port,
        isDebugBuild = BuildConfig.DEBUG,
      ),
    )

    val initialNotification = buildStatusNotification(lanIp, port)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        NOTIFICATION_ID,
        initialNotification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      )
    } else {
      startForeground(NOTIFICATION_ID, initialNotification)
    }

    serviceScope.launch {
      try {
        val server = withContext(Dispatchers.IO) {
          HostController.ensureReceiptKeyReady(this@ExamServerService)
          val bindHost = lanIp ?: if (BuildConfig.DEBUG) {
            "0.0.0.0"
          } else {
            throw IllegalStateException(
              "No active local Wi-Fi or Ethernet IPv4 address available; refusing 0.0.0.0 bind in release build.",
            )
          }
          Log.i(
            TAG,
            "Selected ExamHttpServer bind host: $bindHost:$port (lanIpDetected=${lanIp != null}, debugWildcardFallback=${lanIp == null})",
          )
          ExamHttpServer(
            examEngine = HostController.engine,
            isDebugBuild = BuildConfig.DEBUG,
          ).also {
            it.start(host = bindHost, port = port)
          }
        }
        if (!isStartingOrRunning) {
          withContext(Dispatchers.IO) { server.stopGracefully() }
          return@launch
        }
        httpServer = server

        HostController.updateStatus(
          ServerStatusSnapshot(
            state = HostRuntimeState.RUNNING,
            address = lanIp,
            port = port,
            startedAtMs = System.currentTimeMillis(),
            isDebugBuild = BuildConfig.DEBUG,
          ),
        )
        Log.i(TAG, "ExamMaker server started (debugPlainHttp=${BuildConfig.DEBUG}, port=$port)")
      } catch (e: Exception) {
        isStartingOrRunning = false
        Log.e(TAG, "Failed to start server: ${e.message}")
        HostController.updateStatus(
          ServerStatusSnapshot(
            state = HostRuntimeState.ERROR,
            address = lanIp,
            port = port,
            isDebugBuild = BuildConfig.DEBUG,
            errorMessage = e.message ?: "Unable to start server.",
          ),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  private fun stopServerAndService() {
    isStartingOrRunning = false
    val serverToStop = httpServer
    httpServer = null

    HostController.updateStatus(
      HostController.status.value.copy(state = HostRuntimeState.STOPPING),
    )

    serviceScope.launch {
      withContext(Dispatchers.IO) {
        serverToStop?.stopGracefully()
      }
      HostController.updateStatus(
        ServerStatusSnapshot(
          state = HostRuntimeState.STOPPED,
          address = LocalNetworkMonitor.resolveLocalLanIpv4Address(this@ExamServerService),
          port = ExamHttpServer.DEFAULT_DEBUG_HTTP_PORT,
          startedAtMs = null,
          isDebugBuild = BuildConfig.DEBUG,
        ),
      )
      Log.i(TAG, "ExamMaker server stopped gracefully.")
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.w(TAG, "Foreground service timeout callback received; stopping gracefully.")
    stopServerAndService()
  }

  override fun onDestroy() {
    isStartingOrRunning = false
    val serverToStop = httpServer
    httpServer = null
    if (serverToStop != null) {
      Thread { serverToStop.stopGracefully() }.start()
    }
    serviceScope.cancel()
    if (HostController.status.value.state == HostRuntimeState.RUNNING) {
      HostController.updateStatus(
        ServerStatusSnapshot(
          state = HostRuntimeState.STOPPED,
          isDebugBuild = BuildConfig.DEBUG,
        ),
      )
    }
    super.onDestroy()
  }

  private fun ensureNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java) ?: return
      val existing = manager.getNotificationChannel(CHANNEL_ID)
      if (existing == null) {
        val channel = NotificationChannel(
          CHANNEL_ID,
          getString(R.string.notification_channel_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = getString(R.string.notification_channel_description)
          setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
      }
    }
  }

  private fun buildStatusNotification(lanIp: String?, port: Int): Notification {
    val openAppIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val stopIntent = PendingIntent.getService(
      this,
      1,
      Intent(this, ExamServerService::class.java).apply { action = ACTION_STOP },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val addressLine = if (lanIp != null) {
      "http://$lanIp:$port (NOT SECURE - dev only)"
    } else {
      "Port $port (NOT SECURE - dev only)"
    }

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload_done)
      .setContentTitle(getString(R.string.notification_title_running))
      .setContentText(addressLine)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openAppIntent)
      .addAction(
        android.R.drawable.ic_media_pause,
        getString(R.string.notification_stop_action),
        stopIntent,
      )
      .build()
  }

  companion object {
    const val TAG = "ExamServerService"
    const val CHANNEL_ID = "exam_server_status"
    const val NOTIFICATION_ID = 1001
    const val ACTION_START = "com.example.host.ACTION_START"
    const val ACTION_STOP = "com.example.host.ACTION_STOP"
  }
}
