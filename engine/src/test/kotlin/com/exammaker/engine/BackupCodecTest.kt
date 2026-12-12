package com.exammaker.engine

import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupCryptoException
import com.exammaker.engine.backup.BackupEnvelope
import com.exammaker.engine.backup.BackupStateException
import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.backup.SCRUBBED_CREDENTIAL_SENTINEL
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamAsset
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupCodecTest {

  private fun buildPopulatedStore(): Triple<InMemoryExamStore, ExamEngine, Map<String, String>> {
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { (it + 7).toByte() })

    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_s4_01",
        title = "Physics Midterm",
        joinCode = "PHY404",
        defaultDurationMs = 3_600_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Unit of force?",
            options = listOf(ServerOption("a", "Newton"), ServerOption("b", "Joule")),
            answerKey = AnswerKey.SingleChoice("a"),
          ),
        ),
        assets = mapOf("diagram1" to ExamAsset("diagram1", "image/png", byteArrayOf(1, 2, 3, 4))),
      ),
    )

    val salt = pinHasher.newSaltHex()
    val pinHash = pinHasher.hashPin("739201", salt)
    store.upsert(
      RosterEntry(
        studentId = "S2001",
        displayName = "Lina Khaled",
        pinSaltHex = salt,
        pinHashHex = pinHash,
      ),
    )

    val adminToken = "admin_secret_token_999"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )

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
      pinHasher = pinHasher,
      receiptKeyProvider = keyProvider,
      clock = clock,
    )
    engine.setupAdminPassword("TeacherPass#2026")
    engine.startExam(adminToken)

    val login = engine.login(LoginRequest("PHY404", "S2001", "739201", 1), "192.168.1.50")
    val bearer = "Bearer ${login.sessionToken}"
    engine.confirmIdentity(bearer)
    engine.submitAnswers(
      bearer,
      512,
      AnswerBatchRequest(
        listOf(
          AnswerEvent(
            eventId = "ev-1",
            examId = "exam_s4_01",
            sessionId = login.sessionId,
            questionId = "q1",
            sequenceNumber = 1,
            clientTimestampMs = clock.nowMs() + 1_000L,
            schemaVersion = 1,
            payload = SingleChoicePayload(selected = "a"),
          ),
        ),
      ),
    )
    engine.submitExam(bearer, SubmissionRequest(sessionId = login.sessionId, idempotencyKey = "sub-key-1"))
    engine.endExam(adminToken)

    val secrets = mapOf(
      "studentPin" to "739201",
      "studentPinHash" to pinHash,
      "studentPinSalt" to salt,
      "sessionToken" to login.sessionToken,
      "sessionTokenHash" to TokenGenerator.hashTokenHex(login.sessionToken),
      "adminToken" to adminToken,
      "adminPassword" to "TeacherPass#2026",
      "receiptPublicKey" to keyProvider.getOrCreateKeyPair(false).publicKeyBase64Url(),
    )
    return Triple(store, engine, secrets)
  }

  @Test
  fun `encrypted backup scrubs all PINs, tokens, and credentials and restores cleanly on fresh store`() {
    val (sourceStore, _, secrets) = buildPopulatedStore()
    val sourceBackup = ExamBackupService(
      txRunner = sourceStore,
      examRepository = sourceStore,
      rosterRepository = sourceStore,
      sessionRepository = sourceStore,
      submissionRepository = sourceStore,
      auditRepository = sourceStore,
      teacherAlertRepository = sourceStore,
      lifecycleEventRepository = sourceStore,
      snapshotPort = sourceStore,
      kdfIterations = 2_000,
    )

    val exported = sourceBackup.exportEncryptedBackup(
      passphrase = "ExamBackup#Passphrase2026",
      reason = "MANUAL_EXPORT",
    )
    val encryptedText = exported.encryptedBytes.toString(Charsets.UTF_8)

    // Decrypted payload must contain ZERO PINs, PIN hashes, PIN salts, session tokens, token hashes, or admin secrets.
    val (decryptedPayload, verifiedHash) = BackupCodec.decryptAndVerify(
      exported.encryptedBytes,
      "ExamBackup#Passphrase2026",
    )
    assertEquals(exported.payloadSha256Hex, verifiedHash)
    val decryptedJson = CanonicalJson.wireJson.encodeToString(
      com.exammaker.engine.backup.BackupBundlePayload.serializer(),
      decryptedPayload,
    )

    listOf(
      "studentPin",
      "studentPinHash",
      "studentPinSalt",
      "sessionToken",
      "sessionTokenHash",
      "adminToken",
      "adminPassword",
    ).forEach { secretKey ->
      val secretValue = secrets.getValue(secretKey)
      assertFalse("Encrypted backup leaked $secretKey", encryptedText.contains(secretValue))
      assertFalse("Decrypted backup payload leaked $secretKey", decryptedJson.contains(secretValue))
    }

    // Restore into a completely empty target store
    val targetStore = InMemoryExamStore()
    val targetBackup = ExamBackupService(
      txRunner = targetStore,
      examRepository = targetStore,
      rosterRepository = targetStore,
      sessionRepository = targetStore,
      submissionRepository = targetStore,
      auditRepository = targetStore,
      teacherAlertRepository = targetStore,
      lifecycleEventRepository = targetStore,
      snapshotPort = targetStore,
      kdfIterations = 2_000,
    )
    val restored = targetBackup.restoreEncryptedBackup(exported.encryptedBytes, "ExamBackup#Passphrase2026")
    assertEquals("exam_s4_01", restored.examId)
    assertEquals(1, restored.answerEventCount)
    assertEquals(1, restored.submissionCount)
    assertTrue(restored.auditChainResult.valid)

    // Restored roster/session credentials are scrubbed sentinels (cannot authenticate)
    val restoredRoster = targetStore.findByStudentId("S2001")
    assertNotNull(restoredRoster)
    assertEquals(SCRUBBED_CREDENTIAL_SENTINEL, restoredRoster!!.pinHashHex)
    assertEquals(SCRUBBED_CREDENTIAL_SENTINEL, restoredRoster.pinSaltHex)

    // Restored receipt signature still verifies against the exam public key
    val restoredSub = targetStore.findSubmissionByStudent("exam_s4_01", "S2001")
    assertNotNull(restoredSub)
    assertTrue(
      ReceiptSigner.verifyReceipt(
        restoredSub!!.receipt,
        secrets.getValue("receiptPublicKey"),
      ),
    )
  }

  @Test
  fun `wrong passphrase, tampered ciphertext, tampered header, and short passphrase fail closed`() {
    val (sourceStore, _, _) = buildPopulatedStore()
    val backupService = ExamBackupService(
      txRunner = sourceStore,
      examRepository = sourceStore,
      rosterRepository = sourceStore,
      sessionRepository = sourceStore,
      submissionRepository = sourceStore,
      auditRepository = sourceStore,
      teacherAlertRepository = sourceStore,
      lifecycleEventRepository = sourceStore,
      snapshotPort = sourceStore,
      kdfIterations = 2_000,
    )

    // Passphrase shorter than 8 characters rejected
    try {
      backupService.exportEncryptedBackup("short")
      fail("Expected BackupCryptoException for short passphrase")
    } catch (_: BackupCryptoException) {
      // expected
    }

    val exported = backupService.exportEncryptedBackup("CorrectPass#123")

    // Wrong passphrase rejected
    try {
      BackupCodec.decryptAndVerify(exported.encryptedBytes, "WrongPass#123")
      fail("Expected BackupCryptoException for wrong passphrase")
    } catch (_: BackupCryptoException) {
      // expected
    }

    // Tampered ciphertext rejected
    val envelope = CanonicalJson.wireJson.decodeFromString(
      BackupEnvelope.serializer(),
      exported.encryptedBytes.toString(Charsets.UTF_8),
    )
    val badCipher = Base64.getDecoder().decode(envelope.ciphertextBase64).also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
    val tamperedCipherEnv = envelope.copy(ciphertextBase64 = Base64.getEncoder().encodeToString(badCipher))
    try {
      BackupCodec.decryptAndVerify(
        CanonicalJson.wireJson.encodeToString(BackupEnvelope.serializer(), tamperedCipherEnv).toByteArray(),
        "CorrectPass#123",
      )
      fail("Expected BackupCryptoException for tampered ciphertext")
    } catch (_: BackupCryptoException) {
      // expected
    }

    // Tampered AAD header (kdfIterations) rejected
    val tamperedHeaderEnv = envelope.copy(kdfIterations = envelope.kdfIterations + 1)
    try {
      BackupCodec.decryptAndVerify(
        CanonicalJson.wireJson.encodeToString(BackupEnvelope.serializer(), tamperedHeaderEnv).toByteArray(),
        "CorrectPass#123",
      )
      fail("Expected BackupCryptoException for tampered AAD header")
    } catch (_: BackupCryptoException) {
      // expected
    }
  }

  @Test(expected = BackupStateException::class)
  fun `restore is blocked while target exam is ACTIVE`() {
    val (sourceStore, _, _) = buildPopulatedStore()
    val backupService = ExamBackupService(
      txRunner = sourceStore,
      examRepository = sourceStore,
      rosterRepository = sourceStore,
      sessionRepository = sourceStore,
      submissionRepository = sourceStore,
      auditRepository = sourceStore,
      teacherAlertRepository = sourceStore,
      lifecycleEventRepository = sourceStore,
      snapshotPort = sourceStore,
      kdfIterations = 2_000,
    )
    val exported = backupService.exportEncryptedBackup("ValidPassphrase99")

    // Put target store into ACTIVE status
    val activeTarget = InMemoryExamStore().apply {
      saveRuntimeState(com.exammaker.engine.model.ExamRuntimeState(status = com.exammaker.engine.model.ExamStatus.ACTIVE))
    }
    val targetService = ExamBackupService(
      txRunner = activeTarget,
      examRepository = activeTarget,
      rosterRepository = activeTarget,
      sessionRepository = activeTarget,
      submissionRepository = activeTarget,
      auditRepository = activeTarget,
      teacherAlertRepository = activeTarget,
      lifecycleEventRepository = activeTarget,
      snapshotPort = activeTarget,
      kdfIterations = 2_000,
    )
    targetService.restoreEncryptedBackup(exported.encryptedBytes, "ValidPassphrase99")
  }
}
