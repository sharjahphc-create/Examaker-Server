package com.exammaker.engine.teacher

import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ErrorCode
import com.exammaker.engine.model.ErrorResponse
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.EngineException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class TemplateOption(
  val optionId: String,
  val text: String,
)

@Serializable
data class TemplateAnswerKey(
  val correctOptionId: String? = null,
  val correctOptionIds: List<String>? = null,
  val correctBoolean: Boolean? = null,
  val acceptedAnswers: List<String>? = null,
)

@Serializable
data class TemplateQuestion(
  val questionId: String,
  val type: QuestionType,
  val prompt: String,
  val points: Double = 1.0,
  val options: List<TemplateOption>? = null,
  val answerKey: TemplateAnswerKey? = null,
)

@Serializable
data class ExamQuestionnaireTemplate(
  val templateVersion: Int = 1,
  val guide: List<String> = emptyList(),
  val examId: String? = null,
  val title: String,
  val joinCode: String,
  val sectionName: String? = null,
  val instructions: String? = null,
  val durationMinutes: Int = 45,
  val isPracticeMode: Boolean = false,
  val shuffleQuestions: Boolean = false,
  val shuffleOptions: Boolean = false,
  val questions: List<TemplateQuestion>,
)

/**
 * Generates downloadable sample templates for teachers (Roster CSV & Exam Questionnaire JSON).
 * Templates contain realistic classroom examples and zero real credentials or student PII.
 */
object TeacherTemplates {
  const val DEFAULT_ROSTER_TEMPLATE_FILENAME = "exammaker_roster_template.csv"
  const val DEFAULT_EXAM_TEMPLATE_FILENAME = "exammaker_exam_template.json"

  private val prettyJson = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
  }

  /**
   * Sample UTF-8 CSV matching [RosterCsvParser].
   * Demonstrates assigned 6-digit PINs, comma-quoted names, multiple sections, and blank PIN auto-generation.
   */
  fun sampleRosterCsv(): String {
    return listOf(
      "student_id,display_name,section,pin",
      "S-1001,Ana Santos,Grade10-A,482910",
      "S-1002,\"Reyes, Marco\",Grade10-A,739204",
      "S-1003,Lina Cruz,Grade10-B,",
      "S-1004,David Tan,Grade10-B,615830",
    ).joinToString("\n") + "\n"
  }

  /**
   * Sample pretty-printed Exam Questionnaire JSON demonstrating all 4 supported question types
   * (SINGLE_CHOICE, MULTIPLE_SELECT, TRUE_FALSE, auto-graded SHORT_ANSWER, and manual-review SHORT_ANSWER).
   */
  fun sampleExamQuestionnaireJson(): String {
    val sample = ExamQuestionnaireTemplate(
      templateVersion = 1,
      guide = listOf(
        "Edit this file in any text editor, then tap 'Import Exam JSON' on the Teacher Dashboard.",
        "Supported question types: SINGLE_CHOICE, MULTIPLE_SELECT, TRUE_FALSE, SHORT_ANSWER.",
        "Join code must be 4-16 letters or digits (no spaces). Duration must be 1-480 minutes.",
        "Answer keys stay strictly on this host device and are never sent to student devices.",
        "For SHORT_ANSWER questions that you want to grade manually, omit or remove answerKey.",
      ),
      examId = "sample_science_quiz_1",
      title = "General Science Midterm (Sample Template)",
      joinCode = "SCI2026",
      sectionName = "Grade10-A",
      instructions = "Read each question carefully. Submit your answers before the timer ends.",
      durationMinutes = 45,
      isPracticeMode = false,
      shuffleQuestions = false,
      shuffleOptions = false,
      questions = listOf(
        TemplateQuestion(
          questionId = "q1",
          type = QuestionType.SINGLE_CHOICE,
          prompt = "Which gas makes up the largest share of Earth's atmosphere?",
          points = 2.0,
          options = listOf(
            TemplateOption("a", "Oxygen"),
            TemplateOption("b", "Nitrogen"),
            TemplateOption("c", "Carbon Dioxide"),
            TemplateOption("d", "Argon"),
          ),
          answerKey = TemplateAnswerKey(correctOptionId = "b"),
        ),
        TemplateQuestion(
          questionId = "q2",
          type = QuestionType.MULTIPLE_SELECT,
          prompt = "Select all prime numbers listed below.",
          points = 2.0,
          options = listOf(
            TemplateOption("a", "2"),
            TemplateOption("b", "4"),
            TemplateOption("c", "5"),
            TemplateOption("d", "9"),
          ),
          answerKey = TemplateAnswerKey(correctOptionIds = listOf("a", "c")),
        ),
        TemplateQuestion(
          questionId = "q3",
          type = QuestionType.TRUE_FALSE,
          prompt = "Water boils at 100 degrees Celsius at standard sea-level atmospheric pressure.",
          points = 1.0,
          answerKey = TemplateAnswerKey(correctBoolean = true),
        ),
        TemplateQuestion(
          questionId = "q4",
          type = QuestionType.SHORT_ANSWER,
          prompt = "What is the chemical symbol for Sodium?",
          points = 2.0,
          answerKey = TemplateAnswerKey(acceptedAnswers = listOf("Na", "NA")),
        ),
        TemplateQuestion(
          questionId = "q5",
          type = QuestionType.SHORT_ANSWER,
          prompt = "In one or two sentences, explain why sunlight is important for photosynthesis.",
          points = 3.0,
          answerKey = null,
        ),
      ),
    )
    return prettyJson.encodeToString(sample) + "\n"
  }
}

