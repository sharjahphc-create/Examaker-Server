package com.example.host.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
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
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.RecoveryReport

@Composable
fun RecoveryIntegrityBanner(
  report: RecoveryReport,
  isDark: Boolean,
  modifier: Modifier = Modifier,
) {
  val isCorrupt = !report.isHealthy
  val isUncleanRecovery = report.isHealthy && !report.cleanShutdown

  val containerColor = when {
    isCorrupt -> MaterialTheme.colorScheme.errorContainer
    isUncleanRecovery -> if (isDark) AmberContainerDark else AmberContainer
    else -> if (isDark) EmeraldContainerDark else EmeraldContainer
  }
  val contentColor = when {
    isCorrupt -> MaterialTheme.colorScheme.onErrorContainer
    isUncleanRecovery -> if (isDark) AmberOnContainerDark else AmberOnContainer
    else -> if (isDark) EmeraldOnContainerDark else EmeraldOnContainer
  }
  val borderColor = when {
    isCorrupt -> MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
    isUncleanRecovery -> AmberWarning.copy(alpha = 0.55f)
    else -> EmeraldRunning.copy(alpha = 0.45f)
  }

  val titleText = when {
    isCorrupt -> stringResource(R.string.recovery_corrupt_title)
    isUncleanRecovery -> stringResource(R.string.recovery_unclean_title)
    else -> stringResource(R.string.recovery_healthy_title)
  }
  val summaryText = when {
    isCorrupt -> report.issues.joinToString(" • ")
    isUncleanRecovery -> stringResource(
      R.string.recovery_unclean_summary,
      report.examStatus.name,
      report.answerEventCount,
      report.submissionCount,
      report.auditEntryCount,
    )
    else -> stringResource(
      R.string.recovery_healthy_summary,
      report.examStatus.name,
      report.answerEventCount,
      report.submissionCount,
      report.auditEntryCount,
    )
  }

  Surface(
    color = containerColor,
    shape = RoundedCornerShape(12.dp),
    modifier = modifier
      .fillMaxWidth()
      .border(1.dp, borderColor, RoundedCornerShape(12.dp))
      .testTag("recovery_integrity_banner"),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = if (isCorrupt || isUncleanRecovery) {
          Icons.Outlined.WarningAmber
        } else {
          Icons.Outlined.CheckCircle
        },
        contentDescription = null,
        tint = contentColor,
        modifier = Modifier.size(22.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = titleText,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
        )
        Text(
          text = summaryText,
          style = MaterialTheme.typography.bodyMedium,
          color = contentColor,
        )
      }
    }
  }
}

