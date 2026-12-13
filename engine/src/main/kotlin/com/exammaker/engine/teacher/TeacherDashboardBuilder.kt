package com.exammaker.engine.teacher

import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamRuntimeState
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestRecord
import com.exammaker.engine.model.HelpRequestStatus
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RegradeAction
import com.exammaker.engine.model.RegradeRecord
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TeacherAlert
import com.exammaker.engine.model.TeacherAlertType

/**
 * Pure-JVM helpers for building the phone-sized live dashboard (one-line plain status +
 * Needs Review priority list) and validating/applying question regrades.
 */
object TeacherDashboardBuilder {

  fun buildDashboard(
    exam: ExamDefinition?,
    runtime: ExamRuntimeState,
    roster: List<RosterEntry>,
    sessions: List<StudentSession>,
    submissions: List<SubmissionRecord>,
    alerts: List<TeacherAlert>,
    answeredCountByStudent: Map<String, Int>,
    nowMs: Long,
    disconnectThresholdMs: Long,
    sectionFilter: String? = null,
    openHelpRequestCount: Int? = null,
    openHelpRequests: List<HelpRequestRecord> = emptyList(),
  ): LiveDashboardSummary {
    val allSections = roster.map { it.section.trim() }
      .filter { it.isNotEmpty() }
      .distinct()
      .sorted()

    val normalizedFilter = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    // Keep row order strictly stable (roster order, independent of live status or help changes).
    val filteredRoster = if (normalizedFilter == null) {
      roster
    } else {
      roster.filter { it.section.equals(normalizedFilter, ignoreCase = true) }
    }
    val rosterById = filteredRoster.associateBy { it.studentId }
    val submissionsByStudent = submissions.associateBy { it.studentId }
    val sessionsByStudent = sessions.groupBy { it.studentId }
    val openHelpByStudent: Map<String, HelpRequestRecord> = if (runtime.status == ExamStatus.ENDED) {
      emptyMap()
    } else {
      openHelpRequests
        .filter { it.status == HelpRequestStatus.OPEN && it.studentId in rosterById }
        .groupBy { it.studentId }
        .mapValues { (_, list) -> list.minBy { it.createdAtMs } }
    }
    val totalQuestions = exam?.questions?.count { !it.voided } ?: 0

    var submittedCount = 0
    var serverFinalizedCount = 0
    var activeConnectedCount = 0
    var disconnectedCount = 0
    var notLoggedInCount = 0

    val needsReview = mutableListOf<NeedsReviewItem>()
    val studentRows = mutableListOf<TeacherStudentRow>()

    for (entry in filteredRoster) {
      val sub = submissionsByStudent[entry.studentId]
      val studentSessions = sessionsByStudent[entry.studentId].orEmpty()
      val activeSession = studentSessions.lastOrNull {
        it.revokedAtMs == null && it.tokenExpiresAtMs > nowMs
      }
      val status = when {
        sub != null && sub.serverFinalized -> RosterStudentStatus.SERVER_FINALIZED
        sub != null -> RosterStudentStatus.SUBMITTED
        studentSessions.isNotEmpty() -> RosterStudentStatus.LOGGED_IN
        else -> RosterStudentStatus.NOT_LOGGED_IN
      }

      val isDisconnected = sub == null &&
        activeSession != null &&
        (nowMs - activeSession.lastHeartbeatAtMs > disconnectThresholdMs)
      val isConnected = sub == null && activeSession != null && !isDisconnected
      val isAccountLocked = entry.lockoutUntilMs != null && entry.lockoutUntilMs > nowMs

      when (status) {
        RosterStudentStatus.SUBMITTED -> submittedCount++
        RosterStudentStatus.SERVER_FINALIZED -> {
          submittedCount++
          serverFinalizedCount++
        }
        RosterStudentStatus.LOGGED_IN -> {
          if (isDisconnected) disconnectedCount++ else activeConnectedCount++
        }
        RosterStudentStatus.NOT_LOGGED_IN -> notLoggedInCount++
      }

      if (entry.lockedByNotMe) {
        needsReview.add(
          NeedsReviewItem(
            id = "notme_${entry.studentId}",
            kind = NeedsReviewKind.NOT_ME_LOCK,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Identity flagged ('Not me')",
            detail = "${entry.displayName} (${entry.studentId}) is locked until teacher verifies identity and clears lock.",
            severity = NeedsReviewSeverity.HIGH,
            timestampMs = nowMs,
          ),
        )
      }

      if (isAccountLocked) {
        needsReview.add(
          NeedsReviewItem(
            id = "locked_${entry.studentId}",
            kind = NeedsReviewKind.ACCOUNT_LOCKED,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Login locked after failed PINs",
            detail = "${entry.displayName} (${entry.studentId}) has ${entry.failedLoginAttempts} failed PIN attempts.",
            severity = NeedsReviewSeverity.HIGH,
            timestampMs = entry.lockoutUntilMs,
          ),
        )
      }

      if (isDisconnected && runtime.status != ExamStatus.ENDED) {
        needsReview.add(
          NeedsReviewItem(
            id = "disc_${entry.studentId}",
            kind = NeedsReviewKind.DISCONNECTED,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Student disconnected",
            detail = "${entry.displayName} (${entry.studentId}) lost heartbeat; their answers are safe on their device.",
            severity = NeedsReviewSeverity.MEDIUM,
            timestampMs = activeSession.lastHeartbeatAtMs,
          ),
        )
      }

      if (sub == null && activeSession != null && !activeSession.identityConfirmed) {
        needsReview.add(
          NeedsReviewItem(
            id = "unconf_${entry.studentId}",
            kind = NeedsReviewKind.UNCONFIRMED_IDENTITY,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Identity not yet confirmed",
            detail = "${entry.displayName} (${entry.studentId}) signed in but has not tapped Confirm.",
            severity = NeedsReviewSeverity.INFO,
            timestampMs = activeSession.createdAtMs,
          ),
        )
      }

      if (sub != null && sub.serverFinalized) {
        needsReview.add(
          NeedsReviewItem(
            id = "srvfin_${entry.studentId}",
            kind = NeedsReviewKind.SERVER_FINALIZED,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Server-finalized submission",
            detail = "${entry.displayName} (${entry.studentId}) was finalized automatically at exam end.",
            severity = NeedsReviewSeverity.INFO,
            timestampMs = sub.serverTimestampMs,
          ),
        )
      }

      val openHelp = openHelpByStudent[entry.studentId]
      studentRows.add(
        TeacherStudentRow(
          studentId = entry.studentId,
          displayName = entry.displayName,
          section = entry.section,
          status = status,
          connected = isConnected,
          disconnected = isDisconnected,
          lockedByNotMe = entry.lockedByNotMe,
          accountLocked = isAccountLocked,
          extraTimeMs = entry.extraTimeMs,
          replacementApproved = entry.replacementApproved,
          answeredCount = answeredCountByStudent[entry.studentId] ?: 0,
          totalQuestions = totalQuestions,
          submittedAtMs = sub?.serverTimestampMs,
          serverFinalized = sub?.serverFinalized == true,
          helpRequestId = openHelp?.requestId,
          helpRequestKind = openHelp?.kind,
          helpRequestedAtMs = openHelp?.createdAtMs,
        ),
      )
    }

    // Add unresolved lifecycle alerts for students in the filtered roster.
    alerts.filter { !it.resolved && it.type == TeacherAlertType.LIFECYCLE_EVENT }
      .filter { it.studentId in rosterById }
      .forEach { alert ->
        val entry = rosterById.getValue(alert.studentId)
        needsReview.add(
          NeedsReviewItem(
            id = alert.alertId,
            kind = NeedsReviewKind.LIFECYCLE_ALERT,
            studentId = entry.studentId,
            displayName = entry.displayName,
            section = entry.section,
            title = "Device lifecycle event",
            detail = alert.message,
            severity = NeedsReviewSeverity.MEDIUM,
            timestampMs = alert.createdAtMs,
          ),
        )
      }

    val sortedNeedsReview = needsReview.sortedWith(
      compareBy<NeedsReviewItem> {
        when (it.severity) {
          NeedsReviewSeverity.HIGH -> 0
          NeedsReviewSeverity.MEDIUM -> 1
          NeedsReviewSeverity.INFO -> 2
        }
      }.thenByDescending { it.timestampMs },
    )

    val plainStatusLine = buildPlainStatusLine(
      exam = exam,
      status = runtime.status,
      totalRoster = filteredRoster.size,
      submittedCount = submittedCount,
      disconnectedCount = disconnectedCount,
      activeConnectedCount = activeConnectedCount,
      notLoggedInCount = notLoggedInCount,
    )

    return LiveDashboardSummary(
      examId = exam?.examId,
      examTitle = exam?.title,
      joinCode = exam?.joinCode,
      sectionName = normalizedFilter ?: exam?.sectionName,
      isPracticeMode = exam?.isPracticeMode == true,
      examStatus = runtime.status,
      baseDeadlineMs = runtime.baseDeadlineMs,
      serverTimeMs = nowMs,
      totalRoster = filteredRoster.size,
      submittedCount = submittedCount,
      serverFinalizedCount = serverFinalizedCount,
      activeConnectedCount = activeConnectedCount,
      disconnectedCount = disconnectedCount,
      notLoggedInCount = notLoggedInCount,
      needsReviewCount = sortedNeedsReview.size,
      openHelpRequestCount = openHelpRequestCount ?: openHelpByStudent.size,
      plainStatusLine = plainStatusLine,
      sections = allSections,
      needsReview = sortedNeedsReview,
      students = studentRows,
    )
  }

