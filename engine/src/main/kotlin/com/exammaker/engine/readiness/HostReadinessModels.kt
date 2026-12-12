package com.exammaker.engine.readiness

enum class ReadinessSeverity {
  PASS,
  WARN,
  BLOCK,
}

enum class ReadinessCheckId {
  BATTERY,
  THERMAL,
  STORAGE,
  BATTERY_SAVER,
  BATTERY_OPTIMIZATION,
  NETWORK,
}

enum class ThermalLevel {
  UNKNOWN,
  NONE,
  LIGHT,
  MODERATE,
  SEVERE,
  CRITICAL,
  EMERGENCY,
  SHUTDOWN,
}

data class HostReadinessThresholds(
  val minUnpluggedBatteryPct: Int = 15,
  val minPluggedBatteryPct: Int = 5,
  val recommendedPluggedBatteryPct: Int = 30,
  val minFreeStorageBytes: Long = 100L * 1024L * 1024L,
  val recommendedFreeStorageBytes: Long = 500L * 1024L * 1024L,
  val warnBatteryTempC: Float = 40.0f,
  val blockBatteryTempC: Float = 45.0f,
)

data class DeviceIdentity(
  val manufacturer: String,
  val model: String,
  val androidRelease: String,
  val sdkInt: Int,
) {
  fun displayLabel(): String {
    val cleanManufacturer = manufacturer.trim()
    val cleanModel = model.trim()
    val deviceName = when {
      cleanModel.isEmpty() && cleanManufacturer.isEmpty() -> "Unknown Android device"
      cleanModel.startsWith(cleanManufacturer, ignoreCase = true) -> cleanModel
      cleanManufacturer.isEmpty() -> cleanModel
      else -> "$cleanManufacturer $cleanModel"
    }
    return "$deviceName (Android $androidRelease, API $sdkInt)"
  }
}

data class HostTelemetrySnapshot(
  val batteryPercent: Int?,
  val isCharging: Boolean?,
  val batteryTemperatureC: Float?,
  val isPowerSaveMode: Boolean?,
  val isIgnoringBatteryOptimizations: Boolean?,
  val freeStorageBytes: Long?,
  val thermalLevel: ThermalLevel,
  val hasLocalLanAddress: Boolean,
  val isHotspotLikely: Boolean = false,
  val isDebugBuild: Boolean = false,
  val deviceIdentity: DeviceIdentity,
  val capturedAtMs: Long,
)

data class ReadinessCheckItem(
  val id: ReadinessCheckId,
  val title: String,
  val severity: ReadinessSeverity,
  val measuredValue: String,
  val summary: String,
  val recommendation: String?,
)

data class DeviceCapacityEntry(
  val manufacturer: String,
  val model: String,
  val minSdkInt: Int,
  val maxSdkInt: Int,
  val networkTopology: String,
  val validatedStudentCapacity: Int,
  val notes: String,
)

/**
 * Device capacity register (handover Section 8).
 *
 * Intentionally empty until physical acceptance tests pass on specific target hardware and real
 * Wi-Fi networks in Milestone S7. Never fabricate or extrapolate capacity from localhost/emulators.
 */
object DeviceCapacityRegister {
  val certifiedEntries: List<DeviceCapacityEntry> = emptyList()

  fun findMatch(
    device: DeviceIdentity,
    entries: List<DeviceCapacityEntry> = certifiedEntries,
  ): DeviceCapacityEntry? {
    return entries.firstOrNull { entry ->
      entry.manufacturer.equals(device.manufacturer.trim(), ignoreCase = true) &&
        entry.model.equals(device.model.trim(), ignoreCase = true) &&
        device.sdkInt in entry.minSdkInt..entry.maxSdkInt
    }
  }
}

data class HostReadinessReport(
  val overallSeverity: ReadinessSeverity,
  val canStartServer: Boolean,
  val blockingReasons: List<String>,
  val checks: List<ReadinessCheckItem>,
  val deviceIdentity: DeviceIdentity,
  val validatedCapacity: DeviceCapacityEntry?,
  val largeClassWarning: String,
  val careRecommendation: String,
  val capturedAtMs: Long,
) {
  val warningCount: Int get() = checks.count { it.severity == ReadinessSeverity.WARN }
  val blockCount: Int get() = checks.count { it.severity == ReadinessSeverity.BLOCK }
  val passCount: Int get() = checks.count { it.severity == ReadinessSeverity.PASS }
}
