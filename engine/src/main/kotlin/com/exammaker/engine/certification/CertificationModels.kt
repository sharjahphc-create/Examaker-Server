package com.exammaker.engine.certification

import com.exammaker.engine.readiness.DeviceIdentity
import com.exammaker.engine.readiness.ThermalLevel
import kotlinx.serialization.Serializable
import kotlin.math.ceil

@Serializable
enum class CertificationTier(val studentCount: Int, val label: String) {
  TIER_10(10, "10 students"),
  TIER_30(30, "30 students"),
  TIER_60(60, "60 students"),
  TIER_100(100, "100 students"),
  TIER_200(200, "200 students"),
}

@Serializable
enum class NetworkTopology(val label: String, val isSmallGroupOnly: Boolean = false) {
  DEDICATED_WIFI_ROUTER("Dedicated Wi-Fi router"),
  WIRED_ETHERNET_AP("Wired Ethernet + Wi-Fi AP"),
  PHONE_HOTSPOT_SMALL_GROUP("Phone Hotspot (Small-group only)", isSmallGroupOnly = true),
  LOOPBACK_NON_CERTIFYING("Loopback / Localhost (Non-certifying)", isSmallGroupOnly = true),
}

@Serializable
enum class TestEnvironmentKind(val certifiesCapacity: Boolean, val label: String) {
  PHYSICAL_WIFI_FIELD_TEST(true, "Physical multi-device Wi-Fi field test"),
  LOCALHOST_SELF_BENCHMARK(false, "Localhost / simulated benchmark (non-certifying)"),
}

@Serializable
data class LatencyPercentilesMs(
  val p50Ms: Double,
  val p95Ms: Double,
  val p99Ms: Double,
  val maxMs: Double,
  val sampleCount: Int,
) {
  companion object {
    fun empty(): LatencyPercentilesMs = LatencyPercentilesMs(0.0, 0.0, 0.0, 0.0, 0)

    fun fromSamples(samplesMs: List<Double>): LatencyPercentilesMs {
      if (samplesMs.isEmpty()) return empty()
      val sorted = samplesMs.filter { it.isFinite() && it >= 0.0 }.sorted()
      if (sorted.isEmpty()) return empty()
      return LatencyPercentilesMs(
        p50Ms = percentile(sorted, 0.50),
        p95Ms = percentile(sorted, 0.95),
        p99Ms = percentile(sorted, 0.99),
        maxMs = sorted.last(),
        sampleCount = sorted.size,
      )
    }

    private fun percentile(sorted: List<Double>, fraction: Double): Double {
      val rank = ceil(fraction * sorted.size).toInt().coerceIn(1, sorted.size)
      return sorted[rank - 1]
    }
  }
}

@Serializable
data class CertificationThresholds(
  val maxP95RequestLatencyMs: Double = 1000.0,
  val maxP99RequestLatencyMs: Double = 2500.0,
  val maxP99DbWriteLatencyMs: Double = 250.0,
  val maxP99TlsHandshakeLatencyMs: Double = 1500.0,
  val maxFailedRequests: Int = 0,
  val maxBatteryTempC: Float = 45.0f,
)

@Serializable
data class SerializableDeviceIdentity(
  val manufacturer: String,
  val model: String,
  val androidRelease: String,
  val sdkInt: Int,
) {
  fun toDeviceIdentity(): DeviceIdentity = DeviceIdentity(
    manufacturer = manufacturer,
    model = model,
    androidRelease = androidRelease,
    sdkInt = sdkInt,
  )

  fun displayLabel(): String = toDeviceIdentity().displayLabel()

  companion object {
    fun from(identity: DeviceIdentity): SerializableDeviceIdentity = SerializableDeviceIdentity(
      manufacturer = identity.manufacturer,
      model = identity.model,
      androidRelease = identity.androidRelease,
      sdkInt = identity.sdkInt,
    )
  }
}

/**
 * Full per-run metric payload matching handover Section 6 requirements.
 */
@Serializable
data class CertificationMetrics(
  val runId: String,
  val recordedAtMs: Long,
  val device: SerializableDeviceIdentity,
  val batteryPercentStart: Int?,
  val batteryPercentEnd: Int?,
  val isCharging: Boolean?,
  val batteryTemperatureMaxC: Float?,
  val thermalPeakLevel: String = ThermalLevel.UNKNOWN.name,
  val networkTopology: NetworkTopology,
  val environmentKind: TestEnvironmentKind,
  val clientCount: Int,
  val durationMs: Long,
  val peakHeapUsedMb: Double,
  val cpuTimeMs: Long? = null,
  val dbWriteLatencyMs: LatencyPercentilesMs,
  val requestLatencyMs: LatencyPercentilesMs,
  val tlsHandshakeLatencyMs: LatencyPercentilesMs,
  val loginBurstDurationMs: Long,
  val disconnectCount: Int = 0,
  val reconnectLatencyMs: LatencyPercentilesMs? = null,
  val failedRequestCount: Int,
  val answersAcknowledged: Int,
  val answersExpected: Int,
  val submissionsVerified: Int,
  val submissionsExpected: Int,
  val auditChainValid: Boolean,
  val secretLeakScanClean: Boolean,
  val failures: List<String> = emptyList(),
)

