package com.example.host

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostDestination
import com.example.host.ui.HostUiState
import com.example.host.ui.TeacherCallbacks
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RegradeAction
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.teacher.ExamResultsReport
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.MakeUpExamRequest
import com.exammaker.engine.teacher.NeedsReviewItem
import com.exammaker.engine.teacher.NeedsReviewKind
import com.exammaker.engine.teacher.NeedsReviewSeverity
import com.exammaker.engine.teacher.QuestionAnalysisRow
import com.exammaker.engine.teacher.RegradeRequest
import com.exammaker.engine.teacher.StudentGradeRow
import com.exammaker.engine.teacher.TeacherStudentRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TeacherUiTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `locked teacher sees gate on Dashboard and Results tabs`() {
    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = false,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("teacher_locked_gate").assertIsDisplayed()

    composeTestRule.onNodeWithTag("nav_tab_results").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("teacher_locked_gate").assertIsDisplayed()
  }

  @Test
  fun `Dashboard displays plain status line, Practice Mode badge, Needs Review quick actions, and student recovery controls`() {
    var clearedNotMeStudent: String? = null
    var extendedStudent: Pair<String, Int>? = null
    var importTriggered = false

    val sampleDashboard = LiveDashboardSummary(
      examId = "exam_1",
      examTitle = "Algebra Dry Run",
      joinCode = "ALG101",
      sectionName = "Sec-A",
      isPracticeMode = true,
      examStatus = ExamStatus.ACTIVE,
      baseDeadlineMs = 1_765_530_000_000L,
      serverTimeMs = 1_765_526_000_000L,
      totalRoster = 2,
      submittedCount = 1,
      serverFinalizedCount = 0,
      activeConnectedCount = 0,
      disconnectedCount = 1,
      notLoggedInCount = 0,
      needsReviewCount = 1,
      plainStatusLine = "[Practice] 1/2 submitted • 0 active • 1 disconnected • 1 need review",
      sections = listOf("Sec-A"),
      needsReview = listOf(
        NeedsReviewItem(
          id = "notme_S2",
          kind = NeedsReviewKind.NOT_ME_LOCK,
          studentId = "S2",
          displayName = "Omar Hassan",
          section = "Sec-A",
          title = "Not Me identity lock",
          detail = "Student reported wrong identity; account locked until teacher review.",
          severity = NeedsReviewSeverity.HIGH,
          timestampMs = 1_765_526_000_000L,
        ),
      ),
      students = listOf(
        TeacherStudentRow(
          studentId = "S1",
          displayName = "Sara Ahmed",
          section = "Sec-A",
          status = RosterStudentStatus.SUBMITTED,
          connected = false,
          disconnected = false,
          lockedByNotMe = false,
          accountLocked = false,
          extraTimeMs = 0L,
          replacementApproved = false,
          answeredCount = 4,
          totalQuestions = 4,
          submittedAtMs = 1_765_526_500_000L,
        ),
        TeacherStudentRow(
          studentId = "S2",
          displayName = "Omar Hassan",
          section = "Sec-A",
          status = RosterStudentStatus.LOGGED_IN,
          connected = false,
          disconnected = true,
          lockedByNotMe = true,
          accountLocked = false,
          extraTimeMs = 0L,
          replacementApproved = false,
          answeredCount = 1,
          totalQuestions = 4,
        ),
      ),
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.ACTIVE,
            dashboardSummary = sampleDashboard,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onImportRosterCsv = { importTriggered = true },
            onClearNotMe = { clearedNotMeStudent = it },
            onExtendStudentDeadline = { id, mins -> extendedStudent = id to mins },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("plain_status_line_text").assertIsDisplayed()
    composeTestRule.onNodeWithText("[Practice] 1/2 submitted • 0 active • 1 disconnected • 1 need review").assertIsDisplayed()
    composeTestRule.onNodeWithTag("practice_mode_badge").assertIsDisplayed()

    composeTestRule.onNodeWithTag("dashboard_import_csv_button").performClick()
    assertTrue(importTriggered)
    composeTestRule.onNodeWithTag("dashboard_import_exam_button").assertIsNotEnabled()

    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("needs_review_item_S2"))
    composeTestRule.onNodeWithTag("review_clear_not_me_S2").performClick()
    assertEquals("S2", clearedNotMeStudent)

    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("student_tile_S1"))
    composeTestRule.onNodeWithTag("student_tile_S1").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("extend_5m_S1").performClick()
    assertEquals("S1" to 5, extendedStudent)
  }

  @Test
  fun `Results screen renders summary, question analysis, regrade dialog, CSV export, and make-up exam dialog`() {
    var exportedCsv = false
    var submittedRegrade: RegradeRequest? = null
    var submittedMakeUp: MakeUpExamRequest? = null

    val sampleResults = ExamResultsReport(
      examId = "exam_1",
      examTitle = "Biology Midterm",
      sectionName = "Sec-A",
      isPracticeMode = false,
      regradeVersion = 1,
      gradedAtMs = 1_765_526_000_000L,
      averagePercentage = 85.0,
      medianPercentage = 85.0,
      highestPercentage = 100.0,
      lowestPercentage = 70.0,
      studentResults = listOf(
        StudentGradeRow(
          studentId = "S1",
          displayName = "Sara Ahmed",
          section = "Sec-A",
          submissionStatus = RosterStudentStatus.SUBMITTED,
          earnedPoints = 4.0,
          possiblePoints = 4.0,
          percentage = 100.0,
          correctCount = 2,
          incorrectCount = 0,
          unansweredCount = 0,
          manualReviewCount = 0,
          serverFinalized = false,
          receiptId = "rcpt_1234567890",
        ),
      ),
      questionAnalysis = listOf(
        QuestionAnalysisRow(
          questionId = "q1",
          prompt = "Powerhouse of the cell?",
          type = QuestionType.SINGLE_CHOICE,
          points = 2.0,
          voided = false,
          attemptedCount = 2,
          correctCount = 1,
          incorrectCount = 1,
          unansweredCount = 0,
          correctRatePercent = 50.0,
          optionDistribution = mapOf("a" to 1, "b" to 1),
        ),
      ),
      regradeHistory = emptyList(),
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.ENDED,
            resultsReport = sampleResults,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onExportResultsCsv = { exportedCsv = true },
            onRegradeQuestion = { submittedRegrade = it },
            onCreateMakeUpExam = { submittedMakeUp = it },
          ),
          initialDestination = HostDestination.RESULTS,
        )
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("grade_summary_strip").assertIsDisplayed()
    composeTestRule.onNodeWithTag("export_results_csv_button").performClick()
    assertTrue(exportedCsv)

    // Open Regrade dialog, select VOID_QUESTION, enter reason, submit
    composeTestRule.onNodeWithTag("results_lazy_list")
      .performScrollToNode(hasTestTag("question_analysis_q1"))
    composeTestRule.onNodeWithTag("regrade_button_q1").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("regrade_action_VOID_QUESTION").performClick()
    composeTestRule.onNodeWithTag("regrade_reason_input").performTextInput("Ambiguous wording")
    composeTestRule.onNodeWithTag("confirm_regrade_button").performClick()
    composeTestRule.waitForIdle()
    val regrade = submittedRegrade
    assertNotNull(regrade)
    assertEquals(RegradeAction.VOID_QUESTION, regrade!!.action)
    assertEquals("Ambiguous wording", regrade.reason)

    // Scroll back up to Make-Up button, open Make-Up dialog and confirm
    composeTestRule.onNodeWithTag("results_lazy_list")
      .performScrollToNode(hasTestTag("create_makeup_exam_button"))
    composeTestRule.onNodeWithTag("create_makeup_exam_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("confirm_create_makeup_button").performClick()
    composeTestRule.waitForIdle()
    val makeUp = submittedMakeUp
    assertNotNull(makeUp)
    assertEquals("MKUP24", makeUp!!.newJoinCode)
  }

  @Test
  fun `Dashboard exposes downloadable exam and roster templates and enables Import Exam JSON before start`() {
    var examImportClicked = false
    var examTemplateDownloaded = false
    var rosterTemplateDownloaded = false

    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostAppShell(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            examStatus = ExamStatus.NOT_STARTED,
            dashboardSummary = null,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = {},
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
          onRunIntegrityCheck = {},
          onSelectBackupFolder = {},
          onArmAutoBackupPassphrase = {},
          onExportBackupNow = {},
          onRestoreBackup = {},
          onRefreshReadiness = {},
          onOpenBatterySettings = {},
          teacherCallbacks = TeacherCallbacks(
            onImportExamQuestionnaire = { examImportClicked = true },
            onDownloadExamTemplate = { examTemplateDownloaded = true },
            onDownloadRosterTemplate = { rosterTemplateDownloaded = true },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("dashboard_import_exam_button")
      .assertIsDisplayed()
      .assertIsEnabled()
      .performClick()
    assertTrue(examImportClicked)

    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("sample_templates_section"))
    composeTestRule.onNodeWithTag("dashboard_download_exam_template_button")
      .assertIsDisplayed()
      .performClick()
    assertTrue(examTemplateDownloaded)

    composeTestRule.onNodeWithTag("dashboard_download_roster_template_button")
      .assertIsDisplayed()
      .performClick()
    assertTrue(rosterTemplateDownloaded)
  }
}
