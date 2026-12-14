package com.example.host.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.host.service.HostRuntimeState
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberContainerDark
import com.example.ui.theme.AmberOnContainer
import com.example.ui.theme.AmberOnContainerDark
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldContainerDark
import com.example.ui.theme.EmeraldOnContainer
import com.example.ui.theme.EmeraldOnContainerDark
import com.example.ui.theme.EmeraldRunning
import com.example.ui.theme.ExamMakerHostTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostStatusScreen(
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
  onRunIntegrityCheck: () -> Unit = {},
  onSelectBackupFolder: () -> Unit = {},
  onArmAutoBackupPassphrase: (String) -> Unit = {},
  onExportBackupNow: (String) -> Unit = {},
  onRestoreBackup: (String) -> Unit = {},
  onOpenReadiness: () -> Unit = {},
  contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
  modifier: Modifier = Modifier,
) {
  val isDark = isSystemInDarkTheme()
  val isRunning = state.runtimeState == HostRuntimeState.RUNNING
  val isTransitioning = state.runtimeState == HostRuntimeState.STARTING ||
    state.runtimeState == HostRuntimeState.STOPPING

  Scaffold(
    modifier = modifier.fillMaxSize(),
    contentWindowInsets = contentWindowInsets,
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.host_title),
              style = MaterialTheme.typography.titleMedium,
            )
            Text(
              text = stringResource(R.string.host_subtitle),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (isDark) EmeraldContainerDark else EmeraldContainer,
            modifier = Modifier.padding(end = 16.dp),
          ) {
            Text(
              text = "HTTPS / TLS 1.2+",
              style = MaterialTheme.typography.labelMedium,
              color = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.surface,
        ),
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 640.dp)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        // Security notice banner (honest TLS + SPKI pinning state)
        SecurityModeBanner(isDark = isDark)

        // SQLite WAL integrity & cold-start recovery report banner (Milestone S4)
        state.recoveryReport?.let { report ->
          RecoveryIntegrityBanner(report = report, isDark = isDark)
        }

        // Network address changed warning banner (if Wi-Fi/LAN IP changes while serving)
        if (state.networkChanged) {
          NetworkChangedWarningBanner(
            boundIp = state.address ?: "-",
            newIp = state.currentLanAddress ?: "-",
            isDark = isDark,
            onRebindServer = onRebindServer,
          )
        }

        // Notification permission banner on Android 13+ when not yet granted
        if (needsNotificationPermission) {
          NotificationPermissionBanner(onAllowClick = onRequestNotificationPermission)
        }

        // First-Run Admin Password Setup / Lock-Unlock Gate
        TeacherAdminGateSection(
          state = state,
          isDark = isDark,
          onSetupAdminPassword = onSetupAdminPassword,
          onUnlockTeacher = onUnlockTeacher,
          onLockTeacher = onLockTeacher,
          onClearAdminError = onClearAdminError,
        )

        // Power, thermal, storage readiness summary & active-exam lock indicator (Milestone S5)
        state.readinessReport?.let { readiness ->
          HostReadinessSummaryBanner(
            report = readiness,
            isRunning = isRunning,
            wakeLockHeld = state.wakeLockHeld,
            wifiLockHeld = state.wifiLockHeld,
            isDark = isDark,
            onOpenReadiness = onOpenReadiness,
          )
        }

        // Primary Server Control Panel
        ServerControlPanel(
          state = state,
          isRunning = isRunning,
          isTransitioning = isTransitioning,
          isDark = isDark,
          onStartServer = onStartServer,
          onStopServer = onStopServer,
        )

        // Error banner if startup or keystore check failed closed
        if (!state.errorMessage.isNullOrBlank()) {
          Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("error_banner"),
          ) {
            Text(
              text = state.errorMessage,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onErrorContainer,
              modifier = Modifier.padding(16.dp),
            )
          }
        }

        // Student Join QR & Verification Code Card
        if (state.isTeacherUnlocked) {
          JoinQrAndVerificationCard(
            state = state,
            onUpdatePairingJoinCode = onUpdatePairingJoinCode,
          )

          PersistenceBackupCard(
            state = state,
            isRunning = isRunning,
            onRunIntegrityCheck = onRunIntegrityCheck,
            onSelectBackupFolder = onSelectBackupFolder,
            onArmAutoBackupPassphrase = onArmAutoBackupPassphrase,
            onExportBackupNow = onExportBackupNow,
            onRestoreBackup = onRestoreBackup,
          )
        }

        // Network & Endpoint Details
        ConnectionDetailsSection(
          state = state,
          isRunning = isRunning,
          onRefreshAddress = onRefreshAddress,
          onProbeHello = onProbeHello,
        )

        // Milestones Roadmap
        UpcomingMilestonesSection()

        Spacer(modifier = Modifier.height(16.dp))
      }
    }
  }
}

