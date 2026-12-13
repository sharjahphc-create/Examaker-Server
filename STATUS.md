# ExamMaker Android Server Host — STATUS

**Last updated:** Dashboard Grid Milestone (Adaptive 200-Student Tile Grid, Filter Chips, Wiggle/Reduced-Motion Help Indicator, Student Action Bottom Sheet, Targeted Warning Composer, Help Alert Vibration & TalkBack Support)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **awaiting a green GitHub run** (validates both `/api/openapi.yaml` and `/api/teacher-openapi.yaml` and runs `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`).  
**API contracts:**
- Student contract: `/api/openapi.yaml` (`0.3.0-draft`) — synced verbatim and preserved unchanged; all three `x-test-vectors` preserved unchanged.
- Teacher contract: `/api/teacher-openapi.yaml` (`0.2.0-draft`) — preserved unchanged; `0.3.0-draft` was referenced in the Dashboard Grid prompt but was not attached in this session (logged in `QUESTIONS.md` #24).

---

## Baseline (S0–S7 + Downloadable Templates + Tier 1 Prompt A)

- Modules `:app` (Android Ktor Netty TLS 1.2+ host, Room SQLite WAL `v4` persistence, zero-permission SAF encrypted backups & CSV/JSON import/export, `FileProvider` PDF share cache, WakeLock/Wi-Fi lock lifecycle, live readiness probe, 5-tab adaptive Compose UI), `:engine` (pure Kotlin/JVM exam engine, grading/regrade/export, student review builder, RFC 4180 Question CSV parser, readiness & certification evaluators, BouncyCastle lightweight Ed25519, zero Android imports), and `:loadtest` (pure Kotlin/JVM external HTTPS SPKI-pinned load-test CLI).
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed — Implemented & Locally Tested (Dashboard Grid Milestone)

### 1. Pure-JVM Engine (`:engine`)
- **Implemented:**
  - Extended `TeacherStudentRow` (`TeacherModels.kt`) with `helpRequestId: String? = null`, `helpRequestKind: HelpRequestKind? = null`, and `helpRequestedAtMs: Long? = null`.
  - Updated `TeacherDashboardBuilder.buildDashboard` and `ExamEngine.getLiveDashboard` to populate all three help fields from the student's `OPEN` help request, clear them when resolved or when `examStatus == ExamStatus.ENDED`, and preserve strictly stable roster order independent of student status changes.
- **Tested (local JVM):** `DashboardGridEngineTest` (4/4 passed) — verifies help fields populate on open, clear on resolve, clear on `endExam`, student session tokens receive `403 FORBIDDEN` on `getLiveDashboard`, and row order never shifts when students log in, open help requests, disconnect, lock, or submit.

### 2. Adaptive 200-Student Dashboard Grid & State (`:app`)
- **Implemented:**
  - Added immutable state model and pure reducer (`DashboardGridState.kt`): `DashboardStudentFilter` (`ALL`, `NEEDS_HELP`, `NEEDS_REVIEW`, `NOT_SUBMITTED`, `SUBMITTED`, `NOT_LOGGED_IN`), `StudentConnectionDotState`, `HelpAlertMode` (`VIBRATE` / `OFF`, default `VIBRATE`, persisted via `SharedPreferences`), `HelpAlertEvent`, `StudentGridTileModel`, `DashboardFilterCounts`, `DashboardGridReducer` (structural-sharing `mergeTileUpdates` keeping referential identity of unchanged tiles for smooth 200-tile updates without flicker), and `HelpAlertVibrator` (short vibration using install-time `VIBRATE` permission, no sound).
  - Updated `HostViewModel.kt`, `HostAppShell.kt`, `MainActivity.kt`, and `TeacherDashboardScreen.kt` to reuse the existing dashboard refresh loop, detect newly arrived help requests, show snackbar `"<name> needs help"`, trigger short vibration when enabled, and announce via a `LiveRegionMode.Polite` node for TalkBack.
  - Replaced the student list in `TeacherDashboardScreen.kt` with a `LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 104.dp))` keyed by `studentId` (`contentType = "student_tile"`), keeping the plain status line, section selector, and 6 filter chips (with live counts for **Needs help** and **Needs review**).
  - Built `StudentGridTile` (`DashboardStudentGrid.kt`): max 2-line student name, monospace student ID, connection status dot + matching text label (not color-only), `"Answered x / y"` + thin progress bar, top-start checkmark ONLY when `submittedAtMs != null && !serverFinalized`, top-start clock icon when `serverFinalized == true` (never checkmark), and top-end raised hand + wiggling bell (`+/-15°` for ~0.6s then ~1.4s rest, running only while open and visible, falling back to a static bell when `ANIMATOR_DURATION_SCALE == 0f`) with an explicit error border and `"asking for help"` content description.
  - Added merged TalkBack semantics per tile (e.g., `"Sara Ahmed, submitted, asking for help"`), large-text safe minimum heights, RTL-aware layout (`Alignment.CenterStart`, start/end arrangement), and zero hard-coded user strings (`strings.xml`).
- **Tested (local Robolectric + Compose):** `DashboardGridHostTest` (8/8 passed) and `TeacherUiTest` (4/4 passed) — verifies all 6 filters + section filter, submitted checkmark vs server-finalized clock exclusivity, 200-student incremental update preserving stable keys/order and exact object references (`===`) on all 199 unchanged tiles, `HelpAlertPreferences` persistence, TalkBack semantics (`"Sara Ahmed, submitted, asking for help"`), test tags (`tile_checkmark_*`, `tile_clock_*`, `tile_help_indicator_*`, `tile_help_hand_*`, `tile_help_bell_animated_*`), and static bell (`tile_help_bell_static_*`) under reduced motion.

### 3. Student Action Bottom Sheet & Preset Warning Composer (`:app`)
- **Implemented:**
  - Built `StudentActionBottomSheet` and `TargetedStudentMessageDialog` (`StudentActionBottomSheet.kt`): displays status details, answered count, extra time, and open help request kind, with actions: **Send warning** (opens composer preset to `target = STUDENT`, `severity = WARNING`, quick phrases from `strings.xml` including `"Please focus on your own screen"` and `"Please return to the exam"`), **Send message** (`INFO`), **Resolve help request** (shown only when open), **Extend +5m / +15m**, **Unlock**, **Clear Not Me**, **Approve Replacement**, **Reset PIN**, and **Review answers** (shown only when submitted, opening the Review tab for that student).
  - Added explicit confirmation dialogs before **Unlock**, **Clear Not Me**, and **Reset PIN**.
- **Tested (local Robolectric + Compose + Ktor):** `DashboardGridHostTest` verifies confirmation gating before Unlock, conditional visibility of **Resolve help request** and **Review answers**, and end-to-end `"Send warning"` flow producing a real `POST /v1/teacher/messages` call with `target.type = STUDENT`, `target.studentId = "S1"`, `severity = WARNING`, student receipt via `GET /v1/messages`, and zero message text in audit logs.

---

## Not Completed / Real-Device Checks & Planned Items

### Requires Real-Device Verification (Not Verifiable in JVM / Robolectric)
- **200-tile grid performance & scrolling:** Smooth fling/scroll frame timing and memory profile with 200 populated tiles on a real budget Android device.
- **Wiggle animation visual & lifecycle check:** Confirm smooth `+/-15°` wiggle (~0.6s wiggle + ~1.4s rest), automatic stop when scrolled off-screen or resolved, and static bell when Android Developer Options -> Animator duration scale is set to `Off (0x)`.
- **Vibration feedback:** Confirm short haptic pulse on newly arrived help requests when **Help alerts: Vibrate** is selected, and silence/no vibration when toggled to **Help alerts: Off**.
- **TalkBack screen reader:** Confirm tile readout (e.g., `"Sara Ahmed, submitted, asking for help"`), polite live-region announcement when a new help request arrives, and bottom-sheet focus traversal.
- **Large text & RTL layout:** Confirm tile legibility and zero clipping at 200% system font scale and under an RTL locale (e.g., Arabic).
- **Previously flagged device checks:** Native Android `PdfDocument` visual rendering & Arabic shaping, `FileProvider` Share Sheet, interactive SAF pickers, and S7 physical multi-device Wi-Fi capacity certification (Scenarios 1–11).

### Contract & CI Items Pending
- **`api/teacher-openapi.yaml` (`0.3.0-draft`):** Not attached in this session; repository still holds `0.2.0-draft` untouched (see `QUESTIONS.md` #24). Attach `0.3.0-draft` to sync verbatim.
- **GitHub Actions CI (`/.github/workflows/build.yml`):** **Awaiting a green GitHub run** reported by the owner.

### Planned Next
- Sync attached `api/teacher-openapi.yaml` (`0.3.0-draft`) verbatim when provided.
- Implement **Tier 1 Prompt B (Student Client)** in the separate student app repository.
- Execute real-device checks above and S7 physical-device Wi-Fi certification runs (`10/30/60/100/200`).

---

## Files Changed / Added (Dashboard Grid Milestone)

- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/teacher/TeacherDashboardBuilder.kt`
- `engine/src/main/kotlin/com/exammaker/engine/ExamEngine.kt`
- `engine/src/test/kotlin/com/exammaker/engine/DashboardGridEngineTest.kt` (NEW)
- `app/src/main/AndroidManifest.xml` (added install-time `android.permission.VIBRATE`)
- `app/src/main/res/values/strings.xml`
- `app/src/main/java/com/example/host/ui/DashboardGridState.kt` (NEW)
- `app/src/main/java/com/example/host/ui/DashboardStudentGrid.kt` (NEW)
- `app/src/main/java/com/example/host/ui/StudentActionBottomSheet.kt` (NEW)
- `app/src/main/java/com/example/host/ui/TeacherDashboardScreen.kt`
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`
- `app/src/main/java/com/example/host/ui/HostAppShell.kt`
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/test/java/com/example/host/DashboardGridHostTest.kt` (NEW)
- `app/src/test/java/com/example/host/TeacherUiTest.kt`
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Exact Commands & Observed Results)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :loadtest:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --max-workers=2 --console=plain` | **PASSED** (`1m 24s`, 56/56 tasks) | `:engine:test`: **69/69 passed** (`DashboardGridEngineTest`: 4; `Tier1FeaturesTest`: 5; `TeacherFeaturesTest`: 11; `CertificationSuiteTest`: 8; `ContractTestVectorsTest`: 3; `HostReadinessEvaluatorTest`: 7; `BackupCodecTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:loadtest:test`: **1/1 passed** (`LoadTestRunnerTest`).<br>`:app:testDebugUnitTest`: **48/48 passed** (`DashboardGridHostTest`: 8; `Tier1HostTest`: 6; `TeacherUiTest`: 4; `DeviceCertificationTest`: 3; `ExamMakerKtorRoutesTest`: 9; `RoomPersistenceAndBackupTest`: 8; `PowerAndReadinessTest`: 4; `ExampleRobolectricTest`: 5; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | **PASSED** (verified immediately after `STATUS.md` update) | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Awaiting a green GitHub run** | Workflow prepared; CI is verified only by a green GitHub Actions run reported by the owner. |

---

## Device and Capacity Register

| Device model | Android version | Network setup | Validated capacity | Notes |
|---|---|---|---|---|
| *(not tested)* | — | — | — | No physical multi-device Wi-Fi acceptance tests have been run on real Android hardware yet. Run `:loadtest:run` over classroom Wi-Fi and update this table only with passing physical-device evidence. |

---

## Known Issues & Security Notes

- **Missing `api/teacher-openapi.yaml` (`0.3.0-draft`):** Not attached in this session; existing `0.2.0-draft` file was kept untouched (see `QUESTIONS.md` #24, plus earlier schema-placement note #20).
- **Zero secret leaks enforced:** Message text, PINs, session tokens, password hashes, and private keys are never logged or exposed in audit logs, exports, or backups.
- **No new dependencies or secrets added:** Uses existing Compose Material 3, Android `Vibrator`/`VibratorManager` (install-time `VIBRATE` permission only), and existing Ktor/Room stack.

---

## Decisions Made

- Used a single `LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 104.dp))` with `GridItemSpan(maxLineSpan)` for header/control/secondary sections and stable `studentId` keys for student tiles, avoiding nested scrolling while keeping smooth recycling for 200+ tiles.
- Added structural-sharing tile merging (`DashboardGridReducer.mergeTileUpdates`) so unchanged tiles preserve referential identity across dashboard refresh ticks and skip unnecessary recompositions.
- Scoped the bell wiggle `LaunchedEffect` directly inside the composed `HelpHandAndBellIndicator` composable so animation runs strictly while the request is open and the tile is visible on screen, and immediately switches to a static bell when `Settings.Global.ANIMATOR_DURATION_SCALE == 0f`.
- Gated **Unlock**, **Clear Not Me**, and **Reset PIN** actions inside the student bottom sheet behind confirmation dialogs, and left `api/teacher-openapi.yaml` untouched until `0.3.0-draft` is attached.

---

## Next Steps

1. Attach `api/teacher-openapi.yaml` (`0.3.0-draft`) so it can replace `/api/teacher-openapi.yaml` verbatim.
2. Push to GitHub and verify `.github/workflows/build.yml` turns green (**awaiting a green GitHub run**).
3. Install the debug APK on a real Android phone to run the real-device checks listed above (200-tile grid scrolling, wiggle animation & reduced motion, vibration toggle, TalkBack live region/tile readout, large text, RTL, PDF rendering, and SAF pickers).
4. Execute S7 physical-device Wi-Fi certification runs (`10/30/60/100/200`) before recording capacities in the register.