  /**
   * Produces the one-line plain teacher status prioritized by handover Section 4.7:
   * e.g., "198 of 200 submitted. 2 disconnected; their answers are safe on their devices."
   */
  fun buildPlainStatusLine(
    exam: ExamDefinition?,
    status: ExamStatus,
    totalRoster: Int,
    submittedCount: Int,
    disconnectedCount: Int,
    activeConnectedCount: Int,
    notLoggedInCount: Int,
  ): String {
    if (exam == null) {
      return "No exam loaded yet. Configure an exam or load Practice Mode and import a student roster."
    }
    val prefix = if (exam.isPracticeMode) "[Practice] " else ""
    if (totalRoster == 0) {
      return "${prefix}${exam.title}: no students in roster yet. Import a roster CSV to begin."
    }
    return when {
      disconnectedCount > 0 ->
        "${prefix}$submittedCount of $totalRoster submitted. $disconnectedCount disconnected; their answers are safe on their devices."
      status == ExamStatus.ENDED ->
        "${prefix}$submittedCount of $totalRoster submitted. Exam ended; $notLoggedInCount did not join."
      status == ExamStatus.PAUSED ->
        "${prefix}Exam paused. $submittedCount of $totalRoster submitted; $activeConnectedCount connected."
      status == ExamStatus.NOT_STARTED ->
        "${prefix}Ready to start: $totalRoster students in roster; $activeConnectedCount signed in."
      else ->
        "${prefix}$submittedCount of $totalRoster submitted. $activeConnectedCount actively working; 0 disconnected."
    }
  }

