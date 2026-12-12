package com.example.host.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.EventRepeat
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RegradeAction
import com.exammaker.engine.model.RegradeRecord
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.QuestionAnalysisRow
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.StudentGradeRow
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TeacherResultsScreen(
  state: HostUiState,
  callbacks: TeacherCallbacks,
  onNavigateToHost: () -> Unit,
  contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
) {
  var regradeTarget by remember { mutableStateOf<QuestionAnalysisRow?>(null) }
  var showMakeUpDialog by remember { mutableStateOf(false) }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    contentWindowInsets = contentWindowInsets,
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.teacher_results_title),
              style = MaterialTheme.typography.titleLarge,
            )
            Text(
              text = stringResource(R.string.teacher_results_subtitle),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          if (state.isTeacherUnlocked) {
            IconButton(
              onClick = callbacks.onRefreshTeacher,
              modifier = Modifier.testTag("results_refresh_button"),
            ) {
              Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = stringResource(R.string.action_refresh_teacher),
              )
            }
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.surface,
        ),
      )
    },
  ) { innerPadding ->
    if (!state.isTeacherUnlocked) {
      TeacherLockedGate(
        modifier = Modifier
          .fillMaxSize()
          .padding(innerPadding)
          .padding(24.dp),
        onNavigateToHost = onNavigateToHost,
      )
      return@Scaffold
    }

    val report = state.resultsReport
    val sections = state.dashboardSummary?.sections.orEmpty()

    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      LazyColumn(
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 720.dp)
          .testTag("results_lazy_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        if (state.isTeacherBusy) {
          item(key = "results_busy") {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
          }
        }

        state.teacherErrorMessage?.let { err ->
          item(key = "results_error") {
            StatusFeedbackStrip(
              text = err,
              isError = true,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "results_error_banner",
            )
          }
        }

        state.teacherActionMessage?.let { ok ->
          item(key = "results_msg") {
            StatusFeedbackStrip(
              text = ok,
              isError = false,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "results_action_banner",
            )
          }
        }

        // Summary stats banner
        item(key = "summary_strip") {
          GradeSummaryStrip(report = report)
        }

        // Primary actions: Export CSV & Create Make-Up Exam
        item(key = "results_actions") {
          val canCreateMakeUp = report?.examId != null &&
            state.examStatus != ExamStatus.ACTIVE &&
            state.examStatus != ExamStatus.PAUSED
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Button(
              onClick = callbacks.onExportResultsCsv,
              enabled = report != null && report.studentResults.isNotEmpty(),
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("export_results_csv_button"),
            ) {
              Icon(
                imageVector = Icons.Outlined.Download,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(stringResource(R.string.action_export_results_csv))
            }

            OutlinedButton(
              onClick = { showMakeUpDialog = true },
              enabled = canCreateMakeUp,
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("create_makeup_exam_button"),
            ) {
              Icon(
                imageVector = Icons.Outlined.EventRepeat,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(stringResource(R.string.action_create_makeup))
            }
          }
        }

        if (sections.isNotEmpty()) {
          item(key = "results_sections") {
            SectionFilterBar(
              sections = sections,
              selectedSection = state.selectedSectionFilter,
              onSelectSection = callbacks.onSelectSectionFilter,
            )
          }
        }

        // Student Grades list
        item(key = "student_grades_header") {
          SectionHeaderRow(
            title = stringResource(R.string.results_students_title),
            count = report?.studentResults?.size ?: 0,
            highlight = false,
          )
        }

        val students = report?.studentResults.orEmpty()
        if (students.isEmpty()) {
          item(key = "students_empty") {
            Text(
              text = stringResource(R.string.results_students_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.testTag("results_empty_text"),
            )
          }
        } else {
          items(students, key = { it.studentId }) { row ->
            StudentGradeItem(row = row)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
          }
        }

        // Question Analysis & Regrade
        val questions = report?.questionAnalysis.orEmpty()
        if (questions.isNotEmpty()) {
          item(key = "question_analysis_header") {
            Spacer(modifier = Modifier.height(4.dp))
            SectionHeaderRow(
              title = stringResource(R.string.results_questions_title),
              count = questions.size,
              highlight = false,
            )
          }
          items(questions, key = { it.questionId }) { q ->
            QuestionAnalysisItem(
              row = q,
              onRegradeClick = { regradeTarget = q },
            )
          }
        }

        // Regrade Audit History
        val history = report?.regradeHistory.orEmpty()
        if (history.isNotEmpty()) {
          item(key = "regrade_history_header") {
            Spacer(modifier = Modifier.height(4.dp))
            SectionHeaderRow(
              title = stringResource(R.string.results_regrade_history_title),
              count = history.size,
              highlight = false,
            )
          }
          items(history, key = { "regrade_${it.version}" }) { rec ->
            RegradeHistoryItem(record = rec)
          }
        }

        item(key = "results_bottom_spacer") {
          Spacer(modifier = Modifier.height(16.dp))
        }
      }
    }
  }

  regradeTarget?.let { target ->
    RegradeQuestionDialog(
      question = target,
      onDismiss = { regradeTarget = null },
      onConfirm = { request ->
        regradeTarget = null
        callbacks.onRegradeQuestion(request)
      },
    )
  }

  if (showMakeUpDialog) {
    CreateMakeUpExamDialog(
      sourceTitle = state.resultsReport?.examTitle ?: "Exam",
      onDismiss = { showMakeUpDialog = false },
      onConfirm = { request ->
        showMakeUpDialog = false
        callbacks.onCreateMakeUpExam(request)
      },
    )
  }
}

