# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S5 — Power & Readiness (S6 Teacher Features not started)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (not claimed verified until an owner-reported GitHub Actions run succeeds).  
**API contract:** `/api/openapi.yaml` (`0.2.0-draft`) — single working copy preserved unchanged; all three `x-test-vectors` preserved unchanged.

---

## Baseline (S0–S4)

- Modules `:app` (Android Ktor Netty TLS 1.2+ host, Room SQLite WAL persistence, zero-permission SAF encrypted backups, Compose admin/status/readiness UI) and `:engine` (pure Kotlin/JVM exam engine, encrypted backup codec, readiness evaluator & capacity register, zero Android imports).
- Netty native transport probing (`io.netty.transport.noNative=true`) configured before initialization so Android ART uses standard Java NIO sockets cleanly.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Milestone S5 (Power & Readiness)

### Tested Locally — Pure-JVM Readiness Evaluator, Policy & Capacity Register (`:engine`)
- **`HostReadinessModels.kt`, `HostReadinessEvaluator.kt`:**
  - Pure-JVM `HostReadinessEvaluator` classifies battery/charging, thermal state (`ThermalLevel` + battery temperature °C fallback), free app-private storage, Battery Saver, Doze battery optimization, and local LAN/hotspot status into `PASS`, `WARN`, or `BLOCK`.
  - Pure-JVM `PowerLockPolicy.shouldHoldActiveExamLocks(serverRunning, examStatus)` enforces that CPU and Wi-Fi locks are held strictly when `serverRunning && examStatus == ExamStatus.ACTIVE`.
  - `DeviceCapacityRegister` starts intentionally empty (`0` certified devices) and always surfaces the required warning: *"An Android host may not support large classes."*

