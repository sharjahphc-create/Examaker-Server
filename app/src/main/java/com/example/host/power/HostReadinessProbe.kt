package com.example.host.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import com.example.host.network.LocalNetworkMonitor
import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.HostReadinessEvaluator
import com.exammaker.engine.readiness.HostReadinessReport
import com.exammaker.engine.readiness.HostTelemetrySnapshot
import com.exammaker.engine.readiness.ThermalLevel

/**
 * Reads live Android battery, charging, thermal, storage, Battery Saver, Doze exemption, and LAN
 * telemetry and feeds it into the pure-JVM [HostReadinessEvaluator].
 */
object HostReadinessProbe {

  fun captureTelemetry(
    context: Context,
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    nowMs: Long = System.currentTimeMillis(),
  ): HostTelemetrySnapshot {
    val appCtx = context.applicationContext
    val batteryIntent = runCatching {
      appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()

    val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val batteryPercent = if (level >= 0 && scale > 0) {
      ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
    } else {
      null
    }

    val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
    val isCharging = if (batteryIntent != null) {
      plugged != 0 ||
        status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
    } else {
      null
    }

    val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
      ?: Int.MIN_VALUE
    val batteryTempC = if (tempTenths != Int.MIN_VALUE && tempTenths > -500 && tempTenths < 1500) {
      tempTenths / 10.0f
    } else {
      null
    }

    val powerManager = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val isPowerSaveMode = runCatching { powerManager?.isPowerSaveMode }.getOrNull()
    val isIgnoringBatteryOptimizations = runCatching {
      powerManager?.isIgnoringBatteryOptimizations(appCtx.packageName)
    }.getOrNull()

    val thermalLevel = readThermalLevel(powerManager)

    val freeStorageBytes = runCatching {
      StatFs(appCtx.filesDir.absolutePath).availableBytes
    }.getOrNull()

    val lanIp = LocalNetworkMonitor.resolveLocalLanIpv4Address(appCtx)
    val isHotspot = LocalNetworkMonitor.isLikelyHotspotHost(lanIp)

    val deviceIdentity = DeviceIdentity(
      manufacturer = Build.MANUFACTURER ?: "Unknown",
      model = Build.MODEL ?: "Android",
      androidRelease = Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
      sdkInt = Build.VERSION.SDK_INT,
    )

    return HostTelemetrySnapshot(
      batteryPercent = batteryPercent,
      isCharging = isCharging,
      batteryTemperatureC = batteryTempC,
      isPowerSaveMode = isPowerSaveMode,
      isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
      freeStorageBytes = freeStorageBytes,
      thermalLevel = thermalLevel,
      hasLocalLanAddress = lanIp != null,
      isHotspotLikely = isHotspot,
      isDebugBuild = isDebugBuild,
      deviceIdentity = deviceIdentity,
      capturedAtMs = nowMs,
    )
  }

  fun captureAndEvaluate(
    context: Context,
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    nowMs: Long = System.currentTimeMillis(),
  ): HostReadinessReport {
    val snapshot = captureTelemetry(context, isDebugBuild = isDebugBuild, nowMs = nowMs)
    return HostReadinessEvaluator.evaluate(snapshot)
  }

  internal fun readThermalLevel(powerManager: PowerManager?): ThermalLevel {
    if (powerManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      return ThermalLevel.UNKNOWN
    }
    return runCatching {
      mapAndroidThermalStatus(powerManager.currentThermalStatus)
    }.getOrDefault(ThermalLevel.UNKNOWN)
  }

  internal fun mapAndroidThermalStatus(status: Int): ThermalLevel = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.NONE
    PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
    PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
    PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
    PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
    PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalLevel.EMERGENCY
    PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.SHUTDOWN
    else -> ThermalLevel.UNKNOWN
  }

  /**
   * Registers live OS observers for battery changes, Battery Saver toggles, and (on API 29+)
   * thermal status changes so warnings appear promptly during an active exam.
   */
  fun observeLiveEnvironmentChanges(
    context: Context,
    onEnvironmentChanged: () -> Unit,
  ): AutoCloseable {
    val appCtx = context.applicationContext
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_BATTERY_CHANGED)
      addAction(Intent.ACTION_BATTERY_LOW)
      addAction(Intent.ACTION_POWER_CONNECTED)
      addAction(Intent.ACTION_POWER_DISCONNECTED)
      addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
    }
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(ctx: Context?, intent: Intent?) {
        onEnvironmentChanged()
      }
    }
    val receiverRegistered = runCatching {
      ContextCompat.registerReceiver(
        appCtx,
        receiver,
        filter,
        ContextCompat.RECEIVER_NOT_EXPORTED,
      )
      true
    }.getOrDefault(false)

    val powerManager = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val thermalListener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
      val listener = PowerManager.OnThermalStatusChangedListener { _ ->
        onEnvironmentChanged()
      }
      val added = runCatching {
        powerManager.addThermalStatusListener(listener)
        true
      }.getOrDefault(false)
      if (added) listener else null
    } else {
      null
    }

    return AutoCloseable {
      if (receiverRegistered) {
        runCatching { appCtx.unregisterReceiver(receiver) }
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        powerManager != null &&
        thermalListener is PowerManager.OnThermalStatusChangedListener
      ) {
        runCatching { powerManager.removeThermalStatusListener(thermalListener) }
      }
    }
  }

  /**
   * Builds a Play-Policy-compliant settings intent to guide the teacher to exclude ExamMaker Host
   * from battery optimization without declaring restricted REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.
   */
  fun createBatteryOptimizationSettingsIntent(context: Context): Intent {
    val batteryListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    if (batteryListIntent.resolveActivity(context.packageManager) != null) {
      return batteryListIntent
    }
    return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
      data = Uri.fromParts("package", context.packageName, null)
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
  }
}
