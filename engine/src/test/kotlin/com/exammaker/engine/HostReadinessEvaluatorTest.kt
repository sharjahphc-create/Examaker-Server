package com.exammaker.engine

import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.DeviceCapacityEntry
import com.exammaker.engine.readiness.DeviceCapacityRegister
import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.HostReadinessEvaluator
import com.exammaker.engine.readiness.HostTelemetrySnapshot
import com.exammaker.engine.readiness.PowerLockPolicy
import com.exammaker.engine.readiness.ReadinessCheckId
import com.exammaker.engine.readiness.ReadinessSeverity
import com.exammaker.engine.readiness.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostReadinessEvaluatorTest {

  private fun healthySnapshot() = HostTelemetrySnapshot(
    batteryPercent = 85,
    isCharging = true,
    batteryTemperatureC = 32.5f,
    isPowerSaveMode = false,
    isIgnoringBatteryOptimizations = true,
    freeStorageBytes = 2_000L * 1024L * 1024L,
    thermalLevel = ThermalLevel.NONE,
    hasLocalLanAddress = true,
    isHotspotLikely = false,
    isDebugBuild = false,
    deviceIdentity = DeviceIdentity("Google", "Pixel 7", "15", 35),
    capturedAtMs = 1_765_526_000_000L,
  )

  @Test
  fun `healthy plugged-in cool device passes all checks and allows server start`() {
    val report = HostReadinessEvaluator.evaluate(healthySnapshot())
    assertEquals(ReadinessSeverity.PASS, report.overallSeverity)
    assertTrue(report.canStartServer)
    assertEquals(0, report.warningCount)
    assertEquals(0, report.blockCount)
    assertEquals(6, report.passCount)
    assertTrue(report.largeClassWarning.contains("An Android host may not support large classes"))
    assertNull(report.validatedCapacity)
  }

  @Test
  fun `critical battery, critical storage, and severe overheating each block server start`() {
    val lowBattery = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(batteryPercent = 12, isCharging = false),
    )
    assertEquals(ReadinessSeverity.BLOCK, lowBattery.overallSeverity)
    assertFalse(lowBattery.canStartServer)
    assertEquals(
      ReadinessSeverity.BLOCK,
      lowBattery.checks.first { it.id == ReadinessCheckId.BATTERY }.severity,
    )

    val lowStorage = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(freeStorageBytes = 64L * 1024L * 1024L),
    )
    assertEquals(ReadinessSeverity.BLOCK, lowStorage.overallSeverity)
    assertFalse(lowStorage.canStartServer)
    assertEquals(
      ReadinessSeverity.BLOCK,
      lowStorage.checks.first { it.id == ReadinessCheckId.STORAGE }.severity,
    )

    val severeHeat = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(thermalLevel = ThermalLevel.SEVERE),
    )
    assertEquals(ReadinessSeverity.BLOCK, severeHeat.overallSeverity)
    assertFalse(severeHeat.canStartServer)
    assertEquals(
      ReadinessSeverity.BLOCK,
      severeHeat.checks.first { it.id == ReadinessCheckId.THERMAL }.severity,
    )
  }

  @Test
  fun `unplugged moderate battery, battery saver, Doze, moderate heat, and hotspot warn without blocking`() {
    val report = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(
        batteryPercent = 65,
        isCharging = false,
        isPowerSaveMode = true,
        isIgnoringBatteryOptimizations = false,
        freeStorageBytes = 250L * 1024L * 1024L,
        thermalLevel = ThermalLevel.MODERATE,
        isHotspotLikely = true,
      ),
    )
    assertEquals(ReadinessSeverity.WARN, report.overallSeverity)
    assertTrue(report.canStartServer)
    assertEquals(0, report.blockCount)
    assertEquals(6, report.warningCount)
    assertTrue(
      report.checks.first { it.id == ReadinessCheckId.NETWORK }.summary.contains("hotspot", ignoreCase = true),
    )
  }

  @Test
  fun `missing LAN address blocks in release build and warns in debug build`() {
    val releaseReport = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(hasLocalLanAddress = false, isDebugBuild = false),
    )
    assertEquals(ReadinessSeverity.BLOCK, releaseReport.overallSeverity)
    assertFalse(releaseReport.canStartServer)

    val debugReport = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(hasLocalLanAddress = false, isDebugBuild = true),
    )
    assertEquals(ReadinessSeverity.WARN, debugReport.overallSeverity)
    assertTrue(debugReport.canStartServer)
  }

  @Test
  fun `battery temperature fallback warns at 40C and blocks at 45C when OS thermal API is unavailable`() {
    val warmReport = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(thermalLevel = ThermalLevel.UNKNOWN, batteryTemperatureC = 41.2f),
    )
    assertEquals(
      ReadinessSeverity.WARN,
      warmReport.checks.first { it.id == ReadinessCheckId.THERMAL }.severity,
    )

    val hotReport = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(thermalLevel = ThermalLevel.UNKNOWN, batteryTemperatureC = 46.0f),
    )
    assertEquals(
      ReadinessSeverity.BLOCK,
      hotReport.checks.first { it.id == ReadinessCheckId.THERMAL }.severity,
    )
    assertFalse(hotReport.canStartServer)
  }

  @Test
  fun `default device capacity register is empty and lookup matches only certified device and SDK`() {
    assertTrue(DeviceCapacityRegister.certifiedEntries.isEmpty())

    val customEntries = listOf(
      DeviceCapacityEntry(
        manufacturer = "Google",
        model = "Pixel 7",
        minSdkInt = 33,
        maxSdkInt = 35,
        networkTopology = "Dedicated classroom Wi-Fi AP",
        validatedStudentCapacity = 60,
        notes = "Synthetic test entry",
      ),
    )
    val matched = HostReadinessEvaluator.evaluate(healthySnapshot(), capacityEntries = customEntries)
    assertNotNull(matched.validatedCapacity)
    assertEquals(60, matched.validatedCapacity?.validatedStudentCapacity)

    val wrongModel = HostReadinessEvaluator.evaluate(
      healthySnapshot().copy(deviceIdentity = DeviceIdentity("Samsung", "Galaxy A14", "14", 34)),
      capacityEntries = customEntries,
    )
    assertNull(wrongModel.validatedCapacity)
  }

  @Test
  fun `PowerLockPolicy holds locks strictly when server is running AND exam is ACTIVE`() {
    assertTrue(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = true, examStatus = ExamStatus.ACTIVE))
    assertFalse(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = false, examStatus = ExamStatus.ACTIVE))
    assertFalse(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = true, examStatus = ExamStatus.NOT_STARTED))
    assertFalse(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = true, examStatus = ExamStatus.PAUSED))
    assertFalse(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = true, examStatus = ExamStatus.ENDED))
    assertFalse(PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning = true, examStatus = null))
  }
}
