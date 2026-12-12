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
import com.example.host.crypto.AndroidKeystoreTlsCertificateProvider
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.network.LocalNetworkMonitor
import com.example.host.server.ExamHttpServer
import com.example.host.server.LiveWebSocketHub
import com.example.host.server.TransportMode
import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.JoinQrUri
import com.exammaker.engine.crypto.LoadedTlsKeyStore
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.crypto.VerificationCode
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.persistence.AdminCredentialRepository
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.TlsCertificateProvider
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
  val currentLanAddress: String? = null,
  val networkChanged: Boolean = false,
  val port: Int = ExamHttpServer.DEFAULT_HTTPS_PORT,
  val startedAtMs: Long? = null,
  val isDebugBuild: Boolean = BuildConfig.DEBUG,
  val tlsFingerprintHex: String? = null,
  val receiptPublicKeyBase64Url: String? = null,
  val pairingJoinCode: String = HostController.DEFAULT_PAIRING_JOIN_CODE,
  val verificationCode: String? = null,
  val joinQrUri: String? = null,
  val isAdminPasswordConfigured: Boolean = false,
  val isTeacherUnlocked: Boolean = false,
  val adminAuthError: String? = null,
  val errorMessage: String? = null,
)

/**
 * Holds the process-scoped server engine, Keystore providers, live WebSocket hub,
 * and reactive host status snapshot.
 *
 * TODO(Milestone S4): Replace [InMemoryExamStore] with SQLite WAL persistence and crash recovery.
 */
object HostController {
  const val DEFAULT_PAIRING_JOIN_CODE = "EXM843"

