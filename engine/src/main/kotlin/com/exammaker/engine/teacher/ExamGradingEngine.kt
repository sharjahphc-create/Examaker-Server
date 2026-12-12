package com.exammaker.engine.teacher

import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.StudentSession
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TrueFalsePayload
import kotlin.math.round

/**
 * Pure-JVM deterministic grading and per-question analytics engine.
 *
 * Rules:
 * - Voided questions (`question.voided == true`) are excluded from `possiblePoints` and student scores.
 * - Cleared answers (`payload.cleared == true`) count as unanswered (0 points).
 * - Short-answer questions with an empty `acceptedAnswers` set are flagged as `manualReviewCount`
 *   instead of silently marked wrong.
 * - Answer keys are evaluated strictly on the server and NEVER serialized to student responses.
 */
object ExamGradingEngine {

  private enum class ItemOutcome {
    CORRECT,
    INCORRECT,
    UNANSWERED,
    MANUAL_REVIEW,
    VOIDED,
  }

  fun grade(
    exam: ExamDefinition?,
    roster: List<RosterEntry>,
    sessions: List<StudentSession>,
    acceptedAnswersByStudent: Map<String, List<AcceptedAnswer>>,
    submissionsByStudent: Map<String, SubmissionRecord>,
    gradedAtMs: Long,
    sectionFilter: String? = null,
  ): ExamResultsReport {
    if (exam == null) {
      return ExamResultsReport(
        examId = null,
        examTitle = null,
        sectionName = null,
        isPracticeMode = false,
        regradeVersion = 0,
        gradedAtMs = gradedAtMs,
        averagePercentage = 0.0,
        medianPercentage = 0.0,
        highestPercentage = 0.0,
        lowestPercentage = 0.0,
        studentResults = emptyList(),
        questionAnalysis = emptyList(),
        regradeHistory = emptyList(),
      )
    }

    val normalizedFilter = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    val filteredRoster = if (normalizedFilter == null) {
      roster
    } else {
      roster.filter { it.section.equals(normalizedFilter, ignoreCase = true) }
    }

    val sessionsByStudent = sessions.groupBy { it.studentId }
    val activeQuestions = exam.questions.filterNot { it.voided }
    val totalPossiblePoints = activeQuestions.sumOf { it.points ?: 1.0 }

    val questionStats = exam.questions.associate { q ->
      q.questionId to MutableQuestionAccumulator(
        question = q,
        distribution = LinkedHashMap(),
      )
    }

    val studentRows = filteredRoster.map { entry ->
      val submission = submissionsByStudent[entry.studentId]
      val status = when {
        submission != null && submission.serverFinalized -> RosterStudentStatus.SERVER_FINALIZED
        submission != null -> RosterStudentStatus.SUBMITTED
        !sessionsByStudent[entry.studentId].isNullOrEmpty() -> RosterStudentStatus.LOGGED_IN
        else -> RosterStudentStatus.NOT_LOGGED_IN
      }
      val answersMap = acceptedAnswersByStudent[entry.studentId]
        .orEmpty()
        .associateBy { it.questionId }

      var earned = 0.0
      var correct = 0
      var incorrect = 0
      var unanswered = 0
      var manualReview = 0

      for (question in exam.questions) {
        val accepted = answersMap[question.questionId]
        val outcome = evaluateQuestion(question, accepted)
        val acc = questionStats.getValue(question.questionId)
        recordDistribution(acc, accepted)

        when (outcome) {
          ItemOutcome.VOIDED -> Unit
          ItemOutcome.CORRECT -> {
            earned += (question.points ?: 1.0)
            correct++
            acc.attemptedCount++
            acc.correctCount++
          }
          ItemOutcome.INCORRECT -> {
            incorrect++
            acc.attemptedCount++
            acc.incorrectCount++
          }
          ItemOutcome.UNANSWERED -> {
            unanswered++
            acc.unansweredCount++
          }
          ItemOutcome.MANUAL_REVIEW -> {
            manualReview++
            acc.attemptedCount++
          }
        }
      }

      val percentage = if (totalPossiblePoints > 0.0) {
        round2((earned / totalPossiblePoints) * 100.0)
      } else {
        0.0
      }

      StudentGradeRow(
        studentId = entry.studentId,
        displayName = entry.displayName,
        section = entry.section,
        submissionStatus = status,
        earnedPoints = round2(earned),
        possiblePoints = round2(totalPossiblePoints),
        percentage = percentage,
        correctCount = correct,
        incorrectCount = incorrect,
        unansweredCount = unanswered,
        manualReviewCount = manualReview,
        serverFinalized = submission?.serverFinalized == true,
        receiptId = submission?.receiptId,
      )
    }

    val gradedPercentages = studentRows
      .filter { it.submissionStatus != RosterStudentStatus.NOT_LOGGED_IN }
      .map { it.percentage }
      .sorted()

    val avg = if (gradedPercentages.isNotEmpty()) {
      round2(gradedPercentages.average())
    } else {
      0.0
    }
    val median = if (gradedPercentages.isEmpty()) {
      0.0
    } else {
      val mid = gradedPercentages.size / 2
      if (gradedPercentages.size % 2 == 1) {
        gradedPercentages[mid]
      } else {
        round2((gradedPercentages[mid - 1] + gradedPercentages[mid]) / 2.0)
      }
    }
    val high = gradedPercentages.lastOrNull() ?: 0.0
    val low = gradedPercentages.firstOrNull() ?: 0.0

    val analysisRows = exam.questions.map { q ->
      val acc = questionStats.getValue(q.questionId)
      val rate = if (acc.attemptedCount > 0) {
        round2((acc.correctCount.toDouble() / acc.attemptedCount.toDouble()) * 100.0)
      } else {
        0.0
      }
      QuestionAnalysisRow(
        questionId = q.questionId,
        prompt = q.prompt,
        type = q.type,
        points = q.points ?: 1.0,
        voided = q.voided,
        attemptedCount = acc.attemptedCount,
        correctCount = acc.correctCount,
        incorrectCount = acc.incorrectCount,
        unansweredCount = acc.unansweredCount,
        correctRatePercent = rate,
        optionDistribution = acc.distribution.toMap(),
      )
    }

    return ExamResultsReport(
      examId = exam.examId,
      examTitle = exam.title,
      sectionName = normalizedFilter ?: exam.sectionName,
      isPracticeMode = exam.isPracticeMode,
      regradeVersion = exam.regradeVersion,
      gradedAtMs = gradedAtMs,
      averagePercentage = avg,
      medianPercentage = median,
      highestPercentage = high,
      lowestPercentage = low,
      studentResults = studentRows,
      questionAnalysis = analysisRows,
      regradeHistory = exam.regradeHistory,
    )
  }

