package com.example.host.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.example.host.persistence.RoomExamStore
import com.exammaker.engine.backup.BackupCodec
import com.exammaker.engine.backup.BackupCryptoException
import com.exammaker.engine.backup.BackupExportResult
import com.exammaker.engine.backup.BackupRestoreResult
import com.exammaker.engine.backup.ExamBackupService
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Coordinates zero-permission Storage Access Framework (SAF) encrypted backup exports,
 * automatic backups to a teacher-selected folder, and clean-install restores.
 *
 * Security notes:
 * - Never requests broad storage permissions; uses SAF URIs only.
 * - Never logs passphrases, decrypted contents, or backup payloads.
 * - Enforces [BackupCodec.MAX_BACKUP_BYTES] before buffering backup files in memory.
 */
object SafBackupManager {
  private const val TAG = "ExamHostBackup"
  const val BACKUP_MIME_TYPE = "application/octet-stream"

  fun defaultBackupFileName(reason: String = "manual", nowMs: Long = System.currentTimeMillis()): String {
    val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }
    val safeReason = reason.lowercase(Locale.US).filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(16)
    return "exammaker-${safeReason.ifBlank { "backup" }}-${fmt.format(Date(nowMs))}.exmbak"
  }

  fun exportToStream(
    outputStream: OutputStream,
    passphrase: String,
    reason: String,
    destinationLabel: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupExportResult {
    return try {
      val result = backupService.exportEncryptedBackup(passphrase = passphrase, reason = reason)
      outputStream.write(result.encryptedBytes)
      outputStream.flush()
      roomStore.recordBackupEvent(
        kind = reason,
        destinationLabel = destinationLabel,
        payloadSha256Hex = result.payloadSha256Hex,
        sizeBytes = result.encryptedBytes.size.toLong(),
        success = true,
        detail = "Exported ${result.answerEventCount} answer event(s), ${result.submissionCount} submission(s), ${result.auditEntryCount} audit entries.",
        nowMs = result.exportedAtMs,
      )
      result
    } catch (e: Exception) {
      roomStore.recordBackupEvent(
        kind = reason,
        destinationLabel = destinationLabel,
        payloadSha256Hex = "",
        sizeBytes = 0L,
        success = false,
        detail = e.message ?: e.javaClass.simpleName,
      )
      throw e
    }
  }

  fun restoreFromStream(
    inputStream: InputStream,
    passphrase: String,
    sourceLabel: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupRestoreResult {
    return try {
      val bytes = readBoundedBytes(inputStream, BackupCodec.MAX_BACKUP_BYTES)
      val result = backupService.restoreEncryptedBackup(bytes, passphrase)
      roomStore.runWalCheckpointTruncate()
      roomStore.recordBackupEvent(
        kind = "RESTORE",
        destinationLabel = sourceLabel,
        payloadSha256Hex = result.payloadSha256Hex,
        sizeBytes = bytes.size.toLong(),
        success = true,
        detail = "Restored ${result.answerEventCount} answer event(s), ${result.submissionCount} submission(s); audit chain verified (${result.auditEntryCount}).",
      )
      result
    } catch (e: Exception) {
      roomStore.recordBackupEvent(
        kind = "RESTORE",
        destinationLabel = sourceLabel,
        payloadSha256Hex = "",
        sizeBytes = 0L,
        success = false,
        detail = e.message ?: e.javaClass.simpleName,
      )
      throw e
    }
  }

  fun exportEncryptedBackupToUri(
    context: Context,
    targetUri: Uri,
    passphrase: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
    reason: String = "MANUAL_EXPORT",
  ): BackupExportResult {
    val label = targetUri.lastPathSegment?.takeLast(48) ?: "SAF file"
    val out = context.contentResolver.openOutputStream(targetUri, "wt")
      ?: throw BackupCryptoException("Unable to open chosen backup file for writing.")
    return out.use { stream ->
      exportToStream(
        outputStream = stream,
        passphrase = passphrase,
        reason = reason,
        destinationLabel = label,
        backupService = backupService,
        roomStore = roomStore,
      )
    }
  }

  fun writeAutomaticBackupToTree(
    context: Context,
    treeUri: Uri,
    passphrase: String,
    reason: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupExportResult {
    val fileName = defaultBackupFileName(reason)
    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
      treeUri,
      DocumentsContract.getTreeDocumentId(treeUri),
    )
    val createdDocUri = DocumentsContract.createDocument(
      context.contentResolver,
      parentDocUri,
      BACKUP_MIME_TYPE,
      fileName,
    ) ?: throw BackupCryptoException("Could not create automatic backup file in selected folder.")

    val out = context.contentResolver.openOutputStream(createdDocUri, "wt")
      ?: throw BackupCryptoException("Could not open automatic backup file stream.")
    return out.use { stream ->
      val res = exportToStream(
        outputStream = stream,
        passphrase = passphrase,
        reason = reason,
        destinationLabel = fileName,
        backupService = backupService,
        roomStore = roomStore,
      )
      Log.i(TAG, "Automatic encrypted backup written ($reason, ${res.encryptedBytes.size} bytes)")
      res
    }
  }

  fun restoreEncryptedBackupFromUri(
    context: Context,
    sourceUri: Uri,
    passphrase: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupRestoreResult {
    val label = sourceUri.lastPathSegment?.takeLast(48) ?: "SAF backup"
    val input = context.contentResolver.openInputStream(sourceUri)
      ?: throw BackupCryptoException("Unable to open selected backup file for reading.")
    return input.use { stream ->
      restoreFromStream(
        inputStream = stream,
        passphrase = passphrase,
        sourceLabel = label,
        backupService = backupService,
        roomStore = roomStore,
      )
    }
  }

  private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
    val buffer = ByteArray(8192)
    val out = ByteArrayOutputStream()
    var total = 0
    while (true) {
      val read = input.read(buffer)
      if (read < 0) break
      total += read
      if (total > maxBytes) {
        throw BackupCryptoException("Backup file exceeds maximum allowed size ($maxBytes bytes).")
      }
      out.write(buffer, 0, read)
    }
    return out.toByteArray()
  }
}
