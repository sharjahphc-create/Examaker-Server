package com.example.host.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.host.service.HostRuntimeState
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberContainerDark
import com.example.ui.theme.AmberOnContainer
import com.example.ui.theme.AmberOnContainerDark
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldContainerDark
import com.example.ui.theme.EmeraldOnContainer
import com.example.ui.theme.EmeraldOnContainerDark
import com.example.ui.theme.EmeraldRunning
import com.example.ui.theme.ExamMakerHostTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostStatusScreen(
  state: HostUiState,
  needsNotificationPermission: Boolean,
  onRequestNotificationPermission: () -> Unit,
  onStartServer: () -> Unit,
  onStopServer: () -> Unit,
  onRefreshAddress: () -> Unit,
  onProbeHello: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val isDark = isSystemInDarkTheme()
  val isRunning = state.runtimeState == HostRuntimeState.RUNNING
  val isTransitioning = state.runtimeState == HostRuntimeState.STARTING ||
    state.runtimeState == HostRuntimeState.STOPPING

  Scaffold(
    modifier = modifier.fillMaxSize(),
    contentWindowInsets = WindowInsets.safeDrawing,
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = stringResource(R.string.host_title),
              style = MaterialTheme.typography.titleMedium,
            )
            Text(
              text = stringResource(R.string.host_subtitle),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        actions = {
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (state.isDebugBuild) {
              if (isDark) AmberContainerDark else AmberContainer
            } else {
              MaterialTheme.colorScheme.primaryContainer
            },
            modifier = Modifier.padding(end = 16.dp),
          ) {
            Text(
              text = if (state.isDebugBuild) "DEBUG HTTP" else "RELEASE TLS",
              style = MaterialTheme.typography.labelMedium,
              color = if (state.isDebugBuild) {
                if (isDark) AmberOnContainerDark else AmberOnContainer
              } else {
                MaterialTheme.colorScheme.onPrimaryContainer
              },
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
          }
        },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.surface,
        ),
      )
    },
  ) { innerPadding ->
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .widthIn(max = 640.dp)
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        // Security notice banner (honest labeling of HTTP debug mode vs release TLS block)
        SecurityModeBanner(isDebugBuild = state.isDebugBuild, isDark = isDark)

        // Notification permission banner on Android 13+ when not yet granted
        if (needsNotificationPermission) {
          NotificationPermissionBanner(onAllowClick = onRequestNotificationPermission)
        }

        // Primary Server Control Panel
        ServerControlPanel(
          state = state,
          isRunning = isRunning,
          isTransitioning = isTransitioning,
          isDark = isDark,
          onStartServer = onStartServer,
          onStopServer = onStopServer,
        )

        // Error banner if service failed to start (e.g. release build blocking plain HTTP)
        if (!state.errorMessage.isNullOrBlank()) {
          Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("error_banner"),
          ) {
            Text(
              text = state.errorMessage,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onErrorContainer,
              modifier = Modifier.padding(16.dp),
            )
          }
        }

        // Network & Endpoint Details
        ConnectionDetailsSection(
          state = state,
          isRunning = isRunning,
          onRefreshAddress = onRefreshAddress,
          onProbeHello = onProbeHello,
        )

        // Upcoming Milestones (honest roadmap)
        UpcomingMilestonesSection()

        Spacer(modifier = Modifier.height(16.dp))
      }
    }
  }
}

@Composable
private fun SecurityModeBanner(isDebugBuild: Boolean, isDark: Boolean) {
  val containerColor = if (isDebugBuild) {
    if (isDark) AmberContainerDark else AmberContainer
  } else {
    MaterialTheme.colorScheme.errorContainer
  }
  val contentColor = if (isDebugBuild) {
    if (isDark) AmberOnContainerDark else AmberOnContainer
  } else {
    MaterialTheme.colorScheme.onErrorContainer
  }

  Surface(
    color = containerColor,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(
        width = 1.dp,
        color = if (isDebugBuild) AmberWarning.copy(alpha = 0.4f) else MaterialTheme.colorScheme.error.copy(alpha = 0.4f),
        shape = RoundedCornerShape(12.dp),
      )
      .testTag("security_mode_banner"),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = if (isDebugBuild) Icons.Outlined.WarningAmber else Icons.Outlined.Lock,
        contentDescription = null,
        tint = contentColor,
        modifier = Modifier.size(22.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = stringResource(
            if (isDebugBuild) R.string.debug_http_banner_title else R.string.release_tls_required_title,
          ),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
        )
        Text(
          text = stringResource(
            if (isDebugBuild) R.string.debug_http_banner_body else R.string.release_tls_required_body,
          ),
          style = MaterialTheme.typography.bodyMedium,
          color = contentColor,
        )
      }
    }
  }
}

@Composable
private fun NotificationPermissionBanner(onAllowClick: () -> Unit) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(12.dp)),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Outlined.NotificationsActive,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = stringResource(R.string.notification_permission_rationale),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
      OutlinedButton(
        onClick = onAllowClick,
        modifier = Modifier
          .height(48.dp)
          .testTag("grant_notification_button"),
      ) {
        Text(text = stringResource(R.string.action_grant_notification_permission))
      }
    }
  }
}