@Composable
private fun SecurityModeBanner(isDark: Boolean) {
  val containerColor = if (isDark) EmeraldContainerDark else EmeraldContainer
  val contentColor = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer

  Surface(
    color = containerColor,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(
        width = 1.dp,
        color = EmeraldRunning.copy(alpha = 0.45f),
        shape = RoundedCornerShape(12.dp),
      )
      .testTag("security_mode_banner"),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = Icons.Outlined.VerifiedUser,
        contentDescription = null,
        tint = contentColor,
        modifier = Modifier.size(22.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = stringResource(R.string.tls_ready_banner_title),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
        )
        Text(
          text = stringResource(R.string.tls_ready_banner_body),
          style = MaterialTheme.typography.bodyMedium,
          color = contentColor,
        )
      }
    }
  }
}

@Composable
private fun NetworkChangedWarningBanner(
  boundIp: String,
  newIp: String,
  isDark: Boolean,
  onRebindServer: () -> Unit,
) {
  val containerColor = if (isDark) AmberContainerDark else AmberContainer
  val contentColor = if (isDark) AmberOnContainerDark else AmberOnContainer

  Surface(
    color = containerColor,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, AmberWarning.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
      .testTag("network_changed_banner"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
      ) {
        Icon(
          imageVector = Icons.Outlined.WarningAmber,
          contentDescription = null,
          tint = contentColor,
          modifier = Modifier.size(22.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.network_changed_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
          )
          Text(
            text = stringResource(R.string.network_changed_body, boundIp, newIp),
            style = MaterialTheme.typography.bodyMedium,
            color = contentColor,
          )
        }
      }
      Button(
        onClick = onRebindServer,
        modifier = Modifier
          .height(48.dp)
          .testTag("rebind_server_button"),
      ) {
        Text(text = stringResource(R.string.action_rebind_server))
      }
    }
  }
}

