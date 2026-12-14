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
import com.exammaker.engine.crypto.Sha256
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Coordinates zero-permission Storage Access Framework (SAF) encrypted backup exports,
 * automatic backups to a teacher-selected folder, atomic local file exports, and clean-install restores.
 *
 * Security & reliability notes:
 * - Never requests broad storage permissions; uses SAF URIs only.
 * - Never logs passphrases, decrypted contents, or backup payloads.
 * - Encrypts and verifies backup payloads BEFORE opening/truncating SAF destinations or creating files.
 * - Enforces [BackupCodec.MAX_BACKUP_BYTES] before buffering backup files in memory.
 * - Runs post-restore SQLite integrity, foreign-key, and audit chain verification before acknowledging success.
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
      writePreEncryptedToStream(
        result = result,
        outputStream = outputStream,
        reason = reason,
        destinationLabel = destinationLabel,
        roomStore = roomStore,
      )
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

  /**
   * Exports an encrypted backup to a local [targetFile] atomically:
   * 1. Generates and encrypts the full backup in memory first (fail-closed before touching disk).
   * 2. Writes to a sibling `.tmp` file, flushes, and calls `fd.sync()`.
   * 3. Verifies exact written byte length and SHA-256 digest on disk.
   * 4. Atomically replaces [targetFile], cleaning up `.tmp` on any failure so no partial file is ever exposed.
   */
  fun exportToFileAtomically(
    targetFile: File,
    passphrase: String,
    reason: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupExportResult {
    val label = targetFile.name.takeLast(48).ifBlank { "backup.exmbak" }
    val parent = targetFile.parentFile
      ?: throw BackupCryptoException("Invalid backup destination path.")
    if (!parent.exists() && !parent.mkdirs()) {
      val err = IOException("Could not create backup directory: ${parent.name}")
      recordFailure(roomStore, reason, label, err)
      throw err
    }

    val tempFile = File(parent, "${targetFile.name}.${System.nanoTime()}.tmp")
    return try {
      val result = backupService.exportEncryptedBackup(passphrase = passphrase, reason = reason)
      val expectedBytesSha = Sha256.hashHex(result.encryptedBytes)

      FileOutputStream(tempFile).use { fos ->
        fos.write(result.encryptedBytes)
        fos.flush()
        fos.fd.sync()
      }

      if (tempFile.length() != result.encryptedBytes.size.toLong()) {
        throw IOException("Written backup file size mismatch (expected ${result.encryptedBytes.size}, got ${tempFile.length()}).")
      }
      val writtenSha = Sha256.hashHex(tempFile.readBytes())
      if (writtenSha != expectedBytesSha) {
        throw IOException("Written backup file checksum mismatch after fsync.")
      }

      if (targetFile.exists() && !targetFile.delete()) {
        throw IOException("Could not replace existing backup file.")
      }
      if (!tempFile.renameTo(targetFile)) {
        throw IOException("Atomic rename of backup file failed.")
      }

      roomStore.recordBackupEvent(
        kind = reason,
        destinationLabel = label,
        payloadSha256Hex = result.payloadSha256Hex,
        sizeBytes = result.encryptedBytes.size.toLong(),
        success = true,
        detail = "Exported ${result.answerEventCount} answer event(s), ${result.submissionCount} submission(s), ${result.auditEntryCount} audit entries.",
        nowMs = result.exportedAtMs,
      )
      result
    } catch (e: Exception) {
      tempFile.delete()
      recordFailure(roomStore, reason, label, e)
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
    val chars = passphrase.toCharArray()
    return try {
      restoreFromStream(
        inputStream = inputStream,
        passphrase = chars,
        sourceLabel = sourceLabel,
        backupService = backupService,
        roomStore = roomStore,
      )
    } finally {
      chars.fill('\u0000')
    }
  }

  fun restoreFromStream(
    inputStream: InputStream,
    passphrase: CharArray,
    sourceLabel: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupRestoreResult {
    return try {
      val bytes = readBoundedBytes(inputStream, BackupCodec.MAX_BACKUP_BYTES)
      val result = backupService.restoreEncryptedBackup(bytes, passphrase)
      roomStore.runWalCheckpointTruncate()
      val postReport = roomStore.runIntegrityAndRecoveryCheck()
      if (!postReport.isHealthy) {
        throw BackupCryptoException(
          "Post-restore database verification failed: ${postReport.issues.joinToString("; ")}",
        )
      }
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
      recordFailure(roomStore, "RESTORE", sourceLabel, e)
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
    val chars = passphrase.toCharArray()
    return try {
      exportEncryptedBackupToUri(
        context = context,
        targetUri = targetUri,
        passphrase = chars,
        backupService = backupService,
        roomStore = roomStore,
        reason = reason,
      )
    } finally {
      chars.fill('\u0000')
    }
  }

  fun exportEncryptedBackupToUri(
    context: Context,
    targetUri: Uri,
    passphrase: CharArray,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
    reason: String = "MANUAL_EXPORT",
  ): BackupExportResult {
    val label = targetUri.lastPathSegment?.takeLast(48) ?: "SAF file"
    return try {
      // Encrypt and verify audit integrity BEFORE opening/truncating the destination URI.
      val result = backupService.exportEncryptedBackup(passphrase = passphrase, reason = reason)
      val out = context.contentResolver.openOutputStream(targetUri, "wt")
        ?: throw BackupCryptoException("Unable to open chosen backup file for writing.")
      out.use { stream ->
        writePreEncryptedToStream(
          result = result,
          outputStream = stream,
          reason = reason,
          destinationLabel = label,
          roomStore = roomStore,
        )
      }
    } catch (e: Exception) {
      recordFailure(roomStore, reason, label, e)
      throw e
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
    val chars = passphrase.toCharArray()
    return try {
      writeAutomaticBackupToTree(
        context = context,
        treeUri = treeUri,
        passphrase = chars,
        reason = reason,
        backupService = backupService,
        roomStore = roomStore,
      )
    } finally {
      chars.fill('\u0000')
    }
  }

  fun writeAutomaticBackupToTree(
    context: Context,
    treeUri: Uri,
    passphrase: CharArray,
    reason: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupExportResult {
    val fileName = defaultBackupFileName(reason)
    var createdDocUri: Uri? = null
    return try {
      // Encrypt and verify BEFORE creating any document in the teacher's backup folder.
      val result = backupService.exportEncryptedBackup(passphrase = passphrase, reason = reason)
      val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
        treeUri,
        DocumentsContract.getTreeDocumentId(treeUri),
      )
      val docUri = DocumentsContract.createDocument(
        context.contentResolver,
        parentDocUri,
        BACKUP_MIME_TYPE,
        fileName,
      ) ?: throw BackupCryptoException("Could not create automatic backup file in selected folder.")
      createdDocUri = docUri

      val out = context.contentResolver.openOutputStream(docUri, "wt")
        ?: throw BackupCryptoException("Could not open automatic backup file stream.")
      out.use { stream ->
        val res = writePreEncryptedToStream(
          result = result,
          outputStream = stream,
          reason = reason,
          destinationLabel = fileName,
          roomStore = roomStore,
        )
        Log.i(TAG, "Automatic encrypted backup written ($reason, ${res.encryptedBytes.size} bytes)")
        res
      }
    } catch (e: Exception) {
      createdDocUri?.let { orphanUri ->
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, orphanUri) }
      }
      recordFailure(roomStore, reason, fileName, e)
      throw e
    }
  }

  fun restoreEncryptedBackupFromUri(
    context: Context,
    sourceUri: Uri,
    passphrase: String,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupRestoreResult {
    val chars = passphrase.toCharArray()
    return try {
      restoreEncryptedBackupFromUri(
        context = context,
        sourceUri = sourceUri,
        passphrase = chars,
        backupService = backupService,
        roomStore = roomStore,
      )
    } finally {
      chars.fill('\u0000')
    }
  }

  fun restoreEncryptedBackupFromUri(
    context: Context,
    sourceUri: Uri,
    passphrase: CharArray,
    backupService: ExamBackupService,
    roomStore: RoomExamStore,
  ): BackupRestoreResult {
    val label = sourceUri.lastPathSegment?.takeLast(48) ?: "SAF backup"
    val input = context.contentResolver.openInputStream(sourceUri)
    if (input == null) {
      val err = BackupCryptoException("Unable to open selected backup file for reading.")
      recordFailure(roomStore, "RESTORE", label, err)
      throw err
    }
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

  private fun writePreEncryptedToStream(
    result: BackupExportResult,
    outputStream: OutputStream,
    reason: String,
    destinationLabel: String,
    roomStore: RoomExamStore,
  ): BackupExportResult {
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
    return result
  }

  private fun recordFailure(
    roomStore: RoomExamStore,
    kind: String,
    destinationLabel: String,
    error: Exception,
  ) {
    runCatching {
      roomStore.recordBackupEvent(
        kind = kind,
        destinationLabel = destinationLabel,
        payloadSha256Hex = "",
        sizeBytes = 0L,
        success = false,
        detail = error.message ?: error.javaClass.simpleName,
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