  private fun evaluateQuestion(question: ServerQuestion, accepted: AcceptedAnswer?): ItemOutcome {
    if (question.voided) return ItemOutcome.VOIDED
    val payload = accepted?.payload ?: return ItemOutcome.UNANSWERED
    if (payload.cleared == true) return ItemOutcome.UNANSWERED
    val key = question.answerKey ?: return ItemOutcome.MANUAL_REVIEW

    return when (payload) {
      is SingleChoicePayload -> {
        val k = key as? AnswerKey.SingleChoice ?: return ItemOutcome.MANUAL_REVIEW
        val chosen = payload.selected ?: return ItemOutcome.UNANSWERED
        if (chosen == k.correctOptionId) ItemOutcome.CORRECT else ItemOutcome.INCORRECT
      }
      is MultipleSelectPayload -> {
        val k = key as? AnswerKey.MultipleSelect ?: return ItemOutcome.MANUAL_REVIEW
        val chosen = payload.selected?.toSet() ?: return ItemOutcome.UNANSWERED
        if (chosen.isEmpty()) return ItemOutcome.UNANSWERED
        if (chosen == k.correctOptionIds) ItemOutcome.CORRECT else ItemOutcome.INCORRECT
      }
      is TrueFalsePayload -> {
        val k = key as? AnswerKey.TrueFalse ?: return ItemOutcome.MANUAL_REVIEW
        val chosen = payload.value ?: return ItemOutcome.UNANSWERED
        if (chosen == k.correctValue) ItemOutcome.CORRECT else ItemOutcome.INCORRECT
      }
      is ShortAnswerPayload -> {
        val k = key as? AnswerKey.ShortAnswer ?: return ItemOutcome.MANUAL_REVIEW
        val text = payload.text?.trim() ?: return ItemOutcome.UNANSWERED
        if (text.isEmpty()) return ItemOutcome.UNANSWERED
        if (k.acceptedAnswers.isEmpty()) return ItemOutcome.MANUAL_REVIEW
        val matched = k.acceptedAnswers.any { it.trim().equals(text, ignoreCase = true) }
        if (matched) ItemOutcome.CORRECT else ItemOutcome.INCORRECT
      }
    }
  }

  private fun recordDistribution(acc: MutableQuestionAccumulator, accepted: AcceptedAnswer?) {
    val payload = accepted?.payload ?: return
    if (payload.cleared == true) return
    when (payload) {
      is SingleChoicePayload -> payload.selected?.let { opt ->
        acc.distribution[opt] = (acc.distribution[opt] ?: 0) + 1
      }
      is MultipleSelectPayload -> payload.selected?.forEach { opt ->
        acc.distribution[opt] = (acc.distribution[opt] ?: 0) + 1
      }
      is TrueFalsePayload -> payload.value?.let { v ->
        val key = if (v) "true" else "false"
        acc.distribution[key] = (acc.distribution[key] ?: 0) + 1
      }
      is ShortAnswerPayload -> {
        if (!payload.text.isNullOrBlank()) {
          acc.distribution["text_response"] = (acc.distribution["text_response"] ?: 0) + 1
        }
      }
    }
  }

  private class MutableQuestionAccumulator(
    val question: ServerQuestion,
    val distribution: LinkedHashMap<String, Int>,
    var attemptedCount: Int = 0,
    var correctCount: Int = 0,
    var incorrectCount: Int = 0,
    var unansweredCount: Int = 0,
  )

  private fun round2(value: Double): Double = round(value * 100.0) / 100.0
}
