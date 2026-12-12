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
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.HealthAndSafety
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
import com.exammaker.engine.readiness.ReadinessSeverity

enum class HostDestination {
  HOST,
  READINESS,
}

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
  initialDestination: HostDestination = HostDestination.HOST,
) {
  var currentDestination by rememberSaveable { mutableStateOf(initialDestination) }

  BackHandler(enabled = currentDestination != HostDestination.HOST) {
    currentDestination = HostDestination.HOST
  }

  val readinessSeverity = state.readinessReport?.overallSeverity
  val showReadinessAlertDot = readinessSeverity == ReadinessSeverity.BLOCK ||
    readinessSeverity == ReadinessSeverity.WARN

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
            onOpenReadiness = {
              currentDestination = HostDestination.READINESS
              onRefreshReadiness()
            },
            onRefreshReadiness = onRefreshReadiness,
            onOpenBatterySettings = onOpenBatterySettings,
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
            onOpenReadiness = {
              currentDestination = HostDestination.READINESS
              onRefreshReadiness()
            },
            onRefreshReadiness = onRefreshReadiness,
            onOpenBatterySettings = onOpenBatterySettings,
            childWindowInsets = WindowInsets.statusBars,
          )
        }
      }
    }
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
  onOpenReadiness: () -> Unit,
  onRefreshReadiness: () -> Unit,
  onOpenBatterySettings: () -> Unit,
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

    HostDestination.READINESS -> HostReadinessScreen(
      state = state,
      onRefreshReadiness = onRefreshReadiness,
      onOpenBatterySettings = onOpenBatterySettings,
      contentWindowInsets = childWindowInsets,
    )
  }
}
