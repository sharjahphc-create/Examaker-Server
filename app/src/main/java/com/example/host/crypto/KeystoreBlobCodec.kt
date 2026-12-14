package com.example.host.crypto

import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Shared AES-256-GCM key-blob envelope codec and crash-safe atomic file writer used by
 * [AndroidKeystoreReceiptKeyProvider] and [AndroidKeystoreTlsCertificateProvider] (`SEC-P2.2-03`).
 *
 * Format versions:
 * - Version 1 (legacy read-only compatibility): `[version=1, ivLen, iv, ciphertext]` (no AAD).
 * - Version 2 (current write format): `[version=2, ivLen, iv, ciphertext]` with AES-GCM AAD
 *   binding `keyAlias`, `version`, and `ivLen` so blobs cannot be swapped across aliases or have
 *   header metadata altered undetected.
 */
internal object KeystoreBlobCodec {
  const val FORMAT_VERSION_V1 = 1
  const val FORMAT_VERSION_V2 = 2
  private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
  private const val GCM_TAG_LENGTH_BITS = 128

  fun buildV2Aad(keyAlias: String, version: Int, ivLen: Int): ByteArray =
    "exammaker-keystore-blob-v2|$keyAlias|v=$version|ivLen=$ivLen".toByteArray(Charsets.UTF_8)

  fun wrapV2(keyAlias: String, wrappingKey: SecretKey, plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
    val iv = cipher.iv
    require(iv != null && iv.isNotEmpty() && iv.size <= 255) {
      "Unexpected AES-GCM IV size."
    }
    cipher.updateAAD(buildV2Aad(keyAlias, FORMAT_VERSION_V2, iv.size))
    val ciphertext = cipher.doFinal(plaintext)

    val blob = ByteArray(2 + iv.size + ciphertext.size)
    blob[0] = FORMAT_VERSION_V2.toByte()
    blob[1] = iv.size.toByte()
    System.arraycopy(iv, 0, blob, 2, iv.size)
    System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)
    return blob
  }

  /**
   * Produces a legacy v1 blob (no AAD) solely for backward-compatibility regression tests.
   */
  internal fun wrapLegacyV1ForTesting(wrappingKey: SecretKey, plaintext: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
    val iv = cipher.iv
    require(iv != null && iv.isNotEmpty() && iv.size <= 255) {
      "Unexpected AES-GCM IV size."
    }
    val ciphertext = cipher.doFinal(plaintext)

    val blob = ByteArray(2 + iv.size + ciphertext.size)
    blob[0] = FORMAT_VERSION_V1.toByte()
    blob[1] = iv.size.toByte()
    System.arraycopy(iv, 0, blob, 2, iv.size)
    System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)
    return blob
  }

  fun unwrap(keyAlias: String, wrappingKey: SecretKey, blob: ByteArray): ByteArray {
    if (blob.size < 3) {
      throw IllegalArgumentException("Encrypted key file is truncated or corrupt.")
    }
    val version = blob[0].toInt() and 0xFF
    if (version != FORMAT_VERSION_V1 && version != FORMAT_VERSION_V2) {
      throw IllegalArgumentException("Unsupported key format version: $version.")
    }
    val ivLen = blob[1].toInt() and 0xFF
    if (ivLen <= 0 || blob.size <= 2 + ivLen) {
      throw IllegalArgumentException("Encrypted key header is corrupt.")
    }
    val iv = blob.copyOfRange(2, 2 + ivLen)
    val ciphertext = blob.copyOfRange(2 + ivLen, blob.size)

    val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
    if (version == FORMAT_VERSION_V2) {
      cipher.updateAAD(buildV2Aad(keyAlias, FORMAT_VERSION_V2, ivLen))
    }
    return cipher.doFinal(ciphertext)
  }

  fun writeFileAtomically(
    targetFile: File,
    blob: ByteArray,
    allowOverwrite: Boolean = false,
  ) {
    val parent = targetFile.parentFile
      ?: throw IllegalStateException("Invalid key storage path.")
    if (!parent.exists() && !parent.mkdirs()) {
      throw IllegalStateException("Unable to create directory for key storage.")
    }
    val tmpFile = File(parent, "${targetFile.name}.tmp")
    try {
      FileOutputStream(tmpFile).use { fos ->
        fos.write(blob)
        fos.flush()
        fos.fd.sync()
      }
      applyOwnerOnlyPermissions(tmpFile)

      if (!allowOverwrite && targetFile.exists()) {
        throw IllegalStateException("Key file already exists on disk.")
      }

      val moved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
          if (allowOverwrite) {
            Files.move(
              tmpFile.toPath(),
              targetFile.toPath(),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING,
            )
          } else {
            Files.move(
              tmpFile.toPath(),
              targetFile.toPath(),
              StandardCopyOption.ATOMIC_MOVE,
            )
          }
          true
        } catch (_: Exception) {
          if (!allowOverwrite && targetFile.exists()) {
            throw IllegalStateException("Key file already exists on disk.")
          }
          if (allowOverwrite) {
            Files.move(
              tmpFile.toPath(),
              targetFile.toPath(),
              StandardCopyOption.REPLACE_EXISTING,
            )
          } else {
            Files.move(tmpFile.toPath(), targetFile.toPath())
          }
          true
        }
      } else {
        if (!allowOverwrite && targetFile.exists()) {
          throw IllegalStateException("Key file already exists on disk.")
        }
        tmpFile.renameTo(targetFile)
      }

      if (!moved) {
        throw IllegalStateException("Unable to commit key file atomically.")
      }
      applyOwnerOnlyPermissions(targetFile)
    } catch (e: Exception) {
      runCatching { tmpFile.delete() }
      throw e
    }
  }

  private fun applyOwnerOnlyPermissions(file: File) {
    runCatching {
      file.setReadable(false, false)
      file.setWritable(false, false)
      file.setExecutable(false, false)
      file.setReadable(true, true)
      file.setWritable(true, true)
    }
  }
}
