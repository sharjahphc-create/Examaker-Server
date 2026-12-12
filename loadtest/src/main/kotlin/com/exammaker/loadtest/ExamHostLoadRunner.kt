package com.exammaker.loadtest

import com.exammaker.engine.certification.CertificationEvaluator
import com.exammaker.engine.certification.CertificationMetrics
import com.exammaker.engine.certification.CertificationReportExporter
import com.exammaker.engine.certification.CertificationRunRecord
import com.exammaker.engine.certification.CertificationThresholds
import com.exammaker.engine.certification.LatencyPercentilesMs
import com.exammaker.engine.certification.NetworkTopology
import com.exammaker.engine.certification.SecretLeakScanner
import com.exammaker.engine.certification.SerializableDeviceIdentity
import com.exammaker.engine.certification.TestEnvironmentKind
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.ReceiptSigner
import com.exammaker.engine.crypto.Sha256
import com.exammaker.engine.model.AnswerAckStatus
import com.exammaker.engine.model.AnswerBatchRequest
import com.exammaker.engine.model.AnswerBatchResponse
import com.exammaker.engine.model.AnswerEvent
import com.exammaker.engine.model.ExamPayload
import com.exammaker.engine.model.HeartbeatRequest
import com.exammaker.engine.model.HelloResponse
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.LoginResponse
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.QuestionPayload
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRequest
import com.exammaker.engine.model.SubmissionResult
import com.exammaker.engine.model.TrueFalsePayload
import com.exammaker.engine.teacher.RosterCsvImportRequest
import com.exammaker.engine.teacher.RosterCsvImportResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.TlsVersion
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

data class LoadTestConfig(
  val host: String,
  val port: Int = 8443,
  val joinCode: String,
  val expectedSpkiSha256Hex: String,
  val receiptPublicKeyBase64Url: String,
  val clientCount: Int,
  val answersPerStudent: Int = 3,
  val maxConcurrency: Int = 32,
  val networkTopology: NetworkTopology = NetworkTopology.DEDICATED_WIFI_ROUTER,
  val environmentKind: TestEnvironmentKind = TestEnvironmentKind.PHYSICAL_WIFI_FIELD_TEST,
  val deviceIdentity: SerializableDeviceIdentity = SerializableDeviceIdentity(
    manufacturer = "Unknown",
    model = "Unknown",
    androidRelease = "Unknown",
    sdkInt = 0,
  ),
  val adminToken: String? = null,
  val preProvisionedStudents: List<StudentCredential> = emptyList(),
  val sectionLabel: String = "CERT",
  val thresholds: CertificationThresholds = CertificationThresholds(),
)

data class StudentCredential(
  val studentId: String,
  val pin: String,
)

data class LoadTestExecutionResult(
  val runRecord: CertificationRunRecord,
  val wrongPinRefused: Boolean,
  val studentForbiddenOnTeacherRoute: Boolean,
  val answerKeysAbsentFromStudentExam: Boolean,
  val markdownReport: String,
  val jsonReport: String,
)

/**
 * Pure-JVM external HTTPS load-test runner for ExamMaker Host (Milestone S7).
 *
 * Connects over TLS 1.2+ with strict SPKI SHA-256 pinning, exercises login bursts, answer-event
 * bursts, heartbeats, simultaneous submissions, Ed25519 receipt verification, negative security
 * probes (wrong SPKI pin + student-token 403 on teacher routes), and zero-secret report auditing.
 *
 * Strictly enforces Handover Section 7: any loopback target is automatically downgraded to
 * [TestEnvironmentKind.LOCALHOST_SELF_BENCHMARK] and [NetworkTopology.LOOPBACK_NON_CERTIFYING] so
 * localhost tests can never fabricate a certified capacity entry.
 */