/**
 * Strict validator and parser for teacher-authored Exam Questionnaire JSON files.
 */
object ExamQuestionnaireParser {
  const val MAX_EXAM_JSON_BYTES = 256 * 1024
  const val MAX_QUESTIONS = 200
  const val MAX_OPTIONS_PER_QUESTION = 10
  const val MAX_ACCEPTED_SHORT_ANSWERS = 20

  private val VALID_ID = Regex("^[A-Za-z0-9._-]{1,64}$")
  private val VALID_OPTION_ID = Regex("^[A-Za-z0-9._-]{1,32}$")
  private val VALID_JOIN_CODE = Regex("^[A-Za-z0-9]{4,16}$")

  private val parserJson = Json {
    ignoreUnknownKeys = true
    isLenient = false
  }

  fun parse(rawJson: String, fallbackExamId: String): ExamDefinition {
    val byteCount = rawJson.toByteArray(Charsets.UTF_8).size
    if (byteCount == 0) {
      fail("Exam questionnaire file is empty.")
    }
    if (byteCount > MAX_EXAM_JSON_BYTES) {
      fail("Exam questionnaire file is too large (maximum ${MAX_EXAM_JSON_BYTES / 1024} KB).")
    }

    val cleaned = rawJson.removePrefix("\uFEFF").trim()
    val template = try {
      parserJson.decodeFromString<ExamQuestionnaireTemplate>(cleaned)
    } catch (e: Exception) {
      fail("Invalid exam JSON format: ${e.message?.lineSequence()?.firstOrNull() ?: "unable to parse file"}")
    }

    if (template.templateVersion != 1) {
      fail("Unsupported templateVersion '${template.templateVersion}'. Expected 1.")
    }

    val examId = template.examId?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackExamId
    if (!VALID_ID.matches(examId)) {
      fail("Invalid examId '$examId'. Use 1-64 letters, digits, '.', '_', or '-'.")
    }

    val title = template.title.trim()
    if (title.length !in 2..120) {
      fail("Exam title must be between 2 and 120 characters.")
    }

    val joinCode = template.joinCode.trim().uppercase()
    if (!VALID_JOIN_CODE.matches(joinCode)) {
      fail("Join code must be 4-16 letters or digits (no spaces or symbols).")
    }

    if (template.durationMinutes !in 1..480) {
      fail("durationMinutes must be between 1 and 480.")
    }

    val sectionName = template.sectionName?.trim()?.takeIf { it.isNotEmpty() }
    if (sectionName != null && sectionName.length > 64) {
      fail("sectionName must be 64 characters or fewer.")
    }

    val instructions = template.instructions?.trim()?.takeIf { it.isNotEmpty() }
    if (instructions != null && instructions.length > 2000) {
      fail("instructions must be 2,000 characters or fewer.")
    }

    if (template.questions.isEmpty()) {
      fail("Exam questionnaire must contain at least 1 question.")
    }
    if (template.questions.size > MAX_QUESTIONS) {
      fail("Exam questionnaire cannot exceed $MAX_QUESTIONS questions.")
    }

    val seenQuestionIds = mutableSetOf<String>()
    val questions = template.questions.mapIndexed { idx, q ->
      val label = "Question #${idx + 1}"
      val qid = q.questionId.trim()
      if (!VALID_ID.matches(qid)) {
        fail("$label: invalid questionId '$qid' (use 1-64 letters, digits, '.', '_', or '-').")
      }
      if (!seenQuestionIds.add(qid)) {
        fail("$label: duplicate questionId '$qid'.")
      }

      val prompt = q.prompt.trim()
      if (prompt.length !in 1..2000) {
        fail("$label ($qid): prompt must be between 1 and 2,000 characters.")
      }

      if (q.points.isNaN() || q.points.isInfinite() || q.points <= 0.0 || q.points > 1000.0) {
        fail("$label ($qid): points must be a positive number up to 1000.")
      }

      when (q.type) {
        QuestionType.SINGLE_CHOICE -> {
          val options = validateOptions(q.options, label, qid)
          val optionIds = options.map { it.optionId }.toSet()
          val correctId = q.answerKey?.correctOptionId?.trim()?.takeIf { it.isNotEmpty() }
            ?: fail("$label ($qid): SINGLE_CHOICE requires answerKey.correctOptionId.")
          if (correctId !in optionIds) {
            fail("$label ($qid): correctOptionId '$correctId' does not match any optionId.")
          }
          ServerQuestion(
            questionId = qid,
            type = q.type,
            prompt = prompt,
            points = q.points,
            options = options,
            answerKey = AnswerKey.SingleChoice(correctId),
          )
        }

        QuestionType.MULTIPLE_SELECT -> {
          val options = validateOptions(q.options, label, qid)
          val optionIds = options.map { it.optionId }.toSet()
          val correctIds = q.answerKey?.correctOptionIds
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
          if (correctIds.isEmpty()) {
            fail("$label ($qid): MULTIPLE_SELECT requires non-empty answerKey.correctOptionIds.")
          }
          val unknown = correctIds - optionIds
          if (unknown.isNotEmpty()) {
            fail("$label ($qid): correctOptionIds contains unknown option(s): ${unknown.joinToString(", ")}.")
          }
          ServerQuestion(
            questionId = qid,
            type = q.type,
            prompt = prompt,
            points = q.points,
            options = options,
            answerKey = AnswerKey.MultipleSelect(correctIds),
          )
        }

        QuestionType.TRUE_FALSE -> {
          val correctBool = q.answerKey?.correctBoolean
            ?: fail("$label ($qid): TRUE_FALSE requires answerKey.correctBoolean (true or false).")
          ServerQuestion(
            questionId = qid,
            type = q.type,
            prompt = prompt,
            points = q.points,
            answerKey = AnswerKey.TrueFalse(correctBool),
          )
        }

        QuestionType.SHORT_ANSWER -> {
          val key = if (q.answerKey == null) {
            null
          } else {
            val accepted = q.answerKey.acceptedAnswers
              ?.map { it.trim() }
              ?.filter { it.isNotEmpty() }
              ?.toSet()
              .orEmpty()
            if (accepted.isEmpty()) {
              fail("$label ($qid): SHORT_ANSWER answerKey must list at least one acceptedAnswers value (or omit answerKey for manual review).")
            }
            if (accepted.size > MAX_ACCEPTED_SHORT_ANSWERS) {
              fail("$label ($qid): acceptedAnswers cannot exceed $MAX_ACCEPTED_SHORT_ANSWERS entries.")
            }
            if (accepted.any { it.length > 200 }) {
              fail("$label ($qid): each acceptedAnswers entry must be 200 characters or fewer.")
            }
            AnswerKey.ShortAnswer(accepted)
          }
          ServerQuestion(
            questionId = qid,
            type = q.type,
            prompt = prompt,
            points = q.points,
            answerKey = key,
          )
        }
      }
    }

    return ExamDefinition(
      examId = examId,
      title = title,
      joinCode = joinCode,
      schemaVersion = 1,
      instructions = instructions,
      defaultDurationMs = template.durationMinutes * 60_000L,
      shuffleQuestions = template.shuffleQuestions,
      shuffleOptions = template.shuffleOptions,
      questions = questions,
      sectionName = sectionName,
      isPracticeMode = template.isPracticeMode,
    )
  }

