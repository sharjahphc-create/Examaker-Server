package com.example.host.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.host.network.LocalNetworkMonitor
import com.exammaker.engine.crypto.LoadedTlsKeyStore
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.crypto.TlsServerMaterial
import com.exammaker.engine.policy.TlsCertificateProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists the host TLS server identity (EC P-256 PKCS#8 private key + self-signed X.509 certificate)
 * in app-private storage encrypted by an AndroidKeyStore AES-256-GCM wrapping key.
 *
 * Separate from [AndroidKeystoreReceiptKeyProvider]: the TLS certificate key (`fp`) and the Ed25519
 * receipt signing key (`pk`) must never share key material (`DECISIONS.md` Q2/Q11).
 *
 * Fail-closed contract:
 * - If the encrypted TLS identity file exists and cannot be read or decrypted (corrupt file,
 *   GCM authentication failure, missing Keystore key), throws [TlsException] and NEVER silently
 *   regenerates the key over existing persisted data.
 * - If [allowCreate] is false and no identity file exists, throws [TlsException].
 *
 * Verification status: implemented, not device-tested (AndroidKeyStore hardware/OS keystore
 * execution requires a physical Android device or emulator).
 */
class AndroidKeystoreTlsCertificateProvider(
  context: Context,
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
  private val storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
  private val sanIpProvider: () -> List<String> = {
    listOfNotNull("127.0.0.1", LocalNetworkMonitor.resolveLocalLanIpv4Address(context.applicationContext))
  },
) : TlsCertificateProvider {

  private val appContext = context.applicationContext

  fun hasPersistedCertificate(): Boolean = storageFile.exists()

  @Synchronized
  override fun spkiFingerprintHex(): String = loadOrCreateMaterial(allowCreate = true).spkiFingerprintHex

  @Synchronized
  override fun loadOrCreateKeyStore(allowCreate: Boolean): LoadedTlsKeyStore {
    val material = loadOrCreateMaterial(allowCreate)
    val ephemeralPassword = UUID.randomUUID().toString().toCharArray()
    return try {
      material.buildPkcs12KeyStore(
        alias = TlsServerMaterial.DEFAULT_KEY_ALIAS,
        password = ephemeralPassword.copyOf(),
      )
    } finally {
      material.privateKeyPkcs8.fill(0)
      ephemeralPassword.fill('\u0000')
    }
  }

  private fun loadOrCreateMaterial(allowCreate: Boolean): TlsServerMaterial {
    if (storageFile.exists()) {
      return loadExistingMaterial()
    }
    if (!allowCreate) {
      throw TlsException("TLS identity file is missing and creation is disabled.")
    }
    return createAndPersistMaterial()
  }

  private fun loadExistingMaterial(): TlsServerMaterial {
    val wrappingKey = getExistingKeystoreKey()
      ?: throw TlsException(
        "AndroidKeyStore wrapping key '$keyAlias' is missing for persisted TLS identity.",
      )
    val blob = try {
      storageFile.readBytes()
    } catch (e: Exception) {
      throw TlsException("Failed to read encrypted TLS identity file.", e)
    }
    if (blob.size < 3) {
      throw TlsException("Encrypted TLS identity file is truncated or corrupt.")
    }
    val version = blob[0].toInt() and 0xFF
    if (version != FORMAT_VERSION) {
      throw TlsException("Unsupported TLS identity format version: $version.")
    }
    val ivLen = blob[1].toInt() and 0xFF
    if (ivLen <= 0 || blob.size <= 2 + ivLen) {
      throw TlsException("Encrypted TLS identity header is corrupt.")
    }
    val iv = blob.copyOfRange(2, 2 + ivLen)
    val ciphertext = blob.copyOfRange(2 + ivLen, blob.size)

    var plaintext: ByteArray? = null
    return try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
      plaintext = cipher.doFinal(ciphertext)

      val input = DataInputStream(ByteArrayInputStream(plaintext))
      val keyLen = input.readInt()
      if (keyLen <= 0 || keyLen > MAX_KEY_BYTES) {
        throw TlsException("Invalid decrypted TLS private key length: $keyLen.")
      }
      val privBytes = ByteArray(keyLen)
      input.readFully(privBytes)

      val certLen = input.readInt()
      if (certLen <= 0 || certLen > MAX_CERT_BYTES) {
        privBytes.fill(0)
        throw TlsException("Invalid decrypted TLS certificate length: $certLen.")
      }
      val certBytes = ByteArray(certLen)
      input.readFully(certBytes)
      try {
        TlsServerMaterial.fromEncoded(privBytes, certBytes)
      } finally {
        privBytes.fill(0)
      }
    } catch (e: TlsException) {
      throw e
    } catch (e: Exception) {
      throw TlsException("Failed to decrypt TLS identity; failing closed.", e)
    } finally {
      plaintext?.fill(0)
    }
  }

  private fun createAndPersistMaterial(): TlsServerMaterial {
    val wrappingKey = getOrCreateKeystoreKey()
    val sanIps = sanIpProvider()
    val material = SelfSignedX509Generator.generateEcP256ServerCert(
      commonName = "ExamMaker Host",
      sanIpAddresses = sanIps,
      validityDays = CERT_VALIDITY_DAYS,
    )

    val packedOut = ByteArrayOutputStream()
    val dataOut = DataOutputStream(packedOut)
    dataOut.writeInt(material.privateKeyPkcs8.size)
    dataOut.write(material.privateKeyPkcs8)
    dataOut.writeInt(material.certificateDer.size)
    dataOut.write(material.certificateDer)
    val plaintext = packedOut.toByteArray()

    try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
      val iv = cipher.iv
      require(iv != null && iv.isNotEmpty() && iv.size <= 255) {
        "Unexpected AES-GCM IV size."
      }
      val ciphertext = cipher.doFinal(plaintext)

      val blob = ByteArray(2 + iv.size + ciphertext.size)
      blob[0] = FORMAT_VERSION.toByte()
      blob[1] = iv.size.toByte()
      System.arraycopy(iv, 0, blob, 2, iv.size)
      System.arraycopy(ciphertext, 0, blob, 2 + iv.size, ciphertext.size)

      writeAtomically(blob)
      return material
    } catch (e: TlsException) {
      throw e
    } catch (e: Exception) {
      throw TlsException("Failed to persist encrypted TLS identity.", e)
    } finally {
      plaintext.fill(0)
    }
  }

  private fun writeAtomically(blob: ByteArray) {
    val parent = storageFile.parentFile
      ?: throw TlsException("Invalid TLS identity storage path.")
    if (!parent.exists() && !parent.mkdirs()) {
      throw TlsException("Unable to create directory for TLS identity.")
    }
    val tmpFile = File(parent, "${storageFile.name}.tmp")
    tmpFile.writeBytes(blob)
    if (storageFile.exists()) {
      tmpFile.delete()
      throw TlsException("TLS identity file already exists on disk.")
    }
    if (!tmpFile.renameTo(storageFile)) {
      tmpFile.delete()
      throw TlsException("Unable to commit TLS identity file atomically.")
    }
  }

  private fun getExistingKeystoreKey(): SecretKey? {
    return try {
      val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
      ks.getKey(keyAlias, null) as? SecretKey
    } catch (e: Exception) {
      throw TlsException("Failed to access AndroidKeyStore for TLS identity.", e)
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
    private const val FORMAT_VERSION = 1
    private const val CERT_VALIDITY_DAYS = 90
    private const val MAX_KEY_BYTES = 4096
    private const val MAX_CERT_BYTES = 32 * 1024
    const val DEFAULT_KEY_ALIAS = "exammaker_tls_ec_wrap_v1"
    const val RELATIVE_STORAGE_PATH = "exammaker/tls_server_identity.enc"
  }
}
