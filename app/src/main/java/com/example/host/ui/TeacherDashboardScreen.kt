package com.example.host.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.ReportProblem
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberContainerDark
import com.example.ui.theme.AmberOnContainer
import com.example.ui.theme.AmberOnContainerDark
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldContainerDark
import com.example.ui.theme.EmeraldOnContainer
import com.example.ui.theme.EmeraldOnContainerDark
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.teacher.ConfigureExamRequest
import com.exammaker.engine.teacher.GeneratedStudentPin
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.NeedsReviewItem
import com.exammaker.engine.teacher.NeedsReviewKind
import com.exammaker.engine.teacher.NeedsReviewSeverity

private data class TargetedComposerState(
  val tile: StudentGridTileModel,
  val severity: MessageSeverity,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeacherDashboardScreen(
  state: HostUiState,
  callbacks: TeacherCallbacks,
  onNavigateToHost: () -> Unit,
  onOpenStudentReviewScreen: (String) -> Unit = {},
  contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
) {
  val context = LocalContext.current
  val snackbarHostState = remember { SnackbarHostState() }

  var showConfigureDialog by remember { mutableStateOf(false) }
  var showEndConfirmDialog by remember { mutableStateOf(false) }
  var selectedStudentId by remember { mutableStateOf<String?>(null) }
  var targetedComposer by remember { mutableStateOf<TargetedComposerState?>(null) }
  var pinResetTarget by remember { mutableStateOf<StudentGridTileModel?>(null) }
  var unlockConfirmTarget by remember { mutableStateOf<StudentGridTileModel?>(null) }
  var clearNotMeConfirmTarget by remember { mutableStateOf<StudentGridTileModel?>(null) }
  var liveHelpAnnouncement by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(state.latestHelpAlert?.requestId) {
    val alert = state.latestHelpAlert ?: return@LaunchedEffect
    val message = context.getString(R.string.help_alert_snackbar, alert.displayName)
    liveHelpAnnouncement = message
    if (state.helpAlertMode == HelpAlertMode.VIBRATE) {
      HelpAlertVibrator.vibrateShort(context)
    }
    snackbarHostState.showSnackbar(
      message = message,
      duration = SnackbarDuration.Short,
    )
    callbacks.onConsumeHelpAlert(alert.requestId)
  }

  val dashboard = state.dashboardSummary

  // Keep referential identity of unchanged tiles across refresh ticks so 200-student grids stay smooth.
  val previousTilesHolder = remember { arrayOf<List<StudentGridTileModel>>(emptyList()) }
  val allTiles = remember(dashboard) {
    val incoming = DashboardGridReducer.buildTiles(dashboard)
    val merged = DashboardGridReducer.mergeTileUpdates(previousTilesHolder[0], incoming)
    previousTilesHolder[0] = merged
    merged
  }
  val filterCounts = remember(allTiles, state.selectedSectionFilter) {
    DashboardGridReducer.computeCounts(allTiles, state.selectedSectionFilter)
  }
  val filteredTiles = remember(allTiles, state.selectedDashboardFilter, state.selectedSectionFilter) {
    DashboardGridReducer.filterTiles(
      tiles = allTiles,
      filter = state.selectedDashboardFilter,
      sectionFilter = state.selectedSectionFilter,
    )
  }
  val selectedTile = remember(selectedStudentId, allTiles) {
    selectedStudentId?.let { id -> allTiles.firstOrNull { it.studentId == id } }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    contentWindowInsets = contentWindowInsets,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.teacher_dashboard_title),
              style = MaterialTheme.typography.titleLarge,
            )
            Text(
              text = stringResource(R.string.teacher_dashboard_subtitle),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          if (state.isTeacherUnlocked) {
            IconButton(
              onClick = callbacks.onRefreshTeacher,
              modifier = Modifier.testTag("dashboard_refresh_button"),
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

    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 104.dp),
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 960.dp)
          .testTag("dashboard_lazy_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        if (state.isTeacherBusy) {
          item(key = "busy_indicator", span = { GridItemSpan(maxLineSpan) }) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
          }
        }

        state.teacherErrorMessage?.let { errorMsg ->
          item(key = "teacher_error", span = { GridItemSpan(maxLineSpan) }) {
            StatusFeedbackStrip(
              text = errorMsg,
              isError = true,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "teacher_error_banner",
            )
          }
        }

        state.teacherActionMessage?.let { okMsg ->
          item(key = "teacher_action_msg", span = { GridItemSpan(maxLineSpan) }) {
            StatusFeedbackStrip(
              text = okMsg,
              isError = false,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "teacher_action_banner",
            )
          }
        }

        // 1. One-line plain status banner
        item(key = "plain_status_banner", span = { GridItemSpan(maxLineSpan) }) {
          PlainStatusBanner(dashboard = dashboard, fallbackStatus = state.examStatus)
        }

        // 2. Exam lifecycle + Configure + Exam JSON, Question CSV & Roster CSV Import controls
        item(key = "exam_controls", span = { GridItemSpan(maxLineSpan) }) {
          ExamControlPanel(
            dashboard = dashboard,
            fallbackStatus = state.examStatus,
            onConfigureClick = { showConfigureDialog = true },
            onImportExamJsonClick = callbacks.onImportExamQuestionnaire,
            onImportQuestionCsvClick = callbacks.onImportQuestionCsv,
            onImportCsvClick = callbacks.onImportRosterCsv,
            onStartExam = callbacks.onStartExam,
            onPauseExam = callbacks.onPauseExam,
            onResumeExam = callbacks.onResumeExam,
            onEndExamClick = { showEndConfirmDialog = true },
          )
        }

        // 3. Help alert setting (Vibrate / Off) + TalkBack live region
        item(key = "help_alert_setting", span = { GridItemSpan(maxLineSpan) }) {
          HelpAlertSettingBar(
            mode = state.helpAlertMode,
            liveAnnouncement = liveHelpAnnouncement,
            onToggleMode = callbacks.onSetHelpAlertMode,
          )
        }

        // 4. Section selector + Dashboard grid filter chips
        val sections = dashboard?.sections.orEmpty()
        if (sections.isNotEmpty()) {
          item(key = "section_chips", span = { GridItemSpan(maxLineSpan) }) {
            SectionFilterBar(
              sections = sections,
              selectedSection = state.selectedSectionFilter,
              onSelectSection = callbacks.onSelectSectionFilter,
            )
          }
        }

        item(key = "dashboard_filter_chips", span = { GridItemSpan(maxLineSpan) }) {
          DashboardFilterBar(
            selectedFilter = state.selectedDashboardFilter,
            counts = filterCounts,
            onSelectFilter = callbacks.onSelectDashboardFilter,
          )
        }

        // 5. Adaptive 200-student tile grid (stable keys by studentId)
        item(key = "roster_header", span = { GridItemSpan(maxLineSpan) }) {
          SectionHeaderRow(
            title = stringResource(R.string.teacher_roster_title),
            count = filteredTiles.size,
            highlight = false,
          )
        }

        if (allTiles.isEmpty()) {
          item(key = "roster_empty", span = { GridItemSpan(maxLineSpan) }) {
            Text(
              text = stringResource(R.string.teacher_roster_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier
                .padding(vertical = 4.dp)
                .testTag("roster_empty_text"),
            )
          }
        } else if (filteredTiles.isEmpty()) {
          item(key = "roster_filter_empty", span = { GridItemSpan(maxLineSpan) }) {
            Text(
              text = stringResource(R.string.dashboard_grid_empty_filter),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier
                .padding(vertical = 4.dp)
                .testTag("dashboard_grid_empty_filter_text"),
            )
          }
        } else {
          items(
            items = filteredTiles,
            key = { it.studentId },
            contentType = { "student_tile" },
          ) { tile ->
            StudentGridTile(
              tile = tile,
              onClick = { selectedStudentId = tile.studentId },
            )
          }
        }

        // 6. One-time generated PINs card (in-memory only, dismissed or cleared on lock)
        if (state.lastGeneratedPins.isNotEmpty()) {
          item(key = "generated_pins", span = { GridItemSpan(maxLineSpan) }) {
            GeneratedPinsCard(
              pins = state.lastGeneratedPins,
              onDismiss = callbacks.onDismissGeneratedPins,
            )
          }
        }

        // 7. Open Student Help Requests queue (oldest first)
        item(key = "help_requests", span = { GridItemSpan(maxLineSpan) }) {
          HelpRequestsSection(
            requests = state.openHelpRequests,
            onResolve = callbacks.onResolveHelpRequest,
          )
        }

        // 8. Prioritized Needs Review section
        item(key = "needs_review_header", span = { GridItemSpan(maxLineSpan) }) {
          SectionHeaderRow(
            title = stringResource(R.string.teacher_needs_review_title),
            count = dashboard?.needsReview?.size ?: 0,
            highlight = (dashboard?.needsReview?.size ?: 0) > 0,
          )
        }

        val reviewItems = dashboard?.needsReview.orEmpty()
        if (reviewItems.isEmpty()) {
          item(key = "needs_review_empty", span = { GridItemSpan(maxLineSpan) }) {
            Text(
              text = stringResource(R.string.teacher_needs_review_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier
                .padding(vertical = 4.dp)
                .testTag("needs_review_empty_text"),
            )
          }
        } else {
          items(
            items = reviewItems,
            key = { it.id },
            span = { GridItemSpan(maxLineSpan) },
            contentType = { "needs_review" },
          ) { item ->
            NeedsReviewRow(
              item = item,
              onClearNotMe = { callbacks.onClearNotMe(item.studentId) },
              onUnlock = { callbacks.onUnlockStudent(item.studentId) },
              onApproveReplacement = { callbacks.onApproveReplacement(item.studentId) },
            )
          }
        }

        // 9. Teacher Broadcast Messages (active or paused exams)
        item(key = "broadcast_messages", span = { GridItemSpan(maxLineSpan) }) {
          BroadcastMessageSection(
            examStatus = dashboard?.examStatus ?: state.examStatus,
            sections = sections,
            students = dashboard?.students.orEmpty(),
            lastResult = state.lastBroadcastResult,
            onSend = callbacks.onSendTeacherMessage,
          )
        }

        // 10. Downloadable sample templates for Exam (.json), Questions (.csv), and Roster (.csv)
        item(key = "sample_templates", span = { GridItemSpan(maxLineSpan) }) {
          SampleTemplatesSection(
            onDownloadExamTemplate = callbacks.onDownloadExamTemplate,
            onDownloadQuestionCsvTemplate = callbacks.onDownloadQuestionCsvTemplate,
            onDownloadRosterTemplate = callbacks.onDownloadRosterTemplate,
          )
        }

        item(key = "bottom_spacer", span = { GridItemSpan(maxLineSpan) }) {
          Spacer(modifier = Modifier.height(16.dp))
        }
      }
    }
  }

  selectedTile?.let { tile ->
    StudentActionBottomSheet(
      tile = tile,
      examStatus = dashboard?.examStatus ?: state.examStatus,
      onDismiss = { selectedStudentId = null },
      onSendWarningClick = { targetTile ->
        selectedStudentId = null
        targetedComposer = TargetedComposerState(targetTile, MessageSeverity.WARNING)
      },
      onSendMessageClick = { targetTile ->
        selectedStudentId = null
        targetedComposer = TargetedComposerState(targetTile, MessageSeverity.INFO)
      },
      onResolveHelpRequest = { requestId ->
        callbacks.onResolveHelpRequest(requestId)
      },
      onExtend5m = { callbacks.onExtendStudentDeadline(tile.studentId, 5) },
      onExtend15m = { callbacks.onExtendStudentDeadline(tile.studentId, 15) },
      onUnlockClick = {
        selectedStudentId = null
        unlockConfirmTarget = tile
      },
      onClearNotMeClick = {
        selectedStudentId = null
        clearNotMeConfirmTarget = tile
      },
      onApproveReplacement = { callbacks.onApproveReplacement(tile.studentId) },
      onResetPinClick = {
        selectedStudentId = null
        pinResetTarget = tile
      },
      onReviewAnswersClick = {
        onOpenStudentReviewScreen(tile.studentId)
      },
    )
  }

  targetedComposer?.let { composer ->
    TargetedStudentMessageDialog(
      tile = composer.tile,
      severity = composer.severity,
      onDismiss = { targetedComposer = null },
      onSend = { request ->
        targetedComposer = null
        callbacks.onSendTeacherMessage(request)
      },
    )
  }

  unlockConfirmTarget?.let { target ->
    AlertDialog(
      onDismissRequest = { unlockConfirmTarget = null },
      title = { Text(stringResource(R.string.dialog_confirm_unlock_title, target.displayName)) },
      text = { Text(stringResource(R.string.dialog_confirm_unlock_body)) },
      confirmButton = {
        Button(
          onClick = {
            unlockConfirmTarget = null
            callbacks.onUnlockStudent(target.studentId)
          },
          modifier = Modifier.testTag("confirm_unlock_student_button"),
        ) {
          Text(stringResource(R.string.action_confirm))
        }
      },
      dismissButton = {
        TextButton(onClick = { unlockConfirmTarget = null }) {
          Text(stringResource(R.string.action_cancel))
        }
      },
    )
  }

  clearNotMeConfirmTarget?.let { target ->
    AlertDialog(
      onDismissRequest = { clearNotMeConfirmTarget = null },
      title = { Text(stringResource(R.string.dialog_confirm_clear_not_me_title, target.displayName)) },
      text = { Text(stringResource(R.string.dialog_confirm_clear_not_me_body)) },
      confirmButton = {
        Button(
          onClick = {
            clearNotMeConfirmTarget = null
            callbacks.onClearNotMe(target.studentId)
          },
          modifier = Modifier.testTag("confirm_clear_not_me_button"),
        ) {
          Text(stringResource(R.string.action_confirm))
        }
      },
      dismissButton = {
        TextButton(onClick = { clearNotMeConfirmTarget = null }) {
          Text(stringResource(R.string.action_cancel))
        }
      },
    )
  }

  if (showConfigureDialog) {
    ConfigureExamDialog(
      dashboard = state.dashboardSummary,
      defaultJoinCode = state.pairingJoinCode,
      onDismiss = { showConfigureDialog = false },
      onConfirm = { req ->
        showConfigureDialog = false
        callbacks.onConfigureExam(req)
      },
    )
  }

  if (showEndConfirmDialog) {
    AlertDialog(
      onDismissRequest = { showEndConfirmDialog = false },
      title = { Text(stringResource(R.string.dialog_end_exam_title)) },
      text = { Text(stringResource(R.string.dialog_end_exam_body)) },
      confirmButton = {
        Button(
          onClick = {
            showEndConfirmDialog = false
            callbacks.onEndExam()
          },
          colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
          modifier = Modifier.testTag("confirm_end_exam_button"),
        ) {
          Text(stringResource(R.string.action_end_exam))
        }
      },
      dismissButton = {
        TextButton(onClick = { showEndConfirmDialog = false }) {
          Text(stringResource(R.string.action_cancel))
        }
      },
    )
  }

  pinResetTarget?.let { student ->
    ResetPinDialog(
      displayName = student.displayName,
      onDismiss = { pinResetTarget = null },
      onConfirm = { newPin ->
        pinResetTarget = null
        callbacks.onResetStudentPin(student.studentId, newPin)
      },
    )
  }

  state.pendingQuestionCsvPreview?.let { preview ->
    QuestionCsvPreviewDialog(
      preview = preview,
      onConfirm = callbacks.onConfirmQuestionCsvImport,
      onDismiss = callbacks.onDismissQuestionCsvPreview,
    )
  }
}

