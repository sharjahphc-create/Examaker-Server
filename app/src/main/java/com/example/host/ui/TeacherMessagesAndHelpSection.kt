package com.example.host.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.teacher.HelpRequestRow
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.QuestionCsvImportResult
import com.exammaker.engine.teacher.TeacherMessageCreate
import com.exammaker.engine.teacher.TeacherStudentRow
import java.text.DateFormat
import java.util.Date

@Composable
internal fun HelpRequestsSection(
  requests: List<HelpRequestRow>,
  onResolve: (String) -> Unit,
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("help_requests_section"),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.PanTool,
          contentDescription = null,
          tint = if (requests.isNotEmpty()) {
            MaterialTheme.colorScheme.error
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = stringResource(R.string.help_requests_title),
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
      }
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (requests.isNotEmpty()) {
          MaterialTheme.colorScheme.errorContainer
        } else {
          MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.testTag("help_requests_badge"),
      ) {
        Text(
          text = requests.size.toString(),
          style = MaterialTheme.typography.labelMedium,
          color = if (requests.isNotEmpty()) {
            MaterialTheme.colorScheme.onErrorContainer
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
        )
      }
    }

    if (requests.isEmpty()) {
      Text(
        text = stringResource(R.string.help_requests_empty),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
          .padding(vertical = 2.dp)
          .testTag("help_requests_empty_text"),
      )
    } else {
      val timeFormatter = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
      requests.forEach { req ->
        val kindLabel = when (req.kind) {
          HelpRequestKind.NEED_HELP -> stringResource(R.string.help_kind_need_help)
          HelpRequestKind.TECHNICAL_PROBLEM -> stringResource(R.string.help_kind_technical_problem)
        }
        val sectionSuffix = if (req.section.isNotBlank()) " • ${req.section}" else ""
        val createdLabel = remember(req.createdAtMs) { timeFormatter.format(Date(req.createdAtMs)) }
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
          modifier = Modifier
            .fillMaxWidth()
            .testTag("help_request_row_${req.requestId}"),
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Column(
              modifier = Modifier.weight(1f),
              verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
              Text(
                text = "${req.displayName} (${req.studentId})$sectionSuffix",
                style = MaterialTheme.typography.titleSmall,
              )
              Text(
                text = "$kindLabel • $createdLabel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            OutlinedButton(
              onClick = { onResolve(req.requestId) },
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("resolve_help_request_${req.requestId}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(6.dp))
              Text(stringResource(R.string.action_resolve_help))
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BroadcastMessageSection(
  examStatus: ExamStatus,
  sections: List<String>,
  students: List<TeacherStudentRow>,
  lastResult: String?,
  onSend: (TeacherMessageCreate) -> Unit,
) {
  var messageText by rememberSaveable { mutableStateOf("") }
  var isWarning by rememberSaveable { mutableStateOf(false) }
  var targetType by rememberSaveable { mutableStateOf(MessageTargetType.ALL) }
  var selectedSection by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedStudentId by rememberSaveable { mutableStateOf<String?>(null) }

  val examAllowsMessages = examStatus == ExamStatus.ACTIVE || examStatus == ExamStatus.PAUSED
  val trimmed = messageText.trim()
  val targetValid = when (targetType) {
    MessageTargetType.ALL -> true
    MessageTargetType.SECTION -> !selectedSection.isNullOrBlank()
    MessageTargetType.STUDENT -> !selectedStudentId.isNullOrBlank()
  }
  val canSend = examAllowsMessages && trimmed.length in 1..280 && targetValid

  val quickPhrases = listOf(
    stringResource(R.string.broadcast_quick_10_min),
    stringResource(R.string.broadcast_quick_5_min),
    stringResource(R.string.broadcast_quick_check_answers),
    stringResource(R.string.broadcast_quick_stay_seated),
  )

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("broadcast_message_section"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.Campaign,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        Column {
          Text(
            text = stringResource(R.string.broadcast_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            text = stringResource(R.string.broadcast_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      if (!examAllowsMessages) {
        Text(
          text = stringResource(R.string.broadcast_exam_inactive_hint),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.testTag("broadcast_inactive_hint"),
        )
      }

      // Target type chips
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.horizontalScroll(rememberScrollState()),
      ) {
        FilterChip(
          selected = targetType == MessageTargetType.ALL,
          onClick = { targetType = MessageTargetType.ALL },
          label = { Text(stringResource(R.string.broadcast_target_all)) },
          modifier = Modifier.testTag("broadcast_target_all"),
        )
        FilterChip(
          selected = targetType == MessageTargetType.SECTION,
          onClick = {
            targetType = MessageTargetType.SECTION
            if (selectedSection == null && sections.isNotEmpty()) {
              selectedSection = sections.first()
            }
          },
          enabled = sections.isNotEmpty(),
          label = { Text(stringResource(R.string.broadcast_target_section)) },
          modifier = Modifier.testTag("broadcast_target_section"),
        )
        FilterChip(
          selected = targetType == MessageTargetType.STUDENT,
          onClick = {
            targetType = MessageTargetType.STUDENT
            if (selectedStudentId == null && students.isNotEmpty()) {
              selectedStudentId = students.first().studentId
            }
          },
          enabled = students.isNotEmpty(),
          label = { Text(stringResource(R.string.broadcast_target_student)) },
          modifier = Modifier.testTag("broadcast_target_student"),
        )
      }

      if (targetType == MessageTargetType.SECTION && sections.isNotEmpty()) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
          sections.forEach { sec ->
            FilterChip(
              selected = selectedSection == sec,
              onClick = { selectedSection = sec },
              label = { Text(sec) },
              modifier = Modifier.testTag("broadcast_pick_section_$sec"),
            )
          }
        }
      }

      if (targetType == MessageTargetType.STUDENT && students.isNotEmpty()) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
          students.forEach { student ->
            FilterChip(
              selected = selectedStudentId == student.studentId,
              onClick = { selectedStudentId = student.studentId },
              label = { Text("${student.displayName} (${student.studentId})") },
              modifier = Modifier.testTag("broadcast_pick_student_${student.studentId}"),
            )
          }
        }
      }

      // Quick phrases
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        quickPhrases.forEachIndexed { index, phrase ->
          AssistChip(
            onClick = { messageText = phrase },
            label = { Text(phrase) },
            modifier = Modifier.testTag("broadcast_quick_phrase_$index"),
          )
        }
      }

      OutlinedTextField(
        value = messageText,
        onValueChange = { next ->
          if (next.length <= 280) {
            messageText = next
          }
        },
        label = { Text(stringResource(R.string.broadcast_label_message)) },
        supportingText = {
          Text(
            text = "${messageText.length}/280",
            modifier = Modifier.testTag("broadcast_char_counter"),
          )
        },
        minLines = 2,
        maxLines = 4,
        modifier = Modifier
          .fillMaxWidth()
          .testTag("broadcast_message_input"),
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Switch(
            checked = isWarning,
            onCheckedChange = { isWarning = it },
            modifier = Modifier.testTag("broadcast_warning_switch"),
          )
          Text(
            text = stringResource(R.string.broadcast_label_warning),
            style = MaterialTheme.typography.bodySmall,
          )
        }

        Button(
          onClick = {
            val target = when (targetType) {
              MessageTargetType.ALL -> MessageTarget(type = MessageTargetType.ALL)
              MessageTargetType.SECTION -> MessageTarget(
                type = MessageTargetType.SECTION,
                section = selectedSection,
              )
              MessageTargetType.STUDENT -> MessageTarget(
                type = MessageTargetType.STUDENT,
                studentId = selectedStudentId,
              )
            }
            onSend(
              TeacherMessageCreate(
                text = trimmed,
                severity = if (isWarning) MessageSeverity.WARNING else MessageSeverity.INFO,
                target = target,
              ),
            )
            messageText = ""
          },
          enabled = canSend,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("broadcast_send_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Outlined.Send,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.broadcast_action_send))
        }
      }

      lastResult?.let { result ->
        Text(
          text = result,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.Medium,
          modifier = Modifier.testTag("broadcast_last_result"),
        )
      }
    }
  }
}

@Composable
internal fun QuestionCsvPreviewDialog(
  preview: QuestionCsvImportResult,
  onConfirm: () -> Unit,
  onDismiss: () -> Unit,
) {
  val canConfirm = preview.errors.isEmpty() && preview.importedCount > 0

  AlertDialog(
    onDismissRequest = onDismiss,
    modifier = Modifier.testTag("question_csv_preview_dialog"),
    title = { Text(stringResource(R.string.dialog_question_csv_title)) },
    text = {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(max = 360.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (preview.errors.isEmpty()) {
          Text(
            text = stringResource(R.string.dialog_question_csv_valid_summary, preview.importedCount),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.testTag("question_csv_valid_summary"),
          )
        } else {
          Text(
            text = stringResource(R.string.dialog_question_csv_error_summary, preview.errors.size),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.testTag("question_csv_error_summary"),
          )
        }

        if (preview.warnings.isNotEmpty()) {
          HorizontalDivider()
          preview.warnings.forEach { warning ->
            Text(
              text = warning,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.tertiary,
            )
          }
        }

        if (preview.errors.isNotEmpty()) {
          HorizontalDivider()
          Column(
            modifier = Modifier.testTag("question_csv_error_list"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            preview.errors.take(40).forEach { err ->
              Text(
                text = "Row ${err.row} • ${err.column}: ${err.message}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
              )
            }
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onConfirm,
        enabled = canConfirm,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("confirm_question_csv_import_button"),
      ) {
        Text(stringResource(R.string.action_confirm_question_csv_import))
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.testTag("cancel_question_csv_import_button"),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}
