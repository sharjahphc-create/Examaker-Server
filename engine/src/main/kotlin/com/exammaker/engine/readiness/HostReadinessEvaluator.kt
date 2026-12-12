package com.exammaker.engine.readiness

import com.exammaker.engine.model.ExamStatus

/**
 * Pure-JVM policy determining when CPU partial wake lock and Wi-Fi lock may be held.
 *
 * Handover Section 4.1: "Hold a CPU wake lock and a Wi-Fi lock only while an exam is active,
 * and release them afterwards."
 */
object PowerLockPolicy {
  fun shouldHoldActiveExamLocks(
    serverRunning: Boolean,
    examStatus: ExamStatus?,
  ): Boolean {
    return serverRunning && examStatus == ExamStatus.ACTIVE
  }
}

/**
 * Pure-JVM host readiness evaluator (handover Section 4.5).
 * Evaluates battery, thermal state, free storage, Battery Saver, Doze exemption, and LAN status,
 * classifying each check into PASS, WARN, or BLOCK.
 */
object HostReadinessEvaluator {
  const val LARGE_CLASS_WARNING =
    "An Android host may not support large classes. Use a validated Windows host for large rooms unless this exact device model has passed on-device certification."

  const val CARE_RECOMMENDATION =
    "Keep this device plugged into wall power, cool, and well ventilated (remove thick cases and avoid direct sun) for the full exam."

  fun evaluate(
    snapshot: HostTelemetrySnapshot,
    thresholds: HostReadinessThresholds = HostReadinessThresholds(),
    capacityEntries: List<DeviceCapacityEntry> = DeviceCapacityRegister.certifiedEntries,
  ): HostReadinessReport {
    val checks = listOf(
      evaluateBattery(snapshot, thresholds),
      evaluateThermal(snapshot, thresholds),
      evaluateStorage(snapshot, thresholds),
      evaluateBatterySaver(snapshot),
      evaluateBatteryOptimization(snapshot),
      evaluateNetwork(snapshot),
    )

    val blockingItems = checks.filter { it.severity == ReadinessSeverity.BLOCK }
    val overallSeverity = when {
      blockingItems.isNotEmpty() -> ReadinessSeverity.BLOCK
      checks.any { it.severity == ReadinessSeverity.WARN } -> ReadinessSeverity.WARN
      else -> ReadinessSeverity.PASS
    }

    val matchedCapacity = DeviceCapacityRegister.findMatch(snapshot.deviceIdentity, capacityEntries)

    return HostReadinessReport(
      overallSeverity = overallSeverity,
      canStartServer = overallSeverity != ReadinessSeverity.BLOCK,
      blockingReasons = blockingItems.map { "${it.title}: ${it.summary}" },
      checks = checks,
      deviceIdentity = snapshot.deviceIdentity,
      validatedCapacity = matchedCapacity,
      largeClassWarning = LARGE_CLASS_WARNING,
      careRecommendation = CARE_RECOMMENDATION,
      capturedAtMs = snapshot.capturedAtMs,
    )
  }

  private fun evaluateBattery(
    snapshot: HostTelemetrySnapshot,
    thresholds: HostReadinessThresholds,
  ): ReadinessCheckItem {
    val pct = snapshot.batteryPercent
    val charging = snapshot.isCharging
    if (pct == null || charging == null) {
      return ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Unavailable",
        summary = "Battery telemetry could not be read.",
        recommendation = "Plug the device into wall power before starting the exam.",
      )
    }

    val chargeText = if (charging) "Plugged in" else "On battery"
    val measured = "$pct% ($chargeText)"

    return when {
      !charging && pct < thresholds.minUnpluggedBatteryPct -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.BLOCK,
        measuredValue = measured,
        summary = "Battery is critically low ($pct%) and unplugged.",
        recommendation = "Connect to a wall charger before starting the exam server.",
      )