@Composable
private fun TeacherAdminGateSection(
  state: HostUiState,
  isDark: Boolean,
  onSetupAdminPassword: (String) -> Unit,
  onUnlockTeacher: (String) -> Unit,
  onLockTeacher: () -> Unit,
  onClearAdminError: () -> Unit,
) {
  if (state.isTeacherUnlocked) {
    Surface(
      color = MaterialTheme.colorScheme.surfaceContainerLow,
      shape = RoundedCornerShape(12.dp),
      modifier = Modifier
        .fillMaxWidth()
        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
        .testTag("teacher_unlocked_bar"),
    ) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Outlined.LockOpen,
            contentDescription = null,
            tint = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer,
          )
          Text(
            text = stringResource(R.string.admin_unlocked_label),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
          )
        }
        OutlinedButton(
          onClick = onLockTeacher,
          modifier = Modifier
            .height(48.dp)
            .testTag("lock_teacher_button"),
        ) {
          Text(text = stringResource(R.string.action_lock_controls))
        }
      }
    }
    return
  }

  var password by remember { mutableStateOf("") }
  var confirmPassword by remember { mutableStateOf("") }
  var showPassword by remember { mutableStateOf(false) }
  var localMismatchError by remember { mutableStateOf<String?>(null) }

  val isFirstRunSetup = !state.isAdminPasswordConfigured
  val cardTag = if (isFirstRunSetup) "admin_setup_card" else "teacher_unlock_card"

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
      .testTag(cardTag),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Outlined.Lock,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = stringResource(
            if (isFirstRunSetup) R.string.admin_setup_title else R.string.admin_unlock_title,
          ),
          style = MaterialTheme.typography.titleMedium,
        )
      }

      Text(
        text = stringResource(
          if (isFirstRunSetup) R.string.admin_setup_body else R.string.admin_unlock_body,
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      OutlinedTextField(
        value = password,
        onValueChange = {
          password = it
          localMismatchError = null
          onClearAdminError()
        },
        label = { Text(stringResource(R.string.label_password)) },
        singleLine = true,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
          IconButton(onClick = { showPassword = !showPassword }) {
            Icon(
              imageVector = if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
              contentDescription = "Toggle password visibility",
            )
          }
        },
        modifier = Modifier
          .fillMaxWidth()
          .testTag(if (isFirstRunSetup) "admin_password_input" else "teacher_unlock_password_input"),
      )

      if (isFirstRunSetup) {
        OutlinedTextField(
          value = confirmPassword,
          onValueChange = {
            confirmPassword = it
            localMismatchError = null
            onClearAdminError()
          },
          label = { Text(stringResource(R.string.label_confirm_password)) },
          singleLine = true,
          visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier
            .fillMaxWidth()
            .testTag("admin_confirm_password_input"),
        )
      }

      val displayError = localMismatchError ?: state.adminAuthError
      if (!displayError.isNullOrBlank()) {
        Text(
          text = displayError,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.testTag("admin_auth_error"),
        )
      }

      val mismatchText = stringResource(R.string.error_passwords_mismatch)
      Button(
        onClick = {
          if (isFirstRunSetup) {
            if (password != confirmPassword) {
              localMismatchError = mismatchText
            } else {
              val submitted = password
              password = ""
              confirmPassword = ""
              onSetupAdminPassword(submitted)
            }
          } else {
            val submitted = password
            password = ""
            onUnlockTeacher(submitted)
          }
        },
        enabled = !state.isAuthenticatingAdmin && password.isNotEmpty(),
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp)
          .testTag(if (isFirstRunSetup) "admin_setup_submit_button" else "teacher_unlock_button"),
      ) {
        Text(
          text = stringResource(
            if (isFirstRunSetup) R.string.action_save_password else R.string.action_unlock_controls,
          ),
        )
      }
    }
  }
}

@Composable
private fun JoinQrAndVerificationCard(
  state: HostUiState,
  onUpdatePairingJoinCode: (String) -> Unit,
) {
  var codeDraft by remember(state.pairingJoinCode) { mutableStateOf(state.pairingJoinCode) }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
      .testTag("join_qr_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Outlined.QrCode2,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = stringResource(R.string.join_qr_title),
          style = MaterialTheme.typography.titleMedium,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        OutlinedTextField(
          value = codeDraft,
          onValueChange = { codeDraft = it.uppercase().filter { ch -> ch.isLetterOrDigit() }.take(12) },
          label = { Text(stringResource(R.string.label_join_code)) },
          singleLine = true,
          modifier = Modifier
            .weight(1f)
            .testTag("join_code_input"),
        )
        OutlinedButton(
          onClick = { onUpdatePairingJoinCode(codeDraft) },
          enabled = codeDraft.length >= 4 && codeDraft != state.pairingJoinCode,
          modifier = Modifier
            .height(48.dp)
            .testTag("apply_join_code_button"),
        ) {
          Text(text = stringResource(R.string.action_apply_join_code))
        }
      }

      val qrUri = state.joinQrUri
      if (qrUri != null) {
        val qrBitmap = remember(qrUri) {
          QrCodeRenderer.renderImageBitmap(qrUri, sizePx = 512)
        }
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
          contentAlignment = Alignment.Center,
        ) {
          Surface(
            color = Color.White,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .size(220.dp)
              .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(12.dp)),
          ) {
            Image(
              bitmap = qrBitmap,
              contentDescription = "ExamMaker student pairing QR code",
              modifier = Modifier
                .fillMaxSize()
                .padding(12.dp)
                .testTag("join_qr_image"),
            )
          }
        }
      } else {
        Surface(
          color = MaterialTheme.colorScheme.surface,
          shape = RoundedCornerShape(10.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = stringResource(R.string.qr_pending_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(12.dp),
          )
        }
      }

      if (state.verificationCode != null) {
        DetailRow(
          label = stringResource(R.string.label_verification_code),
          value = state.verificationCode,
          valueTag = "verification_code_text",
          monospace = true,
        )
      }

      if (state.tlsFingerprintHex != null) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
        DetailRow(
          label = stringResource(R.string.label_spki_fingerprint),
          value = state.tlsFingerprintHex,
          valueTag = "spki_fingerprint_text",
          monospace = true,
        )
      }

      if (state.receiptPublicKeyBase64Url != null) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
        DetailRow(
          label = stringResource(R.string.label_receipt_public_key),
          value = state.receiptPublicKeyBase64Url,
          valueTag = "receipt_key_text",
          monospace = true,
        )
      }

      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
          .fillMaxWidth()
          .testTag("qr_verification_notice"),
      ) {
        Text(
          text = stringResource(R.string.qr_verification_honest_notice),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(12.dp),
        )
      }
    }
  }
}

