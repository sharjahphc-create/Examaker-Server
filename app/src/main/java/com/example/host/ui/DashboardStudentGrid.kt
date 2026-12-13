package com.example.host.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.AmberOnContainer
import com.example.ui.theme.AmberOnContainerDark
import com.example.ui.theme.EmeraldOnContainer
import com.example.ui.theme.EmeraldOnContainerDark
import kotlinx.coroutines.delay

/**
 * Optional override for reduced-motion detection in tests.
 * When `null` (production default), reads Android's `Settings.Global.ANIMATOR_DURATION_SCALE`.
 */
val LocalReducedMotionOverride = compositionLocalOf<Boolean?> { null }

internal fun isSystemAnimationsDisabled(context: Context): Boolean {
  val scale = runCatching {
    Settings.Global.getFloat(
      context.contentResolver,
      Settings.Global.ANIMATOR_DURATION_SCALE,
      1.0f,
    )
  }.getOrDefault(1.0f)
  return scale == 0f
}

@Composable
internal fun rememberReducedMotion(): Boolean {
  val override = LocalReducedMotionOverride.current
  if (override != null) return override
  val context = LocalContext.current
  return remember(context) { isSystemAnimationsDisabled(context) }
}

@Composable
internal fun HelpAlertSettingBar(
  mode: HelpAlertMode,
  liveAnnouncement: String?,
  onToggleMode: (HelpAlertMode) -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("help_alert_setting_bar"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    // Live region for TalkBack announcements when a new help request arrives.
    Text(
      text = liveAnnouncement.orEmpty(),
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.error,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier
        .weight(1f)
        .semantics { liveRegion = LiveRegionMode.Polite }
        .testTag("help_alert_live_region"),
    )
    Spacer(modifier = Modifier.width(8.dp))
    val isVibrate = mode == HelpAlertMode.VIBRATE
    FilterChip(
      selected = isVibrate,
      onClick = {
        onToggleMode(if (isVibrate) HelpAlertMode.OFF else HelpAlertMode.VIBRATE)
      },
      leadingIcon = {
        Icon(
          imageVector = if (isVibrate) Icons.Outlined.Vibration else Icons.Outlined.NotificationsOff,
          contentDescription = stringResource(R.string.dashboard_help_alerts_cd),
          modifier = Modifier.size(16.dp),
        )
      },
      label = {
        Text(
          text = stringResource(
            if (isVibrate) R.string.dashboard_help_alerts_vibrate else R.string.dashboard_help_alerts_off,
          ),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("help_alert_mode_toggle"),
    )
  }
}

@Composable
internal fun DashboardFilterBar(
  selectedFilter: DashboardStudentFilter,
  counts: DashboardFilterCounts,
  onSelectFilter: (DashboardStudentFilter) -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .testTag("dashboard_filter_bar"),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.ALL,
      onClick = { onSelectFilter(DashboardStudentFilter.ALL) },
      label = { Text(stringResource(R.string.dashboard_filter_all)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_all"),
    )
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.NEEDS_HELP,
      onClick = { onSelectFilter(DashboardStudentFilter.NEEDS_HELP) },
      label = { Text(stringResource(R.string.dashboard_filter_needs_help, counts.needsHelp)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_needs_help"),
    )
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.NEEDS_REVIEW,
      onClick = { onSelectFilter(DashboardStudentFilter.NEEDS_REVIEW) },
      label = { Text(stringResource(R.string.dashboard_filter_needs_review, counts.needsReview)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_needs_review"),
    )
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.NOT_SUBMITTED,
      onClick = { onSelectFilter(DashboardStudentFilter.NOT_SUBMITTED) },
      label = { Text(stringResource(R.string.dashboard_filter_not_submitted)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_not_submitted"),
    )
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.SUBMITTED,
      onClick = { onSelectFilter(DashboardStudentFilter.SUBMITTED) },
      label = { Text(stringResource(R.string.dashboard_filter_submitted)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_submitted"),
    )
    FilterChip(
      selected = selectedFilter == DashboardStudentFilter.NOT_LOGGED_IN,
      onClick = { onSelectFilter(DashboardStudentFilter.NOT_LOGGED_IN) },
      label = { Text(stringResource(R.string.dashboard_filter_not_logged_in)) },
      modifier = Modifier
        .defaultMinSize(minHeight = 48.dp)
        .testTag("filter_chip_not_logged_in"),
    )
  }
}

@Composable
internal fun StudentGridTile(
  tile: StudentGridTileModel,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val dark = isSystemInDarkTheme()
  val reducedMotion = rememberReducedMotion()

  val dotColor = when (tile.connectionDot) {
    StudentConnectionDotState.CONNECTED -> if (dark) EmeraldOnContainerDark else EmeraldOnContainer
    StudentConnectionDotState.DISCONNECTED -> if (dark) AmberOnContainerDark else AmberOnContainer
    StudentConnectionDotState.LOCKED -> MaterialTheme.colorScheme.error
    StudentConnectionDotState.NOT_LOGGED_IN -> MaterialTheme.colorScheme.outline
  }

  val dotLabel = when (tile.connectionDot) {
    StudentConnectionDotState.CONNECTED -> stringResource(R.string.tile_status_connected)
    StudentConnectionDotState.DISCONNECTED -> stringResource(R.string.tile_status_disconnected)
    StudentConnectionDotState.LOCKED -> stringResource(R.string.tile_status_locked)
    StudentConnectionDotState.NOT_LOGGED_IN -> stringResource(R.string.tile_status_not_logged_in)
  }

  val primaryTalkBackStatus = when {
    tile.showSubmittedCheckmark -> stringResource(R.string.tile_status_submitted).lowercase()
    tile.showServerFinalizedClock -> stringResource(R.string.tile_status_server_finalized).lowercase()
    else -> dotLabel.lowercase()
  }
  val askingForHelpLabel = stringResource(R.string.cd_asking_for_help)
  val talkBackSummary = if (tile.hasOpenHelpRequest) {
    stringResource(
      R.string.talkback_tile_summary_help,
      tile.displayName,
      primaryTalkBackStatus,
      askingForHelpLabel,
    )
  } else {
    stringResource(
      R.string.talkback_tile_summary,
      tile.displayName,
      primaryTalkBackStatus,
    )
  }

  val borderStroke = if (tile.hasOpenHelpRequest) {
    BorderStroke(2.dp, MaterialTheme.colorScheme.error)
  } else {
    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
  }
  val containerColor = if (tile.hasOpenHelpRequest) {
    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
  } else {
    MaterialTheme.colorScheme.surfaceContainerLow
  }

  val progressFraction = if (tile.totalQuestions > 0) {
    (tile.answeredCount.toFloat() / tile.totalQuestions.toFloat()).coerceIn(0f, 1f)
  } else {
    0f
  }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = containerColor,
    tonalElevation = if (tile.hasOpenHelpRequest) 2.dp else 1.dp,
    border = borderStroke,
    modifier = modifier
      .fillMaxWidth()
      .defaultMinSize(minWidth = 96.dp, minHeight = 112.dp)
      .clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .semantics(mergeDescendants = true) {
        contentDescription = talkBackSummary
      }
      .testTag("student_tile_${tile.studentId}"),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
      // Top corner row: submission marker (start) + help indicator (end)
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .height(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Box(contentAlignment = Alignment.CenterStart) {
          when {
            tile.showSubmittedCheckmark -> {
              Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = stringResource(R.string.cd_submitted),
                tint = if (dark) EmeraldOnContainerDark else EmeraldOnContainer,
                modifier = Modifier
                  .size(16.dp)
                  .testTag("tile_checkmark_${tile.studentId}"),
              )
            }
            tile.showServerFinalizedClock -> {
              Icon(
                imageVector = Icons.Outlined.Schedule,
                contentDescription = stringResource(R.string.cd_server_finalized),
                tint = if (dark) AmberOnContainerDark else AmberOnContainer,
                modifier = Modifier
                  .size(16.dp)
                  .testTag("tile_clock_${tile.studentId}"),
              )
            }
          }
        }

        if (tile.hasOpenHelpRequest) {
          HelpHandAndBellIndicator(
            studentId = tile.studentId,
            requestKey = tile.helpRequestId.orEmpty(),
            reducedMotion = reducedMotion,
          )
        }
      }

      // Student name (max 2 lines) + small student ID
      Text(
        text = tile.displayName,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      Text(
        text = tile.studentId,
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )

      // Connection dot + accessible text label (never color-only)
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Box(
          modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(dotColor),
        )
        Text(
          text = dotLabel,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

      // Answered progress + thin progress bar
      Text(
        text = stringResource(R.string.tile_answered_progress, tile.answeredCount, tile.totalQuestions),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )

      LinearProgressIndicator(
        progress = { progressFraction },
        modifier = Modifier
          .fillMaxWidth()
          .height(4.dp)
          .clip(RoundedCornerShape(2.dp)),
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
      )
    }
  }
}

/**
 * Raised hand + wiggling bell indicator for an open help request.
 *
 * - Wiggles about +/-15 degrees over ~0.6 s, then rests ~1.4 s, repeating.
 * - Scoped to the composed tile so it runs ONLY while open AND visible on screen.
 * - When [reducedMotion] is true (system animator scale == 0), renders a static bell with no loop.
 */
@Composable
internal fun HelpHandAndBellIndicator(
  studentId: String,
  requestKey: String,
  reducedMotion: Boolean,
) {
  val rotation = remember(studentId, requestKey) { Animatable(0f) }

  if (!reducedMotion) {
    LaunchedEffect(studentId, requestKey) {
      while (true) {
        rotation.animateTo(15f, animationSpec = tween(durationMillis = 100, easing = LinearEasing))
        rotation.animateTo(-15f, animationSpec = tween(durationMillis = 125, easing = LinearEasing))
        rotation.animateTo(15f, animationSpec = tween(durationMillis = 125, easing = LinearEasing))
        rotation.animateTo(-15f, animationSpec = tween(durationMillis = 125, easing = LinearEasing))
        rotation.animateTo(0f, animationSpec = tween(durationMillis = 125, easing = LinearEasing))
        delay(1_400L)
      }
    }
  }

  val askingCd = stringResource(R.string.cd_asking_for_help)
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(2.dp),
    modifier = Modifier
      .semantics(mergeDescendants = true) { contentDescription = askingCd }
      .testTag("tile_help_indicator_$studentId"),
  ) {
    Icon(
      imageVector = Icons.Outlined.PanTool,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.error,
      modifier = Modifier
        .size(14.dp)
        .testTag("tile_help_hand_$studentId"),
    )
    Icon(
      imageVector = if (reducedMotion) Icons.Outlined.Notifications else Icons.Filled.NotificationsActive,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.error,
      modifier = Modifier
        .size(15.dp)
        .graphicsLayer {
          rotationZ = if (reducedMotion) 0f else rotation.value
        }
        .testTag(
          if (reducedMotion) "tile_help_bell_static_$studentId" else "tile_help_bell_animated_$studentId",
        ),
    )
  }
}

@Composable
internal fun WithReducedMotionOverride(
  reducedMotion: Boolean,
  content: @Composable () -> Unit,
) {
  CompositionLocalProvider(LocalReducedMotionOverride provides reducedMotion, content = content)
}
