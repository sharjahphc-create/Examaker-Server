package com.example.host

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.host.power.HostPowerLockManager
import com.example.host.power.HostReadinessProbe
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostDestination
import com.example.host.ui.HostUiState
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.HostReadinessEvaluator
import com.exammaker.engine.readiness.HostTelemetrySnapshot
import com.exammaker.engine.readiness.ReadinessCheckId
import com.exammaker.engine.readiness.ReadinessSeverity
import com.exammaker.engine.readiness.ThermalLevel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PowerAndReadinessTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `HostPowerLockManager holds CPU wake lock and Wi-Fi lock only while running and exam ACTIVE`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val lockManager = HostPowerLockManager(context)

    // Stopped + NOT_STARTED -> not held
    val s0 = lockManager.syncForState(serverRunning = false, examStatus = ExamStatus.NOT_STARTED)
    assertFalse(s0.wakeLockHeld)
    assertFalse(s0.wifiLockHeld)

    // Running + NOT_STARTED -> still released (locks are active-exam only)
    val s1 = lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.NOT_STARTED)
    assertFalse(s1.wakeLockHeld)
    assertFalse(s1.wifiLockHeld)

    // Running + ACTIVE -> both acquired
    val s2 = lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.ACTIVE)
    assertTrue(s2.wakeLockHeld)
    assertTrue(s2.wifiLockHeld)

    // Running + PAUSED -> both released
    val s3 = lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.PAUSED)
    assertFalse(s3.wakeLockHeld)
    assertFalse(s3.wifiLockHeld)

    // Resumed to ACTIVE -> both acquired again
    val s4 = lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.ACTIVE)
    assertTrue(s4.wakeLockHeld)
    assertTrue(s4.wifiLockHeld)

    // Exam ENDED or server stopped -> both released
    val s5 = lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.ENDED)
    assertFalse(s5.wakeLockHeld)
    assertFalse(s5.wifiLockHeld)

    lockManager.syncForState(serverRunning = true, examStatus = ExamStatus.ACTIVE)
    val s6 = lockManager.syncForState(serverRunning = false, examStatus = ExamStatus.ACTIVE)
    assertFalse(s6.wakeLockHeld)
    assertFalse(s6.wifiLockHeld)
  }

  @Test
  fun `HostReadinessProbe reads Android battery, power save, Doze, and thermal states`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val shadowPower = Shadows.shadowOf(powerManager)
    shadowPower.setIsPowerSaveMode(true)
    shadowPower.setIgnoringBatteryOptimizations(context.packageName, false)
    shadowPower.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)

    val batteryIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
      putExtra(BatteryManager.EXTRA_LEVEL, 10)
      putExtra(BatteryManager.EXTRA_SCALE, 100)
      putExtra(BatteryManager.EXTRA_PLUGGED, 0)
      putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
      putExtra(BatteryManager.EXTRA_TEMPERATURE, 465) // 46.5°C
    }
    @Suppress("DEPRECATION")
    context.sendStickyBroadcast(batteryIntent)

    val report = HostReadinessProbe.captureAndEvaluate(context, isDebugBuild = true)
    assertEquals(ReadinessSeverity.BLOCK, report.overallSeverity)
    assertFalse(report.canStartServer)
    assertEquals(
      ReadinessSeverity.BLOCK,
      report.checks.first { it.id == ReadinessCheckId.BATTERY }.severity,
    )
    assertEquals(
      ReadinessSeverity.BLOCK,
      report.checks.first { it.id == ReadinessCheckId.THERMAL }.severity,
    )
    assertEquals(
      ReadinessSeverity.WARN,
      report.checks.first { it.id == ReadinessCheckId.BATTERY_SAVER }.severity,
    )
    assertEquals(
      ReadinessSeverity.WARN,
      report.checks.first { it.id == ReadinessCheckId.BATTERY_OPTIMIZATION }.severity,
    )
  }

  @Test
  fun `manifest declares WAKE_LOCK and ACCESS_WIFI_STATE and omits restricted REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val manifestFile = listOf(
      File("src/main/AndroidManifest.xml"),
      File("app/src/main/AndroidManifest.xml"),
    ).first { it.exists() }
    val xml = manifestFile.readText()
    assertTrue(xml.contains("android.permission.WAKE_LOCK"))
    assertTrue(xml.contains("android.permission.ACCESS_WIFI_STATE"))
    assertFalse(
      "Must use ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS instead of restricted REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
      xml.contains("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"),
    )

    val intent = HostReadinessProbe.createBatteryOptimizationSettingsIntent(context)
    assertTrue(
      intent.action == Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS ||
        intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    )
  }

  @Test
  fun `HostAppShell blocks start on unsafe readiness and navigates to Readiness screen with battery guidance`() {
    val unsafeReport = HostReadinessEvaluator.evaluate(
      HostTelemetrySnapshot(
        batteryPercent = 9,
        isCharging = false,
        batteryTemperatureC = 46.2f,
        isPowerSaveMode = true,
        isIgnoringBatteryOptimizations = false,
        freeStorageBytes = 80L * 1024L * 1024L,
        thermalLevel = ThermalLevel.SEVERE,
        hasLocalLanAddress = true,
        isHotspotLikely = false,
        isDebugBuild = true,
        deviceIdentity = DeviceIdentity("Google", "Pixel 7", "15", 35),
        capturedAtMs = 1_765_526_000_000L,
      ),
    )

    var batterySettingsOpened = false
    var readinessRefreshed = false

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            address = "192.168.1.20",
            port = 8443,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.NOT_STARTED,
            readinessReport = unsafeReport,
            wakeLockHeld = false,
            wifiLockHeld = false,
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
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = { readinessRefreshed = true },
          onOpenBatterySettings = { batterySettingsOpened = true },
          initialDestination = HostDestination.HOST,
        )
      }
    }
    composeTestRule.waitForIdle()

    // On Host tab, readiness summary banner is visible and Start Server button is disabled
    composeTestRule.onNodeWithTag("host_readiness_summary_banner").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("server_toggle_button").performScrollTo().assertIsNotEnabled()
    composeTestRule.onNodeWithTag("readiness_start_blocked_hint").performScrollTo().assertIsDisplayed()

    // Switch to Readiness screen via bottom nav tab
    composeTestRule.onNodeWithTag("nav_tab_readiness").performClick()
    composeTestRule.waitForIdle()
    assertTrue(readinessRefreshed)

    composeTestRule.onNodeWithTag("readiness_verdict_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("large_class_capacity_card").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("Not yet certified on this device model (0 on-device acceptance tests recorded)")
      .performScrollTo()
      .assertIsDisplayed()
    composeTestRule.onNodeWithTag("device_care_callout").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("open_battery_settings_button").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    assertTrue(batterySettingsOpened)

    composeTestRule.onNodeWithTag("power_locks_card").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("cpu_wakelock_status_text").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("wifi_lock_status_text").performScrollTo().assertIsDisplayed()
  }
}
