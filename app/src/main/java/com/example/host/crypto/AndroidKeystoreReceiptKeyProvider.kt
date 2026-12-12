package com.example.host.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists the 32-byte Ed25519 receipt signing seed in app-private storage encrypted by an
 * AndroidKeyStore AES-256-GCM wrapping key.
 *
 * Fail-closed contract:
 * - If the encrypted key file exists and decryption fails (for example, Keystore entry missing
 *   or invalidated, corrupt ciphertext, or GCM tag mismatch), this class throws [ReceiptKeyException]
 *   and NEVER deletes, repairs, or regenerates the file.
 * - If [allowCreate] is false and no encrypted key file exists yet, it throws [ReceiptKeyException].
 *
 * Verification status: implemented, not device-tested (AndroidKeyStore hardware/OS keystore
 * execution requires a physical Android device or Android emulator with KeyStore support).
 */
class AndroidKeystoreReceiptKeyProvider(
  context: Context,
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
  private val storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
) : ReceiptKeyProvider {

  fun hasPersistedKey(): Boolean = storageFile.exists()

  @Synchronized
  override fun getOrCreateKeyPair(allowCreate: Boolean): Ed25519KeyPair {
    if (storageFile.exists()) {
      return loadExistingKeyPair()
    }
    if (!allowCreate) {
      throw ReceiptKeyException(
        "Receipt signing key file is missing while an exam is active; refusing to generate a new key.",
      )
    }
    return createAndPersistKeyPair()
  }

  private fun loadExistingKeyPair(): Ed25519KeyPair {
    val wrappingKey = getExistingKeystoreKey()
      ?: throw ReceiptKeyException(
        "AndroidKeyStore wrapping key '$keyAlias' is missing or unavailable for existing receipt key file.",
      )
    val blob = try {
      storageFile.readBytes()
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to read encrypted receipt signing key file.", e)
    }

    if (blob.size < 3) {
      throw ReceiptKeyException("Encrypted receipt signing key file is truncated or corrupt.")
    }
    val version = blob[0].toInt() and 0xFF
    if (version != FORMAT_VERSION) {
      throw ReceiptKeyException("Unsupported receipt signing key format version: $version.")
    }
    val ivLength = blob[1].toInt() and 0xFF
    if (ivLength <= 0 || blob.size <= 2 + ivLength) {
      throw ReceiptKeyException("Encrypted receipt signing key header is corrupt.")
    }
    val iv = blob.copyOfRange(2, 2 + ivLength)
    val ciphertext = blob.copyOfRange(2 + ivLength, blob.size)

    var plaintextSeed: ByteArray? = null
    return try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
      plaintextSeed = cipher.doFinal(ciphertext)
      if (plaintextSeed.size != ED25519_SEED_BYTES) {
        throw ReceiptKeyException(
          "Decrypted receipt signing seed has invalid length: ${plaintextSeed.size} bytes.",
        )
      }
      Ed25519KeyPair.fromSeed(plaintextSeed)
    } catch (e: ReceiptKeyException) {
      throw e
    } catch (e: Exception) {
      throw ReceiptKeyException(
        "Failed to decrypt receipt signing key; failing closed to protect existing receipts.",
        e,
      )
    } finally {
      plaintextSeed?.fill(0)
    }
  }

  private fun createAndPersistKeyPair(): Ed25519KeyPair {
    val wrappingKey = getOrCreateKeystoreKey()
    val keyPair = Ed25519KeyPair.generateRandom()
    val seed = keyPair.seedBytesCopy()
    try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
      val iv = cipher.iv
      require(iv != null && iv.isNotEmpty() && iv.size <= 255) {
        "Unexpected AES-GCM IV size."
      }
      val ciphertext = cipher.doFinal(seed)

      val blob = ByteArray(2 + iv.size + ciphertext.size)
      blob[0] = FORMAT_VERSION.toByte()
      blob[1] = iv.size.toByte()
      System.arraycopy(iv, 0, blob, 2, iv.size)
      System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)

      writeAtomically(blob)
      return keyPair
    } catch (e: ReceiptKeyException) {
      throw e
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to create and persist encrypted receipt signing key.", e)
    } finally {
      seed.fill(0)
    }
  }

  private fun writeAtomically(blob: ByteArray) {
    val parent = storageFile.parentFile
      ?: throw ReceiptKeyException("Invalid receipt key storage path.")
    if (!parent.exists() && !parent.mkdirs()) {
      throw ReceiptKeyException("Unable to create directory for receipt signing key.")
    }
    val tmpFile = File(parent, "${storageFile.name}.tmp")
    tmpFile.writeBytes(blob)
    if (storageFile.exists()) {
      // Never overwrite an already-present key file in case of concurrent creation.
      tmpFile.delete()
      throw ReceiptKeyException("Receipt signing key already exists on disk.")
    }
    if (!tmpFile.renameTo(storageFile)) {
      tmpFile.delete()
      throw ReceiptKeyException("Unable to commit receipt signing key file atomically.")
    }
  }

  private fun getExistingKeystoreKey(): SecretKey? {
    return try {
      val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
      ks.getKey(keyAlias, null) as? SecretKey
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to access AndroidKeyStore.", e)
    }
  }

  private fun getOrCreateKeystoreKey(): SecretKey {
    getExistingKeystoreKey()?.let { return it }
    val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec = KeyGenParameterSpec.Builder(
      keyAlias,
      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    keyGenerator.init(spec)
    return keyGenerator.generateKey()
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val ED25519_SEED_BYTES = 32
    private const val FORMAT_VERSION = 1
    const val DEFAULT_KEY_ALIAS = "exammaker_receipt_ed25519_wrap_v1"
    const val RELATIVE_STORAGE_PATH = "exammaker/receipt_signing_key.enc"
  }
}