### Tested Locally — Android Power Locks, Live Telemetry Probe, Start Guard & Readiness UI (`:app`)
- **`AndroidManifest.xml`:** Added normal install-time permissions `WAKE_LOCK` and `ACCESS_WIFI_STATE`. Intentionally omitted restricted `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` to stay Google Play policy compliant.
- **`HostPowerLockManager.kt`:** Manages a non-reference-counted `PowerManager.PARTIAL_WAKE_LOCK` (`6h` safety timeout ceiling) and a `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` on API 29+, `WIFI_MODE_FULL_HIGH_PERF` on API 24–28), acquired only while the server is `RUNNING` and `examStatus == ExamStatus.ACTIVE`, and unconditionally released on `PAUSED`, `ENDED`, server stop, startup failure, `onTimeout()`, and `onDestroy()`.
- **`HostReadinessProbe.kt` & `LocalNetworkMonitor.kt`:** Reads real Android `ACTION_BATTERY_CHANGED` telemetry (level, charging, temperature), `PowerManager.isPowerSaveMode`, `PowerManager.isIgnoringBatteryOptimizations`, `PowerManager.currentThermalStatus` (API 29+), app-private `StatFs` available bytes, and LAN / best-effort hotspot detection. Registers live `BroadcastReceiver` + `OnThermalStatusChangedListener` observers so mid-exam battery, Battery Saver, and thermal changes surface immediately in the UI and foreground notification. Opens zero-permission `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (with fallback to App Details).
- **`ExamServerService.kt` & `HostViewModel.kt`:** Enforces a pre-start readiness guard blocking server start on `BLOCK` conditions (critical battery, critically low storage, severe overheating, or missing LAN IP in release builds), observes live exam state broadcasts (`LiveDispatchEvent.ExamStatusBroadcast`) to sync wake/Wi-Fi locks, and updates foreground notification text when locks are active or a critical mid-exam device condition occurs.
- **`HostReadinessScreen.kt`, `HostAppShell.kt`, `HostStatusScreen.kt`, `MainActivity.kt`, `strings.xml`:**
  - Added dedicated **Readiness** screen with overall verdict banner, large-class & uncertified device capacity card, power & cooling care callout, scannable pre-flight checklist (with 48dp **Open Battery Settings** button and OEM background-killer guidance), and live CPU WakeLock / Wi-Fi Lock / Exam State panel.
  - Added adaptive two-tab navigation shell (`NavigationBar` on compact screens, `NavigationRail` on >=600dp screens, plus `BackHandler` returning to Host tab) and a compact Readiness summary banner + blocked-start hint on the Host tab.

### Implemented, NOT Device-Tested
- **Real hardware power, thermal, Doze, and multi-hour FGS behavior:** `HostPowerLockManager`, `HostReadinessProbe`, live `BroadcastReceiver`/`OnThermalStatusChangedListener` callbacks, screen-off Doze survival, OEM battery killers (Samsung/Xiaomi/OnePlus/Huawei), battery-saver socket behavior, and sustained charger heat under real Wi-Fi traffic have **not been tested on physical Android hardware**.
- **Earlier physical-hardware items (from S3–S4):** Physical flash write latency under `PRAGMA synchronous = FULL`, interactive SAF document-tree folder pickers, hardware `AndroidKeyStore` wrapping, and physical Wi-Fi roaming remain **implemented, not device-tested**.

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Configured for `api/openapi.yaml` schema validation, `:engine:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`.
  - **Status:** workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Not Completed (Planned for Later Milestones — Not Started)

- **S6 (Teacher features):** Teacher API contract, roster CSV import, sections, practice mode, live dashboard, pause/extend controls, results, regrade, export, make-up exam.
- **S7 (Device certification):** Physical Wi-Fi, flash write-latency benchmarks, overheating/low-battery field tests, OEM battery-killer notes, and tiered student load tests (10–200) on target hardware; review replacing `net.i2p.crypto:eddsa:0.3.0`.

---

## Files Changed / Added in Milestone S5

- `engine/src/main/kotlin/com/exammaker/engine/readiness/HostReadinessModels.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/readiness/HostReadinessEvaluator.kt` (NEW)
- `engine/src/test/kotlin/com/exammaker/engine/HostReadinessEvaluatorTest.kt` (NEW)
- `app/src/main/AndroidManifest.xml` (added `WAKE_LOCK` and `ACCESS_WIFI_STATE`)
- `app/src/main/java/com/example/host/network/LocalNetworkMonitor.kt` (added `isLikelyHotspotHost`)
- `app/src/main/java/com/example/host/power/HostPowerLockManager.kt` (NEW)
- `app/src/main/java/com/example/host/power/HostReadinessProbe.kt` (NEW)
- `app/src/main/java/com/example/host/service/ExamServerService.kt` (wired active-exam WakeLock/Wi-Fi lock lifecycle, live environment observer, pre-start readiness block guard, notification status updates)
- `app/src/main/java/com/example/host/ui/HostViewModel.kt` (exposed readiness report, exam status, lock states, live environment observer)
- `app/src/main/java/com/example/host/ui/HostReadinessScreen.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostAppShell.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostStatusScreen.kt` (integrated `HostReadinessSummaryBanner` and blocked-start UI guard)
- `app/src/main/java/com/example/MainActivity.kt` (switched to `HostAppShell` and wired Battery Optimization Settings intent)
- `app/src/main/res/values/strings.xml` (added S5 strings and updated milestone labels)
- `app/src/test/java/com/example/host/PowerAndReadinessTest.kt` (NEW)
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Milestone S5 Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --console=plain` | PASSED (`53s`, 52 tasks executed) | `:engine:test`: **41/41 passed** (`HostReadinessEvaluatorTest`: 7 — battery/storage/thermal PASS/WARN/BLOCK rules, temperature fallback, release vs debug LAN guard, empty capacity register, `PowerLockPolicy`; `BackupCodecTest`: 3; `ContractTestVectorsTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:app:testDebugUnitTest`: **23/23 passed** (`PowerAndReadinessTest`: 4 — `HostPowerLockManager` active-exam acquire/release lifecycle, `HostReadinessProbe` Robolectric system telemetry, Play-Policy manifest/intent check, `HostAppShell` + `HostReadinessScreen` UI & blocked-start test; `RoomPersistenceAndBackupTest`: 5; `ExamMakerKtorRoutesTest`: 8; `ExampleRobolectricTest`: 5; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Device and Capacity Register

| Device model | Android version | Network setup | Validated capacity | Notes |
|---|---|---|---|---|
| *(not tested)* | — | — | — | No physical device acceptance tests have been run yet (scheduled for Milestone S7). |

---

## Known Issues & Security Notes

- **Physical device verification pending:** Real WakeLock/Wi-Fi lock behavior with screen locked, OEM battery killers, Battery Saver socket throttling, thermal load while charging, SAF folder pickers, physical flash write latency, hardware `AndroidKeyStore`, and real Wi-Fi roaming have not been exercised on device hardware yet.
- **Ed25519 provider (`net.i2p.crypto:eddsa:0.3.0`):** Works on Android API 24+ and JVM 11+, but should be security-reviewed or replaced with a maintained provider before production release.
- **No physical capacity claims:** Capacity register stays empty until Milestone S7 real-device Wi-Fi certification passes.