  private val store = InMemoryExamStore()
  private val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 20_000)

  @Volatile
  private var adminPasswordStore: FileAdminPasswordStore? = null

  @Volatile
  private var activeAdminToken: String? = null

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

  private class ContextBoundTlsCertificateProvider : TlsCertificateProvider {
    @Volatile
    var delegate: AndroidKeystoreTlsCertificateProvider? = null

    override fun spkiFingerprintHex(): String {
      val target = delegate ?: throw TlsException("TLS storage context is not initialized yet.")
      return target.spkiFingerprintHex()
    }

    override fun loadOrCreateKeyStore(allowCreate: Boolean): LoadedTlsKeyStore {
      val target = delegate ?: throw TlsException("TLS storage context is not initialized yet.")
      return target.loadOrCreateKeyStore(allowCreate = allowCreate)
    }
  }

  private val adminCredentialRepository = object : AdminCredentialRepository {
    override fun findAdminByTokenHash(tokenHashHex: String): AdminTokenRecord? =
      store.findAdminByTokenHash(tokenHashHex)

    override fun saveAdminToken(tokenRecord: AdminTokenRecord) {
      store.saveAdminToken(tokenRecord)
    }

    override fun revokeAdminToken(tokenHashHex: String) {
      store.revokeAdminToken(tokenHashHex)
    }

    override fun getAdminPasswordRecord(): AdminPasswordRecord? =
      adminPasswordStore?.read() ?: store.getAdminPasswordRecord()

    override fun saveAdminPasswordRecord(record: AdminPasswordRecord) {
      store.saveAdminPasswordRecord(record)
      adminPasswordStore?.write(record)
    }
  }

  private val receiptKeyProviderProxy = ContextBoundReceiptKeyProvider()
  private val tlsCertificateProviderProxy = ContextBoundTlsCertificateProvider()

  val liveHub: LiveWebSocketHub = LiveWebSocketHub({ engine })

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
    adminCredentialRepository = adminCredentialRepository,
    pinHasher = pinHasher,
    receiptKeyProvider = receiptKeyProviderProxy,
    onLiveEvent = { event -> liveHub.dispatch(event) },
  )

  private val _status = MutableStateFlow(ServerStatusSnapshot())
  val status: StateFlow<ServerStatusSnapshot> = _status.asStateFlow()

  internal fun tlsProvider(): TlsCertificateProvider = tlsCertificateProviderProxy

  @Synchronized
  fun initialize(context: Context) {
    val appCtx = context.applicationContext
    if (receiptKeyProviderProxy.delegate == null) {
      receiptKeyProviderProxy.delegate = AndroidKeystoreReceiptKeyProvider(appCtx)
    }
    if (tlsCertificateProviderProxy.delegate == null) {
      tlsCertificateProviderProxy.delegate = AndroidKeystoreTlsCertificateProvider(appCtx)
    }
    if (adminPasswordStore == null) {
      adminPasswordStore = FileAdminPasswordStore(appCtx)
    }

    var pk: String? = _status.value.receiptPublicKeyBase64Url
    var fp: String? = _status.value.tlsFingerprintHex

    val rProvider = receiptKeyProviderProxy.delegate
    if (rProvider != null && rProvider.hasPersistedKey()) {
      try {
        pk = rProvider.getOrCreateKeyPair(allowCreate = false).publicKeyBase64Url()
      } catch (e: ReceiptKeyException) {
        reportSecurityKeyFailure("Signing key error (fail-closed): ${e.message}")
      }
    }

    val tProvider = tlsCertificateProviderProxy.delegate
    if (tProvider != null && tProvider.hasPersistedCertificate()) {
      try {
        fp = tProvider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex
      } catch (e: TlsException) {
        reportSecurityKeyFailure("TLS certificate error (fail-closed): ${e.message}")
      }
    }

    val configured = engine.isAdminPasswordConfigured()
    val detectedIp = LocalNetworkMonitor.resolveLocalLanIpv4Address(appCtx)
    val effectiveCode = store.getExamDefinition()?.joinCode ?: _status.value.pairingJoinCode
    _status.value = rebuildDerivedPairing(_status.value.copy(
      currentLanAddress = detectedIp ?: _status.value.currentLanAddress,
      receiptPublicKeyBase64Url = pk,
      tlsFingerprintHex = fp,
      pairingJoinCode = effectiveCode,
      isAdminPasswordConfigured = configured,
      isTeacherUnlocked = activeAdminToken != null,
    ))
  }

  /**
   * Fail-closed startup guard for both the Ed25519 receipt signing key (`pk`) and
   * the self-signed EC P-256 TLS certificate (`fp`).
   */
  fun ensureSecurityMaterialReady(context: Context): Pair<String, String> {
    initialize(context)
    val examStatus = store.getRuntimeState().status
    val allowCreateReceipt = examStatus == ExamStatus.NOT_STARTED
    val pk = receiptKeyProviderProxy.getOrCreateKeyPair(allowCreate = allowCreateReceipt).publicKeyBase64Url()
    val fp = tlsCertificateProviderProxy.loadOrCreateKeyStore(allowCreate = true).spkiFingerprintHex

    val current = _status.value
    _status.value = rebuildDerivedPairing(
      current.copy(
        receiptPublicKeyBase64Url = pk,
        tlsFingerprintHex = fp,
        errorMessage = if (current.state == HostRuntimeState.ERROR) current.errorMessage else null,
      ),
    )
    return fp to pk
  }

  fun setupAdminPassword(context: Context, password: String): Boolean {
    initialize(context)
    return try {
      val login = engine.setupAdminPassword(password)
      activeAdminToken = login.adminToken
      _status.value = _status.value.copy(
        isAdminPasswordConfigured = true,
        isTeacherUnlocked = true,
        adminAuthError = null,
      )
      true
    } catch (e: EngineException) {
      _status.value = _status.value.copy(adminAuthError = formatAdminAuthError(e))
      false
    }
  }

  fun unlockTeacher(context: Context, password: String): Boolean {
    initialize(context)
    return try {
      val login = engine.loginAdmin(password, clientKey = "local-host-ui")
      activeAdminToken = login.adminToken
      _status.value = _status.value.copy(
        isAdminPasswordConfigured = true,
        isTeacherUnlocked = true,
        adminAuthError = null,
      )
      true
    } catch (e: EngineException) {
      _status.value = _status.value.copy(adminAuthError = formatAdminAuthError(e))
      false
    }
  }

  fun lockTeacher() {
    val token = activeAdminToken
    if (token != null) {
      runCatching { engine.logoutAdmin(token) }
    }
    activeAdminToken = null
    _status.value = _status.value.copy(
      isTeacherUnlocked = false,
      adminAuthError = null,
    )
  }

  fun clearAdminAuthError() {
    if (_status.value.adminAuthError != null) {
      _status.value = _status.value.copy(adminAuthError = null)
    }
  }

  fun updatePairingJoinCode(code: String) {
    val normalized = code.trim().uppercase().filter { it.isLetterOrDigit() }.take(12)
    if (normalized.length < 4) return
    _status.value = rebuildDerivedPairing(_status.value.copy(pairingJoinCode = normalized))
  }

  private fun formatAdminAuthError(e: EngineException): String {
    val retrySecs = e.retryAfterMsOrSeconds()
    return if (retrySecs != null) {
      "${e.error.message} (wait ${retrySecs}s)"
    } else {
      e.error.message
    }
  }

  private fun EngineException.retryAfterMsOrSeconds(): Long? {
    val ms = error.retryAfterMs ?: return null
    return ((ms + 999L) / 1000L).coerceAtLeast(1L)
  }

  private fun reportSecurityKeyFailure(message: String) {
    val current = _status.value
    _status.value = current.copy(
      state = HostRuntimeState.ERROR,
      errorMessage = message,
    )
  }

  internal fun updateStatus(snapshot: ServerStatusSnapshot) {
    _status.value = rebuildDerivedPairing(snapshot)
  }

  internal fun onNetworkLanAddressChanged(newLanIp: String?) {
    val current = _status.value
    val changed = current.state == HostRuntimeState.RUNNING &&
      current.address != null &&
      current.address != newLanIp
    _status.value = rebuildDerivedPairing(
      current.copy(
        currentLanAddress = newLanIp,
        networkChanged = changed,
      ),
    )
  }

  private fun rebuildDerivedPairing(snapshot: ServerStatusSnapshot): ServerStatusSnapshot {
    val fp = snapshot.tlsFingerprintHex
    val pk = snapshot.receiptPublicKeyBase64Url
    val code = snapshot.pairingJoinCode
    val effectiveHost = snapshot.currentLanAddress ?: snapshot.address
    val verCode = if (fp != null && code.length >= 4) {
      runCatching { VerificationCode.compute(code, fp) }.getOrNull()
    } else {
      null
    }
    val qrUri = if (fp != null && pk != null && effectiveHost != null && code.length >= 4) {
      runCatching {
        JoinQrUri.build(
          host = effectiveHost,
          port = snapshot.port,
          code = code,
          fingerprintHex = fp,
          receiptPublicKey = pk,
        )
      }.getOrNull()
    } else {
      null
    }
    return snapshot.copy(
      verificationCode = verCode,
      joinQrUri = qrUri,
    )
  }

  fun startServerFromUi(context: Context) {
    initialize(context)
    if (!engine.isAdminPasswordConfigured() || activeAdminToken == null) {
      _status.value = _status.value.copy(
        adminAuthError = "Unlock with teacher password before starting the server.",
      )
      return
    }
    try {
      ensureSecurityMaterialReady(context)
    } catch (e: ReceiptKeyException) {
      reportSecurityKeyFailure("Signing key error (fail-closed): ${e.message}")
      return
    } catch (e: TlsException) {
      reportSecurityKeyFailure("TLS certificate error (fail-closed): ${e.message}")
      return
    }
    startServiceAction(context, ExamServerService.ACTION_START)
  }

  fun stopServerFromUi(context: Context) {
    startServiceAction(context, ExamServerService.ACTION_STOP)
  }

  fun rebindServerFromUi(context: Context) {
    if (!engine.isAdminPasswordConfigured() || activeAdminToken == null) {
      _status.value = _status.value.copy(
        adminAuthError = "Unlock with teacher password before rebinding the server.",
      )
      return
    }
    startServiceAction(context, ExamServerService.ACTION_REBIND)
  }

  private fun startServiceAction(context: Context, actionName: String) {
    val intent = Intent(context, ExamServerService::class.java).apply {
      action = actionName
    }
    if (actionName == ExamServerService.ACTION_STOP) {
      context.startService(intent)
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.startForegroundService(intent)
    } else {
      context.startService(intent)
    }
  }
}

