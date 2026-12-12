package com.exammaker.engine.teacher

/**
 * Pure-JVM RFC 4180 CSV exporter for graded exam results.
 *
 * Security guarantees:
 * - Neutralizes spreadsheet formula injection (`=`, `+`, `-`, `@`, `\t`, `\r`) by prefixing a
 *   leading apostrophe on untrusted string columns.
 * - Never includes PINs, PIN hashes, session tokens, or private keys.
 */
object ResultsCsvExporter {

  fun exportResultsCsv(report: ExamResultsReport): String {
    val sb = StringBuilder()
    sb.appendLine(
      "student_id,display_name,section,submission_status,earned_points,possible_points,percentage,correct,incorrect,unanswered,manual_review,server_finalized,receipt_id,regrade_version",
    )
    for (row in report.studentResults) {
      val cells = listOf(
        csvCell(sanitizeFormula(row.studentId)),
        csvCell(sanitizeFormula(row.displayName)),
        csvCell(sanitizeFormula(row.section)),
        csvCell(row.submissionStatus.name),
        row.earnedPoints.toString(),
        row.possiblePoints.toString(),
        row.percentage.toString(),
        row.correctCount.toString(),
        row.incorrectCount.toString(),
        row.unansweredCount.toString(),
        row.manualReviewCount.toString(),
        row.serverFinalized.toString(),
        csvCell(row.receiptId.orEmpty()),
        report.regradeVersion.toString(),
      )
      sb.appendLine(cells.joinToString(","))
    }
    return sb.toString()
  }

  internal fun sanitizeFormula(value: String): String {
    if (value.isEmpty()) return value
    val first = value[0]
    return if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
      "'$value"
    } else {
      value
    }
  }

  private fun csvCell(value: String): String {
    val needsQuoting = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
    return if (needsQuoting) {
      "\"${value.replace("\"", "\"\"")}\""
    } else {
      value
    }
  }
}
