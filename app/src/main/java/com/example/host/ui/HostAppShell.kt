package com.example.host.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.exammaker.engine.certification.AcceptanceChecklistScenarioId
import com.exammaker.engine.readiness.ReadinessSeverity
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherMessageCreate

enum class HostDestination {
  HOST,
  DASHBOARD,
  REVIEW,
  RESULTS,
  READINESS,
}

data class TeacherCallbacks(
  val onRefreshTeacher: () -> Unit = {},
  val onSelectSectionFilter: (String?) -> Unit = {},
  val onConfigureExam: (ConfigureExamRequest) -> Unit = {},
  val onStartExam: () -> Unit = {},
  val onPauseExam: () -> Unit = {},
  val onResumeExam: () -> Unit = {},
  val onEndExam: () -> Unit = {},
  val onImportRosterCsv: () -> Unit = {},
  val onImportExamQuestionnaire: () -> Unit = {},
  val onImportQuestionCsv: () -> Unit = {},
  val onDownloadExamTemplate: () -> Unit = {},
  val onDownloadRosterTemplate: () -> Unit = {},
  val onDownloadQuestionCsvTemplate: () -> Unit = {},
  val onConfirmQuestionCsvImport: () -> Unit = {},
  val onDismissQuestionCsvPreview: () -> Unit = {},
  val onExtendStudentDeadline: (String, Int) -> Unit = { _, _ -> },
  val onApproveReplacement: (String) -> Unit = {},
  val onUnlockStudent: (String) -> Unit = {},
  val onClearNotMe: (String) -> Unit = {},
  val onResetStudentPin: (String, String) -> Unit = { _, _ -> },
  val onRegradeQuestion: (RegradeRequest) -> Unit = {},
  val onExportResultsCsv: () -> Unit = {},
  val onCreateMakeUpExam: (MakeUpExamRequest) -> Unit = {},
  val onDismissGeneratedPins: () -> Unit = {},
  val onClearTeacherMessages: () -> Unit = {},
  // Tier 1 callbacks
  val onSendTeacherMessage: (TeacherMessageCreate) -> Unit = {},
  val onResolveHelpRequest: (String) -> Unit = {},
  val onOpenStudentReview: (String, Boolean, Boolean) -> Unit = { _, _, _ -> },
  val onCloseStudentReview: () -> Unit = {},
  val onCreateReviewPdf: () -> Unit = {},
  val onShareActiveReviewPdf: (StudentReview) -> Unit = {},
  val onCleanupReviewPdfs: () -> Unit = {},
  val onExportSectionZip: (String?, Boolean, Boolean) -> Unit = { _, _, _ -> },
  // Dashboard Grid callbacks
  val onSelectDashboardFilter: (DashboardStudentFilter) -> Unit = {},
  val onSetHelpAlertMode: (HelpAlertMode) -> Unit = {},
  val onConsumeHelpAlert: (String) -> Unit = {},
)

data class CertificationCallbacks(
  val onRunDiagnosticBenchmark: () -> Unit = {},
  val onCycleChecklistScenario: (AcceptanceChecklistScenarioId) -> Unit = {},
  val onExportCertificationReport: () -> Unit = {},
)

