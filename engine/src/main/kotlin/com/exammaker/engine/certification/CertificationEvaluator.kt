package com.exammaker.engine.certification

import com.exammaker.engine.readiness.DeviceCapacityEntry

object CertificationEvaluator {
  const val NON_CERTIFYING_DISCLAIMER =
    "Localhost or simulated benchmark cannot certify classroom capacity. Run multi-device tests over real classroom Wi-Fi to populate the Device Capacity Register."

  fun evaluate(
    metrics: CertificationMetrics,
    thresholds: CertificationThresholds = CertificationThresholds(),
  ): CertificationRunRecord {
    val failures = mutableListOf<String>()
    failures.addAll(metrics.failures)

    if (metrics.clientCount <= 0) {
      failures += "Client count must be positive."
    }
    if (metrics.failedRequestCount > thresholds.maxFailedRequests) {
      failures += "Failed requests (${metrics.failedRequestCount}) exceeded limit (${thresholds.maxFailedRequests})."
    }
    if (metrics.answersAcknowledged != metrics.answersExpected) {
      failures += "Answer acknowledgements (${metrics.answersAcknowledged}/${metrics.answersExpected}) incomplete."
    }
    if (metrics.submissionsVerified != metrics.submissionsExpected) {
      failures += "Verified Ed25519 receipts (${metrics.submissionsVerified}/${metrics.submissionsExpected}) incomplete."
    }
    if (!metrics.auditChainValid) {
      failures += "Audit hash chain integrity verification failed."
    }
    if (!metrics.secretLeakScanClean) {
      failures += "Secret-leak audit detected exposed credential material."
    }
    if (metrics.requestLatencyMs.sampleCount > 0 &&
      metrics.requestLatencyMs.p95Ms > thresholds.maxP95RequestLatencyMs
    ) {
      failures += "Request p95 latency (${format1(metrics.requestLatencyMs.p95Ms)} ms) exceeded ${format1(thresholds.maxP95RequestLatencyMs)} ms."
    }
    if (metrics.requestLatencyMs.sampleCount > 0 &&
      metrics.requestLatencyMs.p99Ms > thresholds.maxP99RequestLatencyMs
    ) {
      failures += "Request p99 latency (${format1(metrics.requestLatencyMs.p99Ms)} ms) exceeded ${format1(thresholds.maxP99RequestLatencyMs)} ms."
    }
    if (metrics.dbWriteLatencyMs.sampleCount > 0 &&
      metrics.dbWriteLatencyMs.p99Ms > thresholds.maxP99DbWriteLatencyMs
    ) {
      failures += "Database write p99 latency (${format1(metrics.dbWriteLatencyMs.p99Ms)} ms) exceeded ${format1(thresholds.maxP99DbWriteLatencyMs)} ms."
    }
    if (metrics.tlsHandshakeLatencyMs.sampleCount > 0 &&
      metrics.tlsHandshakeLatencyMs.p99Ms > thresholds.maxP99TlsHandshakeLatencyMs
    ) {
      failures += "TLS handshake p99 latency (${format1(metrics.tlsHandshakeLatencyMs.p99Ms)} ms) exceeded ${format1(thresholds.maxP99TlsHandshakeLatencyMs)} ms."
    }
    val maxTemp = metrics.batteryTemperatureMaxC
    if (maxTemp != null && maxTemp >= thresholds.maxBatteryTempC) {
      failures += "Peak battery temperature (${format1(maxTemp.toDouble())}°C) reached unsafe threshold (${format1(thresholds.maxBatteryTempC.toDouble())}°C)."
    }

    val passedThresholds = failures.isEmpty()
    val isPhysicalWifi = metrics.environmentKind.certifiesCapacity &&
      metrics.networkTopology != NetworkTopology.LOOPBACK_NON_CERTIFYING
    val eligible = passedThresholds && isPhysicalWifi
    val hotspotOnly = metrics.networkTopology == NetworkTopology.PHONE_HOTSPOT_SMALL_GROUP

    val summary = when {
      eligible && hotspotOnly ->
        "PASSED physical hotspot acceptance for ${metrics.clientCount} students (Small-group hotspot only)."
      eligible ->
        "PASSED physical Wi-Fi certification for ${metrics.clientCount} students on ${metrics.networkTopology.label}."
      passedThresholds && !isPhysicalWifi ->
        "Thresholds met in non-certifying mode (${metrics.clientCount} simulated clients). $NON_CERTIFYING_DISCLAIMER"
      else ->
        "FAILED certification (${failures.size} issue(s)): ${failures.first()}"
    }

    val verdict = CertificationVerdict(
      passedThresholds = passedThresholds,
      eligibleForCapacityRegister = eligible,
      hotspotSmallGroupOnly = hotspotOnly,
      failureReasons = failures.distinct(),
      summary = summary,
    )
    return CertificationRunRecord(metrics = metrics, verdict = verdict)
  }

