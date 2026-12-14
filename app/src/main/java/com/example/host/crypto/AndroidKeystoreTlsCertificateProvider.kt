package com.example.host.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.example.host.network.LocalNetworkMonitor
import com.exammaker.engine.crypto.LoadedTlsKeyStore
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsCertificateHealth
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
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Persists the host TLS server identity (EC P-256 PKCS#8 private key + self-signed X.509 certificate)
 * in app-private storage encrypted by an AndroidKeyStore AES-256-GCM wrapping key.
 *
 * Separate from [AndroidKeystoreReceiptKeyProvider]: the TLS certificate key (`fp`) and the Ed25519
 * receipt signing key (`pk`) must never share key material (`DECISIONS.md` Q2/Q11).
 *
 * Security hardening (`SEC-P2.2-03`, `SEC-P2.3-01`, `SEC-P2.3-03`):
 * - Writes blob format v2 binding `keyAlias`, `version`, and `ivLen` via AES-GCM AAD.
 * - Reads legacy v1 blobs cleanly for backward compatibility with existing installations.
 * - Persists new blobs via `FileOutputStream` + `fd.sync()`, owner-only permissions, and atomic move.
 * - Validates X.509 certificate validity window on load (fail-closed if expired or not yet valid).
 * - Exposes [inspectCertificateHealth] for near-expiry & SAN IP mismatch detection and
 *   [rotateCertificate] for safe, atomic certificate replacement outside active exams.
 *
 * Fail-closed contract:
 * - If the encrypted TLS identity file exists and cannot be read or decrypted (corrupt file,
 *   GCM authentication failure, alias mismatch, missing Keystore key), throws [TlsException] and
 *   NEVER silently regenerates the key over existing persisted data.
 * - If [allowCreate] is false and no identity file exists, throws [TlsException].
 */
class AndroidKeystoreTlsCertificateProvider internal constructor(
  context: Context,
  private val keyAlias: String = DEFAULT_KEY_ALIAS,
  private val storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
  private val sanIpProvider: () -> List<String> = {
    listOfNotNull("127.0.0.1", LocalNetworkMonitor.resolveLocalLanIpv4Address(context.applicationContext))
  },
  private val existingKeyLookup: (String) -> SecretKey? = { alias -> loadAndroidKeystoreKey(alias) },
  private val createKeyLookup: (String) -> SecretKey = { alias -> getOrCreateAndroidKeystoreKey(alias) },
  private val clockMsProvider: () -> Long = { System.currentTimeMillis() },
) : TlsCertificateProvider {

  constructor(
    context: Context,
    keyAlias: String = DEFAULT_KEY_ALIAS,
    storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
    sanIpProvider: () -> List<String> = {
      listOfNotNull("127.0.0.1", LocalNetworkMonitor.resolveLocalLanIpv4Address(context.applicationContext))
    },
  ) : this(
    context = context,
    keyAlias = keyAlias,
    storageFile = storageFile,
    sanIpProvider = sanIpProvider,
    existingKeyLookup = { alias -> loadAndroidKeystoreKey(alias) },
    createKeyLookup = { alias -> getOrCreateAndroidKeystoreKey(alias) },
    clockMsProvider = { System.currentTimeMillis() },
  )

  fun hasPersistedCertificate(): Boolean = storageFile.exists()

  @Synchronized
  override fun spkiFingerprintHex(): String {
    val material = loadOrCreateMaterial(allowCreate = true)
    return try {
      material.spkiFingerprintHex
    } finally {
      material.privateKeyPkcs8.fill(0)
    }
  }

  @Synchronized
  override fun inspectCertificateHealth(
    bindIp: String?,
    warningWindowDays: Int,
  ): TlsCertificateHealth? {
    if (!storageFile.exists()) return null
    val material = loadExistingMaterial()
    return try {
      material.inspectHealth(
        nowMs = clockMsProvider(),
        bindIp = bindIp,
        warningWindowDays = warningWindowDays,
      )
    } finally {
      material.privateKeyPkcs8.fill(0)
    }
  }

  @Synchronized
  override fun loadOrCreateKeyStore(allowCreate: Boolean): LoadedTlsKeyStore {
    val material = loadOrCreateMaterial(allowCreate)
    val ephemeralPassword = UUID.randomUUID().toString().toCharArray()
    return try {
      material.requireValidAt(clockMsProvider())
      material.buildPkcs12KeyStore(
        alias = TlsServerMaterial.DEFAULT_KEY_ALIAS,
        password = ephemeralPassword.copyOf(),
      )
    } finally {
      material.privateKeyPkcs8.fill(0)
      ephemeralPassword.fill('\u0000')
    }
  }

  @Synchronized
  override fun rotateCertificate(): LoadedTlsKeyStore {
    val material = createAndPersistMaterial(allowOverwrite = true)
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
    return createAndPersistMaterial(allowOverwrite = false)
  }

  private fun loadExistingMaterial(): TlsServerMaterial {
    val wrappingKey = try {
      existingKeyLookup(keyAlias)
    } catch (e: TlsException) {
      throw e
    } catch (e: Exception) {
      throw TlsException("Failed to access AndroidKeyStore for TLS identity.", e)
    } ?: throw TlsException(
      "AndroidKeyStore wrapping key '$keyAlias' is missing for persisted TLS identity.",
    )

    val blob = try {
      storageFile.readBytes()
    } catch (e: Exception) {
      throw TlsException("Failed to read encrypted TLS identity file.", e)
    }

    var plaintext: ByteArray? = null
    return try {
      plaintext = KeystoreBlobCodec.unwrap(keyAlias, wrappingKey, blob)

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

  private fun createAndPersistMaterial(allowOverwrite: Boolean): TlsServerMaterial {
    val wrappingKey = try {
      createKeyLookup(keyAlias)
    } catch (e: TlsException) {
      throw e
    } catch (e: Exception) {
      throw TlsException("Failed to initialize AndroidKeyStore wrapping key for TLS identity.", e)
    }
    val sanIps = sanIpProvider()
    val material = SelfSignedX509Generator.generateEcP256ServerCert(
      commonName = "ExamMaker Host",
      sanIpAddresses = sanIps,
      validityDays = CERT_VALIDITY_DAYS,
      nowMs = clockMsProvider(),
    )

    val packedOut = ByteArrayOutputStream()
    val dataOut = DataOutputStream(packedOut)
    dataOut.writeInt(material.privateKeyPkcs8.size)
    dataOut.write(material.privateKeyPkcs8)
    dataOut.writeInt(material.certificateDer.size)
    dataOut.write(material.certificateDer)
    val plaintext = packedOut.toByteArray()

    try {
      val blob = KeystoreBlobCodec.wrapV2(keyAlias, wrappingKey, plaintext)
      KeystoreBlobCodec.writeFileAtomically(storageFile, blob, allowOverwrite = allowOverwrite)
      return material
    } catch (e: TlsException) {
      throw e
    } catch (e: Exception) {
      throw TlsException("Failed to persist encrypted TLS identity.", e)
    } finally {
      plaintext.fill(0)
    }
  }

  companion object {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val CERT_VALIDITY_DAYS = 90
    private const val MAX_KEY_BYTES = 4096
    private const val MAX_CERT_BYTES = 32 * 1024
    const val DEFAULT_KEY_ALIAS = "exammaker_tls_ec_wrap_v1"
    const val RELATIVE_STORAGE_PATH = "exammaker/tls_server_identity.enc"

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
