package com.example.host.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.host.network.LocalNetworkMonitor
import com.example.host.persistence.ExamHostDatabase
import com.example.host.power.HostReadinessProbe
import com.example.host.server.ExamHttpServer
import com.example.host.service.BackupHistorySummary
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.example.host.service.ServerStatusSnapshot
import com.example.host.certification.DeviceCertificationBenchmark
import com.example.host.review.SectionZipExportResult
import com.exammaker.engine.backup.RecoveryReport
import com.exammaker.engine.certification.AcceptanceChecklistScenarioId
import com.exammaker.engine.certification.AcceptanceScenarioResult
import com.exammaker.engine.certification.CertificationEvaluator
import com.exammaker.engine.certification.CertificationReportExporter
import com.exammaker.engine.certification.OnDeviceDiagnosticBenchmark
import com.exammaker.engine.certification.ScenarioStatus
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.crypto.Sha256
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.HostReadinessReport
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.GeneratedStudentPin
import com.exammaker.engine.teacher.HelpRequestRow
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.QuestionCsvImportResult
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherMessageCreate
import java.io.File
import java.net.URL
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class HostUiState(
  val runtimeState: HostRuntimeState = HostRuntimeState.STOPPED,
  val address: String? = null,
  val currentLanAddress: String? = null,
  val networkChanged: Boolean = false,
  val port: Int = ExamHttpServer.DEFAULT_HTTPS_PORT,
  val uptimeFormatted: String = "00:00:00",
  val isDebugBuild: Boolean = true,
  val errorMessage: String? = null,
  val helloProbeResult: String? = null,
  val isProbingHello: Boolean = false,
  val tlsFingerprintHex: String? = null,
  val receiptPublicKeyBase64Url: String? = null,
  val pairingJoinCode: String = HostController.DEFAULT_PAIRING_JOIN_CODE,
  val verificationCode: String? = null,
  val joinQrUri: String? = null,
  val isAdminPasswordConfigured: Boolean = false,
  val isTeacherUnlocked: Boolean = false,
  val adminAuthError: String? = null,
  val isAuthenticatingAdmin: Boolean = false,
  // Milestone S4 — Persistence, Recovery & Encrypted Backups
  val persistenceReady: Boolean = false,
  val databaseSchemaVersion: Int = ExamHostDatabase.CURRENT_VERSION,
  val recoveryReport: RecoveryReport? = null,
  val backupFolderUri: String? = null,
  val hasAutoBackupPassphrase: Boolean = false,
  val lastBackupMessage: String? = null,
  val backupErrorMessage: String? = null,
  val recentBackups: List<BackupHistorySummary> = emptyList(),
  val isBackupBusy: Boolean = false,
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
  val isTeacherBusy: Boolean = false,
  // Milestone S7 — Device Certification & On-Device Diagnostics
  val diagnosticBenchmark: OnDeviceDiagnosticBenchmark? = null,
  val isDiagnosticRunning: Boolean = false,
  val certificationChecklist: List<AcceptanceScenarioResult> = CertificationEvaluator.defaultAcceptanceChecklist(),
  val certificationStatusMessage: String? = null,
  // Tier 1 — Student Review, Broadcast Messages, Help Requests & Question CSV Import
  val openHelpRequests: List<HelpRequestRow> = emptyList(),
  val lastBroadcastResult: String? = null,
  val activeStudentReview: StudentReview? = null,
  val reviewIncludeCorrectAnswers: Boolean = false,
  val reviewIncludeScore: Boolean = false,
  val cachedReviewPdfPath: String? = null,
  val zipExportProgress: Pair<Int, Int>? = null,
  val lastZipExportResult: SectionZipExportResult? = null,
  val pendingQuestionCsvPreview: QuestionCsvImportResult? = null,
  // Dashboard Grid Milestone
  val selectedDashboardFilter: DashboardStudentFilter = DashboardStudentFilter.ALL,
  val helpAlertMode: HelpAlertMode = HelpAlertMode.VIBRATE,
  val latestHelpAlert: HelpAlertEvent? = null,
)

