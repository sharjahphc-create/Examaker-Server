package com.example.host.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.BuildConfig
import com.example.MainActivity
import com.example.R
import com.example.host.backup.SafBackupManager
import com.example.host.crypto.AdminCredentialStorageException
import com.example.host.crypto.AndroidKeystoreReceiptKeyProvider
import com.example.host.crypto.AndroidKeystoreTlsCertificateProvider
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.network.LocalNetworkMonitor
import com.example.host.persistence.ActiveExamMigrationBlockedException
import com.example.host.persistence.BackupHistoryEntity
import com.example.host.persistence.ExamHostDatabase
import com.example.host.persistence.RoomExamStore
import com.example.host.power.HostPowerLockManager
import com.example.host.power.HostReadinessProbe
import com.example.host.power.PowerLockState
import com.example.host.review.AndroidPdfReviewRenderer
import com.example.host.review.ReviewExportManager
import com.example.host.review.SectionZipExportResult
import com.example.host.server.ExamHttpServer
import com.example.host.server.LiveWebSocketHub
import com.example.host.server.TransportMode
import com.exammaker.engine.EngineException
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupExportResult
import com.exammaker.engine.backup.BackupRestoreResult
import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.backup.RecoveryReport
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.JoinQrUri
import com.exammaker.engine.crypto.LoadedTlsKeyStore
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import com.exammaker.engine.crypto.TlsCertificateHealth
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.crypto.VerificationCode
import com.exammaker.engine.LiveDispatchEvent
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.policy.TlsCertificateProvider
import com.exammaker.engine.readiness.HostReadinessReport
import com.exammaker.engine.readiness.ReadinessSeverity
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.ExamQuestionnaireParser
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.GeneratedStudentPin
import com.exammaker.engine.teacher.HelpRequestRow
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.QuestionCsvImportRequest
import com.exammaker.engine.teacher.QuestionCsvImportResult
import com.exammaker.engine.teacher.QuestionCsvParser
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherMessageCreate
import com.exammaker.engine.teacher.TeacherTemplates
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HostRuntimeState {
  STOPPED,
  STARTING,
  RUNNING,
  STOPPING,
  ERROR,
}

data class BackupHistorySummary(
  val id: Long,
  val createdAtMs: Long,
  val kind: String,
  val destinationLabel: String,
  val payloadSha256Hex: String,
  val sizeBytes: Long,
  val success: Boolean,
  val detail: String,
)

data class ServerStatusSnapshot(
  val state: HostRuntimeState = HostRuntimeState.STOPPED,
  val address: String? = null,
  val currentLanAddress: String? = null,
  val networkChanged: Boolean = false,
  val port: Int = ExamHttpServer.DEFAULT_HTTPS_PORT,
  val startedAtMs: Long? = null,
  val isDebugBuild: Boolean = BuildConfig.DEBUG,
  val tlsFingerprintHex: String? = null,
  val tlsCertExpiresAtMs: Long? = null,
  val tlsCertExpiringSoon: Boolean = false,
  val tlsCertExpired: Boolean = false,
  val tlsSanMismatch: Boolean = false,
  val tlsWarningMessage: String? = null,
  val receiptPublicKeyBase64Url: String? = null,
  val pairingJoinCode: String = HostController.generateDefaultPairingJoinCode(),
  val verificationCode: String? = null,
  val joinQrUri: String? = null,
  val isAdminPasswordConfigured: Boolean = false,
  val isTeacherUnlocked: Boolean = false,
  val adminAuthError: String? = null,
  val errorMessage: String? = null,
  // Milestone S4 — Persistence, Recovery & Encrypted Backups
  val persistenceReady: Boolean = false,
  val databaseSchemaVersion: Int = ExamHostDatabase.CURRENT_VERSION,
  val recoveryReport: RecoveryReport? = null,
  val backupFolderUri: String? = null,
  val hasAutoBackupPassphrase: Boolean = false,
  val lastBackupMessage: String? = null,
  val backupErrorMessage: String? = null,
  val recentBackups: List<BackupHistorySummary> = emptyList(),
  // Milestone S5 — Power, Thermal, Storage Readiness & Active-Exam Locks
  val examStatus: ExamStatus = ExamStatus.NOT_STARTED,
  val readinessReport: HostReadinessReport? = null,
  val wakeLockHeld: Boolean = false,
  val wifiLockHeld: Boolean = false,
  // Milestone S6 — Teacher Dashboard, Roster, Grading, Regrade & Make-Up
  val dashboardSummary: LiveDashboardSummary? = null,
  val resultsReport: ExamResultsReport? = null,
  val selectedSectionFilter: String? = null,
  val teacherActionMessage: String? = null,
  val teacherErrorMessage: String? = null,
  val lastGeneratedPins: List<GeneratedStudentPin> = emptyList(),
  // Tier 1 — Review, Broadcast Messages, Help Requests & Question CSV Import
  val openHelpRequests: List<HelpRequestRow> = emptyList(),
  val lastBroadcastResult: String? = null,
  val activeStudentReview: StudentReview? = null,
  val reviewIncludeCorrectAnswers: Boolean = false,
  val reviewIncludeScore: Boolean = false,
  val cachedReviewPdfPath: String? = null,
  val zipExportProgress: Pair<Int, Int>? = null,
  val lastZipExportResult: SectionZipExportResult? = null,
  val pendingQuestionCsvPreview: QuestionCsvImportResult? = null,
)

/**
 * Holds the process-scoped Room/SQLite WAL store, pure-JVM ExamEngine, encrypted backup service,
 * Android Keystore key providers, live WebSocket hub, and reactive host status snapshot.
 */
object HostController {
  const val AUTO_BACKUP_INTERVAL_MS = 5 * 60_000L

  fun generateDefaultPairingJoinCode(): String = ExamEngine.generateRandomJoinCode()

  private val pinHasher = Pbkdf2HmacSha256PinHasher(
    iterations = Pbkdf2HmacSha256PinHasher.DEFAULT_STUDENT_PIN_ITERATIONS,
  )
  private val adminPasswordHasher = Pbkdf2HmacSha256PinHasher(
    iterations = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS,
  )

  @Volatile
  private var adminPasswordStore: FileAdminPasswordStore? = null

  @Volatile
  private var database: ExamHostDatabase? = null

  @Volatile
  private var roomStore: RoomExamStore? = null

  @Volatile
  private var engineInstance: ExamEngine? = null

  @Volatile
  private var backupServiceInstance: ExamBackupService? = null

  @Volatile
  private var appContext: Context? = null

  @Volatile
  private var activeAdminToken: String? = null

  private val backupPassphraseLock = Any()

  /**
   * Teacher's in-memory backup passphrase for automatic periodic & final SAF backups.
   * Stored as a zeroizable [CharArray] (never persisted to disk or logged) and overwritten
   * with NUL characters when cleared or when teacher controls are locked (SEC-P2.6-04).
   */
  private var inMemoryAutoBackupPassphrase: CharArray? = null

  @Volatile
  private var pendingQuestionCsvRawText: String? = null

  private fun wipeAutoBackupPassphrase() {
    synchronized(backupPassphraseLock) {
      inMemoryAutoBackupPassphrase?.fill('\u0000')
      inMemoryAutoBackupPassphrase = null
    }
  }

  @androidx.annotation.VisibleForTesting
  internal fun peekAutoBackupPassphraseBufferForTesting(): CharArray? =
    synchronized(backupPassphraseLock) { inMemoryAutoBackupPassphrase }

  val pdfRenderer: AndroidPdfReviewRenderer = AndroidPdfReviewRenderer()

  private class ContextBoundReceiptKeyProvider : ReceiptKeyProvider {
    @Volatile
    var delegate: ReceiptKeyProvider? = null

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

    override fun inspectCertificateHealth(
      bindIp: String?,
      warningWindowDays: Int,
    ): TlsCertificateHealth? {
      val target = delegate ?: return null
      return target.inspectCertificateHealth(bindIp = bindIp, warningWindowDays = warningWindowDays)
    }

