package com.exammaker.engine

import com.exammaker.engine.certification.CertificationEvaluator
import com.exammaker.engine.certification.CertificationMetrics
import com.exammaker.engine.certification.CertificationReportExporter
import com.exammaker.engine.certification.CertificationThresholds
import com.exammaker.engine.certification.LatencyPercentilesMs
import com.exammaker.engine.certification.NetworkTopology
import com.exammaker.engine.certification.OemGuidanceCatalog
import com.exammaker.engine.certification.OnDeviceDiagnosticBenchmark
import com.exammaker.engine.certification.ScenarioStatus
import com.exammaker.engine.certification.SecretLeakScanner
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.certification.TestEnvironmentKind
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.hexToBytes
import com.exammaker.engine.readiness.DeviceCapacityRegister
import com.exammaker.engine.readiness.DeviceIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CertificationSuiteTest {
  @Test
  fun bouncyCastleEd25519SignVerifyAndTamperRejection() {
    val seed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60".hexToBytes()
    val keyPair = Ed25519KeyPair.fromSeed(seed)
    val pub = keyPair.publicKeyBase64Url()
    val sig = keyPair.signUtf8("exammaker-receipt-v1\nr1\ne1\ns1\nsub1\n1700000000000\nabcd")

    assertTrue(
      Ed25519KeyPair.verifyUtf8(
        publicKeyBase64Url = pub,
        message = "exammaker-receipt-v1\nr1\ne1\ns1\nsub1\n1700000000000\nabcd",
        signatureBase64Url = sig,
      ),
    )
    assertFalse(
      Ed25519KeyPair.verifyUtf8(
        publicKeyBase64Url = pub,
        message = "exammaker-receipt-v1\nr1\ne1\ns1\nsub1\n1700000000000\nabce",
        signatureBase64Url = sig,
      ),
    )
    assertFalse(
      Ed25519KeyPair.verifyUtf8(
        publicKeyBase64Url = "not-valid-base64-key",
        message = "msg",
        signatureBase64Url = sig,
      ),
    )
  }

  @Test
  fun latencyPercentilesComputeExactNearestRankValues() {
    val samples = (1..100).map { it.toDouble() }.shuffled()
    val p = LatencyPercentilesMs.fromSamples(samples)
    assertEquals(50.0, p.p50Ms, 0.001)
    assertEquals(95.0, p.p95Ms, 0.001)
    assertEquals(99.0, p.p99Ms, 0.001)
    assertEquals(100.0, p.maxMs, 0.001)
    assertEquals(100, p.sampleCount)
  }

  @Test
  fun localhostBenchmarkNeverCertifiesCapacityEvenWhenAllThresholdsPass() {
    val metrics = samplePassingMetrics(
      environmentKind = TestEnvironmentKind.LOCALHOST_SELF_BENCHMARK,
      networkTopology = NetworkTopology.LOOPBACK_NON_CERTIFYING,
      clientCount = 60,
    )
    val run = CertificationEvaluator.evaluate(metrics)

    assertTrue(run.verdict.passedThresholds)
    assertFalse(run.verdict.eligibleForCapacityRegister)
    assertNull(CertificationEvaluator.buildCertifiedEntryOrNull(run))
    assertTrue(run.verdict.summary.contains("cannot certify classroom capacity"))
  }

  @Test
  fun physicalWifiRunPassingAllThresholdsProducesRegisterEntry() {
    val metrics = samplePassingMetrics(
      environmentKind = TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST,
      networkTopology = NetworkTopology.DEDICATED_WIFI_ROUTER,
      clientCount = 30,
    )
    val run = CertificationEvaluator.evaluate(metrics)

    assertTrue(run.verdict.passedThresholds)
    assertTrue(run.verdict.eligibleForCapacityRegister)
    assertFalse(run.verdict.hotspotSmallGroupOnly)

    val entry = CertificationEvaluator.buildCertifiedEntryOrNull(run, "Router 5GHz dedicated")
    assertNotNull(entry)
    assertEquals(30, entry!!.validatedStudentCapacity)
    val matched = DeviceCapacityRegister.findMatch(
      device = DeviceIdentity("Google", "Pixel 7", "15", 35),
      entries = listOf(entry),
    )
    assertNotNull(matched)
    assertEquals(30, matched!!.validatedStudentCapacity)
  }

  @Test
  fun hotspotPhysicalRunIsAlwaysLabeledSmallGroupOnly() {
    val metrics = samplePassingMetrics(
      environmentKind = TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST,
      networkTopology = NetworkTopology.PHONE_HOTSPOT_SMALL_GROUP,
      clientCount = 10,
    )
    val run = CertificationEvaluator.evaluate(metrics)
    assertTrue(run.verdict.eligibleForCapacityRegister)
    assertTrue(run.verdict.hotspotSmallGroupOnly)
    val entry = CertificationEvaluator.buildCertifiedEntryOrNull(run)!!
    assertTrue(entry.notes.contains("Small-group hotspot only"))
  }

  @Test
  fun certificationFailsOnLostAnswerUnverifiedReceiptHeatOrSecretLeak() {
    val badMetrics = samplePassingMetrics(
      environmentKind = TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST,
      networkTopology = NetworkTopology.DEDICATED_WIFI_ROUTER,
      clientCount = 30,
    ).copy(
      failedRequestCount = 1,
      answersAcknowledged = 89,
      answersExpected = 90,
      submissionsVerified = 29,
      submissionsExpected = 30,
      auditChainValid = false,
      secretLeakScanClean = false,
      batteryTemperatureMaxC = 46.2f,
      dbWriteLatencyMs = LatencyPercentilesMs(10.0, 120.0, 310.0, 400.0, 90),
    )

    val run = CertificationEvaluator.evaluate(badMetrics, CertificationThresholds())
    assertFalse(run.verdict.passedThresholds)
    assertFalse(run.verdict.eligibleForCapacityRegister)
    assertNull(CertificationEvaluator.buildCertifiedEntryOrNull(run))
    assertTrue(run.verdict.failureReasons.size >= 6)
  }

  @Test
  fun secretLeakScannerDetectsExposedSecretsAndPassesCleanReports() {
    val cleanReport = CertificationReportExporter.toMarkdownReport(
      device = SerializableDeviceIdentity("Samsung", "SM-A546E", "14", 34),
      diagnosticBenchmark = OnDeviceDiagnosticBenchmark(
        recordedAtMs = 1_765_526_000_000L,
        device = SerializableDeviceIdentity("Samsung", "SM-A546E", "14", 34),
        transactionsPerMode = 30,
        sqliteWalSyncFullMs = LatencyPercentilesMs(8.5, 19.2, 24.0, 30.1, 30),
        sqliteWalSyncNormalMs = LatencyPercentilesMs(2.1, 5.4, 7.0, 9.2, 30),
        pbkdf2Iterations = 20_000,
        pbkdf2LoginBurst200Ms = 1850L,
        pbkdf2PerLoginMs = 9.25,
        peakHeapUsedMb = 42.5,
        batteryPercent = 84,
        isCharging = true,
        batteryTempC = 34.2f,
        recommendation = "Diagnostic only — does not certify student capacity.",
      ),
      loadRuns = emptyList(),
      checklist = CertificationEvaluator.defaultAcceptanceChecklist(),
    )

    assertTrue(cleanReport.contains("Samsung SM-A546E"))
    assertTrue(cleanReport.contains("*(not certified)*"))
    assertTrue(cleanReport.contains("NON-CERTIFYING"))
    assertEquals(11, CertificationEvaluator.defaultAcceptanceChecklist().size)
    assertTrue(CertificationEvaluator.defaultAcceptanceChecklist().all { it.status == ScenarioStatus.NOT_RUN })
    assertTrue(SecretLeakScanner.scan(listOf(cleanReport), listOf("839201", "admin_secret_token_xyz")).isEmpty())

    val leaky = listOf(
      "log line with student pin 839201",
      "Authorization: Bearer abcdef1234567890",
      "-----BEGIN PRIVATE KEY-----",
    )
    val findings = SecretLeakScanner.scan(leaky, listOf("839201"))
    assertEquals(3, findings.size)
  }

  @Test
  fun oemGuidanceCatalogCoversMajorAndroidVendors() {
    assertTrue(OemGuidanceCatalog.forManufacturer("Samsung").stepsSummary.contains("Never auto sleeping"))
    assertTrue(OemGuidanceCatalog.forManufacturer("Xiaomi").stepsSummary.contains("Autostart"))
    assertTrue(OemGuidanceCatalog.forManufacturer("OnePlus").stepsSummary.contains("Allow background activity"))
    assertTrue(OemGuidanceCatalog.forManufacturer("Huawei").stepsSummary.contains("App launch"))
    assertTrue(OemGuidanceCatalog.forManufacturer("Google").vendorGroup.contains("Pixel"))
    assertTrue(OemGuidanceCatalog.forManufacturer("Nokia").vendorGroup.contains("Nokia"))
  }

  private fun samplePassingMetrics(
    environmentKind: TestEnvironmentKind,
    networkTopology: NetworkTopology,
    clientCount: Int,
  ): CertificationMetrics = CertificationMetrics(
    runId = "run-1",
    recordedAtMs = 1_765_526_000_000L,
    device = SerializableDeviceIdentity("Google", "Pixel 7", "15", 35),
    batteryPercentStart = 95,
    batteryPercentEnd = 96,
    isCharging = true,
    batteryTemperatureMaxC = 37.5f,
    networkTopology = networkTopology,
    environmentKind = environmentKind,
    clientCount = clientCount,
    durationMs = 12_500L,
    peakHeapUsedMb = 64.0,
    dbWriteLatencyMs = LatencyPercentilesMs(4.0, 12.0, 22.0, 35.0, clientCount * 3),
    requestLatencyMs = LatencyPercentilesMs(18.0, 65.0, 110.0, 190.0, clientCount * 6),
    tlsHandshakeLatencyMs = LatencyPercentilesMs(14.0, 35.0, 52.0, 80.0, clientCount),
    loginBurstDurationMs = 1_450L,
    failedRequestCount = 0,
    answersAcknowledged = clientCount * 3,
    answersExpected = clientCount * 3,
    submissionsVerified = clientCount,
    submissionsExpected = clientCount,
    auditChainValid = true,
    secretLeakScanClean = true,
  )
}