@Composable
private fun GradeSummaryStrip(report: ExamResultsReport?) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("grade_summary_strip"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = report?.examTitle ?: stringResource(R.string.results_summary_title),
          style = MaterialTheme.typography.titleMedium,
          modifier = Modifier.weight(1f),
        )
        if ((report?.regradeVersion ?: 0) > 0) {
          Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
          ) {
            Text(
              text = "Regrade v${report?.regradeVersion}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        StatMetric(
          label = stringResource(R.string.results_stat_average),
          value = formatPct(report?.averagePercentage ?: 0.0),
        )
        StatMetric(
          label = stringResource(R.string.results_stat_median),
          value = formatPct(report?.medianPercentage ?: 0.0),
        )
        StatMetric(
          label = stringResource(R.string.results_stat_highest),
          value = formatPct(report?.highestPercentage ?: 0.0),
        )
        StatMetric(
          label = stringResource(R.string.results_stat_lowest),
          value = formatPct(report?.lowestPercentage ?: 0.0),
        )
      }
    }
  }
}

@Composable
private fun StatMetric(label: String, value: String) {
  Column(horizontalAlignment = Alignment.Start) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
    )
  }
}

@Composable
private fun StudentGradeItem(row: StudentGradeRow) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 8.dp)
      .testTag("grade_row_${row.studentId}"),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = row.displayName,
          style = MaterialTheme.typography.titleSmall,
        )
        val secPart = if (row.section.isNotBlank()) " • ${row.section}" else ""
        Text(
          text = "${row.studentId}$secPart • ${row.submissionStatus.name.replace('_', ' ')}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Column(horizontalAlignment = Alignment.End) {
        Text(
          text = "${formatScore(row.earnedPoints)} / ${formatScore(row.possiblePoints)}",
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = formatPct(row.percentage),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
        )
      }
    }

    val details = buildList {
      add("${row.correctCount} correct")
      add("${row.incorrectCount} incorrect")
      if (row.unansweredCount > 0) add("${row.unansweredCount} blank")
      if (row.manualReviewCount > 0) add("${row.manualReviewCount} manual review")
      if (row.serverFinalized) add(stringResource(R.string.badge_server_finalized))
      row.receiptId?.let { add("Receipt ${it.take(10)}") }
    }
    Text(
      text = details.joinToString(" • "),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionAnalysisItem(
  row: QuestionAnalysisRow,
  onRegradeClick: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("question_analysis_${row.questionId}"),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.weight(1f),
        ) {
          Text(
            text = "${row.questionId} (${row.type.name} • ${formatScore(row.points)} pt)",
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace,
          )
          if (row.voided) {
            Surface(
              shape = RoundedCornerShape(4.dp),
              color = MaterialTheme.colorScheme.errorContainer,
            ) {
              Text(
                text = stringResource(R.string.badge_voided),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
          }
        }
        OutlinedButton(
          onClick = onRegradeClick,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("regrade_button_${row.questionId}"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Outlined.Rule,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(4.dp))
          Text(stringResource(R.string.action_regrade))
        }
      }

      Text(
        text = row.prompt,
        style = MaterialTheme.typography.bodyMedium,
      )

      Text(
        text = "Correct rate: ${formatPct(row.correctRatePercent)} • Attempted: ${row.attemptedCount} • Correct: ${row.correctCount} • Unanswered: ${row.unansweredCount}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      if (row.optionDistribution.isNotEmpty()) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          row.optionDistribution.forEach { (choice, count) ->
            Surface(
              shape = RoundedCornerShape(6.dp),
              color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
              Text(
                text = "$choice: $count",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun RegradeHistoryItem(record: RegradeRecord) {
  Surface(
    shape = RoundedCornerShape(8.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLowest,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("regrade_history_${record.version}"),
  ) {
    Column(
      modifier = Modifier.padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = "v${record.version} • ${record.questionId} • ${record.action.name}",
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = "${record.reason} (by ${record.adminId})",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RegradeQuestionDialog(
  question: QuestionAnalysisRow,
  onDismiss: () -> Unit,
  onConfirm: (RegradeRequest) -> Unit,
) {
  var selectedAction by remember {
    mutableStateOf(if (question.voided) RegradeAction.UNVOID_QUESTION else RegradeAction.UPDATE_ANSWER_KEY)
  }
  var reason by remember { mutableStateOf("") }
  var keyInput by remember { mutableStateOf("") }
  var pointsInput by remember { mutableStateOf(formatScore(question.points)) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.dialog_regrade_title, question.questionId)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = stringResource(R.string.label_regrade_action),
          style = MaterialTheme.typography.labelMedium,
        )
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          RegradeAction.entries.forEach { action ->
            FilterChip(
              selected = selectedAction == action,
              onClick = { selectedAction = action },
              label = { Text(action.name.replace('_', ' '), style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("regrade_action_${action.name}"),
            )
          }
        }

        if (selectedAction == RegradeAction.UPDATE_ANSWER_KEY) {
          val hint = when (question.type) {
            QuestionType.SINGLE_CHOICE -> "Option ID (e.g. a, b, c)"
            QuestionType.MULTIPLE_SELECT -> "Comma-separated option IDs (e.g. a,c)"
            QuestionType.TRUE_FALSE -> "true or false"
            QuestionType.SHORT_ANSWER -> "Comma-separated accepted answers"
          }
          OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = { Text(stringResource(R.string.label_regrade_value)) },
            placeholder = { Text(hint) },
            singleLine = true,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("regrade_key_input"),
          )
        }

        if (selectedAction == RegradeAction.UPDATE_POINTS) {
          OutlinedTextField(
            value = pointsInput,
            onValueChange = { pointsInput = it },
            label = { Text(stringResource(R.string.label_regrade_points)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("regrade_points_input"),
          )
        }

        OutlinedTextField(
          value = reason,
          onValueChange = { reason = it },
          label = { Text(stringResource(R.string.label_regrade_reason)) },
          singleLine = false,
          maxLines = 3,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("regrade_reason_input"),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = {
          val req = when (selectedAction) {
            RegradeAction.VOID_QUESTION, RegradeAction.UNVOID_QUESTION -> RegradeRequest(
              questionId = question.questionId,
              action = selectedAction,
              reason = reason.trim(),
            )
            RegradeAction.UPDATE_POINTS -> RegradeRequest(
              questionId = question.questionId,
              action = selectedAction,
              reason = reason.trim(),
              newPoints = pointsInput.trim().toDoubleOrNull(),
            )
            RegradeAction.UPDATE_ANSWER_KEY -> {
              when (question.type) {
                QuestionType.SINGLE_CHOICE -> RegradeRequest(
                  questionId = question.questionId,
                  action = selectedAction,
                  reason = reason.trim(),
                  newCorrectOptionId = keyInput.trim(),
                )
                QuestionType.MULTIPLE_SELECT -> RegradeRequest(
                  questionId = question.questionId,
                  action = selectedAction,
                  reason = reason.trim(),
                  newCorrectOptionIds = keyInput.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                )
                QuestionType.TRUE_FALSE -> RegradeRequest(
                  questionId = question.questionId,
                  action = selectedAction,
                  reason = reason.trim(),
                  newTrueFalseValue = keyInput.trim().equals("true", ignoreCase = true),
                )
                QuestionType.SHORT_ANSWER -> RegradeRequest(
                  questionId = question.questionId,
                  action = selectedAction,
                  reason = reason.trim(),
                  newAcceptedShortAnswers = keyInput.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                )
              }
            }
          }
          onConfirm(req)
        },
        enabled = reason.trim().length >= 3,
        modifier = Modifier.testTag("confirm_regrade_button"),
      ) {
        Text(stringResource(R.string.action_apply_regrade))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun CreateMakeUpExamDialog(
  sourceTitle: String,
  onDismiss: () -> Unit,
  onConfirm: (MakeUpExamRequest) -> Unit,
) {
  var title by remember { mutableStateOf("$sourceTitle (Make-Up)") }
  var joinCode by remember { mutableStateOf("MKUP24") }
  var section by remember { mutableStateOf("Make-Up") }
  var durationText by remember { mutableStateOf("45") }
  var isPractice by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.dialog_makeup_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = stringResource(R.string.dialog_makeup_body),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
          value = title,
          onValueChange = { title = it },
          label = { Text(stringResource(R.string.label_exam_title)) },
          singleLine = true,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("makeup_title_input"),
        )
        OutlinedTextField(
          value = joinCode,
          onValueChange = { joinCode = it },
          label = { Text(stringResource(R.string.label_join_code)) },
          singleLine = true,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("makeup_join_code_input"),
        )
        OutlinedTextField(
          value = section,
          onValueChange = { section = it },
          label = { Text(stringResource(R.string.label_section_optional)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = durationText,
          onValueChange = { durationText = it.filter { ch -> ch.isDigit() }.take(3) },
          label = { Text(stringResource(R.string.label_duration_minutes)) },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.label_practice_mode_switch),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
          )
          Switch(checked = isPractice, onCheckedChange = { isPractice = it })
        }
      }
    },
    confirmButton = {
      Button(
        onClick = {
          val minutes = durationText.toIntOrNull()?.coerceIn(1, 480) ?: 45
          onConfirm(
            MakeUpExamRequest(
              newTitle = title,
              newJoinCode = joinCode,
              sectionName = section.trim().takeIf { it.isNotEmpty() },
              durationMinutes = minutes,
              isPracticeMode = isPractice,
            ),
          )
        },
        modifier = Modifier.testTag("confirm_create_makeup_button"),
      ) {
        Text(stringResource(R.string.action_create_makeup_confirm))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

private fun formatPct(value: Double): String = String.format(Locale.US, "%.1f%%", value)

private fun formatScore(value: Double): String =
  if (value == value.toLong().toDouble()) value.toLong().toString() else String.format(Locale.US, "%.1f", value)