    override fun rotateCertificate(): LoadedTlsKeyStore {
      val target = delegate ?: throw TlsException("TLS storage context is not initialized yet.")
      return target.rotateCertificate()
    }
  }

  private val receiptKeyProviderProxy = ContextBoundReceiptKeyProvider()
  private val tlsCertificateProviderProxy = ContextBoundTlsCertificateProvider()
  @Volatile
  private var lanIpProviderForTesting: (() -> String?)? = null

  val liveHub: LiveWebSocketHub = LiveWebSocketHub({ requireEngine() })

  val engine: ExamEngine
    get() = requireEngine()

  private val _status = MutableStateFlow(ServerStatusSnapshot())
  val status: StateFlow<ServerStatusSnapshot> = _status.asStateFlow()

  internal fun tlsProvider(): TlsCertificateProvider = tlsCertificateProviderProxy

  private fun requireEngine(): ExamEngine =
    engineInstance ?: throw IllegalStateException("HostController must be initialized before accessing ExamEngine.")

  private fun requireRoomStore(): RoomExamStore =
    roomStore ?: throw IllegalStateException("HostController RoomExamStore is not initialized yet.")

  private fun requireBackupService(): ExamBackupService =
    backupServiceInstance ?: throw IllegalStateException("HostController ExamBackupService is not initialized yet.")

  @androidx.annotation.VisibleForTesting
  @Synchronized
  fun resetForTesting() {
    try {
      roomStore?.close()
      database?.close()
    } catch (_: Exception) {
    }
    database = null
    roomStore = null
    engineInstance = null
    backupServiceInstance = null
    appContext = null
    activeAdminToken = null
    wipeAutoBackupPassphrase()
    pendingQuestionCsvRawText = null
    adminPasswordStore = null
    receiptKeyProviderProxy.delegate = null
    tlsCertificateProviderProxy.delegate = null
    lanIpProviderForTesting = null
    _status.value = ServerStatusSnapshot()
  }

  @androidx.annotation.VisibleForTesting
  fun setReceiptKeyProviderForTesting(provider: ReceiptKeyProvider?) {
    receiptKeyProviderProxy.delegate = provider
  }

  @androidx.annotation.VisibleForTesting
  fun setTlsCertificateProviderForTesting(provider: AndroidKeystoreTlsCertificateProvider?) {
    tlsCertificateProviderProxy.delegate = provider
  }

  @androidx.annotation.VisibleForTesting
  fun setLanIpProviderForTesting(provider: (() -> String?)?) {
    lanIpProviderForTesting = provider
  }

  private fun resolveLanIp(context: Context): String? =
    lanIpProviderForTesting?.invoke() ?: LocalNetworkMonitor.resolveLocalLanIpv4Address(context.applicationContext)

  /**
   * Initializes app-private SQLite WAL storage, Keystore providers, startup integrity checks,
   * and recovery report. Must be called from a background/IO thread (never Android main thread).
   */
  @Synchronized
  fun initialize(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    if (receiptKeyProviderProxy.delegate == null) {
      receiptKeyProviderProxy.delegate = AndroidKeystoreReceiptKeyProvider(appCtx)
    }
    if (tlsCertificateProviderProxy.delegate == null) {
      tlsCertificateProviderProxy.delegate = AndroidKeystoreTlsCertificateProvider(appCtx)
    }
    if (adminPasswordStore == null) {
      adminPasswordStore = FileAdminPasswordStore(appCtx)
    }

    if (roomStore == null) {
      try {
        val db = ExamHostDatabase.openPersistent(appCtx)
        val pwStore = checkNotNull(adminPasswordStore)
        val store = RoomExamStore(
          database = db,
          adminPasswordReader = { pwStore.read() },
          adminPasswordWriter = { pwStore.write(it) },
        )
        database = db
        roomStore = store
        engineInstance = ExamEngine(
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
          onLiveEvent = { event ->
            if (event is LiveDispatchEvent.ExamStatusBroadcast) {
              _status.value = _status.value.copy(examStatus = event.status)
            }
            liveHub.dispatch(event)
          },
          teacherMessageRepository = store,
          helpRequestRepository = store,
          adminPasswordHasher = adminPasswordHasher,
        )
        backupServiceInstance = ExamBackupService(
          txRunner = store,
          examRepository = store,
          rosterRepository = store,
          sessionRepository = store,
          submissionRepository = store,
          auditRepository = store,
          teacherAlertRepository = store,
          lifecycleEventRepository = store,
          snapshotPort = store,
        )
      } catch (e: ActiveExamMigrationBlockedException) {
        reportCriticalFailure(e.message ?: "Database migration blocked while exam is active.")
        return
      } catch (e: Exception) {
        reportCriticalFailure("Database startup failed (fail-closed): ${e.message ?: e.javaClass.simpleName}")
        return
      }
    }

    val store = requireRoomStore()
    val eng = requireEngine()
    val currentExamStatus = store.getRuntimeState().status

    var pk: String? = _status.value.receiptPublicKeyBase64Url
    var fp: String? = _status.value.tlsFingerprintHex

    val rProvider = receiptKeyProviderProxy.delegate
    val hasKey = (rProvider as? AndroidKeystoreReceiptKeyProvider)?.hasPersistedKey() ?: (rProvider != null)
    if (rProvider != null && hasKey) {
      try {
        pk = rProvider.getOrCreateKeyPair(allowCreate = false).publicKeyBase64Url()
      } catch (e: ReceiptKeyException) {
        reportCriticalFailure("Signing key error (fail-closed): ${e.message}")
      }
    } else if (currentExamStatus != ExamStatus.NOT_STARTED) {
      reportCriticalFailure(
        "Signing key error (fail-closed): Receipt signing key file is missing while exam is ${currentExamStatus.name}.",
      )
    }

    val detectedIp = resolveLanIp(appCtx)
    var tlsHealth: TlsCertificateHealth? = null
    val tProvider = tlsCertificateProviderProxy.delegate
    if (tProvider != null && tProvider.hasPersistedCertificate()) {
      try {
        tlsHealth = tProvider.inspectCertificateHealth(bindIp = detectedIp)
        if (tlsHealth != null && (tlsHealth.isExpired || tlsHealth.isNotYetValid)) {
          val canAutoRotate = currentExamStatus != ExamStatus.ACTIVE &&
            _status.value.state == HostRuntimeState.STOPPED
          if (canAutoRotate) {
            val rotated = tProvider.rotateCertificate()
            fp = rotated.spkiFingerprintHex
            tlsHealth = tProvider.inspectCertificateHealth(bindIp = detectedIp)
            store.appendAudit(
              timestampMs = System.currentTimeMillis(),
              eventType = "TLS_CERTIFICATE_AUTO_ROTATED",
              actorType = "SYSTEM",
              actorId = "host_startup",
              summary = "Expired TLS certificate auto-rotated before exam start (fp=${fp.take(12)}).",
            )
          } else {
            reportCriticalFailure(
              "TLS certificate error (fail-closed): persisted TLS certificate is expired while exam is ${currentExamStatus.name}.",
            )
          }
        } else {
          fp = tProvider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex
        }
      } catch (e: TlsException) {
        reportCriticalFailure("TLS certificate error (fail-closed): ${e.message}")
      }
    }

    val report = store.runIntegrityAndRecoveryCheck()
    val readiness = HostReadinessProbe.captureAndEvaluate(appCtx)
    var adminStoreCorruptError: String? = null
    val configured = try {
      eng.isAdminPasswordConfigured()
    } catch (e: AdminCredentialStorageException) {
      adminStoreCorruptError = "Admin credential store error (fail-closed): ${e.message}"
      true
    }
    val effectiveCode = store.getExamDefinition()?.joinCode ?: _status.value.pairingJoinCode
    val savedFolderUri = store.getBackupTreeUri()
    val history = store.listRecentBackupHistory().map { it.toSummary() }

    val existingState = _status.value
    val nextState = if (!report.isHealthy || adminStoreCorruptError != null) {
      HostRuntimeState.ERROR
    } else {
      existingState.state
    }
    val nextError = when {
      adminStoreCorruptError != null -> adminStoreCorruptError
      !report.isHealthy -> "Database integrity check failed (fail-closed): ${report.issues.joinToString("; ")}"
      else -> existingState.errorMessage
    }

    _status.value = rebuildDerivedPairing(
      existingState.copy(
        state = nextState,
        errorMessage = nextError,
        currentLanAddress = detectedIp ?: existingState.currentLanAddress,
        receiptPublicKeyBase64Url = pk,
        tlsFingerprintHex = fp,
        tlsCertExpiresAtMs = tlsHealth?.notAfterMs,
        tlsCertExpiringSoon = tlsHealth?.isExpiringSoon == true,
        tlsCertExpired = tlsHealth?.isExpired == true,
        tlsSanMismatch = tlsHealth != null && !tlsHealth.matchesBindIp,
        tlsWarningMessage = buildTlsWarningMessage(tlsHealth, detectedIp),
        pairingJoinCode = effectiveCode,
        isAdminPasswordConfigured = configured,
        isTeacherUnlocked = activeAdminToken != null,
        persistenceReady = report.isHealthy,
        recoveryReport = report,
        backupFolderUri = savedFolderUri,
        hasAutoBackupPassphrase = synchronized(backupPassphraseLock) {
          inMemoryAutoBackupPassphrase?.isNotEmpty() == true
        },
        recentBackups = history,
        examStatus = currentExamStatus,
        readinessReport = readiness,
      ),
    )
  }

