package com.exammaker.engine.teacher

import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion

data class QuestionCsvParseOutput(
  val questions: List<ServerQuestion>,
  val errors: List<QuestionCsvError>,
  val warnings: List<String>,
)

/**
 * Pure-JVM RFC 4180 question CSV parser matching `x-question-csv-format` in `api/teacher-openapi.yaml`:
 * - UTF-8 with or without BOM
 * - Comma (`,`) or semicolon (`;`) separator (auto-detected from header row)
 * - RFC 4180 quoting including commas, semicolons, escaped quotes (`""`), and newlines inside quotes
 * - All fields treated strictly as plain text (cells starting with `=`, `+`, `-`, `@` stay literal text)
 * - Maximum 500 question rows
 * - All-or-nothing validation: every error identifies exact 1-based `row` (header = row 1),
 *   exact `column`, and a plain-language fix.
 */
object QuestionCsvParser {
  const val MAX_ROWS = 500
  const val MAX_PROMPT_LENGTH = 4000
  const val MAX_OPTION_LENGTH = 500
  const val MAX_CSV_BYTES = 1_000_000
  const val DEFAULT_TEMPLATE_FILENAME = "exammaker_questions_template.csv"

  private val VALID_QUESTION_ID = Regex("^[A-Za-z0-9._-]{1,64}$")

  private val REQUIRED_COLUMNS = listOf(
    "type",
    "prompt",
    "option_1",
    "option_2",
    "correct",
  )

  private val HEADER_LINE =
    "type,prompt,option_1,option_2,option_3,option_4,option_5,option_6,correct,points,question_id"

  /**
   * UTF-8 with BOM sample question CSV containing one valid example of each of the 4 question types.
   */
  fun sampleQuestionTemplateCsv(): String {
    val lines = listOf(
      HEADER_LINE,
      "SINGLE_CHOICE,\"Which gas makes up the largest share of Earth's atmosphere?\",Oxygen,Nitrogen,Carbon Dioxide,Argon,,,2,2,q1",
      "MULTIPLE_SELECT,Select all prime numbers listed below.,2,4,5,9,,,1|3,2,q2",
      "TRUE_FALSE,Water boils at 100 degrees Celsius at standard sea-level pressure.,,,,,,,TRUE,1,q3",
      "SHORT_ANSWER,What is the capital city of Egypt?,,,,,,,Cairo|Al Qahira,2,q4",
    )
    return "\uFEFF" + lines.joinToString("\n") + "\n"
  }

