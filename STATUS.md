# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S6 — Teacher Features (S7 Device Certification not started)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (not claimed verified until an owner-reported GitHub Actions run succeeds).  
**API contracts:**
- Student contract: `/api/openapi.yaml` (`0.2.0-draft`) — single working copy preserved unchanged; all three `x-test-vectors` preserved unchanged.
- Teacher contract: `/api/teacher-openapi.yaml` (`0.1.0-draft`) — new dedicated OpenAPI 3.1.0 contract for `/v1/teacher/*` endpoints.

---

## Baseline (S0–S5)

- Modules `:app` (Android Ktor Netty TLS 1.2+ host, Room SQLite WAL persistence, zero-permission SAF encrypted backups, WakeLock/Wi-Fi lock lifecycle, live readiness probe, Compose UI) and `:engine` (pure Kotlin/JVM exam engine, encrypted backup codec, readiness evaluator & capacity register, zero Android imports).
- Netty native transport probing (`io.netty.transport.noNative=true`) configured before initialization so Android ART uses standard Java NIO sockets cleanly.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Milestone S6 (Teacher Features)

### Tested Locally — Teacher API Contract, Pure-JVM Engine & Grading (`:engine`, `/api`)
- **`/api/teacher-openapi.yaml` (`0.1.0-draft`):** Documents all `/v1/teacher/*` endpoints (exam configuration/Practice Mode, roster CSV import, live dashboard, pause/resume/end, per-student time extension, unlock, clear `"Not me"`, approve device replacement, PIN reset, results & question analysis, question regrade with audit reason, CSV export, and make-up exam creation).
- **Roster CSV, Sections & Practice Mode (`RosterCsvParser.kt`, `ExamEngine.kt`, `DomainModels.kt`, `TeacherSampleExamFactory.kt`):**
  - Parses UTF-8/BOM CSV with quoted fields, optional `section` column, and optional PIN column (auto-generating 6-digit `SecureRandom` PINs when blank, persisted only as PBKDF2-HMAC-SHA256 hashes + salts).
  - Supports `sectionLabel`, `practiceMode`, `parentExamId`, and section filtering across dashboard, results, and CSV export.
- **Live Dashboard & Student Recovery (`TeacherDashboardBuilder.kt`, `ExamEngine.kt`):**
  - Builds plain-language one-line classroom status (e.g., `"1 of 3 submitted. 1 disconnected; their answers are safe on their devices."`, prefixed `"[Practice] "` in Practice Mode).
  - Builds prioritized `Needs Review` queue (`NOT_ME_ALERT`, `LOCKED_OUT`, `REPLACEMENT_NEEDED`, `DISCONNECTED`) and supports admin-only pause/resume/end, per-student extensions, unlock, clear Not Me, approve replacement, and PIN reset (immediately revoking active sessions and logging an audit entry).
- **Grading, Regrade, CSV Export & Make-Up Exam (`ExamGradingEngine.kt`, `ResultsCsvExporter.kt`, `ExamEngine.kt`):**
  - Grades MCQ, Multiple-Select, True/False, and auto-gradable Short Answer questions; tracks manual-review count for open Short Answer items; computes per-question correctness rates and option distributions; computes summary statistics (average, median, high, low).
  - Supports auditable regrades (`UPDATE_ANSWER_KEY`, `VOID_QUESTION`, `UNVOID_QUESTION`, `UPDATE_POINTS`) with required non-empty reason, incrementing `regradeVersion` and appending immutable `RegradeRecord` + hash-chained `AuditEntry` records.
  - Exports formula-injection-safe results CSV (`=`, `+`, `-`, `@`, tab, CR neutralized with leading `'`) with zero secrets/tokens/PINs.
  - Creates make-up exams cloning exam configuration/questions, linking `parentExamId`, and targeting selected or absent/unsubmitted students while preserving the append-only audit chain and admin sessions.

### Tested Locally — Room Schema v2 -> v3 Migration, Ktor Teacher Routes & Compose UI (`:app`)
- **Room SQLite `v2 -> v3` (`ExamHostEntities.kt`, `ExamHostDatabase.kt`, `RoomExamStore.kt`):**
  - Added `section` column (`defaultValue = ""`) to `roster_entries` via `MIGRATION_2_3` with zero destructive fallback and active-exam migration blocking (`ActiveExamMigrationBlockedException`) preserved.
  - Implemented `RoomExamStore.resetForMakeUpExam` clearing exam child tables before parent tables under `PRAGMA foreign_keys = ON` (`ON DELETE RESTRICT`) while keeping `audit_entries` and `admin_tokens` untouched.
- **Ktor `/v1/teacher/*` Routes (`ExamMakerKtorApp.kt`):**
  - Wired all teacher routes matching `/api/teacher-openapi.yaml`, enforcing admin-only `Bearer` auth (`403 FORBIDDEN` for student tokens), query-string token rejection (`401`), and upfront body size limits (`16 KB` JSON, `256 KB` CSV). Verified student `/v1/exam` never leaks answer keys or regrade data.
