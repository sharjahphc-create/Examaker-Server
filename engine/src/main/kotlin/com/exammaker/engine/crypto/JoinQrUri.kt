package com.exammaker.engine.crypto

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

data class JoinQrPayload(
  val version: Int = CURRENT_VERSION,
  val host: String,
  val port: Int,
  val code: String,
  val fingerprintHex: String,
  val receiptPublicKey: String,
) {
  companion object {
    const val CURRENT_VERSION = 1
  }
}

/**
 * Canonical student join QR URI defined in `DECISIONS.md` Q1:
 * `exammaker://join?v=1&host=192.168.1.20&port=8443&code=K7M2QX&fp=<64 hex>&pk=<base64url>`
 */
object JoinQrUri {
  private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$")

  fun build(
    host: String,
    port: Int,
    code: String,
    fingerprintHex: String,
    receiptPublicKey: String,
  ): String {
    val cleanHost = host.trim()
    val cleanCode = code.trim()
    val cleanFp = fingerprintHex.trim().lowercase()
    val cleanPk = receiptPublicKey.trim()

    require(cleanHost.isNotEmpty()) { "QR host must not be blank" }
    require(port in 1..65535) { "QR port must be between 1 and 65535" }
    require(cleanCode.isNotEmpty()) { "QR join code must not be blank" }
    require(HEX_64_REGEX.matches(cleanFp)) { "SPKI SHA-256 fingerprint must be 64 hex chars" }
    require(cleanPk.isNotEmpty()) { "Receipt public key must not be blank" }

    return "exammaker://join" +
      "?v=${JoinQrPayload.CURRENT_VERSION}" +
      "&host=${urlEncode(cleanHost)}" +
      "&port=$port" +
      "&code=${urlEncode(cleanCode)}" +
      "&fp=$cleanFp" +
      "&pk=${urlEncode(cleanPk)}"
  }

  fun parse(rawUri: String): JoinQrPayload {
    val parsed = try {
      URI(rawUri.trim())
    } catch (e: Exception) {
      throw IllegalArgumentException("Invalid join URI.", e)
    }
    require(parsed.scheme == "exammaker" && parsed.host == "join") {
      "Unsupported join QR scheme or host."
    }
    val params = parsed.rawQuery
      ?.split('&')
      ?.filter { it.isNotEmpty() }
      ?.associate { part ->
        val idx = part.indexOf('=')
        if (idx < 0) urlDecode(part) to "" else urlDecode(part.substring(0, idx)) to urlDecode(part.substring(idx + 1))
      }.orEmpty()

    val version = params["v"]?.toIntOrNull()
      ?: throw IllegalArgumentException("Missing QR format version.")
    if (version != JoinQrPayload.CURRENT_VERSION) {
      throw IllegalArgumentException("Please update ExamMaker before joining.")
    }

    val host = params["host"]?.trim().orEmpty()
    val port = params["port"]?.toIntOrNull() ?: -1
    val code = params["code"]?.trim().orEmpty()
    val fp = params["fp"]?.trim()?.lowercase().orEmpty()
    val pk = params["pk"]?.trim().orEmpty()

    require(host.isNotEmpty()) { "Missing QR host." }
    require(port in 1..65535) { "Invalid QR port." }
    require(code.isNotEmpty()) { "Missing QR join code." }
    require(HEX_64_REGEX.matches(fp)) { "Invalid certificate fingerprint in QR." }
    require(pk.isNotEmpty()) { "Missing receipt public key in QR." }

    return JoinQrPayload(
      version = version,
      host = host,
      port = port,
      code = code,
      fingerprintHex = fp,
      receiptPublicKey = pk,
    )
  }

  private fun urlEncode(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name())

  private fun urlDecode(value: String): String =
    URLDecoder.decode(value, Charsets.UTF_8.name())
}