@Composable
internal fun TeacherLockedGate(
  modifier: Modifier = Modifier,
  onNavigateToHost: () -> Unit,
) {
  Column(
    modifier = modifier.testTag("teacher_locked_gate"),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.Start,
  ) {
    Icon(
      imageVector = Icons.Outlined.Lock,
      contentDescription = stringResource(R.string.teacher_locked_title),
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(36.dp),
    )
    Spacer(modifier = Modifier.height(12.dp))
    Text(
      text = stringResource(R.string.teacher_locked_title),
      style = MaterialTheme.typography.titleLarge,
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
      text = stringResource(R.string.teacher_locked_body),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(20.dp))
    Button(
      onClick = onNavigateToHost,
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("go_to_host_unlock_button"),
    ) {
      Text(stringResource(R.string.action_go_to_host_unlock))
    }
  }
}

@Composable
internal fun StatusFeedbackStrip(
  text: String,
  isError: Boolean,
  onDismiss: () -> Unit,
  testTag: String,
) {
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = if (isError) {
      MaterialTheme.colorScheme.errorContainer
    } else {
      MaterialTheme.colorScheme.secondaryContainer
    },
    modifier = Modifier
      .fillMaxWidth()
      .testTag(testTag),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (isError) {
          MaterialTheme.colorScheme.onErrorContainer
        } else {
          MaterialTheme.colorScheme.onSecondaryContainer
        },
        modifier = Modifier.weight(1f),
      )
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_dismiss))
      }
    }
  }
}

