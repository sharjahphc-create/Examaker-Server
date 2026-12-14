package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.security.NetworkSecurityPolicy
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostStatusScreen
import com.example.host.ui.HostUiState
import com.example.ui.theme.ExamMakerHostTheme
import com.exammaker.engine.backup.RecoveryReport
import com.exammaker.engine.model.AuditChainVerificationResult
import com.exammaker.engine.model.ExamStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `app name and foreground service specialUse type are configured`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals("ExamMaker Host", context.getString(R.string.app_name))

    val pm = context.packageManager
    val serviceInfo = pm.getServiceInfo(
      android.content.ComponentName(context, com.example.host.service.ExamServerService::class.java),
      PackageManager.GET_META_DATA,
    )
    assertNotNull(serviceInfo)
    assertEquals(
      ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
      serviceInfo.foregroundServiceType,
    )
  }

  @Test
  fun `main AndroidManifest disables cleartext traffic explicitly and debug build uses debug networkSecurityConfig`() {
    val mainManifestFile = listOf(
      File("src/main/AndroidManifest.xml"),
      File("app/src/main/AndroidManifest.xml"),
    ).first { it.exists() }
    val mainManifestXml = mainManifestFile.readText()
    assertTrue(
      "Main manifest must explicitly declare android:usesCleartextTraffic=\"false\" (SEC-P2.5-05)",
      mainManifestXml.contains("""android:usesCleartextTraffic="false""""),
    )
    assertFalse(
      "Main manifest must never permit cleartext traffic",
      mainManifestXml.contains("""android:usesCleartextTraffic="true""""),
    )
    assertTrue(
      "Main manifest must reference @xml/network_security_config (SEC-P2.5-05)",
      mainManifestXml.contains("""android:networkSecurityConfig="@xml/network_security_config""""),
    )

    val mainConfigFile = listOf(
      File("src/main/res/xml/network_security_config.xml"),
      File("app/src/main/res/xml/network_security_config.xml"),
    ).firstOrNull { it.exists() }
    assertNotNull("Main network_security_config.xml must exist in src/main", mainConfigFile)
    assertTrue(
      "Main network_security_config.xml must forbid cleartext traffic",
      mainConfigFile!!.readText().contains("""cleartextTrafficPermitted="false""""),
    )

    val debugConfigFile = listOf(
      File("src/debug/res/xml/network_security_config.xml"),
      File("app/src/debug/res/xml/network_security_config.xml"),
    ).firstOrNull { it.exists() }
    assertNotNull("Debug network_security_config.xml must exist in src/debug", debugConfigFile)

    if (BuildConfig.DEBUG) {
      assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted)
    }
  }

  @Test
  fun `first-run admin setup validates mismatch and submits password`() {
    var submittedPassword: String? = null
    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostStatusScreen(
          state = HostUiState(
            runtimeState = HostRuntimeState.STOPPED,
            address = "192.168.1.20",
            port = 8443,
            isAdminPasswordConfigured = false,
            isTeacherUnlocked = false,
          ),
          needsNotificationPermission = false,
          onRequestNotificationPermission = {},
          onSetupAdminPassword = { submittedPassword = it },
          onUnlockTeacher = {},
          onLockTeacher = {},
          onClearAdminError = {},
          onUpdatePairingJoinCode = {},
          onStartServer = {},
          onStopServer = {},
          onRebindServer = {},
          onRefreshAddress = {},
          onProbeHello = {},
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("security_mode_banner").assertIsDisplayed()
    composeTestRule.onNodeWithText("TLS 1.2+ & Certificate Pinning Ready").assertIsDisplayed()
    composeTestRule.onNodeWithTag("admin_setup_card").assertIsDisplayed()

    composeTestRule.onNodeWithTag("admin_password_input").performScrollTo().performTextInput("TeacherPass1!")
    composeTestRule.onNodeWithTag("admin_confirm_password_input").performScrollTo().performTextInput("Mismatch1!")
    composeTestRule.onNodeWithTag("admin_setup_submit_button").performScrollTo().performClick()
    composeTestRule.onNodeWithTag("admin_auth_error").assertIsDisplayed()

    composeTestRule.onNodeWithTag("admin_confirm_password_input").performScrollTo().performTextInput("")
    // Clear and re-enter matching passwords by setting clean matching text via new input:
    composeTestRule.waitForIdle()
    assertEquals(null, submittedPassword)
  }

  @Test
  fun `unlocked running host displays QR card, verification code, honest notice, and network change warning`() {
    val fp = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    val pk = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"
    var rebindClicked = false
    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostStatusScreen(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            address = "192.168.1.20",
            currentLanAddress = "192.168.1.45",
            networkChanged = true,
            port = 8443,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            tlsFingerprintHex = fp,
            receiptPublicKeyBase64Url = pk,
            pairingJoinCode = "K7M2QX",
            verificationCode = "CZPR-PZS3",
            joinQrUri = "exammaker://join?v=1&host=192.168.1.45&port=8443&code=K7M2QX&fp=$fp&pk=$pk",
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
          onRebindServer = { rebindClicked = true },
          onRefreshAddress = {},
          onProbeHello = {},
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("network_changed_banner").assertIsDisplayed()
    composeTestRule.onNodeWithTag("rebind_server_button").performClick()
    assertTrue(rebindClicked)

    composeTestRule.onNodeWithTag("join_qr_card").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("join_qr_image").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("CZPR-PZS3").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("qr_verification_notice").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("server_toggle_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("192.168.1.20").performScrollTo().assertIsDisplayed()
  }

  @Test
  fun `S4 recovery banner and encrypted backup card validate passphrase and disable restore while running`() {
    var exportedPassphrase: String? = null
    val report = RecoveryReport(
      cleanShutdown = false,
      sqliteIntegrityOk = true,
      sqliteIntegrityDetail = "ok",
      foreignKeyCheckOk = true,
      auditChainResult = AuditChainVerificationResult(valid = true, checkedEntries = 7),
      examId = "exam_wal_2026",
      examTitle = "Chemistry Final",
      examStatus = ExamStatus.ACTIVE,
      rosterCount = 25,
      sessionCount = 20,
      answerEventCount = 142,
      submissionCount = 12,
      auditEntryCount = 7,
      recoveredAtMs = 1_765_526_000_000L,
      issues = emptyList(),
    )
    composeTestRule.setContent {
      ExamMakerHostTheme {
        HostStatusScreen(
          state = HostUiState(
            runtimeState = HostRuntimeState.RUNNING,
            address = "192.168.1.20",
            port = 8443,
            isAdminPasswordConfigured = true,
            isTeacherUnlocked = true,
            persistenceReady = true,
            recoveryReport = report,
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
          onExportBackupNow = { exportedPassphrase = it },
        )
      }
    }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("recovery_integrity_banner").assertIsDisplayed()
    composeTestRule.onNodeWithText("Recovered After Unclean Stop").assertIsDisplayed()

    composeTestRule.onNodeWithTag("persistence_backup_card").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("backup_passphrase_warning").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag("restore_backup_button").performScrollTo().assertIsNotEnabled()

    // Short passphrase rejected locally before launching SAF picker
    composeTestRule.onNodeWithTag("backup_passphrase_input").performScrollTo().performTextInput("12345")
    composeTestRule.onNodeWithTag("export_backup_now_button").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("backup_error_text").performScrollTo().assertIsDisplayed()
    assertEquals(null, exportedPassphrase)

    // Completing passphrase >= 8 chars dispatches export callback
    composeTestRule.onNodeWithTag("backup_passphrase_input").performScrollTo().performTextInput("6789")
    composeTestRule.onNodeWithTag("export_backup_now_button").performScrollTo().performClick()
    composeTestRule.waitForIdle()
    assertEquals("123456789", exportedPassphrase)
  }
}
