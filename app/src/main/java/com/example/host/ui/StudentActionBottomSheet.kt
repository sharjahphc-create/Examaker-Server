package com.example.host.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MoreTime
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.teacher.MessageTarget
import com.exammaker.engine.teacher.TeacherMessageCreate

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun StudentActionBottomSheet(
  tile: StudentGridTileModel,
  examStatus: ExamStatus,
  onDismiss: () -> Unit,
  onSendWarningClick: (StudentGridTileModel) -> Unit,
  onSendMessageClick: (StudentGridTileModel) -> Unit,
  onResolveHelpRequest: (String) -> Unit,
  onExtend5m: () -> Unit,
  onExtend15m: () -> Unit,
  onUnlockClick: () -> Unit,
  onClearNotMeClick: () -> Unit,
  onApproveReplacement: () -> Unit,
  onResetPinClick: () -> Unit,
  onReviewAnswersClick: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  val canSendMessages = examStatus == ExamStatus.ACTIVE || examStatus == ExamStatus.PAUSED
  val extraMinutes = (tile.extraTimeMs / 60_000L).toInt()
  val statusText = when {
    tile.showSubmittedCheckmark -> stringResource(R.string.tile_status_submitted)
    tile.showServerFinalizedClock -> stringResource(R.string.tile_status_server_finalized)
    else -> when (tile.connectionDot) {
      StudentConnectionDotState.CONNECTED -> stringResource(R.string.tile_status_connected)
      StudentConnectionDotState.DISCONNECTED -> stringResource(R.string.tile_status_disconnected)
      StudentConnectionDotState.LOCKED -> stringResource(R.string.tile_status_locked)
      StudentConnectionDotState.NOT_LOGGED_IN -> stringResource(R.string.tile_status_not_logged_in)
    }
  }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 8.dp)
        .testTag("student_action_bottom_sheet"),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        text = tile.displayName,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = if (tile.section.isNotBlank()) {
          "${tile.studentId} • ${stringResource(R.string.sheet_section_label, tile.section)}"
        } else {
          tile.studentId
        },
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      // Status, answered count, extra time, and open help details
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = "$statusText • ${stringResource(R.string.tile_answered_progress, tile.answeredCount, tile.totalQuestions)}",
          style = MaterialTheme.typography.bodyMedium,
        )
        Text(
          text = if (extraMinutes > 0) {
            stringResource(R.string.sheet_extra_time_minutes, extraMinutes)
          } else {
            stringResource(R.string.sheet_extra_time_none)
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (tile.hasOpenHelpRequest) {
          val kindLabel = when (tile.helpRequestKind) {
            HelpRequestKind.TECHNICAL_PROBLEM -> stringResource(R.string.help_kind_technical_problem)
            HelpRequestKind.NEED_HELP, null -> stringResource(R.string.help_kind_need_help)
          }
          Text(
            text = stringResource(R.string.sheet_open_help_label, kindLabel),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.error,
          )
        }
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

      Text(
        text = stringResource(R.string.sheet_actions_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Button(
          onClick = { onSendWarningClick(tile) },
          enabled = canSendMessages,
          colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_send_warning"),
        ) {
          Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.sheet_action_send_warning))
        }

        OutlinedButton(
          onClick = { onSendMessageClick(tile) },
          enabled = canSendMessages,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_send_message"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Outlined.Send,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.sheet_action_send_message))
        }

        if (tile.hasOpenHelpRequest) {
          val reqId = tile.helpRequestId!!
          Button(
            onClick = {
              onResolveHelpRequest(reqId)
              onDismiss()
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .testTag("sheet_action_resolve_help"),
          ) {
            Icon(
              imageVector = Icons.Outlined.CheckCircle,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(R.string.sheet_action_resolve_help))
          }
        }

        OutlinedButton(
          onClick = {
            onExtend5m()
            onDismiss()
          },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("extend_5m_${tile.studentId}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.MoreTime,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_extend_5m))
        }

        OutlinedButton(
          onClick = {
            onExtend15m()
            onDismiss()
          },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("extend_15m_${tile.studentId}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.MoreTime,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_extend_15m))
        }

        OutlinedButton(
          onClick = onUnlockClick,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_unlock"),
        ) {
          Icon(
            imageVector = Icons.Outlined.LockOpen,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_unlock_student))
        }

        OutlinedButton(
          onClick = onClearNotMeClick,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_clear_not_me"),
        ) {
          Icon(
            imageVector = Icons.Outlined.VerifiedUser,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_clear_not_me))
        }

        OutlinedButton(
          onClick = {
            onApproveReplacement()
            onDismiss()
          },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_approve_replacement"),
        ) {
          Icon(
            imageVector = Icons.Outlined.SwapHoriz,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_approve_replacement))
        }

        OutlinedButton(
          onClick = onResetPinClick,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("sheet_action_reset_pin"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Password,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_reset_pin))
        }

        if (tile.isSubmitted) {
          Button(
            onClick = {
              onDismiss()
              onReviewAnswersClick()
            },
            modifier = Modifier
              .defaultMinSize(minHeight = 48.dp)
              .testTag("sheet_action_review_answers"),
          ) {
            Icon(
              imageVector = Icons.Outlined.RateReview,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(R.string.sheet_action_review_answers))
          }
        }
      }

      Spacer(modifier = Modifier.height(16.dp))
    }
  }
}

