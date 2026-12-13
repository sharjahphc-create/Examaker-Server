package com.example.host

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.host.server.configureExamMakerRoutes
import com.example.host.service.HostRuntimeState
import com.example.host.ui.DashboardGridReducer
import com.example.host.ui.DashboardStudentFilter
import com.example.host.ui.HelpAlertMode
import com.example.host.ui.HelpAlertPreferences
import com.example.host.ui.HostAppShell
import com.example.host.ui.HostDestination
import com.example.host.ui.HostUiState
import com.example.host.ui.StudentConnectionDotState
import com.example.host.ui.StudentGridTile
import com.example.host.ui.StudentGridTileModel
import com.example.host.ui.TeacherCallbacks
import com.example.host.ui.WithReducedMotionOverride
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.ExamEngine
import com.exammaker.engine.crypto.CanonicalJson
import com.exammaker.engine.crypto.InMemoryReceiptKeyProvider
import com.exammaker.engine.crypto.Pbkdf2HmacSha256PinHasher
import com.exammaker.engine.crypto.TokenGenerator
import com.exammaker.engine.model.AdminTokenRecord
import com.exammaker.engine.model.AnswerKey
import com.exammaker.engine.model.ExamDefinition
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.LoginRequest
import com.exammaker.engine.model.MessageSeverity
import com.exammaker.engine.model.MessageTargetType
import com.exammaker.engine.model.QuestionType
import com.exammaker.engine.model.RosterEntry
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.model.ServerOption
import com.exammaker.engine.model.ServerQuestion
import com.exammaker.engine.model.StudentMessagesResponse
import com.exammaker.engine.persistence.InMemoryExamStore
import com.exammaker.engine.policy.MutableTestClock
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.TeacherMessageCreate
import com.exammaker.engine.teacher.TeacherMessageSent
import com.exammaker.engine.teacher.TeacherStudentRow
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DashboardGridHostTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private fun sampleDashboard(students: List<TeacherStudentRow>): LiveDashboardSummary {
    return LiveDashboardSummary(
      examId = "exam_grid",
      examTitle = "Chemistry Midterm",
      joinCode = "CHM101",
      sectionName = null,
      isPracticeMode = false,
      examStatus = ExamStatus.ACTIVE,
      baseDeadlineMs = 1_765_530_000_000L,
      serverTimeMs = 1_765_526_000_000L,
      totalRoster = students.size,
      submittedCount = students.count { it.submittedAtMs != null },
      serverFinalizedCount = students.count { it.serverFinalized },
      activeConnectedCount = students.count { it.connected },
      disconnectedCount = students.count { it.disconnected },
      notLoggedInCount = students.count { it.status == RosterStudentStatus.NOT_LOGGED_IN },
      needsReviewCount = students.count { it.disconnected || it.lockedByNotMe || it.accountLocked || it.serverFinalized },
      openHelpRequestCount = students.count { it.helpRequestId != null },
      plainStatusLine = "${students.count { it.submittedAtMs != null }}/${students.size} submitted",
      sections = students.map { it.section }.filter { it.isNotBlank() }.distinct(),
      needsReview = emptyList(),
      students = students,
    )
  }

  private fun buildRow(
    id: String,
    name: String,
    section: String = "Sec-A",
    status: RosterStudentStatus = RosterStudentStatus.LOGGED_IN,
    connected: Boolean = true,
    disconnected: Boolean = false,
    lockedByNotMe: Boolean = false,
    accountLocked: Boolean = false,
    answered: Int = 2,
    total: Int = 10,
    submittedAtMs: Long? = null,
    serverFinalized: Boolean = false,
    helpRequestId: String? = null,
    helpRequestKind: HelpRequestKind? = null,
    helpRequestedAtMs: Long? = null,
  ): TeacherStudentRow {
    return TeacherStudentRow(
      studentId = id,
      displayName = name,
      section = section,
      status = status,
      connected = connected,
      disconnected = disconnected,
      lockedByNotMe = lockedByNotMe,
      accountLocked = accountLocked,
      extraTimeMs = 0L,
      replacementApproved = false,
      answeredCount = answered,
      totalQuestions = total,
      submittedAtMs = submittedAtMs,
      serverFinalized = serverFinalized,
      helpRequestId = helpRequestId,
      helpRequestKind = helpRequestKind,
      helpRequestedAtMs = helpRequestedAtMs,
    )
  }

  // ==================== REDUCER / VIEWMODEL STATE TESTS ====================

  @Test
  fun `DashboardGridReducer applies all 6 filters, section filter, and counts accurately`() {
    val rows = listOf(
      buildRow(
        id = "S1",
        name = "Sara Ahmed",
        section = "Sec-A",
        status = RosterStudentStatus.SUBMITTED,
        connected = false,
        answered = 10,
        submittedAtMs = 1_765_526_500_000L,
        serverFinalized = false,
        helpRequestId = "help_1",
        helpRequestKind = HelpRequestKind.NEED_HELP,
        helpRequestedAtMs = 1_765_526_400_000L,
      ),
      buildRow(
        id = "S2",
        name = "Omar Hassan",
        section = "Sec-A",
        status = RosterStudentStatus.SERVER_FINALIZED,
        connected = false,
        answered = 6,
        submittedAtMs = 1_765_527_000_000L,
        serverFinalized = true,
      ),
      buildRow(
        id = "S3",
        name = "Lina Farid",
        section = "Sec-B",
        status = RosterStudentStatus.NOT_LOGGED_IN,
        connected = false,
        answered = 0,
      ),
      buildRow(
        id = "S4",
        name = "Youssef Ali",
        section = "Sec-B",
        status = RosterStudentStatus.LOGGED_IN,
        connected = false,
        disconnected = true,
        answered = 4,
      ),
    )

    val tiles = DashboardGridReducer.buildTiles(sampleDashboard(rows))
    val counts = DashboardGridReducer.computeCounts(tiles)

    assertEquals(4, counts.all)
    assertEquals(1, counts.needsHelp)
    assertEquals(2, counts.needsReview) // S2 server-finalized + S4 disconnected
    assertEquals(2, counts.notSubmitted) // S3 + S4
    assertEquals(2, counts.submitted) // S1 + S2
    assertEquals(1, counts.notLoggedIn) // S3

    assertEquals(listOf("S1", "S2", "S3", "S4"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.ALL).map { it.studentId })
    assertEquals(listOf("S1"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.NEEDS_HELP).map { it.studentId })
    assertEquals(listOf("S2", "S4"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.NEEDS_REVIEW).map { it.studentId })
    assertEquals(listOf("S3", "S4"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.NOT_SUBMITTED).map { it.studentId })
    assertEquals(listOf("S1", "S2"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.SUBMITTED).map { it.studentId })
    assertEquals(listOf("S3"), DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.NOT_LOGGED_IN).map { it.studentId })

    // Section filter + status filter combined
    assertEquals(
      listOf("S4"),
      DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.NEEDS_REVIEW, sectionFilter = "Sec-B").map { it.studentId },
    )
    assertEquals(
      listOf("S1", "S2"),
      DashboardGridReducer.filterTiles(tiles, DashboardStudentFilter.ALL, sectionFilter = "Sec-A").map { it.studentId },
    )
  }

  @Test
  fun `submitted checkmark and server-finalized clock markers are mutually exclusive`() {
    val rows = listOf(
      buildRow(
        id = "S_SUB",
        name = "Submitted Student",
        status = RosterStudentStatus.SUBMITTED,
        submittedAtMs = 1_765_526_500_000L,
        serverFinalized = false,
      ),
      buildRow(
        id = "S_FIN",
        name = "Finalized Student",
        status = RosterStudentStatus.SERVER_FINALIZED,
        submittedAtMs = 1_765_527_000_000L,
        serverFinalized = true,
      ),
      buildRow(
        id = "S_ACT",
        name = "Active Student",
        status = RosterStudentStatus.LOGGED_IN,
        submittedAtMs = null,
        serverFinalized = false,
      ),
    )

    val tiles = DashboardGridReducer.buildTiles(sampleDashboard(rows)).associateBy { it.studentId }

    assertTrue(tiles["S_SUB"]!!.showSubmittedCheckmark)
    assertFalse(tiles["S_SUB"]!!.showServerFinalizedClock)

    assertFalse(tiles["S_FIN"]!!.showSubmittedCheckmark)
    assertTrue(tiles["S_FIN"]!!.showServerFinalizedClock)

    assertFalse(tiles["S_ACT"]!!.showSubmittedCheckmark)
    assertFalse(tiles["S_ACT"]!!.showServerFinalizedClock)
  }

  @Test
  fun `200-student list update keeps stable keys, stable order, and reuses unchanged tile references`() {
    val initialRows = (1..200).map { i ->
      buildRow(
        id = "STU_%03d".format(i),
        name = "Student %03d".format(i),
        section = if (i <= 100) "Sec-A" else "Sec-B",
        status = RosterStudentStatus.LOGGED_IN,
        connected = true,
        answered = i % 10,
        total = 20,
      )
    }
    val initialTiles = DashboardGridReducer.buildTiles(sampleDashboard(initialRows))
    assertEquals(200, initialTiles.size)

    // Mutate only tile index 42 (STU_043): answers progress + opens help request.
    val updatedRows = initialRows.mapIndexed { idx, row ->
      if (idx == 42) {
        row.copy(
          answeredCount = 15,
          helpRequestId = "help_043",
          helpRequestKind = HelpRequestKind.NEED_HELP,
          helpRequestedAtMs = 1_765_526_900_000L,
        )
      } else {
        row
      }
    }
    val incomingTiles = DashboardGridReducer.buildTiles(sampleDashboard(updatedRows))
    val mergedTiles = DashboardGridReducer.mergeTileUpdates(initialTiles, incomingTiles)

    assertEquals(200, mergedTiles.size)
    // Order and keys strictly identical
    assertEquals(initialTiles.map { it.studentId }, mergedTiles.map { it.studentId })

    // Only index 42 replaced; all other 199 retain exact object reference for zero-flicker Compose skipping.
    for (i in 0 until 200) {
      if (i == 42) {
        assertNotSame(initialTiles[i], mergedTiles[i])
        assertEquals(15, mergedTiles[i].answeredCount)
        assertEquals("help_043", mergedTiles[i].helpRequestId)
      } else {
        assertSame("Tile $i must keep identical reference", initialTiles[i], mergedTiles[i])
      }
    }

    // Subsequent identical refresh returns exact same list instance.
    val identicalRefresh = DashboardGridReducer.mergeTileUpdates(mergedTiles, incomingTiles)
    assertSame(mergedTiles, identicalRefresh)
  }

  @Test
  fun `HelpAlertPreferences defaults to VIBRATE, persists OFF, and detects only new help requests`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("exammaker_host_ui_prefs", Context.MODE_PRIVATE).edit().clear().commit()

    assertEquals(HelpAlertMode.VIBRATE, HelpAlertPreferences.load(context))
    HelpAlertPreferences.save(context, HelpAlertMode.OFF)
    assertEquals(HelpAlertMode.OFF, HelpAlertPreferences.load(context))
    HelpAlertPreferences.save(context, HelpAlertMode.VIBRATE)
    assertEquals(HelpAlertMode.VIBRATE, HelpAlertPreferences.load(context))

    val tiles = DashboardGridReducer.buildTiles(
      sampleDashboard(
        listOf(
          buildRow("S1", "Sara Ahmed", helpRequestId = "h1", helpRequestKind = HelpRequestKind.NEED_HELP, helpRequestedAtMs = 1000L),
          buildRow("S2", "Omar Hassan", helpRequestId = "h2", helpRequestKind = HelpRequestKind.TECHNICAL_PROBLEM, helpRequestedAtMs = 2000L),
        ),
      ),
    )
    val alerts = DashboardGridReducer.detectNewHelpAlerts(setOf("h1"), tiles)
    assertEquals(1, alerts.size)
    assertEquals("h2", alerts[0].requestId)
    assertEquals("Omar Hassan", alerts[0].displayName)
  }

  // ==================== COMPOSE SEMANTICS, TAGS, & REDUCED MOTION TESTS ====================

  @Test
  fun `tile exposes TalkBack description, checkmark vs clock tags, and animated hand-and-bell tags`() {
    val submittedHelpTile = StudentGridTileModel(
      studentId = "S1",
      displayName = "Sara Ahmed",
      section = "Sec-A",
      status = RosterStudentStatus.SUBMITTED,
      connectionDot = StudentConnectionDotState.CONNECTED,
      answeredCount = 10,
      totalQuestions = 10,
      submittedAtMs = 1_765_526_500_000L,
      serverFinalized = false,
      helpRequestId = "help_1",
      helpRequestKind = HelpRequestKind.NEED_HELP,
      helpRequestedAtMs = 1_765_526_400_000L,
      needsReview = false,
      extraTimeMs = 0L,
      lockedByNotMe = false,
      accountLocked = false,
      replacementApproved = false,
    )
    val serverFinalizedTile = StudentGridTileModel(
      studentId = "S2",
      displayName = "Omar Hassan",
      section = "Sec-A",
      status = RosterStudentStatus.SERVER_FINALIZED,
      connectionDot = StudentConnectionDotState.DISCONNECTED,
      answeredCount = 7,
      totalQuestions = 10,
      submittedAtMs = 1_765_527_000_000L,
      serverFinalized = true,
      helpRequestId = null,
      helpRequestKind = null,
      helpRequestedAtMs = null,
      needsReview = true,
      extraTimeMs = 0L,
      lockedByNotMe = false,
      accountLocked = false,
      replacementApproved = false,
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        WithReducedMotionOverride(reducedMotion = false) {
          androidx.compose.foundation.layout.Column {
            StudentGridTile(tile = submittedHelpTile, onClick = {})
            StudentGridTile(tile = serverFinalizedTile, onClick = {})
          }
        }
      }
    }
    composeTestRule.waitForIdle()

    // TalkBack merged semantics description
    composeTestRule.onNodeWithContentDescription("Sara Ahmed, submitted, asking for help")
      .assertIsDisplayed()
    composeTestRule.onNodeWithContentDescription("Omar Hassan, finalized by server")
      .assertIsDisplayed()

    // Checkmark on S1, clock on S2 (never checkmark on server-finalized)
    composeTestRule.onNodeWithTag("tile_checkmark_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_clock_S1", useUnmergedTree = true).assertDoesNotExist()

    composeTestRule.onNodeWithTag("tile_clock_S2", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_checkmark_S2", useUnmergedTree = true).assertDoesNotExist()

    // Hand + animated bell tags on S1
    composeTestRule.onNodeWithTag("tile_help_indicator_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_hand_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_bell_animated_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_bell_static_S1", useUnmergedTree = true).assertDoesNotExist()
  }

  @Test
  fun `tile shows static bell when animations are disabled for reduced motion`() {
    val helpTile = StudentGridTileModel(
      studentId = "S1",
      displayName = "Sara Ahmed",
      section = "Sec-A",
      status = RosterStudentStatus.LOGGED_IN,
      connectionDot = StudentConnectionDotState.CONNECTED,
      answeredCount = 3,
      totalQuestions = 10,
      submittedAtMs = null,
      serverFinalized = false,
      helpRequestId = "help_1",
      helpRequestKind = HelpRequestKind.TECHNICAL_PROBLEM,
      helpRequestedAtMs = 1_765_526_400_000L,
      needsReview = false,
      extraTimeMs = 0L,
      lockedByNotMe = false,
      accountLocked = false,
      replacementApproved = false,
    )

    composeTestRule.setContent {
      ExamMakerHostTheme {
        WithReducedMotionOverride(reducedMotion = true) {
          StudentGridTile(tile = helpTile, onClick = {})
        }
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("tile_help_indicator_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_hand_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_bell_static_S1", useUnmergedTree = true).assertExists()
    composeTestRule.onNodeWithTag("tile_help_bell_animated_S1", useUnmergedTree = true).assertDoesNotExist()
  }

  // ==================== BOTTOM SHEET CONFIRMATIONS & SEND WARNING END-TO-END ====================

  @Test
  fun `bottom sheet guards unlock with confirmation and conditionally shows resolve help and review answers`() {
    var unlockedStudent: String? = null
    var resolvedHelpId: String? = null
    var reviewedStudent: String? = null

    val dash = sampleDashboard(
      listOf(
        buildRow(
          id = "S1",
          name = "Sara Ahmed",
          status = RosterStudentStatus.SUBMITTED,
          submittedAtMs = 1_765_526_500_000L,
          helpRequestId = "help_1",
          helpRequestKind = HelpRequestKind.NEED_HELP,
          helpRequestedAtMs = 1_765_526_400_000L,
        ),
        buildRow(
          id = "S2",
          name = "Omar Hassan",
          status = RosterStudentStatus.LOGGED_IN,
          accountLocked = true,
          submittedAtMs = null,
          helpRequestId = null,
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
            dashboardSummary = dash,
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
            onUnlockStudent = { unlockedStudent = it },
            onResolveHelpRequest = { resolvedHelpId = it },
            onOpenStudentReview = { studentId, _, _ -> reviewedStudent = studentId },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }
    composeTestRule.waitForIdle()

    // S2: not submitted, no open help -> Resolve help and Review answers hidden; Unlock asks confirmation
    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("student_tile_S2"))
    composeTestRule.onNodeWithTag("student_tile_S2").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("sheet_action_resolve_help").assertDoesNotExist()
    composeTestRule.onNodeWithTag("sheet_action_review_answers").assertDoesNotExist()

    composeTestRule.onNodeWithTag("sheet_action_unlock").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    assertNull("Unlock must wait for confirmation dialog", unlockedStudent)

    composeTestRule.onNodeWithTag("confirm_unlock_student_button").performClick()
    composeTestRule.waitForIdle()
    assertEquals("S2", unlockedStudent)

    // S1: submitted + open help -> Resolve help and Review answers both visible
    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("student_tile_S1"))
    composeTestRule.onNodeWithTag("student_tile_S1").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("sheet_action_resolve_help").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("sheet_action_review_answers").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("sheet_action_resolve_help").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    assertEquals("help_1", resolvedHelpId)

    // Re-open S1 sheet and tap Review answers -> navigates to Review and triggers onOpenStudentReview
    composeTestRule.onNodeWithTag("student_tile_S1").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("sheet_action_review_answers").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    assertEquals("S1", reviewedStudent)
  }

  @Test
  fun `Send warning creates POST v1 teacher messages with target STUDENT and severity WARNING`() {
    var capturedRequest: TeacherMessageCreate? = null

    val dash = sampleDashboard(
      listOf(
        buildRow(
          id = "S1",
          name = "Sara Ahmed",
          status = RosterStudentStatus.LOGGED_IN,
          connected = true,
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
            dashboardSummary = dash,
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
            onSendTeacherMessage = { capturedRequest = it },
          ),
          initialDestination = HostDestination.DASHBOARD,
        )
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("dashboard_lazy_list")
      .performScrollToNode(hasTestTag("student_tile_S1"))
    composeTestRule.onNodeWithTag("student_tile_S1").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("sheet_action_send_warning").performClick()
    composeTestRule.waitForIdle()

    // Tap preset quick phrase ("Please focus on your own screen") and send
    composeTestRule.onNodeWithTag("targeted_quick_phrase_0").performClick()
    composeTestRule.onNodeWithTag("targeted_message_send_button").performClick()
    composeTestRule.waitForIdle()

    val req = capturedRequest
    assertNotNull(req)
    assertEquals(MessageTargetType.STUDENT, req!!.target.type)
    assertEquals("S1", req.target.studentId)
    assertEquals(MessageSeverity.WARNING, req.severity)
    assertEquals("Please focus on your own screen", req.text)

    // Verify end-to-end HTTP POST /v1/teacher/messages with the exact UI-produced payload
    val store = InMemoryExamStore()
    val clock = MutableTestClock(1_765_526_000_000L)
    val pinHasher = Pbkdf2HmacSha256PinHasher(iterations = 1_000)
    val keyProvider = InMemoryReceiptKeyProvider(ByteArray(32) { 7 })
    store.saveExamDefinition(
      ExamDefinition(
        examId = "exam_warn_1",
        title = "Chemistry Midterm",
        joinCode = "CHM101",
        defaultDurationMs = 30 * 60_000L,
        questions = listOf(
          ServerQuestion(
            questionId = "q1",
            type = QuestionType.SINGLE_CHOICE,
            prompt = "Atomic number of H?",
            points = 1.0,
            options = listOf(ServerOption("o1", "1"), ServerOption("o2", "2")),
            answerKey = AnswerKey.SingleChoice("o1"),
          ),
        ),
      ),
    )
    val salt = pinHasher.newSaltHex()
    val hash = pinHasher.hashPin("1234", salt)
    store.upsert(
      RosterEntry(
        studentId = "S1",
        displayName = "Sara Ahmed",
        section = "Sec-A",
        pinHashHex = hash,
        pinSaltHex = salt,
      ),
    )
    val adminToken = "admin_warn_tok"
    store.saveAdminToken(
      AdminTokenRecord(
        tokenHashHex = TokenGenerator.hashTokenHex(adminToken),
        adminId = "teacher_1",
        expiresAtMs = clock.nowMs() + 3_600_000L,
      ),
    )
    val engine = ExamEngine(
      txRunner = store,
      examRepository = store,
      rosterRepository = store,
      sessionRepository = store,
      answerRepository = store,
      submissionRepository = store,
      auditRepository = store,
      teacherAlertRepository = store,
      lifecycleEventRepository = store,
      adminCredentialRepository = store,
      pinHasher = pinHasher,
      receiptKeyProvider = keyProvider,
      clock = clock,
      teacherMessageRepository = store,
      helpRequestRepository = store,
    )
    engine.startExam("Bearer $adminToken")
    val studentLogin = engine.login(LoginRequest("CHM101", "S1", "1234", clientApiVersion = 1))

    val json = Json { ignoreUnknownKeys = true }
    testApplication {
      application {
        configureExamMakerRoutes(
          engine = engine,
        )
      }

      val postRes = client.post("/v1/teacher/messages") {
        header(HttpHeaders.Authorization, "Bearer $adminToken")
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(TeacherMessageCreate.serializer(), req))
      }
      assertEquals(HttpStatusCode.OK, postRes.status)
      val sent = json.decodeFromString(TeacherMessageSent.serializer(), postRes.bodyAsText())
      assertEquals(1, sent.recipientCount)

      val msgRes = client.get("/v1/messages") {
        header(HttpHeaders.Authorization, "Bearer ${studentLogin.sessionToken}")
      }
      assertEquals(HttpStatusCode.OK, msgRes.status)
      val studentMsgs = json.decodeFromString(StudentMessagesResponse.serializer(), msgRes.bodyAsText())
      assertEquals(1, studentMsgs.messages.size)
      assertEquals(MessageSeverity.WARNING, studentMsgs.messages[0].severity)
      assertEquals("Please focus on your own screen", studentMsgs.messages[0].text)

      // Audit log must never contain message text.
      assertTrue(store.listAuditEntries().none { it.summary.contains("Please focus on your own screen") })
    }
  }
}
