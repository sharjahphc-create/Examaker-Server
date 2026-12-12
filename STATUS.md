# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S7 — Device Certification Tooling & Pre-Release Crypto Hardening (Field hardware certification pending physical devices)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (now validates both `/api/openapi.yaml` and `/api/teacher-openapi.yaml` and runs `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`).  
**API contracts:**
- Student contract: `/api/openapi.yaml` (`0.2.0-draft`) — single working copy preserved unchanged; all three `x-test-vectors` preserved unchanged.
- Teacher contract: `/api/teacher-openapi.yaml` (`0.1.0-draft`) — dedicated OpenAPI 3.1.0 contract preserved unchanged.

---

## Baseline (S0–S6)

- Modules `:app` (Android Ktor Netty TLS 1.2+ host, Room SQLite WAL `v3` persistence, zero-permission SAF encrypted backups & CSV import/export, WakeLock/Wi-Fi lock lifecycle, live readiness probe, 4-tab adaptive Compose UI), `:engine` (pure Kotlin/JVM exam engine, grading/regrade/export, readiness & certification evaluators, zero Android imports), and `:loadtest` (pure Kotlin/JVM external HTTPS SPKI-pinned load-test CLI).
- Netty native transport probing (`io.netty.transport.noNative=true`) configured before initialization so Android ART uses standard Java NIO sockets cleanly.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Milestone S7 (Device Certification Tooling & Pre-Release Crypto Hardening)

### Tested Locally — Pre-Release Ed25519 Upgrade & Pure-JVM Certification Engine (`:engine`)
- **BouncyCastle Lightweight Ed25519 (`CryptoPrimitives.kt`, `libs.versions.toml`, `engine/build.gradle.kts`):**
  - Replaced unmaintained `net.i2p.crypto:eddsa:0.3.0` with actively maintained `org.bouncycastle:bcprov-jdk18on:1.78.1` (`Ed25519Signer` lightweight API, zero global JCA provider registration so no Android provider conflicts, works on JVM 11+ and Android API 24+).
  - Verified all three `api/openapi.yaml` `x-test-vectors` (including the exact Ed25519 receipt signature) and tamper rejection tests pass bit-for-bit.
- **Certification Engine & Capacity Register Guard (`CertificationModels.kt`, `CertificationEvaluator.kt`, `CertificationReportExporter.kt`):**
  - Models all Handover Section 6 metrics (device model, Android version, battery/charging/thermal, topology, client count tiers `10/30/60/100/200`, duration, heap, DB write & request & TLS handshake `p50/p95/p99/max` latencies, login burst duration, disconnects, failed requests, answer acknowledgements, verified Ed25519 receipts, audit chain status, and secret-leak scan status) plus all 11 field acceptance scenarios.
  - Enforces Handover Section 7 structurally: `CertificationEvaluator.buildCertifiedEntryOrNull(...)` returns `null` for any localhost/simulated run or failed run, and always labels physical phone-hotspot runs as *"Small-group hotspot only."*
  - `SecretLeakScanner` scans reports, logs, and exported artifacts for literal secrets and sensitive token/key patterns (Scenario 11).
  - `OemGuidanceCatalog` provides vendor-specific background-limit instructions (Samsung One UI, Xiaomi MIUI/HyperOS, OnePlus/OPPO/Realme, Huawei/Honor, Google Pixel, generic Android).
  - `CertificationReportExporter` generates clean Section 6 + Section 8 Markdown and JSON evidence reports with zero secrets.

### Tested Locally — External Pinned HTTPS Load-Test CLI (`:loadtest`)
- **`ExamHostLoadRunner.kt` & `LoadTestMain.kt`:**
  - Pure-JVM external CLI runnable from a laptop over real classroom Wi-Fi (`./gradlew :loadtest:run --args="..."`) targeting tiers `10`, `30`, `60`, `100`, and `200`.
  - Connects strictly over TLS 1.2+ with SPKI SHA-256 pinning, measures TLS handshake & per-request latency percentiles, runs concurrent login bursts, answer bursts, heartbeats, and simultaneous submissions, verifies every student's Ed25519 receipt signature, probes wrong-SPKI refusal and student-token `403 FORBIDDEN` rejection on `/v1/teacher/dashboard`, confirms zero answer-key leakage on `/v1/exam`, audits generated reports via `SecretLeakScanner`, and automatically downgrades any loopback target (`127.0.0.1`/`localhost`) to non-certifying mode.

### Tested Locally — On-Device Isolated Diagnostics & Readiness Certification Panel (`:app`)
- **`DeviceCertificationBenchmark.kt`:**
  - Runs an isolated, explicitly `NON-CERTIFYING` on-device benchmark measuring real SQLite WAL `PRAGMA synchronous = FULL` vs `NORMAL` flash commit latencies (using a throwaway DB in `cacheDir`, cleaned up completely in `finally` including `-wal`/`-shm`) and `20,000`-iteration PBKDF2 CPU burst speed.
- **`HostCertificationSection.kt`, `HostReadinessScreen.kt`, `HostAppShell.kt`, `HostViewModel.kt`, `MainActivity.kt`, `HostStatusScreen.kt`, `strings.xml`:**
  - Added **Device Certification & Diagnostics** panel on the Readiness tab with tailored OEM background guidance, the non-certifying Flash & CPU Diagnostic button (blocked while an exam is `ACTIVE`), interactive 11-scenario Field Acceptance Checklist, and zero-permission Android SAF export (`CreateDocument("text/markdown")`).