@Composable
private fun PlainStatusBanner(
  dashboard: LiveDashboardSummary?,
  fallbackStatus: ExamStatus,
) {
  val dark = isSystemInDarkTheme()
  val status = dashboard?.examStatus ?: fallbackStatus
  val (containerColor, contentColor) = when (status) {
    ExamStatus.ACTIVE -> if (dark) EmeraldContainerDark to EmeraldOnContainerDark else EmeraldContainer to EmeraldOnContainer
    ExamStatus.PAUSED -> if (dark) AmberContainerDark to AmberOnContainerDark else AmberContainer to AmberOnContainer
    ExamStatus.ENDED -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurface
    ExamStatus.NOT_STARTED -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
  }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = containerColor,
    modifier = Modifier
      .fillMaxWidth()
      .testTag("plain_status_banner"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = dashboard?.examTitle ?: stringResource(R.string.dashboard_no_exam_title),
          style = MaterialTheme.typography.titleMedium,
          color = contentColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        if (dashboard?.isPracticeMode == true) {
          Spacer(modifier = Modifier.width(8.dp))
          Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
            modifier = Modifier.testTag("practice_mode_badge"),
          ) {
            Text(
              text = stringResource(R.string.badge_practice_mode),
              style = MaterialTheme.typography.labelSmall,
              fontWeight = FontWeight.Bold,
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
      }

      Text(
        text = dashboard?.plainStatusLine ?: stringResource(R.string.dashboard_fallback_status, status.name),
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.Medium,
        color = contentColor,
        modifier = Modifier.testTag("plain_status_line_text"),
      )

      dashboard?.joinCode?.let { joinCode ->
        val sectionName = dashboard.sectionName
        val joinText = if (!sectionName.isNullOrBlank()) {
          stringResource(R.string.dashboard_join_code_with_section, joinCode, sectionName)
        } else {
          stringResource(R.string.dashboard_join_code_label, joinCode)
        }
        Text(
          text = joinText,
          style = MaterialTheme.typography.labelMedium,
          fontFamily = FontFamily.Monospace,
          color = contentColor.copy(alpha = 0.85f),
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExamControlPanel(
  dashboard: LiveDashboardSummary?,
  fallbackStatus: ExamStatus,
  onConfigureClick: () -> Unit,
  onImportExamJsonClick: () -> Unit,
  onImportQuestionCsvClick: () -> Unit,
  onImportCsvClick: () -> Unit,
  onStartExam: () -> Unit,
  onPauseExam: () -> Unit,
  onResumeExam: () -> Unit,
  onEndExamClick: () -> Unit,
) {
  val status = dashboard?.examStatus ?: fallbackStatus
  val hasExam = dashboard?.examId != null

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(
      text = stringResource(R.string.teacher_exam_controls_title),
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.fillMaxWidth(),
    ) {
      if (status == ExamStatus.NOT_STARTED) {
        Button(
          onClick = onStartExam,
          enabled = hasExam,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_start_exam_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_start_exam))
        }
      }

      if (status == ExamStatus.ACTIVE) {
        OutlinedButton(
          onClick = onPauseExam,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_pause_exam_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Pause,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_pause_exam))
        }
      }

      if (status == ExamStatus.PAUSED) {
        Button(
          onClick = onResumeExam,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_resume_exam_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_resume_exam))
        }
      }

      if (status == ExamStatus.ACTIVE || status == ExamStatus.PAUSED) {
        Button(
          onClick = onEndExamClick,
          colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_end_exam_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Stop,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_end_exam))
        }
      }

      OutlinedButton(
        onClick = onConfigureClick,
        enabled = status == ExamStatus.NOT_STARTED,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("dashboard_configure_exam_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Settings,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.action_configure_exam))
      }

      OutlinedButton(
        onClick = onImportExamJsonClick,
        enabled = status == ExamStatus.NOT_STARTED,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("dashboard_import_exam_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.Description,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.action_import_exam_json))
      }

      OutlinedButton(
        onClick = onImportQuestionCsvClick,
        enabled = status == ExamStatus.NOT_STARTED,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("dashboard_import_questions_csv_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.UploadFile,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.action_import_questions_csv))
      }

      OutlinedButton(
        onClick = onImportCsvClick,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("dashboard_import_csv_button"),
      ) {
        Icon(
          imageVector = Icons.Outlined.UploadFile,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.action_import_roster_csv))
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SampleTemplatesSection(
  onDownloadExamTemplate: () -> Unit,
  onDownloadQuestionCsvTemplate: () -> Unit,
  onDownloadRosterTemplate: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("sample_templates_section"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = stringResource(R.string.teacher_templates_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Text(
        text = stringResource(R.string.teacher_templates_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        OutlinedButton(
          onClick = onDownloadExamTemplate,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_download_exam_template_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Download,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_download_exam_template))
        }

        OutlinedButton(
          onClick = onDownloadQuestionCsvTemplate,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_download_question_csv_template_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Download,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_download_question_csv_template))
        }

        OutlinedButton(
          onClick = onDownloadRosterTemplate,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("dashboard_download_roster_template_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Download,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.action_download_roster_template))
        }
      }
    }
  }
}

@Composable
private fun GeneratedPinsCard(
  pins: List<GeneratedStudentPin>,
  onDismiss: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("generated_pins_card"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.teacher_generated_pins_title),
          style = MaterialTheme.typography.titleSmall,
        )
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.testTag("dismiss_generated_pins_button"),
        ) {
          Text(stringResource(R.string.action_dismiss))
        }
      }
      Text(
        text = stringResource(R.string.teacher_generated_pins_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      pins.take(25).forEach { entry ->
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "${entry.studentId} • ${entry.displayName}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
          )
          Text(
            text = entry.pin,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }
  }
}

