package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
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
import com.example.host.review.ReviewExportManager
import com.example.host.ui.CertificationCallbacks
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostViewModel
import com.example.host.ui.TeacherCallbacks
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.teacher.QuestionCsvParser
import com.exammaker.engine.teacher.TeacherTemplates
import java.io.File

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Protect teacher credentials, one-time student PINs, answer keys, and pairing QR codes
    // from screenshots, screen recordings, and Android Recents thumbnails.
    window.setFlags(
      WindowManager.LayoutParams.FLAG_SECURE,
      WindowManager.LayoutParams.FLAG_SECURE,
    )
    // Clean up any leftover temporary student review PDFs on app startup.
    runCatching { ReviewExportManager.cleanupCachedReviewPdfs(applicationContext) }
    enableEdgeToEdge()
    setContent {
      ExamMakerHostTheme {
        val context = LocalContext.current
        val hostViewModel: HostViewModel = viewModel()
        val uiState by hostViewModel.uiState.collectAsStateWithLifecycle()

        var hasNotificationPermission by remember {
          mutableStateOf(checkNotificationPermission(context))
        }
        var pendingBackupPassphrase by remember { mutableStateOf<CharArray?>(null) }
        var pendingZipSection by remember { mutableStateOf<String?>(null) }
        var pendingZipIncludeCorrect by remember { mutableStateOf(false) }
        var pendingZipIncludeScore by remember { mutableStateOf(false) }

        DisposableEffect(Unit) {
          onDispose {
            pendingBackupPassphrase?.fill('\u0000')
            pendingBackupPassphrase = null
          }
        }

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
          pendingBackupPassphrase = null
          if (targetUri != null && passphrase != null && passphrase.isNotEmpty()) {
            hostViewModel.onExportBackupUriSelected(targetUri, passphrase)
          } else {
            passphrase?.fill('\u0000')
          }
        }

        val restoreBackupLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocument(),
        ) { sourceUri ->
          val passphrase = pendingBackupPassphrase
          pendingBackupPassphrase = null
          if (sourceUri != null && passphrase != null && passphrase.isNotEmpty()) {
            hostViewModel.onRestoreBackupUriSelected(sourceUri, passphrase)
          } else {
            passphrase?.fill('\u0000')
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

        val importQuestionCsvLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.OpenDocument(),
        ) { sourceUri ->
          if (sourceUri != null) {
            hostViewModel.onQuestionCsvSelected(sourceUri)
          }
        }

        val exportQuestionCsvTemplateLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("text/csv"),
        ) { targetUri ->
          if (targetUri != null) {
            hostViewModel.onExportQuestionCsvTemplateSelected(targetUri)
          }
        }

        val exportSectionZipLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.CreateDocument("application/zip"),
        ) { targetUri ->
          val section = pendingZipSection
          val includeCorrect = pendingZipIncludeCorrect
          val includeScore = pendingZipIncludeScore
          if (targetUri != null) {
            hostViewModel.onExportSectionZipSelected(
              uri = targetUri,
              sectionFilter = section,
              includeCorrectAnswers = includeCorrect,
              includeScore = includeScore,
            )
          }
        }

        val shareReviewPdfLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.StartActivityForResult(),
        ) {
          hostViewModel.cleanupCachedReviewPdfs()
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
            pendingBackupPassphrase?.fill('\u0000')
            pendingBackupPassphrase = passphrase.toCharArray()
            exportBackupLauncher.launch(SafBackupManager.defaultBackupFileName("export"))
          },
          onRestoreBackup = { passphrase ->
            pendingBackupPassphrase?.fill('\u0000')
            pendingBackupPassphrase = passphrase.toCharArray()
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
            onImportQuestionCsv = {
              importQuestionCsvLauncher.launch(
                arrayOf("text/csv", "text/comma-separated-values", "text/plain", "*/*"),
              )
            },
            onDownloadExamTemplate = {
              exportExamTemplateLauncher.launch(TeacherTemplates.DEFAULT_EXAM_TEMPLATE_FILENAME)
            },
            onDownloadRosterTemplate = {
              exportRosterTemplateLauncher.launch(TeacherTemplates.DEFAULT_ROSTER_TEMPLATE_FILENAME)
            },
            onDownloadQuestionCsvTemplate = {
              exportQuestionCsvTemplateLauncher.launch(QuestionCsvParser.DEFAULT_TEMPLATE_FILENAME)
            },
            onConfirmQuestionCsvImport = hostViewModel::confirmQuestionCsvImport,
            onDismissQuestionCsvPreview = hostViewModel::dismissQuestionCsvPreview,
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
            onSendTeacherMessage = hostViewModel::sendTeacherMessage,
            onResolveHelpRequest = hostViewModel::resolveHelpRequest,
            onOpenStudentReview = hostViewModel::openStudentReview,
            onCloseStudentReview = hostViewModel::closeStudentReview,
            onCreateReviewPdf = { hostViewModel.createActiveReviewPdf() },
            onShareActiveReviewPdf = { review ->
              val chooserTitle = context.getString(R.string.review_share_chooser_title)
              val existingFile = uiState.cachedReviewPdfPath?.let { File(it) }?.takeIf { it.exists() }
              if (existingFile != null) {
                val intent = ReviewExportManager.buildShareIntent(context, existingFile, review, chooserTitle)
                shareReviewPdfLauncher.launch(intent)
              } else {
                hostViewModel.createActiveReviewPdf { createdFile ->
                  val intent = ReviewExportManager.buildShareIntent(context, createdFile, review, chooserTitle)
                  shareReviewPdfLauncher.launch(intent)
                }
              }
            },
            onCleanupReviewPdfs = hostViewModel::cleanupCachedReviewPdfs,
            onExportSectionZip = { section, includeCorrect, includeScore ->
              pendingZipSection = section
              pendingZipIncludeCorrect = includeCorrect
              pendingZipIncludeScore = includeScore
              val secSlug = (section ?: "all_sections")
                .lowercase()
                .filter { it.isLetterOrDigit() || it == '_' }
                .ifBlank { "section" }
              exportSectionZipLauncher.launch("exammaker_reviews_${secSlug}.zip")
            },
            onSelectDashboardFilter = hostViewModel::selectDashboardFilter,
            onSetHelpAlertMode = hostViewModel::setHelpAlertMode,
            onConsumeHelpAlert = hostViewModel::consumeHelpAlert,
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
