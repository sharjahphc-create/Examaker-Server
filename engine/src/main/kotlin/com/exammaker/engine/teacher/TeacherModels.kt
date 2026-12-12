package com.exammaker.engine.teacher

import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RegradeAction
import com.exammaker.engine.model.RegradeRecord
import com.exammaker.engine.model.RosterStudentStatus
import kotlinx.serialization.Serializable

@Serializable
data class TeacherLoginRequest(
  val password: String,
)

@Serializable
data class TeacherLoginResponse(
  val adminToken: String,
  val adminId: String,
  val expiresAtMs: Long,
)

@Serializable
data class ExamControlResponse(
  val status: ExamStatus,
  val startedAtMs: Long? = null,
  val baseDeadlineMs: Long? = null,
  val pausedAtMs: Long? = null,
  val totalPausedMs: Long = 0L,
  val endedAtMs: Long? = null,
)

@Serializable
data class ConfigureExamRequest(
  val title: String,
  val joinCode: String,
  val sectionName: String? = null,
  val isPracticeMode: Boolean = false,
  val durationMinutes: Int,
  val shuffleQuestions: Boolean = false,
  val shuffleOptions: Boolean = false,
)

@Serializable
data class RosterCsvImportRequest(
  val csvText: String,
  val defaultSection: String = "",
)

@Serializable
data class GeneratedStudentPin(
  val studentId: String,
  val displayName: String,
  val section: String,
  val pin: String,
)

@Serializable
data class RosterCsvImportResult(
  val importedCount: Int,
  val updatedCount: Int,
  val skippedCount: Int,
  val errors: List<String>,
  val sectionsDetected: List<String>,
  val generatedPins: List<GeneratedStudentPin>,
)

@Serializable
data class ExtendDeadlineRequest(
  val additionalMinutes: Int,
)

@Serializable
data class ResetPinRequest(
  val newPin: String,
)

@Serializable
data class StudentActionResponse(
  val studentId: String,
  val summary: String,
)

@Serializable
enum class NeedsReviewKind {
  NOT_ME_LOCK,
  ACCOUNT_LOCKED,
  DISCONNECTED,
  LIFECYCLE_ALERT,
  UNCONFIRMED_IDENTITY,
  SERVER_FINALIZED,
}

@Serializable
enum class NeedsReviewSeverity {
  HIGH,
  MEDIUM,
  INFO,
}

@Serializable
data class NeedsReviewItem(
  val id: String,
  val kind: NeedsReviewKind,
  val studentId: String,
  val displayName: String,
  val section: String,
  val title: String,
  val detail: String,
  val severity: NeedsReviewSeverity,
  val timestampMs: Long,
)

@Serializable
data class TeacherStudentRow(
  val studentId: String,
  val displayName: String,
  val section: String,
  val status: RosterStudentStatus,
  val connected: Boolean,
  val disconnected: Boolean,
  val lockedByNotMe: Boolean,
  val accountLocked: Boolean,
  val extraTimeMs: Long,
  val replacementApproved: Boolean,
  val answeredCount: Int,
  val totalQuestions: Int,
  val submittedAtMs: Long? = null,
  val serverFinalized: Boolean = false,
)

@Serializable
data class LiveDashboardSummary(
  val examId: String? = null,
  val examTitle: String? = null,
  val joinCode: String? = null,
  val sectionName: String? = null,
  val isPracticeMode: Boolean = false,
  val examStatus: ExamStatus = ExamStatus.NOT_STARTED,
  val baseDeadlineMs: Long? = null,
  val serverTimeMs: Long,
  val totalRoster: Int,
  val submittedCount: Int,
  val serverFinalizedCount: Int,
  val activeConnectedCount: Int,
  val disconnectedCount: Int,
  val notLoggedInCount: Int,
  val needsReviewCount: Int,
  val plainStatusLine: String,
  val sections: List<String>,
  val needsReview: List<NeedsReviewItem>,
  val students: List<TeacherStudentRow>,
)

@Serializable
data class StudentGradeRow(
  val studentId: String,
  val displayName: String,
  val section: String,
  val submissionStatus: RosterStudentStatus,
  val earnedPoints: Double,
  val possiblePoints: Double,
  val percentage: Double,
  val correctCount: Int,
  val incorrectCount: Int,
  val unansweredCount: Int,
  val manualReviewCount: Int,
  val serverFinalized: Boolean,
  val receiptId: String? = null,
)

@Serializable
data class QuestionAnalysisRow(
  val questionId: String,
  val prompt: String,
  val type: QuestionType,
  val points: Double,
  val voided: Boolean,
  val attemptedCount: Int,
  val correctCount: Int,
  val incorrectCount: Int,
  val unansweredCount: Int,
  val correctRatePercent: Double,
  val optionDistribution: Map<String, Int>,
)

@Serializable
data class RegradeRequest(
  val questionId: String,
  val action: RegradeAction,
  val reason: String,
  val newPoints: Double? = null,
  val newCorrectOptionId: String? = null,
  val newCorrectOptionIds: List<String>? = null,
  val newTrueFalseValue: Boolean? = null,
  val newAcceptedShortAnswers: List<String>? = null,
)

@Serializable
data class ExamResultsReport(
  val examId: String? = null,
  val examTitle: String? = null,
  val sectionName: String? = null,
  val isPracticeMode: Boolean = false,
  val regradeVersion: Int = 0,
  val gradedAtMs: Long,
  val averagePercentage: Double,
  val medianPercentage: Double,
  val highestPercentage: Double,
  val lowestPercentage: Double,
  val studentResults: List<StudentGradeRow>,
  val questionAnalysis: List<QuestionAnalysisRow>,
  val regradeHistory: List<RegradeRecord>,
)

@Serializable
data class MakeUpExamRequest(
  val newExamId: String? = null,
  val newTitle: String,
  val newJoinCode: String,
  val sectionName: String? = null,
  val durationMinutes: Int,
  val studentIds: List<String> = emptyList(),
  val shuffleQuestions: Boolean = false,
  val shuffleOptions: Boolean = false,
  val isPracticeMode: Boolean = false,
)

@Serializable
data class MakeUpExamResult(
  val examId: String,
  val title: String,
  val joinCode: String,
  val sectionName: String? = null,
  val parentExamId: String? = null,
  val studentCount: Int,
  val generatedPins: List<GeneratedStudentPin>,
)
