package com.example.host.ui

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeviceThermostat
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.HostReadinessEvaluator
import com.exammaker.engine.readiness.HostReadinessReport
import com.exammaker.engine.readiness.HostTelemetrySnapshot
import com.exammaker.engine.readiness.ReadinessCheckId
import com.exammaker.engine.readiness.ReadinessCheckItem
import com.exammaker.engine.readiness.ReadinessSeverity
import com.exammaker.engine.readiness.ThermalLevel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostReadinessScreen(
  state: HostUiState,
  onRefreshReadiness: () -> Unit,
  onOpenBatterySettings: () -> Unit,
  onRunDiagnosticBenchmark: () -> Unit = {},
  onCycleChecklistScenario: (com.exammaker.engine.certification.AcceptanceChecklistScenarioId) -> Unit = {},
  onExportCertificationReport: () -> Unit = {},
  contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
  modifier: Modifier = Modifier,
) {
  val isDark = isSystemInDarkTheme()
  val isRunning = state.runtimeState == HostRuntimeState.RUNNING
  val report = state.readinessReport

  Scaffold(
    modifier = modifier.fillMaxSize(),
    contentWindowInsets = contentWindowInsets,
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.readiness_title),
              style = MaterialTheme.typography.titleMedium,
            )
            Text(
              text = stringResource(R.string.readiness_subtitle),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          IconButton(
            onClick = onRefreshReadiness,
            modifier = Modifier
              .size(48.dp)
              .testTag("refresh_readiness_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Refresh,
              contentDescription = stringResource(R.string.action_refresh_readiness),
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
        if (report != null) {
          ReadinessVerdictBanner(
            report = report,
            isRunning = isRunning,
            isDark = isDark,
          )

          LargeClassCapacityNoticeCard(
            report = report,
            isDark = isDark,
          )

          DeviceCareCallout(careText = report.careRecommendation)

          ReadinessChecklistPanel(
            checks = report.checks,
            isDark = isDark,
            onOpenBatterySettings = onOpenBatterySettings,
          )
        } else {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(
              text = "Collecting device power, thermal, and storage telemetry…",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(16.dp),
            )
          }
        }

        ActivePowerLocksPanel(
          examStatus = state.examStatus,
          wakeLockHeld = state.wakeLockHeld,
          wifiLockHeld = state.wifiLockHeld,
          isDark = isDark,
        )

        DeviceCertificationPanel(
          manufacturer = report?.deviceIdentity?.manufacturer ?: android.os.Build.MANUFACTURER.orEmpty(),
          examStatus = state.examStatus,
          diagnosticBenchmark = state.diagnosticBenchmark,
          isDiagnosticRunning = state.isDiagnosticRunning,
          certificationChecklist = state.certificationChecklist,
          certificationStatusMessage = state.certificationStatusMessage,
          isDark = isDark,
          onRunDiagnosticBenchmark = onRunDiagnosticBenchmark,
          onCycleChecklistScenario = onCycleChecklistScenario,
          onExportCertificationReport = onExportCertificationReport,
        )

        Spacer(modifier = Modifier.height(16.dp))
      }
    }
  }
}

