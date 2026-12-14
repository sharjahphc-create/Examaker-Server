package com.example.host

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.host.crypto.AdminCredentialStorageException
import com.example.host.crypto.AndroidKeystoreReceiptKeyProvider
import com.example.host.crypto.AndroidKeystoreTlsCertificateProvider
import com.example.host.crypto.FileAdminPasswordStore
import com.example.host.crypto.KeystoreBlobCodec
import com.example.host.persistence.ExamHostDatabase
import com.example.host.service.HostController
import com.exammaker.engine.crypto.Ed25519KeyPair
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptKeyException
import com.exammaker.engine.crypto.SelfSignedX509Generator
import com.exammaker.engine.crypto.TlsException
import com.exammaker.engine.model.AdminPasswordRecord
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 2 — Workstream P2.2: Password & Key Cryptography Host Regression Suite (:app).
 *
 * Covers:
 * - SEC-P2.2-01: FileAdminPasswordStore legacy JSON backward compatibility, KDF metadata
 *   validation (fail-closed), and HostController transparent auto-upgrade on teacher unlock.
 * - SEC-P2.2-03: KeystoreBlobCodec v2 AES-GCM AAD binding (rejecting alias swaps and header
 *   tampering), legacy v1 blob read compatibility, and end-to-end verification in both
 *   AndroidKeystoreReceiptKeyProvider and AndroidKeystoreTlsCertificateProvider.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP22CryptoHostTest {

  private fun randomAes256Key(): SecretKey {
    val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return SecretKeySpec(raw, "AES")
  }

  // -------------------------------------------------------------------------
  // SEC-P2.2-01: FileAdminPasswordStore KDF metadata & HostController auto-upgrade
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_2-01 FileAdminPasswordStore reads legacy JSON without KDF fields and rejects invalid KDF metadata`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val file = File(context.cacheDir, "sec_p22_admin_kdf_${System.nanoTime()}.json")
    try {
      val store = FileAdminPasswordStore(context, file)

      // Legacy JSON file without kdfAlgorithm / kdfIterations fields
      file.writeText(
        """
        {
          "adminId": "teacher_1",
          "passwordSaltHex": "00112233445566778899aabbccddeeff",
          "passwordHashHex": "ffeeddccbbaa99887766554433221100",
          "failedAttempts": 0,
          "lockoutUntilMs": null,
          "updatedAtMs": 1765526000000
        }
        """.trimIndent(),
      )
      val legacyRead = store.read()!!
      assertEquals(AdminPasswordRecord.DEFAULT_KDF_ALGORITHM, legacyRead.kdfAlgorithm)
      assertEquals(AdminPasswordRecord.LEGACY_KDF_ITERATIONS, legacyRead.kdfIterations)

      // Upgraded record persists and reads back exact KDF metadata
      val upgraded = legacyRead.copy(kdfIterations = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS)
      store.write(upgraded)
      val roundTripped = store.read()!!
      assertEquals(Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS, roundTripped.kdfIterations)

      // Unsupported KDF algorithm fails closed
      file.writeText(
        """
        {
          "adminId": "teacher_1",
          "passwordSaltHex": "00112233445566778899aabbccddeeff",
          "passwordHashHex": "ffeeddccbbaa99887766554433221100",
          "updatedAtMs": 1765526000000,
          "kdfAlgorithm": "MD5",
          "kdfIterations": 210000
        }
        """.trimIndent(),
      )
      try {
        store.read()
        fail("Expected AdminCredentialStorageException for unsupported kdfAlgorithm")
      } catch (_: AdminCredentialStorageException) {
        // expected
      }

      // Out-of-bounds KDF iterations fails closed
      file.writeText(
        """
        {
          "adminId": "teacher_1",
          "passwordSaltHex": "00112233445566778899aabbccddeeff",
          "passwordHashHex": "ffeeddccbbaa99887766554433221100",
          "updatedAtMs": 1765526000000,
          "kdfAlgorithm": "PBKDF2-HMAC-SHA256",
          "kdfIterations": 10
        }
        """.trimIndent(),
      )
      try {
        store.read()
        fail("Expected AdminCredentialStorageException for too-low kdfIterations")
      } catch (_: AdminCredentialStorageException) {
        // expected
      }
    } finally {
      runCatching { file.delete() }
    }
  }

  @Test
  fun `SEC-P2_2-01 HostController transparently upgrades legacy admin_password json to 210000 iterations on unlock`() = runBlocking(Dispatchers.IO) {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val adminPasswordFile = File(context.filesDir, FileAdminPasswordStore.RELATIVE_STORAGE_PATH)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 77).toByte() })

    try {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      if (adminPasswordFile.exists()) adminPasswordFile.delete()

      // Write a pre-P2.2 legacy 20,000-iteration admin_password.json (without KDF metadata fields)
      val legacyHasher = Pbkdf2HmacSha256PinHasher(iterations = AdminPasswordRecord.LEGACY_KDF_ITERATIONS)
      val legacySalt = legacyHasher.newSaltHex()
      val legacyHash = legacyHasher.hashPin("LegacyHostPass2026!", legacySalt)
      adminPasswordFile.parentFile?.mkdirs()
      adminPasswordFile.writeText(
        """
        {
          "adminId": "teacher_1",
          "passwordSaltHex": "$legacySalt",
          "passwordHashHex": "$legacyHash",
          "failedAttempts": 0,
          "lockoutUntilMs": null,
          "updatedAtMs": 1765526000000
        }
        """.trimIndent(),
      )

      HostController.setReceiptKeyProviderForTesting(keyProvider)
      HostController.initialize(context)
      assertTrue(HostController.status.value.isAdminPasswordConfigured)

      // Unlocking with the legacy password succeeds and rewrites admin_password.json at 210,000 iterations
      assertTrue(HostController.unlockTeacher(context, "LegacyHostPass2026!"))
      val updatedOnDisk = FileAdminPasswordStore(context, adminPasswordFile).read()!!
      assertEquals(Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS, updatedOnDisk.kdfIterations)
      assertNotEquals(legacySalt, updatedOnDisk.passwordSaltHex)
      assertNotEquals(legacyHash, updatedOnDisk.passwordHashHex)
    } finally {
      HostController.resetForTesting()
      context.deleteDatabase(ExamHostDatabase.DATABASE_NAME)
      runCatching { adminPasswordFile.delete() }
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.2-03: KeystoreBlobCodec v2 AAD binding & v1 legacy compatibility
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_2-03 KeystoreBlobCodec v2 binds alias and header in AAD while reading legacy v1 blobs`() {
    val key = randomAes256Key()
    val secret = ByteArray(32) { (it * 3 + 1).toByte() }
    val aliasA = "exammaker_receipt_ed25519_wrap_v1"
    val aliasB = "exammaker_tls_ec_wrap_v1"

    // 1. v2 wrap + unwrap round-trip
    val v2Blob = KeystoreBlobCodec.wrapV2(aliasA, key, secret)
    assertEquals(KeystoreBlobCodec.FORMAT_VERSION_V2, v2Blob[0].toInt() and 0xFF)
    assertArrayEquals(secret, KeystoreBlobCodec.unwrap(aliasA, key, v2Blob))

    // 2. Alias swap with same SecretKey MUST fail GCM tag check
    try {
      KeystoreBlobCodec.unwrap(aliasB, key, v2Blob)
      fail("Expected AEAD failure when unwrapping v2 blob under wrong keyAlias")
    } catch (_: GeneralSecurityException) {
      // expected
    }

    // 3. Header version downgrade tamper (flipping byte 0 from 2 to 1) MUST fail GCM tag check
    val downgraded = v2Blob.copyOf()
    downgraded[0] = KeystoreBlobCodec.FORMAT_VERSION_V1.toByte()
    try {
      KeystoreBlobCodec.unwrap(aliasA, key, downgraded)
      fail("Expected AEAD failure when tampering v2 blob version byte to v1")
    } catch (_: GeneralSecurityException) {
      // expected
    }

    // 4. Legacy v1 blob (no AAD) decrypts cleanly for backward compatibility
    val legacyV1 = KeystoreBlobCodec.wrapLegacyV1ForTesting(key, secret)
    assertEquals(KeystoreBlobCodec.FORMAT_VERSION_V1, legacyV1[0].toInt() and 0xFF)
    assertArrayEquals(secret, KeystoreBlobCodec.unwrap(aliasA, key, legacyV1))
  }

  @Test
  fun `SEC-P2_2-03 AndroidKeystoreReceiptKeyProvider writes v2 AAD blob, rejects alias swap, and reads legacy v1`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val wrappingKey = randomAes256Key()
    val v2File = File(context.cacheDir, "sec_p22_receipt_v2_${System.nanoTime()}.enc")
    val v1File = File(context.cacheDir, "sec_p22_receipt_v1_${System.nanoTime()}.enc")

    try {
      val provider = AndroidKeystoreReceiptKeyProvider(
        context = context,
        keyAlias = AndroidKeystoreReceiptKeyProvider.DEFAULT_KEY_ALIAS,
        storageFile = v2File,
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )

      val created = provider.getOrCreateKeyPair(allowCreate = true)
      assertTrue(v2File.exists())
      assertEquals(KeystoreBlobCodec.FORMAT_VERSION_V2, v2File.readBytes()[0].toInt() and 0xFF)

      // Reload returns identical keypair
      val reloaded = provider.getOrCreateKeyPair(allowCreate = false)
      assertEquals(created.publicKeyBase64Url(), reloaded.publicKeyBase64Url())

      // Loading the same v2 file under a different keyAlias fails closed with ReceiptKeyException
      val wrongAliasProvider = AndroidKeystoreReceiptKeyProvider(
        context = context,
        keyAlias = "wrong_swapped_alias",
        storageFile = v2File,
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )
      try {
        wrongAliasProvider.getOrCreateKeyPair(allowCreate = false)
        fail("Expected ReceiptKeyException when alias does not match v2 AAD")
      } catch (_: ReceiptKeyException) {
        // expected
      }

      // Legacy v1 receipt blob on disk still loads cleanly
      val legacyPair = Ed25519KeyPair.generateRandom()
      val legacySeed = legacyPair.seedBytesCopy()
      val legacyBlob = KeystoreBlobCodec.wrapLegacyV1ForTesting(wrappingKey, legacySeed)
      legacySeed.fill(0)
      KeystoreBlobCodec.writeFileAtomically(v1File, legacyBlob, allowOverwrite = false)

      val legacyProvider = AndroidKeystoreReceiptKeyProvider(
        context = context,
        keyAlias = AndroidKeystoreReceiptKeyProvider.DEFAULT_KEY_ALIAS,
        storageFile = v1File,
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )
      assertEquals(legacyPair.publicKeyBase64Url(), legacyProvider.getOrCreateKeyPair(allowCreate = false).publicKeyBase64Url())
    } finally {
      runCatching { v2File.delete() }
      runCatching { v1File.delete() }
    }
  }

  @Test
  fun `SEC-P2_2-03 AndroidKeystoreTlsCertificateProvider writes v2 AAD blob, rejects alias swap, and reads legacy v1`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val wrappingKey = randomAes256Key()
    val v2File = File(context.cacheDir, "sec_p22_tls_v2_${System.nanoTime()}.enc")
    val v1File = File(context.cacheDir, "sec_p22_tls_v1_${System.nanoTime()}.enc")

    try {
      val provider = AndroidKeystoreTlsCertificateProvider(
        context = context,
        keyAlias = AndroidKeystoreTlsCertificateProvider.DEFAULT_KEY_ALIAS,
        storageFile = v2File,
        sanIpProvider = { listOf("127.0.0.1", "192.168.1.50") },
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )

      val createdFp = provider.spkiFingerprintHex()
      assertTrue(v2File.exists())
      assertEquals(KeystoreBlobCodec.FORMAT_VERSION_V2, v2File.readBytes()[0].toInt() and 0xFF)

      // Reload returns identical SPKI fingerprint
      assertEquals(createdFp, provider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex)

      // Loading under wrong alias fails closed with TlsException
      val wrongAliasProvider = AndroidKeystoreTlsCertificateProvider(
        context = context,
        keyAlias = "wrong_tls_alias",
        storageFile = v2File,
        sanIpProvider = { listOf("127.0.0.1") },
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )
      try {
        wrongAliasProvider.loadOrCreateKeyStore(allowCreate = false)
        fail("Expected TlsException when alias does not match v2 AAD")
      } catch (_: TlsException) {
        // expected
      }

      // Legacy v1 TLS blob on disk still loads cleanly
      val legacyMat = SelfSignedX509Generator.generateEcP256ServerCert(
        commonName = "Legacy Host",
        sanIpAddresses = listOf("127.0.0.1"),
        validityDays = 90,
      )
      val packed = ByteArrayOutputStream().apply {
        DataOutputStream(this).apply {
          writeInt(legacyMat.privateKeyPkcs8.size)
          write(legacyMat.privateKeyPkcs8)
          writeInt(legacyMat.certificateDer.size)
          write(legacyMat.certificateDer)
        }
      }.toByteArray()
      val legacyBlob = KeystoreBlobCodec.wrapLegacyV1ForTesting(wrappingKey, packed)
      KeystoreBlobCodec.writeFileAtomically(v1File, legacyBlob, allowOverwrite = false)

      val legacyProvider = AndroidKeystoreTlsCertificateProvider(
        context = context,
        keyAlias = AndroidKeystoreTlsCertificateProvider.DEFAULT_KEY_ALIAS,
        storageFile = v1File,
        sanIpProvider = { listOf("127.0.0.1") },
        existingKeyLookup = { wrappingKey },
        createKeyLookup = { wrappingKey },
      )
      assertEquals(legacyMat.spkiFingerprintHex, legacyProvider.loadOrCreateKeyStore(allowCreate = false).spkiFingerprintHex)
    } finally {
      runCatching { v2File.delete() }
      runCatching { v1File.delete() }
    }
  }
}
