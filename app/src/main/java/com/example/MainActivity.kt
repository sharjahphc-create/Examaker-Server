package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.host.service.HostController
import com.example.host.ui.HostStatusScreen
import com.example.host.ui.HostViewModel
import com.example.ui.theme.ExamMakerHostTheme

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    HostController.initialize(this)
    enableEdgeToEdge()
    setContent {
      ExamMakerHostTheme {
        val context = LocalContext.current
        val hostViewModel: HostViewModel = viewModel()
        val uiState by hostViewModel.uiState.collectAsStateWithLifecycle()

        var hasNotificationPermission by remember {
          mutableStateOf(checkNotificationPermission(context))
        }

        val permissionLauncher = rememberLauncherForActivityResult(
          contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
          hasNotificationPermission = granted || checkNotificationPermission(context)
        }

        HostStatusScreen(
          state = uiState,
          needsNotificationPermission = !hasNotificationPermission,
          onRequestNotificationPermission = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
          },
          onSetupAdminPassword = hostViewModel::setupAdminPassword,
          onUnlockTeacher = hostViewModel::unlockTeacher,
          onLockTeacher = hostViewModel::lockTeacher,
          onClearAdminError = hostViewModel::clearAdminAuthError,
          onUpdatePairingJoinCode = hostViewModel::updatePairingJoinCode,
          onStartServer = hostViewModel::onStartServerClicked,
          onStopServer = hostViewModel::onStopServerClicked,
          onRebindServer = hostViewModel::onRebindServerClicked,
          onRefreshAddress = hostViewModel::refreshAddress,
          onProbeHello = hostViewModel::probeLocalHello,
        )
      }
    }
  }

  private fun checkNotificationPermission(context: android.content.Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
      ) == PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }
}