@Composable
fun HostReadinessSummaryBanner(
  report: HostReadinessReport,
  isRunning: Boolean,
  wakeLockHeld: Boolean,
  wifiLockHeld: Boolean,
  isDark: Boolean,
  onOpenReadiness: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = severityColors(report.overallSeverity, isDark)
  val headline = when (report.overallSeverity) {
    ReadinessSeverity.PASS -> stringResource(R.string.readiness_verdict_pass)
    ReadinessSeverity.WARN -> stringResource(R.string.readiness_verdict_warn)
    ReadinessSeverity.BLOCK -> if (isRunning) {
      stringResource(R.string.readiness_verdict_block_running)
    } else {
      stringResource(R.string.readiness_verdict_block)
    }
  }
  val subline = when (report.overallSeverity) {
    ReadinessSeverity.PASS -> {
      val lockNote = if (wakeLockHeld && wifiLockHeld) "Wake + Wi-Fi locks held" else "Locks idle until exam is ACTIVE"
      "${report.passCount}/${report.checks.size} checks passed • $lockNote"
    }
    ReadinessSeverity.WARN -> {
      "${report.warningCount} warning(s) • Tap Readiness to review power, cooling & Doze settings"
    }
    ReadinessSeverity.BLOCK -> {
      report.blockingReasons.firstOrNull() ?: stringResource(R.string.readiness_start_blocked_hint)
    }
  }

  Surface(
    color = colors.container,
    shape = RoundedCornerShape(12.dp),
    modifier = modifier
      .fillMaxWidth()
      .border(1.dp, colors.border, RoundedCornerShape(12.dp))
      .testTag("host_readiness_summary_banner"),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 14.dp, vertical = 12.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = severityIcon(report.overallSeverity),
        contentDescription = null,
        tint = colors.content,
        modifier = Modifier.size(22.dp),
      )
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Text(
          text = headline,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = colors.content,
        )
        Text(
          text = subline,
          style = MaterialTheme.typography.bodySmall,
          color = colors.content,
        )
      }
      OutlinedButton(
        onClick = onOpenReadiness,
        modifier = Modifier
          .height(48.dp)
          .testTag("open_readiness_shortcut_button"),
      ) {
        Text(text = stringResource(R.string.action_open_readiness))
      }
    }
  }
}

@Composable
private fun ReadinessVerdictBanner(
  report: HostReadinessReport,
  isRunning: Boolean,
  isDark: Boolean,
) {
  val colors = severityColors(report.overallSeverity, isDark)
  val title = when (report.overallSeverity) {
    ReadinessSeverity.PASS -> stringResource(R.string.readiness_verdict_pass)
    ReadinessSeverity.WARN -> stringResource(R.string.readiness_verdict_warn)
    ReadinessSeverity.BLOCK -> if (isRunning) {
      stringResource(R.string.readiness_verdict_block_running)
    } else {
      stringResource(R.string.readiness_verdict_block)
    }
  }
  val body = when (report.overallSeverity) {
    ReadinessSeverity.PASS -> stringResource(R.string.readiness_verdict_pass_body)
    ReadinessSeverity.WARN -> stringResource(R.string.readiness_verdict_warn_body, report.warningCount)
    ReadinessSeverity.BLOCK -> if (isRunning) {
      stringResource(R.string.readiness_verdict_block_running_body)
    } else {
      stringResource(R.string.readiness_verdict_block_body, report.blockCount)
    }
  }

  Surface(
    color = colors.container,
    shape = RoundedCornerShape(14.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, colors.border, RoundedCornerShape(14.dp))
      .testTag("readiness_verdict_card"),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = severityIcon(report.overallSeverity),
        contentDescription = null,
        tint = colors.content,
        modifier = Modifier.size(24.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
          color = colors.content,
        )
        Text(
          text = body,
          style = MaterialTheme.typography.bodyMedium,
          color = colors.content,
        )
      }
    }
  }
}

@Composable
private fun LargeClassCapacityNoticeCard(
  report: HostReadinessReport,
  isDark: Boolean,
) {
  val amberBg = if (isDark) AmberContainerDark else AmberContainer
  val amberFg = if (isDark) AmberOnContainerDark else AmberOnContainer
  val capacityText = report.validatedCapacity?.let { entry ->
    stringResource(
      R.string.readiness_capacity_certified,
      entry.validatedStudentCapacity,
      entry.networkTopology,
    )
  } ?: stringResource(R.string.readiness_capacity_uncertified)

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(14.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
      .testTag("large_class_capacity_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Surface(
        color = amberBg,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.padding(12.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.Top,
        ) {
          Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = amberFg,
            modifier = Modifier.size(20.dp),
          )
          Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = stringResource(R.string.readiness_large_class_title),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = amberFg,
            )
            Text(
              text = report.largeClassWarning,
              style = MaterialTheme.typography.bodyMedium,
              color = amberFg,
              modifier = Modifier.testTag("large_class_warning_text"),
            )
          }
        }
      }

      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.readiness_device_label),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text = report.deviceIdentity.displayLabel(),
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))

      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.readiness_capacity_label),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text = capacityText,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Medium,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.testTag("validated_capacity_text"),
        )
      }
    }
  }
}