@Composable
private fun NotificationPermissionBanner(onAllowClick: () -> Unit) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Outlined.NotificationsActive,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = stringResource(R.string.notification_permission_rationale),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
      OutlinedButton(
        onClick = onAllowClick,
        modifier = Modifier
          .height(48.dp)
          .testTag("grant_notification_button"),
      ) {
        Text(text = stringResource(R.string.action_grant_notification_permission))
      }
    }
  }
}

@Composable
private fun ServerControlPanel(
  state: HostUiState,
  isRunning: Boolean,
  isTransitioning: Boolean,
  isDark: Boolean,
  onStartServer: () -> Unit,
  onStopServer: () -> Unit,
) {
  val statusLabel = when (state.runtimeState) {
    HostRuntimeState.RUNNING -> stringResource(R.string.status_running)
    HostRuntimeState.STARTING -> stringResource(R.string.status_starting)
    HostRuntimeState.STOPPING -> stringResource(R.string.status_stopping)
    HostRuntimeState.STOPPED, HostRuntimeState.ERROR -> stringResource(R.string.status_stopped)
  }

  val badgeBg by animateColorAsState(
    targetValue = if (isRunning) {
      if (isDark) EmeraldContainerDark else EmeraldContainer
    } else {
      MaterialTheme.colorScheme.surfaceContainerLow
    },
    label = "status_bg",
  )
  val dotColor by animateColorAsState(
    targetValue = if (isRunning) EmeraldRunning else MaterialTheme.colorScheme.outline,
    label = "status_dot",
  )
  val statusTextColor = if (isRunning) {
    if (isDark) EmeraldOnContainerDark else EmeraldOnContainer
  } else {
    MaterialTheme.colorScheme.onSurface
  }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
  ) {
    Column(
      modifier = Modifier.padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          color = badgeBg,
          shape = RoundedCornerShape(20.dp),
          modifier = Modifier.testTag("server_status_badge"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Box(
              modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
            )
            Text(
              text = statusLabel,
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = statusTextColor,
            )
          }
        }

        Column(horizontalAlignment = Alignment.End) {
          Text(
            text = stringResource(R.string.label_uptime),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = state.uptimeFormatted,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag("server_uptime_text"),
          )
        }
      }

      val blockedFromStarting = !isRunning && (
        state.readinessReport?.canStartServer == false ||
          !state.errorMessage.isNullOrBlank() ||
          state.runtimeState == HostRuntimeState.ERROR ||
          !state.persistenceReady
      )

      Button(
        onClick = { if (isRunning) onStopServer() else onStartServer() },
        enabled = !isTransitioning && state.isTeacherUnlocked && !blockedFromStarting,
        colors = ButtonDefaults.buttonColors(
          containerColor = if (isRunning) {
            MaterialTheme.colorScheme.error
          } else {
            MaterialTheme.colorScheme.primary
          },
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(52.dp)
          .testTag("server_toggle_button"),
      ) {
        Icon(
          imageVector = if (isRunning) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
          contentDescription = null,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(
            if (isRunning) R.string.action_stop_server else R.string.action_start_server,
          ),
          style = MaterialTheme.typography.titleMedium,
        )
      }

      if (blockedFromStarting) {
        Text(
          text = stringResource(R.string.readiness_start_blocked_hint),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.testTag("readiness_start_blocked_hint"),
        )
      }
    }
  }
}

