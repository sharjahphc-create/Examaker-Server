package com.exammaker.engine.backup

import com.exammaker.engine.backup.BackupMappers.toBackup
import com.exammaker.engine.backup.BackupMappers.toDomain
import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.persistence.AuditRepository
import com.exammaker.engine.persistence.BackupSnapshotPort
import com.exammaker.engine.persistence.ExamRepository
import com.exammaker.engine.persistence.LifecycleEventRepository
import com.exammaker.engine.persistence.RosterRepository
import com.exammaker.engine.persistence.SessionRepository
import com.exammaker.engine.persistence.SubmissionRepository
import com.exammaker.engine.persistence.TeacherAlertRepository
import com.exammaker.engine.persistence.TransactionRunner
import com.exammaker.engine.policy.Clock
import com.exammaker.engine.policy.SystemClock

/**
 * Pure-JVM coordinator for exporting and restoring credential-scrubbed encrypted backups
 * across any persistence backend implementing the `:engine` repository interfaces.
 */
class ExamBackupService(
  private val txRunner: TransactionRunner,
  private val examRepository: ExamRepository,
  private val rosterRepository: RosterRepository,
  private val sessionRepository: SessionRepository,
  private val submissionRepository: SubmissionRepository,
  private val auditRepository: AuditRepository,
  private val teacherAlertRepository: TeacherAlertRepository,
  private val lifecycleEventRepository: LifecycleEventRepository,
  private val snapshotPort: BackupSnapshotPort,
  private val clock: Clock = SystemClock,
  private val kdfIterations: Int = BackupCodec.DEFAULT_KDF_ITERATIONS,
) {

  fun exportEncryptedBackup(
    passphrase: String,
    reason: String = "MANUAL_EXPORT",
  ): BackupExportResult {
    val exportedAtMs = clock.nowMs()
    val payload = txRunner.runInTransaction {
      val exam = examRepository.getExamDefinition()
      val runtime = examRepository.getRuntimeState()
      val roster = rosterRepository.listRoster().sortedBy { it.studentId }
      val sessions = sessionRepository.listSessions().sortedBy { it.sessionId }
      val answerEvents = snapshotPort.exportAllAnswerEvents()
      val acceptedAnswers = snapshotPort.exportAllAcceptedAnswers()
        .entries
        .sortedWith(compareBy({ it.key.first }, { it.key.second }))
        .flatMap { (examStudent, list) ->
          list.sortedBy { it.questionId }.map { ans ->
            BackupAcceptedAnswer(
              examId = examStudent.first,
              studentId = examStudent.second,
              questionId = ans.questionId,
              payload = ans.payload,
              updatedAtMs = ans.updatedAtMs,
            )
          }
        }
      val submissions = snapshotPort.exportAllSubmissions()
        .sortedWith(compareBy({ it.examId }, { it.studentId }))
      val auditEntries = auditRepository.listAuditEntries().sortedBy { it.index }
      val alerts = teacherAlertRepository.listAlerts().sortedBy { it.createdAtMs }
      val lifecycleEvents = snapshotPort.exportAllLifecycleEvents()
        .sortedWith(compareBy({ it.serverTimestampMs }, { it.eventId }))
      val teacherMessages = snapshotPort.exportAllTeacherMessages()
        .sortedBy { it.messageSeq }
      val helpRequests = snapshotPort.exportAllHelpRequests()
        .sortedWith(compareBy({ it.createdAtMs }, { it.requestId }))

      BackupBundlePayload(
        backupSchemaVersion = 2,
        exportedAtMs = exportedAtMs,
        reason = reason,
        examDefinition = exam?.toBackup(),
        runtimeState = runtime.toBackup(),
        roster = roster.map { it.toBackup() },
        sessions = sessions.map { it.toBackup() },
        answerEvents = answerEvents.map { it.toBackup() },
        acceptedAnswers = acceptedAnswers,
        submissions = submissions.map { it.toBackup() },
        auditEntries = auditEntries.map { it.toBackup() },
        teacherAlerts = alerts.map { it.toBackup() },
        lifecycleEvents = lifecycleEvents.map { it.toBackup() },
        teacherMessages = teacherMessages.map { it.toBackup() },
        helpRequests = helpRequests.map { it.toBackup() },
      )
    }

    val (encryptedBytes, payloadSha256Hex) = BackupCodec.encrypt(
      payload = payload,
      passphrase = passphrase,
      kdfIterations = kdfIterations,
    )
    return BackupExportResult(
      encryptedBytes = encryptedBytes,
      payloadSha256Hex = payloadSha256Hex,
      exportedAtMs = exportedAtMs,
      examId = payload.examDefinition?.examId,
      rosterCount = payload.roster.size,
      sessionCount = payload.sessions.size,
      answerEventCount = payload.answerEvents.size,
      submissionCount = payload.submissions.size,
      auditEntryCount = payload.auditEntries.size,
    )
  }

  fun restoreEncryptedBackup(
    encryptedBytes: ByteArray,
    passphrase: String,
  ): BackupRestoreResult {
    val currentStatus = examRepository.getRuntimeState().status
    if (currentStatus == ExamStatus.ACTIVE) {
      throw BackupStateException("Cannot restore a backup while an exam is ACTIVE. Pause or end the exam first.")
    }

    val (payload, payloadSha256Hex) = BackupCodec.decryptAndVerify(encryptedBytes, passphrase)

    val domainExam = payload.examDefinition?.toDomain()
    val domainRuntime = payload.runtimeState.toDomain()
    val domainRoster = payload.roster.map { it.toDomain() }
    val domainSessions = payload.sessions.map { it.toDomain() }
    val domainEvents = payload.answerEvents.map { it.toDomain() }
    val domainAccepted = linkedMapOf<Pair<String, String>, MutableList<AcceptedAnswer>>()
    payload.acceptedAnswers.forEach { item ->
      domainAccepted.getOrPut(item.examId to item.studentId) { mutableListOf() }.add(
        AcceptedAnswer(
          questionId = item.questionId,
          payload = item.payload,
          updatedAtMs = item.updatedAtMs,
        ),
      )
    }
    val domainSubmissions = payload.submissions.map { it.toDomain() }
    val domainAudit = payload.auditEntries.map { it.toDomain() }
    val domainAlerts = payload.teacherAlerts.map { it.toDomain() }
    val domainLifecycle = payload.lifecycleEvents.map { it.toDomain() }
    val domainMessages = payload.teacherMessages.map { it.toDomain() }
    val domainHelpRequests = payload.helpRequests.map { it.toDomain() }

    val verification = txRunner.runInTransaction {
      snapshotPort.replaceAllExamDataFromBackup(
        examDefinition = domainExam,
        runtimeState = domainRuntime,
        roster = domainRoster,
        sessions = domainSessions,
        answerEvents = domainEvents,
        acceptedAnswers = domainAccepted,
        submissions = domainSubmissions,
        auditEntries = domainAudit,
        alerts = domainAlerts,
        lifecycleEvents = domainLifecycle,
        teacherMessages = domainMessages,
        helpRequests = domainHelpRequests,
      )
      val chainCheck = auditRepository.verifyChain()
      if (!chainCheck.valid) {
        throw BackupCryptoException(
          "Restored backup audit chain is invalid at index ${chainCheck.brokenAtIndex}: ${chainCheck.reason}",
        )
      }
      auditRepository.appendAudit(
        timestampMs = clock.nowMs(),
        eventType = "BACKUP_RESTORED",
        actorType = "TEACHER",
        actorId = "teacher_1",
        summary = "Restored backup sha256=${payloadSha256Hex.take(12)} answers=${domainEvents.size} submissions=${domainSubmissions.size}",
      )
      auditRepository.verifyChain()
    }

    return BackupRestoreResult(
      examId = domainExam?.examId,
      examTitle = domainExam?.title,
      examStatus = domainRuntime.status,
      rosterCount = domainRoster.size,
      sessionCount = domainSessions.size,
      answerEventCount = domainEvents.size,
      submissionCount = domainSubmissions.size,
      auditEntryCount = verification.checkedEntries,
      auditChainResult = verification,
      payloadSha256Hex = payloadSha256Hex,
    )
  }
}
