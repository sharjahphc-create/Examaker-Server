package com.example.host.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.runtime.Immutable
import com.exammaker.engine.model.HelpRequestKind
import com.exammaker.engine.model.RosterStudentStatus
import com.exammaker.engine.teacher.LiveDashboardSummary
import com.exammaker.engine.teacher.TeacherStudentRow

enum class DashboardStudentFilter {
  ALL,
  NEEDS_HELP,
  NEEDS_REVIEW,
  NOT_SUBMITTED,
  SUBMITTED,
  NOT_LOGGED_IN,
}

enum class StudentConnectionDotState {
  NOT_LOGGED_IN,
  CONNECTED,
  DISCONNECTED,
  LOCKED,
}

enum class HelpAlertMode {
  VIBRATE,
  OFF,
}

@Immutable
data class HelpAlertEvent(
  val requestId: String,
  val studentId: String,
  val displayName: String,
)

@Immutable
data class StudentGridTileModel(
  val studentId: String,
  val displayName: String,
  val section: String,
  val status: RosterStudentStatus,
  val connectionDot: StudentConnectionDotState,
  val answeredCount: Int,
  val totalQuestions: Int,
  val submittedAtMs: Long?,
  val serverFinalized: Boolean,
  val helpRequestId: String?,
  val helpRequestKind: HelpRequestKind?,
  val helpRequestedAtMs: Long?,
  val needsReview: Boolean,
  val extraTimeMs: Long,
  val lockedByNotMe: Boolean,
  val accountLocked: Boolean,
  val replacementApproved: Boolean,
) {
  /** Top-left checkmark ONLY when submitted by student (submittedAtMs set AND not server-finalized). */
  val showSubmittedCheckmark: Boolean
    get() = submittedAtMs != null && !serverFinalized

  /** Top-left clock icon when server-finalized; never combined with checkmark. */
  val showServerFinalizedClock: Boolean
    get() = serverFinalized

  val isSubmitted: Boolean
    get() = submittedAtMs != null ||
      status == RosterStudentStatus.SUBMITTED ||
      status == RosterStudentStatus.SERVER_FINALIZED

  val hasOpenHelpRequest: Boolean
    get() = !helpRequestId.isNullOrBlank()
}

@Immutable
data class DashboardFilterCounts(
  val all: Int = 0,
  val needsHelp: Int = 0,
  val needsReview: Int = 0,
  val notSubmitted: Int = 0,
  val submitted: Int = 0,
  val notLoggedIn: Int = 0,
)

/**
 * Pure, immutable state reducer for the Dashboard 200-student grid.
 *
 * - Keeps row order strictly stable (roster order, never re-sorted on status changes).
 * - Preserves referential identity of unchanged tiles via [mergeTileUpdates] so Compose's
 *   LazyVerticalGrid skips recomposing unchanged tiles during live refreshes.
 */
object DashboardGridReducer {

  fun buildTiles(dashboard: LiveDashboardSummary?): List<StudentGridTileModel> {
    if (dashboard == null) return emptyList()
    val needsReviewIds = dashboard.needsReview.map { it.studentId }.toHashSet()
    return dashboard.students.map { row -> toTileModel(row, row.studentId in needsReviewIds) }
  }

  fun toTileModel(row: TeacherStudentRow, inNeedsReviewList: Boolean): StudentGridTileModel {
    val dot = when {
      row.lockedByNotMe || row.accountLocked -> StudentConnectionDotState.LOCKED
      row.status == RosterStudentStatus.NOT_LOGGED_IN -> StudentConnectionDotState.NOT_LOGGED_IN
      row.disconnected -> StudentConnectionDotState.DISCONNECTED
      else -> StudentConnectionDotState.CONNECTED
    }
    val flaggedForReview = inNeedsReviewList ||
      row.lockedByNotMe ||
      row.accountLocked ||
      row.disconnected ||
      row.serverFinalized
    return StudentGridTileModel(
      studentId = row.studentId,
      displayName = row.displayName,
      section = row.section,
      status = row.status,
      connectionDot = dot,
      answeredCount = row.answeredCount,
      totalQuestions = row.totalQuestions,
      submittedAtMs = row.submittedAtMs,
      serverFinalized = row.serverFinalized,
      helpRequestId = row.helpRequestId,
      helpRequestKind = row.helpRequestKind,
      helpRequestedAtMs = row.helpRequestedAtMs,
      needsReview = flaggedForReview,
      extraTimeMs = row.extraTimeMs,
      lockedByNotMe = row.lockedByNotMe,
      accountLocked = row.accountLocked,
      replacementApproved = row.replacementApproved,
    )
  }

