package com.exammaker.engine.certification

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Generates clean Markdown and JSON device certification evidence reports matching Handover
 * Sections 6 and 8, with zero secrets and explicit non-certifying disclaimers when applicable.
 */
object CertificationReportExporter {
  private val prettyJson = Json {
    prettyPrint = true
    encodeDefaults = true
  }

  fun toJson(run: CertificationRunRecord): String = prettyJson.encodeToString(run)

  fun toMarkdownReport(
    device: SerializableDeviceIdentity,
    diagnosticBenchmark: OnDeviceDiagnosticBenchmark? = null,
    loadRuns: List<CertificationRunRecord> = emptyList(),
    checklist: List<AcceptanceScenarioResult> = CertificationEvaluator.defaultAcceptanceChecklist(),
  ): String = buildString {
    val oemGuidance = OemGuidanceCatalog.forManufacturer(device.manufacturer)
    appendLine("# ExamMaker Android Server Host — Device Certification Report")
    appendLine()
    appendLine("- **Device:** ${device.displayLabel()}")
    appendLine("- **Manufacturer / Model:** ${device.manufacturer.ifBlank { "Unknown" }} / ${device.model.ifBlank { "Unknown" }}")
    appendLine("- **Android Version:** Android ${device.androidRelease} (API ${device.sdkInt})")
    appendLine("- **OEM Background Guidance (${oemGuidance.vendorGroup}):** ${oemGuidance.stepsSummary}")
    appendLine()

    val certifiedRun = loadRuns
      .filter { it.verdict.eligibleForCapacityRegister }
      .maxByOrNull { it.metrics.clientCount }

    appendLine("## Device and Capacity Register Entry (Handover Section 8)")
    appendLine()
    appendLine("| Device model | Android version | Network setup | Validated capacity | Notes |")
    appendLine("|---|---|---|---|---|")
    if (certifiedRun != null) {
      val entry = CertificationEvaluator.buildCertifiedEntryOrNull(certifiedRun)!!
      appendLine(
        "| ${sanitizeCell(device.displayLabel())} | Android ${sanitizeCell(device.androidRelease)} (API ${device.sdkInt}) | ${sanitizeCell(entry.networkTopology)} | ${entry.validatedStudentCapacity} | ${sanitizeCell(entry.notes)} |",
      )
    } else {
      appendLine(
        "| ${sanitizeCell(device.displayLabel())} | Android ${sanitizeCell(device.androidRelease)} (API ${device.sdkInt}) | *(not certified)* | *(not certified)* | No passing physical multi-device Wi-Fi acceptance run recorded yet. |",
      )
    }
    appendLine()

    if (diagnosticBenchmark != null) {
      appendLine("## On-Device Flash & CPU Diagnostic Benchmark (NON-CERTIFYING)")
      appendLine()
      appendLine("> **Important:** ${CertificationEvaluator.NON_CERTIFYING_DISCLAIMER}")
      appendLine()
      appendLine("| Metric | Measured Value |")
      appendLine("|---|---|")
      appendLine("| SQLite WAL (`PRAGMA synchronous = FULL`, ${diagnosticBenchmark.transactionsPerMode} tx) | p50=${fmt(diagnosticBenchmark.sqliteWalSyncFullMs.p50Ms)} ms, p95=${fmt(diagnosticBenchmark.sqliteWalSyncFullMs.p95Ms)} ms, p99=${fmt(diagnosticBenchmark.sqliteWalSyncFullMs.p99Ms)} ms, max=${fmt(diagnosticBenchmark.sqliteWalSyncFullMs.maxMs)} ms |")
      appendLine("| SQLite WAL (`PRAGMA synchronous = NORMAL`, ${diagnosticBenchmark.transactionsPerMode} tx) | p50=${fmt(diagnosticBenchmark.sqliteWalSyncNormalMs.p50Ms)} ms, p95=${fmt(diagnosticBenchmark.sqliteWalSyncNormalMs.p95Ms)} ms, p99=${fmt(diagnosticBenchmark.sqliteWalSyncNormalMs.p99Ms)} ms, max=${fmt(diagnosticBenchmark.sqliteWalSyncNormalMs.maxMs)} ms |")
      appendLine("| PBKDF2-HMAC-SHA256 (${diagnosticBenchmark.pbkdf2Iterations} iters, 200-student burst) | ${diagnosticBenchmark.pbkdf2LoginBurst200Ms} ms total (${fmt(diagnosticBenchmark.pbkdf2PerLoginMs)} ms/login) |")
      appendLine("| Peak JVM Heap Used | ${fmt(diagnosticBenchmark.peakHeapUsedMb)} MB |")
      appendLine("| Battery / Charging / Temp | ${diagnosticBenchmark.batteryPercent?.let { "$it%" } ?: "n/a"} / ${diagnosticBenchmark.isCharging?.let { if (it) "Charging" else "Unplugged" } ?: "n/a"} / ${diagnosticBenchmark.batteryTempC?.let { "${fmt(it.toDouble())}°C" } ?: "n/a"} |")
      appendLine("| Assessment | ${sanitizeCell(diagnosticBenchmark.recommendation)} |")
      appendLine()
    }

    appendLine("## Tiered Load-Test Runs (Handover Section 6)")
    appendLine()
    if (loadRuns.isEmpty()) {
      appendLine("_No tiered multi-device load-test runs have been recorded yet. Run the `:loadtest` CLI tool from a laptop over real classroom Wi-Fi for tiers 10, 30, 60, 100, and 200._")
      appendLine()
    } else {
      loadRuns.forEach { run ->
        val m = run.metrics
        val v = run.verdict
        val certTag = if (v.eligibleForCapacityRegister) "CERTIFYING" else "NON-CERTIFYING"
        appendLine("### Run `${m.runId}` — ${m.clientCount} students (${m.networkTopology.label}) [$certTag]")
        appendLine("- **Verdict:** ${v.summary}")
        appendLine("- **Environment:** ${m.environmentKind.label}")
        appendLine("- **Duration:** ${m.durationMs} ms | **Peak Heap:** ${fmt(m.peakHeapUsedMb)} MB | **Login Burst:** ${m.loginBurstDurationMs} ms")
        appendLine("- **Request Latency:** p50=${fmt(m.requestLatencyMs.p50Ms)} ms, p95=${fmt(m.requestLatencyMs.p95Ms)} ms, p99=${fmt(m.requestLatencyMs.p99Ms)} ms, max=${fmt(m.requestLatencyMs.maxMs)} ms (n=${m.requestLatencyMs.sampleCount})")
        appendLine("- **TLS Handshake:** p50=${fmt(m.tlsHandshakeLatencyMs.p50Ms)} ms, p95=${fmt(m.tlsHandshakeLatencyMs.p95Ms)} ms, p99=${fmt(m.tlsHandshakeLatencyMs.p99Ms)} ms")
        appendLine("- **DB Write Latency:** p50=${fmt(m.dbWriteLatencyMs.p50Ms)} ms, p95=${fmt(m.dbWriteLatencyMs.p95Ms)} ms, p99=${fmt(m.dbWriteLatencyMs.p99Ms)} ms")
        appendLine("- **Reliability:** failed=${m.failedRequestCount}, disconnects=${m.disconnectCount}, answersAcked=${m.answersAcknowledged}/${m.answersExpected}, receiptsVerified=${m.submissionsVerified}/${m.submissionsExpected}")
        appendLine("- **Integrity & Security:** auditChainValid=${m.auditChainValid}, secretLeakScanClean=${m.secretLeakScanClean}")
        if (v.failureReasons.isNotEmpty()) {
          appendLine("- **Failures:** ${v.failureReasons.joinToString("; ")}")
        }
        appendLine()
      }
    }

    appendLine("## Field Acceptance Checklist (Handover Section 6, Scenarios 1–11)")
    appendLine()
    appendLine("| # | Scenario | Status | Notes |")
    appendLine("|---|---|---|---|")
    checklist.sortedBy { it.scenarioId.number }.forEach { item ->
      appendLine(
        "| ${item.scenarioId.number} | ${sanitizeCell(item.scenarioId.title)} | ${item.status.label} | ${sanitizeCell(item.notes.ifBlank { "—" })} |",
      )
    }
  }

  private fun sanitizeCell(value: String): String =
    value.replace("|", "\\|").replace("\n", " ").replace("\r", " ").trim()

  private fun fmt(v: Double): String = "%.1f".format(Locale.US, v)
}
