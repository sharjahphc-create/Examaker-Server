package com.example.host.server

import com.exammaker.engine.ExamEngine
import com.exammaker.engine.LiveDispatchEvent
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.model.LiveServerMessage
import com.exammaker.engine.model.StudentSession
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates active WSS `/v1/live` connections and pushes [LiveServerMessage] frames:
 * - `time.sync` on connect + periodically
 * - `exam.status` on connect + whenever exam status or student deadline changes
 * - `session.revoked` followed by WebSocket close when a session is replaced or marked "Not me"
 *
 * Security hardening (`SEC-P2.1-04`):
 * - Enforces per-session ([maxConnectionsPerSession]) and global ([maxTotalConnections]) caps.
 * - Periodically re-verifies session expiration and revocation on every `time.sync` tick.
 * - Gates `teacher.message` delivery on confirmed student identity while keeping `exam.status`
 *   compatible for pre-confirm student clients.
 *
 * REST (`/v1/session/state`, `/v1/heartbeat`) remains the source of truth.
 */
class LiveWebSocketHub(
  private val engineProvider: () -> ExamEngine,
  private val timeSyncIntervalMs: Long = DEFAULT_TIME_SYNC_INTERVAL_MS,
  private val maxConnectionsPerSession: Int = DEFAULT_MAX_CONNECTIONS_PER_SESSION,
  private val maxTotalConnections: Int = DEFAULT_MAX_TOTAL_CONNECTIONS,
) {
  constructor(
    engine: ExamEngine,
    timeSyncIntervalMs: Long = DEFAULT_TIME_SYNC_INTERVAL_MS,
    maxConnectionsPerSession: Int = DEFAULT_MAX_CONNECTIONS_PER_SESSION,
    maxTotalConnections: Int = DEFAULT_MAX_TOTAL_CONNECTIONS,
  ) : this({ engine }, timeSyncIntervalMs, maxConnectionsPerSession, maxTotalConnections)

  private data class ConnectionEntry(
    val connectionId: String,
    val sessionId: String,
    val studentId: String,
    val connectedAtNs: Long,
    val socket: DefaultWebSocketServerSession,
  )

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connections = ConcurrentHashMap<String, ConnectionEntry>()
  private val registrationLock = Any()

  fun activeConnectionCount(): Int = connections.size

  suspend fun handleConnection(
    session: StudentSession,
    socket: DefaultWebSocketServerSession,
  ) {
    val connectionId = UUID.randomUUID().toString()
    val entry = ConnectionEntry(
      connectionId = connectionId,
      sessionId = session.sessionId,
      studentId = session.studentId,
      connectedAtNs = System.nanoTime(),
      socket = socket,
    )

    val evictedEntries = mutableListOf<ConnectionEntry>()
    val rejectedForGlobalCap = synchronized(registrationLock) {
      val sameSession = connections.values
        .filter { it.sessionId == session.sessionId }
        .sortedBy { it.connectedAtNs }
      val evictCount = (sameSession.size - maxConnectionsPerSession + 1).coerceAtLeast(0)
      if (evictCount > 0) {
        val toEvict = sameSession.take(evictCount)
        for (old in toEvict) {
          connections.remove(old.connectionId)
          evictedEntries.add(old)
        }
      }
      if (connections.size >= maxTotalConnections) {
        true
      } else {
        connections[connectionId] = entry
        false
      }
    }

    for (old in evictedEntries) {
      try {
        old.socket.close(
          CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Replaced by newer connection"),
        )
      } catch (_: Exception) {
      }
    }

    if (rejectedForGlobalCap) {
      try {
        socket.close(
          CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Server connection limit reached"),
        )
      } catch (_: Exception) {
      }
      return
    }

    val engine = engineProvider()
    val initialMessages = engine.buildLiveInitialMessages(session)
    for (msg in initialMessages) {
      if (!sendMessage(socket, msg)) {
        connections.remove(connectionId)
        return
      }
    }

    val tickerJob: Job = socket.launch {
      while (isActive) {
        delay(timeSyncIntervalMs)
        val currentEngine = engineProvider()
        if (!currentEngine.isLiveSessionActive(session.sessionId)) {
          connections.remove(connectionId)
          try {
            socket.close(
              CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session expired or revoked"),
            )
          } catch (_: Exception) {
          }
          break
        }
        val ok = sendMessage(
          socket,
          LiveServerMessage.TimeSync(serverTimeMs = currentEngine.currentTimeMs()),
        )
        if (!ok) break
      }
    }

    try {
      for (frame in socket.incoming) {
        // Server-to-client live stream; ignore ping/pong/text noise cleanly while keeping connection open.
        if (frame is Frame.Close) break
      }
    } finally {
      tickerJob.cancel()
      connections.remove(connectionId)
    }
  }

  fun dispatch(event: LiveDispatchEvent) {
    if (connections.isEmpty()) return
    when (event) {
      is LiveDispatchEvent.ExamStatusBroadcast -> {
        val engine = engineProvider()
        val snapshot = connections.values.toList()
        scope.launch {
          for (entry in snapshot) {
            if (!engine.isLiveSessionActive(entry.sessionId)) {
              closeExpiredOrRevokedEntry(entry)
              continue
            }
            val deadline = engine.resolveStudentDeadlineMs(entry.studentId)
            val msg = LiveServerMessage.ExamStatusChanged(
              status = event.status,
              studentDeadlineMs = deadline,
              serverTimeMs = event.serverTimeMs,
            )
            sendMessage(entry.socket, msg)
          }
        }
      }

      is LiveDispatchEvent.StudentDeadlineUpdated -> {
        val engine = engineProvider()
        val snapshot = connections.values.filter { it.studentId == event.studentId }
        scope.launch {
          val msg = LiveServerMessage.ExamStatusChanged(
            status = event.status,
            studentDeadlineMs = event.studentDeadlineMs,
            serverTimeMs = event.serverTimeMs,
          )
          for (entry in snapshot) {
            if (!engine.isLiveSessionActive(entry.sessionId)) {
              closeExpiredOrRevokedEntry(entry)
              continue
            }
            sendMessage(entry.socket, msg)
          }
        }
      }

      is LiveDispatchEvent.SessionRevoked -> {
        val matching = connections.values.filter { it.sessionId == event.sessionId }
        scope.launch {
          val msg = LiveServerMessage.SessionRevoked(reason = event.reason)
          for (entry in matching) {
            sendMessage(entry.socket, msg)
            connections.remove(entry.connectionId)
            try {
              entry.socket.close(
                CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session revoked: ${event.reason}"),
              )
            } catch (_: Exception) {
            }
          }
        }
      }

      is LiveDispatchEvent.TeacherMessageBroadcast -> {
        val engine = engineProvider()
        val snapshot = connections.values.toList()
        scope.launch {
          val msg = LiveServerMessage.TeacherMessage(
            messageSeq = event.record.messageSeq,
            text = event.record.text,
            severity = event.record.severity,
            sentAtMs = event.record.sentAtMs,
          )
          for (entry in snapshot) {
            if (!engine.isLiveSessionActive(entry.sessionId)) {
              closeExpiredOrRevokedEntry(entry)
              continue
            }
            // Only push teacher messages to sessions that have confirmed their identity (SEC-P2.1-04).
            if (
              engine.isSessionIdentityConfirmed(entry.sessionId) &&
              engine.isMessageVisibleToStudent(event.record, entry.studentId)
            ) {
              sendMessage(entry.socket, msg)
            }
          }
        }
      }
    }
  }

  fun closeAll() {
    val snapshot = connections.values.toList()
    connections.clear()
    scope.launch {
      for (entry in snapshot) {
        try {
          entry.socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopping"))
        } catch (_: Exception) {
        }
      }
    }
    scope.cancel()
  }

  private suspend fun closeExpiredOrRevokedEntry(entry: ConnectionEntry) {
    connections.remove(entry.connectionId)
    try {
      entry.socket.close(
        CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session expired or revoked"),
      )
    } catch (_: Exception) {
    }
  }

  private suspend fun sendMessage(
    socket: DefaultWebSocketServerSession,
    message: LiveServerMessage,
  ): Boolean {
    return try {
      val jsonText = CanonicalJson.wireJson.encodeToString(LiveServerMessage.serializer(), message)
      socket.send(Frame.Text(jsonText))
      true
    } catch (_: Exception) {
      false
    }
  }

  companion object {
    const val DEFAULT_TIME_SYNC_INTERVAL_MS = 15_000L
    const val DEFAULT_MAX_CONNECTIONS_PER_SESSION = 2
    const val DEFAULT_MAX_TOTAL_CONNECTIONS = 400
  }
}
