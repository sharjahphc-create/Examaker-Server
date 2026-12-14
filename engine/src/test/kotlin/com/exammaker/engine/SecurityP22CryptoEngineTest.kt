package com.exammaker.engine

import com.exammaker.engine.backup.BackupBundlePayload
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupExamRuntimeState
import com.exammaker.engine.crypto.InMemoryKeyBlobStore
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.toLowerHex
import com.exammaker.engine.model.AdminPasswordRecord
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Phase 2 — Workstream P2.2: Password & Key Cryptography Security Regression Suite (:engine).
 *
 * Covers:
 * - SEC-P2.2-01: Dedicated high-iteration teacher admin password KDF (210,000 iterations),
 *   legacy 20,000-iteration compatibility, transparent auto-upgrade on login, and fail-closed
 *   handling of unsupported KDF algorithms.
 * - SEC-P2.2-02: Direct ByteArray PBKDF2-HMAC-SHA256 derivation matching RFC test vectors and
 *   CharArray-based BackupCodec encryption/decryption compatibility.
 */
class SecurityP22CryptoEngineTest {

  private fun createEngine(
    store: InMemoryExamStore = InMemoryExamStore(),
    clock: MutableTestClock = MutableTestClock(1_765_526_000_000L),
    studentIterations: Int = 2_000,
    adminIterations: Int = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS,
  ): Pair<InMemoryExamStore, ExamEngine> {
    val keyProvider = InMemoryReceiptKeyProvider(InMemoryKeyBlobStore(ByteArray(32) { (it + 5).toByte() }))
    val engine = ExamEngine(
      txRunner = store,
      examRepository = store,
      rosterRepository = store,
      sessionRepository = store,
      answerRepository = store,
      submissionRepository = store,
      auditRepository = store,
      teacherAlertRepository = store,
      lifecycleEventRepository = store,
      adminCredentialRepository = store,
      pinHasher = Pbkdf2HmacSha256PinHasher(iterations = studentIterations),
      receiptKeyProvider = keyProvider,
      clock = clock,
      adminPasswordHasher = Pbkdf2HmacSha256PinHasher(iterations = adminIterations),
    )
    return store to engine
  }