@Composable
fun PersistenceBackupCard(
  state: HostUiState,
  isRunning: Boolean,
  onRunIntegrityCheck: () -> Unit,
  onSelectBackupFolder: () -> Unit,
  onArmAutoBackupPassphrase: (String) -> Unit,
  onExportBackupNow: (String) -> Unit,
  onRestoreBackup: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  var passphrase by remember { mutableStateOf("") }
  var showPassphrase by remember { mutableStateOf(false) }
  var localPassphraseError by remember { mutableStateOf<String?>(null) }

  val minLenMessage = stringResource(R.string.backup_passphrase_too_short, BackupCodec.MIN_PASSPHRASE_LENGTH)

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
      .testTag("persistence_backup_card"),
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
          imageVector = Icons.Outlined.Storage,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = stringResource(R.string.persistence_backup_title),
          style = MaterialTheme.typography.titleMedium,
        )
      }

      val report = state.recoveryReport
      val dbStatusSummary = if (report != null) {
        "SQLite WAL v${state.databaseSchemaVersion} • Integrity: ${if (report.sqliteIntegrityOk) "OK" else "FAIL"} • Audit chain: ${if (report.auditChainResult.valid) "Valid (${report.auditEntryCount})" else "BROKEN"}"
      } else {
        "Initializing SQLite WAL storage…"
      }
      Text(
        text = dbStatusSummary,
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("persistence_status_text"),
      )

      OutlinedButton(
        onClick = onRunIntegrityCheck,
        enabled = !state.isBackupBusy,
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp)
          .testTag("run_integrity_check_button"),
      ) {
        Text(text = stringResource(R.string.action_run_integrity_check))
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier
          .fillMaxWidth()
          .testTag("backup_passphrase_warning"),
      ) {
        Text(
          text = stringResource(R.string.backup_passphrase_warning_text),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(12.dp),
        )
      }

      OutlinedTextField(
        value = passphrase,
        onValueChange = {
          passphrase = it
          localPassphraseError = null
        },
        label = { Text(stringResource(R.string.label_backup_passphrase)) },
        singleLine = true,
        visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
          IconButton(onClick = { showPassphrase = !showPassphrase }) {
            Icon(
              imageVector = if (showPassphrase) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
              contentDescription = "Toggle backup passphrase visibility",
            )
          }
        },
        modifier = Modifier
          .fillMaxWidth()
          .testTag("backup_passphrase_input"),
      )

      val errorBanner = localPassphraseError ?: state.backupErrorMessage
      if (!errorBanner.isNullOrBlank()) {
        Text(
          text = errorBanner,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.testTag("backup_error_text"),
        )
      }

      if (!state.lastBackupMessage.isNullOrBlank()) {
        Text(
          text = state.lastBackupMessage,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.testTag("backup_status_message"),
        )
      }

      // Automatic second-location folder selector + arm passphrase for scheduled backups
      val folderLabel = if (state.backupFolderUri != null) {
        stringResource(R.string.backup_folder_configured)
      } else {
        stringResource(R.string.backup_folder_not_set)
      }
      Text(
        text = "$folderLabel • ${if (state.hasAutoBackupPassphrase) stringResource(R.string.auto_backup_armed) else stringResource(R.string.auto_backup_not_armed)}",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("auto_backup_state_text"),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedButton(
          onClick = onSelectBackupFolder,
          enabled = !state.isBackupBusy,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("choose_backup_folder_button"),
        ) {
          Icon(imageVector = Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.action_choose_backup_folder))
        }
        OutlinedButton(
          onClick = {
            if (passphrase.length < BackupCodec.MIN_PASSPHRASE_LENGTH) {
              localPassphraseError = minLenMessage
            } else {
              onArmAutoBackupPassphrase(passphrase)
            }
          },
          enabled = !state.isBackupBusy,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("arm_auto_backup_button"),
        ) {
          Text(text = stringResource(R.string.action_arm_auto_backup))
        }
      }

      // Export Everything Now + Restore Backup
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Button(
          onClick = {
            if (passphrase.length < BackupCodec.MIN_PASSPHRASE_LENGTH) {
              localPassphraseError = minLenMessage
            } else {
              onExportBackupNow(passphrase)
            }
          },
          enabled = !state.isBackupBusy,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("export_backup_now_button"),
        ) {
          Icon(imageVector = Icons.Outlined.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.action_export_now))
        }

        OutlinedButton(
          onClick = {
            if (passphrase.length < BackupCodec.MIN_PASSPHRASE_LENGTH) {
              localPassphraseError = minLenMessage
            } else {
              onRestoreBackup(passphrase)
            }
          },
          enabled = !state.isBackupBusy && !isRunning,
          modifier = Modifier
            .weight(1f)
            .height(48.dp)
            .testTag("restore_backup_button"),
        ) {
          Icon(imageVector = Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.action_restore_backup))
        }
      }

      if (state.recentBackups.isNotEmpty()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
        Text(
          text = stringResource(R.string.label_recent_backups),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        state.recentBackups.take(4).forEach { entry ->
          val hashShort = if (entry.payloadSha256Hex.isNotBlank()) " • ${entry.payloadSha256Hex.take(10)}" else ""
          val outcome = if (entry.success) "OK" else "FAIL"
          Text(
            text = "• [${entry.kind}] $outcome (${entry.sizeBytes} B$hashShort) — ${entry.detail}",
            style = MaterialTheme.typography.bodyMedium,
            color = if (entry.success) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
          )
        }
      }
    }
  }
}
