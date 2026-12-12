package com.exammaker.engine.policy

import com.exammaker.engine.crypto.LoadedTlsKeyStore
import java.util.concurrent.ConcurrentHashMap

interface Clock {
  fun nowMs(): Long
}

object SystemClock : Clock {
  override fun nowMs(): Long = System.currentTimeMillis()
}

class MutableTestClock(initialMs: Long) : Clock {
  @Volatile
  private var currentMs: Long = initialMs

  override fun nowMs(): Long = currentMs

  fun setNowMs(newMs: Long) {
    currentMs = newMs
  }

  fun advanceByMs(deltaMs: Long) {
    require(deltaMs >= 0) { "Clock cannot advance backwards" }
    currentMs += deltaMs
  }
}

/**
 * Policy interface for answers arriving after a student's personal deadline.
 *
 * Open decision (`api/openapi.yaml` x-open-questions, `QUESTIONS.md`):
 * Whether to allow a short grace window or strictly reject after deadline is undecided.
 * Default implementation rejects any new answer after `studentDeadlineMs` with `LATE_REJECTED`.
 */
interface LateAnswerPolicy {
  fun isLateAnswerAllowed(serverNowMs: Long, studentDeadlineMs: Long?): Boolean
}

object RejectAfterDeadlinePolicy : LateAnswerPolicy {
  override fun isLateAnswerAllowed(serverNowMs: Long, studentDeadlineMs: Long?): Boolean {
    if (studentDeadlineMs == null) return true
    return serverNowMs <= studentDeadlineMs
  }
}

data class RateLimitDecision(
  val allowed: Boolean,
  val retryAfterMs: Long = 0L,
)

/**
 * Fixed-window / sliding-bucket rate limiter per key (e.g. client IP or studentId).
 */
class SlidingWindowRateLimiter(
  private val maxRequests: Int,
  private val windowMs: Long,
) {
  private val buckets = ConcurrentHashMap<String, ArrayDeque<Long>>()

  fun checkAllowed(key: String, nowMs: Long): RateLimitDecision {
    val queue = buckets.computeIfAbsent(key) { ArrayDeque() }
    synchronized(queue) {
      pruneExpired(queue, nowMs)
      if (queue.size >= maxRequests) {
        val oldest = queue.first()
        val retryAfter = ((oldest + windowMs) - nowMs).coerceAtLeast(1L)
        return RateLimitDecision(allowed = false, retryAfterMs = retryAfter)
      }
      return RateLimitDecision(allowed = true)
    }
  }

  fun record(key: String, nowMs: Long) {
    val queue = buckets.computeIfAbsent(key) { ArrayDeque() }
    synchronized(queue) {
      pruneExpired(queue, nowMs)
      queue.addLast(nowMs)
    }
  }

  fun checkAndConsume(key: String, nowMs: Long): RateLimitDecision {
    val queue = buckets.computeIfAbsent(key) { ArrayDeque() }
    synchronized(queue) {
      pruneExpired(queue, nowMs)
      if (queue.size >= maxRequests) {
        val oldest = queue.first()
        val retryAfter = ((oldest + windowMs) - nowMs).coerceAtLeast(1L)
        return RateLimitDecision(allowed = false, retryAfterMs = retryAfter)
      }
      queue.addLast(nowMs)
      return RateLimitDecision(allowed = true)
    }
  }

  private fun pruneExpired(queue: ArrayDeque<Long>, nowMs: Long) {
    val cutoff = nowMs - windowMs
    while (queue.isNotEmpty() && queue.first() <= cutoff) {
      queue.removeFirst()
    }
  }

  fun clear() {
    buckets.clear()
  }
}

data class EngineSecurityConfig(
  val apiVersion: Int = 1,
  val minClientApiVersion: Int = 1,
  val serverName: String = "ExamMaker Host",
  val sessionTokenTtlMs: Long = 8 * 60 * 60 * 1000L,
  val maxFailedPinAttempts: Int = 5,
  val accountLockoutDurationMs: Long = 5 * 60 * 1000L,
  val maxFailedLoginsPerClientPerMinute: Int = 10,
  val maxAnswerBatchEvents: Int = 50,
  val maxAnswerPayloadBytes: Int = 8 * 1024,
  val maxLifecycleBatchEvents: Int = 50,
  val heartbeatDisconnectThresholdMs: Long = 30_000L,
  val loginMaxPerStudentPerMinute: Int = 12,
  val loginMaxPerClientPerMinute: Int = 60,
  val helloMaxPerClientPerMinute: Int = 120,
  val answersMaxPerSessionPerMinute: Int = 240,
  val wsConnectMaxPerClientPerMinute: Int = 60,
  val adminLoginMaxPerClientPerMinute: Int = 15,
)

/**
 * TLS server certificate & private key provider for Milestone S3 HTTPS & WSS serving.
 * Implementations MUST fail closed when persisted TLS material is missing or corrupted
 * with [allowCreate] = false.
 */
interface TlsCertificateProvider {
  fun spkiFingerprintHex(): String
  fun loadOrCreateKeyStore(allowCreate: Boolean = true): LoadedTlsKeyStore
}

/**
 * Placeholder interface for Milestone S4 encrypted backup & export.
 * TODO(Milestone S4): Implement encrypted periodic and final backups via SAF.
 */
interface BackupPort {
  fun createEncryptedBackup(passphrase: CharArray)
}
