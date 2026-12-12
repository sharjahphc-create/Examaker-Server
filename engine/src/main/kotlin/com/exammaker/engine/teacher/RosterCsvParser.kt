package com.exammaker.engine.teacher

data class ParsedRosterRow(
  val lineNumber: Int,
  val studentId: String,
  val displayName: String,
  val section: String,
  val pin: String?,
)

data class RosterCsvParseOutput(
  val rows: List<ParsedRosterRow>,
  val errors: List<String>,
)

/**
 * Pure-JVM RFC 4180 CSV parser for classroom rosters.
 *
 * Accepts a header row with flexible column aliases:
 * - Required: `student_id` (or `studentId`, `id`), `display_name` (or `displayName`, `name`, `student_name`)
 * - Optional: `section` (or `class`, `group`), `pin` (or `passcode`)
 *
 * If no header row is recognized, falls back to positional columns: `student_id, display_name[, section[, pin]]`.
 */
object RosterCsvParser {
  const val MAX_ROWS = 500
  private val VALID_STUDENT_ID = Regex("^[A-Za-z0-9._-]{1,64}$")

  fun parse(csvText: String, defaultSection: String = ""): RosterCsvParseOutput {
    val cleaned = csvText.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
    val rawLines = cleaned.split("\n")
    val nonBlankLines = rawLines.mapIndexedNotNull { idx, line ->
      val trimmed = line.trim()
      if (trimmed.isEmpty()) null else (idx + 1) to line
    }
    if (nonBlankLines.isEmpty()) {
      return RosterCsvParseOutput(emptyList(), listOf("CSV file is empty."))
    }

    val firstFields = parseCsvLine(nonBlankLines.first().second)
    val headerMap = detectHeaderMapping(firstFields)
    val dataLines = if (headerMap != null) nonBlankLines.drop(1) else nonBlankLines
    val idCol = headerMap?.idIndex ?: 0
    val nameCol = headerMap?.nameIndex ?: 1
    val sectionCol = headerMap?.sectionIndex ?: 2
    val pinCol = headerMap?.pinIndex ?: 3

    val rows = mutableListOf<ParsedRosterRow>()
    val errors = mutableListOf<String>()
    val seenIds = mutableSetOf<String>()
    val normalizedDefaultSection = defaultSection.trim().take(64)

    for ((lineNum, rawLine) in dataLines) {
      if (rows.size >= MAX_ROWS) {
        errors.add("Row limit ($MAX_ROWS) exceeded; remaining lines skipped.")
        break
      }
      val fields = parseCsvLine(rawLine)
      val studentId = fields.getOrNull(idCol)?.trim().orEmpty()
      val displayName = fields.getOrNull(nameCol)?.trim().orEmpty()
      val rawSection = fields.getOrNull(sectionCol)?.trim().orEmpty()
      val rawPin = fields.getOrNull(pinCol)?.trim()?.takeIf { it.isNotEmpty() }

      if (studentId.isEmpty() || !VALID_STUDENT_ID.matches(studentId)) {
        errors.add("Line $lineNum: invalid student_id '$studentId' (use 1-64 letters, digits, '.', '_', or '-').")
        continue
      }
      if (!seenIds.add(studentId)) {
        errors.add("Line $lineNum: duplicate student_id '$studentId' in CSV.")
        continue
      }
      if (displayName.isEmpty() || displayName.length > 120) {
        errors.add("Line $lineNum: display_name for '$studentId' must be 1-120 characters.")
        continue
      }
      if (rawPin != null && rawPin.length !in 4..16) {
        errors.add("Line $lineNum: PIN for '$studentId' must be 4-16 characters when provided.")
        continue
      }
      val section = (if (rawSection.isNotEmpty()) rawSection else normalizedDefaultSection).take(64)
      rows.add(
        ParsedRosterRow(
          lineNumber = lineNum,
          studentId = studentId,
          displayName = displayName,
          section = section,
          pin = rawPin,
        ),
      )
    }

    return RosterCsvParseOutput(rows = rows, errors = errors)
  }

  private data class HeaderMapping(
    val idIndex: Int,
    val nameIndex: Int,
    val sectionIndex: Int?,
    val pinIndex: Int?,
  )

  private fun detectHeaderMapping(fields: List<String>): HeaderMapping? {
    val normalized = fields.map { it.trim().lowercase().replace(" ", "_") }
    val idIdx = normalized.indexOfFirst { it in setOf("student_id", "studentid", "id") }
    val nameIdx = normalized.indexOfFirst { it in setOf("display_name", "displayname", "name", "student_name", "full_name") }
    if (idIdx < 0 || nameIdx < 0) return null
    val sectionIdx = normalized.indexOfFirst { it in setOf("section", "class", "group", "section_name") }
      .takeIf { it >= 0 }
    val pinIdx = normalized.indexOfFirst { it in setOf("pin", "passcode", "code") }
      .takeIf { it >= 0 }
    return HeaderMapping(idIdx, nameIdx, sectionIdx, pinIdx)
  }

  internal fun parseCsvLine(line: String): List<String> {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
      val ch = line[i]
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < line.length && line[i + 1] == '"') {
            current.append('"')
            i += 2
            continue
          } else {
            inQuotes = false
          }
        } else {
          current.append(ch)
        }
      } else {
        when (ch) {
          '"' -> inQuotes = true
          ',' -> {
            result.add(current.toString())
            current.setLength(0)
          }
          else -> current.append(ch)
        }
      }
      i++
    }
    result.add(current.toString())
    return result
  }
}
