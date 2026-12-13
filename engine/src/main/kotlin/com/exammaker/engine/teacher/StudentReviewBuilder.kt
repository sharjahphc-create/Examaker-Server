package com.exammaker.engine.teacher

import com.exammaker.engine.model.AcceptedAnswer
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.MultipleSelectPayload
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.ShortAnswerPayload
import com.exammaker.engine.model.SingleChoicePayload
import com.exammaker.engine.model.SubmissionRecord
import com.exammaker.engine.model.TrueFalsePayload
import kotlin.math.round

/**
 * Pure-JVM builder for per-student answer reviews ([StudentReview]) and layout-neutral
 * paginated review documents ([ReviewDocument]) for PDF rendering.
 *
 * Security & privacy rules:
 * - `includeCorrectAnswers` and `includeScore` both default to `false` and control their fields
 *   independently so shared copies never reveal answer keys or scores accidentally.
 * - Short answers are returned verbatim (including non-Latin and right-to-left text).
 * - Never includes PINs, tokens, salts, password hashes, or private keys.
 */
object StudentReviewBuilder {

  const val PRIVACY_FOOTER_NOTICE =
    "Personal student data — share only with this student. Once shared outside ExamMaker, this file is outside ExamMaker's control."

  fun buildStudentReview(
    exam: ExamDefinition,
    student: RosterEntry,
    submission: SubmissionRecord,
    acceptedAnswers: List<AcceptedAnswer>,
    includeCorrectAnswers: Boolean = false,
    includeScore: Boolean = false,
  ): StudentReview {
    val answersByQuestion = acceptedAnswers.associateBy { it.questionId }
    val activeQuestions = exam.questions.filterNot { it.voided }
    val totalPossiblePoints = activeQuestions.sumOf { it.points ?: 1.0 }

    var earnedTotal = 0.0
    val items = exam.questions.mapIndexed { idx, question ->
      val accepted = answersByQuestion[question.questionId]
      val (answered, studentDisplay) = formatStudentAnswer(question, accepted)
      val correctDisplay = if (includeCorrectAnswers) formatCorrectAnswer(question) else null

      val pointsPossible = if (question.voided) 0.0 else (question.points ?: 1.0)
      val evaluated = evaluateOutcome(question, accepted)
      val earnedForItem = if (evaluated == ReviewItemResult.CORRECT) pointsPossible else 0.0
      if (!question.voided) {
        earnedTotal += earnedForItem
      }

      ReviewItem(
        questionId = question.questionId,
        questionNumber = idx + 1,
        type = question.type,
        prompt = question.prompt,
        options = question.options?.map { ReviewOption(optionId = it.optionId, text = it.text) },
        answered = answered,
        studentAnswerDisplay = studentDisplay,
        correctAnswerDisplay = correctDisplay,
        result = if (includeScore) evaluated else null,
        pointsEarned = if (includeScore) round2(earnedForItem) else null,
        pointsPossible = if (includeScore) round2(pointsPossible) else null,
      )
    }

    val statusName = if (submission.serverFinalized) {
      RosterStudentStatus.SERVER_FINALIZED.name
    } else {
      RosterStudentStatus.SUBMITTED.name
    }

    return StudentReview(
      studentId = student.studentId,
      displayName = student.displayName,
      section = student.section,
      examId = exam.examId,
      examTitle = exam.title,
      submissionStatus = statusName,
      submittedAtMs = submission.serverTimestampMs,
      serverFinalized = submission.serverFinalized,
      receiptId = submission.receiptId,
      answersSha256Hex = submission.answersSha256Hex,
      includesCorrectAnswers = includeCorrectAnswers,
      includesScore = includeScore,
      earnedPoints = if (includeScore) round2(earnedTotal) else null,
      possiblePoints = if (includeScore) round2(totalPossiblePoints) else null,
      items = items,
    )
  }