private data class HostBusyFlags(
  val probing: Boolean = false,
  val authenticating: Boolean = false,
  val backupBusy: Boolean = false,
  val teacherBusy: Boolean = false,
)

private data class CertificationUiState(
  val benchmark: OnDeviceDiagnosticBenchmark? = null,
  val isRunning: Boolean = false,
  val checklist: List<AcceptanceScenarioResult> = CertificationEvaluator.defaultAcceptanceChecklist(),
  val statusMessage: String? = null,
)

private data class DashboardGridControlsState(
  val selectedFilter: DashboardStudentFilter = DashboardStudentFilter.ALL,
  val helpAlertMode: HelpAlertMode = HelpAlertMode.VIBRATE,
  val latestHelpAlert: HelpAlertEvent? = null,
)

class HostViewModel(application: Application) : AndroidViewModel(application) {
  private val nowTickMs = MutableStateFlow(System.currentTimeMillis())
  private val detectedLanIp = MutableStateFlow(LocalNetworkMonitor.resolveLocalLanIpv4Address(application))
  private val helloProbeResult = MutableStateFlow<String?>(null)
  private val isProbingHello = MutableStateFlow(false)
  private val isAuthenticatingAdmin = MutableStateFlow(false)
  private val isBackupBusy = MutableStateFlow(false)
  private val isTeacherBusy = MutableStateFlow(false)
  private val certificationState = MutableStateFlow(CertificationUiState())
  private val gridControlsState = MutableStateFlow(
    DashboardGridControlsState(
      helpAlertMode = HelpAlertPreferences.load(application),
    ),
  )
  private val seenOpenHelpIds = LinkedHashSet<String>()
  private var hasSeededHelpBaseline = false
  private var environmentObserverHandle: AutoCloseable? = null

  private val baseUiState = combine(
    HostController.status,
    nowTickMs,
    detectedLanIp,
    helloProbeResult,
    combine(isProbingHello, isAuthenticatingAdmin, isBackupBusy, isTeacherBusy) { probing, auth, backup, teacher ->
      HostBusyFlags(probing = probing, authenticating = auth, backupBusy = backup, teacherBusy = teacher)
    },
  ) { snapshot, nowMs, fallbackIp, probe, flags ->
    buildUiState(snapshot, nowMs, fallbackIp, probe, flags, CertificationUiState())
  }

  val uiState: StateFlow<HostUiState> = combine(
    baseUiState,
    certificationState,
    gridControlsState,
  ) { base, cert, grid ->
    base.copy(
      diagnosticBenchmark = cert.benchmark,
      isDiagnosticRunning = cert.isRunning,
      certificationChecklist = cert.checklist,
      certificationStatusMessage = cert.statusMessage,
      selectedDashboardFilter = grid.selectedFilter,
      helpAlertMode = grid.helpAlertMode,
      latestHelpAlert = grid.latestHelpAlert,
    )
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.WhileSubscribed(5_000L),
    initialValue = buildUiState(
      snapshot = HostController.status.value,
      nowMs = System.currentTimeMillis(),
      fallbackIp = detectedLanIp.value,
      probe = null,
      flags = HostBusyFlags(),
      cert = CertificationUiState(),
    ).copy(
      helpAlertMode = gridControlsState.value.helpAlertMode,
    ),
  )