@Composable
private fun ConnectionDetailsSection(
  state: HostUiState,
  isRunning: Boolean,
  onRefreshAddress: () -> Unit,
  onProbeHello: () -> Unit,
) {
  val addressText = state.address ?: stringResource(R.string.address_unavailable)
  val transportText = "HTTPS (TLS 1.2+ / WSS on :${state.port})"
  val helloUrl = if (state.address != null) {
    "https://${state.address}:${state.port}/v1/hello"
  } else {
    "https://127.0.0.1:${state.port}/v1/hello"
  }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Outlined.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = "Server Endpoint",
            style = MaterialTheme.typography.titleMedium,
          )
        }
        IconButton(
          onClick = onRefreshAddress,
          modifier = Modifier
            .size(48.dp)
            .testTag("refresh_address_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = "Refresh local network address",
          )
        }
      }

      DetailRow(label = stringResource(R.string.label_address), value = addressText, valueTag = "server_address_text")
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_port), value = state.port.toString(), valueTag = "server_port_text")
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_transport), value = transportText)
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_hello_probe), value = helloUrl)

      OutlinedButton(
        onClick = onProbeHello,
        enabled = isRunning && !state.isProbingHello,
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp)
          .testTag("probe_hello_button"),
      ) {
        Text(
          text = if (state.isProbingHello) "Checking HTTPS /v1/hello…" else "Check Local HTTPS /v1/hello",
        )
      }

      if (state.helloProbeResult != null) {
        Surface(
          color = MaterialTheme.colorScheme.surface,
          shape = RoundedCornerShape(8.dp),
          modifier = Modifier
            .fillMaxWidth()
            .testTag("hello_probe_result"),
        ) {
          Text(
            text = state.helloProbeResult,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(12.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun DetailRow(
  label: String,
  value: String,
  valueTag: String? = null,
  monospace: Boolean = false,
) {
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = if (monospace) {
        MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
      } else {
        MaterialTheme.typography.labelMedium
      },
      color = MaterialTheme.colorScheme.onSurface,
      modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
    )
  }
}

@Composable
private fun UpcomingMilestonesSection() {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 4.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = stringResource(R.string.label_milestones_title),
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val items = listOf(
      stringResource(R.string.milestone_s3),
      stringResource(R.string.milestone_s4),
      stringResource(R.string.milestone_s5),
      stringResource(R.string.milestone_s6),
      stringResource(R.string.milestone_s7),
    )
    items.forEach { line ->
      Text(
        text = "• $line",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
private fun HostStatusFirstRunPreview() {
  ExamMakerHostTheme {
    HostStatusScreen(
      state = HostUiState(
        runtimeState = HostRuntimeState.STOPPED,
        address = "192.168.1.20",
        port = 8443,
        isAdminPasswordConfigured = false,
        isTeacherUnlocked = false,
      ),
      needsNotificationPermission = false,
      onRequestNotificationPermission = {},
      onSetupAdminPassword = {},
      onUnlockTeacher = {},
      onLockTeacher = {},
      onClearAdminError = {},
      onUpdatePairingJoinCode = {},
      onStartServer = {},
      onStopServer = {},
      onRebindServer = {},
      onRefreshAddress = {},
      onProbeHello = {},
    )
  }
}

@Preview(showBackground = true)
@Composable
private fun HostStatusRunningWithQrPreview() {
  ExamMakerHostTheme(darkTheme = true) {
    val fp = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    val pk = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"
    HostStatusScreen(
      state = HostUiState(
        runtimeState = HostRuntimeState.RUNNING,
        address = "192.168.1.20",
        currentLanAddress = "192.168.1.20",
        port = 8443,
        uptimeFormatted = "00:14:32",
        isAdminPasswordConfigured = true,
        isTeacherUnlocked = true,
        tlsFingerprintHex = fp,
        receiptPublicKeyBase64Url = pk,
        pairingJoinCode = "K7M2QX",
        verificationCode = "CZPR-PZS3",
        joinQrUri = "exammaker://join?v=1&host=192.168.1.20&port=8443&code=K7M2QX&fp=$fp&pk=$pk",
        helloProbeResult = "HTTPS 200 (192.168.1.20, SPKI pinned): {\"apiVersion\":1}",
      ),
      needsNotificationPermission = false,
      onRequestNotificationPermission = {},
      onSetupAdminPassword = {},
      onUnlockTeacher = {},
      onLockTeacher = {},
      onClearAdminError = {},
      onUpdatePairingJoinCode = {},
      onStartServer = {},
      onStopServer = {},
      onRebindServer = {},
      onRefreshAddress = {},
      onProbeHello = {},
    )
  }
}