  private fun formatStudentAnswer(
    question: ServerQuestion,
    accepted: AcceptedAnswer?,
  ): Pair<Boolean, String> {
    val payload = accepted?.payload ?: return false to ""
    if (payload.cleared == true) return false to ""

    val optionLabels = question.options.orEmpty().associate { it.optionId to it.text }
    return when (payload) {
      is SingleChoicePayload -> {
        val chosen = payload.selected?.takeIf { it.isNotBlank() } ?: return false to ""
        val text = optionLabels[chosen]
        true to if (text != null) "$chosen) $text" else chosen
      }
      is MultipleSelectPayload -> {
        val chosen = payload.selected.orEmpty().filter { it.isNotBlank() }
        if (chosen.isEmpty()) return false to ""
        val chosenSet = chosen.toSet()
        val ordered = question.options.orEmpty()
          .filter { it.optionId in chosenSet }
          .map { "${it.optionId}) ${it.text}" }
        val display = if (ordered.isNotEmpty()) {
          ordered.joinToString(", ")
        } else {
          chosen.joinToString(", ")
        }
        true to display
      }
      is TrueFalsePayload -> {
        val value = payload.value ?: return false to ""
        true to if (value) "True" else "False"
      }
      is ShortAnswerPayload -> {
        // Return short answer verbatim (preserve exact characters, whitespace, non-Latin and RTL text).
        val text = payload.text ?: return false to ""
        if (text.isEmpty()) false to "" else true to text
      }
    }
  }

  private fun formatCorrectAnswer(question: ServerQuestion): String {
    if (question.voided) return "Voided"
    val key = question.answerKey ?: return "Manual review"
    val optionLabels = question.options.orEmpty().associate { it.optionId to it.text }
    return when (key) {
      is AnswerKey.SingleChoice -> {
        val text = optionLabels[key.correctOptionId]
        if (text != null) "${key.correctOptionId}) $text" else key.correctOptionId
      }
      is AnswerKey.MultipleSelect -> {
        val ordered = question.options.orEmpty()
          .filter { it.optionId in key.correctOptionIds }
          .map { "${it.optionId}) ${it.text}" }
        if (ordered.isNotEmpty()) {
          ordered.joinToString(", ")
        } else {
          key.correctOptionIds.sorted().joinToString(", ")
        }
      }
      is AnswerKey.TrueFalse -> if (key.correctValue) "True" else "False"
      is AnswerKey.ShortAnswer -> {
        if (key.acceptedAnswers.isEmpty()) "Manual review" else key.acceptedAnswers.joinToString(" | ")
      }
    }
  }

  private fun evaluateOutcome(
    question: ServerQuestion,
    accepted: AcceptedAnswer?,
  ): ReviewItemResult {
    if (question.voided) return ReviewItemResult.NEEDS_MANUAL_REVIEW
    val payload = accepted?.payload ?: return ReviewItemResult.UNANSWERED
    if (payload.cleared == true) return ReviewItemResult.UNANSWERED
    val key = question.answerKey ?: return ReviewItemResult.NEEDS_MANUAL_REVIEW

    return when (payload) {
      is SingleChoicePayload -> {
        val k = key as? AnswerKey.SingleChoice ?: return ReviewItemResult.NEEDS_MANUAL_REVIEW
        val chosen = payload.selected ?: return ReviewItemResult.UNANSWERED
        if (chosen == k.correctOptionId) ReviewItemResult.CORRECT else ReviewItemResult.INCORRECT
      }
      is MultipleSelectPayload -> {
        val k = key as? AnswerKey.MultipleSelect ?: return ReviewItemResult.NEEDS_MANUAL_REVIEW
        val chosen = payload.selected?.toSet() ?: return ReviewItemResult.UNANSWERED
        if (chosen.isEmpty()) return ReviewItemResult.UNANSWERED
        if (chosen == k.correctOptionIds) ReviewItemResult.CORRECT else ReviewItemResult.INCORRECT
      }
      is TrueFalsePayload -> {
        val k = key as? AnswerKey.TrueFalse ?: return ReviewItemResult.NEEDS_MANUAL_REVIEW
        val chosen = payload.value ?: return ReviewItemResult.UNANSWERED
        if (chosen == k.correctValue) ReviewItemResult.CORRECT else ReviewItemResult.INCORRECT
      }
      is ShortAnswerPayload -> {
        val k = key as? AnswerKey.ShortAnswer ?: return ReviewItemResult.NEEDS_MANUAL_REVIEW
        val text = payload.text?.trim() ?: return ReviewItemResult.UNANSWERED
        if (text.isEmpty()) return ReviewItemResult.UNANSWERED
        if (k.acceptedAnswers.isEmpty()) return ReviewItemResult.NEEDS_MANUAL_REVIEW
        val matched = k.acceptedAnswers.any { it.trim().equals(text, ignoreCase = true) }
        if (matched) ReviewItemResult.CORRECT else ReviewItemResult.INCORRECT
      }
    }
  }

  private fun round2(value: Double): Double = round(value * 100.0) / 100.0
}

