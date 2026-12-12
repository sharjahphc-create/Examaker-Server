package com.example.host.crypto

import android.content.Context
import com.exammaker.engine.model.AdminPasswordRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
private data class PersistedAdminPasswordPayload(
  val adminId: String,
  val passwordSaltHex: String,
  val passwordHashHex: String,
  val failedAttempts: Int = 0,
  val lockoutUntilMs: Long? = null,
  val updatedAtMs: Long,
)

/**
 * Atomic file store for the teacher's first-run PBKDF2 admin password hash & lockout counters.
 * Stores ONLY salted PBKDF2-HMAC-SHA256 hash + salt + lockout metadata — NEVER plaintext passwords.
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
    } catch (_: Exception) {
      return null
    }
    return try {
      val payload = json.decodeFromString(PersistedAdminPasswordPayload.serializer(), raw)
      AdminPasswordRecord(
        adminId = payload.adminId,
        passwordSaltHex = payload.passwordSaltHex,
        passwordHashHex = payload.passwordHashHex,
        failedAttempts = payload.failedAttempts,
        lockoutUntilMs = payload.lockoutUntilMs,
        updatedAtMs = payload.updatedAtMs,
      )
    } catch (_: Exception) {
      null
    }
  }

  @Synchronized
  fun write(record: AdminPasswordRecord) {
    val parent = storageFile.parentFile ?: error("Invalid admin password storage path")
    if (!parent.exists()) {
      parent.mkdirs()
    }
    val payload = PersistedAdminPasswordPayload(
      adminId = record.adminId,
      passwordSaltHex = record.passwordSaltHex,
      passwordHashHex = record.passwordHashHex,
      failedAttempts = record.failedAttempts,
      lockoutUntilMs = record.lockoutUntilMs,
      updatedAtMs = record.updatedAtMs,
    )
    val encoded = json.encodeToString(PersistedAdminPasswordPayload.serializer(), payload)
    val tmp = File(parent, "${storageFile.name}.tmp")
    tmp.writeText(encoded, Charsets.UTF_8)
    if (storageFile.exists()) {
      storageFile.delete()
    }
    if (!tmp.renameTo(storageFile)) {
      tmp.writeText(encoded, Charsets.UTF_8)
      storageFile.writeText(encoded, Charsets.UTF_8)
      tmp.delete()
    }
  }

  companion object {
    const val RELATIVE_STORAGE_PATH = "exammaker/admin_password.json"
  }
}
