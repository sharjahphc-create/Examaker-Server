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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberContainerDark
import com.example.ui.theme.AmberOnContainer
import com.example.ui.theme.AmberOnContainerDark
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldContainerDark
import com.example.ui.theme.EmeraldOnContainer
import com.example.ui.theme.EmeraldOnContainerDark
import com.exammaker.engine.certification.AcceptanceChecklistScenarioId
import com.exammaker.engine.certification.AcceptanceScenarioResult
import com.exammaker.engine.certification.OemGuidanceCatalog
import com.exammaker.engine.certification.OnDeviceDiagnosticBenchmark
import com.exammaker.engine.certification.ScenarioStatus
import com.exammaker.engine.model.ExamStatus
import java.util.Locale

@Composable
fun DeviceCertificationPanel(
  manufacturer: String,
  examStatus: ExamStatus,
  diagnosticBenchmark: OnDeviceDiagnosticBenchmark?,
  isDiagnosticRunning: Boolean,
  certificationChecklist: List<AcceptanceScenarioResult>,
  certificationStatusMessage: String?,
  isDark: Boolean,
  onRunDiagnosticBenchmark: () -> Unit,
  onCycleChecklistScenario: (AcceptanceChecklistScenarioId) -> Unit,
  onExportCertificationReport: () -> Unit,
) {
  val oemGuidance = OemGuidanceCatalog.forManufacturer(manufacturer)
  val amberBg = if (isDark) AmberContainerDark else AmberContainer
  val amberFg = if (isDark) AmberOnContainerDark else AmberOnContainer
  val emeraldBg = if (isDark) EmeraldContainerDark else EmeraldContainer
  val emeraldFg = if (isDark) EmeraldOnContainerDark else EmeraldOnContainer
  val canRunDiagnostic = examStatus != ExamStatus.ACTIVE && !isDiagnosticRunning

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
      .testTag("device_certification_panel"),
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
          imageVector = Icons.Outlined.Speed,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(22.dp),
        )
        Text(
          text = stringResource(R.string.cert_section_title),
          style = MaterialTheme.typography.titleMedium,
        )
      }

      Text(
        text = stringResource(R.string.cert_section_intro),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      // 1. Manufacturer-specific OEM guidance
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
          .testTag("oem_guidance_card"),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = Icons.Outlined.PhoneAndroid,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = stringResource(R.string.cert_oem_guidance_title, oemGuidance.vendorGroup),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
            )
          }
          Text(
            text = oemGuidance.stepsSummary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Text(
            text = oemGuidance.riskNote,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      // 2. On-device isolated SQLite WAL & PBKDF2 diagnostic benchmark
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
          .testTag("diagnostic_benchmark_card"),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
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
                imageVector = Icons.Outlined.Memory,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
              )
              Text(
                text = stringResource(R.string.cert_benchmark_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
              )
            }
            Surface(
              color = amberBg,
              shape = RoundedCornerShape(6.dp),
            ) {
              Text(
                text = stringResource(R.string.cert_non_certifying_badge),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = amberFg,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
              )
            }
          }

          Text(
            text = stringResource(R.string.cert_benchmark_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          Button(
            onClick = onRunDiagnosticBenchmark,
            enabled = canRunDiagnostic,
            modifier = Modifier
              .fillMaxWidth()
              .height(48.dp)
              .testTag("run_diagnostic_benchmark_button"),
          ) {
            if (isDiagnosticRunning) {
              CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
              Spacer(modifier = Modifier.size(8.dp))
              Text(text = stringResource(R.string.cert_benchmark_running))
            } else {
              Text(text = stringResource(R.string.action_run_diagnostic_benchmark))
            }
          }

          if (examStatus == ExamStatus.ACTIVE) {
            Text(
              text = stringResource(R.string.cert_benchmark_blocked_active_exam),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
            )
          }

          if (diagnosticBenchmark != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
            DiagnosticMetricLine(
              label = stringResource(R.string.cert_metric_wal_full),
              value = formatPercentiles(
                diagnosticBenchmark.sqliteWalSyncFullMs.p50Ms,
                diagnosticBenchmark.sqliteWalSyncFullMs.p95Ms,
                diagnosticBenchmark.sqliteWalSyncFullMs.p99Ms,
              ),
            )
            DiagnosticMetricLine(
              label = stringResource(R.string.cert_metric_wal_normal),
              value = formatPercentiles(
                diagnosticBenchmark.sqliteWalSyncNormalMs.p50Ms,
                diagnosticBenchmark.sqliteWalSyncNormalMs.p95Ms,
                diagnosticBenchmark.sqliteWalSyncNormalMs.p99Ms,
              ),
            )
            DiagnosticMetricLine(
              label = stringResource(R.string.cert_metric_pbkdf2_burst),
              value = "${diagnosticBenchmark.pbkdf2LoginBurst200Ms} ms (${"%.1f".format(Locale.US, diagnosticBenchmark.pbkdf2PerLoginMs)} ms/login)",
            )
            Text(
              text = diagnosticBenchmark.recommendation,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.testTag("diagnostic_benchmark_result_text"),
            )
          }
        }
      }

      // 3. Field Acceptance Checklist (11 physical-device scenarios from Handover Section 6)
      Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
          .testTag("field_acceptance_checklist_card"),
      ) {
        Column(
          modifier = Modifier.padding(12.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          val passedCount = certificationChecklist.count { it.status == ScenarioStatus.PASSED }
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
                imageVector = Icons.Outlined.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
              )
              Text(
                text = stringResource(R.string.cert_checklist_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
              )
            }
            Text(
              text = "$passedCount/${certificationChecklist.size} passed",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.testTag("cert_checklist_progress_text"),
            )
          }

          Text(
            text = stringResource(R.string.cert_checklist_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          certificationChecklist.forEachIndexed { index, item ->
            if (index > 0) {
              HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "${item.scenarioId.number}. ${item.scenarioId.title}",
                  style = MaterialTheme.typography.bodyMedium,
                  fontWeight = FontWeight.Medium,
                )
                Text(
                  text = item.scenarioId.description,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              val chipBg = when (item.status) {
                ScenarioStatus.PASSED -> emeraldBg
                ScenarioStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
                ScenarioStatus.BLOCKED -> amberBg
                ScenarioStatus.NOT_RUN -> MaterialTheme.colorScheme.surfaceContainerHighest
              }
              val chipFg = when (item.status) {
                ScenarioStatus.PASSED -> emeraldFg
                ScenarioStatus.FAILED -> MaterialTheme.colorScheme.onErrorContainer
                ScenarioStatus.BLOCKED -> amberFg
                ScenarioStatus.NOT_RUN -> MaterialTheme.colorScheme.onSurfaceVariant
              }
              OutlinedButton(
                onClick = { onCycleChecklistScenario(item.scenarioId) },
                modifier = Modifier
                  .height(48.dp)
                  .testTag("cert_scenario_btn_${item.scenarioId.number}"),
              ) {
                Surface(color = chipBg, shape = RoundedCornerShape(4.dp)) {
                  Text(
                    text = item.status.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = chipFg,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                  )
                }
              }
            }
          }

          Spacer(modifier = Modifier.height(4.dp))

          OutlinedButton(
            onClick = onExportCertificationReport,
            modifier = Modifier
              .fillMaxWidth()
              .height(48.dp)
              .testTag("export_certification_report_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Download,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.size(8.dp))
            Text(text = stringResource(R.string.action_export_certification_report))
          }

          if (!certificationStatusMessage.isNullOrBlank()) {
            Text(
              text = certificationStatusMessage,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.testTag("certification_status_message_text"),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun DiagnosticMetricLine(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.weight(1f),
    )
    Text(
      text = value,
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.Medium,
      color = MaterialTheme.colorScheme.onSurface,
    )
  }
}

private fun formatPercentiles(p50: Double, p95: Double, p99: Double): String =
  "p50=%.1f / p95=%.1f / p99=%.1f ms".format(Locale.US, p50, p95, p99)