/**
 * Layout-neutral review document model in `:engine` so pagination and content rules are tested
 * in pure JVM while Android renders the pages to PDF via `android.graphics.pdf.PdfDocument`.
 */
data class ReviewDocumentHeader(
  val examTitle: String,
  val studentName: String,
  val studentId: String,
  val section: String,
  val submittedAtMs: Long?,
  val submissionStatus: String,
  val scoreSummary: String?,
)

data class ReviewDocumentFooter(
  val pageNumber: Int,
  val totalPages: Int,
  val pageLabel: String,
  val receiptId: String?,
  val answersSha256Hex: String?,
  val privacyNotice: String,
)

sealed class ReviewDocumentBlock {
  abstract val estimatedLines: Int

  data class QuestionPromptBlock(
    val questionNumber: Int,
    val questionId: String,
    val type: QuestionType,
    val prompt: String,
    override val estimatedLines: Int,
  ) : ReviewDocumentBlock()

  data class OptionsBlock(
    val options: List<ReviewOption>,
    override val estimatedLines: Int,
  ) : ReviewDocumentBlock()

  data class StudentAnswerChunk(
    val label: String?,
    val text: String,
    val isContinuation: Boolean,
    val unanswered: Boolean,
    override val estimatedLines: Int,
  ) : ReviewDocumentBlock()

  data class CorrectAnswerBlock(
    val text: String,
    override val estimatedLines: Int,
  ) : ReviewDocumentBlock()

  data class ScoreBlock(
    val resultLabel: String,
    val pointsLabel: String,
    override val estimatedLines: Int,
  ) : ReviewDocumentBlock()
}

data class ReviewDocumentPage(
  val pageNumber: Int,
  val totalPages: Int,
  val header: ReviewDocumentHeader,
  val blocks: List<ReviewDocumentBlock>,
  val footer: ReviewDocumentFooter,
)

data class ReviewDocument(
  val review: StudentReview,
  val header: ReviewDocumentHeader,
  val pages: List<ReviewDocumentPage>,
)

interface ReviewPdfRenderer {
  fun renderToPdfBytes(document: ReviewDocument): ByteArray
}

object ReviewDocumentBuilder {
  const val DEFAULT_MAX_LINES_PER_PAGE = 44
  const val DEFAULT_CHARS_PER_LINE = 78