@Composable
private fun DeviceCareCallout(careText: String) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
      .testTag("device_care_callout"),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = Icons.Outlined.Info,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.readiness_care_title),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = careText,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun ReadinessChecklistPanel(
  checks: List<ReadinessCheckItem>,
  isDark: Boolean,
  onOpenBatterySettings: () -> Unit,
) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
      .testTag("readiness_checks_section"),
  ) {
    Column(modifier = Modifier.padding(16.dp)) {
      Text(
        text = stringResource(R.string.readiness_checks_title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(bottom = 12.dp),
      )

      checks.forEachIndexed { index, item ->
        if (index > 0) {
          HorizontalDivider(
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
            modifier = Modifier.padding(vertical = 12.dp),
          )
        }
        ReadinessCheckRow(
          item = item,
          isDark = isDark,
          onOpenBatterySettings = onOpenBatterySettings,
        )
      }
    }
  }
}

@Composable
private fun ReadinessCheckRow(
  item: ReadinessCheckItem,
  isDark: Boolean,
  onOpenBatterySettings: () -> Unit,
) {
  val colors = severityColors(item.severity, isDark)
  val badgeLabel = when (item.severity) {
    ReadinessSeverity.PASS -> stringResource(R.string.readiness_badge_pass)
    ReadinessSeverity.WARN -> stringResource(R.string.readiness_badge_warn)
    ReadinessSeverity.BLOCK -> stringResource(R.string.readiness_badge_block)
  }

  Column(
    verticalArrangement = Arrangement.spacedBy(6.dp),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("readiness_check_${item.id.name.lowercase()}"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.weight(1f),
      ) {
        Icon(
          imageVector = checkItemIcon(item),
          contentDescription = null,
          tint = colors.content,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = item.title,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
        )
      }

      Surface(
        color = colors.container,
        shape = RoundedCornerShape(6.dp),
      ) {
        Text(
          text = badgeLabel,
          style = MaterialTheme.typography.labelSmall,
          fontWeight = FontWeight.SemiBold,
          color = colors.content,
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
      }
    }

    Text(
      text = item.measuredValue,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurface,
    )

    Text(
      text = item.summary,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (!item.recommendation.isNullOrBlank()) {
      Text(
        text = item.recommendation!!,
        style = MaterialTheme.typography.bodySmall,
        color = colors.content,
      )
    }

    if (item.id == ReadinessCheckId.BATTERY_OPTIMIZATION) {
      Spacer(modifier = Modifier.height(2.dp))
      OutlinedButton(
        onClick = onOpenBatterySettings,
        modifier = Modifier
          .height(48.dp)
          .testTag("open_battery_settings_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Settings,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.size(8.dp))
        Text(text = stringResource(R.string.action_open_battery_settings))
      }
      Text(
        text = stringResource(R.string.readiness_oem_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun ActivePowerLocksPanel(
  examStatus: ExamStatus,
  wakeLockHeld: Boolean,
  wifiLockHeld: Boolean,
  isDark: Boolean,
) {
  val heldBg = if (isDark) EmeraldContainerDark else EmeraldContainer
  val heldFg = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
      .testTag("power_locks_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        text = stringResource(R.string.readiness_locks_title),
        style = MaterialTheme.typography.titleMedium,
      )
      Text(
        text = stringResource(R.string.readiness_locks_explanation),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      LockStatusRow(
        label = stringResource(R.string.readiness_lock_exam_state),
        value = examStatus.name,
        highlighted = examStatus == ExamStatus.ACTIVE,
        heldBg = heldBg,
        heldFg = heldFg,
        valueTag = "lock_exam_status_text",
      )
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      LockStatusRow(
        label = stringResource(R.string.readiness_lock_cpu),
        value = stringResource(if (wakeLockHeld) R.string.readiness_lock_held else R.string.readiness_lock_released),
        highlighted = wakeLockHeld,
        heldBg = heldBg,
        heldFg = heldFg,
        valueTag = "cpu_wakelock_status_text",
      )
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      LockStatusRow(
        label = stringResource(R.string.readiness_lock_wifi),
        value = stringResource(if (wifiLockHeld) R.string.readiness_lock_held else R.string.readiness_lock_released),
        highlighted = wifiLockHeld,
        heldBg = heldBg,
        heldFg = heldFg,
        valueTag = "wifi_lock_status_text",
      )
    }
  }
}

@Composable
private fun LockStatusRow(
  label: String,
  value: String,
  highlighted: Boolean,
  heldBg: Color,
  heldFg: Color,
  valueTag: String,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurface,
    )
    Surface(
      color = if (highlighted) heldBg else MaterialTheme.colorScheme.surface,
      shape = RoundedCornerShape(8.dp),
    ) {
      Text(
        text = value,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = if (highlighted) heldFg else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
          .padding(horizontal = 10.dp, vertical = 4.dp)
          .testTag(valueTag),
      )
    }
  }
}

private data class SeverityColorTokens(
  val container: Color,
  val content: Color,
  val border: Color,
)

@Composable
private fun severityColors(severity: ReadinessSeverity, isDark: Boolean): SeverityColorTokens {
  return when (severity) {
    ReadinessSeverity.PASS -> SeverityColorTokens(
      container = if (isDark) EmeraldContainerDark else EmeraldContainer,
      content = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer,
      border = EmeraldRunning.copy(alpha = 0.45f),
    )
    ReadinessSeverity.WARN -> SeverityColorTokens(
      container = if (isDark) AmberContainerDark else AmberContainer,
      content = if (isDark) AmberOnContainerDark else AmberOnContainer,
      border = AmberWarning.copy(alpha = 0.5f),
    )
    ReadinessSeverity.BLOCK -> SeverityColorTokens(
      container = MaterialTheme.colorScheme.errorContainer,
      content = MaterialTheme.colorScheme.onErrorContainer,
      border = MaterialTheme.colorScheme.error.copy(alpha = 0.55f),
    )
  }
}

private fun severityIcon(severity: ReadinessSeverity): ImageVector = when (severity) {
  ReadinessSeverity.PASS -> Icons.Outlined.CheckCircle
  ReadinessSeverity.WARN -> Icons.Outlined.WarningAmber
  ReadinessSeverity.BLOCK -> Icons.Outlined.ErrorOutline
}

private fun checkItemIcon(item: ReadinessCheckItem): ImageVector = when (item.id) {
  ReadinessCheckId.BATTERY -> {
    if (item.severity == ReadinessSeverity.BLOCK) Icons.Outlined.BatteryAlert
    else Icons.Outlined.BatteryChargingFull
  }
  ReadinessCheckId.THERMAL -> Icons.Outlined.DeviceThermostat
  ReadinessCheckId.STORAGE -> Icons.Outlined.Storage
  ReadinessCheckId.BATTERY_SAVER -> Icons.Outlined.BatterySaver
  ReadinessCheckId.BATTERY_OPTIMIZATION -> Icons.Outlined.Bolt
  ReadinessCheckId.NETWORK -> Icons.Outlined.Wifi
}

@Preview(showBackground = true)
@Composable
private fun HostReadinessPreview() {
  val sampleReport = HostReadinessEvaluator.evaluate(
    HostTelemetrySnapshot(
      batteryPercent = 42,
      isCharging = false,
      batteryTemperatureC = 36.4f,
      isPowerSaveMode = false,
      isIgnoringBatteryOptimizations = false,
      freeStorageBytes = 1_400L * 1024L * 1024L,
      thermalLevel = ThermalLevel.NONE,
      hasLocalLanAddress = true,
      isHotspotLikely = false,
      isDebugBuild = true,
      deviceIdentity = DeviceIdentity("Google", "Pixel 7", "15", 35),
      capturedAtMs = 1_765_526_000_000L,
    ),
  )
  ExamMakerHostTheme {
    HostReadinessScreen(
      state = HostUiState(
        runtimeState = HostRuntimeState.STOPPED,
        examStatus = ExamStatus.NOT_STARTED,
        readinessReport = sampleReport,
      ),
      onRefreshReadiness = {},
      onOpenBatterySettings = {},
    )
  }
}
