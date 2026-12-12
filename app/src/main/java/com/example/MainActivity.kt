package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.host.backup.SafBackupManager
import com.example.host.power.HostReadinessProbe
import com.example.host.ui.CertificationCallbacks
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostViewModel
import com.example.host.ui.TeacherCallbacks
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.teacher.TeacherTemplates

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      ExamMakerHostTheme {
        val context = LocalContext.current
        val hostViewModel: HostViewModel = viewModel()
        val uiState by hostViewModel.uiState.collectAsStateWithLifecycle()

        var hasNotificationPermission by remember {
          mutableStateOf(checkNotificationPermission(context))
        }
        var pendingBackupPassphrase by remember { mutableStateOf("") }

        val permissionLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
          hasNotificationPermission = granted || checkNotificationPermission(context)
        }

        val backupFolderLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocumentTree(),
        ) { treeUri ->
          if (treeUri != null) {
            runCatching {
              context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
              )
            }
            hostViewModel.onAutoBackupFolderSelected(treeUri)
          }
        }

        val exportBackupLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument(SafBackupManager.BACKUP_MIME_TYPE),
        ) { targetUri ->
          val passphrase = pendingBackupPassphrase
          pendingBackupPassphrase = ""
          if (targetUri != null && passphrase.isNotEmpty()) {
            hostViewModel.onExportBackupUriSelected(targetUri, passphrase)
          }
        }

        val restoreBackupLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocument(),
        ) { sourceUri ->
          val passphrase = pendingBackupPassphrase
          pendingBackupPassphrase = ""
          if (sourceUri != null && passphrase.isNotEmpty()) {
            hostViewModel.onRestoreBackupUriSelected(sourceUri, passphrase)
          }
        }

        val importRosterCsvLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocument(),
        ) { sourceUri ->
          if (sourceUri != null) {
            hostViewModel.onRosterCsvSelected(
              uri = sourceUri,
              defaultSection = uiState.selectedSectionFilter.orEmpty(),
            )
          }
        }

        val importExamJsonLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocument(),
        ) { sourceUri ->
          if (sourceUri != null) {
            hostViewModel.onImportExamQuestionnaireSelected(sourceUri)
          }
        }

        val exportExamTemplateLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("application/json"),
        ) { targetUri ->
          if (targetUri != null) {
            hostViewModel.onExportExamTemplateSelected(targetUri)
          }
        }

        val exportRosterTemplateLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("text/csv"),
        ) { targetUri ->
          if (targetUri != null) {
            hostViewModel.onExportRosterTemplateSelected(targetUri)
          }
        }

        val exportResultsCsvLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("text/csv"),
        ) { targetUri ->
          if (targetUri != null) {
            hostViewModel.onExportResultsCsvSelected(targetUri)
          }
        }

        val exportCertReportLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("text/markdown"),
        ) { targetUri ->
          if (targetUri != null) {
            hostViewModel.onExportCertificationReportSelected(targetUri)
          }
        }

        HostAppShell(
          state = uiState,
          needsNotificationPermission = !hasNotificationPermission,
          onRequestNotificationPermission = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
          },
          onSetupAdminPassword = hostViewModel::setupAdminPassword,
          onUnlockTeacher = hostViewModel::unlockTeacher,
          onLockTeacher = hostViewModel::lockTeacher,
          onClearAdminError = hostViewModel::clearAdminAuthError,
          onUpdatePairingJoinCode = hostViewModel::updatePairingJoinCode,
          onStartServer = hostViewModel::onStartServerClicked,
          onStopServer = hostViewModel::onStopServerClicked,
          onRebindServer = hostViewModel::onRebindServerClicked,
          onRefreshAddress = hostViewModel::refreshAddress,
          onProbeHello = hostViewModel::probeLocalHello,
          onRunIntegrityCheck = hostViewModel::runIntegrityCheckNow,
          onSelectBackupFolder = { backupFolderLauncher.launch(null) },
          onArmAutoBackupPassphrase = hostViewModel::onArmAutoBackupPassphrase,
          onExportBackupNow = { passphrase ->
            pendingBackupPassphrase = passphrase
            exportBackupLauncher.launch(SafBackupManager.defaultBackupFileName("export"))
          },
          onRestoreBackup = { passphrase ->
            pendingBackupPassphrase = passphrase
            restoreBackupLauncher.launch(arrayOf("*/*"))
          },
          onRefreshReadiness = hostViewModel::refreshReadiness,
          onOpenBatterySettings = {
            runCatching {
              context.startActivity(HostReadinessProbe.createBatteryOptimizationSettingsIntent(context))
            }
          },
          teacherCallbacks = TeacherCallbacks(
            onRefreshTeacher = hostViewModel::refreshTeacherState,
            onSelectSectionFilter = hostViewModel::selectSectionFilter,
            onConfigureExam = hostViewModel::configureExam,
            onStartExam = hostViewModel::startExam,
            onPauseExam = hostViewModel::pauseExam,
            onResumeExam = hostViewModel::resumeExam,
            onEndExam = hostViewModel::endExam,
            onImportRosterCsv = {
              importRosterCsvLauncher.launch(
                arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"),
              )
            },
            onImportExamQuestionnaire = {
              importExamJsonLauncher.launch(
                arrayOf("application/json", "text/plain", "*/*"),
              )
            },
            onDownloadExamTemplate = {
              exportExamTemplateLauncher.launch(TeacherTemplates.DEFAULT_EXAM_TEMPLATE_FILENAME)
            },
            onDownloadRosterTemplate = {
              exportRosterTemplateLauncher.launch(TeacherTemplates.DEFAULT_ROSTER_TEMPLATE_FILENAME)
            },
            onExtendStudentDeadline = hostViewModel::extendStudentDeadline,
            onApproveReplacement = hostViewModel::approveSessionReplacement,
            onUnlockStudent = hostViewModel::unlockStudentAccount,
            onClearNotMe = hostViewModel::clearNotMeLock,
            onResetStudentPin = hostViewModel::resetStudentPin,
            onRegradeQuestion = hostViewModel::regradeQuestion,
            onExportResultsCsv = {
              val slug = (uiState.resultsReport?.examId ?: "exam").filter { it.isLetterOrDigit() || it == '_' }
              exportResultsCsvLauncher.launch("${slug}_results.csv")
            },
            onCreateMakeUpExam = hostViewModel::createMakeUpExam,
            onDismissGeneratedPins = hostViewModel::dismissGeneratedPins,
            onClearTeacherMessages = hostViewModel::clearTeacherMessages,
          ),
          certificationCallbacks = CertificationCallbacks(
            onRunDiagnosticBenchmark = hostViewModel::runOnDeviceDiagnosticBenchmark,
            onCycleChecklistScenario = hostViewModel::cycleChecklistScenario,
            onExportCertificationReport = {
              val modelSlug = (android.os.Build.MODEL ?: "android_host")
                .lowercase()
                .filter { it.isLetterOrDigit() || it == '_' }
                .ifBlank { "android_host" }
              exportCertReportLauncher.launch("exammaker_cert_${modelSlug}.md")
            },
          ),
        )
      }
    }
  }

  private fun checkNotificationPermission(context: android.content.Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
      ) == PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }
}