  private fun validateOptions(
    rawOptions: List<TemplateOption>?,
    label: String,
    questionId: String,
  ): List<ServerOption> {
    if (rawOptions == null || rawOptions.size < 2) {
      fail("$label ($questionId): choice questions require at least 2 options.")
    }
    if (rawOptions.size > MAX_OPTIONS_PER_QUESTION) {
      fail("$label ($questionId): cannot have more than $MAX_OPTIONS_PER_QUESTION options.")
    }
    val seenOptionIds = mutableSetOf<String>()
    return rawOptions.mapIndexed { idx, opt ->
      val oid = opt.optionId.trim()
      if (!VALID_OPTION_ID.matches(oid)) {
        fail("$label ($questionId): option #${idx + 1} has invalid optionId '$oid'.")
      }
      if (!seenOptionIds.add(oid)) {
        fail("$label ($questionId): duplicate optionId '$oid'.")
      }
      val text = opt.text.trim()
      if (text.length !in 1..500) {
        fail("$label ($questionId): option '$oid' text must be 1-500 characters.")
      }
      ServerOption(optionId = oid, text = text)
    }
  }

  private fun fail(message: String): Nothing {
    throw EngineException(
      httpStatus = 400,
      error = ErrorResponse(ErrorCode.VALIDATION_FAILED, message, retryable = false),
    )
  }
}