@Composable
fun HostAppShell(
  state: HostUiState,
  needsNotificationPermission: Boolean,
  onRequestNotificationPermission: () -> Unit,
  onSetupAdminPassword: (String) -> Unit,
  onUnlockTeacher: (String) -> Unit,
  onLockTeacher: () -> Unit,
  onClearAdminError: () -> Unit,
  onUpdatePairingJoinCode: (String) -> Unit,
  onStartServer: () -> Unit,
  onStopServer: () -> Unit,
  onRebindServer: () -> Unit,
  onRefreshAddress: () -> Unit,
  onProbeHello: () -> Unit,
  onRunIntegrityCheck: () -> Unit,
  onSelectBackupFolder: () -> Unit,
  onArmAutoBackupPassphrase: (String) -> Unit,
  onExportBackupNow: (String) -> Unit,
  onRestoreBackup: (String) -> Unit,
  onRefreshReadiness: () -> Unit,
  onOpenBatterySettings: () -> Unit,
  teacherCallbacks: TeacherCallbacks = TeacherCallbacks(),
  certificationCallbacks: CertificationCallbacks = CertificationCallbacks(),
  initialDestination: HostDestination = HostDestination.HOST,
) {
  var currentDestination by rememberSaveable { mutableStateOf(initialDestination) }

  BackHandler(enabled = currentDestination != HostDestination.HOST) {
    currentDestination = HostDestination.HOST
  }

  val readinessSeverity = state.readinessReport?.overallSeverity
  val showReadinessAlertDot = readinessSeverity == ReadinessSeverity.BLOCK ||
    readinessSeverity == ReadinessSeverity.WARN
  val needsReviewCount = if (state.isTeacherUnlocked) {
    (state.dashboardSummary?.needsReviewCount ?: 0) +
      (state.dashboardSummary?.openHelpRequestCount ?: state.openHelpRequests.size)
  } else {
    0
  }

  BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
    val useNavigationRail = maxWidth >= 600.dp

    if (useNavigationRail) {
      Row(modifier = Modifier.fillMaxSize()) {
        NavigationRail(
          modifier = Modifier.fillMaxHeight(),
          containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
          NavigationRailItem(
            selected = currentDestination == HostDestination.HOST,
            onClick = { currentDestination = HostDestination.HOST },
            icon = {
              Icon(
                imageVector = Icons.Outlined.Dns,
                contentDescription = stringResource(R.string.nav_host),
              )
            },
            label = { Text(stringResource(R.string.nav_host)) },
            modifier = Modifier.testTag("nav_tab_host"),
          )
          NavigationRailItem(
            selected = currentDestination == HostDestination.DASHBOARD,
            onClick = {
              currentDestination = HostDestination.DASHBOARD
              if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
            },
            icon = { DashboardTabIcon(needsReviewCount = needsReviewCount) },
            label = { Text(stringResource(R.string.nav_dashboard)) },
            modifier = Modifier.testTag("nav_tab_dashboard"),
          )
          NavigationRailItem(
            selected = currentDestination == HostDestination.REVIEW,
            onClick = {
              currentDestination = HostDestination.REVIEW
              if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
            },
            icon = {
              Icon(
                imageVector = Icons.Outlined.RateReview,
                contentDescription = stringResource(R.string.nav_review),
              )
            },
            label = { Text(stringResource(R.string.nav_review)) },
            modifier = Modifier.testTag("nav_tab_review"),
          )
          NavigationRailItem(
            selected = currentDestination == HostDestination.RESULTS,
            onClick = {
              currentDestination = HostDestination.RESULTS
              if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
            },
            icon = {
              Icon(
                imageVector = Icons.Outlined.Assessment,
                contentDescription = stringResource(R.string.nav_results),
              )
            },
            label = { Text(stringResource(R.string.nav_results)) },
            modifier = Modifier.testTag("nav_tab_results"),
          )
          NavigationRailItem(
            selected = currentDestination == HostDestination.READINESS,
            onClick = {
              currentDestination = HostDestination.READINESS
              onRefreshReadiness()
            },
            icon = {
              ReadinessTabIcon(
                showBadge = showReadinessAlertDot,
                isBlocked = readinessSeverity == ReadinessSeverity.BLOCK,
              )
            },
            label = { Text(stringResource(R.string.nav_readiness)) },
            modifier = Modifier.testTag("nav_tab_readiness"),
          )
        }

        Box(modifier = Modifier.weight(1f)) {
          ActiveDestinationContent(
            destination = currentDestination,
            state = state,
            needsNotificationPermission = needsNotificationPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onSetupAdminPassword = onSetupAdminPassword,
            onUnlockTeacher = onUnlockTeacher,
            onLockTeacher = onLockTeacher,
            onClearAdminError = onClearAdminError,
            onUpdatePairingJoinCode = onUpdatePairingJoinCode,
            onStartServer = onStartServer,
            onStopServer = onStopServer,
            onRebindServer = onRebindServer,
            onRefreshAddress = onRefreshAddress,
            onProbeHello = onProbeHello,
            onRunIntegrityCheck = onRunIntegrityCheck,
            onSelectBackupFolder = onSelectBackupFolder,
            onArmAutoBackupPassphrase = onArmAutoBackupPassphrase,
            onExportBackupNow = onExportBackupNow,
            onRestoreBackup = onRestoreBackup,
            onNavigateToHost = { currentDestination = HostDestination.HOST },
            onOpenReadiness = {
              currentDestination = HostDestination.READINESS
              onRefreshReadiness()
            },
            onNavigateToStudentReview = { studentId ->
              teacherCallbacks.onOpenStudentReview(studentId, false, false)
              currentDestination = HostDestination.REVIEW
            },
            onRefreshReadiness = onRefreshReadiness,
            onOpenBatterySettings = onOpenBatterySettings,
            teacherCallbacks = teacherCallbacks,
            certificationCallbacks = certificationCallbacks,
            childWindowInsets = WindowInsets.safeDrawing,
          )
        }
      }
    } else {
      Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
          NavigationBar(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
          ) {
            NavigationBarItem(
              selected = currentDestination == HostDestination.HOST,
              onClick = { currentDestination = HostDestination.HOST },
              icon = {
                Icon(
                  imageVector = Icons.Outlined.Dns,
                  contentDescription = stringResource(R.string.nav_host),
                )
              },
              label = { Text(stringResource(R.string.nav_host)) },
              modifier = Modifier.testTag("nav_tab_host"),
            )
            NavigationBarItem(
              selected = currentDestination == HostDestination.DASHBOARD,
              onClick = {
                currentDestination = HostDestination.DASHBOARD
                if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
              },
              icon = { DashboardTabIcon(needsReviewCount = needsReviewCount) },
              label = { Text(stringResource(R.string.nav_dashboard)) },
              modifier = Modifier.testTag("nav_tab_dashboard"),
            )
            NavigationBarItem(
              selected = currentDestination == HostDestination.REVIEW,
              onClick = {
                currentDestination = HostDestination.REVIEW
                if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
              },
              icon = {
                Icon(
                  imageVector = Icons.Outlined.RateReview,
                  contentDescription = stringResource(R.string.nav_review),
                )
              },
              label = { Text(stringResource(R.string.nav_review)) },
              modifier = Modifier.testTag("nav_tab_review"),
            )
            NavigationBarItem(
              selected = currentDestination == HostDestination.RESULTS,
              onClick = {
                currentDestination = HostDestination.RESULTS
                if (state.isTeacherUnlocked) teacherCallbacks.onRefreshTeacher()
              },
              icon = {
                Icon(
                  imageVector = Icons.Outlined.Assessment,
                  contentDescription = stringResource(R.string.nav_results),
                )
              },
              label = { Text(stringResource(R.string.nav_results)) },
              modifier = Modifier.testTag("nav_tab_results"),
            )
            NavigationBarItem(
              selected = currentDestination == HostDestination.READINESS,
              onClick = {
                currentDestination = HostDestination.READINESS
                onRefreshReadiness()
              },
              icon = {
                ReadinessTabIcon(
                  showBadge = showReadinessAlertDot,
                  isBlocked = readinessSeverity == ReadinessSeverity.BLOCK,
                )
              },
              label = { Text(stringResource(R.string.nav_readiness)) },
              modifier = Modifier.testTag("nav_tab_readiness"),
            )
          }
        },
      ) { outerPadding ->
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(outerPadding),
        ) {
          ActiveDestinationContent(
            destination = currentDestination,
            state = state,
            needsNotificationPermission = needsNotificationPermission,
            onRequestNotificationPermission = onRequestNotificationPermission,
            onSetupAdminPassword = onSetupAdminPassword,
            onUnlockTeacher = onUnlockTeacher,
            onLockTeacher = onLockTeacher,
            onClearAdminError = onClearAdminError,
            onUpdatePairingJoinCode = onUpdatePairingJoinCode,
            onStartServer = onStartServer,
            onStopServer = onStopServer,
            onRebindServer = onRebindServer,
            onRefreshAddress = onRefreshAddress,
            onProbeHello = onProbeHello,
            onRunIntegrityCheck = onRunIntegrityCheck,
            onSelectBackupFolder = onSelectBackupFolder,
            onArmAutoBackupPassphrase = onArmAutoBackupPassphrase,
            onExportBackupNow = onExportBackupNow,
            onRestoreBackup = onRestoreBackup,
            onNavigateToHost = { currentDestination = HostDestination.HOST },
            onOpenReadiness = {
              currentDestination = HostDestination.READINESS
              onRefreshReadiness()
            },
            onNavigateToStudentReview = { studentId ->
              teacherCallbacks.onOpenStudentReview(studentId, false, false)
              currentDestination = HostDestination.REVIEW
            },
            onRefreshReadiness = onRefreshReadiness,
            onOpenBatterySettings = onOpenBatterySettings,
            teacherCallbacks = teacherCallbacks,
            certificationCallbacks = certificationCallbacks,
            childWindowInsets = WindowInsets.statusBars,
          )
        }
      }
    }
  }
}

