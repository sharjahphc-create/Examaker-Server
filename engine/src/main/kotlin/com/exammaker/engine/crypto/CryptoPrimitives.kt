package com.exammaker.engine.crypto

import com.exammaker.engine.model.AnswerPayload
import com.exammaker.engine.model.Receipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Sha256 {
  fun hashBytes(input: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(input)

  fun hashHex(input: ByteArray): String =
    hashBytes(input).toLowerHex()

  fun hashUtf8Hex(input: String): String =
    hashHex(input.toByteArray(Charsets.UTF_8))
}

fun ByteArray.toLowerHex(): String =
  joinToString(separator = "") { "%02x".format(it.toInt() and 0xFF) }

fun String.hexToBytes(): ByteArray {
  require(length % 2 == 0) { "Hex string must have even length" }
  return ByteArray(length / 2) { i ->
    substring(i * 2, i * 2 + 2).toInt(16).toByte()
  }
}

object Base32 {
  private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

  fun encode(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val out = StringBuilder((bytes.size * 8 + 4) / 5)
    var buffer = 0
    var bitsLeft = 0
    for (b in bytes) {
      buffer = (buffer shl 8) or (b.toInt() and 0xFF)
      bitsLeft += 8
      while (bitsLeft >= 5) {
        out.append(ALPHABET[(buffer shr (bitsLeft - 5)) and 0x1F])
        bitsLeft -= 5
      }
    }
    if (bitsLeft > 0) {
      out.append(ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
    }
    return out.toString()
  }
}

/**
 * Typed-address verification code (`DECISIONS.md` Q3, `api/openapi.yaml` x-test-vectors):
 * First 40 bits of SHA-256("exammaker-verify-v1" || joinCode || fpLowerHex), encoded as
 * 8 Base32 chars formatted as XXXX-XXXX.
 */
object VerificationCode {
  private const val PREFIX = "exammaker-verify-v1"

  fun compute(joinCode: String, fingerprintHex: String): String {
    val normalizedFp = fingerprintHex.trim().lowercase()
    require(normalizedFp.length == 64) { "SPKI SHA-256 fingerprint must be 64 hex chars" }
    val digest = Sha256.hashBytes("$PREFIX$joinCode$normalizedFp".toByteArray(Charsets.UTF_8))
    val first40Bits = digest.copyOfRange(0, 5)
    val base32 = Base32.encode(first40Bits)
    return "${base32.substring(0, 4)}-${base32.substring(4, 8)}"
  }
}

/**
 * Canonical JSON serialization for answers hash (`api/openapi.yaml` x-test-vectors.answersHash).
 */
object CanonicalJson {
  val wireJson: Json = Json {
    classDiscriminator = "type"
    encodeDefaults = false
    ignoreUnknownKeys = false
    explicitNulls = false
  }

  fun canonicalizePayload(payload: AnswerPayload): String {
    val element = wireJson.encodeToJsonElement(AnswerPayload.serializer(), payload)
    return canonicalizeElement(element)
  }

  fun canonicalizeElement(element: JsonElement): String =
    when (element) {
      is JsonObject -> {
        element.entries
          .sortedBy { it.key }
          .joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
            "${Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(k))}:${canonicalizeElement(v)}"
          }
      }
      is JsonArray -> {
        element.joinToString(prefix = "[", postfix = "]", separator = ",") {
          canonicalizeElement(it)
        }
      }
      is JsonPrimitive -> Json.encodeToString(JsonPrimitive.serializer(), element)
    }

  fun computeAnswersSha256Hex(acceptedAnswers: Map<String, AnswerPayload>): String {
    val sb = StringBuilder()
    acceptedAnswers.entries
      .filter { it.value.cleared != true }
      .sortedBy { it.key }
      .forEach { (questionId, payload) ->
        sb.append(questionId)
        sb.append('\t')
        sb.append(canonicalizePayload(payload))
        sb.append('\n')
      }
    return Sha256.hashUtf8Hex(sb.toString())
  }
}

/**
 * Ed25519 key pair and signer using BouncyCastle's actively maintained lightweight RFC 8032
 * implementation (`org.bouncycastle.crypto.signers.Ed25519Signer`).
 *
 * Uses lightweight classes directly without registering a global JCA security provider so it never
 * conflicts with Android's built-in provider and works identically on JVM 11+ and Android API 24+.
 */
class Ed25519KeyPair private constructor(
  private val privateKey: Ed25519PrivateKeyParameters,
  private val publicKey: Ed25519PublicKeyParameters,
) {
  fun seedBytesCopy(): ByteArray = privateKey.encoded

  fun publicKeyBytes(): ByteArray = publicKey.encoded

  fun publicKeyBase64Url(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(publicKeyBytes())

  fun signUtf8(message: String): String {
    val payload = message.toByteArray(Charsets.UTF_8)
    val signer = Ed25519Signer()
    signer.init(true, privateKey)
    signer.update(payload, 0, payload.size)
    val signature = signer.generateSignature()
    return Base64.getUrlEncoder().withoutPadding().encodeToString(signature)
  }

  companion object {
    fun fromSeed(seed32: ByteArray): Ed25519KeyPair {
      require(seed32.size == 32) { "Ed25519 seed must be exactly 32 bytes" }
      val priv = Ed25519PrivateKeyParameters(seed32, 0)
      val pub = priv.generatePublicKey()
      return Ed25519KeyPair(priv, pub)
    }

    fun generateRandom(secureRandom: SecureRandom = SecureRandom()): Ed25519KeyPair {
      val seed = ByteArray(32)
      secureRandom.nextBytes(seed)
      return try {
        fromSeed(seed)
      } finally {
        seed.fill(0)
      }
    }

    fun verifyUtf8(
      publicKeyBase64Url: String,
      message: String,
      signatureBase64Url: String,
    ): Boolean {
      return try {
        val pubBytes = Base64.getUrlDecoder().decode(publicKeyBase64Url)
        val sigBytes = Base64.getUrlDecoder().decode(signatureBase64Url)
        if (pubBytes.size != 32 || sigBytes.size != 64) return false
        val pubKey = Ed25519PublicKeyParameters(pubBytes, 0)
        val payload = message.toByteArray(Charsets.UTF_8)
        val verifier = Ed25519Signer()
        verifier.init(false, pubKey)
        verifier.update(payload, 0, payload.size)
        verifier.verifySignature(sigBytes)
      } catch (_: Exception) {
        false
      }
    }
  }
}

class ReceiptKeyException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Provides the persistent Ed25519 receipt signing key pair.
 *
 * Implementations MUST fail closed (throw [ReceiptKeyException]) whenever persisted key material
 * exists and cannot be loaded or decrypted, or when [allowCreate] is false and no key exists.
 */
interface ReceiptKeyProvider {
  fun getOrCreateKeyPair(allowCreate: Boolean = true): Ed25519KeyPair
}

/**
 * Simulated persistent blob storage for JVM tests (survives provider/engine restarts).
 */
class InMemoryKeyBlobStore(initialSeed: ByteArray? = null) {
  private var blob: ByteArray? = initialSeed?.copyOf()

  fun hasBlob(): Boolean = blob != null

  fun readBlob(): ByteArray? = blob?.copyOf()

  fun writeBlob(bytes: ByteArray) {
    blob = bytes.copyOf()
  }

  fun corruptForTest() {
    blob = byteArrayOf(0x01, 0x02, 0x03)
  }
}

/**
 * Pure-JVM in-memory [ReceiptKeyProvider] for engine unit tests and restart simulations.
 */
class InMemoryReceiptKeyProvider(
  private val storage: InMemoryKeyBlobStore = InMemoryKeyBlobStore(),
  private val secureRandom: SecureRandom = SecureRandom(),
) : ReceiptKeyProvider {
  constructor(initialSeed: ByteArray) : this(InMemoryKeyBlobStore(initialSeed))

  @Synchronized
  override fun getOrCreateKeyPair(allowCreate: Boolean): Ed25519KeyPair {
    val existing = storage.readBlob()
    if (existing != null) {
      if (existing.size != 32) {
        throw ReceiptKeyException("Stored receipt signing key is corrupt (expected 32 bytes, found ${existing.size}).")
      }
      return try {
        Ed25519KeyPair.fromSeed(existing)
      } catch (e: Exception) {
        throw ReceiptKeyException("Failed to decode stored receipt signing key.", e)
      } finally {
        existing.fill(0)
      }
    }
    if (!allowCreate) {
      throw ReceiptKeyException("No receipt signing key exists and key creation is disabled during an active exam.")
    }
    val fresh = Ed25519KeyPair.generateRandom(secureRandom)
    val seed = fresh.seedBytesCopy()
    try {
      storage.writeBlob(seed)
    } finally {
      seed.fill(0)
    }
    return fresh
  }
}

object ReceiptSigner {
  fun canonicalSignedString(
    receiptId: String,
    examId: String,
    studentId: String,
    submissionId: String,
    serverTimestampMs: Long,
    answersSha256Hex: String,
  ): String =
    listOf(
      Receipt.RECEIPT_VERSION,
      receiptId,
      examId,
      studentId,
      submissionId,
      serverTimestampMs.toString(),
      answersSha256Hex,
    ).joinToString(separator = "\n")

  fun canonicalSignedString(receipt: Receipt): String =
    canonicalSignedString(
      receiptId = receipt.receiptId,
      examId = receipt.examId,
      studentId = receipt.studentId,
      submissionId = receipt.submissionId,
      serverTimestampMs = receipt.serverTimestampMs,
      answersSha256Hex = receipt.answersSha256Hex,
    )

  fun signReceipt(
    keyPair: Ed25519KeyPair,
    receiptId: String,
    examId: String,
    studentId: String,
    submissionId: String,
    serverTimestampMs: Long,
    answersSha256Hex: String,
    serverFinalized: Boolean,
  ): Receipt {
    val payload = canonicalSignedString(
      receiptId = receiptId,
      examId = examId,
      studentId = studentId,
      submissionId = submissionId,
      serverTimestampMs = serverTimestampMs,
      answersSha256Hex = answersSha256Hex,
    )
    val signature = keyPair.signUtf8(payload)
    return Receipt(
      receiptVersion = Receipt.RECEIPT_VERSION,
      receiptId = receiptId,
      examId = examId,
      studentId = studentId,
      submissionId = submissionId,
      serverTimestampMs = serverTimestampMs,
      answersSha256Hex = answersSha256Hex,
      serverFinalized = serverFinalized,
      signatureAlgorithm = Receipt.SIGNATURE_ALGORITHM,
      signature = signature,
    )
  }

  fun verifyReceipt(receipt: Receipt, publicKeyBase64Url: String): Boolean {
    if (receipt.receiptVersion != Receipt.RECEIPT_VERSION) return false
    if (receipt.signatureAlgorithm != Receipt.SIGNATURE_ALGORITHM) return false
    val payload = canonicalSignedString(receipt)
    return Ed25519KeyPair.verifyUtf8(
      publicKeyBase64Url = publicKeyBase64Url,
      message = payload,
      signatureBase64Url = receipt.signature,
    )
  }
}

interface PinHasher {
  fun newSaltHex(): String
  fun hashPin(pin: String, saltHex: String): String
  fun verifyPin(pin: String, saltHex: String, expectedHashHex: String): Boolean
}

/**
 * Pure-JVM RFC 2898 PBKDF2-HMAC-SHA256 implemented over `javax.crypto.Mac("HmacSHA256")`.
 * Unlike `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")` (which requires Android API 26+),
 * `HmacSHA256` works identically on JVM 11+ and Android API 24+.
 *
 * Security hardening (`SEC-P2.2-01`, `SEC-P2.2-02`):
 * - Provides direct `ByteArray` key derivation ([deriveKeyBytes]) avoiding intermediate hex strings.
 * - Zeroizes encoded password bytes, salt copies, and intermediate HMAC buffers in `finally`.
 * - Supports explicit iteration overrides for seamless verification and upgrade of legacy hashes.
 */
class Pbkdf2HmacSha256PinHasher(
  val iterations: Int = DEFAULT_STUDENT_PIN_ITERATIONS,
  private val keyLengthBytes: Int = 32,
  private val secureRandom: SecureRandom = SecureRandom(),
) : PinHasher {
  init {
    require(iterations >= MIN_ITERATIONS) { "PIN hash iterations must be >= $MIN_ITERATIONS" }
  }

  override fun newSaltHex(): String {
    val salt = ByteArray(16)
    secureRandom.nextBytes(salt)
    return try {
      salt.toLowerHex()
    } finally {
      salt.fill(0)
    }
  }

  override fun hashPin(pin: String, saltHex: String): String =
    hashWithIterations(pin, saltHex, iterations)

  fun hashWithIterations(secret: String, saltHex: String, iterationsOverride: Int): String {
    val chars = secret.toCharArray()
    val saltBytes = saltHex.hexToBytes()
    val derived = try {
      deriveKeyBytes(
        password = chars,
        salt = saltBytes,
        iterations = iterationsOverride,
        dkLen = keyLengthBytes,
      )
    } finally {
      chars.fill('\u0000')
      saltBytes.fill(0)
    }
    return try {
      derived.toLowerHex()
    } finally {
      derived.fill(0)
    }
  }

  override fun verifyPin(pin: String, saltHex: String, expectedHashHex: String): Boolean =
    verifyWithIterations(pin, saltHex, expectedHashHex, iterations)

  fun verifyWithIterations(
    secret: String,
    saltHex: String,
    expectedHashHex: String,
    iterationsOverride: Int,
  ): Boolean {
    if (iterationsOverride < MIN_ITERATIONS || iterationsOverride > MAX_ITERATIONS) {
      return false
    }
    val expected = try {
      expectedHashHex.hexToBytes()
    } catch (_: IllegalArgumentException) {
      return false
    }
    val saltBytes = try {
      saltHex.hexToBytes()
    } catch (_: IllegalArgumentException) {
      expected.fill(0)
      return false
    }
    val chars = secret.toCharArray()
    var actual: ByteArray? = null
    return try {
      actual = deriveKeyBytes(
        password = chars,
        salt = saltBytes,
        iterations = iterationsOverride,
        dkLen = expected.size.coerceAtLeast(1),
      )
      MessageDigest.isEqual(actual, expected)
    } catch (_: IllegalArgumentException) {
      false
    } finally {
      chars.fill('\u0000')
      saltBytes.fill(0)
      expected.fill(0)
      actual?.fill(0)
    }
  }

  companion object {
    const val ALGORITHM_ID = "PBKDF2-HMAC-SHA256"
    const val MIN_ITERATIONS = 1_000
    const val MAX_ITERATIONS = 2_000_000
    const val DEFAULT_STUDENT_PIN_ITERATIONS = 20_000
    const val DEFAULT_ADMIN_PASSWORD_ITERATIONS = 210_000

    /**
     * Derives raw key bytes directly from [password] and [salt] using RFC 2898 PBKDF2-HMAC-SHA256
     * without allocating intermediate hex strings, wiping temporary secret buffers in `finally`.
     */
    fun deriveKeyBytes(
      password: CharArray,
      salt: ByteArray,
      iterations: Int,
      dkLen: Int = 32,
    ): ByteArray {
      require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
        "PBKDF2 iterations must be in $MIN_ITERATIONS..$MAX_ITERATIONS"
      }
      require(dkLen > 0) { "Derived key length must be > 0" }

      val byteBuffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password))
      val passwordBytes = ByteArray(byteBuffer.remaining())
      byteBuffer.get(passwordBytes)
      if (byteBuffer.hasArray()) {
        byteBuffer.array().fill(0)
      }

      val intBuf = ByteArray(4)
      var dk: ByteArray? = null
      var u: ByteArray? = null
      var t: ByteArray? = null

      return try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
        val hLen = mac.macLength
        val blockCount = (dkLen + hLen - 1) / hLen
        val fullDk = ByteArray(blockCount * hLen)
        dk = fullDk

        for (blockIndex in 1..blockCount) {
          intBuf[0] = (blockIndex ushr 24).toByte()
          intBuf[1] = (blockIndex ushr 16).toByte()
          intBuf[2] = (blockIndex ushr 8).toByte()
          intBuf[3] = blockIndex.toByte()

          mac.update(salt)
          mac.update(intBuf)
          val firstU = mac.doFinal()
          u = firstU
          val accT = firstU.copyOf()
          t = accT

          for (iter in 2..iterations) {
            val nextU = mac.doFinal(u)
            u?.fill(0)
            u = nextU
            for (i in accT.indices) {
              accT[i] = (accT[i].toInt() xor nextU[i].toInt()).toByte()
            }
          }
          System.arraycopy(accT, 0, fullDk, (blockIndex - 1) * hLen, hLen)
          u?.fill(0)
          accT.fill(0)
        }
        fullDk.copyOfRange(0, dkLen)
      } finally {
        passwordBytes.fill(0)
        intBuf.fill(0)
        u?.fill(0)
        t?.fill(0)
        dk?.fill(0)
      }
    }
  }
}

object TokenGenerator {
  fun generateRandomToken(secureRandom: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(32)
    secureRandom.nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  }

  fun hashTokenHex(rawToken: String): String = Sha256.hashUtf8Hex(rawToken)
}
