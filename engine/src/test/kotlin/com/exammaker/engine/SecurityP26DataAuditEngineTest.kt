package com.exammaker.engine

import com.exammaker.engine.backup.ExamBackupService
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.persistence.AuditChainHasher
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 2.6 pure-JVM security regression tests:
 * - SEC-P2.6-02: Audit chain newline/NUL sanitization preventing field-boundary collision
 * - SEC-P2.6-04: Zeroizable CharArray passphrase overloads in ExamBackupService
 */
class SecurityP26DataAuditEngineTest {

  private class MutableClock(var now: Long = 1_765_526_000_000L) : Clock {
    override fun nowMs(): Long = now
  }

  @Test
  fun auditAppendSanitizesNewlinesAndNulAndPreventsFieldBoundaryShift() {
    val storeA = InMemoryExamStore()
    val entryA = storeA.appendAudit(
      timestampMs = 1_765_526_000_000L,
      eventType = "TEACHER\nACTION",
      actorType = "ADMIN\r\nUSER",
      actorId = "S1\nINJECTED",
      summary = "ok\r\nline2\u0000tail",
    )

    assertFalse("eventType must not contain newline", entryA.eventType.contains('\n') || entryA.eventType.contains('\r'))
    assertFalse("actorType must not contain newline", entryA.actorType.contains('\n') || entryA.actorType.contains('\r'))
    val actorId = requireNotNull(entryA.actorId)
    assertFalse("actorId must not contain newline", actorId.contains('\n') || actorId.contains('\r'))
    assertFalse("summary must not contain newline or NUL", entryA.summary.contains('\n') || entryA.summary.contains('\r') || entryA.summary.contains('\u0000'))
    assertEquals("S1 INJECTED", entryA.actorId)
    assertEquals("ok line2 tail", entryA.summary)
    assertTrue("Sanitized audit chain must verify cleanly", storeA.verifyChain().valid)

    // Two inputs that would previously produce identical `\n`-joined canonical strings
    val leftStore = InMemoryExamStore()
    val leftEntry = leftStore.appendAudit(
      timestampMs = 1_765_526_000_000L,
      eventType = "TEST_EVENT",
      actorType = "STUDENT",
      actorId = "S1\nFAKE",
      summary = "ok",
    )
    val rightStore = InMemoryExamStore()
    val rightEntry = rightStore.appendAudit(
      timestampMs = 1_765_526_000_000L,
      eventType = "TEST_EVENT",
      actorType = "STUDENT",
      actorId = "S1",
      summary = "FAKE\nok",
    )

    assertNotEquals(leftEntry.actorId, rightEntry.actorId)
    assertNotEquals(leftEntry.summary, rightEntry.summary)
    assertNotEquals(
      "Normalized fields must produce distinct entry hashes across field boundaries (SEC-P2.6-02)",
      leftEntry.entryHashHex,
      rightEntry.entryHashHex,
    )
    assertEquals(AuditChainHasher.GENESIS_HASH_HEX, leftEntry.previousHashHex)
    assertTrue(leftStore.verifyChain().valid)
    assertTrue(rightStore.verifyChain().valid)
  }

  @Test
  fun examBackupServiceCharArrayExportAndRestoreRoundTrip() {
    val clock = MutableClock()
    val sourceStore = InMemoryExamStore()
    val hasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val salt = hasher.newSaltHex()
    sourceStore.saveExamDefinition(
      ExamDefinition(
        examId = "exam_p26",
        title = "Physics P26",
        joinCode = "K9M4QP",
        defaultDurationMs = 30 * 60_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Unit of force?",
            options = listOf(ServerOption("a", "Newton"), ServerOption("b", "Joule")),
            answerKey = AnswerKey.SingleChoice("a"),
          ),
        ),
      ),
    )
    sourceStore.upsert(
      RosterEntry(
        studentId = "S100",
        displayName = "Omar Tariq",
        pinSaltHex = salt,
        pinHashHex = hasher.hashPin("482910", salt),
      ),
    )
    sourceStore.appendAudit(clock.nowMs(), "EXAM_CONFIGURED", "SYSTEM", null, "Seeded exam_p26")

    val sourceBackupService = ExamBackupService(
      txRunner = sourceStore,
      examRepository = sourceStore,
      rosterRepository = sourceStore,
      sessionRepository = sourceStore,
      submissionRepository = sourceStore,
      auditRepository = sourceStore,
      teacherAlertRepository = sourceStore,
      lifecycleEventRepository = sourceStore,
      snapshotPort = sourceStore,
      clock = clock,
      kdfIterations = 1_000,
    )

    val exportChars = "BackupPass#2026!".toCharArray()
    val exported = try {
      sourceBackupService.exportEncryptedBackup(passphrase = exportChars, reason = "UNIT_TEST")
    } finally {
      exportChars.fill('\u0000')
    }
    assertTrue(exported.encryptedBytes.isNotEmpty())
    assertTrue(exportChars.all { it == '\u0000' })

    val targetStore = InMemoryExamStore()
    val targetBackupService = ExamBackupService(
      txRunner = targetStore,
      examRepository = targetStore,
      rosterRepository = targetStore,
      sessionRepository = targetStore,
      submissionRepository = targetStore,
      auditRepository = targetStore,
      teacherAlertRepository = targetStore,
      lifecycleEventRepository = targetStore,
      snapshotPort = targetStore,
      clock = clock,
      kdfIterations = 1_000,
    )

    val restoreChars = "BackupPass#2026!".toCharArray()
    val restored = try {
      targetBackupService.restoreEncryptedBackup(exported.encryptedBytes, restoreChars)
    } finally {
      restoreChars.fill('\u0000')
    }
    assertEquals("exam_p26", restored.examId)
    assertEquals(1, restored.rosterCount)
    assertEquals("Physics P26", targetStore.getExamDefinition()?.title)
    assertTrue(targetStore.verifyChain().valid)
    assertTrue(restoreChars.all { it == '\u0000' })
  }
}
