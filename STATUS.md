# ExamMaker Android Server Host — STATUS

**Last updated:** Tier 1 Feature Milestone — Prompt A (Server: Student Review & PDF Reports, Teacher Broadcast Messages, Student Help Requests, Question CSV Import)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (validates both `/api/openapi.yaml` and `/api/teacher-openapi.yaml` and runs `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`).  
**API contracts:**
- Student contract: `/api/openapi.yaml` (`0.3.0-draft`) — synced verbatim from attached contract and preserved unchanged; all three `x-test-vectors` preserved unchanged.
- Teacher contract: `/api/teacher-openapi.yaml` (`0.2.0-draft`) — synced verbatim from attached contract and preserved unchanged (see `QUESTIONS.md` #20).

---

## Baseline (S0–S7 + Downloadable Templates)

- Modules `:app` (Android Ktor Netty TLS 1.2+ host, Room SQLite WAL `v4` persistence, zero-permission SAF encrypted backups & CSV/JSON import/export, `FileProvider` PDF share cache, WakeLock/Wi-Fi lock lifecycle, live readiness probe, 5-tab adaptive Compose UI), `:engine` (pure Kotlin/JVM exam engine, grading/regrade/export, student review builder, RFC 4180 Question CSV parser, readiness & certification evaluators, BouncyCastle lightweight Ed25519, zero Android imports), and `:loadtest` (pure Kotlin/JVM external HTTPS SPKI-pinned load-test CLI).
- Netty native transport probing (`io.netty.transport.noNative=true`) configured before initialization so Android ART uses standard Java NIO sockets cleanly.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Tier 1 (Prompt A — Server)

### 1. Student Answer Review & PDF Reports
- **Pure-JVM Engine (`:engine` — `StudentReviewBuilder.kt`, `TeacherModels.kt`, `ExamEngine.kt`):**
  - Implemented `ExamEngine.getStudentReview(adminToken, studentId, includeCorrectAnswers = false, includeScore = false)` with both flags defaulting to `false` and controlling their fields independently.
  - Rejects student tokens with `403 FORBIDDEN`, missing/unsubmitted students with `404 NOT_FOUND`, returns short answers verbatim (including Arabic/RTL text), preserves `receiptId` and `answersSha256Hex`, and never exposes PINs, tokens, salts, or private keys.
  - Built layout-neutral `ReviewDocument` / `ReviewDocumentBuilder` pagination model + `ReviewPdfRenderer` interface.
- **Android Built-In PDF Renderer & Export Manager (`:app` — `AndroidPdfReviewRenderer.kt`, `ReviewExportManager.kt`, `file_paths.xml`, `AndroidManifest.xml`):**
  - Renders A4 PDFs using Android's built-in `android.graphics.pdf.PdfDocument` + `StaticLayout` (`TextDirectionHeuristics.FIRSTSTRONG_LTR` for RTL/Arabic), multi-page pagination without clipping, and privacy footer on every page (zero third-party PDF libraries).
  - Writes shareable PDFs strictly to `cacheDir/review_pdfs/` exposed via `FileProvider` (`FLAG_GRANT_READ_URI_PERMISSION`, zero storage permissions), with automatic cleanup on share return, screen leave, and app startup.
  - Streams **Export Section (.zip)** directly to an Android SAF `OutputStream` (`CreateDocument("application/zip")`) with progress reporting and a clear skipped-student count for unsubmitted students.
- **Ktor Teacher Routes (`ExamMakerKtorApp.kt`):**
  - Wired `GET /v1/teacher/students/{studentId}/review` and `GET /v1/teacher/students/{studentId}/review.pdf` (admin-only, `Content-Type: application/pdf`, `Content-Disposition: attachment`, `Cache-Control: no-store`).
- **Teacher UI (`TeacherReviewScreen.kt`, `HostAppShell.kt`, `HostViewModel.kt`, `MainActivity.kt`):**
  - Added 5th **Review** tab (`Section -> Student -> Review`) with both **Include correct answers** and **Include score** switches OFF by default, **Create PDF**, **Share** (gated behind a personal-data confirmation dialog), and **Export Section (.zip)**.

### 2. Teacher Broadcast Messages
- **Pure-JVM Engine (`:engine` — `ExamEngine.kt`, `DomainModels.kt`, `ContractModels.kt`, `LiveModels.kt`, `TeacherModels.kt`):**
  - Implemented `sendTeacherMessage` (`POST /v1/teacher/messages`) enforcing 1–280 characters plain text, ISO control character stripping (preserving HTML characters literally), `INFO|WARNING`, `ALL|SECTION|STUDENT` targeting, 1 message / 5s rate limit (`429 RATE_LIMITED`), `ACTIVE|PAUSED` exam-status guard (`409 EXAM_NOT_ACTIVE`/`EXAM_ENDED`), hash-chained audit entry logging metadata only (**never** message text), and live push over WSS `/v1/live` (`teacher.message` event).
  - Implemented `getStudentMessages(bearerToken, after)` (`GET /v1/messages?after=N`) returning up to 50 visible messages, `latestMessageSeq`, and `hasMore`, and extended `HeartbeatResponse` with `latestMessageSeq`.
- **Teacher UI (`TeacherMessagesAndHelpSection.kt`, `TeacherDashboardScreen.kt`):**
  - Added broadcast composer with character counter (`0/280`), severity toggle, `All / Section / Student` target picker, 4 quick phrases from `strings.xml`, and `"Sent to N students"` status feedback.

### 3. Student Help Requests
- **Pure-JVM Engine (`:engine` — `ExamEngine.kt`, `DomainModels.kt`, `ContractModels.kt`, `TeacherModels.kt`, `TeacherDashboardBuilder.kt`):**
  - Implemented `createHelpRequest` (`POST /v1/help-request`) with `requestId` idempotency, max 1 `OPEN` request per student (returning existing open request), 1 request / 30s rate limit (`429 RATE_LIMITED`), `TeacherAlert(HELP_REQUEST)`, and hash-chained audit logging.
  - Implemented `getLatestHelpRequest` (`GET /v1/help-request`, `404` if none), `listHelpRequests` (`GET /v1/teacher/help-requests?status=OPEN|RESOLVED|ALL`, oldest first), `resolveHelpRequest` (`POST /v1/teacher/help-requests/{requestId}/resolve`), `HeartbeatResponse.helpRequestOpen`, `LiveDashboardSummary.openHelpRequestCount`, and automatic resolution of open requests when `endExam` runs.
- **Teacher UI (`TeacherMessagesAndHelpSection.kt`, `HostAppShell.kt`):**
  - Added open help-request badge on the Dashboard tab and oldest-first open help requests card with one-tap **Resolve**.

### 4. Question CSV Import
- **Pure-JVM Engine (`:engine` — `QuestionCsvParser.kt`, `ExamEngine.kt`):**
  - Built strict RFC 4180 parser matching `x-question-csv-format`: UTF-8 BOM stripping, `,` or `;` delimiter auto-detection, embedded commas/newlines, literal `=+-@` preservation, 500-row cap, all-or-nothing validation with exact 1-based row/column errors, `dryRun` preview mode, `409` rejection after exam start, server-assigned `opt_1..opt_6`, and zero logging of file contents.
  - Added `GET /v1/teacher/exam/questions/template` and `POST /v1/teacher/exam/questions/import`.
- **Teacher UI (`TeacherMessagesAndHelpSection.kt`, `TeacherDashboardScreen.kt`, `MainActivity.kt`):**
  - Added **Download Question CSV Template** and **Import Question CSV** (SAF picker -> dry-run preview modal -> **Confirm Import** enabled only when `errors` is empty, disabled once exam starts).

### 5. Room v4 Persistence & Encrypted Backups
- **Room Schema `v3 -> v4` (`ExamHostEntities.kt`, `ExamHostDao.kt`, `ExamHostDatabase.kt`, `RoomExamStore.kt`):**
  - Added `teacher_messages` and `help_requests` tables via real `MIGRATION_3_4` with zero destructive fallback while preserving `assertMigrationSafe` blocking migrations during an `ACTIVE` exam.
- **Encrypted Backups (`BackupModels.kt`, `ExamBackupService.kt`):**
  - Extended `exammaker-backup-v1` payloads to back up and restore `teacherMessages` and `helpRequests` alongside existing exam data with zero secrets.

---

## Not Completed / Requires Real Hardware & GitHub Run

- **Native Android PDF visual rendering & Arabic shaping:** `android.graphics.pdf.PdfDocument` uses native Android Skia (unavailable in Robolectric JVM). Real-device testing is required to visually open generated PDFs in a PDF viewer, confirm Arabic/RTL glyph shaping and pagination, test the Android Share Sheet via `FileProvider`, and test interactive SAF pickers (Question CSV import, Template download, Section ZIP export).
- **Physical multi-device certification (S7 Field Execution, Scenarios 1–11):** Multi-hour foreground service survival, WakeLock/Wi-Fi lock behavior with screen locked, OEM battery killers, Battery Saver socket throttling, thermal load while charging, physical flash write latency under `PRAGMA synchronous = FULL`, hardware `AndroidKeyStore`, and tiered external Wi-Fi runs (`10/30/60/100/200`) have **not been executed on physical Android devices**. `DeviceCapacityRegister.certifiedEntries` remains intentionally empty (`0` certified devices).
- **GitHub Actions CI (`/.github/workflows/build.yml`):** Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Files Changed / Added in Tier 1

- `api/teacher-openapi.yaml` (synced verbatim to attached `0.2.0-draft`, untouched thereafter)
- `engine/src/main/kotlin/com/exammaker/engine/model/DomainModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/model/ContractModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/model/LiveModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/teacher/StudentReviewBuilder.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/QuestionCsvParser.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherDashboardBuilder.kt`
- `engine/src/main/kotlin/com/exammaker/engine/storage/Repositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/storage/InMemoryRepositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/backup/BackupModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/backup/ExamBackupService.kt`
- `engine/src/main/kotlin/com/exammaker/engine/ExamEngine.kt`
- `engine/src/test/kotlin/com/exammaker/engine/Tier1FeaturesTest.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/ExamHostEntities.kt`
- `app/src/main/java/com/example/host/persistence/ExamHostDao.kt`
- `app/src/main/java/com/example/host/persistence/ExamHostDatabase.kt`
- `app/src/main/java/com/example/host/persistence/RoomExamStore.kt`
- `app/src/main/java/com/example/host/server/LiveWebSocketHub.kt`
- `app/src/main/java/com/example/host/server/ExamMakerKtorApp.kt`
- `app/src/main/java/com/example/host/server/ExamHttpServer.kt`
- `app/src/main/java/com/example/host/review/AndroidPdfReviewRenderer.kt` (NEW)
- `app/src/main/java/com/example/host/review/ReviewExportManager.kt` (NEW)
- `app/src/main/java/com/example/host/service/ExamServerService.kt`
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`
- `app/src/main/java/com/example/host/ui/TeacherMessagesAndHelpSection.kt` (NEW)
- `app/src/main/java/com/example/host/ui/TeacherReviewScreen.kt` (NEW)
- `app/src/main/java/com/example/host/ui/TeacherDashboardScreen.kt`
- `app/src/main/java/com/example/host/ui/HostAppShell.kt`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/res/xml/file_paths.xml` (NEW)
- `app/src/main/AndroidManifest.xml`
- `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/host/Tier1HostTest.kt` (NEW)
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Latest Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :loadtest:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --max-workers=2 --console=plain` | PASSED (`1m 19s`, 56 tasks executed) | `:engine:test`: **65/65 passed** (`Tier1FeaturesTest`: 5; `TeacherFeaturesTest`: 11; `CertificationSuiteTest`: 8; `ContractTestVectorsTest`: 3; `HostReadinessEvaluatorTest`: 7; `BackupCodecTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:loadtest:test`: **1/1 passed** (`LoadTestRunnerTest`).<br>`:app:testDebugUnitTest`: **40/40 passed** (`Tier1HostTest`: 6 — Room `MIGRATION_3_4` + `ACTIVE` guard, `AndroidPdfReviewRenderer` `StaticLayout` A4 pagination/Arabic/cache cleanup/Section ZIP skip, Ktor Tier 1 auth & PDF headers, Review switches OFF + share confirmation dialog, Dashboard broadcast quick phrase + help resolve + Question CSV preview Confirm guard; `TeacherUiTest`: 4; `DeviceCertificationTest`: 3; `ExamMakerKtorRoutesTest`: 9; `RoomPersistenceAndBackupTest`: 8; `PowerAndReadinessTest`: 4; `ExampleRobolectricTest`: 5; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run. |

---

## Device and Capacity Register

| Device model | Android version | Network setup | Validated capacity | Notes |
|---|---|---|---|---|
| *(not tested)* | — | — | — | No physical multi-device Wi-Fi acceptance tests have been run on real Android hardware yet. Run `:loadtest:run` over classroom Wi-Fi and update this table only with passing physical-device evidence. |

---

## Known Issues & Security Notes

- **Zero secret leaks enforced:** PINs, session tokens, password hashes, private keys, message bodies (in audit logs), and Question CSV contents (in logs) are never logged or embedded in PDFs, ZIPs, CSVs, or backups.
- **No extra permissions added:** `FileProvider` shares PDFs from `cacheDir/review_pdfs/` with `FLAG_GRANT_READ_URI_PERMISSION`, and CSV/ZIP import/export uses zero-permission Android SAF.
- **Contract alignment:** `/api/openapi.yaml` (`0.3.0-draft`) is synced verbatim and verified against all student endpoints, heartbeat fields (`latestMessageSeq`, `helpRequestOpen`), and WSS `teacher.message` events; see `QUESTIONS.md` #20 for one remaining schema-placement note in `api/teacher-openapi.yaml` (`0.2.0-draft`).
- **Physical device verification pending:** Real `PdfDocument` rendering/Arabic visual layout, Share Sheet, SAF pickers, and S7 multi-device Wi-Fi certification require physical Android hardware.

---

## Decisions Made

- Kept both review flags (`includeCorrectAnswers`, `includeScore`) strictly `false` by default in engine, Ktor routes, ViewModel, and Compose UI, and gated PDF sharing behind an explicit personal-data confirmation dialog with automatic cache cleanup.
- Used Android built-in `PdfDocument` + `StaticLayout` (`FIRSTSTRONG_LTR`) with zero third-party PDF dependencies.
- Added Room `MIGRATION_3_4` (`teacher_messages`, `help_requests`) with zero destructive fallback and active-exam migration blocking.
- Preserved `api/openapi.yaml` (`0.3.0-draft`) and `api/teacher-openapi.yaml` (`0.2.0-draft`) untouched after syncing verbatim from the attached contracts.

---

## Next Steps

1. Push to GitHub and verify `.github/workflows/build.yml` turns green (including `openapi-spec-validator` on both specs and APK artifact upload).
2. Install the debug APK on a real Android phone to visually check generated PDFs (including Arabic text and multi-page answers), PDF sharing via Share Sheet, Question CSV SAF import preview, and Section ZIP SAF export.
3. Implement **Tier 1 Prompt B (Student Client)** in the student app repository.
4. Execute S7 physical-device Wi-Fi certification runs (`10/30/60/100/200`) before recording capacities in the register.

---

## Required Client Changes (Tier 1 — Student App)

- Poll `GET /v1/messages?after=<lastSeenMessageSeq>` on startup, reconnect, or whenever `HeartbeatResponse.latestMessageSeq > lastSeenMessageSeq`, and listen for `teacher.message` events on WSS `/v1/live` (deduplicating by `messageSeq`, rendering `text` strictly as plain text with `INFO`/`WARNING` styling).
- Add "Raise Hand / Need Help" UI calling `POST /v1/help-request` (`requestId`, `kind`: `NEED_HELP` | `TECHNICAL_PROBLEM`) with idempotent retry and `GET /v1/help-request` / `HeartbeatResponse.helpRequestOpen` indicator showing open/resolved status.