  /**
   * Builds a [DeviceCapacityEntry] ONLY when a run passed physical Wi-Fi certification.
   * Returns null for localhost/simulated runs or any failed run, enforcing Handover Section 7.
   */
  fun buildCertifiedEntryOrNull(
    run: CertificationRunRecord,
    extraNotes: String = "",
  ): DeviceCapacityEntry? {
    if (!run.verdict.eligibleForCapacityRegister) return null
    val m = run.metrics
    val topologyLabel = m.networkTopology.label
    val baseNote = buildString {
      if (run.verdict.hotspotSmallGroupOnly) {
        append("Small-group hotspot only. ")
      }
      append("p95=${format1(m.requestLatencyMs.p95Ms)}ms, p99=${format1(m.requestLatencyMs.p99Ms)}ms, ")
      append("dbWriteP99=${format1(m.dbWriteLatencyMs.p99Ms)}ms, ")
      append("receipts=${m.submissionsVerified}/${m.submissionsExpected}")
      if (extraNotes.isNotBlank()) {
        append(". ")
        append(extraNotes.trim())
      }
    }
    return DeviceCapacityEntry(
      manufacturer = m.device.manufacturer,
      model = m.device.model,
      minSdkInt = m.device.sdkInt,
      maxSdkInt = m.device.sdkInt,
      networkTopology = topologyLabel,
      validatedStudentCapacity = m.clientCount,
      notes = baseNote,
    )
  }

  fun defaultAcceptanceChecklist(): List<AcceptanceScenarioResult> =
    AcceptanceChecklistScenarioId.entries.map { AcceptanceScenarioResult(scenarioId = it) }

  private fun format1(v: Double): String = "%.1f".format(java.util.Locale.US, v)
}

/**
 * Scans logs, crash dumps, CSV exports, or backup payloads for leaked credentials (Scenario 11).
 */
object SecretLeakScanner {
  private val SENSITIVE_PATTERNS = listOf(
    Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
    Regex("(?i)authorization\\s*[:=]\\s*bearer\\s+[A-Za-z0-9_\\-.]{12,}"),
    Regex("(?i)\"(pinHashHex|pinSaltHex|tokenHashHex|adminPassword|rawToken)\"\\s*:\\s*\"[^\"]+\""),
  )

  fun scan(
    artifacts: List<String>,
    knownSecrets: Collection<String> = emptyList(),
  ): List<String> {
    val findings = mutableListOf<String>()
    val nonTrivialSecrets = knownSecrets
      .map { it.trim() }
      .filter { it.length >= 6 }
      .distinct()

    artifacts.forEachIndexed { idx, content ->
      for (secret in nonTrivialSecrets) {
        if (content.contains(secret)) {
          findings += "Artifact #$idx contains a literal secret value (length=${secret.length})."
        }
      }
      for (pattern in SENSITIVE_PATTERNS) {
        if (pattern.containsMatchIn(content)) {
          findings += "Artifact #$idx matched sensitive credential pattern (${pattern.pattern.take(32)}...)."
        }
      }
    }
    return findings
  }
}

/**
 * Manufacturer-specific background-execution & battery-killer guidance (Handover Section 4.5).
 */
object OemGuidanceCatalog {
  fun forManufacturer(manufacturer: String): OemBackgroundGuidance {
    val normalized = manufacturer.trim().lowercase(java.util.Locale.US)
    return when {
      normalized.contains("samsung") -> OemBackgroundGuidance(
        vendorGroup = "Samsung (One UI)",
        stepsSummary = "Settings -> Apps -> ExamMaker Host -> Battery -> Unrestricted; also open Device Care -> Battery -> Background usage limits -> Never auto sleeping apps -> add ExamMaker Host.",
        riskNote = "Samsung Adaptive Battery and Put Unused Apps to Sleep can pause background network sockets after ~15–30 minutes if not listed under Never Auto Sleeping Apps.",
      )
      normalized.contains("xiaomi") || normalized.contains("redmi") || normalized.contains("poco") -> OemBackgroundGuidance(
        vendorGroup = "Xiaomi / Redmi / POCO (MIUI / HyperOS)",
        stepsSummary = "Settings -> Apps -> Manage apps -> ExamMaker Host -> Battery saver -> No restrictions; enable Autostart; lock the app card in Recents.",
        riskNote = "MIUI/HyperOS aggressively kills foreground services when swiped from Recents unless Autostart and No Restrictions are both enabled.",
      )
      normalized.contains("oneplus") || normalized.contains("oppo") || normalized.contains("realme") -> OemBackgroundGuidance(
        vendorGroup = "OnePlus / OPPO / Realme (OxygenOS / ColorOS)",
        stepsSummary = "Settings -> Apps -> ExamMaker Host -> Battery usage -> Allow background activity + Allow foreground activity; disable Sleep Standby Optimization.",
        riskNote = "ColorOS/OxygenOS battery optimization may suspend idle Wi-Fi sockets during screen-off exams unless background activity is explicitly allowed.",
      )
      normalized.contains("huawei") || normalized.contains("honor") -> OemBackgroundGuidance(
        vendorGroup = "Huawei / Honor (EMUI / MagicOS)",
        stepsSummary = "Settings -> Battery -> App launch -> ExamMaker Host -> turn off Manage automatically and enable Auto-launch, Secondary launch, and Run in background.",
        riskNote = "EMUI/MagicOS automatic App Launch management terminates long-running local servers when the display turns off.",
      )
      normalized.contains("google") -> OemBackgroundGuidance(
        vendorGroup = "Google Pixel (Stock Android)",
        stepsSummary = "Settings -> Apps -> ExamMaker Host -> App battery usage -> Allow background usage -> Unrestricted; keep Battery Saver off.",
        riskNote = "Stock Android respects active foreground services and Doze exemptions reliably, though Adaptive Battery and Battery Saver can still throttle sockets.",
      )
      else -> OemBackgroundGuidance(
        vendorGroup = "Android (${manufacturer.ifBlank { "Generic OEM" }})",
        stepsSummary = "Open Battery Settings -> set ExamMaker Host to Unrestricted / Don't optimize, disable Battery Saver, and check vendor Power Manager settings.",
        riskNote = "Verify multi-hour screen-off operation on this exact model during field certification before hosting a live exam.",
      )
    }
  }
}