  init {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.initialize(getApplication())
    }
    environmentObserverHandle = HostReadinessProbe.observeLiveEnvironmentChanges(application) {
      HostController.refreshReadiness(getApplication())
    }
    viewModelScope.launch {
      var tickCount = 0
      while (isActive) {
        nowTickMs.value = System.currentTimeMillis()
        val ip = LocalNetworkMonitor.resolveLocalLanIpv4Address(getApplication())
        detectedLanIp.value = ip
        HostController.onNetworkLanAddressChanged(ip)
        if (tickCount % 5 == 0) {
          withContext(Dispatchers.IO) {
            HostController.refreshReadiness(getApplication())
          }
        }
        if (tickCount % 3 == 0 && HostController.status.value.isTeacherUnlocked) {
          withContext(Dispatchers.IO) {
            HostController.refreshTeacherState(getApplication())
          }
        }
        tickCount++
        delay(2_000L)
      }
    }
    // Observe incoming dashboard refreshes to detect newly arrived open help requests
    // using the existing dashboard refresh loop (no extra polling timer).
    viewModelScope.launch {
      HostController.status.collect { snapshot ->
        val tiles = DashboardGridReducer.buildTiles(snapshot.dashboardSummary)
        if (!snapshot.isTeacherUnlocked) {
          seenOpenHelpIds.clear()
          hasSeededHelpBaseline = false
          return@collect
        }
        if (snapshot.dashboardSummary == null) return@collect
        val openIdsNow = tiles.mapNotNull { it.helpRequestId }.toSet()
        if (!hasSeededHelpBaseline) {
          seenOpenHelpIds.addAll(openIdsNow)
          hasSeededHelpBaseline = true
          return@collect
        }
        val newlyOpened = DashboardGridReducer.detectNewHelpAlerts(seenOpenHelpIds, tiles)
        seenOpenHelpIds.retainAll(openIdsNow)
        seenOpenHelpIds.addAll(openIdsNow)
        val newest = newlyOpened.lastOrNull()
        if (newest != null) {
          gridControlsState.value = gridControlsState.value.copy(latestHelpAlert = newest)
        }
      }
    }
  }

  fun selectDashboardFilter(filter: DashboardStudentFilter) {
    gridControlsState.value = gridControlsState.value.copy(selectedFilter = filter)
  }

  fun setHelpAlertMode(mode: HelpAlertMode) {
    HelpAlertPreferences.save(getApplication(), mode)
    gridControlsState.value = gridControlsState.value.copy(helpAlertMode = mode)
  }

  fun consumeHelpAlert(requestId: String) {
    val current = gridControlsState.value
    if (current.latestHelpAlert?.requestId == requestId) {
      gridControlsState.value = current.copy(latestHelpAlert = null)
    }
  }

  override fun onCleared() {
    runCatching { environmentObserverHandle?.close() }
    environmentObserverHandle = null
    super.onCleared()
  }

  fun refreshReadiness() {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.refreshReadiness(getApplication())
    }
  }

  fun setupAdminPassword(password: String) {
    viewModelScope.launch {
      isAuthenticatingAdmin.value = true
      withContext(Dispatchers.IO) {
        val ok = HostController.setupAdminPassword(getApplication(), password)
        if (ok) {
          runCatching { HostController.ensureSecurityMaterialReady(getApplication()) }
        }
      }
      isAuthenticatingAdmin.value = false
    }
  }

  fun unlockTeacher(password: String) {
    viewModelScope.launch {
      isAuthenticatingAdmin.value = true
      withContext(Dispatchers.IO) {
        val ok = HostController.unlockTeacher(getApplication(), password)
        if (ok) {
          runCatching { HostController.ensureSecurityMaterialReady(getApplication()) }
        }
      }
      isAuthenticatingAdmin.value = false
    }
  }

  fun lockTeacher() {
    HostController.lockTeacher()
  }

  fun clearAdminAuthError() {
    HostController.clearAdminAuthError()
  }

  fun updatePairingJoinCode(code: String) {
    HostController.updatePairingJoinCode(code)
  }

  fun onStartServerClicked() {
    helloProbeResult.value = null
    HostController.startServerFromUi(getApplication())
  }

  fun onStopServerClicked() {
    helloProbeResult.value = null
    HostController.stopServerFromUi(getApplication())
  }

  fun onRebindServerClicked() {
    helloProbeResult.value = null
    HostController.rebindServerFromUi(getApplication())
  }

  fun refreshAddress() {
    val ip = LocalNetworkMonitor.resolveLocalLanIpv4Address(getApplication())
    detectedLanIp.value = ip
    HostController.onNetworkLanAddressChanged(ip)
  }

  fun runIntegrityCheckNow() {
    viewModelScope.launch {
      isBackupBusy.value = true
      withContext(Dispatchers.IO) {
        HostController.runIntegrityCheckNow(getApplication())
      }
      isBackupBusy.value = false
    }
  }

  fun onAutoBackupFolderSelected(uri: Uri?) {
    viewModelScope.launch {
      isBackupBusy.value = true
      withContext(Dispatchers.IO) {
        HostController.saveAutoBackupFolderUri(getApplication(), uri?.toString())
      }
      isBackupBusy.value = false
    }
  }

  fun onArmAutoBackupPassphrase(passphrase: String) {
    HostController.setAutoBackupPassphrase(passphrase)
  }

  fun onExportBackupUriSelected(uri: Uri, passphrase: String) {
    viewModelScope.launch {
      isBackupBusy.value = true
      withContext(Dispatchers.IO) {
        HostController.exportBackupToUri(getApplication(), uri, passphrase)
      }
      isBackupBusy.value = false
    }
  }

  fun onRestoreBackupUriSelected(uri: Uri, passphrase: String) {
    viewModelScope.launch {
      isBackupBusy.value = true
      withContext(Dispatchers.IO) {
        HostController.restoreBackupFromUri(getApplication(), uri, passphrase)
      }
      isBackupBusy.value = false
    }
  }

  // --- Milestone S6 Teacher Actions ---

  fun refreshTeacherState() {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.refreshTeacherState(getApplication())
    }
  }

  fun selectSectionFilter(section: String?) {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.selectSectionFilter(getApplication(), section)
    }
  }

  fun configureExam(request: ConfigureExamRequest) {
    runTeacherTask { HostController.configureExam(getApplication(), request) }
  }

  fun startExam() {
    runTeacherTask { HostController.startExam(getApplication()) }
  }

  fun pauseExam() {
    runTeacherTask { HostController.pauseExam(getApplication()) }
  }

  fun resumeExam() {
    runTeacherTask { HostController.resumeExam(getApplication()) }
  }

  fun endExam() {
    runTeacherTask { HostController.endExam(getApplication()) }
  }

  fun onRosterCsvSelected(uri: Uri, defaultSection: String = "") {
    runTeacherTask { HostController.importRosterCsvFromUri(getApplication(), uri, defaultSection) }
  }

  fun onImportExamQuestionnaireSelected(uri: Uri) {
    runTeacherTask { HostController.importExamQuestionnaireFromUri(getApplication(), uri) }
  }

  fun onExportExamTemplateSelected(uri: Uri) {
    runTeacherTask { HostController.exportExamTemplateToUri(getApplication(), uri) }
  }

  fun onExportRosterTemplateSelected(uri: Uri) {
    runTeacherTask { HostController.exportRosterTemplateToUri(getApplication(), uri) }
  }

  fun extendStudentDeadline(studentId: String, minutes: Int) {
    runTeacherTask { HostController.extendStudentDeadline(getApplication(), studentId, minutes) }
  }

  fun approveSessionReplacement(studentId: String) {
    runTeacherTask { HostController.approveSessionReplacement(getApplication(), studentId) }
  }

  fun unlockStudentAccount(studentId: String) {
    runTeacherTask { HostController.unlockStudentAccount(getApplication(), studentId) }
  }

  fun clearNotMeLock(studentId: String) {
    runTeacherTask { HostController.clearNotMeLock(getApplication(), studentId) }
  }

  fun resetStudentPin(studentId: String, newPin: String) {
    runTeacherTask { HostController.resetStudentPin(getApplication(), studentId, newPin) }
  }

  fun regradeQuestion(request: RegradeRequest) {
    runTeacherTask { HostController.regradeQuestion(getApplication(), request) }
  }

  fun onExportResultsCsvSelected(uri: Uri) {
    val section = uiState.value.selectedSectionFilter
    runTeacherTask { HostController.exportResultsCsvToUri(getApplication(), uri, section) }
  }

  fun createMakeUpExam(request: MakeUpExamRequest) {
    runTeacherTask { HostController.createMakeUpExam(getApplication(), request) }
  }

  fun dismissGeneratedPins() {
    HostController.dismissGeneratedPins()
  }

  fun clearTeacherMessages() {
    HostController.clearTeacherMessages()
  }

  // --- Tier 1 Teacher Actions ---

  fun sendTeacherMessage(request: TeacherMessageCreate) {
    runTeacherTask { HostController.sendTeacherMessage(getApplication(), request) }
  }

  fun resolveHelpRequest(requestId: String) {
    runTeacherTask { HostController.resolveHelpRequest(getApplication(), requestId) }
  }

  fun openStudentReview(
    studentId: String,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ) {
    runTeacherTask {
      HostController.loadStudentReview(
        context = getApplication(),
        studentId = studentId,
        includeCorrectAnswers = includeCorrectAnswers,
        includeScore = includeScore,
      )
    }
  }

  fun closeStudentReview() {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.closeStudentReview(getApplication())
    }
  }

  fun createActiveReviewPdf(onPdfReady: (File) -> Unit = {}) {
    viewModelScope.launch {
      isTeacherBusy.value = true
      val file = withContext(Dispatchers.Default) {
        HostController.createReviewPdfForActiveStudent(getApplication())
      }
      isTeacherBusy.value = false
      if (file != null) {
        onPdfReady(file)
      }
    }
  }

  fun cleanupCachedReviewPdfs() {
    viewModelScope.launch(Dispatchers.IO) {
      HostController.cleanupCachedReviewPdfs(getApplication())
    }
  }

  fun onExportSectionZipSelected(
    uri: Uri,
    sectionFilter: String?,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ) {
    viewModelScope.launch {
      isTeacherBusy.value = true
      withContext(Dispatchers.Default) {
        HostController.exportSectionReviewsZipToUri(
          context = getApplication(),
          uri = uri,
          sectionFilter = sectionFilter,
          includeCorrectAnswers = includeCorrectAnswers,
          includeScore = includeScore,
        )
      }
      isTeacherBusy.value = false
    }
  }

  fun onExportQuestionCsvTemplateSelected(uri: Uri) {
    runTeacherTask { HostController.exportQuestionCsvTemplateToUri(getApplication(), uri) }
  }

  fun onQuestionCsvSelected(uri: Uri) {
    runTeacherTask { HostController.dryRunQuestionCsvFromUri(getApplication(), uri) }
  }

  fun confirmQuestionCsvImport() {
    runTeacherTask { HostController.confirmQuestionCsvImport(getApplication()) }
  }

  fun dismissQuestionCsvPreview() {
    HostController.dismissQuestionCsvPreview()
  }

  private fun runTeacherTask(block: () -> Unit) {
    viewModelScope.launch {
      isTeacherBusy.value = true
      withContext(Dispatchers.IO) {
        block()
      }
      isTeacherBusy.value = false
    }
  }

  // --- Milestone S7 Device Certification & On-Device Diagnostics ---

  fun runOnDeviceDiagnosticBenchmark() {
    if (uiState.value.examStatus == ExamStatus.ACTIVE || certificationState.value.isRunning) return
    viewModelScope.launch {
      certificationState.value = certificationState.value.copy(
        isRunning = true,
        statusMessage = null,
      )
      val outcome = withContext(Dispatchers.IO) {
        runCatching { DeviceCertificationBenchmark.runDiagnostic(getApplication()) }
      }
      outcome.onSuccess { result ->
        certificationState.value = certificationState.value.copy(
          benchmark = result,
          isRunning = false,
          statusMessage = "Diagnostic complete (non-certifying).",
        )
      }.onFailure { err ->
        certificationState.value = certificationState.value.copy(
          isRunning = false,
          statusMessage = "Diagnostic failed: ${err.message ?: err.javaClass.simpleName}",
        )
      }
    }
  }

  fun cycleChecklistScenario(scenarioId: AcceptanceChecklistScenarioId) {
    val current = certificationState.value
    val updated = current.checklist.map { item ->
      if (item.scenarioId != scenarioId) {
        item
      } else {
        val next = when (item.status) {
          ScenarioStatus.NOT_RUN -> ScenarioStatus.PASSED
          ScenarioStatus.PASSED -> ScenarioStatus.FAILED
          ScenarioStatus.FAILED -> ScenarioStatus.BLOCKED
          ScenarioStatus.BLOCKED -> ScenarioStatus.NOT_RUN
        }
        item.copy(status = next, recordedAtMs = System.currentTimeMillis())
      }
    }
    certificationState.value = current.copy(checklist = updated)
  }

  fun onExportCertificationReportSelected(uri: Uri) {
    viewModelScope.launch {
      val snapshot = uiState.value
      val deviceIdentity = snapshot.readinessReport?.deviceIdentity?.let {
        SerializableDeviceIdentity.from(it)
      } ?: SerializableDeviceIdentity(
        manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
        model = android.os.Build.MODEL.orEmpty(),
        androidRelease = android.os.Build.VERSION.RELEASE.orEmpty(),
        sdkInt = android.os.Build.VERSION.SDK_INT,
      )
      val reportMarkdown = CertificationReportExporter.toMarkdownReport(
        device = deviceIdentity,
        diagnosticBenchmark = certificationState.value.benchmark,
        loadRuns = emptyList(),
        checklist = certificationState.value.checklist,
      )
      val writeResult = withContext(Dispatchers.IO) {
        runCatching {
          getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
            out.write(reportMarkdown.toByteArray(Charsets.UTF_8))
            out.flush()
          } ?: error("Unable to open destination file.")
        }
      }
      certificationState.value = certificationState.value.copy(
        statusMessage = if (writeResult.isSuccess) {
          "Certification report exported (zero secrets)."
        } else {
          "Export failed: ${writeResult.exceptionOrNull()?.message ?: "unknown error"}"
        },
      )
    }
  }

  fun probeLocalHello() {
    val current = uiState.value
    if (current.runtimeState != HostRuntimeState.RUNNING) return
    val expectedFp = current.tlsFingerprintHex ?: return
    viewModelScope.launch {
      isProbingHello.value = true
      val targetHost = current.address ?: "127.0.0.1"
      val result = withContext(Dispatchers.IO) {
        try {
          val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
              if (chain.isEmpty()) throw CertificateException("Empty server certificate chain")
              val leaf = chain[0]
              leaf.checkValidity()
              val actualFp = Sha256.hashHex(leaf.publicKey.encoded)
              if (!actualFp.equals(expectedFp, ignoreCase = true)) {
                throw CertificateException("SPKI pin mismatch")
              }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
          }
          val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
          }
          val url = URL("https://$targetHost:${current.port}/v1/hello")
          val conn = (url.openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslContext.socketFactory
            hostnameVerifier = HostnameVerifier { hostname, _ -> hostname == targetHost }
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
          }
          val code = conn.responseCode
          val body = conn.inputStream.bufferedReader().use { it.readText() }
          conn.disconnect()
          "HTTPS $code ($targetHost, SPKI pinned): $body"
        } catch (e: Exception) {
          "TLS probe failed ($targetHost): ${e.message ?: e.javaClass.simpleName}"
        }
      }
      helloProbeResult.value = result
      isProbingHello.value = false
    }
  }

  private fun buildUiState(
    snapshot: ServerStatusSnapshot,
    nowMs: Long,
    fallbackIp: String?,
    probe: String?,
    flags: HostBusyFlags,
    cert: CertificationUiState,
  ): HostUiState {
    val uptimeMs = if (snapshot.state == HostRuntimeState.RUNNING && snapshot.startedAtMs != null) {
      (nowMs - snapshot.startedAtMs).coerceAtLeast(0L)
    } else {
      0L
    }
    val effectiveCurrentIp = snapshot.currentLanAddress ?: fallbackIp
    return HostUiState(
      runtimeState = snapshot.state,
      address = snapshot.address ?: effectiveCurrentIp,
      currentLanAddress = effectiveCurrentIp,
      networkChanged = snapshot.networkChanged,
      port = snapshot.port,
      uptimeFormatted = formatDuration(uptimeMs),
      isDebugBuild = snapshot.isDebugBuild,
      errorMessage = snapshot.errorMessage,
      helloProbeResult = probe,
      isProbingHello = flags.probing,
      tlsFingerprintHex = snapshot.tlsFingerprintHex,
      receiptPublicKeyBase64Url = snapshot.receiptPublicKeyBase64Url,
      pairingJoinCode = snapshot.pairingJoinCode,
      verificationCode = snapshot.verificationCode,
      joinQrUri = snapshot.joinQrUri,
      isAdminPasswordConfigured = snapshot.isAdminPasswordConfigured,
      isTeacherUnlocked = snapshot.isTeacherUnlocked,
      adminAuthError = snapshot.adminAuthError,
      isAuthenticatingAdmin = flags.authenticating,
      persistenceReady = snapshot.persistenceReady,
      databaseSchemaVersion = snapshot.databaseSchemaVersion,
      recoveryReport = snapshot.recoveryReport,
      backupFolderUri = snapshot.backupFolderUri,
      hasAutoBackupPassphrase = snapshot.hasAutoBackupPassphrase,
      lastBackupMessage = snapshot.lastBackupMessage,
      backupErrorMessage = snapshot.backupErrorMessage,
      recentBackups = snapshot.recentBackups,
      isBackupBusy = flags.backupBusy,
      examStatus = snapshot.examStatus,
      readinessReport = snapshot.readinessReport,
      wakeLockHeld = snapshot.wakeLockHeld,
      wifiLockHeld = snapshot.wifiLockHeld,
      dashboardSummary = snapshot.dashboardSummary,
      resultsReport = snapshot.resultsReport,
      selectedSectionFilter = snapshot.selectedSectionFilter,
      teacherActionMessage = snapshot.teacherActionMessage,
      teacherErrorMessage = snapshot.teacherErrorMessage,
      lastGeneratedPins = snapshot.lastGeneratedPins,
      isTeacherBusy = flags.teacherBusy,
      diagnosticBenchmark = cert.benchmark,
      isDiagnosticRunning = cert.isRunning,
      certificationChecklist = cert.checklist,
      certificationStatusMessage = cert.statusMessage,
      openHelpRequests = snapshot.openHelpRequests,
      lastBroadcastResult = snapshot.lastBroadcastResult,
      activeStudentReview = snapshot.activeStudentReview,
      reviewIncludeCorrectAnswers = snapshot.reviewIncludeCorrectAnswers,
      reviewIncludeScore = snapshot.reviewIncludeScore,
      cachedReviewPdfPath = snapshot.cachedReviewPdfPath,
      zipExportProgress = snapshot.zipExportProgress,
      lastZipExportResult = snapshot.lastZipExportResult,
      pendingQuestionCsvPreview = snapshot.pendingQuestionCsvPreview,
    )
  }

  private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d:%02d".format(hours, minutes, seconds)
  }
}