  /**
   * Merges incoming tiles against [previous] so unchanged tiles retain the exact same object
   * reference and ordering stays strictly identical to [incoming].
   */
  fun mergeTileUpdates(
    previous: List<StudentGridTileModel>,
    incoming: List<StudentGridTileModel>,
  ): List<StudentGridTileModel> {
    if (previous.isEmpty()) return incoming
    val prevById = previous.associateBy { it.studentId }
    var anyChanged = previous.size != incoming.size
    val merged = ArrayList<StudentGridTileModel>(incoming.size)
    for (index in incoming.indices) {
      val next = incoming[index]
      val prev = prevById[next.studentId]
      if (prev != null && prev == next) {
        merged.add(prev)
        if (!anyChanged && previous.getOrNull(index)?.studentId != next.studentId) {
          anyChanged = true
        }
      } else {
        merged.add(next)
        anyChanged = true
      }
    }
    return if (anyChanged) merged else previous
  }

  fun filterTiles(
    tiles: List<StudentGridTileModel>,
    filter: DashboardStudentFilter,
    sectionFilter: String? = null,
  ): List<StudentGridTileModel> {
    val normalizedSection = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    val sectionFiltered = if (normalizedSection == null) {
      tiles
    } else {
      tiles.filter { it.section.equals(normalizedSection, ignoreCase = true) }
    }
    return when (filter) {
      DashboardStudentFilter.ALL -> sectionFiltered
      DashboardStudentFilter.NEEDS_HELP -> sectionFiltered.filter { it.hasOpenHelpRequest }
      DashboardStudentFilter.NEEDS_REVIEW -> sectionFiltered.filter { it.needsReview }
      DashboardStudentFilter.NOT_SUBMITTED -> sectionFiltered.filter { !it.isSubmitted }
      DashboardStudentFilter.SUBMITTED -> sectionFiltered.filter { it.isSubmitted }
      DashboardStudentFilter.NOT_LOGGED_IN -> sectionFiltered.filter {
        it.status == RosterStudentStatus.NOT_LOGGED_IN
      }
    }
  }

  fun computeCounts(
    tiles: List<StudentGridTileModel>,
    sectionFilter: String? = null,
  ): DashboardFilterCounts {
    val normalizedSection = sectionFilter?.trim()?.takeIf { it.isNotEmpty() }
    val scoped = if (normalizedSection == null) {
      tiles
    } else {
      tiles.filter { it.section.equals(normalizedSection, ignoreCase = true) }
    }
    var needsHelp = 0
    var needsReview = 0
    var notSubmitted = 0
    var submitted = 0
    var notLoggedIn = 0
    for (tile in scoped) {
      if (tile.hasOpenHelpRequest) needsHelp++
      if (tile.needsReview) needsReview++
      if (tile.isSubmitted) submitted++ else notSubmitted++
      if (tile.status == RosterStudentStatus.NOT_LOGGED_IN) notLoggedIn++
    }
    return DashboardFilterCounts(
      all = scoped.size,
      needsHelp = needsHelp,
      needsReview = needsReview,
      notSubmitted = notSubmitted,
      submitted = submitted,
      notLoggedIn = notLoggedIn,
    )
  }

  /**
   * Returns newly opened help requests (ordered oldest-first) that were not in [previouslySeenIds].
   */
  fun detectNewHelpAlerts(
    previouslySeenIds: Set<String>,
    currentTiles: List<StudentGridTileModel>,
  ): List<HelpAlertEvent> {
    return currentTiles
      .asSequence()
      .filter { it.hasOpenHelpRequest && it.helpRequestId !in previouslySeenIds }
      .sortedBy { it.helpRequestedAtMs ?: Long.MAX_VALUE }
      .map { tile ->
        HelpAlertEvent(
          requestId = tile.helpRequestId!!,
          studentId = tile.studentId,
          displayName = tile.displayName,
        )
      }
      .toList()
  }
}

object HelpAlertPreferences {
  private const val PREFS_NAME = "exammaker_host_ui_prefs"
  private const val KEY_HELP_ALERT_MODE = "help_alert_mode"

  fun load(context: Context): HelpAlertMode {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_HELP_ALERT_MODE, HelpAlertMode.VIBRATE.name)
    return runCatching { HelpAlertMode.valueOf(raw ?: HelpAlertMode.VIBRATE.name) }
      .getOrDefault(HelpAlertMode.VIBRATE)
  }

  fun save(context: Context, mode: HelpAlertMode) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    prefs.edit().putString(KEY_HELP_ALERT_MODE, mode.name).apply()
  }
}

object HelpAlertVibrator {
  private const val SHORT_VIBRATE_MS = 180L

  @Suppress("DEPRECATION")
  fun vibrateShort(context: Context) {
    runCatching {
      val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        manager?.defaultVibrator
      } else {
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
      }
      if (vibrator == null || !vibrator.hasVibrator()) return
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        vibrator.vibrate(
          VibrationEffect.createOneShot(SHORT_VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
        )
      } else {
        vibrator.vibrate(SHORT_VIBRATE_MS)
      }
    }
  }
}