@Composable
internal fun SectionFilterBar(
  sections: List<String>,
  selectedSection: String?,
  onSelectSection: (String?) -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .testTag("section_filter_bar"),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    FilterChip(
      selected = selectedSection == null,
      onClick = { onSelectSection(null) },
      label = { Text(stringResource(R.string.teacher_filter_all_sections)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("section_chip_all"),
    )
    sections.forEach { sec ->
      FilterChip(
        selected = selectedSection.equals(sec, ignoreCase = true),
        onClick = { onSelectSection(sec) },
        label = { Text(sec) },
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("section_chip_$sec"),
      )
    }
  }
}

@Composable
internal fun SectionHeaderRow(
  title: String,
  count: Int,
  highlight: Boolean,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
    )
    Surface(
      shape = RoundedCornerShape(12.dp),
      color = if (highlight) {
        MaterialTheme.colorScheme.errorContainer
      } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
      },
    ) {
      Text(
        text = count.toString(),
        style = MaterialTheme.typography.labelMedium,
        color = if (highlight) {
          MaterialTheme.colorScheme.onErrorContainer
        } else {
          MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
      )
    }
  }
}

@Composable
private fun NeedsReviewRow(
  item: NeedsReviewItem,
  onClearNotMe: () -> Unit,
  onUnlock: () -> Unit,
  onApproveReplacement: () -> Unit,
) {
  val dark = isSystemInDarkTheme()
  val borderColor: Color = when (item.severity) {
    NeedsReviewSeverity.HIGH -> MaterialTheme.colorScheme.error
    NeedsReviewSeverity.MEDIUM -> if (dark) AmberOnContainerDark else AmberOnContainer
    NeedsReviewSeverity.INFO -> MaterialTheme.colorScheme.outlineVariant
  }

  Surface(
    shape = RoundedCornerShape(10.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, borderColor.copy(alpha = 0.5f)),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("needs_review_item_${item.studentId}"),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.ReportProblem,
          contentDescription = item.severity.name,
          tint = borderColor,
          modifier = Modifier.size(18.dp),
        )
        Text(
          text = "${item.title} • ${item.displayName} (${item.studentId})",
          style = MaterialTheme.typography.titleSmall,
          modifier = Modifier.weight(1f),
        )
      }
      Text(
        text = item.detail,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (item.kind) {
          NeedsReviewKind.NOT_ME_LOCK -> {
            OutlinedButton(
              onClick = onClearNotMe,
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("review_clear_not_me_${item.studentId}"),
            ) {
              Text(stringResource(R.string.action_clear_not_me))
            }
          }
          NeedsReviewKind.ACCOUNT_LOCKED -> {
            OutlinedButton(
              onClick = onUnlock,
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("review_unlock_${item.studentId}"),
            ) {
              Text(stringResource(R.string.action_unlock_student))
            }
          }
          NeedsReviewKind.DISCONNECTED, NeedsReviewKind.UNCONFIRMED_IDENTITY -> {
            OutlinedButton(
              onClick = onApproveReplacement,
              modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("review_approve_swap_${item.studentId}"),
            ) {
              Text(stringResource(R.string.action_approve_replacement))
            }
          }
          NeedsReviewKind.LIFECYCLE_ALERT, NeedsReviewKind.SERVER_FINALIZED -> Unit
        }
      }
    }
  }
}