  fun applyRegrade(
    exam: ExamDefinition,
    request: RegradeRequest,
    adminId: String,
    nowMs: Long,
  ): Pair<ExamDefinition, RegradeRecord> {
    val reason = request.reason.trim()
    require(reason.length in 3..300) { "Regrade reason must be between 3 and 300 characters." }

    val idx = exam.questions.indexOfFirst { it.questionId == request.questionId }
    require(idx >= 0) { "Question '${request.questionId}' not found in exam." }
    val target = exam.questions[idx]

    val updatedQuestion: ServerQuestion = when (request.action) {
      RegradeAction.VOID_QUESTION -> target.copy(voided = true)
      RegradeAction.UNVOID_QUESTION -> target.copy(voided = false)
      RegradeAction.UPDATE_POINTS -> {
        val pts = request.newPoints ?: throw IllegalArgumentException("newPoints is required for UPDATE_POINTS.")
        require(pts > 0.0 && pts <= 1000.0) { "newPoints must be between 0 and 1000." }
        target.copy(points = pts)
      }
      RegradeAction.UPDATE_ANSWER_KEY -> {
        val newKey = buildUpdatedAnswerKey(target, request)
        target.copy(answerKey = newKey, voided = false)
      }
    }

    val nextVersion = exam.regradeVersion + 1
    val record = RegradeRecord(
      version = nextVersion,
      timestampMs = nowMs,
      adminId = adminId,
      questionId = target.questionId,
      action = request.action,
      reason = reason,
    )
    val updatedQuestions = exam.questions.toMutableList().apply { set(idx, updatedQuestion) }
    val updatedExam = exam.copy(
      questions = updatedQuestions,
      regradeVersion = nextVersion,
      regradeHistory = exam.regradeHistory + record,
    )
    return updatedExam to record
  }

  private fun buildUpdatedAnswerKey(question: ServerQuestion, request: RegradeRequest): AnswerKey {
    return when (question.type) {
      QuestionType.SINGLE_CHOICE -> {
        val optId = request.newCorrectOptionId?.trim()
          ?: throw IllegalArgumentException("newCorrectOptionId is required for SINGLE_CHOICE.")
        val validIds = question.options?.map { it.optionId }?.toSet().orEmpty()
        require(optId in validIds) { "Option '$optId' does not exist on question '${question.questionId}'." }
        AnswerKey.SingleChoice(optId)
      }
      QuestionType.MULTIPLE_SELECT -> {
        val optIds = request.newCorrectOptionIds?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
          ?: throw IllegalArgumentException("newCorrectOptionIds is required for MULTIPLE_SELECT.")
        require(optIds.isNotEmpty()) { "At least one correct option ID is required." }
        val validIds = question.options?.map { it.optionId }?.toSet().orEmpty()
        require(optIds.all { it in validIds }) { "One or more option IDs do not exist on question '${question.questionId}'." }
        AnswerKey.MultipleSelect(optIds)
      }
      QuestionType.TRUE_FALSE -> {
        val value = request.newTrueFalseValue
          ?: throw IllegalArgumentException("newTrueFalseValue is required for TRUE_FALSE.")
        AnswerKey.TrueFalse(value)
      }
      QuestionType.SHORT_ANSWER -> {
        val accepted = request.newAcceptedShortAnswers
          ?.map { it.trim() }
          ?.filter { it.isNotEmpty() }
          ?.toSet()
          ?: throw IllegalArgumentException("newAcceptedShortAnswers is required for SHORT_ANSWER.")
        AnswerKey.ShortAnswer(accepted)
      }
    }
  }
}
