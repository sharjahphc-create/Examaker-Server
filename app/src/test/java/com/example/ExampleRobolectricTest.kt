package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.security.NetworkSecurityPolicy
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.host.service.HostRuntimeState
import com.example.host.ui.HostStatusScreen
import com.example.host.ui.HostUiState
import com.example.ui.theme.ExamMakerHostTheme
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
  fun `main AndroidManifest has no cleartext flags and debug build uses debug networkSecurityConfig`() {
    val mainManifestFile = listOf(
      File("src/main/AndroidManifest.xml"),
      File("app/src/main/AndroidManifest.xml"),
    ).first { it.exists() }
    val mainManifestXml = mainManifestFile.readText()
    assertFalse("Main manifest must not declare usesCleartextTraffic", mainManifestXml.contains("usesCleartextTraffic"))
    assertFalse("Main manifest must not declare networkSecurityConfig", mainManifestXml.contains("networkSecurityConfig"))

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
  fun `status screen shows debug warning, endpoint details, and Start Server button`() {
    composeTestRule.setContent {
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
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("security_mode_banner").assertIsDisplayed()
    composeTestRule.onNodeWithText("NOT SECURE - development only").assertIsDisplayed()
    composeTestRule.onNodeWithTag("server_toggle_button").performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithText("192.168.1.20").performScrollTo().assertIsDisplayed()
  }
}