/**
 * Preset targeted message/warning composer launched from a student tile's bottom sheet.
 * Always targets [MessageTargetType.STUDENT] with the preset [severity] (`WARNING` or `INFO`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TargetedStudentMessageDialog(
  tile: StudentGridTileModel,
  severity: MessageSeverity,
  onDismiss: () -> Unit,
  onSend: (TeacherMessageCreate) -> Unit,
) {
  var text by rememberSaveable(tile.studentId, severity) { mutableStateOf("") }
  val isWarning = severity == MessageSeverity.WARNING
  val quickPhrases = if (isWarning) {
    listOf(
      stringResource(R.string.warning_quick_focus_screen),
      stringResource(R.string.warning_quick_return_exam),
      stringResource(R.string.warning_quick_eyes_device),
    )
  } else {
    listOf(
      stringResource(R.string.broadcast_quick_10_min),
      stringResource(R.string.broadcast_quick_5_min),
      stringResource(R.string.broadcast_quick_check_answers),
      stringResource(R.string.broadcast_quick_stay_seated),
    )
  }
  val trimmed = text.trim()

  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(
        text = stringResource(
          if (isWarning) R.string.dialog_targeted_warning_title else R.string.dialog_targeted_message_title,
          tile.displayName,
        ),
      )
    },
    text = {
      Column(
        modifier = Modifier.testTag("targeted_message_dialog"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          quickPhrases.forEachIndexed { idx, phrase ->
            AssistChip(
              onClick = { text = phrase },
              label = { Text(phrase) },
              modifier = Modifier.testTag("targeted_quick_phrase_$idx"),
            )
          }
        }

        OutlinedTextField(
          value = text,
          onValueChange = { next -> if (next.length <= 280) text = next },
          label = { Text(stringResource(R.string.broadcast_label_message)) },
          supportingText = { Text("${text.length}/280") },
          minLines = 2,
          maxLines = 4,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("targeted_message_input"),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = {
          onSend(
            TeacherMessageCreate(
              text = trimmed,
              severity = severity,
              target = MessageTarget(
                type = MessageTargetType.STUDENT,
                studentId = tile.studentId,
              ),
            ),
          )
        },
        enabled = trimmed.length in 1..280,
        colors = if (isWarning) {
          ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
        } else {
          ButtonDefaults.buttonColors()
        },
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("targeted_message_send_button"),
      ) {
        Text(
          stringResource(
            if (isWarning) R.string.action_send_warning_confirm else R.string.action_send_message_confirm,
          ),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}
