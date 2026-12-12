package com.exammaker.loadtest

import com.exammaker.engine.certification.NetworkTopology
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.certification.TestEnvironmentKind
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.system.exitProcess

/**
 * Command-line entry point for running external multi-device Wi-Fi certification tiers
 * (10 / 30 / 60 / 100 / 200 students) against a live ExamMaker Android Server Host.
 *
 * Example:
 *   ./gradlew :loadtest:run --args="--host 192.168.1.20 --port 8443 --join-code K7M2QX \
 *     --fp <64-hex-spki> --pk <base64url-ed25519> --admin-token-env EXAMMAKER_ADMIN_TOKEN \
 *     --clients 30 --topology DEDICATED_WIFI_ROUTER --env PHYSICAL_WIFI_FIELD_TEST \
 *     --manufacturer Google --model 'Pixel 7' --android 15 --sdk 35 --out-md report.md"
 */
fun main(args: Array<String>) {
  val parsed = parseArgs(args)
  if (parsed.containsKey("help") || parsed.isEmpty()) {
    printUsage()
    return
  }

  val host = parsed["host"] ?: failArg("--host is required")
  val port = parsed["port"]?.toIntOrNull() ?: 8443
  val joinCode = parsed["join-code"] ?: failArg("--join-code is required")
  val fp = parsed["fp"] ?: failArg("--fp (64-hex SPKI SHA-256) is required")
  val pk = parsed["pk"] ?: failArg("--pk (base64url Ed25519 public key) is required")
  val clients = parsed["clients"]?.toIntOrNull() ?: 10
  val answersPerStudent = parsed["answers"]?.toIntOrNull() ?: 3
  val concurrency = parsed["concurrency"]?.toIntOrNull() ?: 32
  val topology = parsed["topology"]?.let { NetworkTopology.valueOf(it) }
    ?: NetworkTopology.DEDICATED_WIFI_ROUTER
  val envKind = parsed["env"]?.let { TestEnvironmentKind.valueOf(it) }
    ?: TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST
  val adminToken = parsed["admin-token-env"]?.let { System.getenv(it) }
    ?: parsed["admin-token"]

  val device = SerializableDeviceIdentity(
    manufacturer = parsed["manufacturer"].orEmpty().ifBlank { "Unknown" },
    model = parsed["model"].orEmpty().ifBlank { "Unknown" },
    androidRelease = parsed["android"].orEmpty().ifBlank { "Unknown" },
    sdkInt = parsed["sdk"]?.toIntOrNull() ?: 0,
  )

  val config = LoadTestConfig(
    host = host,
    port = port,
    joinCode = joinCode,
    expectedSpkiSha256Hex = fp,
    receiptPublicKeyBase64Url = pk,
    clientCount = clients,
    answersPerStudent = answersPerStudent,
    maxConcurrency = concurrency,
    networkTopology = topology,
    environmentKind = envKind,
    deviceIdentity = device,
    adminToken = adminToken,
  )

  val result = runBlocking { ExamHostLoadRunner().run(config) }

  parsed["out-md"]?.let { path ->
    File(path).writeText(result.markdownReport, Charsets.UTF_8)
  }
  parsed["out-json"]?.let { path ->
    File(path).writeText(result.jsonReport, Charsets.UTF_8)
  }

  println(result.markdownReport)
  if (!result.runRecord.verdict.passedThresholds) {
    exitProcess(2)
  }
}

private fun parseArgs(args: Array<String>): Map<String, String> {
  val map = linkedMapOf<String, String>()
  var i = 0
  while (i < args.size) {
    val raw = args[i]
    if (raw == "--help" || raw == "-h") {
      map["help"] = "true"
      i++
    } else if (raw.startsWith("--")) {
      val key = raw.removePrefix("--")
      val value = if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
        i += 2
        args[i - 1]
      } else {
        i++
        "true"
      }
      map[key] = value
    } else {
      i++
    }
  }
  return map
}

private fun failArg(message: String): Nothing {
  System.err.println("Error: $message")
  printUsage()
  exitProcess(1)
}

private fun printUsage() {
  println(
    """
    ExamMaker Host S7 Load-Test CLI (TLS 1.2+ SPKI pinned)
    Required options:
      --host <ip>                Host LAN IP address (loopback is always marked non-certifying)
      --join-code <code>         Exam join code
      --fp <64-hex>              Server SPKI SHA-256 fingerprint
      --pk <base64url>           Ed25519 receipt verification public key
    Optional options:
      --port <int>               HTTPS port (default: 8443)
      --clients <int>            Tier client count: 10, 30, 60, 100, or 200 (default: 10)
      --answers <int>            Answers per student (default: 3)
      --concurrency <int>        Max concurrent workers (default: 32)
      --topology <enum>          DEDICATED_WIFI_ROUTER | WIRED_ETHERNET_AP | PHONE_HOTSPOT_SMALL_GROUP
      --env <enum>               PHYSICAL_WIFI_FIELD_TEST | LOCALHOST_SELF_BENCHMARK
      --admin-token-env <VAR>    Environment variable containing teacher admin token (preferred)
      --manufacturer <name>      Host device manufacturer for report
      --model <name>             Host device model for report
      --android <release>        Android version string (e.g. 15)
      --sdk <int>                Android API level (e.g. 35)
      --out-md <path>            Write Markdown certification report to path
      --out-json <path>          Write JSON certification run record to path
    """.trimIndent(),
  )
}
