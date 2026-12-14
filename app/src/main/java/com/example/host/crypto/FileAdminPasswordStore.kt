package com.example.host.crypto

import android.content.Context
import android.os.Build
import com.exammaker.engine.model.AdminPasswordRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AdminCredentialStorageException(
  message: String,
  cause: Throwable? = null,
) : IllegalStateException(message, cause)

@Serializable
private data class PersistedAdminPasswordPayload(
  val adminId: String,
  val passwordSaltHex: String,
  val passwordHashHex: String,
  val failedAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val updatedAtMs: Long,
  val kdfAlgorithm: String = AdminPasswordRecord.DEFAULT_KDF_ALGORITHM,
  val kdfIterations: Int = AdminPasswordRecord.LEGACY_KDF_ITERATIONS,
)

/**
 * Atomic, fail-closed file store for the teacher's PBKDF2 admin password hash & lockout counters.
 * Stores ONLY salted PBKDF2-HMAC-SHA256 hash + salt + lockout metadata — NEVER plaintext passwords.
 *
 * Security properties (`SEC-P2.1-05`):
 * - Fail-closed: if the file exists on disk but is unreadable, truncated, or corrupted, [read]
 *   throws [AdminCredentialStorageException] instead of returning `null` (which would falsely
 *   re-open first-run password setup).
 * - Crash-safe atomic write: writes to a temp file, calls `fd.sync()`, sets owner-only (`0600`)
 *   permissions, and atomically replaces the target file without deleting the previous file first.
 */
class FileAdminPasswordStore(
  context: Context,
  private val storageFile: File = File(context.applicationContext.filesDir, RELATIVE_STORAGE_PATH),
) {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  @Synchronized
  fun read(): AdminPasswordRecord? {
    if (!storageFile.exists()) return null
    val raw = try {
      storageFile.readText(Charsets.UTF_8)
    } catch (e: Exception) {
      throw AdminCredentialStorageException(
        "Admin password file exists but could not be read (fail-closed).",
        e,
      )
    }
    if (raw.isBlank()) {
      throw AdminCredentialStorageException(
        "Admin password file is empty or truncated (fail-closed).",
      )
    }
    val payload = try {
      json.decodeFromString(PersistedAdminPasswordPayload.serializer(), raw)
    } catch (e: Exception) {
      throw AdminCredentialStorageException(
        "Admin password file is corrupted and cannot be parsed (fail-closed).",
        e,
      )
    }
    if (payload.adminId.isBlank() || payload.passwordSaltHex.isBlank() || payload.passwordHashHex.isBlank()) {
      throw AdminCredentialStorageException(
        "Admin password file is missing required credential fields (fail-closed).",
      )
    }
    if (
      payload.kdfAlgorithm != AdminPasswordRecord.DEFAULT_KDF_ALGORITHM ||
      payload.kdfIterations !in 1_000..2_000_000
    ) {
      throw AdminCredentialStorageException(
        "Admin password file has unsupported or invalid KDF metadata (fail-closed).",
      )
    }
    return AdminPasswordRecord(
      adminId = payload.adminId,
      passwordSaltHex = payload.passwordSaltHex,
      passwordHashHex = payload.passwordHashHex,
      failedAttempts = payload.failedAttempts,
      lockoutUntilMs = payload.lockoutUntilMs,
      updatedAtMs = payload.updatedAtMs,
      kdfAlgorithm = payload.kdfAlgorithm,
      kdfIterations = payload.kdfIterations,
    )
  }

  @Synchronized
  fun write(record: AdminPasswordRecord) {
    val parent = storageFile.parentFile ?: error("Invalid admin password storage path")
    if (!parent.exists() && !parent.mkdirs()) {
      throw AdminCredentialStorageException("Could not create directory for admin password store.")
    }
    val payload = PersistedAdminPasswordPayload(
      adminId = record.adminId,
      passwordSaltHex = record.passwordSaltHex,
      passwordHashHex = record.passwordHashHex,
      failedAttempts = record.failedAttempts,
      lockoutUntilMs = record.lockoutUntilMs,
      updatedAtMs = record.updatedAtMs,
      kdfAlgorithm = record.kdfAlgorithm,
      kdfIterations = record.kdfIterations,
    )
    val encodedBytes = json.encodeToString(PersistedAdminPasswordPayload.serializer(), payload)
      .toByteArray(Charsets.UTF_8)
    val tmp = File(parent, "${storageFile.name}.tmp")
    try {
      FileOutputStream(tmp).use { fos ->
        fos.write(encodedBytes)
        fos.flush()
        fos.fd.sync()
      }
      applyOwnerOnlyPermissions(tmp)

      val replaced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
          Files.move(
            tmp.toPath(),
            storageFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
          )
          true
        } catch (_: Exception) {
          Files.move(
            tmp.toPath(),
            storageFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
          )
          true
        }
      } else {
        // On Android Linux (ext4/f2fs), rename(2) atomically replaces an existing destination file
        // without deleting storageFile first.
        tmp.renameTo(storageFile)
      }

      if (!replaced) {
        throw AdminCredentialStorageException("Atomic replace of admin password file failed.")
      }
      applyOwnerOnlyPermissions(storageFile)
    } catch (e: AdminCredentialStorageException) {
      runCatching { tmp.delete() }
      throw e
    } catch (e: Exception) {
      runCatching { tmp.delete() }
      throw AdminCredentialStorageException("Failed to persist admin password record.", e)
    }
  }

  private fun applyOwnerOnlyPermissions(file: File) {
    runCatching {
      file.setReadable(false, false)
      file.setWritable(false, false)
      file.setExecutable(false, false)
      file.setReadable(true, true)
      file.setWritable(true, true)
    }
  }

  companion object {
    const val RELATIVE_STORAGE_PATH = "exammaker/admin_password.json"
  }
}
