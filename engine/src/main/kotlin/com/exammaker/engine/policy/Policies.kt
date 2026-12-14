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
 * Sliding-window rate limiter per key (e.g. client IP, sessionId, or studentId) with bounded
 * bucket capacity and periodic stale-key eviction to prevent heap exhaustion under key-churn
 * floods (`SEC-P2.1-03`).
 */
class SlidingWindowRateLimiter(
  private val maxRequests: Int,
  private val windowMs: Long,
  private val maxKeys: Int = DEFAULT_MAX_KEYS,
) {
  init {
    require(maxRequests > 0) { "maxRequests must be > 0" }
    require(windowMs > 0L) { "windowMs must be > 0" }
    require(maxKeys > 0) { "maxKeys must be > 0" }
  }

  private val buckets = ConcurrentHashMap<String, ArrayDeque<Long>>()
  private val opCounter = java.util.concurrent.atomic.AtomicInteger(0)

  fun checkAllowed(key: String, nowMs: Long): RateLimitDecision {
    maybeEvict(nowMs)
    val queue = buckets[key] ?: return RateLimitDecision(allowed = true)
    synchronized(queue) {
      pruneExpired(queue, nowMs)
      if (queue.isEmpty()) {
        buckets.remove(key, queue)
        return RateLimitDecision(allowed = true)
      }
      if (queue.size >= maxRequests) {
        val oldest = queue.first()
        val retryAfter = ((oldest + windowMs) - nowMs).coerceAtLeast(1L)
        return RateLimitDecision(allowed = false, retryAfterMs = retryAfter)
      }
      return RateLimitDecision(allowed = true)
    }
  }

  fun record(key: String, nowMs: Long) {
    maybeEvict(nowMs, forceIfAtCapacity = !buckets.containsKey(key))
    val queue = buckets.computeIfAbsent(key) { ArrayDeque() }
    synchronized(queue) {
      pruneExpired(queue, nowMs)
      queue.addLast(nowMs)
    }
  }

  fun checkAndConsume(key: String, nowMs: Long): RateLimitDecision {
    maybeEvict(nowMs, forceIfAtCapacity = !buckets.containsKey(key))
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

  fun trackedKeyCount(): Int = buckets.size

  private fun maybeEvict(nowMs: Long, forceIfAtCapacity: Boolean = false) {
    val periodic = (opCounter.incrementAndGet() and (EVICTION_SWEEP_INTERVAL - 1)) == 0
    val overCapacity = forceIfAtCapacity && buckets.size >= maxKeys
    if (!periodic && !overCapacity) return

    // Phase 1: remove expired/empty buckets
    val iterator = buckets.entries.iterator()
    while (iterator.hasNext()) {
      val (k, q) = iterator.next()
      synchronized(q) {
        pruneExpired(q, nowMs)
        if (q.isEmpty()) {
          buckets.remove(k, q)
        }
      }
    }

    // Phase 2: if still at/above maxKeys, evict oldest-activity entries to maintain strict cap
    if (buckets.size >= maxKeys) {
      val targetSize = (maxKeys * 3 / 4).coerceAtLeast(1)
      val toEvict = (buckets.size - targetSize).coerceAtLeast(1)
      val candidates = ArrayList<Pair<String, Long>>(buckets.size)
      for ((k, q) in buckets.entries) {
        val lastTs = synchronized(q) { q.lastOrNull() ?: Long.MIN_VALUE }
        candidates.add(k to lastTs)
      }
      candidates.sortBy { it.second }
      var evicted = 0
      for ((k, _) in candidates) {
        if (evicted >= toEvict) break
        if (buckets.remove(k) != null) {
          evicted++
        }
      }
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

  companion object {
    const val DEFAULT_MAX_KEYS = 4_096
    private const val EVICTION_SWEEP_INTERVAL = 128 // power of two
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
  val lifecycleEventsMaxPerSessionPerMinute: Int = 30,
  val heartbeatMaxPerSessionPerMinute: Int = 30,
  val examFetchMaxPerSessionPerMinute: Int = 30,
  val assetFetchMaxPerSessionPerMinute: Int = 60,
  val submissionMaxPerSessionPerMinute: Int = 20,
  val messagesFetchMaxPerSessionPerMinute: Int = 60,
  val sessionMutationMaxPerSessionPerMinute: Int = 30,
  val adminPasswordChangeMaxPerAdminPerMinute: Int = 10,
  val teacherHeavyReadMaxPerAdminPerMinute: Int = 60,
)

/**
 * TLS server certificate & private key provider for Milestone S3 HTTPS & WSS serving.
 * Implementations MUST fail closed when persisted TLS material is missing or corrupted
 * with [allowCreate] = false.
 */
interface TlsCertificateProvider {
  fun spkiFingerprintHex(): String
  fun loadOrCreateKeyStore(allowCreate: Boolean = true): LoadedTlsKeyStore
  fun inspectCertificateHealth(
    bindIp: String? = null,
    warningWindowDays: Int = com.exammaker.engine.crypto.TlsServerMaterial.DEFAULT_EXPIRY_WARNING_DAYS,
  ): com.exammaker.engine.crypto.TlsCertificateHealth? = null
  fun rotateCertificate(): LoadedTlsKeyStore =
    throw UnsupportedOperationException("Certificate rotation is not supported by this provider.")
}

/**
 * Placeholder interface for Milestone S4 encrypted backup & export.
 * TODO(Milestone S4): Implement encrypted periodic and final backups via SAF.
 */
interface BackupPort {
  fun createEncryptedBackup(passphrase: CharArray)
}
