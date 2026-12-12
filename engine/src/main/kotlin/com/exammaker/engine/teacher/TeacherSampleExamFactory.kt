package com.exammaker.engine.teacher

import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion

/**
 * Provides a clean default Practice / Classroom Exam template when a teacher creates a new
 * practice or standard session directly on the Android host without importing a separate package.
 */
object TeacherSampleExamFactory {
  fun createTemplate(
    examId: String,
    title: String,
    joinCode: String,
    sectionName: String? = null,
    isPracticeMode: Boolean = false,
    durationMinutes: Int = 45,
    shuffleQuestions: Boolean = false,
    shuffleOptions: Boolean = false,
  ): ExamDefinition {
    return ExamDefinition(
      examId = examId,
      title = title,
      joinCode = joinCode,
      schemaVersion = 1,
      instructions = if (isPracticeMode) {
        "Practice session: test joining, answering, and submitting before the graded exam."
      } else {
        "Answer all questions and submit before your timer expires."
      },
      defaultDurationMs = durationMinutes.coerceIn(1, 480) * 60_000L,
      shuffleQuestions = shuffleQuestions,
      shuffleOptions = shuffleOptions,
      sectionName = sectionName?.trim()?.takeIf { it.isNotEmpty() },
      isPracticeMode = isPracticeMode,
      questions = listOf(
        ServerQuestion(
          questionId = "q1",
          type = QuestionType.SINGLE_CHOICE,
          prompt = "Which gas makes up the largest share of Earth's atmosphere?",
          points = 2.0,
          options = listOf(
            ServerOption("a", "Oxygen"),
            ServerOption("b", "Nitrogen"),
            ServerOption("c", "Carbon Dioxide"),
            ServerOption("d", "Argon"),
          ),
          answerKey = AnswerKey.SingleChoice("b"),
        ),
        ServerQuestion(
          questionId = "q2",
          type = QuestionType.MULTIPLE_SELECT,
          prompt = "Select all prime numbers below.",
          points = 2.0,
          options = listOf(
            ServerOption("a", "2"),
            ServerOption("b", "4"),
            ServerOption("c", "5"),
            ServerOption("d", "9"),
          ),
          answerKey = AnswerKey.MultipleSelect(setOf("a", "c")),
        ),
        ServerQuestion(
          questionId = "q3",
          type = QuestionType.TRUE_FALSE,
          prompt = "Water boils at 100 degrees Celsius at standard sea-level atmospheric pressure.",
          points = 1.0,
          answerKey = AnswerKey.TrueFalse(true),
        ),
        ServerQuestion(
          questionId = "q4",
          type = QuestionType.SHORT_ANSWER,
          prompt = "What is the chemical symbol for Sodium?",
          points = 2.0,
          answerKey = AnswerKey.ShortAnswer(setOf("Na")),
        ),
      ),
    )
  }
}