@Composable
private fun ConfigureExamDialog(
  dashboard: LiveDashboardSummary?,
  defaultJoinCode: String,
  onDismiss: () -> Unit,
  onConfirm: (ConfigureExamRequest) -> Unit,
) {
  val defaultTitle = stringResource(R.string.default_exam_title)
  var title by remember { mutableStateOf(dashboard?.examTitle ?: defaultTitle) }
  var joinCode by remember { mutableStateOf(dashboard?.joinCode ?: defaultJoinCode) }
  var sectionName by remember { mutableStateOf(dashboard?.sectionName ?: "") }
  var durationText by remember { mutableStateOf("45") }
  var isPractice by remember { mutableStateOf(dashboard?.isPracticeMode ?: false) }
  var shuffleQuestions by remember { mutableStateOf(false) }
  var shuffleOptions by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.dialog_configure_exam_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
          value = title,
          onValueChange = { title = it },
          label = { Text(stringResource(R.string.label_exam_title)) },
          singleLine = true,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("configure_exam_title_input"),
        )
        OutlinedTextField(
          value = joinCode,
          onValueChange = { joinCode = it },
          label = { Text(stringResource(R.string.label_join_code)) },
          singleLine = true,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("configure_exam_join_code_input"),
        )
        OutlinedTextField(
          value = sectionName,
          onValueChange = { sectionName = it },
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
          Switch(
            checked = isPractice,
            onCheckedChange = { isPractice = it },
            modifier = Modifier.testTag("configure_practice_mode_switch"),
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.label_shuffle_questions),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
          )
          Switch(checked = shuffleQuestions, onCheckedChange = { shuffleQuestions = it })
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.label_shuffle_options),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
          )
          Switch(checked = shuffleOptions, onCheckedChange = { shuffleOptions = it })
        }
      }
    },
    confirmButton = {
      Button(
        onClick = {
          val minutes = durationText.toIntOrNull()?.coerceIn(1, 480) ?: 45
          onConfirm(
            ConfigureExamRequest(
              title = title,
              joinCode = joinCode,
              sectionName = sectionName.trim().takeIf { it.isNotEmpty() },
              isPracticeMode = isPractice,
              durationMinutes = minutes,
              shuffleQuestions = shuffleQuestions,
              shuffleOptions = shuffleOptions,
            ),
          )
        },
        modifier = Modifier.testTag("save_exam_config_button"),
      ) {
        Text(stringResource(R.string.action_save_exam_config))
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
private fun ResetPinDialog(
  displayName: String,
  onDismiss: () -> Unit,
  onConfirm: (String) -> Unit,
) {
  var pin by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.dialog_reset_pin_title, displayName)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = stringResource(R.string.dialog_reset_pin_body),
          style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
          value = pin,
          onValueChange = { pin = it.take(16) },
          label = { Text(stringResource(R.string.label_new_student_pin)) },
          singleLine = true,
          modifier = Modifier
            .fillMaxWidth()
            .testTag("reset_pin_input"),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = { onConfirm(pin) },
        enabled = pin.trim().length >= 4,
        modifier = Modifier.testTag("confirm_reset_pin_button"),
      ) {
        Text(stringResource(R.string.action_reset_pin))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}