class ExamServerService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  @Volatile private var httpServer: ExamHttpServer? = null
  @Volatile private var isStartingOrRunning = false
  private var networkCallbackHandle: AutoCloseable? = null

  override fun onCreate() {
    super.onCreate()
    HostController.initialize(this)
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> stopServerAndService()
      ACTION_REBIND -> rebindServerForeground()
      ACTION_START, null -> startServerForeground()
    }
    return START_NOT_STICKY
  }

  private fun startServerForeground() {
    if (isStartingOrRunning) return
    isStartingOrRunning = true

    ensureNotificationChannel()
    val lanIp = LocalNetworkMonitor.resolveLocalLanIpv4Address(this)
    val port = ExamHttpServer.DEFAULT_HTTPS_PORT

    val current = HostController.status.value
    HostController.updateStatus(
      current.copy(
        state = HostRuntimeState.STARTING,
        address = lanIp,
        currentLanAddress = lanIp,
        networkChanged = false,
        port = port,
        isDebugBuild = BuildConfig.DEBUG,
        errorMessage = null,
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

    registerNetworkObserver()

    serviceScope.launch {
      try {
        val (server, fp, pk) = withContext(Dispatchers.IO) {
          val (fpHex, pkB64) = HostController.ensureSecurityMaterialReady(this@ExamServerService)
          val bindHost = lanIp ?: if (BuildConfig.DEBUG) {
            "0.0.0.0"
          } else {
            throw IllegalStateException(
              "No active local Wi-Fi or Ethernet IPv4 address available; refusing 0.0.0.0 bind in release build.",
            )
          }
          Log.i(
            TAG,
            "Selected ExamHttpServer (HTTPS TLS 1.2+) bind host: $bindHost:$port (lanIpDetected=${lanIp != null}, debugWildcardFallback=${lanIp == null})",
          )
          val s = ExamHttpServer(
            examEngine = HostController.engine,
            isDebugBuild = BuildConfig.DEBUG,
            tlsCertificateProvider = HostController.tlsProvider(),
            liveHub = HostController.liveHub,
          ).also {
            it.start(host = bindHost, port = port, mode = TransportMode.HTTPS_TLS)
          }
          Triple(s, fpHex, pkB64)
        }
        if (!isStartingOrRunning) {
          withContext(Dispatchers.IO) { server.stopGracefully() }
          return@launch
        }
        httpServer = server

        val latest = HostController.status.value
        HostController.updateStatus(
          latest.copy(
            state = HostRuntimeState.RUNNING,
            address = lanIp,
            currentLanAddress = lanIp,
            networkChanged = false,
            port = server.boundPort,
            startedAtMs = System.currentTimeMillis(),
            isDebugBuild = BuildConfig.DEBUG,
            tlsFingerprintHex = fp,
            receiptPublicKeyBase64Url = pk,
            errorMessage = null,
          ),
        )
        Log.i(TAG, "ExamMaker TLS server started on port=${server.boundPort}")
      } catch (e: Exception) {
        isStartingOrRunning = false
        unregisterNetworkObserver()
        Log.e(TAG, "Failed to start TLS server: ${e.message}")
        val latest = HostController.status.value
        HostController.updateStatus(
          latest.copy(
            state = HostRuntimeState.ERROR,
            address = lanIp,
            port = port,
            isDebugBuild = BuildConfig.DEBUG,
            errorMessage = e.message ?: "Unable to start TLS server.",
          ),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  private fun rebindServerForeground() {
    val existing = httpServer
    httpServer = null
    isStartingOrRunning = false
    serviceScope.launch {
      withContext(Dispatchers.IO) {
        existing?.stopGracefully()
      }
      startServerForeground()
    }
  }

  private fun stopServerAndService() {
    isStartingOrRunning = false
    unregisterNetworkObserver()
    val serverToStop = httpServer
    httpServer = null

    HostController.updateStatus(
      HostController.status.value.copy(state = HostRuntimeState.STOPPING, networkChanged = false),
    )

    serviceScope.launch {
      withContext(Dispatchers.IO) {
        serverToStop?.stopGracefully()
      }
      val latest = HostController.status.value
      val currentIp = LocalNetworkMonitor.resolveLocalLanIpv4Address(this@ExamServerService)
      HostController.updateStatus(
        latest.copy(
          state = HostRuntimeState.STOPPED,
          address = currentIp,
          currentLanAddress = currentIp,
          networkChanged = false,
          port = ExamHttpServer.DEFAULT_HTTPS_PORT,
          startedAtMs = null,
          isDebugBuild = BuildConfig.DEBUG,
        ),
      )
      Log.i(TAG, "ExamMaker server stopped gracefully.")
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  private fun registerNetworkObserver() {
    unregisterNetworkObserver()
    networkCallbackHandle = LocalNetworkMonitor.registerNetworkChangeCallback(this) { newIp ->
      HostController.onNetworkLanAddressChanged(newIp)
      if (isStartingOrRunning) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildStatusNotification(newIp, HostController.status.value.port))
      }
    }
  }

  private fun unregisterNetworkObserver() {
    try {
      networkCallbackHandle?.close()
    } catch (_: Exception) {
    }
    networkCallbackHandle = null
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.w(TAG, "Foreground service timeout callback received; stopping gracefully.")
    stopServerAndService()
  }

  override fun onDestroy() {
    isStartingOrRunning = false
    unregisterNetworkObserver()
    val serverToStop = httpServer
    httpServer = null
    if (serverToStop != null) {
      Thread { serverToStop.stopGracefully() }.start()
    }
    serviceScope.cancel()
    val current = HostController.status.value
    if (current.state == HostRuntimeState.RUNNING) {
      HostController.updateStatus(
        current.copy(
          state = HostRuntimeState.STOPPED,
          networkChanged = false,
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
      "https://$lanIp:$port (TLS 1.2+)"
    } else {
      "Port $port (HTTPS TLS)"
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
    const val ACTION_REBIND = "com.example.host.ACTION_REBIND"
  }
}