  fun refreshReadiness(context: Context): HostReadinessReport {
    val report = HostReadinessProbe.captureAndEvaluate(context.applicationContext)
    val current = _status.value
    _status.value = current.copy(readinessReport = report)
    return report
  }

  internal fun updatePowerLockState(lockState: PowerLockState) {
    val current = _status.value
    if (current.wakeLockHeld != lockState.wakeLockHeld || current.wifiLockHeld != lockState.wifiLockHeld) {
      _status.value = current.copy(
        wakeLockHeld = lockState.wakeLockHeld,
        wifiLockHeld = lockState.wifiLockHeld,
      )
    }
  }

  /**
   * Fail-closed startup guard for both the Ed25519 receipt signing key (`pk`) and
   * the self-signed EC P-256 TLS certificate (`fp`).
   */
  fun ensureSecurityMaterialReady(context: Context): Pair<String, String> {
    initialize(context)
    val store = requireRoomStore()
    val examStatus = store.getRuntimeState().status
    val allowCreateReceipt = examStatus == ExamStatus.NOT_STARTED
    val pk = receiptKeyProviderProxy.getOrCreateKeyPair(allowCreate = allowCreateReceipt).publicKeyBase64Url()
    val fp = tlsCertificateProviderProxy.loadOrCreateKeyStore(allowCreate = true).spkiFingerprintHex
    val bindIp = _status.value.currentLanAddress ?: resolveLanIp(context.applicationContext)
    val tlsHealth = runCatching { tlsCertificateProviderProxy.inspectCertificateHealth(bindIp = bindIp) }.getOrNull()

    val current = _status.value
    _status.value = rebuildDerivedPairing(
      current.copy(
        receiptPublicKeyBase64Url = pk,
        tlsFingerprintHex = fp,
        tlsCertExpiresAtMs = tlsHealth?.notAfterMs,
        tlsCertExpiringSoon = tlsHealth?.isExpiringSoon == true,
        tlsCertExpired = tlsHealth?.isExpired == true,
        tlsSanMismatch = tlsHealth != null && !tlsHealth.matchesBindIp,
        tlsWarningMessage = buildTlsWarningMessage(tlsHealth, bindIp),
        errorMessage = if (current.state == HostRuntimeState.ERROR) current.errorMessage else null,
      ),
    )
    return fp to pk
  }

  /**
   * Teacher-authenticated TLS certificate rotation (`SEC-P2.3-01`, `SEC-P2.3-03`).
   * Refuses rotation while locked, while the server is running, or while an exam is `ACTIVE`
   * so students' pinned connections are never invalidated mid-exam.
   */
  @Synchronized
  fun rotateTlsCertificate(context: Context): Boolean {
    initialize(context)
    if (activeAdminToken == null) {
      _status.value = _status.value.copy(
        adminAuthError = "Unlock with teacher password before rotating the TLS certificate.",
      )
      return false
    }
    val current = _status.value
    if (current.examStatus == ExamStatus.ACTIVE) {
      _status.value = current.copy(
        teacherErrorMessage = "Cannot rotate the TLS certificate while an exam is active.",
      )
      return false
    }
    if (current.state == HostRuntimeState.RUNNING || current.state == HostRuntimeState.STARTING) {
      _status.value = current.copy(
        teacherErrorMessage = "Stop the server before rotating the TLS certificate.",
      )
      return false
    }
    val provider = tlsCertificateProviderProxy.delegate
    if (provider == null) {
      _status.value = current.copy(
        teacherErrorMessage = "TLS certificate provider is not initialized.",
      )
      return false
    }
    return try {
      val rotated = provider.rotateCertificate()
      val newFp = rotated.spkiFingerprintHex
      val bindIp = current.currentLanAddress
        ?: resolveLanIp(context.applicationContext)
      val health = provider.inspectCertificateHealth(bindIp = bindIp)
      requireRoomStore().appendAudit(
        timestampMs = System.currentTimeMillis(),
        eventType = "TLS_CERTIFICATE_ROTATED",
        actorType = "TEACHER",
        actorId = "host_console",
        summary = "Teacher rotated TLS certificate (fp=${newFp.take(12)}).",
      )
      _status.value = rebuildDerivedPairing(
        current.copy(
          state = if (current.state == HostRuntimeState.ERROR && current.tlsCertExpired) {
            HostRuntimeState.STOPPED
          } else {
            current.state
          },
          errorMessage = if (current.tlsCertExpired) null else current.errorMessage,
          tlsFingerprintHex = newFp,
          tlsCertExpiresAtMs = health?.notAfterMs,
          tlsCertExpiringSoon = health?.isExpiringSoon == true,
          tlsCertExpired = health?.isExpired == true,
          tlsSanMismatch = health != null && !health.matchesBindIp,
          tlsWarningMessage = buildTlsWarningMessage(health, bindIp),
          teacherActionMessage = "TLS certificate rotated. Have students scan the updated pairing QR code.",
          teacherErrorMessage = null,
        ),
      )
      true
    } catch (e: Exception) {
      _status.value = current.copy(
        teacherErrorMessage = "TLS rotation failed: ${e.message ?: e.javaClass.simpleName}",
      )
      false
    }
  }

  private fun buildTlsWarningMessage(
    health: TlsCertificateHealth?,
    bindIp: String?,
  ): String? {
    if (health == null) return null
    if (health.isExpired) {
      return "TLS certificate has expired. Rotate the certificate before starting an exam so students can scan the updated QR code."
    }
    if (health.isNotYetValid) {
      return "TLS certificate is not yet valid (check device clock)."
    }
    val warnings = buildList {
      if (health.isExpiringSoon) {
        add("TLS certificate expires in ${health.daysRemaining} day(s). Rotate before your next exam.")
      }
      val normalizedBind = bindIp?.trim()?.takeIf { it.isNotEmpty() }
      if (normalizedBind != null && !health.matchesBindIp) {
        add("Network IP ($normalizedBind) is not in the TLS certificate SAN. Rotate the certificate and have students re-scan the QR code.")
      }
    }
    return warnings.takeIf { it.isNotEmpty() }?.joinToString(" ")
  }

