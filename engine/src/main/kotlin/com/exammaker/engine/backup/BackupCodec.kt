package com.exammaker.engine.backup

import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.Sha256
import com.exammaker.engine.crypto.hexToBytes
import com.exammaker.engine.crypto.toLowerHex
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM authenticated encryption codec for ExamMaker backups.
 *
 * Security design:
 * - Key derivation: PBKDF2-HMAC-SHA256 with random 16-byte salt (default 100,000 iterations).
 * - Encryption: AES-256-GCM with random 12-byte IV and AAD binding format/KDF/iterations/salt/IV.
 * - Integrity: both GCM authentication tag + outer ciphertext SHA-256 + inner canonical payload SHA-256.
 * - Fail-closed: wrong passphrase, modified header, modified ciphertext, or payload hash mismatch
 *   all throw [BackupCryptoException].
 * - Zero secrets: caller supplies scrubbed [BackupBundlePayload] (no PINs, tokens, or private keys).
 */
object BackupCodec {
  const val MIN_PASSPHRASE_LENGTH = 8
  const val DEFAULT_KDF_ITERATIONS = 100_000
  const val MAX_BACKUP_BYTES = 64 * 1024 * 1024 // 64 MB defensive upper bound

  private const val SALT_BYTES = 16
  private const val IV_BYTES = 12
  private const val GCM_TAG_BITS = 128

  fun encrypt(
    payload: BackupBundlePayload,
    passphrase: String,
    kdfIterations: Int = DEFAULT_KDF_ITERATIONS,
    secureRandom: SecureRandom = SecureRandom(),
  ): Pair<ByteArray, String> {
    val chars = passphrase.toCharArray()
    return try {
      encrypt(payload, chars, kdfIterations, secureRandom)
    } finally {
      chars.fill('\u0000')
    }
  }

  fun encrypt(
    payload: BackupBundlePayload,
    passphrase: CharArray,
    kdfIterations: Int = DEFAULT_KDF_ITERATIONS,
    secureRandom: SecureRandom = SecureRandom(),
  ): Pair<ByteArray, String> {
    if (passphrase.size < MIN_PASSPHRASE_LENGTH) {
      throw BackupCryptoException("Backup passphrase must be at least $MIN_PASSPHRASE_LENGTH characters.")
    }
    require(kdfIterations >= 1_000) { "kdfIterations must be at least 1,000" }

    val canonicalPayloadJson = CanonicalJson.wireJson.encodeToString(BackupBundlePayload.serializer(), payload)
    val payloadSha256Hex = Sha256.hashUtf8Hex(canonicalPayloadJson)
    val signedContainer = BackupSignedContainer(
      payloadSha256Hex = payloadSha256Hex,
      payload = payload,
    )
    val plaintextBytes = CanonicalJson.wireJson
      .encodeToString(BackupSignedContainer.serializer(), signedContainer)
      .toByteArray(Charsets.UTF_8)

    val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
    val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
    val saltHex = salt.toLowerHex()
    val ivHex = iv.toLowerHex()
    val aad = buildAad(BackupEnvelope.BACKUP_FORMAT_V1, "PBKDF2WithHmacSHA256", kdfIterations, saltHex, ivHex)

    val derivedKey = deriveAesKeyBytes(passphrase, salt, kdfIterations)
    val ciphertext = try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derivedKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
      cipher.updateAAD(aad)
      cipher.doFinal(plaintextBytes)
    } catch (e: GeneralSecurityException) {
      throw BackupCryptoException("Failed to encrypt backup payload.", e)
    } finally {
      derivedKey.fill(0)
      plaintextBytes.fill(0)
    }

