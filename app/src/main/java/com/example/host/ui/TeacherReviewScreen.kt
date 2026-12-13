package com.example.host.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.host.review.SectionZipExportResult
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.teacher.ReviewItem
import com.exammaker.engine.teacher.ReviewItemResult
import com.exammaker.engine.teacher.StudentReview
import com.exammaker.engine.teacher.TeacherStudentRow

private const val ALL_SECTIONS_SENTINEL = "__ALL_SECTIONS__"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeacherReviewScreen(
  state: HostUiState,
  callbacks: TeacherCallbacks,
  onNavigateToHost: () -> Unit,
  contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
) {
  var selectedSectionKey by rememberSaveable { mutableStateOf<String?>(null) }
  var pendingShareReview by remember { mutableStateOf<StudentReview?>(null) }

  // Automatically delete cached review PDFs whenever the teacher leaves the Review screen.
  DisposableEffect(Unit) {
    onDispose {
      callbacks.onCleanupReviewPdfs()
    }
  }

  val activeReview = state.activeStudentReview

  BackHandler(enabled = activeReview != null || selectedSectionKey != null) {
    if (activeReview != null) {
      callbacks.onCloseStudentReview()
    } else {
      selectedSectionKey = null
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    contentWindowInsets = contentWindowInsets,
    topBar = {
      TopAppBar(
        navigationIcon = {
          if (state.isTeacherUnlocked && (activeReview != null || selectedSectionKey != null)) {
            IconButton(
              onClick = {
                if (activeReview != null) {
                  callbacks.onCloseStudentReview()
                } else {
                  selectedSectionKey = null
                }
              },
              modifier = Modifier.testTag("review_back_button"),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = if (activeReview != null) {
                  stringResource(R.string.review_back_to_students)
                } else {
                  stringResource(R.string.review_back_to_sections)
                },
              )
            }
          }
        },
        title = {
          Column {
            Text(
              text = stringResource(R.string.teacher_review_title),
              style = MaterialTheme.typography.titleLarge,
            )
            Text(
              text = stringResource(R.string.teacher_review_subtitle),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          if (state.isTeacherUnlocked) {
            IconButton(
              onClick = callbacks.onRefreshTeacher,
              modifier = Modifier.testTag("review_refresh_button"),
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

    val allStudents = state.dashboardSummary?.students.orEmpty()
    val sections = state.dashboardSummary?.sections.orEmpty()
    val allSectionsLabel = stringResource(R.string.review_all_sections)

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
          .testTag("review_lazy_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        if (state.isTeacherBusy) {
          item(key = "review_busy") {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
          }
        }

        state.zipExportProgress?.let { (done, total) ->
          item(key = "zip_export_progress") {
            Surface(
              shape = RoundedCornerShape(10.dp),
              color = MaterialTheme.colorScheme.surfaceContainerHigh,
              modifier = Modifier
                .fillMaxWidth()
                .testTag("review_zip_progress_card"),
            ) {
              Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                Text(
                  text = stringResource(R.string.review_exporting_zip_progress, done, total),
                  style = MaterialTheme.typography.bodySmall,
                  fontWeight = FontWeight.Medium,
                )
                val progress = if (total > 0) done.toFloat() / total.toFloat() else 0f
                LinearProgressIndicator(
                  progress = { progress },
                  modifier = Modifier.fillMaxWidth(),
                )
              }
            }
          }
        }

        state.teacherErrorMessage?.let { err ->
          item(key = "review_error") {
            StatusFeedbackStrip(
              text = err,
              isError = true,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "review_error_banner",
            )
          }
        }

        state.teacherActionMessage?.let { ok ->
          item(key = "review_action") {
            StatusFeedbackStrip(
              text = ok,
              isError = false,
              onDismiss = callbacks.onClearTeacherMessages,
              testTag = "review_action_banner",
            )
          }
        }

        state.lastZipExportResult?.let { zipSummary ->
          item(key = "zip_summary") {
            ZipExportSummaryCard(summary = zipSummary)
          }
        }

        if (activeReview != null) {
          // Level 3: Individual Student Review
          item(key = "review_student_header") {
            StudentReviewHeaderCard(
              review = activeReview,
              includeCorrectAnswers = state.reviewIncludeCorrectAnswers,
              includeScore = state.reviewIncludeScore,
              hasCachedPdf = state.cachedReviewPdfPath != null,
              onToggleCorrectAnswers = { checked ->
                callbacks.onOpenStudentReview(
                  activeReview.studentId,
                  checked,
                  state.reviewIncludeScore,
                )
              },
              onToggleScore = { checked ->
                callbacks.onOpenStudentReview(
                  activeReview.studentId,
                  state.reviewIncludeCorrectAnswers,
                  checked,
                )
              },
              onCreatePdf = callbacks.onCreateReviewPdf,
              onShareClick = { pendingShareReview = activeReview },
            )
          }

          items(activeReview.items, key = { it.questionId }) { item ->
            StudentReviewItemCard(item = item)
          }

          item(key = "review_privacy_footer") {
            Text(
              text = stringResource(R.string.review_privacy_notice),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(vertical = 8.dp),
            )
          }
        } else if (selectedSectionKey == null) {
          // Level 1: Section list
          item(key = "sections_header") {
            SectionHeaderRow(
              title = stringResource(R.string.review_sections_title),
              count = sections.size.coerceAtLeast(if (allStudents.isNotEmpty()) 1 else 0),
              highlight = false,
            )
          }

          item(key = "section_all") {
            val submittedCount = allStudents.count { it.hasSubmission() }
            ReviewSectionRow(
              label = stringResource(R.string.review_all_sections),
              keySlug = "all",
              totalCount = allStudents.size,
              submittedCount = submittedCount,
              onOpenSection = { selectedSectionKey = ALL_SECTIONS_SENTINEL },
              onExportZip = {
                callbacks.onExportSectionZip(
                  null,
                  state.reviewIncludeCorrectAnswers,
                  state.reviewIncludeScore,
                )
              },
            )
          }

          items(sections, key = { it }) { section ->
            val secStudents = allStudents.filter { it.section.equals(section, ignoreCase = true) }
            val submittedCount = secStudents.count { it.hasSubmission() }
            ReviewSectionRow(
              label = section,
              keySlug = section,
              totalCount = secStudents.size,
              submittedCount = submittedCount,
              onOpenSection = { selectedSectionKey = section },
              onExportZip = {
                callbacks.onExportSectionZip(
                  section,
                  state.reviewIncludeCorrectAnswers,
                  state.reviewIncludeScore,
                )
              },
            )
          }
        } else {
          // Level 2: Student list for selected section
          val sectionLabel = if (selectedSectionKey == ALL_SECTIONS_SENTINEL) {
            allSectionsLabel
          } else {
            selectedSectionKey.orEmpty()
          }
          val sectionFilter = selectedSectionKey.takeIf { it != ALL_SECTIONS_SENTINEL }
          val visibleStudents = if (sectionFilter == null) {
            allStudents
          } else {
            allStudents.filter { it.section.equals(sectionFilter, ignoreCase = true) }
          }

          item(key = "students_header") {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Text(
                text = stringResource(R.string.review_students_title, sectionLabel),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
              )
              OutlinedButton(
                onClick = {
                  callbacks.onExportSectionZip(
                    sectionFilter,
                    state.reviewIncludeCorrectAnswers,
                    state.reviewIncludeScore,
                  )
                },
                modifier = Modifier
                  .defaultMinSize(minHeight = 48.dp)
                  .testTag("export_current_section_zip_button"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.FolderZip,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.review_action_export_zip))
              }
            }
          }

          if (visibleStudents.isEmpty()) {
            item(key = "students_empty") {
              Text(
                text = stringResource(R.string.review_students_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          } else {
            items(visibleStudents, key = { it.studentId }) { student ->
              val canReview = student.hasSubmission()
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                  .fillMaxWidth()
                  .then(
                    if (canReview) {
                      Modifier.clickable {
                        callbacks.onOpenStudentReview(student.studentId, false, false)
                      }
                    } else {
                      Modifier
                    },
                  )
                  .testTag("review_student_row_${student.studentId}"),
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = student.displayName,
                      style = MaterialTheme.typography.titleSmall,
                    )
                    val secText = if (student.section.isNotBlank()) " • ${student.section}" else ""
                    Text(
                      text = "${student.studentId}$secText",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                  Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (canReview) {
                      MaterialTheme.colorScheme.primaryContainer
                    } else {
                      MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                  ) {
                    Text(
                      text = if (canReview) {
                        student.status.name.replace('_', ' ')
                      } else {
                        stringResource(R.string.review_no_submission_label)
                      },
                      style = MaterialTheme.typography.labelSmall,
                      color = if (canReview) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                      } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                      },
                      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                  }
                }
              }
            }
          }
        }

        item(key = "review_bottom_spacer") {
          Spacer(modifier = Modifier.height(16.dp))
        }
      }
    }
  }

  pendingShareReview?.let { reviewToShare ->
    AlertDialog(
      onDismissRequest = { pendingShareReview = null },
      modifier = Modifier.testTag("review_share_confirm_dialog"),
      title = { Text(stringResource(R.string.review_share_dialog_title)) },
      text = {
        Text(
          text = stringResource(
            R.string.review_share_dialog_body,
            reviewToShare.displayName,
            reviewToShare.studentId,
          ),
        )
      },
      confirmButton = {
        Button(
          onClick = {
            pendingShareReview = null
            callbacks.onShareActiveReviewPdf(reviewToShare)
          },
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("review_share_confirm_button"),
        ) {
          Text(stringResource(R.string.review_share_dialog_confirm))
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingShareReview = null },
          modifier = Modifier.testTag("review_share_cancel_button"),
        ) {
          Text(stringResource(R.string.action_cancel))
        }
      },
    )
  }
}

@Composable
private fun ReviewSectionRow(
  label: String,
  keySlug: String,
  totalCount: Int,
  submittedCount: Int,
  onOpenSection: () -> Unit,
  onExportZip: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onOpenSection)
      .testTag("review_section_row_$keySlug"),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = label,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          text = "$submittedCount / $totalCount submitted",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      OutlinedButton(
        onClick = onExportZip,
        enabled = submittedCount > 0,
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag("export_section_zip_button_$keySlug"),
      ) {
        Icon(
          imageVector = Icons.Outlined.FolderZip,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(stringResource(R.string.review_action_export_zip))
      }
    }
  }
}