  fun runIntegrityCheckNow(context: Context): RecoveryReport {
    initialize(context)
    val store = requireRoomStore()
    val report = store.runIntegrityAndRecoveryCheck()
    val history = store.listRecentBackupHistory().map { it.toSummary() }
    val current = _status.value
    _status.value = current.copy(
      recoveryReport = report,
      recentBackups = history,
      state = if (!report.isHealthy) HostRuntimeState.ERROR else current.state,
      errorMessage = if (!report.isHealthy) {
        "Integrity check failed: ${report.issues.joinToString("; ")}"
      } else if (current.state == HostRuntimeState.ERROR) {
        current.errorMessage
      } else {
        null
      },
    )
    return report
  }

  fun markServerRunningUncleanFlag() {
    roomStore?.markServerRunningUncleanFlag()
  }

  fun checkpointAndMarkCleanShutdown() {
    val store = roomStore ?: return
    store.checkpointAndMarkCleanShutdown()
    val report = store.runIntegrityAndRecoveryCheck()
    _status.value = _status.value.copy(
      recoveryReport = report,
      recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
    )
  }

  fun saveAutoBackupFolderUri(context: Context, uriString: String?) {
    initialize(context)
    if (activeAdminToken == null) {
      _status.value = _status.value.copy(
        backupErrorMessage = "Unlock teacher controls before changing the backup folder.",
      )
      return
    }
    val store = requireRoomStore()
    store.saveBackupTreeUri(uriString)
    _status.value = _status.value.copy(
      backupFolderUri = uriString,
      backupErrorMessage = null,
      lastBackupMessage = if (uriString != null) "Automatic backup folder selected." else "Automatic backup folder cleared.",
    )
  }

  fun setAutoBackupPassphrase(passphrase: String): Boolean {
    val chars = passphrase.toCharArray()
    return try {
      setAutoBackupPassphrase(chars)
    } finally {
      chars.fill('\u0000')
    }
  }

  fun setAutoBackupPassphrase(passphrase: CharArray): Boolean {
    if (activeAdminToken == null) {
      _status.value = _status.value.copy(
        backupErrorMessage = "Unlock teacher controls before setting a backup passphrase.",
      )
      return false
    }
    if (passphrase.size < BackupCodec.MIN_PASSPHRASE_LENGTH) {
      _status.value = _status.value.copy(
        backupErrorMessage = "Backup passphrase must be at least ${BackupCodec.MIN_PASSPHRASE_LENGTH} characters.",
      )
      return false
    }
    synchronized(backupPassphraseLock) {
      inMemoryAutoBackupPassphrase?.fill('\u0000')
      inMemoryAutoBackupPassphrase = passphrase.copyOf()
    }
    _status.value = _status.value.copy(
      hasAutoBackupPassphrase = true,
      backupErrorMessage = null,
      lastBackupMessage = "Session backup passphrase armed in memory (never written to disk).",
    )
    return true
  }

  fun clearAutoBackupPassphrase() {
    wipeAutoBackupPassphrase()
    _status.value = _status.value.copy(
      hasAutoBackupPassphrase = false,
    )
  }

  fun exportBackupToUri(context: Context, uri: Uri, passphrase: String): Result<BackupExportResult> {
    val chars = passphrase.toCharArray()
    return try {
      exportBackupToUri(context = context, uri = uri, passphrase = chars)
    } finally {
      chars.fill('\u0000')
    }
  }

  fun exportBackupToUri(context: Context, uri: Uri, passphrase: CharArray): Result<BackupExportResult> {
    initialize(context)
    if (activeAdminToken == null) {
      return Result.failure(IllegalStateException("Unlock teacher controls before exporting a backup."))
    }
    val store = requireRoomStore()
    val service = requireBackupService()
    return runCatching {
      SafBackupManager.exportEncryptedBackupToUri(
        context = context,
        targetUri = uri,
        passphrase = passphrase,
        backupService = service,
        roomStore = store,
        reason = "MANUAL_EXPORT",
      )
    }.onSuccess { res ->
      _status.value = _status.value.copy(
        lastBackupMessage = "Encrypted backup saved (${res.encryptedBytes.size} bytes, SHA-256 ${res.payloadSha256Hex.take(12)}).",
        backupErrorMessage = null,
        recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
      )
    }.onFailure { err ->
      _status.value = _status.value.copy(
        backupErrorMessage = err.message ?: "Backup export failed.",
        recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
      )
    }
  }

  fun runAutomaticBackupIfConfigured(context: Context, reason: String): Boolean {
    val passphraseCopy = synchronized(backupPassphraseLock) {
      inMemoryAutoBackupPassphrase?.copyOf()
    } ?: return false
    val folderStr = _status.value.backupFolderUri ?: roomStore?.getBackupTreeUri()
    val store = roomStore
    val service = backupServiceInstance
    if (folderStr == null || store == null || service == null) {
      passphraseCopy.fill('\u0000')
      return false
    }
    return try {
      val res = SafBackupManager.writeAutomaticBackupToTree(
        context = context,
        treeUri = Uri.parse(folderStr),
        passphrase = passphraseCopy,
        reason = reason,
        backupService = service,
        roomStore = store,
      )
      _status.value = _status.value.copy(
        lastBackupMessage = "Auto-backup ($reason) saved (${res.encryptedBytes.size} bytes, SHA-256 ${res.payloadSha256Hex.take(12)}).",
        backupErrorMessage = null,
        recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
      )
      true
    } catch (e: Exception) {
      _status.value = _status.value.copy(
        backupErrorMessage = "Auto-backup ($reason) failed: ${e.message ?: e.javaClass.simpleName}",
        recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
      )
      false
    } finally {
      passphraseCopy.fill('\u0000')
    }
  }

  fun restoreBackupFromUri(context: Context, uri: Uri, passphrase: String): Result<BackupRestoreResult> {
    val chars = passphrase.toCharArray()
    return try {
      restoreBackupFromUri(context = context, uri = uri, passphrase = chars)
    } finally {
      chars.fill('\u0000')
    }
  }

  fun restoreBackupFromUri(context: Context, uri: Uri, passphrase: CharArray): Result<BackupRestoreResult> {
    initialize(context)
    if (activeAdminToken == null) {
      return Result.failure(IllegalStateException("Unlock teacher controls before restoring a backup."))
    }
    val currentState = _status.value.state
    if (currentState != HostRuntimeState.STOPPED && currentState != HostRuntimeState.ERROR) {
      val msg = "Stop the server before restoring a backup."
      _status.value = _status.value.copy(backupErrorMessage = msg)
      return Result.failure(IllegalStateException(msg))
    }
    val store = requireRoomStore()
    val service = requireBackupService()
    return runCatching {
      SafBackupManager.restoreEncryptedBackupFromUri(
        context = context,
        sourceUri = uri,
        passphrase = passphrase,
        backupService = service,
        roomStore = store,
      )
    }.onSuccess { res ->
      val report = store.runIntegrityAndRecoveryCheck()
      val restoredStatus = store.getRuntimeState().status
      val effectiveCode = store.getExamDefinition()?.joinCode ?: _status.value.pairingJoinCode
      _status.value = rebuildDerivedPairing(
        _status.value.copy(
          state = if (report.isHealthy) HostRuntimeState.STOPPED else HostRuntimeState.ERROR,
          persistenceReady = report.isHealthy,
          errorMessage = if (report.isHealthy) {
            null
          } else {
            "Restored database integrity check failed: ${report.issues.joinToString("; ")}"
          },
          pairingJoinCode = effectiveCode,
          recoveryReport = report,
          examStatus = restoredStatus,
          lastBackupMessage = "Restored ${res.answerEventCount} answers & ${res.submissionCount} submissions; audit chain valid (${res.auditEntryCount} entries).",
          backupErrorMessage = null,
          recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
        ),
      )
      refreshTeacherSnapshotsInternal()
    }.onFailure { err ->
      _status.value = _status.value.copy(
        backupErrorMessage = err.message ?: "Backup restore failed.",
        recentBackups = store.listRecentBackupHistory().map { it.toSummary() },
      )
    }
  }