    val envelope = BackupEnvelope(
      format = BackupEnvelope.BACKUP_FORMAT_V1,
      kdf = "PBKDF2WithHmacSHA256",
      kdfIterations = kdfIterations,
      saltHex = saltHex,
      ivHex = ivHex,
      cipher = "AES/GCM/NoPadding",
      ciphertextBase64 = Base64.getEncoder().encodeToString(ciphertext),
      ciphertextSha256Hex = Sha256.hashHex(ciphertext),
    )
    val encodedEnvelope = CanonicalJson.wireJson
      .encodeToString(BackupEnvelope.serializer(), envelope)
      .toByteArray(Charsets.UTF_8)
    return encodedEnvelope to payloadSha256Hex
  }

  fun decryptAndVerify(
    encryptedBytes: ByteArray,
    passphrase: String,
  ): Pair<BackupBundlePayload, String> {
    val chars = passphrase.toCharArray()
    return try {
      decryptAndVerify(encryptedBytes, chars)
    } finally {
      chars.fill('\u0000')
    }
  }

  fun decryptAndVerify(
    encryptedBytes: ByteArray,
    passphrase: CharArray,
  ): Pair<BackupBundlePayload, String> {
    if (encryptedBytes.isEmpty()) {
      throw BackupCryptoException("Backup file is empty.")
    }
    if (encryptedBytes.size > MAX_BACKUP_BYTES) {
      throw BackupCryptoException("Backup file exceeds maximum supported size.")
    }
    if (passphrase.isEmpty()) {
      throw BackupCryptoException("Passphrase is required to decrypt backup.")
    }

    val envelope = try {
      CanonicalJson.wireJson.decodeFromString(
        BackupEnvelope.serializer(),
        encryptedBytes.toString(Charsets.UTF_8),
      )
    } catch (e: Exception) {
      throw BackupCryptoException("Backup file is malformed or unsupported.", e)
    }

    if (envelope.format != BackupEnvelope.BACKUP_FORMAT_V1) {
      throw BackupCryptoException("Unsupported backup format: ${envelope.format}")
    }
    if (envelope.kdf != "PBKDF2WithHmacSHA256" || envelope.cipher != "AES/GCM/NoPadding") {
      throw BackupCryptoException("Unsupported backup encryption parameters.")
    }
    if (envelope.kdfIterations < 1_000 || envelope.kdfIterations > 2_000_000) {
      throw BackupCryptoException("Invalid backup KDF iteration count.")
    }

    val salt = try {
      envelope.saltHex.hexToBytes()
    } catch (e: Exception) {
      throw BackupCryptoException("Corrupted backup salt.", e)
    }
    val iv = try {
      envelope.ivHex.hexToBytes()
    } catch (e: Exception) {
      throw BackupCryptoException("Corrupted backup IV.", e)
    }
    if (salt.size != SALT_BYTES || iv.size != IV_BYTES) {
      throw BackupCryptoException("Invalid backup cryptographic parameter lengths.")
    }

    val ciphertext = try {
      Base64.getDecoder().decode(envelope.ciphertextBase64)
    } catch (e: Exception) {
      throw BackupCryptoException("Corrupted backup ciphertext encoding.", e)
    }
    val actualCiphertextHash = Sha256.hashHex(ciphertext)
    if (!MessageDigest.isEqual(
        actualCiphertextHash.toByteArray(Charsets.UTF_8),
        envelope.ciphertextSha256Hex.lowercase().toByteArray(Charsets.UTF_8),
      )
    ) {
      throw BackupCryptoException("Backup file integrity check failed (ciphertext modified or truncated).")
    }

    val aad = buildAad(envelope.format, envelope.kdf, envelope.kdfIterations, envelope.saltHex, envelope.ivHex)
    val derivedKey = deriveAesKeyBytes(passphrase, salt, envelope.kdfIterations)
    val plaintextBytes = try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(derivedKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
      cipher.updateAAD(aad)
      cipher.doFinal(ciphertext)
    } catch (e: GeneralSecurityException) {
      throw BackupCryptoException("Incorrect passphrase or tampered backup file.", e)
    } finally {
      derivedKey.fill(0)
    }

    val signedContainer = try {
      CanonicalJson.wireJson.decodeFromString(
        BackupSignedContainer.serializer(),
        plaintextBytes.toString(Charsets.UTF_8),
      )
    } catch (e: Exception) {
      throw BackupCryptoException("Decrypted backup payload is corrupted.", e)
    } finally {
      plaintextBytes.fill(0)
    }

    val recomputedPayloadHash = Sha256.hashUtf8Hex(
      CanonicalJson.wireJson.encodeToString(BackupBundlePayload.serializer(), signedContainer.payload),
    )
    if (!MessageDigest.isEqual(
        recomputedPayloadHash.toByteArray(Charsets.UTF_8),
        signedContainer.payloadSha256Hex.lowercase().toByteArray(Charsets.UTF_8),
      )
    ) {
      throw BackupCryptoException("Backup payload integrity hash mismatch.")
    }

    return signedContainer.payload to recomputedPayloadHash
  }

  private fun deriveAesKeyBytes(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray =
    // Direct ByteArray derivation (no intermediate hex String of symmetric AES key; SEC-P2.2-02).
    Pbkdf2HmacSha256PinHasher.deriveKeyBytes(
      password = passphrase,
      salt = salt,
      iterations = iterations,
      dkLen = 32,
    )

  private fun buildAad(
    format: String,
    kdf: String,
    kdfIterations: Int,
    saltHex: String,
    ivHex: String,
  ): ByteArray = "$format|$kdf|$kdfIterations|$saltHex|$ivHex".toByteArray(Charsets.UTF_8)
}