### Implemented, NOT Device-Tested (Requires Real Hardware & Classroom Wi-Fi)
- **Physical multi-device certification (Scenarios 1–11):** Multi-hour foreground service survival, swipe-from-recents/screen-lock/Battery Saver behavior, force-stop recovery mid-traffic, Wi-Fi switch/IP change, overheating while charging, interactive SAF pickers, physical flash write latency under `PRAGMA synchronous = FULL`, hardware `AndroidKeyStore`, and tiered `10/30/60/100/200` runs over real Wi-Fi have **not been executed on physical Android devices**. Accordingly, `DeviceCapacityRegister.certifiedEntries` remains intentionally empty (`0` certified devices).

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Updated to validate both `api/openapi.yaml` and `api/teacher-openapi.yaml` and run `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`.
  - **Status:** workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Remaining Field Work (Requires Physical Android Hardware)

- **Physical Device Certification Runs (S7 Field Execution):** Install the debug/release APK on each target Android host model, run the on-device Flash & CPU Diagnostic, execute the 11 field acceptance scenarios, and run tiered external Wi-Fi load tests from a laptop via `:loadtest:run` (`--clients 10`, `30`, `60`, `100`, `200`, plus separate hotspot test). Record only passing physical-device capacities in `DeviceCapacityRegister` and the table below.

---

## Files Changed / Added in Milestone S7

- `gradle/libs.versions.toml` (replaced `net.i2p.crypto:eddsa` with `org.bouncycastle:bcprov-jdk18on:1.78.1`)
- `settings.gradle.kts` (added `include(":loadtest")`)
- `engine/build.gradle.kts` (switched to `libs.bcprov`)
- `engine/src/main/kotlin/com/exammaker/engine/crypto/CryptoPrimitives.kt` (migrated `Ed25519KeyPair` to BouncyCastle lightweight `Ed25519Signer`)
- `engine/src/main/kotlin/com/exammaker/engine/certification/CertificationModels.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/certification/CertificationEvaluator.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/certification/CertificationReportExporter.kt` (NEW)
- `engine/src/test/kotlin/com/exammaker/engine/CertificationSuiteTest.kt` (NEW)
- `loadtest/build.gradle.kts` (NEW)
- `loadtest/src/main/kotlin/com/exammaker/loadtest/ExamHostLoadRunner.kt` (NEW)
- `loadtest/src/main/kotlin/com/exammaker/loadtest/LoadTestMain.kt` (NEW)
- `loadtest/src/test/kotlin/com/exammaker/loadtest/LoadTestRunnerTest.kt` (NEW)
- `app/src/main/java/com/example/host/certification/DeviceCertificationBenchmark.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostCertificationSection.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostReadinessScreen.kt`
- `app/src/main/java/com/example/host/ui/HostAppShell.kt`
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`
- `app/src/main/java/com/example/host/ui/HostStatusScreen.kt`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/host/DeviceCertificationTest.kt` (NEW)
- `.github/workflows/build.yml`
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Milestone S7 Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :loadtest:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --console=plain` | PASSED (`1m 17s`, 56 tasks executed) | `:engine:test`: **57/57 passed** (`CertificationSuiteTest`: 8 — BouncyCastle Ed25519 sign/verify/tamper, latency percentiles, Section 7 loopback non-certifying rule, physical Wi-Fi & hotspot register entries, threshold failure checks, `SecretLeakScanner`, `OemGuidanceCatalog`, Markdown report export; `ContractTestVectorsTest`: 3 — all 3 `api/openapi.yaml` vectors verified on BouncyCastle Ed25519; `TeacherFeaturesTest`: 8; `HostReadinessEvaluatorTest`: 7; `BackupCodecTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:loadtest:test`: **1/1 passed** (`LoadTestRunnerTest`: live pinned HTTPS TLS 1.2+ 10-student concurrent burst, 30 acked answers, 10 verified Ed25519 receipts, wrong-SPKI refusal, student-token `403` refusal on `/v1/teacher/dashboard`, zero answer-key leak, clean secret-leak scan, and automatic Section 7 loopback non-certifying downgrade).<br>`:app:testDebugUnitTest`: **33/33 passed** (`DeviceCertificationTest`: 3 — isolated SQLite WAL `FULL`/`NORMAL` + PBKDF2 benchmark & temp-file cleanup, Readiness Certification UI/OEM guide/checklist cycling/SAF export button, active-exam diagnostic disable guard; `TeacherUiTest`: 3; `ExamMakerKtorRoutesTest`: 9; `RoomPersistenceAndBackupTest`: 8; `PowerAndReadinessTest`: 4; `ExampleRobolectricTest`: 5; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Device and Capacity Register

| Device model | Android version | Network setup | Validated capacity | Notes |
|---|---|---|---|---|
| *(not tested)* | — | — | — | No physical multi-device Wi-Fi acceptance tests have been run on real Android hardware yet. Run `:loadtest:run` over classroom Wi-Fi and update this table only with passing physical-device evidence. |

---

## Known Issues & Security Notes

- **Ed25519 provider upgraded:** Replaced unmaintained `net.i2p.crypto:eddsa:0.3.0` with maintained BouncyCastle lightweight Ed25519 (`org.bouncycastle:bcprov-jdk18on:1.78.1`), verified bit-for-bit against all `api/openapi.yaml` `x-test-vectors`.
- **Physical device verification pending:** Real SAF pickers, multi-device Wi-Fi load tiers (`10/30/60/100/200`), WakeLock/Wi-Fi lock behavior with screen locked, OEM battery killers, Battery Saver socket throttling, thermal load while charging, physical flash write latency, hardware `AndroidKeyStore`, and real Wi-Fi roaming have not been exercised on device hardware yet.
- **No physical capacity claims:** Capacity register stays empty until physical-device Wi-Fi acceptance tests pass.