@Serializable
data class CertificationVerdict(
  val passedThresholds: Boolean,
  val eligibleForCapacityRegister: Boolean,
  val hotspotSmallGroupOnly: Boolean,
  val failureReasons: List<String>,
  val summary: String,
)

@Serializable
data class CertificationRunRecord(
  val metrics: CertificationMetrics,
  val verdict: CertificationVerdict,
)

@Serializable
enum class AcceptanceChecklistScenarioId(
  val number: Int,
  val title: String,
  val description: String,
) {
  MULTI_HOUR_FGS(
    1,
    "Multi-hour foreground service",
    "Run a multi-hour exam on oldest & newest supported Android versions without OS stopping the service.",
  ),
  RECENTS_LOCK_BATTERY_SAVER(
    2,
    "Swipe recents, screen lock & Battery Saver",
    "Swipe app from recents, lock screen, enable Battery Saver; verify behavior and warnings.",
  ),
  FORCE_STOP_RECOVERY(
    3,
    "Force-stop recovery during answer traffic",
    "Force-stop host mid-traffic, relaunch, confirm recovery with 0 lost acknowledged answers and intact audit chain.",
  ),
  WIFI_SWITCH_IP_CHANGE(
    4,
    "Wi-Fi switch / IP address change",
    "Change device IP or Wi-Fi; confirm teacher warning, refreshed QR code, and student reconnect.",
  ),
  CREDENTIAL_AND_PINNING_REFUSAL(
    5,
    "Route separation & SPKI pin refusal",
    "Confirm student tokens receive 403 on teacher routes and mismatched certificate fingerprint is refused.",
  ),
  LOW_BATTERY_AND_STORAGE(
    6,
    "Low battery & low storage warnings/blocks",
    "Verify readiness blocks unsafe start and warns clearly when conditions degrade mid-exam.",
  ),
  OVERHEATING_UNDER_LOAD(
    7,
    "Overheating under full load while charging",
    "Monitor sustained charger heat and thermal status under realistic exam load.",
  ),
  CLEAN_DEVICE_BACKUP_RESTORE(
    8,
    "Encrypted backup & clean-device restore",
    "Export encrypted backup to external storage/folder and restore onto a clean install with hash check.",
  ),
  TIERED_BURST_REAL_WIFI(
    9,
    "Tiered bursts on real classroom Wi-Fi",
    "Run login burst, answer bursts, and simultaneous submissions at 10 / 30 / 60 / 100 / 200 clients over real Wi-Fi.",
  ),
  HOTSPOT_SMALL_GROUP_SEPARATE(
    10,
    "Phone hotspot tested separately",
    "Test phone hotspot hosting separately and label capacity as small-group only.",
  ),
  ZERO_SECRET_LOG_BACKUP_AUDIT(
    11,
    "Zero-secret log, crash & backup audit",
    "Inspect logs, crash outputs, CSV exports, and backups to verify zero PINs, tokens, keys, or passphrases.",
  ),
}

@Serializable
enum class ScenarioStatus(val label: String) {
  NOT_RUN("Not tested"),
  PASSED("Passed"),
  FAILED("Failed"),
  BLOCKED("Blocked"),
}

@Serializable
data class AcceptanceScenarioResult(
  val scenarioId: AcceptanceChecklistScenarioId,
  val status: ScenarioStatus = ScenarioStatus.NOT_RUN,
  val notes: String = "",
  val recordedAtMs: Long? = null,
)

/**
 * Result of an on-device non-certifying SQLite WAL flash & PBKDF2 CPU diagnostic benchmark.
 */
@Serializable
data class OnDeviceDiagnosticBenchmark(
  val recordedAtMs: Long,
  val device: SerializableDeviceIdentity,
  val transactionsPerMode: Int,
  val sqliteWalSyncFullMs: LatencyPercentilesMs,
  val sqliteWalSyncNormalMs: LatencyPercentilesMs,
  val pbkdf2Iterations: Int,
  val pbkdf2LoginBurst200Ms: Long,
  val pbkdf2PerLoginMs: Double,
  val peakHeapUsedMb: Double,
  val batteryPercent: Int?,
  val isCharging: Boolean?,
  val batteryTempC: Float?,
  val recommendation: String,
)

@Serializable
data class OemBackgroundGuidance(
  val vendorGroup: String,
  val stepsSummary: String,
  val riskNote: String,
)