  fun build(
    review: StudentReview,
    maxLinesPerPage: Int = DEFAULT_MAX_LINES_PER_PAGE,
    charsPerLine: Int = DEFAULT_CHARS_PER_LINE,
  ): ReviewDocument {
    val safeMaxLines = maxLinesPerPage.coerceAtLeast(12)
    val safeChars = charsPerLine.coerceAtLeast(30)

    val scoreSummary = if (review.includesScore && review.earnedPoints != null && review.possiblePoints != null) {
      "Score: ${review.earnedPoints} / ${review.possiblePoints}"
    } else {
      null
    }

    val header = ReviewDocumentHeader(
      examTitle = review.examTitle,
      studentName = review.displayName,
      studentId = review.studentId,
      section = review.section,
      submittedAtMs = review.submittedAtMs,
      submissionStatus = review.submissionStatus,
      scoreSummary = scoreSummary,
    )

    val rawBlocks = mutableListOf<ReviewDocumentBlock>()
    for (item in review.items) {
      val promptLines = estimateWrappedLines(item.prompt, safeChars) + 2
      rawBlocks.add(
        ReviewDocumentBlock.QuestionPromptBlock(
          questionNumber = item.questionNumber,
          questionId = item.questionId,
          type = item.type,
          prompt = item.prompt,
          estimatedLines = promptLines,
        ),
      )

      val options = item.options.orEmpty()
      if (options.isNotEmpty()) {
        val optionLines = options.sumOf { estimateWrappedLines("${it.optionId}) ${it.text}", safeChars - 4) }
        rawBlocks.add(
          ReviewDocumentBlock.OptionsBlock(
            options = options,
            estimatedLines = optionLines + 1,
          ),
        )
      }

      if (!item.answered) {
        rawBlocks.add(
          ReviewDocumentBlock.StudentAnswerChunk(
            label = "Student answer:",
            text = "Not answered",
            isContinuation = false,
            unanswered = true,
            estimatedLines = 2,
          ),
        )
      } else {
        // Split very long answers (e.g., 5,000+ characters) into page-safe chunks so pagination
        // never overflows a single A4 page and preserves every single character.
        val maxChunkLines = (safeMaxLines - 6).coerceAtLeast(8)
        val chunks = splitLongTextForPagination(
          text = item.studentAnswerDisplay,
          charsPerLine = safeChars,
          maxLinesPerChunk = maxChunkLines,
        )
        chunks.forEachIndexed { chunkIdx, chunkText ->
          val lines = estimateWrappedLines(chunkText, safeChars) + 1
          rawBlocks.add(
            ReviewDocumentBlock.StudentAnswerChunk(
              label = if (chunkIdx == 0) "Student answer:" else "Student answer (cont.):",
              text = chunkText,
              isContinuation = chunkIdx > 0,
              unanswered = false,
              estimatedLines = lines,
            ),
          )
        }
      }

      if (review.includesCorrectAnswers && item.correctAnswerDisplay != null) {
        val lines = estimateWrappedLines(item.correctAnswerDisplay, safeChars) + 1
        rawBlocks.add(
          ReviewDocumentBlock.CorrectAnswerBlock(
            text = item.correctAnswerDisplay,
            estimatedLines = lines,
          ),
        )
      }

      if (review.includesScore && item.result != null) {
        val pts = "${item.pointsEarned ?: 0.0} / ${item.pointsPossible ?: 0.0} pts"
        rawBlocks.add(
          ReviewDocumentBlock.ScoreBlock(
            resultLabel = item.result.name,
            pointsLabel = pts,
            estimatedLines = 2,
          ),
        )
      }
    }

    val pageBuckets = mutableListOf<MutableList<ReviewDocumentBlock>>()
    var currentBucket = mutableListOf<ReviewDocumentBlock>()
    var usedLines = 0

    for (block in rawBlocks) {
      if (currentBucket.isNotEmpty() && usedLines + block.estimatedLines > safeMaxLines) {
        pageBuckets.add(currentBucket)
        currentBucket = mutableListOf()
        usedLines = 0
      }
      currentBucket.add(block)
      usedLines += block.estimatedLines
    }
    if (currentBucket.isNotEmpty() || pageBuckets.isEmpty()) {
      pageBuckets.add(currentBucket)
    }

    val totalPages = pageBuckets.size
    val pages = pageBuckets.mapIndexed { idx, bucket ->
      val pageNum = idx + 1
      ReviewDocumentPage(
        pageNumber = pageNum,
        totalPages = totalPages,
        header = header,
        blocks = bucket,
        footer = ReviewDocumentFooter(
          pageNumber = pageNum,
          totalPages = totalPages,
          pageLabel = "Page $pageNum of $totalPages",
          receiptId = review.receiptId,
          answersSha256Hex = review.answersSha256Hex,
          privacyNotice = StudentReviewBuilder.PRIVACY_FOOTER_NOTICE,
        ),
      )
    }

    return ReviewDocument(
      review = review,
      header = header,
      pages = pages,
    )
  }

  private fun estimateWrappedLines(text: String, charsPerLine: Int): Int {
    if (text.isEmpty()) return 1
    var total = 0
    for (paragraph in text.split('\n')) {
      val len = paragraph.length
      total += if (len == 0) 1 else ((len + charsPerLine - 1) / charsPerLine)
    }
    return total.coerceAtLeast(1)
  }

  private fun splitLongTextForPagination(
    text: String,
    charsPerLine: Int,
    maxLinesPerChunk: Int,
  ): List<String> {
    if (estimateWrappedLines(text, charsPerLine) <= maxLinesPerChunk) {
      return listOf(text)
    }
    val maxCharsPerChunk = (charsPerLine * maxLinesPerChunk).coerceAtLeast(200)
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
      val tentativeEnd = (start + maxCharsPerChunk).coerceAtMost(text.length)
      val end = if (tentativeEnd < text.length) {
        // Prefer splitting at a newline or space near the boundary so words stay readable,
        // without ever dropping characters.
        val lastNewline = text.lastIndexOf('\n', tentativeEnd - 1)
        val lastSpace = text.lastIndexOf(' ', tentativeEnd - 1)
        when {
          lastNewline > start + (maxCharsPerChunk / 2) -> lastNewline + 1
          lastSpace > start + (maxCharsPerChunk / 2) -> lastSpace + 1
          else -> tentativeEnd
        }
      } else {
        tentativeEnd
      }
      chunks.add(text.substring(start, end))
      start = end
    }
    return chunks
  }
}