  fun setupAdminPassword(context: Context, password: String): Boolean {
    initialize(context)
    val eng = engineInstance ?: return false
    return try {
      val login = eng.setupAdminPassword(password)
      activeAdminToken = login.adminToken
      _status.value = _status.value.copy(
        isAdminPasswordConfigured = true,
        isTeacherUnlocked = true,
        adminAuthError = null,
      )
      refreshTeacherSnapshotsInternal()
      true
    } catch (e: EngineException) {
      _status.value = _status.value.copy(adminAuthError = formatAdminAuthError(e))
      false
    } catch (e: AdminCredentialStorageException) {
      reportCriticalFailure("Admin credential store error (fail-closed): ${e.message}")
      _status.value = _status.value.copy(adminAuthError = e.message ?: "Admin credential store error.")
      false
    }
  }

  fun unlockTeacher(context: Context, password: String): Boolean {
    initialize(context)
    val eng = engineInstance ?: return false
    return try {
      val login = eng.loginAdmin(password, clientKey = "local-host-ui")
      activeAdminToken = login.adminToken
      _status.value = _status.value.copy(
        isAdminPasswordConfigured = true,
        isTeacherUnlocked = true,
        adminAuthError = null,
      )
      refreshTeacherSnapshotsInternal()
      true
    } catch (e: EngineException) {
      _status.value = _status.value.copy(adminAuthError = formatAdminAuthError(e))
      false
    } catch (e: AdminCredentialStorageException) {
      reportCriticalFailure("Admin credential store error (fail-closed): ${e.message}")
      _status.value = _status.value.copy(adminAuthError = e.message ?: "Admin credential store error.")
      false
    }
  }

  fun lockTeacher(context: Context? = null) {
    val token = activeAdminToken
    if (token != null) {
      runCatching { engineInstance?.logoutAdmin(token) }
    }
    activeAdminToken = null
    wipeAutoBackupPassphrase()
    pendingQuestionCsvRawText = null
    val cleanupCtx = (context ?: appContext)?.applicationContext
    if (cleanupCtx != null) {
      runCatching { ReviewExportManager.cleanupCachedReviewPdfs(cleanupCtx) }
    }
    _status.value = _status.value.copy(
      isTeacherUnlocked = false,
      hasAutoBackupPassphrase = false,
      adminAuthError = null,
      dashboardSummary = null,
      resultsReport = null,
      lastGeneratedPins = emptyList(),
      teacherActionMessage = null,
      teacherErrorMessage = null,
      openHelpRequests = emptyList(),
      lastBroadcastResult = null,
      activeStudentReview = null,
      reviewIncludeCorrectAnswers = false,
      reviewIncludeScore = false,
      cachedReviewPdfPath = null,
      zipExportProgress = null,
      lastZipExportResult = null,
      pendingQuestionCsvPreview = null,
    )
  }

  fun clearAdminAuthError() {
    if (_status.value.adminAuthError != null) {
      _status.value = _status.value.copy(adminAuthError = null)
    }
  }

  // -------------------------------------------------------------------------
  // Milestone S6 — Teacher Dashboard, Roster, Grading, Regrade & Make-Up
  // -------------------------------------------------------------------------

  private fun refreshTeacherSnapshotsInternal(
    sectionFilter: String? = _status.value.selectedSectionFilter,
    actionMessage: String? = _status.value.teacherActionMessage,
    errorMessage: String? = null,
    generatedPins: List<GeneratedStudentPin> = _status.value.lastGeneratedPins,
  ) {
    val token = activeAdminToken ?: return
    val eng = engineInstance ?: return
    val normalizedSection = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    val dashboard = runCatching { eng.getLiveDashboard(token, normalizedSection) }.getOrNull()
    val results = runCatching { eng.getResultsReport(token, normalizedSection) }.getOrNull()
    val helpList = runCatching { eng.listHelpRequests(token, "OPEN").requests }.getOrElse { emptyList() }
    val current = _status.value
    val nextJoinCode = dashboard?.joinCode ?: current.pairingJoinCode
    val nextExamStatus = dashboard?.examStatus ?: current.examStatus
    _status.value = rebuildDerivedPairing(
      current.copy(
        pairingJoinCode = nextJoinCode,
        examStatus = nextExamStatus,
        dashboardSummary = dashboard,
        resultsReport = results,
        openHelpRequests = helpList,
        selectedSectionFilter = normalizedSection,
        teacherActionMessage = actionMessage,
        teacherErrorMessage = errorMessage,
        lastGeneratedPins = generatedPins,
      ),
    )
  }

  fun refreshTeacherState(context: Context, sectionFilter: String? = _status.value.selectedSectionFilter) {
    initialize(context)
    if (activeAdminToken == null) return
    refreshTeacherSnapshotsInternal(sectionFilter = sectionFilter)
  }

  fun selectSectionFilter(context: Context, sectionFilter: String?) {
    initialize(context)
    val normalized = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    if (activeAdminToken == null) {
      _status.value = _status.value.copy(selectedSectionFilter = normalized)
      return
    }
    refreshTeacherSnapshotsInternal(sectionFilter = normalized)
  }

  fun configureExam(context: Context, request: ConfigureExamRequest): Boolean =
    runTeacherAction(context) { eng, token ->
      val summary = eng.configureExam(token, request)
      val modeLabel = if (summary.isPracticeMode) "Practice Mode" else "Exam"
      refreshTeacherSnapshotsInternal(
        actionMessage = "$modeLabel configured: ${summary.examTitle ?: request.title} (code ${summary.joinCode ?: request.joinCode}).",
      )
    }