  fun parse(csvText: String): QuestionCsvParseOutput {
    if (csvText.toByteArray(Charsets.UTF_8).size > MAX_CSV_BYTES) {
      return QuestionCsvParseOutput(
        questions = emptyList(),
        errors = listOf(
          QuestionCsvError(
            row = 1,
            column = "file",
            message = "CSV file is larger than the 1 MB limit. Split the exam or remove unused columns.",
          ),
        ),
        warnings = emptyList(),
      )
    }

    val cleaned = csvText.removePrefix("\uFEFF")
    if (cleaned.isBlank()) {
      return QuestionCsvParseOutput(
        questions = emptyList(),
        errors = listOf(
          QuestionCsvError(
            row = 1,
            column = "header",
            message = "CSV file is empty. Add the header row: $HEADER_LINE",
          ),
        ),
        warnings = emptyList(),
      )
    }

    val delimiter = detectDelimiter(cleaned)
    val parsedRecords = parseRfc4180Records(cleaned, delimiter)
    val nonEmptyRecords = parsedRecords.filter { rec ->
      rec.fields.any { it.isNotBlank() }
    }
    if (nonEmptyRecords.isEmpty()) {
      return QuestionCsvParseOutput(
        questions = emptyList(),
        errors = listOf(
          QuestionCsvError(
            row = 1,
            column = "header",
            message = "CSV file has no rows. Add the header row: $HEADER_LINE",
          ),
        ),
        warnings = emptyList(),
      )
    }

    val headerRecord = nonEmptyRecords.first()
    val headerMap = LinkedHashMap<String, Int>()
    headerRecord.fields.forEachIndexed { idx, rawName ->
      val normalized = rawName.trim().lowercase().replace(" ", "_")
      if (normalized.isNotEmpty() && !headerMap.containsKey(normalized)) {
        headerMap[normalized] = idx
      }
    }

    val errors = mutableListOf<QuestionCsvError>()
    val warnings = mutableListOf<String>()

    for (req in REQUIRED_COLUMNS) {
      if (!headerMap.containsKey(req)) {
        errors.add(
          QuestionCsvError(
            row = headerRecord.startRow,
            column = req,
            message = "Missing required column '$req'. Use header: $HEADER_LINE",
          ),
        )
      }
    }
    if (errors.isNotEmpty()) {
      return QuestionCsvParseOutput(emptyList(), errors, warnings)
    }

    val dataRecords = nonEmptyRecords.drop(1)
    if (dataRecords.isEmpty()) {
      return QuestionCsvParseOutput(
        questions = emptyList(),
        errors = listOf(
          QuestionCsvError(
            row = 2,
            column = "type",
            message = "No question rows found below the header. Add at least one question.",
          ),
        ),
        warnings = warnings,
      )
    }

    if (dataRecords.size > MAX_ROWS) {
      errors.add(
        QuestionCsvError(
          row = dataRecords[MAX_ROWS].startRow,
          column = "row_limit",
          message = "CSV has ${dataRecords.size} question rows, exceeding the maximum of $MAX_ROWS rows. Remove extra rows.",
        ),
      )
      return QuestionCsvParseOutput(emptyList(), errors, warnings)
    }

    fun fieldAt(record: CsvRecord, columnName: String): String {
      val idx = headerMap[columnName] ?: return ""
      return record.fields.getOrNull(idx).orEmpty()
    }

    val questions = mutableListOf<ServerQuestion>()
    val seenIds = mutableSetOf<String>()

    dataRecords.forEachIndexed { dataIndex, record ->
      val rowNum = record.startRow
      val rowErrorsStart = errors.size

      // 1. type
      val rawType = fieldAt(record, "type").trim()
      val questionType = parseQuestionType(rawType)
      if (questionType == null) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "type",
            message = "Unknown question type '$rawType'. Use SINGLE_CHOICE, MULTIPLE_SELECT, TRUE_FALSE, or SHORT_ANSWER.",
          ),
        )
      }

      // 2. prompt (keep literal text including leading = + - @; trim only outer whitespace)
      val prompt = fieldAt(record, "prompt").trim()
      if (prompt.isEmpty()) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "prompt",
            message = "Question prompt is required. Enter the question text in the prompt column.",
          ),
        )
      } else if (prompt.length > MAX_PROMPT_LENGTH) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "prompt",
            message = "Prompt is ${prompt.length} characters, exceeding the $MAX_PROMPT_LENGTH character limit.",
          ),
        )
      }

      // 3. points (optional, default 1.0, min 0.0)
      val rawPoints = fieldAt(record, "points").trim()
      val points = if (rawPoints.isEmpty()) {
        1.0
      } else {
        val parsed = rawPoints.toDoubleOrNull()
        if (parsed == null || parsed.isNaN() || parsed.isInfinite() || parsed < 0.0) {
          errors.add(
            QuestionCsvError(
              row = rowNum,
              column = "points",
              message = "Invalid points value '$rawPoints'. Enter a number 0 or greater, or leave blank for default 1.",
            ),
          )
          1.0
        } else {
          parsed
        }
      }

      // 4. question_id (optional, defaults to q1, q2, ...; must be unique)
      val rawQuestionId = fieldAt(record, "question_id").trim()
      val questionId = if (rawQuestionId.isEmpty()) "q${dataIndex + 1}" else rawQuestionId
      if (!VALID_QUESTION_ID.matches(questionId)) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "question_id",
            message = "Invalid question_id '$questionId'. Use 1-64 letters, digits, '.', '_', or '-'.",
          ),
        )
      } else if (!seenIds.add(questionId)) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "question_id",
            message = "Duplicate question_id '$questionId'. Every question must have a unique question_id.",
          ),
        )
      }

      // 5. options (option_1..option_6)
      val rawOptions = (1..6).map { n -> n to fieldAt(record, "option_$n").trim() }
      val rawCorrect = fieldAt(record, "correct").trim()

      var serverOptions: List<ServerOption>? = null
      var answerKey: AnswerKey? = null

      when (questionType) {
        QuestionType.SINGLE_CHOICE, QuestionType.MULTIPLE_SELECT -> {
          val built = validateChoiceOptions(rowNum, rawOptions, errors)
          serverOptions = built
          if (built != null) {
            answerKey = if (questionType == QuestionType.SINGLE_CHOICE) {
              parseSingleChoiceCorrect(rowNum, rawCorrect, built.size, errors)
            } else {
              parseMultipleSelectCorrect(rowNum, rawCorrect, built.size, errors)
            }
          }
        }

        QuestionType.TRUE_FALSE -> {
          if (rawOptions.any { it.second.isNotEmpty() }) {
            warnings.add("Row $rowNum: option columns were ignored for TRUE_FALSE question '$questionId'.")
          }
          answerKey = when (rawCorrect.uppercase()) {
            "TRUE" -> AnswerKey.TrueFalse(true)
            "FALSE" -> AnswerKey.TrueFalse(false)
            else -> {
              errors.add(
                QuestionCsvError(
                  row = rowNum,
                  column = "correct",
                  message = "Invalid TRUE_FALSE answer '$rawCorrect'. Enter TRUE or FALSE.",
                ),
              )
              null
            }
          }
        }

        QuestionType.SHORT_ANSWER -> {
          if (rawOptions.any { it.second.isNotEmpty() }) {
            warnings.add("Row $rowNum: option columns were ignored for SHORT_ANSWER question '$questionId'.")
          }
          if (rawCorrect.isEmpty()) {
            answerKey = null
            warnings.add("Row $rowNum: no accepted answers listed for '$questionId'; it will be flagged for manual review.")
          } else {
            val accepted = rawCorrect.split('|')
              .map { it.trim() }
              .filter { it.isNotEmpty() }
              .toSet()
            if (accepted.isEmpty()) {
              errors.add(
                QuestionCsvError(
                  row = rowNum,
                  column = "correct",
                  message = "SHORT_ANSWER correct column has only separators. Enter accepted answers separated by '|' or leave blank for manual review.",
                ),
              )
            } else {
              answerKey = AnswerKey.ShortAnswer(accepted)
            }
          }
        }

        null -> Unit
      }

      if (errors.size == rowErrorsStart && questionType != null) {
        questions.add(
          ServerQuestion(
            questionId = questionId,
            type = questionType,
            prompt = prompt,
            points = points,
            options = serverOptions,
            answerKey = answerKey,
          ),
        )
      }
    }

    return if (errors.isEmpty()) {
      QuestionCsvParseOutput(questions = questions, errors = emptyList(), warnings = warnings)
    } else {
      // All-or-nothing: return no questions when any row has an error.
      QuestionCsvParseOutput(questions = emptyList(), errors = errors, warnings = warnings)
    }
  }

  private fun parseQuestionType(raw: String): QuestionType? =
    when (raw.uppercase()) {
      "SINGLE_CHOICE" -> QuestionType.SINGLE_CHOICE
      "MULTIPLE_SELECT" -> QuestionType.MULTIPLE_SELECT
      "TRUE_FALSE" -> QuestionType.TRUE_FALSE
      "SHORT_ANSWER" -> QuestionType.SHORT_ANSWER
      else -> null
    }

  private fun validateChoiceOptions(
    rowNum: Int,
    rawOptions: List<Pair<Int, String>>,
    errors: MutableList<QuestionCsvError>,
  ): List<ServerOption>? {
    var seenBlank = false
    var firstBlankIndex = -1
    val nonEmpty = mutableListOf<Pair<Int, String>>()

    for ((num, text) in rawOptions) {
      if (text.isEmpty()) {
        if (!seenBlank) {
          seenBlank = true
          firstBlankIndex = num
        }
      } else {
        if (seenBlank) {
          errors.add(
            QuestionCsvError(
              row = rowNum,
              column = "option_$firstBlankIndex",
              message = "Gap in options: option_$num is filled while option_$firstBlankIndex is empty. Fill options in order starting at option_1 with no gaps.",
            ),
          )
          return null
        }
        if (text.length > MAX_OPTION_LENGTH) {
          errors.add(
            QuestionCsvError(
              row = rowNum,
              column = "option_$num",
              message = "option_$num exceeds the $MAX_OPTION_LENGTH character limit.",
            ),
          )
          return null
        }
        nonEmpty.add(num to text)
      }
    }

    if (nonEmpty.size < 2) {
      val missingCol = if (nonEmpty.isEmpty()) "option_1" else "option_2"
      errors.add(
        QuestionCsvError(
          row = rowNum,
          column = missingCol,
          message = "Choice questions require at least 2 options. Fill option_1 and option_2.",
        ),
      )
      return null
    }

    // Server assigns option IDs (opt_1, opt_2, ...); CSV uses 1-based option numbers only.
    return nonEmpty.map { (num, text) ->
      ServerOption(optionId = "opt_$num", text = text)
    }
  }

  private fun parseSingleChoiceCorrect(
    rowNum: Int,
    rawCorrect: String,
    optionCount: Int,
    errors: MutableList<QuestionCsvError>,
  ): AnswerKey.SingleChoice? {
    val num = rawCorrect.toIntOrNull()
    if (num == null || num !in 1..optionCount) {
      errors.add(
        QuestionCsvError(
          row = rowNum,
          column = "correct",
          message = "SINGLE_CHOICE correct value '$rawCorrect' must be an option number between 1 and $optionCount.",
        ),
      )
      return null
    }
    return AnswerKey.SingleChoice("opt_$num")
  }

  private fun parseMultipleSelectCorrect(
    rowNum: Int,
    rawCorrect: String,
    optionCount: Int,
    errors: MutableList<QuestionCsvError>,
  ): AnswerKey.MultipleSelect? {
    val parts = rawCorrect.split('|').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) {
      errors.add(
        QuestionCsvError(
          row = rowNum,
          column = "correct",
          message = "MULTIPLE_SELECT requires option numbers separated by '|', for example 1|3.",
        ),
      )
      return null
    }
    val ids = LinkedHashSet<String>()
    for (part in parts) {
      val num = part.toIntOrNull()
      if (num == null || num !in 1..optionCount) {
        errors.add(
          QuestionCsvError(
            row = rowNum,
            column = "correct",
            message = "Option number '$part' in correct column is out of range (must be between 1 and $optionCount).",
          ),
        )
        return null
      }
      ids.add("opt_$num")
    }
    return AnswerKey.MultipleSelect(ids)
  }

  private data class CsvRecord(
    val startRow: Int,
    val fields: List<String>,
  )

  private fun detectDelimiter(text: String): Char {
    var inQuotes = false
    var commas = 0
    var semicolons = 0
    var i = 0
    while (i < text.length) {
      val ch = text[i]
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < text.length && text[i + 1] == '"') {
            i += 2
            continue
          }
          inQuotes = false
        }
      } else {
        when (ch) {
          '"' -> inQuotes = true
          ',' -> commas++
          ';' -> semicolons++
          '\n', '\r' -> break
        }
      }
      i++
    }
    return if (semicolons > commas) ';' else ','
  }

  /**
   * Full multi-line RFC 4180 parser preserving commas, semicolons, quotes, and newlines inside
   * quoted cells while recording the exact 1-based starting line number of each record.
   */
  private fun parseRfc4180Records(text: String, delimiter: Char): List<CsvRecord> {
    val records = mutableListOf<CsvRecord>()
    val currentFields = mutableListOf<String>()
    val cell = StringBuilder()
    var inQuotes = false
    var currentLine = 1
    var recordStartLine = 1
    var hasRecordContent = false
    var i = 0

    while (i < text.length) {
      val ch = text[i]
      if (!hasRecordContent && !inQuotes && ch != '\n' && ch != '\r') {
        recordStartLine = currentLine
        hasRecordContent = true
      }

      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < text.length && text[i + 1] == '"') {
            cell.append('"')
            i += 2
            continue
          } else {
            inQuotes = false
          }
        } else if (ch == '\r') {
          if (i + 1 < text.length && text[i + 1] == '\n') {
            cell.append('\n')
            currentLine++
            i += 2
            continue
          } else {
            cell.append('\n')
            currentLine++
          }
        } else {
          if (ch == '\n') currentLine++
          cell.append(ch)
        }
      } else {
        when (ch) {
          '"' -> {
            inQuotes = true
            hasRecordContent = true
          }
          delimiter -> {
            currentFields.add(cell.toString())
            cell.setLength(0)
            hasRecordContent = true
          }
          '\r', '\n' -> {
            if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
              i++
            }
            if (hasRecordContent || currentFields.isNotEmpty() || cell.isNotEmpty()) {
              currentFields.add(cell.toString())
              records.add(CsvRecord(startRow = recordStartLine, fields = currentFields.toList()))
              currentFields.clear()
              cell.setLength(0)
              hasRecordContent = false
            }
            currentLine++
          }
          else -> {
            cell.append(ch)
            hasRecordContent = true
          }
        }
      }
      i++
    }

    if (hasRecordContent || currentFields.isNotEmpty() || cell.isNotEmpty()) {
      currentFields.add(cell.toString())
      records.add(CsvRecord(startRow = recordStartLine, fields = currentFields.toList()))
    }
    return records
  }
}