@Composable
private fun DashboardTabIcon(needsReviewCount: Int) {
  BadgedBox(
    badge = {
      if (needsReviewCount > 0) {
        Badge(containerColor = MaterialTheme.colorScheme.error) {
          Text(if (needsReviewCount > 99) "99+" else needsReviewCount.toString())
        }
      }
    },
  ) {
    Icon(
      imageVector = Icons.Outlined.Dashboard,
      contentDescription = stringResource(R.string.nav_dashboard),
    )
  }
}

@Composable
private fun ReadinessTabIcon(showBadge: Boolean, isBlocked: Boolean) {
  BadgedBox(
    badge = {
      if (showBadge) {
        Badge(
          containerColor = if (isBlocked) {
            MaterialTheme.colorScheme.error
          } else {
            MaterialTheme.colorScheme.tertiary
          },
        )
      }
    },
  ) {
    Icon(
      imageVector = Icons.Outlined.HealthAndSafety,
      contentDescription = stringResource(R.string.nav_readiness),
    )
  }
}

@Composable
private fun ActiveDestinationContent(
  destination: HostDestination,
  state: HostUiState,
  needsNotificationPermission: Boolean,
  onRequestNotificationPermission: () -> Unit,
  onSetupAdminPassword: (String) -> Unit,
  onUnlockTeacher: (String) -> Unit,
  onLockTeacher: () -> Unit,
  onClearAdminError: () -> Unit,
  onUpdatePairingJoinCode: (String) -> Unit,
  onStartServer: () -> Unit,
  onStopServer: () -> Unit,
  onRebindServer: () -> Unit,
  onRefreshAddress: () -> Unit,
  onProbeHello: () -> Unit,
  onRunIntegrityCheck: () -> Unit,
  onSelectBackupFolder: () -> Unit,
  onArmAutoBackupPassphrase: (String) -> Unit,
  onExportBackupNow: (String) -> Unit,
  onRestoreBackup: (String) -> Unit,
  onNavigateToHost: () -> Unit,
  onOpenReadiness: () -> Unit,
  onNavigateToStudentReview: (String) -> Unit,
  onRefreshReadiness: () -> Unit,
  onOpenBatterySettings: () -> Unit,
  teacherCallbacks: TeacherCallbacks,
  certificationCallbacks: CertificationCallbacks,
  childWindowInsets: WindowInsets,
) {
  when (destination) {
    HostDestination.HOST -> HostStatusScreen(
      state = state,
      needsNotificationPermission = needsNotificationPermission,
      onRequestNotificationPermission = onRequestNotificationPermission,
      onSetupAdminPassword = onSetupAdminPassword,
      onUnlockTeacher = onUnlockTeacher,
      onLockTeacher = onLockTeacher,
      onClearAdminError = onClearAdminError,
      onUpdatePairingJoinCode = onUpdatePairingJoinCode,
      onStartServer = onStartServer,
      onStopServer = onStopServer,
      onRebindServer = onRebindServer,
      onRefreshAddress = onRefreshAddress,
      onProbeHello = onProbeHello,
      onRunIntegrityCheck = onRunIntegrityCheck,
      onSelectBackupFolder = onSelectBackupFolder,
      onArmAutoBackupPassphrase = onArmAutoBackupPassphrase,
      onExportBackupNow = onExportBackupNow,
      onRestoreBackup = onRestoreBackup,
      onOpenReadiness = onOpenReadiness,
      contentWindowInsets = childWindowInsets,
    )

    HostDestination.DASHBOARD -> TeacherDashboardScreen(
      state = state,
      callbacks = teacherCallbacks,
      onNavigateToHost = onNavigateToHost,
      onOpenStudentReviewScreen = onNavigateToStudentReview,
      contentWindowInsets = childWindowInsets,
    )

    HostDestination.REVIEW -> TeacherReviewScreen(
      state = state,
      callbacks = teacherCallbacks,
      onNavigateToHost = onNavigateToHost,
      contentWindowInsets = childWindowInsets,
    )

    HostDestination.RESULTS -> TeacherResultsScreen(
      state = state,
      callbacks = teacherCallbacks,
      onNavigateToHost = onNavigateToHost,
      contentWindowInsets = childWindowInsets,
    )

    HostDestination.READINESS -> HostReadinessScreen(
      state = state,
      onRefreshReadiness = onRefreshReadiness,
      onOpenBatterySettings = onOpenBatterySettings,
      onRunDiagnosticBenchmark = certificationCallbacks.onRunDiagnosticBenchmark,
      onCycleChecklistScenario = certificationCallbacks.onCycleChecklistScenario,
      onExportCertificationReport = certificationCallbacks.onExportCertificationReport,
      contentWindowInsets = childWindowInsets,
    )
  }
}
