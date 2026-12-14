package com.example.host.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.ReceiptKeyProvider
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Persists the 32-byte Ed25519 receipt signing seed in app-private storage encrypted by an
 * AndroidKeyStore AES-256-GCM wrapping key.
 *
 * Security hardening (`SEC-P2.2-03`):
 * - Writes blob format v2 binding `keyAlias`, `version`, and `ivLen` via AES-GCM AAD.
 * - Reads legacy v1 blobs cleanly for backward compatibility with existing installations.
 * - Persists new blobs via `FileOutputStream` + `fd.sync()`, owner-only permissions, and atomic move.
 *
 * Fail-closed contract:
 * - If the encrypted key file exists and decryption fails (for example, Keystore entry missing
 *   or invalidated, corrupt ciphertext, alias mismatch, or GCM tag mismatch), this class throws
 *   [ReceiptKeyException] and NEVER deletes, repairs, or regenerates the file.
 * - If [allowCreate] is false and no encrypted key file exists yet, it throws [ReceiptKeyException].
 */
class AndroidKeystoreReceiptKeyProvider internal constructor(
  context: Context,
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
  private val storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
  private val existingKeyLookup: (String) -> SecretKey? = { alias -> loadAndroidKeystoreKey(alias) },
  private val createKeyLookup: (String) -> SecretKey = { alias -> getOrCreateAndroidKeystoreKey(alias) },
) : ReceiptKeyProvider {

  constructor(
    context: Context,
    keyAlias: String = DEFAULT_KEY_ALIAS,
    storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
  ) : this(
    context = context,
    keyAlias = keyAlias,
    storageFile = storageFile,
    existingKeyLookup = { alias -> loadAndroidKeystoreKey(alias) },
    createKeyLookup = { alias -> getOrCreateAndroidKeystoreKey(alias) },
  )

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
    val wrappingKey = try {
      existingKeyLookup(keyAlias)
    } catch (e: ReceiptKeyException) {
      throw e
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to access AndroidKeyStore.", e)
    } ?: throw ReceiptKeyException(
      "AndroidKeyStore wrapping key '$keyAlias' is missing or unavailable for existing receipt key file.",
    )

    val blob = try {
      storageFile.readBytes()
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to read encrypted receipt signing key file.", e)
    }

    var plaintextSeed: ByteArray? = null
    return try {
      plaintextSeed = KeystoreBlobCodec.unwrap(keyAlias, wrappingKey, blob)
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
    val wrappingKey = try {
      createKeyLookup(keyAlias)
    } catch (e: ReceiptKeyException) {
      throw e
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to initialize AndroidKeyStore wrapping key.", e)
    }
    val keyPair = Ed25519KeyPair.generateRandom()
    val seed = keyPair.seedBytesCopy()
    try {
      val blob = KeystoreBlobCodec.wrapV2(keyAlias, wrappingKey, seed)
      KeystoreBlobCodec.writeFileAtomically(storageFile, blob, allowOverwrite = false)
      return keyPair
    } catch (e: ReceiptKeyException) {
      throw e
    } catch (e: Exception) {
      throw ReceiptKeyException("Failed to create and persist encrypted receipt signing key.", e)
    } finally {
      seed.fill(0)
    }
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ED25519_SEED_BYTES = 32
    const val DEFAULT_KEY_ALIAS = "exammaker_receipt_ed25519_wrap_v1"
    const val RELATIVE_STORAGE_PATH = "exammaker/receipt_signing_key.enc"

    private fun loadAndroidKeystoreKey(alias: String): SecretKey? {
      val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
      return ks.getKey(alias, null) as? SecretKey
    }

    private fun getOrCreateAndroidKeystoreKey(alias: String): SecretKey {
      loadAndroidKeystoreKey(alias)?.let { return it }
      val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
      val spec = KeyGenParameterSpec.Builder(
        alias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
      keyGenerator.init(spec)
      return keyGenerator.generateKey()
    }
  }
}
