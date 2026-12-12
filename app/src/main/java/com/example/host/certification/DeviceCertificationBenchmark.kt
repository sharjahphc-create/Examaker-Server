package com.example.host.certification

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.host.power.HostReadinessProbe
import com.exammaker.engine.certification.LatencyPercentilesMs
import com.exammaker.engine.certification.OnDeviceDiagnosticBenchmark
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import java.io.File
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Runs an isolated, NON-CERTIFYING on-device storage & CPU diagnostic benchmark (Milestone S7).
 *
 * - Measures real flash write latency in SQLite WAL mode for both `PRAGMA synchronous = FULL`
 *   and `PRAGMA synchronous = NORMAL` using a throwaway database file inside `cacheDir` so the
 *   live `exammaker_host.db` is never touched.
 * - Measures PBKDF2-HMAC-SHA256 (`20,000` iterations) login hashing cost on the device CPU.
 * - Strictly non-certifying: never populates [com.exammaker.engine.readiness.DeviceCapacityRegister].
 */
object DeviceCertificationBenchmark {
  fun runDiagnostic(
    context: Context,
    transactionsPerMode: Int = 30,
    pbkdf2SampleCount: Int = 25,
    pbkdf2Iterations: Int = 20_000,
    nowMs: Long = System.currentTimeMillis(),
  ): OnDeviceDiagnosticBenchmark {
    require(transactionsPerMode > 0) { "transactionsPerMode must be > 0" }
    require(pbkdf2SampleCount > 0) { "pbkdf2SampleCount must be > 0" }

    val snapshot = HostReadinessProbe.captureTelemetry(context = context, nowMs = nowMs)
    val deviceIdentity = SerializableDeviceIdentity.from(snapshot.deviceIdentity)

    val tempDbFile = File(context.cacheDir, "exammaker_cert_bench_${UUID.randomUUID()}.db")
    val syncFullPercentiles: LatencyPercentilesMs
    val syncNormalPercentiles: LatencyPercentilesMs

    try {
      syncFullPercentiles = benchmarkSqliteWalSyncMode(
        dbFile = tempDbFile,
        syncMode = "FULL",
        transactions = transactionsPerMode,
      )
      syncNormalPercentiles = benchmarkSqliteWalSyncMode(
        dbFile = tempDbFile,
        syncMode = "NORMAL",
        transactions = transactionsPerMode,
      )
    } finally {
      deleteSqliteTempFiles(tempDbFile)
    }

    val hasher = Pbkdf2HmacSha256PinHasher(iterations = pbkdf2Iterations)
    val sampleSalt = "0123456789abcdef0123456789abcdef"
    val pbkdfStart = System.nanoTime()
    repeat(pbkdf2SampleCount) { idx ->
      hasher.hashPin("4829${idx % 100}", sampleSalt)
    }
    val pbkdfElapsedMs = ((System.nanoTime() - pbkdfStart) / 1_000_000.0).coerceAtLeast(0.1)
    val perLoginMs = pbkdfElapsedMs / pbkdf2SampleCount.toDouble()
    val projected200Ms = (perLoginMs * 200.0).roundToLong()

    val runtime = Runtime.getRuntime()
    val heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()).toDouble() / (1024.0 * 1024.0)

    val recommendation = buildRecommendation(
      syncFull = syncFullPercentiles,
      syncNormal = syncNormalPercentiles,
      projected200Ms = projected200Ms,
    )

    return OnDeviceDiagnosticBenchmark(
      recordedAtMs = nowMs,
      device = deviceIdentity,
      transactionsPerMode = transactionsPerMode,
      sqliteWalSyncFullMs = syncFullPercentiles,
      sqliteWalSyncNormalMs = syncNormalPercentiles,
      pbkdf2Iterations = pbkdf2Iterations,
      pbkdf2LoginBurst200Ms = projected200Ms,
      pbkdf2PerLoginMs = perLoginMs,
      peakHeapUsedMb = heapUsedMb,
      batteryPercent = snapshot.batteryPercent,
      isCharging = snapshot.isCharging,
      batteryTempC = snapshot.batteryTemperatureC,
      recommendation = recommendation,
    )
  }

  private fun benchmarkSqliteWalSyncMode(
    dbFile: File,
    syncMode: String,
    transactions: Int,
  ): LatencyPercentilesMs {
    require(syncMode == "FULL" || syncMode == "NORMAL")
    val samplesMs = ArrayList<Double>(transactions)
    val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
    try {
      db.rawQuery("PRAGMA journal_mode = WAL", null).use { it.moveToFirst() }
      db.execSQL("PRAGMA foreign_keys = ON")
      db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
      db.execSQL("PRAGMA synchronous = $syncMode")
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS bench_answer_events (
          event_id TEXT PRIMARY KEY NOT NULL,
          student_id TEXT NOT NULL,
          seq INTEGER NOT NULL,
          payload_json TEXT NOT NULL,
          recorded_at_ms INTEGER NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL("DELETE FROM bench_answer_events")

      val samplePayload =
        """{"type":"SINGLE_CHOICE","selected":"opt_b","meta":"diagnostic_wal_commit_payload_0123456789abcdef0123456789abcdef"}"""
      val stmt = db.compileStatement(
        "INSERT INTO bench_answer_events(event_id, student_id, seq, payload_json, recorded_at_ms) VALUES (?, ?, ?, ?, ?)",
      )
      try {
        for (i in 1..transactions) {
          val start = System.nanoTime()
          db.beginTransactionNonExclusive()
          try {
            stmt.clearBindings()
            stmt.bindString(1, "ev-$syncMode-$i")
            stmt.bindString(2, "S-%04d".format(i))
            stmt.bindLong(3, i.toLong())
            stmt.bindString(4, samplePayload)
            stmt.bindLong(5, System.currentTimeMillis())
            stmt.executeInsert()
            db.setTransactionSuccessful()
          } finally {
            db.endTransaction()
          }
          val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
          samplesMs.add(elapsedMs)
        }
      } finally {
        stmt.close()
      }
      db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
    } finally {
      db.close()
    }
    return LatencyPercentilesMs.fromSamples(samplesMs)
  }

  private fun deleteSqliteTempFiles(dbFile: File) {
    runCatching { dbFile.delete() }
    runCatching { File("${dbFile.path}-wal").delete() }
    runCatching { File("${dbFile.path}-shm").delete() }
    runCatching { File("${dbFile.path}-journal").delete() }
  }

  private fun buildRecommendation(
    syncFull: LatencyPercentilesMs,
    syncNormal: LatencyPercentilesMs,
    projected200Ms: Long,
  ): String {
    val flashNote = when {
      syncFull.p99Ms <= 50.0 ->
        "Flash storage handles PRAGMA synchronous=FULL cleanly (p99 <= 50 ms)."
      syncFull.p99Ms <= 200.0 ->
        "Flash commits under FULL are moderate (p99=${"%.1f".format(syncFull.p99Ms)} ms vs NORMAL p99=${"%.1f".format(syncNormal.p99Ms)} ms); verify under real Wi-Fi bursts."
      else ->
        "Slow flash detected under FULL (p99=${"%.1f".format(syncFull.p99Ms)} ms); expect lower classroom concurrency and test small tiers first."
    }
    val cpuNote = if (projected200Ms <= 6_000L) {
      "PBKDF2 200-login CPU burst looks comfortable (~${projected200Ms} ms)."
    } else {
      "PBKDF2 200-login CPU burst is heavy (~${projected200Ms} ms); stagger student logins or limit class size."
    }
    return "$flashNote $cpuNote Diagnostic only — does not certify student capacity."
  }
}