  fun startExam(context: Context): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.startExam(token)
      refreshTeacherSnapshotsInternal(actionMessage = "Exam started.")
    }

  fun pauseExam(context: Context): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.pauseExam(token)
      refreshTeacherSnapshotsInternal(actionMessage = "Exam paused.")
    }

  fun resumeExam(context: Context): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.resumeExam(token)
      refreshTeacherSnapshotsInternal(actionMessage = "Exam resumed.")
    }

  fun endExam(context: Context): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.endExam(token)
      refreshTeacherSnapshotsInternal(actionMessage = "Exam ended and unsubmitted confirmed sessions finalized.")
    }

  fun importRosterCsvFromUri(context: Context, uri: Uri, defaultSection: String = ""): Boolean =
    runTeacherAction(context) { eng, token ->
      val csvBytes = readBoundedUriBytes(context, uri, MAX_ROSTER_CSV_BYTES, label = "CSV file")
      val csvText = csvBytes.toString(Charsets.UTF_8)
      val result = eng.importRosterCsv(
        adminToken = token,
        request = RosterCsvImportRequest(csvText = csvText, defaultSection = defaultSection),
      )
      val warnSuffix = if (result.skippedCount > 0) " (${result.skippedCount} skipped)" else ""
      refreshTeacherSnapshotsInternal(
        actionMessage = "Roster imported: ${result.importedCount} added, ${result.updatedCount} updated$warnSuffix.",
        generatedPins = result.generatedPins,
      )
    }

  fun importExamQuestionnaireFromUri(context: Context, uri: Uri): Boolean =
    runTeacherAction(context) { eng, token ->
      val jsonBytes = readBoundedUriBytes(
        context = context,
        uri = uri,
        maxBytes = ExamQuestionnaireParser.MAX_EXAM_JSON_BYTES,
        label = "Exam JSON file",
      )
      val jsonText = jsonBytes.toString(Charsets.UTF_8)
      val summary = eng.importExamQuestionnaireJson(adminToken = token, rawJson = jsonText)
      refreshTeacherSnapshotsInternal(
        actionMessage = "Exam loaded: ${summary.examTitle ?: "Untitled"} (join code ${summary.joinCode ?: "-"}).",
      )
    }

  fun exportExamTemplateToUri(context: Context, uri: Uri): Boolean =
    runTeacherAction(context) { _, _ ->
      val templateJson = TeacherTemplates.sampleExamQuestionnaireJson()
      val out = context.applicationContext.contentResolver.openOutputStream(uri, "wt")
        ?: throw IllegalStateException("Could not open destination file for exam template.")
      out.use { stream ->
        stream.write(templateJson.toByteArray(Charsets.UTF_8))
        stream.flush()
      }
      refreshTeacherSnapshotsInternal(
        actionMessage = "Exam questionnaire template saved. Edit it, then tap Import Exam JSON.",
      )
    }

  fun exportRosterTemplateToUri(context: Context, uri: Uri): Boolean =
    runTeacherAction(context) { _, _ ->
      val templateCsv = TeacherTemplates.sampleRosterCsv()
      val out = context.applicationContext.contentResolver.openOutputStream(uri, "wt")
        ?: throw IllegalStateException("Could not open destination file for roster template.")
      out.use { stream ->
        stream.write(templateCsv.toByteArray(Charsets.UTF_8))
        stream.flush()
      }
      refreshTeacherSnapshotsInternal(
        actionMessage = "Roster template saved. Edit the CSV, then tap Import Roster CSV.",
      )
    }

  fun extendStudentDeadline(context: Context, studentId: String, additionalMinutes: Int): Boolean =
    runTeacherAction(context) { eng, token ->
      require(additionalMinutes in 1..180) { "Extension must be between 1 and 180 minutes." }
      eng.extendStudentDeadline(token, studentId, additionalMinutes * 60_000L)
      refreshTeacherSnapshotsInternal(actionMessage = "Extended $studentId by +$additionalMinutes min.")
    }

  fun approveSessionReplacement(context: Context, studentId: String): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.approveSessionReplacement(token, studentId)
      refreshTeacherSnapshotsInternal(actionMessage = "Approved replacement login for $studentId.")
    }

  fun unlockStudentAccount(context: Context, studentId: String): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.unlockStudentAccount(token, studentId)
      refreshTeacherSnapshotsInternal(actionMessage = "Unlocked account for $studentId.")
    }

  fun clearNotMeLock(context: Context, studentId: String): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.clearNotMeLock(token, studentId)
      refreshTeacherSnapshotsInternal(actionMessage = "Cleared Not Me lock for $studentId.")
    }

  fun resetStudentPin(context: Context, studentId: String, newPin: String): Boolean =
    runTeacherAction(context) { eng, token ->
      eng.resetStudentPin(token, studentId, newPin)
      refreshTeacherSnapshotsInternal(
        actionMessage = "Reset PIN and revoked active sessions for $studentId.",
      )
    }

  fun regradeQuestion(context: Context, request: RegradeRequest): Boolean =
    runTeacherAction(context) { eng, token ->
      val report = eng.regradeQuestion(token, request)
      refreshTeacherSnapshotsInternal(
        actionMessage = "Regrade v${report.regradeVersion} applied to ${request.questionId} (${request.action.name}).",
      )
    }

  fun exportResultsCsvToUri(context: Context, uri: Uri, sectionFilter: String? = _status.value.selectedSectionFilter): Boolean =
    runTeacherAction(context) { eng, token ->
      val csv = eng.exportResultsCsv(token, sectionFilter)
      val out = context.applicationContext.contentResolver.openOutputStream(uri, "wt")
        ?: throw IllegalStateException("Could not open export destination for writing.")
      out.use { stream ->
        stream.write(csv.toByteArray(Charsets.UTF_8))
        stream.flush()
      }
      refreshTeacherSnapshotsInternal(actionMessage = "Results CSV exported (${csv.length} chars, formula-safe).")
    }

  fun createMakeUpExam(context: Context, request: MakeUpExamRequest): Boolean =
    runTeacherAction(context) { eng, token ->
      val result = eng.createMakeUpExam(token, request)
      refreshTeacherSnapshotsInternal(
        sectionFilter = null,
        actionMessage = "Make-up exam ready: ${result.title} (${result.studentCount} students, code ${result.joinCode}).",
        generatedPins = result.generatedPins,
      )
    }

  fun dismissGeneratedPins() {
    _status.value = _status.value.copy(lastGeneratedPins = emptyList())
  }

  fun clearTeacherMessages() {
    _status.value = _status.value.copy(teacherActionMessage = null, teacherErrorMessage = null)
  }

  // -------------------------------------------------------------------------
  // Tier 1 — Review & PDF/ZIP, Broadcast Messages, Help Requests, Question CSV
  // -------------------------------------------------------------------------

  fun sendTeacherMessage(context: Context, request: TeacherMessageCreate): Boolean =
    runTeacherAction(context) { eng, token ->
      val sent = eng.sendTeacherMessage(token, request)
      val resultLine = "Sent to ${sent.recipientCount} student${if (sent.recipientCount == 1) "" else "s"}"
      _status.value = _status.value.copy(lastBroadcastResult = resultLine)
      refreshTeacherSnapshotsInternal(actionMessage = resultLine)
    }

  fun resolveHelpRequest(context: Context, requestId: String): Boolean =
    runTeacherAction(context) { eng, token ->
      val resolved = eng.resolveHelpRequest(token, requestId)
      refreshTeacherSnapshotsInternal(
        actionMessage = "Resolved help request for ${resolved.displayName}.",
      )
    }

  fun loadStudentReview(
    context: Context,
    studentId: String,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ): Boolean = runTeacherAction(context) { eng, token ->
    val review = eng.getStudentReview(
      adminToken = token,
      studentId = studentId,
      includeCorrectAnswers = includeCorrectAnswers,
      includeScore = includeScore,
    )
    ReviewExportManager.cleanupCachedReviewPdfs(context.applicationContext)
    _status.value = _status.value.copy(
      activeStudentReview = review,
      reviewIncludeCorrectAnswers = includeCorrectAnswers,
      reviewIncludeScore = includeScore,
      cachedReviewPdfPath = null,
      teacherErrorMessage = null,
    )
  }

  fun closeStudentReview(context: Context) {
    ReviewExportManager.cleanupCachedReviewPdfs(context.applicationContext)
    _status.value = _status.value.copy(
      activeStudentReview = null,
      reviewIncludeCorrectAnswers = false,
      reviewIncludeScore = false,
      cachedReviewPdfPath = null,
    )
  }

  fun createReviewPdfForActiveStudent(context: Context): File? {
    val review = _status.value.activeStudentReview ?: return null
    return try {
      ReviewExportManager.cleanupCachedReviewPdfs(context.applicationContext)
      val file = ReviewExportManager.createCachedReviewPdf(
        context = context.applicationContext,
        review = review,
        renderer = pdfRenderer,
      )
      _status.value = _status.value.copy(
        cachedReviewPdfPath = file.absolutePath,
        teacherActionMessage = "Created PDF for ${review.displayName} (${file.length()} bytes).",
        teacherErrorMessage = null,
      )
      file
    } catch (e: Exception) {
      _status.value = _status.value.copy(
        teacherErrorMessage = e.message ?: "Unable to create student review PDF.",
      )
      null
    }
  }

  fun cleanupCachedReviewPdfs(context: Context) {
    ReviewExportManager.cleanupCachedReviewPdfs(context.applicationContext)
    _status.value = _status.value.copy(cachedReviewPdfPath = null)
  }

  fun exportSectionReviewsZipToUri(
    context: Context,
    uri: Uri,
    sectionFilter: String?,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ): Boolean = runTeacherAction(context) { eng, token ->
    val dashboard = eng.getLiveDashboard(token, sectionFilter)
    val label = sectionFilter?.takeIf { it.isNotBlank() } ?: "All_Sections"
    val students = dashboard.students.map { it.studentId to it.displayName }
    _status.value = _status.value.copy(
      zipExportProgress = 0 to students.size,
      lastZipExportResult = null,
    )
    try {
      val result = ReviewExportManager.exportSectionZipToUri(
        context = context.applicationContext,
        destinationUri = uri,
        sectionLabel = label,
        students = students,
        reviewProvider = { sid ->
          try {
            eng.getStudentReview(
              adminToken = token,
              studentId = sid,
              includeCorrectAnswers = includeCorrectAnswers,
              includeScore = includeScore,
            )
          } catch (_: EngineException) {
            null
          }
        },
        renderer = pdfRenderer,
        onProgress = { done, total ->
          _status.value = _status.value.copy(zipExportProgress = done to total)
        },
      )
      _status.value = _status.value.copy(
        zipExportProgress = null,
        lastZipExportResult = result,
      )
      refreshTeacherSnapshotsInternal(
        actionMessage = "Exported ${result.exportedCount} PDF(s) to ZIP (skipped ${result.skippedStudents.size} without submission).",
      )
    } finally {
      _status.value = _status.value.copy(zipExportProgress = null)
    }
  }

  fun exportQuestionCsvTemplateToUri(context: Context, uri: Uri): Boolean =
    runTeacherAction(context) { eng, token ->
      val csv = eng.getQuestionCsvTemplate(token)
      val out = context.applicationContext.contentResolver.openOutputStream(uri, "wt")
        ?: throw IllegalStateException("Could not open destination file for question CSV template.")
      out.use { stream ->
        stream.write(csv.toByteArray(Charsets.UTF_8))
        stream.flush()
      }
      refreshTeacherSnapshotsInternal(
        actionMessage = "Questions CSV template saved. Edit it, then tap Import Questions CSV.",
      )
    }

  fun dryRunQuestionCsvFromUri(context: Context, uri: Uri): Boolean =
    runTeacherAction(context) { eng, token ->
      val csvBytes = readBoundedUriBytes(
        context = context,
        uri = uri,
        maxBytes = QuestionCsvParser.MAX_CSV_BYTES,
        label = "Question CSV file",
      )
      val csvText = csvBytes.toString(Charsets.UTF_8)
      val preview = eng.importQuestionsCsv(
        adminToken = token,
        request = QuestionCsvImportRequest(csvText = csvText, dryRun = true),
      )
      pendingQuestionCsvRawText = if (preview.errors.isEmpty()) csvText else null
      _status.value = _status.value.copy(
        pendingQuestionCsvPreview = preview,
        teacherErrorMessage = null,
      )
    }

  fun confirmQuestionCsvImport(context: Context): Boolean {
    val rawCsv = pendingQuestionCsvRawText ?: return false
    return runTeacherAction(context) { eng, token ->
      val result = eng.importQuestionsCsv(
        adminToken = token,
        request = QuestionCsvImportRequest(csvText = rawCsv, dryRun = false),
      )
      pendingQuestionCsvRawText = null
      _status.value = _status.value.copy(pendingQuestionCsvPreview = null)
      if (result.errors.isEmpty()) {
        refreshTeacherSnapshotsInternal(
          actionMessage = "Imported ${result.importedCount} question(s) from CSV.",
        )
      } else {
        _status.value = _status.value.copy(pendingQuestionCsvPreview = result)
      }
    }
  }

  fun dismissQuestionCsvPreview() {
    pendingQuestionCsvRawText = null
    _status.value = _status.value.copy(pendingQuestionCsvPreview = null)
  }

  private fun runTeacherAction(
    context: Context,
    action: (ExamEngine, String) -> Unit,
  ): Boolean {
    initialize(context)
    val token = activeAdminToken
    val eng = engineInstance
    if (token == null || eng == null) {
      _status.value = _status.value.copy(
        teacherErrorMessage = "Unlock teacher controls before running teacher actions.",
      )
      return false
    }
    return try {
      action(eng, token)
      true
    } catch (e: EngineException) {
      _status.value = _status.value.copy(teacherErrorMessage = e.error.message)
      false
    } catch (e: Exception) {
      _status.value = _status.value.copy(
        teacherErrorMessage = e.message ?: "Teacher action failed.",
      )
      false
    }
  }

  private fun readBoundedUriBytes(
    context: Context,
    uri: Uri,
    maxBytes: Int,
    label: String = "File",
  ): ByteArray {
    val input = context.applicationContext.contentResolver.openInputStream(uri)
      ?: throw IllegalStateException("Could not open selected $label.")
    return input.use { stream ->
      val buffer = ByteArray(4096)
      val out = ByteArrayOutputStream()
      var total = 0
      while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
          throw IllegalArgumentException("$label exceeds maximum size of ${maxBytes / 1024} KB.")
        }
        out.write(buffer, 0, read)
      }
      out.toByteArray()
    }
  }

  private const val MAX_ROSTER_CSV_BYTES = 256 * 1024

  fun updatePairingJoinCode(code: String) {
    if (activeAdminToken == null) {
      _status.value = _status.value.copy(
        adminAuthError = "Unlock with teacher password before changing the join code.",
      )
      return
    }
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

  private fun reportCriticalFailure(message: String) {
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
    val health = runCatching {
      tlsCertificateProviderProxy.inspectCertificateHealth(bindIp = newLanIp)
    }.getOrNull()
    _status.value = rebuildDerivedPairing(
      current.copy(
        currentLanAddress = newLanIp,
        networkChanged = changed,
        tlsCertExpiresAtMs = health?.notAfterMs ?: current.tlsCertExpiresAtMs,
        tlsCertExpiringSoon = health?.isExpiringSoon ?: current.tlsCertExpiringSoon,
        tlsCertExpired = health?.isExpired ?: current.tlsCertExpired,
        tlsSanMismatch = health != null && !health.matchesBindIp,
        tlsWarningMessage = if (health != null) buildTlsWarningMessage(health, newLanIp) else current.tlsWarningMessage,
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
    val current = _status.value
    if (!current.isAdminPasswordConfigured || activeAdminToken == null) {
      _status.value = current.copy(
        adminAuthError = "Unlock with teacher password before starting the server.",
      )
      return
    }
    if (current.state == HostRuntimeState.ERROR || roomStore == null || !current.persistenceReady) {
      reportCriticalFailure("Cannot start server: persistence is unavailable or in error state (${current.errorMessage ?: "fail-closed"}).")
      return
    }
    if (current.recoveryReport != null && !current.recoveryReport.isHealthy) {
      reportCriticalFailure("Cannot start server while database integrity check is failing.")
      return
    }
    val readiness = refreshReadiness(context)
    if (!readiness.canStartServer) {
      reportCriticalFailure(
        "Server start blocked by readiness check: ${readiness.blockingReasons.joinToString("; ")}",
      )
      return
    }
    startServiceAction(context, ExamServerService.ACTION_START)
  }

  fun stopServerFromUi(context: Context) {
    if (!_status.value.isAdminPasswordConfigured || activeAdminToken == null) {
      _status.value = _status.value.copy(
        adminAuthError = "Unlock with teacher password before stopping the server.",
      )
      return
    }
    startServiceAction(context, ExamServerService.ACTION_STOP)
  }

  fun rebindServerFromUi(context: Context) {
    if (!_status.value.isAdminPasswordConfigured || activeAdminToken == null) {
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

  private fun BackupHistoryEntity.toSummary() = BackupHistorySummary(
    id = id,
    createdAtMs = createdAtMs,
    kind = kind,
    destinationLabel = destinationLabel,
    payloadSha256Hex = payloadSha256Hex,
    sizeBytes = sizeBytes,
    success = success,
    detail = detail,
  )
}

class ExamServerService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private lateinit var powerLockManager: HostPowerLockManager
  @Volatile private var httpServer: ExamHttpServer? = null
  @Volatile private var isStartingOrRunning = false
  private var networkCallbackHandle: AutoCloseable? = null
  private var environmentMonitorHandle: AutoCloseable? = null
  private var powerLockObserverJob: Job? = null
  private var autoBackupJob: Job? = null

  override fun onCreate() {
    super.onCreate()
    powerLockManager = HostPowerLockManager(this)
    serviceScope.launch(Dispatchers.IO) {
      HostController.initialize(this@ExamServerService)
    }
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
    registerEnvironmentObserver()

    serviceScope.launch {
      try {
        val (server, fp, pk) = withContext(Dispatchers.IO) {
          val report = HostController.runIntegrityCheckNow(this@ExamServerService)
          if (!report.isHealthy) {
            throw IllegalStateException(
              "Database integrity check failed: ${report.issues.joinToString("; ")}",
            )
          }
          val readiness = HostController.refreshReadiness(this@ExamServerService)
          if (!readiness.canStartServer) {
            throw IllegalStateException(
              "Server start blocked by readiness check: ${readiness.blockingReasons.joinToString("; ")}",
            )
          }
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
          HostController.markServerRunningUncleanFlag()
          val s = ExamHttpServer(
            examEngine = HostController.engine,
            isDebugBuild = BuildConfig.DEBUG,
            tlsCertificateProvider = HostController.tlsProvider(),
            liveHub = HostController.liveHub,
            reviewPdfRenderer = HostController.pdfRenderer,
          ).also {
            it.start(host = bindHost, port = port, mode = TransportMode.HTTPS_TLS)
          }
          Triple(s, fpHex, pkB64)
        }
        if (!isStartingOrRunning) {
          withContext(Dispatchers.IO) {
            server.stopGracefully()
            HostController.checkpointAndMarkCleanShutdown()
          }
          releasePowerLocksNow()
          return@launch
        }
        httpServer = server
        startAutoBackupLoop()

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
        startPowerLockObserver()
        syncPowerLocksNow(serverRunning = true, examStatus = HostController.status.value.examStatus)
        refreshNotification()
        Log.i(TAG, "ExamMaker TLS server started on port=${server.boundPort}")
      } catch (e: Exception) {
        isStartingOrRunning = false
        unregisterNetworkObserver()
        unregisterEnvironmentObserver()
        stopPowerLockObserver()
        releasePowerLocksNow()
        stopAutoBackupLoop()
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
    stopPowerLockObserver()
    releasePowerLocksNow()
    stopAutoBackupLoop()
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
    unregisterEnvironmentObserver()
    stopPowerLockObserver()
    releasePowerLocksNow()
    stopAutoBackupLoop()
    val serverToStop = httpServer
    httpServer = null

    HostController.updateStatus(
      HostController.status.value.copy(state = HostRuntimeState.STOPPING, networkChanged = false),
    )

    serviceScope.launch {
      withContext(Dispatchers.IO) {
        // 1. Stop accepting connections and finish in-flight commits
        serverToStop?.stopGracefully()
        // 2. Final automatic encrypted backup if teacher configured folder + session passphrase
        HostController.runAutomaticBackupIfConfigured(this@ExamServerService, reason = "AUTO_FINAL")
        // 3. Checkpoint SQLite WAL and mark clean shutdown
        HostController.checkpointAndMarkCleanShutdown()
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
      Log.i(TAG, "ExamMaker server stopped gracefully and WAL checkpointed.")
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  private fun startAutoBackupLoop() {
    stopAutoBackupLoop()
    autoBackupJob = serviceScope.launch(Dispatchers.IO) {
      while (isActive && isStartingOrRunning) {
        delay(HostController.AUTO_BACKUP_INTERVAL_MS)
        if (isStartingOrRunning) {
          HostController.runAutomaticBackupIfConfigured(
            context = this@ExamServerService,
            reason = "AUTO_PERIODIC",
          )
        }
      }
    }
  }

  private fun stopAutoBackupLoop() {
    autoBackupJob?.cancel()
    autoBackupJob = null
  }

  private fun registerNetworkObserver() {
    unregisterNetworkObserver()
    networkCallbackHandle = LocalNetworkMonitor.registerNetworkChangeCallback(this) { newIp ->
      HostController.onNetworkLanAddressChanged(newIp)
      HostController.refreshReadiness(this)
      if (isStartingOrRunning) {
        refreshNotification()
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

  private fun registerEnvironmentObserver() {
    unregisterEnvironmentObserver()
    environmentMonitorHandle = HostReadinessProbe.observeLiveEnvironmentChanges(this) {
      HostController.refreshReadiness(this)
      if (isStartingOrRunning) {
        refreshNotification()
      }
    }
  }

  private fun unregisterEnvironmentObserver() {
    try {
      environmentMonitorHandle?.close()
    } catch (_: Exception) {
    }
    environmentMonitorHandle = null
  }

  private fun startPowerLockObserver() {
    stopPowerLockObserver()
    powerLockObserverJob = serviceScope.launch {
      HostController.status
        .map { (it.state == HostRuntimeState.RUNNING) to it.examStatus }
        .distinctUntilChanged()
        .collect { (running, examStatus) ->
          syncPowerLocksNow(serverRunning = running, examStatus = examStatus)
          if (running) {
            refreshNotification()
          }
        }
    }
  }

  private fun stopPowerLockObserver() {
    powerLockObserverJob?.cancel()
    powerLockObserverJob = null
  }

  private fun syncPowerLocksNow(serverRunning: Boolean, examStatus: ExamStatus) {
    if (!::powerLockManager.isInitialized) return
    val state = powerLockManager.syncForState(serverRunning = serverRunning, examStatus = examStatus)
    HostController.updatePowerLockState(state)
  }

  private fun releasePowerLocksNow() {
    if (!::powerLockManager.isInitialized) return
    val state = powerLockManager.releaseAll()
    HostController.updatePowerLockState(state)
  }

  private fun refreshNotification() {
    val snapshot = HostController.status.value
    val manager = getSystemService(NotificationManager::class.java)
    manager?.notify(
      NOTIFICATION_ID,
      buildStatusNotification(snapshot.currentLanAddress ?: snapshot.address, snapshot.port),
    )
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.w(TAG, "Foreground service timeout callback received; stopping gracefully.")
    stopServerAndService()
  }

  override fun onDestroy() {
    isStartingOrRunning = false
    unregisterNetworkObserver()
    unregisterEnvironmentObserver()
    stopPowerLockObserver()
    releasePowerLocksNow()
    stopAutoBackupLoop()
    val serverToStop = httpServer
    httpServer = null
    if (serverToStop != null) {
      Thread {
        serverToStop.stopGracefully()
        runCatching { HostController.checkpointAndMarkCleanShutdown() }
      }.start()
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
          lockscreenVisibility = Notification.VISIBILITY_PRIVATE
          setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
      }
    }
  }

  internal fun buildStatusNotification(lanIp: String?, port: Int): Notification {
    val openAppIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
      },
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val snapshot = HostController.status.value
    val baseAddressLine = if (lanIp != null) {
      "https://$lanIp:$port (TLS 1.2+)"
    } else {
      "Port $port (HTTPS TLS)"
    }
    val suffixParts = buildList {
      if (snapshot.wakeLockHeld || snapshot.wifiLockHeld) {
        add("Exam locks active")
      }
      if (snapshot.readinessReport?.overallSeverity == ReadinessSeverity.BLOCK) {
        add("Check device heat/power/storage")
      }
    }
    val addressLine = if (suffixParts.isEmpty()) {
      baseAddressLine
    } else {
      "$baseAddressLine • ${suffixParts.joinToString(" • ")}"
    }

    // Lock-screen redacted representation: hides LAN IP, port, and device status
    // and exposes no unauthenticated control actions.
    val publicNotification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload_done)
      .setContentTitle(getString(R.string.notification_public_title))
      .setContentText(getString(R.string.notification_public_text))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .build()

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload_done)
      .setContentTitle(getString(R.string.notification_title_running))
      .setContentText(addressLine)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
      .setPublicVersion(publicNotification)
      .setContentIntent(openAppIntent)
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