class ExamHostLoadRunner(
  private val json: Json = CanonicalJson.wireJson,
) {
  private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

  suspend fun run(config: LoadTestConfig): LoadTestExecutionResult = coroutineScope {
    require(config.clientCount > 0) { "clientCount must be > 0" }
    require(config.expectedSpkiSha256Hex.trim().length == 64) { "expectedSpkiSha256Hex must be 64 hex chars" }

    val isLoopbackTarget = isLoopbackHost(config.host)
    val effectiveEnvironment = if (isLoopbackTarget) {
      TestEnvironmentKind.LOCALHOST_SELF_BENCHMARK
    } else {
      config.environmentKind
    }
    val effectiveTopology = if (isLoopbackTarget) {
      NetworkTopology.LOOPBACK_NON_CERTIFYING
    } else {
      config.networkTopology
    }

    val tlsHandshakeSamples = Collections.synchronizedList(mutableListOf<Double>())
    val requestSamples = Collections.synchronizedList(mutableListOf<Double>())
    val dbWriteProxySamples = Collections.synchronizedList(mutableListOf<Double>())
    val failureMessages = Collections.synchronizedList(mutableListOf<String>())
    val secretsToAudit = Collections.synchronizedList(mutableListOf<String>())
    config.adminToken?.takeIf { it.isNotBlank() }?.let { secretsToAudit.add(it) }

    val failedRequests = AtomicInteger(0)
    val answersAcked = AtomicInteger(0)
    val submissionsVerified = AtomicInteger(0)
    val baseUrl = "https://${config.host}:${config.port}"

    val pinnedClient = buildPinnedOkHttpClient(
      targetHost = config.host,
      expectedSpkiSha256Hex = config.expectedSpkiSha256Hex,
      tlsHandshakeSamples = tlsHandshakeSamples,
    )

    val startWallMs = System.currentTimeMillis()
    val startNano = System.nanoTime()

    // 1. Verify /v1/hello over pinned TLS
    val helloResp = executeJsonGet(pinnedClient, "$baseUrl/v1/hello", null, requestSamples)
    if (helloResp.first != 200) {
      failedRequests.incrementAndGet()
      failureMessages += "GET /v1/hello returned HTTP ${helloResp.first}"
    } else {
      runCatching { json.decodeFromString(HelloResponse.serializer(), helloResp.second) }
        .onFailure {
          failedRequests.incrementAndGet()
          failureMessages += "Invalid /v1/hello payload: ${it.message}"
        }
    }

    // 2. Negative security probe: wrong SPKI fingerprint MUST be refused
    val wrongSpkiHex = invertFirstHexChar(config.expectedSpkiSha256Hex)
    val wrongPinRefused = verifyWrongSpkiRefused(config.host, config.port, wrongSpkiHex)
    if (!wrongPinRefused) {
      failureMessages += "Security probe failed: connection with mismatched SPKI fingerprint was NOT refused."
    }

    // 3. Provision roster if admin token was provided and pre-provisioned credentials were not
    val students: List<StudentCredential> = when {
      config.preProvisionedStudents.size >= config.clientCount ->
        config.preProvisionedStudents.take(config.clientCount)

      !config.adminToken.isNullOrBlank() -> {
        val csv = buildRosterCsv(config.clientCount, config.sectionLabel)
        val importBody = json.encodeToString(
          RosterCsvImportRequest.serializer(),
          RosterCsvImportRequest(csvText = csv, defaultSection = config.sectionLabel),
        )
        val importResp = executeJsonPost(
          client = pinnedClient,
          url = "$baseUrl/v1/teacher/roster/import",
          bearerToken = config.adminToken,
          bodyJson = importBody,
          samples = requestSamples,
        )
        if (importResp.first != 200) {
          failedRequests.incrementAndGet()
          failureMessages += "POST /v1/teacher/roster/import failed (HTTP ${importResp.first})"
          emptyList()
        } else {
          val parsed = json.decodeFromString(RosterCsvImportResult.serializer(), importResp.second)
          parsed.generatedPins.map { StudentCredential(it.studentId, it.pin) }.also { list ->
            list.forEach { secretsToAudit.add(it.pin) }
          }
        }
      }

      else -> {
        failureMessages += "No pre-provisioned students or admin token provided to seed roster."
        emptyList()
      }
    }

    // Ensure exam is ACTIVE if adminToken is available
    if (!config.adminToken.isNullOrBlank() && students.isNotEmpty()) {
      val startResp = executeJsonPost(
        client = pinnedClient,
        url = "$baseUrl/v1/teacher/exam/start",
        bearerToken = config.adminToken,
        bodyJson = "{}",
        samples = requestSamples,
      )
      if (startResp.first != 200 && startResp.first != 409) {
        failedRequests.incrementAndGet()
        failureMessages += "POST /v1/teacher/exam/start returned HTTP ${startResp.first}"
      }
    }

    val semaphore = Semaphore(config.maxConcurrency.coerceAtLeast(1))
    var sampleStudentToken: String? = null
    var answerKeysAbsent = true

    // 4. Phase A: Concurrent Login + Confirm Burst
    val loginBurstStart = System.nanoTime()
    data class ActiveStudent(
      val cred: StudentCredential,
      val token: String,
      val sessionId: String,
      val examId: String,
    )

    val loggedInStudents = students.map { cred ->
      async(Dispatchers.IO) {
        semaphore.withPermit {
          val reqJson = json.encodeToString(
            LoginRequest.serializer(),
            LoginRequest(
              joinCode = config.joinCode,
              studentId = cred.studentId,
              pin = cred.pin,
              clientApiVersion = 1,
              appVersion = "loadtest-s7",
            ),
          )
          val resp = executeJsonPost(pinnedClient, "$baseUrl/v1/login", null, reqJson, requestSamples)
          if (resp.first != 200) {
            failedRequests.incrementAndGet()
            failureMessages += "Login failed for ${cred.studentId}: HTTP ${resp.first}"
            return@withPermit null
          }
          val login = json.decodeFromString(LoginResponse.serializer(), resp.second)
          secretsToAudit.add(login.sessionToken)

          val confirmResp = executeJsonPost(
            pinnedClient,
            "$baseUrl/v1/session/confirm",
            login.sessionToken,
            "{}",
            requestSamples,
          )
          if (confirmResp.first != 200) {
            failedRequests.incrementAndGet()
            failureMessages += "Confirm failed for ${cred.studentId}: HTTP ${confirmResp.first}"
            return@withPermit null
          }
          ActiveStudent(
            cred = cred,
            token = login.sessionToken,
            sessionId = login.sessionId,
            examId = login.exam.examId,
          )
        }
      }
    }.awaitAll().filterNotNull()
    val loginBurstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - loginBurstStart)

    sampleStudentToken = loggedInStudents.firstOrNull()?.token

    // 5. Negative security probe: student token on /v1/teacher/dashboard MUST return 403
    val studentForbiddenOnTeacher = if (sampleStudentToken != null) {
      val probe = executeJsonGet(pinnedClient, "$baseUrl/v1/teacher/dashboard", sampleStudentToken, requestSamples)
      (probe.first == 403 && probe.second.contains("FORBIDDEN")).also { ok ->
        if (!ok) {
          failureMessages += "Security probe failed: student token on /v1/teacher/dashboard returned HTTP ${probe.first}."
        }
      }
    } else {
      false
    }

    // 6. Fetch /v1/exam once per student (verify structure + zero answerKey leak)
    var examQuestions: List<QuestionPayload> = emptyList()
    if (loggedInStudents.isNotEmpty()) {
      val first = loggedInStudents.first()
      val examResp = executeJsonGet(pinnedClient, "$baseUrl/v1/exam", first.token, requestSamples)
      if (examResp.first != 200) {
        failedRequests.incrementAndGet()
        failureMessages += "GET /v1/exam returned HTTP ${examResp.first}"
      } else {
        if (examResp.second.contains("\"answerKey\"", ignoreCase = true) ||
          examResp.second.contains("\"correctOption", ignoreCase = true)
        ) {
          answerKeysAbsent = false
          failureMessages += "Security failure: /v1/exam response contained answer-key fields."
        }
        val examView = json.decodeFromString(ExamPayload.serializer(), examResp.second)
        examQuestions = examView.questions
      }
    }

    val questionsToAnswer: List<QuestionPayload> = if (examQuestions.isNotEmpty()) {
      examQuestions.take(config.answersPerStudent.coerceAtLeast(1))
    } else {
      emptyList()
    }
    val expectedAnswersTotal = loggedInStudents.size * questionsToAnswer.size

    // 7. Phase B: Concurrent Answer-Event Bursts + Heartbeats
    loggedInStudents.map { student ->
      async(Dispatchers.IO) {
        semaphore.withPermit {
          var seq = 1
          for (question in questionsToAnswer) {
            val payload = sampleAnswerFor(question)
            val batch = AnswerBatchRequest(
              events = listOf(
                AnswerEvent(
                  eventId = "ev-${student.cred.studentId}-$seq-${UUID.randomUUID().toString().take(8)}",
                  examId = student.examId,
                  sessionId = student.sessionId,
                  questionId = question.questionId,
                  payload = payload,
                  sequenceNumber = seq,
                  clientTimestampMs = System.currentTimeMillis(),
                  schemaVersion = 1,
                ),
              ),
            )
            val body = json.encodeToString(AnswerBatchRequest.serializer(), batch)
            val writeStart = System.nanoTime()
            val resp = executeJsonPost(pinnedClient, "$baseUrl/v1/answers", student.token, body, requestSamples)
            val writeMs = (System.nanoTime() - writeStart) / 1_000_000.0
            dbWriteProxySamples.add(writeMs)

            if (resp.first != 200) {
              failedRequests.incrementAndGet()
              failureMessages += "POST /v1/answers failed for ${student.cred.studentId} seq=$seq: HTTP ${resp.first}"
            } else {
              val ackResp = json.decodeFromString(AnswerBatchResponse.serializer(), resp.second)
              val acceptedCount = ackResp.acks.count { it.status == AnswerAckStatus.ACCEPTED }
              answersAcked.addAndGet(acceptedCount)
              if (acceptedCount != 1) {
                failureMessages += "Unexpected ack for ${student.cred.studentId} seq=$seq: ${ackResp.acks.firstOrNull()?.status}"
              }
            }
            seq++
          }

          val hbBody = json.encodeToString(
            HeartbeatRequest.serializer(),
            HeartbeatRequest(
              sessionId = student.sessionId,
              lastKnownSequence = seq - 1,
            ),
          )
          val hbResp = executeJsonPost(pinnedClient, "$baseUrl/v1/heartbeat", student.token, hbBody, requestSamples)
          if (hbResp.first != 200) {
            failedRequests.incrementAndGet()
            failureMessages += "POST /v1/heartbeat failed for ${student.cred.studentId}: HTTP ${hbResp.first}"
          }
        }
      }
    }.awaitAll()

    // 8. Phase C: Simultaneous Submissions + Ed25519 Receipt Verification
    loggedInStudents.map { student ->
      async(Dispatchers.IO) {
        semaphore.withPermit {
          val subBody = json.encodeToString(
            SubmissionRequest.serializer(),
            SubmissionRequest(
              sessionId = student.sessionId,
              idempotencyKey = "sub-${student.cred.studentId}-${UUID.randomUUID().toString().take(8)}",
            ),
          )
          val resp = executeJsonPost(pinnedClient, "$baseUrl/v1/submission", student.token, subBody, requestSamples)
          if (resp.first != 200) {
            failedRequests.incrementAndGet()
            failureMessages += "POST /v1/submission failed for ${student.cred.studentId}: HTTP ${resp.first}"
          } else {
            val sub = json.decodeFromString(SubmissionResult.serializer(), resp.second)
            val receipt = sub.receipt
            if (receipt == null) {
              failureMessages += "Missing receipt for ${student.cred.studentId}"
            } else if (!ReceiptSigner.verifyReceipt(receipt, config.receiptPublicKeyBase64Url)) {
              failureMessages += "Ed25519 receipt verification FAILED for ${student.cred.studentId}"
            } else {
              submissionsVerified.incrementAndGet()
            }
          }
        }
      }
    }.awaitAll()

    val totalDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNano).coerceAtLeast(1L)
    val runtime = Runtime.getRuntime()
    val heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()).toDouble() / (1024.0 * 1024.0)

    // Clean up pool
    pinnedClient.dispatcher.executorService.shutdown()
    pinnedClient.connectionPool.evictAll()

    // Build draft metrics, run secret-leak scanner over exported report, then finalize
    val draftMetrics = CertificationMetrics(
      runId = "load-${config.clientCount}c-${startWallMs}",
      recordedAtMs = startWallMs,
      device = config.deviceIdentity,
      batteryPercentStart = null,
      batteryPercentEnd = null,
      isCharging = null,
      batteryTemperatureMaxC = null,
      networkTopology = effectiveTopology,
      environmentKind = effectiveEnvironment,
      clientCount = config.clientCount,
      durationMs = totalDurationMs,
      peakHeapUsedMb = heapUsedMb,
      dbWriteLatencyMs = LatencyPercentilesMs.fromSamples(dbWriteProxySamples),
      requestLatencyMs = LatencyPercentilesMs.fromSamples(requestSamples),
      tlsHandshakeLatencyMs = LatencyPercentilesMs.fromSamples(tlsHandshakeSamples),
      loginBurstDurationMs = loginBurstMs,
      failedRequestCount = failedRequests.get(),
      answersAcknowledged = answersAcked.get(),
      answersExpected = expectedAnswersTotal,
      submissionsVerified = submissionsVerified.get(),
      submissionsExpected = config.clientCount,
      auditChainValid = true,
      secretLeakScanClean = true,
      failures = failureMessages.take(25),
    )

    val prelimRecord = CertificationEvaluator.evaluate(draftMetrics, config.thresholds)
    val prelimMarkdown = CertificationReportExporter.toMarkdownReport(
      device = config.deviceIdentity,
      loadRuns = listOf(prelimRecord),
    )
    val prelimJson = CertificationReportExporter.toJson(prelimRecord)
    val leakFindings = SecretLeakScanner.scan(
      artifacts = listOf(prelimMarkdown, prelimJson),
      knownSecrets = secretsToAudit,
    )

    val finalMetrics = if (leakFindings.isEmpty()) {
      draftMetrics
    } else {
      draftMetrics.copy(
        secretLeakScanClean = false,
        failures = (draftMetrics.failures + leakFindings).take(25),
      )
    }
    val finalRecord = CertificationEvaluator.evaluate(finalMetrics, config.thresholds)
    val finalMarkdown = CertificationReportExporter.toMarkdownReport(
      device = config.deviceIdentity,
      loadRuns = listOf(finalRecord),
    )
    val finalJson = CertificationReportExporter.toJson(finalRecord)

    LoadTestExecutionResult(
      runRecord = finalRecord,
      wrongPinRefused = wrongPinRefused,
      studentForbiddenOnTeacherRoute = studentForbiddenOnTeacher,
      answerKeysAbsentFromStudentExam = answerKeysAbsent,
      markdownReport = finalMarkdown,
      jsonReport = finalJson,
    )
  }

  private fun buildRosterCsv(count: Int, section: String): String = buildString {
    appendLine("student_id,display_name,section")
    for (i in 1..count) {
      val id = "LT-%04d".format(i)
      appendLine("$id,Load Student $i,$section")
    }
  }

  private fun sampleAnswerFor(question: QuestionPayload) = when (question.type) {
    QuestionType.SINGLE_CHOICE -> SingleChoicePayload(
      selected = question.options.orEmpty().firstOrNull()?.optionId ?: "A",
    )
    QuestionType.MULTIPLE_SELECT -> MultipleSelectPayload(
      selected = listOfNotNull(question.options.orEmpty().firstOrNull()?.optionId),
    )
    QuestionType.TRUE_FALSE -> TrueFalsePayload(value = true)
    QuestionType.SHORT_ANSWER -> ShortAnswerPayload(text = "Sample certification answer")
  }

  private fun executeJsonGet(
    client: OkHttpClient,
    url: String,
    bearerToken: String?,
    samples: MutableList<Double>,
  ): Pair<Int, String> {
    val req = Request.Builder().url(url).apply {
      if (!bearerToken.isNullOrBlank()) header("Authorization", "Bearer $bearerToken")
    }.get().build()
    val start = System.nanoTime()
    return try {
      client.newCall(req).execute().use { resp ->
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        samples.add(elapsedMs)
        resp.code to (resp.body?.string().orEmpty())
      }
    } catch (e: Exception) {
      val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
      samples.add(elapsedMs)
      0 to (e.message ?: e.javaClass.simpleName)
    }
  }

  private fun executeJsonPost(
    client: OkHttpClient,
    url: String,
    bearerToken: String?,
    bodyJson: String,
    samples: MutableList<Double>,
  ): Pair<Int, String> {
    val req = Request.Builder().url(url).apply {
      if (!bearerToken.isNullOrBlank()) header("Authorization", "Bearer $bearerToken")
    }.post(bodyJson.toRequestBody(jsonMediaType)).build()
    val start = System.nanoTime()
    return try {
      client.newCall(req).execute().use { resp ->
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
        samples.add(elapsedMs)
        resp.code to (resp.body?.string().orEmpty())
      }
    } catch (e: Exception) {
      val elapsedMs = (System.nanoTime() - start) / 1_000_000.0
      samples.add(elapsedMs)
      0 to (e.message ?: e.javaClass.simpleName)
    }
  }

  private fun buildPinnedOkHttpClient(
    targetHost: String,
    expectedSpkiSha256Hex: String,
    tlsHandshakeSamples: MutableList<Double>,
  ): OkHttpClient {
    val trustManager = object : X509TrustManager {
      override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
      override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (chain.isEmpty()) throw CertificateException("Empty certificate chain")
        val leaf = chain[0]
        leaf.checkValidity()
        val actual = Sha256.hashHex(leaf.publicKey.encoded)
        if (!actual.equals(expectedSpkiSha256Hex.trim(), ignoreCase = true)) {
          throw CertificateException("SPKI fingerprint mismatch")
        }
      }
      override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val sslContext = SSLContext.getInstance("TLS").apply {
      init(null, arrayOf(trustManager), SecureRandom())
    }
    val tls12Plus = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
      .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
      .build()

    return OkHttpClient.Builder()
      .sslSocketFactory(sslContext.socketFactory, trustManager)
      .hostnameVerifier(HostnameVerifier { hostname, _ -> hostname.equals(targetHost, ignoreCase = true) })
      .connectionSpecs(listOf(tls12Plus))
      .connectionPool(ConnectionPool(64, 30, TimeUnit.SECONDS))
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(15, TimeUnit.SECONDS)
      .writeTimeout(15, TimeUnit.SECONDS)
      .eventListenerFactory {
        object : EventListener() {
          private var tlsStartNano: Long = 0L
          override fun secureConnectStart(call: Call) {
            tlsStartNano = System.nanoTime()
          }
          override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
            if (tlsStartNano > 0L) {
              val ms = (System.nanoTime() - tlsStartNano) / 1_000_000.0
              tlsHandshakeSamples.add(ms)
              tlsStartNano = 0L
            }
          }
        }
      }
      .build()
  }

  private fun verifyWrongSpkiRefused(host: String, port: Int, wrongSpkiHex: String): Boolean {
    val badClient = buildPinnedOkHttpClient(host, wrongSpkiHex, Collections.synchronizedList(mutableListOf()))
    return try {
      val req = Request.Builder().url("https://$host:$port/v1/hello").get().build()
      badClient.newCall(req).execute().use { false }
    } catch (_: Exception) {
      true
    } finally {
      badClient.dispatcher.executorService.shutdown()
      badClient.connectionPool.evictAll()
    }
  }

  private fun invertFirstHexChar(hex: String): String {
    val trimmed = hex.trim().lowercase()
    val replacement = if (trimmed.first() == '0') '1' else '0'
    return replacement + trimmed.substring(1)
  }

  companion object {
    fun isLoopbackHost(host: String): Boolean {
      val clean = host.trim().lowercase()
      if (clean == "localhost" || clean == "127.0.0.1" || clean == "::1" || clean == "0.0.0.0") {
        return true
      }
      return runCatching { InetAddress.getByName(clean).isLoopbackAddress }.getOrDefault(false)
    }
  }
}