  // -------------------------------------------------------------------------
  // SEC-P2.2-01: Dedicated high-iteration admin KDF & seamless legacy upgrade
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_2-01 setupAdminPassword stores high-iteration KDF metadata separate from student PIN hasher`() {
    val (store, engine) = createEngine(
      studentIterations = 2_000,
      adminIterations = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS,
    )

    val setup = engine.setupAdminPassword("StrongTeacherPass2026!")
    assertNotNull(setup.adminToken)

    val stored = store.getAdminPasswordRecord()!!
    assertEquals(Pbkdf2HmacSha256PinHasher.ALGORITHM_ID, stored.kdfAlgorithm)
    assertEquals(Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS, stored.kdfIterations)
    assertTrue(
      "Admin KDF iterations must be >= 210,000",
      stored.kdfIterations >= 210_000,
    )

    // Login succeeds with correct password and fails with wrong password
    val login = engine.loginAdmin("StrongTeacherPass2026!", clientKey = "10.0.0.1")
    assertNotNull(login.adminToken)

    try {
      engine.loginAdmin("WrongTeacherPass2026!", clientKey = "10.0.0.1")
      fail("Expected 401 INVALID_CREDENTIALS")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
  }

  @Test
  fun `SEC-P2_2-01 legacy 20000-iteration admin password authenticates and auto-upgrades on login`() {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val legacyHasher = Pbkdf2HmacSha256PinHasher(iterations = AdminPasswordRecord.LEGACY_KDF_ITERATIONS)
    val legacySalt = legacyHasher.newSaltHex()
    val legacyHash = legacyHasher.hashPin("LegacyTeacherPass99!", legacySalt)

    // Seed a legacy record (20,000 iterations)
    store.saveAdminPasswordRecord(
      AdminPasswordRecord(
        adminId = "teacher_1",
        passwordSaltHex = legacySalt,
        passwordHashHex = legacyHash,
        failedAttempts = 0,
        lockoutUntilMs = null,
        updatedAtMs = clock.nowMs() - 10_000L,
      ),
    )

    val (_, engine) = createEngine(
      store = store,
      clock = clock,
      adminIterations = Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS,
    )

    // First login authenticates legacy hash and transparently re-hashes at 210,000 iterations
    val login = engine.loginAdmin("LegacyTeacherPass99!", clientKey = "10.0.0.2")
    assertNotNull(login.adminToken)

    val upgraded = store.getAdminPasswordRecord()!!
    assertEquals(Pbkdf2HmacSha256PinHasher.ALGORITHM_ID, upgraded.kdfAlgorithm)
    assertEquals(Pbkdf2HmacSha256PinHasher.DEFAULT_ADMIN_PASSWORD_ITERATIONS, upgraded.kdfIterations)
    assertNotEquals("Upgraded record must rotate salt", legacySalt, upgraded.passwordSaltHex)
    assertNotEquals("Upgraded record must rotate hash", legacyHash, upgraded.passwordHashHex)

    // Audit entry logged upgrade without leaking plaintext password
    val upgradeAudits = store.listAuditEntries().filter { it.eventType == "ADMIN_PASSWORD_KDF_UPGRADED" }
    assertEquals(1, upgradeAudits.size)
    assertFalse(upgradeAudits[0].summary.contains("LegacyTeacherPass99!"))

    // Subsequent login works cleanly with upgraded high-iteration record and does not re-upgrade
    val secondLogin = engine.loginAdmin("LegacyTeacherPass99!", clientKey = "10.0.0.2")
    assertNotNull(secondLogin.adminToken)
    assertEquals(1, store.listAuditEntries().count { it.eventType == "ADMIN_PASSWORD_KDF_UPGRADED" })
  }

  @Test
  fun `SEC-P2_2-01 unsupported admin KDF algorithm fails closed on loginAdmin`() {
    val store = InMemoryExamStore()
    store.saveAdminPasswordRecord(
      AdminPasswordRecord(
        adminId = "teacher_1",
        passwordSaltHex = "00112233445566778899aabbccddeeff",
        passwordHashHex = "ffeeddccbbaa99887766554433221100",
        updatedAtMs = 1_765_526_000_000L,
        kdfAlgorithm = "UNSUPPORTED-KDF",
        kdfIterations = 210_000,
      ),
    )

    val (_, engine) = createEngine(store = store, adminIterations = 2_000)
    try {
      engine.loginAdmin("AnyPassword123!", clientKey = "10.0.0.3")
      fail("Expected 401 INVALID_CREDENTIALS")
    } catch (e: EngineException) {
      assertEquals(401, e.httpStatus)
      assertEquals(ErrorCode.INVALID_CREDENTIALS, e.error.code)
    }
  }

  // -------------------------------------------------------------------------
  // SEC-P2.2-02: Direct ByteArray PBKDF2 vectors & CharArray BackupCodec
  // -------------------------------------------------------------------------

  @Test
  fun `SEC-P2_2-02 deriveKeyBytes matches RFC PBKDF2-HMAC-SHA256 test vector and hashPin output`() {
    // Standard PBKDF2-HMAC-SHA256 vector: password="password", salt="salt", c=4096, dkLen=32
    val derived = Pbkdf2HmacSha256PinHasher.deriveKeyBytes(
      password = "password".toCharArray(),
      salt = "salt".toByteArray(Charsets.UTF_8),
      iterations = 4096,
      dkLen = 32,
    )
    assertEquals(
      "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
      derived.toLowerHex(),
    )

    // Matches Pbkdf2HmacSha256PinHasher.hashPin output byte-for-byte
    val saltBytes = "salt".toByteArray(Charsets.UTF_8)
    val hexFromHashPin = Pbkdf2HmacSha256PinHasher(iterations = 4096).hashPin("password", saltBytes.toLowerHex())
    assertEquals(derived.toLowerHex(), hexFromHashPin)
  }

  @Test
  fun `SEC-P2_2-02 BackupCodec encrypt and decryptAndVerify round-trip cleanly with CharArray and String overloads`() {
    val payload = BackupBundlePayload(
      exportedAtMs = 1_765_526_000_000L,
      reason = "SECURITY_P22_TEST",
      examDefinition = null,
      runtimeState = BackupExamRuntimeState(
        status = ExamStatus.NOT_STARTED,
      ),
      roster = emptyList(),
      sessions = emptyList(),
      answerEvents = emptyList(),
      acceptedAnswers = emptyList(),
      submissions = emptyList(),
      auditEntries = emptyList(),
      teacherAlerts = emptyList(),
      lifecycleEvents = emptyList(),
    )

    val passphraseChars = "BackupPassphrase2026!".toCharArray()
    val (encrypted, payloadHash) = BackupCodec.encrypt(
      payload = payload,
      passphrase = passphraseChars,
      kdfIterations = 2_000,
    )
    // Encrypt via CharArray -> decrypt via String overload (and vice versa)
    val (decryptedFromString, hash1) = BackupCodec.decryptAndVerify(encrypted, "BackupPassphrase2026!")
    assertEquals(payload, decryptedFromString)
    assertEquals(payloadHash, hash1)

    val (decryptedFromChars, hash2) = BackupCodec.decryptAndVerify(encrypted, passphraseChars)
    assertEquals(payload, decryptedFromChars)
    assertEquals(payloadHash, hash2)
    passphraseChars.fill('\u0000')
    assertArrayEquals(CharArray(passphraseChars.size) { '\u0000' }, passphraseChars)
  }
}