- **Phone-Sized Adaptive Teacher UI (`TeacherDashboardScreen.kt`, `TeacherResultsScreen.kt`, `HostAppShell.kt`, `ExamServerService.kt`, `HostViewModel.kt`, `MainActivity.kt`, `strings.xml`):**
  - Expanded adaptive shell to 4 tabs (`Host`, `Dashboard` with Needs Review count badge, `Results`, `Readiness`) using `NavigationBar` on compact screens and `NavigationRail` on `>= 600dp` screens, with `BackHandler` returning to `Host`.
  - Built **Dashboard** (admin lock gate, one-line plain status banner, Practice Mode badge & config dialog, Start/Pause/Resume/End controls with End confirmation, zero-permission SAF Roster CSV import + dismissible one-time Generated PINs card cleared on lock, section filter chips, prioritized Needs Review with inline recovery actions, and Student Roster with `+5m`/`+15m`/recovery/Reset PIN controls).
  - Built **Results** (admin lock gate, grade summary strip, section filters, zero-permission SAF Export CSV, Create Make-Up Exam dialog, student grades list, per-question analysis with option distributions and Regrade dialog with required audit reason, and Regrade Audit History).

### Implemented, NOT Device-Tested
- **Physical SAF CSV pickers & real multi-device classroom flows:** Interactive `OpenDocument` / `CreateDocument` file pickers on physical Android storage providers and multi-device student traffic during live dashboard polling, regrades, and make-up exams have **not been tested on physical Android hardware**.
- **Earlier physical-hardware items (from S3–S5):** Real WakeLock/Wi-Fi lock behavior with screen locked, OEM battery killers (Samsung/Xiaomi/OnePlus/Huawei), Battery Saver socket throttling, thermal load while charging, physical flash write latency under `PRAGMA synchronous = FULL`, hardware `AndroidKeyStore` wrapping, and physical Wi-Fi roaming remain **implemented, not device-tested**.

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Configured for `api/openapi.yaml` schema validation, `:engine:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`.
  - **Status:** workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Not Completed (Planned for Later Milestone — Not Started)

- **S7 (Device certification):** Physical Wi-Fi, flash write-latency benchmarks, overheating/low-battery field tests, OEM battery-killer notes, and tiered student load tests (10–200) on target hardware; review replacing `net.i2p.crypto:eddsa:0.3.0`.

---

## Files Changed / Added in Milestone S6

- `api/teacher-openapi.yaml` (NEW — `0.1.0-draft`)
- `engine/src/main/kotlin/com/exammaker/engine/model/DomainModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/backup/BackupModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/persistence/Repositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/persistence/InMemoryRepositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherModels.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/RosterCsvParser.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/ExamGradingEngine.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/ResultsCsvExporter.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherSampleExamFactory.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherDashboardBuilder.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/ExamEngine.kt`
- `engine/src/test/kotlin/com/exammaker/engine/TeacherFeaturesTest.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/ExamHostEntities.kt`
- `app/src/main/java/com/example/host/persistence/ExamHostDatabase.kt`
- `app/src/main/java/com/example/host/persistence/RoomExamStore.kt`
- `app/src/main/java/com/example/host/server/ExamMakerKtorApp.kt`
- `app/src/main/java/com/example/host/service/ExamServerService.kt`
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`
- `app/src/main/java/com/example/host/ui/TeacherDashboardScreen.kt` (NEW)
- `app/src/main/java/com/example/host/ui/TeacherResultsScreen.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostAppShell.kt`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/host/ExamMakerKtorRoutesTest.kt`
- `app/src/test/java/com/example/host/RoomPersistenceAndBackupTest.kt`
- `app/src/test/java/com/example/host/TeacherUiTest.kt` (NEW)
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Milestone S6 Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --console=plain` | PASSED (`48s`, 52 tasks executed) | `:engine:test`: **49/49 passed** (`TeacherFeaturesTest`: 8 — roster CSV/PIN/sections, live dashboard & plain status + Needs Review + Practice Mode, PIN reset session revocation, grading & question analysis, auditable regrade key/void/points, formula-injection-safe CSV export, make-up exam audit preservation, strict student-token 403 separation; `HostReadinessEvaluatorTest`: 7; `BackupCodecTest`: 3; `ContractTestVectorsTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:app:testDebugUnitTest`: **30/30 passed** (`TeacherUiTest`: 3 — locked gate, Dashboard unlocked state/Needs Review/roster recovery/PIN banner, Results grades/question analysis/regrade dialog; `ExamMakerKtorRoutesTest`: 9 — including full S6 `/v1/teacher/*` lifecycle, `403 FORBIDDEN` student-token rejection, query-token rejection, and zero answer-key leakage; `RoomPersistenceAndBackupTest`: 8 — including `MIGRATION_2_3`, active-exam v2->v3 block, and `resetForMakeUpExam` under `ON DELETE RESTRICT`; `PowerAndReadinessTest`: 4; `ExampleRobolectricTest`: 5; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Device and Capacity Register

| Device model | Android version | Network setup | Validated capacity | Notes |
|---|---|---|---|---|
| *(not tested)* | — | — | — | No physical device acceptance tests have been run yet (scheduled for Milestone S7). |

---

## Known Issues & Security Notes

- **Physical device verification pending:** Real SAF CSV pickers, multi-device classroom polling, WakeLock/Wi-Fi lock behavior with screen locked, OEM battery killers, Battery Saver socket throttling, thermal load while charging, physical flash write latency, hardware `AndroidKeyStore`, and real Wi-Fi roaming have not been exercised on device hardware yet.
- **Ed25519 provider (`net.i2p.crypto:eddsa:0.3.0`):** Works on Android API 24+ and JVM 11+, but should be security-reviewed or replaced with a maintained provider before production release.
- **No physical capacity claims:** Capacity register stays empty until Milestone S7 real-device Wi-Fi certification passes.