@Composable
private fun ZipExportSummaryCard(summary: SectionZipExportResult) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.secondaryContainer,
    modifier = Modifier
      .fillMaxWidth()
      .testTag("review_zip_summary_card"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Text(
        text = stringResource(R.string.review_zip_summary_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
      )
      Text(
        text = stringResource(
          R.string.review_zip_summary_body,
          summary.exportedCount,
          summary.sectionLabel,
          summary.skippedStudents.size,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
      )
      if (summary.skippedStudents.isNotEmpty()) {
        Text(
          text = stringResource(R.string.review_zip_skipped_label),
          style = MaterialTheme.typography.labelSmall,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        summary.skippedStudents.take(20).forEach { skipped ->
          Text(
            text = "• ${skipped.displayName} (${skipped.studentId}) — ${skipped.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudentReviewHeaderCard(
  review: StudentReview,
  includeCorrectAnswers: Boolean,
  includeScore: Boolean,
  hasCachedPdf: Boolean,
  onToggleCorrectAnswers: (Boolean) -> Unit,
  onToggleScore: (Boolean) -> Unit,
  onCreatePdf: () -> Unit,
  onShareClick: () -> Unit,
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("student_review_header_card"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text(
        text = "${review.displayName} (${review.studentId})",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      val sectionText = if (review.section.isNotBlank()) " • Section ${review.section}" else ""
      Text(
        text = "${review.examTitle}$sectionText • ${review.submissionStatus}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      review.receiptId?.let { receipt ->
        Text(
          text = "Receipt: $receipt",
          style = MaterialTheme.typography.labelSmall,
          fontFamily = FontFamily.Monospace,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      review.answersSha256Hex?.let { hash ->
        Text(
          text = "Answers SHA-256: ${hash.take(16)}…",
          style = MaterialTheme.typography.labelSmall,
          fontFamily = FontFamily.Monospace,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      val earnedPts = review.earnedPoints
      val possiblePts = review.possiblePoints
      if (review.includesScore && earnedPts != null && possiblePts != null) {
        Text(
          text = "Score: ${formatPoints(earnedPts)} / ${formatPoints(possiblePts)}",
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.Bold,
          modifier = Modifier.testTag("review_score_text"),
        )
      }

      HorizontalDivider()

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = stringResource(R.string.review_switch_show_correct),
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.weight(1f),
        )
        Switch(
          checked = includeCorrectAnswers,
          onCheckedChange = onToggleCorrectAnswers,
          modifier = Modifier.testTag("review_switch_correct"),
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = stringResource(R.string.review_switch_show_score),
          style = MaterialTheme.typography.bodyMedium,
          modifier = Modifier.weight(1f),
        )
        Switch(
          checked = includeScore,
          onCheckedChange = onToggleScore,
          modifier = Modifier.testTag("review_switch_score"),
        )
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedButton(
          onClick = onCreatePdf,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("review_create_pdf_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.PictureAsPdf,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.review_action_create_pdf))
        }

        Button(
          onClick = onShareClick,
          modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("review_share_pdf_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Share,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(stringResource(R.string.review_action_share_pdf))
        }
      }

      if (hasCachedPdf) {
        Text(
          text = stringResource(R.string.review_pdf_ready_banner),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.testTag("review_pdf_ready_banner"),
        )
      }
    }
  }
}

@Composable
private fun StudentReviewItemCard(item: ReviewItem) {
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier
      .fillMaxWidth()
      .testTag("review_item_${item.questionId}"),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Q${item.questionNumber} • ${item.type.name.replace('_', ' ')}",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.SemiBold,
        )
        item.result?.let { res ->
          val itemEarned = item.pointsEarned
          val itemPossible = item.pointsPossible
          val pts = if (itemEarned != null && itemPossible != null) {
            " (${formatPoints(itemEarned)}/${formatPoints(itemPossible)})"
          } else {
            ""
          }
          val badgeColor = when (res) {
            ReviewItemResult.CORRECT -> MaterialTheme.colorScheme.primaryContainer
            ReviewItemResult.INCORRECT -> MaterialTheme.colorScheme.errorContainer
            ReviewItemResult.UNANSWERED -> MaterialTheme.colorScheme.surfaceContainerHigh
            ReviewItemResult.NEEDS_MANUAL_REVIEW -> MaterialTheme.colorScheme.tertiaryContainer
          }
          Surface(
            shape = RoundedCornerShape(6.dp),
            color = badgeColor,
          ) {
            Text(
              text = "${res.name.replace('_', ' ')}$pts",
              style = MaterialTheme.typography.labelSmall,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
      }

      Text(
        text = item.prompt,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
      )

      item.options?.forEach { opt ->
        Text(
          text = "  • ${opt.text}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

      Text(
        text = "${stringResource(R.string.review_student_answer_label)}: ${
          if (item.answered) item.studentAnswerDisplay else stringResource(R.string.review_unanswered_label)
        }",
        style = MaterialTheme.typography.bodySmall,
      )

      item.correctAnswerDisplay?.let { correct ->
        Text(
          text = "${stringResource(R.string.review_correct_answer_label)}: $correct",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.Medium,
          modifier = Modifier.testTag("review_item_correct_${item.questionId}"),
        )
      }
    }
  }
}

private fun TeacherStudentRow.hasSubmission(): Boolean =
  status == RosterStudentStatus.SUBMITTED || status == RosterStudentStatus.SERVER_FINALIZED

private fun formatPoints(value: Double): String {
  val asLong = value.toLong()
  return if (value == asLong.toDouble()) asLong.toString() else "%.2f".format(value)
}
