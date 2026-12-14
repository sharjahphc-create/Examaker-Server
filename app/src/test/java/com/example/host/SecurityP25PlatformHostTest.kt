package com.example.host

import android.app.Notification
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.host.service.ExamServerService
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element

/**
 * Phase 2.5 regression suite covering Android platform and local device security:
 * - SEC-P2.5-01: Cloud backup & device-to-device (D2D) transfer exclusion rules across all domains
 * - SEC-P2.5-02: Release R8 minification, resource shrinking, and ProGuard keep/log-stripping rules
 * - SEC-P2.5-03: WindowManager.LayoutParams.FLAG_SECURE on MainActivity
 * - SEC-P2.5-04: Private lock-screen redacted foreground notification without unauthenticated Stop action
 * - SEC-P2.5-05: Explicit cleartext denial in main AndroidManifest and network_security_config.xml
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityP25PlatformHostTest {

  private fun resolveAppDir(): File {
    val cwd = File(System.getProperty("user.dir") ?: ".")
    if (File(cwd, "src/main/AndroidManifest.xml").exists()) return cwd
    val nested = File(cwd, "app")
    if (File(nested, "src/main/AndroidManifest.xml").exists()) return nested
    error("Unable to locate :app module directory from user.dir=${cwd.absolutePath}")
  }

  private fun parseXml(file: File): Element {
    assertTrue("Expected XML file to exist: ${file.absolutePath}", file.exists())
    val factory = DocumentBuilderFactory.newInstance().apply {
      isNamespaceAware = true
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }
    return factory.newDocumentBuilder().parse(file).documentElement
  }

  @Test
  fun flagSecureIsAppliedOnMainActivityWindow() {
    val controller = Robolectric.buildActivity(MainActivity::class.java).create()
    try {
      val activity = controller.get()
      val flags = activity.window.attributes.flags
      assertTrue(
        "MainActivity must set WindowManager.LayoutParams.FLAG_SECURE (SEC-P2.5-03)",
        (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
      )
    } finally {
      controller.destroy()
    }
  }

  @Test
  fun foregroundNotificationIsPrivateRedactedAndHasNoStopAction() {
    val controller = Robolectric.buildService(ExamServerService::class.java).create()
    try {
      val service = controller.get()
      val lanIp = "192.168.43.10"
      val port = 8443
      val notification = service.buildStatusNotification(lanIp = lanIp, port = port)

      assertEquals(
        "Foreground notification must use VISIBILITY_PRIVATE for lock-screen protection (SEC-P2.5-04)",
        NotificationCompat.VISIBILITY_PRIVATE,
        notification.visibility,
      )
      assertTrue(
        "Foreground notification must not expose an unauthenticated Stop action button (SEC-P2.5-04)",
        notification.actions == null || notification.actions.isEmpty(),
      )

      val privateText = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
      assertTrue(
        "Unlocked notification should retain local address for the teacher",
        privateText.contains(lanIp) && privateText.contains(port.toString()),
      )

      val publicVersion = notification.publicVersion
      assertNotNull(
        "Foreground notification must supply a redacted publicVersion for the lock screen (SEC-P2.5-04)",
        publicVersion,
      )
      val publicTitle = publicVersion!!.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
      val publicText = publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
      assertTrue("Public lock-screen notification title must be non-blank", publicTitle.isNotBlank())
      assertTrue("Public lock-screen notification text must be non-blank", publicText.isNotBlank())
      assertFalse("Public lock-screen notification must not disclose LAN IP", publicText.contains(lanIp))
      assertFalse("Public lock-screen notification must not disclose port", publicText.contains(port.toString()))
      assertTrue(
        "Public lock-screen notification must have no action buttons",
        publicVersion.actions == null || publicVersion.actions.isEmpty(),
      )
    } finally {
      controller.destroy()
    }
  }

  @Test
  fun backupAndDeviceTransferRulesExplicitlyExcludeAllDomains() {
    val appDir = resolveAppDir()
    val requiredDomains = setOf("root", "database", "file", "sharedpref", "external")

    // Main AndroidManifest backup attributes
    val manifest = parseXml(File(appDir, "src/main/AndroidManifest.xml"))
    val application = manifest.getElementsByTagName("application").item(0) as Element
    val androidNs = "http://schemas.android.com/apk/res/android"
    assertEquals("false", application.getAttributeNS(androidNs, "allowBackup"))
    assertEquals("@xml/data_extraction_rules", application.getAttributeNS(androidNs, "dataExtractionRules"))
    assertEquals("@xml/backup_rules", application.getAttributeNS(androidNs, "fullBackupContent"))

    // Android 12+ data_extraction_rules.xml: both <cloud-backup> and <device-transfer>
    val extractionRoot = parseXml(File(appDir, "src/main/res/xml/data_extraction_rules.xml"))
    for (sectionTag in listOf("cloud-backup", "device-transfer")) {
      val sections = extractionRoot.getElementsByTagName(sectionTag)
      assertEquals("data_extraction_rules.xml must declare <$sectionTag>", 1, sections.length)
      val sectionEl = sections.item(0) as Element
      val excludes = sectionEl.getElementsByTagName("exclude")
      val excludedDomains = mutableSetOf<String>()
      for (i in 0 until excludes.length) {
        val el = excludes.item(i) as Element
        if (el.getAttribute("path") == ".") {
          excludedDomains.add(el.getAttribute("domain"))
        }
      }
      assertTrue(
        "<$sectionTag> must exclude all storage domains $requiredDomains (found $excludedDomains)",
        excludedDomains.containsAll(requiredDomains),
      )
    }

    // Legacy Android 6-11 backup_rules.xml: <full-backup-content>
    val legacyRoot = parseXml(File(appDir, "src/main/res/xml/backup_rules.xml"))
    val legacyExcludes = legacyRoot.getElementsByTagName("exclude")
    val legacyDomains = mutableSetOf<String>()
    for (i in 0 until legacyExcludes.length) {
      val el = legacyExcludes.item(i) as Element
      if (el.getAttribute("path") == ".") {
        legacyDomains.add(el.getAttribute("domain"))
      }
    }
    assertTrue(
      "backup_rules.xml must exclude all storage domains $requiredDomains (found $legacyDomains)",
      legacyDomains.containsAll(requiredDomains),
    )
  }

  @Test
  fun cleartextTrafficIsDisabledInMainManifestAndComponentsAreNotOverExported() {
    val appDir = resolveAppDir()
    val androidNs = "http://schemas.android.com/apk/res/android"

    val mainManifest = parseXml(File(appDir, "src/main/AndroidManifest.xml"))
    val application = mainManifest.getElementsByTagName("application").item(0) as Element
    assertEquals(
      "Main AndroidManifest must set android:usesCleartextTraffic=\"false\" for API 24-27 defense-in-depth (SEC-P2.5-05)",
      "false",
      application.getAttributeNS(androidNs, "usesCleartextTraffic"),
    )
    assertEquals(
      "Main AndroidManifest must bind @xml/network_security_config (SEC-P2.5-05)",
      "@xml/network_security_config",
      application.getAttributeNS(androidNs, "networkSecurityConfig"),
    )

    // Verify main network_security_config.xml denies cleartext traffic
    val mainNsc = parseXml(File(appDir, "src/main/res/xml/network_security_config.xml"))
    val baseConfigs = mainNsc.getElementsByTagName("base-config")
    assertEquals(1, baseConfigs.length)
    assertEquals(
      "false",
      (baseConfigs.item(0) as Element).getAttribute("cleartextTrafficPermitted"),
    )

    // Verify ExamServerService and FileProvider remain non-exported
    val services = mainManifest.getElementsByTagName("service")
    assertEquals(1, services.length)
    assertEquals("false", (services.item(0) as Element).getAttributeNS(androidNs, "exported"))

    val providers = mainManifest.getElementsByTagName("provider")
    assertEquals(1, providers.length)
    assertEquals("false", (providers.item(0) as Element).getAttributeNS(androidNs, "exported"))

    // Verify debug override remains isolated under src/debug
    val debugManifest = parseXml(File(appDir, "src/debug/AndroidManifest.xml"))
    val debugApp = debugManifest.getElementsByTagName("application").item(0) as Element
    assertEquals("true", debugApp.getAttributeNS(androidNs, "usesCleartextTraffic"))
  }

  @Test
  fun releaseBuildEnablesR8MinificationAndPreservesRequiredKeepRules() {
    val appDir = resolveAppDir()
    val gradleText = File(appDir, "build.gradle.kts").readText()
    val releaseBlock = Regex("""release\s*\{[\s\S]*?\}""")
      .find(gradleText)
      ?.value
      ?: error("Could not locate release buildType block in app/build.gradle.kts")

    assertTrue(
      "Release buildType must enable R8 minification (SEC-P2.5-02)",
      releaseBlock.contains("isMinifyEnabled = true"),
    )
    assertTrue(
      "Release buildType must enable resource shrinking (SEC-P2.5-02)",
      releaseBlock.contains("isShrinkResources = true"),
    )

    val proguardText = File(appDir, "proguard-rules.pro").readText()
    assertTrue("proguard-rules.pro must preserve kotlinx.serialization serializers", proguardText.contains("kotlinx.serialization"))
    assertTrue("proguard-rules.pro must preserve Ktor Application constructor for reflection", proguardText.contains("io.ktor.server.application.Application"))
    assertTrue("proguard-rules.pro must preserve RoomDatabase classes", proguardText.contains("androidx.room.RoomDatabase"))
    assertTrue("proguard-rules.pro must preserve BouncyCastle classes", proguardText.contains("org.bouncycastle.**"))
    assertTrue("proguard-rules.pro must strip verbose/debug/info logs in release", proguardText.contains("-assumenosideeffects class android.util.Log"))
  }
}