@Composable
private fun ServerControlPanel(
  state: HostUiState,
  isRunning: Boolean,
  isTransitioning: Boolean,
  isDark: Boolean,
  onStartServer: () -> Unit,
  onStopServer: () -> Unit,
) {
  val statusLabel = when (state.runtimeState) {
    HostRuntimeState.RUNNING -> stringResource(R.string.status_running)
    HostRuntimeState.STARTING -> stringResource(R.string.status_starting)
    HostRuntimeState.STOPPING -> stringResource(R.string.status_stopping)
    HostRuntimeState.STOPPED, HostRuntimeState.ERROR -> stringResource(R.string.status_stopped)
  }

  val badgeBg by animateColorAsState(
    targetValue = if (isRunning) {
      if (isDark) EmeraldContainerDark else EmeraldContainer
    } else {
      MaterialTheme.colorScheme.surfaceContainerLow
    },
    label = "status_bg",
  )
  val dotColor by animateColorAsState(
    targetValue = if (isRunning) EmeraldRunning else MaterialTheme.colorScheme.outline,
    label = "status_dot",
  )
  val statusTextColor = if (isRunning) {
    if (isDark) EmeraldOnContainerDark else EmeraldOnContainer
  } else {
    MaterialTheme.colorScheme.onSurface
  }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
  ) {
    Column(
      modifier = Modifier.padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          color = badgeBg,
          shape = RoundedCornerShape(20.dp),
          modifier = Modifier.testTag("server_status_badge"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Box(
              modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor),
            )
            Text(
              text = statusLabel,
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color = statusTextColor,
            )
          }
        }

        Column(horizontalAlignment = Alignment.End) {
          Text(
            text = stringResource(R.string.label_uptime),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text = state.uptimeFormatted,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag("server_uptime_text"),
          )
        }
      }

      Button(
        onClick = { if (isRunning) onStopServer() else onStartServer() },
        enabled = !isTransitioning && (state.isDebugBuild || isRunning),
        colors = ButtonDefaults.buttonColors(
          containerColor = if (isRunning) {
            MaterialTheme.colorScheme.error
          } else {
            MaterialTheme.colorScheme.primary
          },
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(52.dp)
          .testTag("server_toggle_button"),
      ) {
        Icon(
          imageVector = if (isRunning) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
          contentDescription = null,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(
            if (isRunning) R.string.action_stop_server else R.string.action_start_server,
          ),
          style = MaterialTheme.typography.titleMedium,
        )
      }
    }
  }
}

@Composable
private fun ConnectionDetailsSection(
  state: HostUiState,
  isRunning: Boolean,
  onRefreshAddress: () -> Unit,
  onProbeHello: () -> Unit,
) {
  val addressText = state.address ?: stringResource(R.string.address_unavailable)
  val transportText = if (state.isDebugBuild) {
    "HTTP (Debug only, NOT SECURE)"
  } else {
    "HTTPS / TLS required (Milestone S3)"
  }
  val helloUrl = if (state.address != null) {
    "http://${state.address}:${state.port}/v1/hello"
  } else {
    "http://127.0.0.1:${state.port}/v1/hello"
  }

  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = RoundedCornerShape(16.dp),
    modifier = Modifier
      .fillMaxWidth()
      .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Outlined.Dns,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = "Server Endpoint",
            style = MaterialTheme.typography.titleMedium,
          )
        }
        IconButton(
          onClick = onRefreshAddress,
          modifier = Modifier
            .size(48.dp)
            .testTag("refresh_address_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = "Refresh local network address",
          )
        }
      }

      DetailRow(label = stringResource(R.string.label_address), value = addressText, valueTag = "server_address_text")
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_port), value = state.port.toString(), valueTag = "server_port_text")
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_transport), value = transportText)
      HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
      DetailRow(label = stringResource(R.string.label_hello_probe), value = helloUrl)

      OutlinedButton(
        onClick = onProbeHello,
        enabled = isRunning && !state.isProbingHello,
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp)
          .testTag("probe_hello_button"),
      ) {
        Text(
          text = if (state.isProbingHello) "Checking /v1/hello…" else "Check Local /v1/hello",
        )
      }

      if (state.helloProbeResult != null) {
        Surface(
          color = MaterialTheme.colorScheme.surface,
          shape = RoundedCornerShape(8.dp),
          modifier = Modifier
            .fillMaxWidth()
            .testTag("hello_probe_result"),
        ) {
          Text(
            text = state.helloProbeResult,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(12.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun DetailRow(
  label: String,
  value: String,
  valueTag: String? = null,
) {
  Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
      text = value,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurface,
      modifier = if (valueTag != null) Modifier.testTag(valueTag) else Modifier,
    )
  }
}

@Composable
private fun UpcomingMilestonesSection() {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 4.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = stringResource(R.string.label_milestones_title),
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val items = listOf(
      stringResource(R.string.milestone_s3),
      stringResource(R.string.milestone_s4),
      stringResource(R.string.milestone_s5),
      stringResource(R.string.milestone_s6),
    )
    items.forEach { line ->
      Text(
        text = "• $line",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
private fun HostStatusStoppedPreview() {
  ExamMakerHostTheme {
    HostStatusScreen(
      state = HostUiState(
        runtimeState = HostRuntimeState.STOPPED,
        address = "192.168.1.20",
        port = 8080,
        isDebugBuild = true,
      ),
      needsNotificationPermission = false,
      onRequestNotificationPermission = {},
      onStartServer = {},
      onStopServer = {},
      onRefreshAddress = {},
      onProbeHello = {},
    )
  }
}

@Preview(showBackground = true)
@Composable
private fun HostStatusRunningPreview() {
  ExamMakerHostTheme(darkTheme = true) {
    HostStatusScreen(
      state = HostUiState(
        runtimeState = HostRuntimeState.RUNNING,
        address = "192.168.1.20",
        port = 8080,
        uptimeFormatted = "00:14:32",
        isDebugBuild = true,
        helloProbeResult = "HTTP 200: {\"apiVersion\":1,\"minClientApiVersion\":1,\"serverName\":\"ExamMaker Host\"}",
      ),
      needsNotificationPermission = false,
      onRequestNotificationPermission = {},
      onStartServer = {},
      onStopServer = {},
      onRefreshAddress = {},
      onProbeHello = {},
    )
  }
}