      charging && pct < thresholds.minPluggedBatteryPct -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.BLOCK,
        measuredValue = measured,
        summary = "Battery is below ${thresholds.minPluggedBatteryPct}% even while charging.",
        recommendation = "Allow the battery to charge above ${thresholds.minPluggedBatteryPct}% before hosting.",
      )

      !charging -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.WARN,
        measuredValue = measured,
        summary = "Device is running on battery power ($pct%).",
        recommendation = "Plug into wall power to avoid mid-exam power loss or OS throttling.",
      )

      pct < thresholds.recommendedPluggedBatteryPct -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.WARN,
        measuredValue = measured,
        summary = "Charging, but battery level is still low ($pct%).",
        recommendation = "Keep plugged into wall power throughout the exam.",
      )

      else -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY,
        title = "Battery & Power",
        severity = ReadinessSeverity.PASS,
        measuredValue = measured,
        summary = "Plugged into power with adequate charge.",
        recommendation = null,
      )
    }
  }

  private fun evaluateThermal(
    snapshot: HostTelemetrySnapshot,
    thresholds: HostReadinessThresholds,
  ): ReadinessCheckItem {
    val tempC = snapshot.batteryTemperatureC
    val tempSuffix = tempC?.let { " (${formatOneDecimal(it)}°C)" } ?: ""

    return when (snapshot.thermalLevel) {
      ThermalLevel.SEVERE,
      ThermalLevel.CRITICAL,
      ThermalLevel.EMERGENCY,
      ThermalLevel.SHUTDOWN,
      -> ReadinessCheckItem(
        id = ReadinessCheckId.THERMAL,
        title = "Thermal State",
        severity = ReadinessSeverity.BLOCK,
        measuredValue = "${snapshot.thermalLevel.name}$tempSuffix",
        summary = "Device is overheating (${snapshot.thermalLevel.name.lowercase()} thermal throttling).",
        recommendation = "Cool and ventilate the device before starting the server.",
      )

      ThermalLevel.MODERATE -> ReadinessCheckItem(
        id = ReadinessCheckId.THERMAL,
        title = "Thermal State",
        severity = ReadinessSeverity.WARN,
        measuredValue = "MODERATE$tempSuffix",
        summary = "Device temperature is elevated; sustained exam traffic may trigger throttling.",
        recommendation = "Remove thick cases, keep airflow clear, and avoid direct sunlight.",
      )

      ThermalLevel.NONE,
      ThermalLevel.LIGHT,
      -> {
        // Also respect battery temperature fallback if the battery itself is dangerously hot.
        when {
          tempC != null && tempC >= thresholds.blockBatteryTempC -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.BLOCK,
            measuredValue = "${snapshot.thermalLevel.name}$tempSuffix",
            summary = "Battery temperature (${formatOneDecimal(tempC)}°C) exceeds safe limit.",
            recommendation = "Cool the device before hosting an exam.",
          )

          tempC != null && tempC >= thresholds.warnBatteryTempC -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.WARN,
            measuredValue = "${snapshot.thermalLevel.name}$tempSuffix",
            summary = "Battery temperature (${formatOneDecimal(tempC)}°C) is warm.",
            recommendation = "Keep the device ventilated while plugged in.",
          )

          else -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.PASS,
            measuredValue = "${snapshot.thermalLevel.name}$tempSuffix",
            summary = "Thermal state is within normal operating range.",
            recommendation = null,
          )
        }
      }

      ThermalLevel.UNKNOWN -> {
        when {
          tempC != null && tempC >= thresholds.blockBatteryTempC -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.BLOCK,
            measuredValue = "${formatOneDecimal(tempC)}°C (battery sensor)",
            summary = "Battery temperature (${formatOneDecimal(tempC)}°C) exceeds safe limit.",
            recommendation = "Cool and ventilate the device before starting the server.",
          )

          tempC != null && tempC >= thresholds.warnBatteryTempC -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.WARN,
            measuredValue = "${formatOneDecimal(tempC)}°C (battery sensor)",
            summary = "Battery temperature (${formatOneDecimal(tempC)}°C) is elevated.",
            recommendation = "Keep the device cool and well ventilated.",
          )

          tempC != null -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.PASS,
            measuredValue = "${formatOneDecimal(tempC)}°C (battery sensor)",
            summary = "Battery temperature is normal (OS thermal status API unavailable on this Android version).",
            recommendation = null,
          )

          else -> ReadinessCheckItem(
            id = ReadinessCheckId.THERMAL,
            title = "Thermal State",
            severity = ReadinessSeverity.WARN,
            measuredValue = "Unavailable",
            summary = "Thermal status API is unavailable on this device.",
            recommendation = "Monitor device warmth manually and keep it ventilated.",
          )
        }
      }
    }
  }

  private fun evaluateStorage(
    snapshot: HostTelemetrySnapshot,
    thresholds: HostReadinessThresholds,
  ): ReadinessCheckItem {
    val freeBytes = snapshot.freeStorageBytes
    if (freeBytes == null || freeBytes < 0L) {
      return ReadinessCheckItem(
        id = ReadinessCheckId.STORAGE,
        title = "Free Internal Storage",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Unavailable",
        summary = "Unable to inspect available app-private storage.",
        recommendation = "Verify at least 500 MB of free internal storage before hosting.",
      )
    }

    val freeMb = freeBytes / (1024L * 1024L)
    val minMb = thresholds.minFreeStorageBytes / (1024L * 1024L)
    val recMb = thresholds.recommendedFreeStorageBytes / (1024L * 1024L)
    val measured = "$freeMb MB free"

    return when {
      freeBytes < thresholds.minFreeStorageBytes -> ReadinessCheckItem(
        id = ReadinessCheckId.STORAGE,
        title = "Free Internal Storage",
        severity = ReadinessSeverity.BLOCK,
        measuredValue = measured,
        summary = "Free storage ($freeMb MB) is below the $minMb MB minimum.",
        recommendation = "Free internal storage before hosting so SQLite WAL commits and audit logs cannot fail.",
      )

      freeBytes < thresholds.recommendedFreeStorageBytes -> ReadinessCheckItem(
        id = ReadinessCheckId.STORAGE,
        title = "Free Internal Storage",
        severity = ReadinessSeverity.WARN,
        measuredValue = measured,
        summary = "Free storage ($freeMb MB) is below the recommended $recMb MB.",
        recommendation = "Free additional space for SQLite WAL growth and encrypted backups.",
      )

      else -> ReadinessCheckItem(
        id = ReadinessCheckId.STORAGE,
        title = "Free Internal Storage",
        severity = ReadinessSeverity.PASS,
        measuredValue = measured,
        summary = "Sufficient app-private storage for exam persistence and audit logs.",
        recommendation = null,
      )
    }
  }

  private fun evaluateBatterySaver(snapshot: HostTelemetrySnapshot): ReadinessCheckItem {
    return when (snapshot.isPowerSaveMode) {
      true -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_SAVER,
        title = "Battery Saver",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Enabled",
        summary = "Android Battery Saver is ON and may throttle CPU or suspend background sockets.",
        recommendation = "Turn off Battery Saver before starting the exam.",
      )

      false -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_SAVER,
        title = "Battery Saver",
        severity = ReadinessSeverity.PASS,
        measuredValue = "Off",
        summary = "Battery Saver is disabled.",
        recommendation = null,
      )

      null -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_SAVER,
        title = "Battery Saver",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Unknown",
        summary = "Could not verify Battery Saver state.",
        recommendation = "Ensure Battery Saver is disabled in Android Settings.",
      )
    }
  }

  private fun evaluateBatteryOptimization(snapshot: HostTelemetrySnapshot): ReadinessCheckItem {
    return when (snapshot.isIgnoringBatteryOptimizations) {
      true -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_OPTIMIZATION,
        title = "Battery Optimization (Doze)",
        severity = ReadinessSeverity.PASS,
        measuredValue = "Unrestricted",
        summary = "Excluded from standard Android Doze battery optimization.",
        recommendation = "On Samsung, Xiaomi, OnePlus, or Huawei devices, also confirm vendor background limits are off.",
      )

      false -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_OPTIMIZATION,
        title = "Battery Optimization (Doze)",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Optimized",
        summary = "Android battery optimization is active and may restrict the server when the screen locks.",
        recommendation = "Open Battery Settings and set ExamMaker Host to Unrestricted / Don't optimize.",
      )

      null -> ReadinessCheckItem(
        id = ReadinessCheckId.BATTERY_OPTIMIZATION,
        title = "Battery Optimization (Doze)",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Unknown",
        summary = "Unable to check Doze optimization state.",
        recommendation = "Review app battery settings to prevent background throttling.",
      )
    }
  }

  private fun evaluateNetwork(snapshot: HostTelemetrySnapshot): ReadinessCheckItem {
    return when {
      !snapshot.hasLocalLanAddress && !snapshot.isDebugBuild -> ReadinessCheckItem(
        id = ReadinessCheckId.NETWORK,
        title = "Local Classroom Network",
        severity = ReadinessSeverity.BLOCK,
        measuredValue = "No Wi-Fi / Ethernet LAN IP",
        summary = "No active local Wi-Fi or Ethernet address detected.",
        recommendation = "Connect to the classroom Wi-Fi or Ethernet router before starting the server.",
      )

      !snapshot.hasLocalLanAddress && snapshot.isDebugBuild -> ReadinessCheckItem(
        id = ReadinessCheckId.NETWORK,
        title = "Local Classroom Network",
        severity = ReadinessSeverity.WARN,
        measuredValue = "No LAN IP (Debug fallback)",
        summary = "No local Wi-Fi/Ethernet IP detected (debug build allows loopback/wildcard fallback only).",
        recommendation = "Connect to classroom Wi-Fi for student devices to join.",
      )

      snapshot.isHotspotLikely -> ReadinessCheckItem(
        id = ReadinessCheckId.NETWORK,
        title = "Local Classroom Network",
        severity = ReadinessSeverity.WARN,
        measuredValue = "Phone Hotspot (Small-group only)",
        summary = "Device appears to be hosting via phone hotspot rather than a dedicated router.",
        recommendation = "Phone hotspot hosting has lower capacity and unpredictable addresses; use for small groups only.",
      )

      else -> ReadinessCheckItem(
        id = ReadinessCheckId.NETWORK,
        title = "Local Classroom Network",
        severity = ReadinessSeverity.PASS,
        measuredValue = "Local Wi-Fi / Ethernet ready",
        summary = "Active site-local IPv4 network interface detected.",
        recommendation = null,
      )
    }
  }

  private fun formatOneDecimal(value: Float): String {
    val tenths = kotlin.math.round(value * 10.0f).toInt()
    val whole = tenths / 10
    val frac = kotlin.math.abs(tenths % 10)
    return "$whole.$frac"
  }
}
