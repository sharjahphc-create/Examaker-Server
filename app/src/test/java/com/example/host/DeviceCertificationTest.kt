package com.example.host

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.host.certification.DeviceCertificationBenchmark
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostReadinessScreen
import com.example.host.ui.HostUiState
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.certification.AcceptanceChecklistScenarioId
import com.exammaker.engine.certification.CertificationEvaluator
import com.exammaker.engine.certification.ScenarioStatus
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.HostReadinessEvaluator
import com.exammaker.engine.readiness.HostTelemetrySnapshot
import com.exammaker.engine.readiness.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeviceCertificationTest {
  @get:Rule
  val composeRule = createComposeRule()

  @Test
  fun isolatedSqliteWalFlashAndPbkdf2DiagnosticBenchmarkCleansUpTempFiles() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val result = DeviceCertificationBenchmark.runDiagnostic(
      context = context,
      transactionsPerMode = 15,
      pbkdf2SampleCount = 5,
      pbkdf2Iterations = 2_000,
    )

    assertEquals(15, result.sqliteWalSyncFullMs.sampleCount)
    assertEquals(15, result.sqliteWalSyncNormalMs.sampleCount)
    assertTrue(result.pbkdf2LoginBurst200Ms >= 0L)
    assertTrue(result.recommendation.contains("does not certify"))

    val leftover = context.cacheDir.listFiles()?.filter { it.name.startsWith("exammaker_cert_bench_") }.orEmpty()
    assertTrue("Expected zero leftover benchmark DB files, found: $leftover", leftover.isEmpty())
  }

  @Test
  fun readinessScreenRendersCertificationPanelOemGuideAndCyclesChecklist() {
    val report = HostReadinessEvaluator.evaluate(
      HostTelemetrySnapshot(
        batteryPercent = 88,
        isCharging = true,
        batteryTemperatureC = 33.5f,
        isPowerSaveMode = false,
        isIgnoringBatteryOptimizations = true,
        freeStorageBytes = 2_048L * 1024L * 1024L,
        thermalLevel = ThermalLevel.NONE,
        hasLocalLanAddress = true,
        isHotspotLikely = false,
        isDebugBuild = false,
        deviceIdentity = DeviceIdentity("Samsung", "Galaxy A54", "14", 34),
        capturedAtMs = 1_765_526_000_000L,
      ),
    )

    var checklist by mutableStateOf(CertificationEvaluator.defaultAcceptanceChecklist())
    var runClicked = 0
    var exportClicked = 0

    composeRule.setContent {
      ExamMakerHostTheme {
        HostReadinessScreen(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            examStatus = ExamStatus.NOT_STARTED,
            readinessReport = report,
            certificationChecklist = checklist,
          ),
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          onRunDiagnosticBenchmark = { runClicked++ },
          onCycleChecklistScenario = { id ->
            checklist = checklist.map { item ->
              if (item.scenarioId == id) item.copy(status = ScenarioStatus.PASSED) else item
            }
          },
          onExportCertificationReport = { exportClicked++ },
        )
      }
    }

    composeRule.waitForIdle()
    composeRule.onNodeWithTag("oem_guidance_card").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("OEM Background Guide: Samsung (One UI)").assertIsDisplayed()

    composeRule.onNodeWithTag("run_diagnostic_benchmark_button").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(1, runClicked)

    composeRule.onNodeWithTag("cert_checklist_progress_text").performScrollTo().assertTextContains("0/11 passed")
    composeRule.onNodeWithTag("cert_scenario_btn_${AcceptanceChecklistScenarioId.MULTI_HOUR_FGS.number}")
      .performScrollTo()
      .performClick()
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("cert_checklist_progress_text").performScrollTo().assertTextContains("1/11 passed")

    composeRule.onNodeWithTag("export_certification_report_button").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(1, exportClicked)
  }

  @Test
  fun diagnosticBenchmarkButtonIsDisabledDuringActiveExam() {
    val report = HostReadinessEvaluator.evaluate(
      HostTelemetrySnapshot(
        batteryPercent = 90,
        isCharging = true,
        batteryTemperatureC = 35.0f,
        isPowerSaveMode = false,
        isIgnoringBatteryOptimizations = true,
        freeStorageBytes = 1_500L * 1024L * 1024L,
        thermalLevel = ThermalLevel.NONE,
        hasLocalLanAddress = true,
        deviceIdentity = DeviceIdentity("Google", "Pixel 7", "15", 35),
        capturedAtMs = 1_765_526_000_000L,
      ),
    )

    composeRule.setContent {
      ExamMakerHostTheme {
        HostReadinessScreen(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            examStatus = ExamStatus.ACTIVE,
            readinessReport = report,
          ),
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
        )
      }
    }

    composeRule.waitForIdle()
    composeRule.onNodeWithTag("run_diagnostic_benchmark_button")
      .performScrollTo()
      .assertIsNotEnabled()
  }
}
