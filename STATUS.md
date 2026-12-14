# ExamMaker Android Server Host — STATUS

**Last updated:** Phase 2: Security Hardening — Workstreams P2.1–P2.6 Complete & Verified (246/246 tests passing + `:app:minifyReleaseWithR8` verified)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **awaiting a green GitHub run** (validates both `/api/openapi.yaml` and `/api/teacher-openapi.yaml` and runs `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`).  
**API contracts:**
- Student contract: `/api/openapi.yaml` (`0.3.0-draft`) — synced verbatim and preserved unchanged; all three `x-test-vectors` preserved unchanged.
- Teacher contract: `/api/teacher-openapi.yaml` (`0.2.0-draft`) — preserved unchanged; `0.3.0-draft` was referenced in earlier prompt but not attached (logged in `QUESTIONS.md` #24).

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

## Completed — Phase 1 Reliability Hardening: P1.1 Database Migration Safety

### Database Migration Safety (`:app` persistence & service layer)
- **Implemented:**
  - Added fail-closed inspection exceptions in `ExamHostDatabase.kt`: `DatabaseInspectionException`, `DatabaseCorruptException`, `IncompatibleDatabaseVersionException`, `DatabaseMigrationValidationException` alongside `ActiveExamMigrationBlockedException`.
  - Replaced legacy open-and-ignore behavior in `assertMigrationSafe(...)` with strict fail-closed inspection:
    - Verifies file accessibility and executes `PRAGMA quick_check(1)` before checking schema version.
    - Prohibits version downgrades (`existingVersion > targetVersion`).
    - Catches unversioned database corruption (`version == 0` with existing user tables).
    - Queries `exam_runtime_state.status`; failure to read throws `DatabaseInspectionException` (never assumes safe); active exam (`status == "ACTIVE"`) throws `ActiveExamMigrationBlockedException` leaving database untouched at original version.
  - Implemented pre-migration snapshot preservation (`createPreMigrationBackup`): exact byte-for-byte `.db`, `-wal`, and `-shm` backups created as `.pre_migration_v${fromVersion}.bak` before Room migrations run.
  - Implemented post-migration schema and foreign-key validation (`validateOpenDatabase`): verifies exact schema version match, `quick_check(1) == "ok"`, existence of all 15 managed v4 tables, and zero `PRAGMA foreign_key_check` violations.
  - Gated server startup and UI actions: `ExamServerService.startServerFromUi` halts if `roomStore == null || !current.persistenceReady`; `HostStatusScreen` disables the Start Server button when `errorMessage` is present, `runtimeState == ERROR`, or persistence is not ready.
- **Tested (local Robolectric + Room + SQLite):** `DatabaseMigrationSafetyTest` (**11/11 passed**) covering all 11 required scenarios:
  1. Fresh database installation creates v4 schema with all tables and passes post-open validation.
  2. Migration from v1 to v4 succeeds, creates pre-migration backup, and preserves exam records.
  3. Migration from v2 to v4 succeeds and enables sections and teacher messages.
  4. Migration from v3 to v4 succeeds and creates pre-migration backup.
  5. Migration preserves existing student answers, answer events, submissions, and audit chain.
  6. Database with an ACTIVE exam blocks migration from v1, v2, and v3 and leaves database at original version.
  7. Database with newer schema version than supported throws `IncompatibleDatabaseVersionException`.
  8. Unreadable database fails closed and throws `DatabaseInspectionException`.
  9. Corrupted database file fails closed and throws `DatabaseInspectionException` or `DatabaseCorruptException`.
  10. Database unversioned with existing tables throws `DatabaseInspectionException`.
  11. `HostController.initialize` enters `HostRuntimeState.ERROR` on database failure and `startServerFromUi` refuses start.

---

## Completed — Phase 1 Reliability Hardening: P1.2 Answer Submission & Persistence Reliability

### Answer Submission & Persistence Reliability (`:engine` and `:app`)
- **Implemented:**
  - **Durable WAL Commit Gating:** Ensured answer batch submissions (`POST /v1/answers`) and final exam submissions (`POST /v1/submission`) return HTTP 200 / `ACCEPTED` **only after** synchronous SQLite WAL commit with full disk synchronization (`PRAGMA synchronous = FULL`).
  - **Transaction Rollback Protection:** Verified that if a database error, storage failure, or disk-full condition occurs prior to commit, the entire transaction rolls back completely. Zero ghost answers, zero partial sequence increments, and zero orphaned audit entries are created. The server returns HTTP 500 (`INTERNAL`, `retryable = true`), allowing the student client to safely retry.
  - **Post-Submission Answer Modification Guard (`ExamEngine.kt`):** Submitting new answer events after final exam submission is explicitly blocked with HTTP 409 (`EXAM_ENDED`), protecting cryptographic receipt integrity. Retrying already-committed answer events returns HTTP 200 with `DUPLICATE` without modifying data.
  - **Diagnostic Error Logging (`ExamMakerKtorApp.kt`):** Updated Ktor `StatusPages` `Throwable` handler to log structured error diagnostics (`onStructuredLog`) on unhandled internal errors without leaking student PINs, tokens, or answer payloads.
  - **Serialized Concurrent Submissions:** Confirmed concurrent answer submissions across multiple students and background threads are serialized safely through `writeQueueLock` in `RoomExamStore`, preventing concurrency deadlocks and race conditions.
- **Tested (local Robolectric + Ktor + Room + SQLite):** `AnswerSubmissionPersistenceReliabilityTest` (**11/11 passed**) covering all critical reliability scenarios:
  1. Answer submission is durably committed to SQLite WAL before 200 OK is acknowledged.
  2. Simulated database storage failure before durable write rolls back completely and returns 500 error.
  3. Simulated failure after durable write keeps committed answer and retry returns DUPLICATE with originalStatus ACCEPTED.
  4. Multi-event batch commit is atomic across all events and rolls back completely on storage failure.
  5. Final exam submission is durably persisted with signed receipt and answers hash before acknowledgment.
  6. Final exam submission storage failure rolls back submission and allows retry.
  7. Retrying final exam submission with same idempotency key returns exact same receipt idempotently.
  8. Submitting new answers after exam has been finalized and submitted is rejected with 409 EXAM_ENDED.
  9. Late answer rejection is durably persisted in event log and advances sequence without updating accepted answers.
  10. Concurrent answer submissions are safely serialized with zero lost updates and sequence integrity.
  11. Structured error logging records database failure without leaking sensitive student data or answers.

---

## Completed — Phase 1 Reliability Hardening: P1.3 Idempotency & Duplicate Submission Protection

### Idempotency & Duplicate Submission Protection (`:engine` and `:app`)
- **Implemented:**
  - **Per-Event Idempotent Retries:** Verified that retrying previously processed answer events (`POST /v1/answers`) returns HTTP 200 with `status = DUPLICATE` and `originalStatus` set to its recorded outcome (`ACCEPTED`, `REJECTED`, or `LATE_REJECTED`) without sequence consumption or database changes.
  - **Intra-Batch De-duplication:** Ensured that duplicate occurrences of the same `eventId` within a single batch are handled idempotently: the first is processed, and subsequent occurrences return `DUPLICATE` without throwing constraint violations.
  - **Tamper Protection Against EventId Reuse:** Prevented client tampering where an existing `eventId` is resent with a different question, different sequence, or different payload. The server returns `DUPLICATE` (`originalStatus = ACCEPTED`) and refuses to overwrite the original payload or advance sequence.
  - **Partial Batch Retries:** Resending previously accepted events alongside new uncommitted events returns `DUPLICATE` for the prior events and cleanly commits the new event at its expected sequence.
  - **Final Submission Idempotency:** Submitting final exam (`POST /v1/submission`) multiple times with the same or different `idempotencyKey` returns the exact same `SubmissionResult` and Ed25519 receipt without re-signing or duplicate rows.
  - **Concurrent Submission Protection:** Concurrent final submission requests across separate threads serialize through `writeQueueLock`, all receiving the identical receipt with zero duplicate rows.
  - **Lifecycle & Help Request Idempotency:** Re-submitting lifecycle event batches or creating help requests with the same `requestId` returns the existing record idempotently. Hardened teacher help request resolution so retrying resolve does not emit duplicate audit entries.
  - **Session Conflict Guard:** Duplicate login attempts while an active session exists are blocked with HTTP 409 (`SESSION_EXISTS`), preventing accidental session hijacking.
- **Tested (local Robolectric + Ktor + Room + SQLite):** `IdempotencyAndDuplicateProtectionTest` (**12/12 passed**) covering all critical idempotency scenarios:
  1. Retrying identical answer event returns DUPLICATE with originalStatus ACCEPTED without duplicate rows.
  2. Duplicate events within the same batch are handled idempotently without error.
  3. Retrying terminally rejected answer returns DUPLICATE with originalStatus REJECTED.
  4. Retrying late rejected answer returns DUPLICATE with originalStatus LATE_REJECTED.
  5. Reusing existing eventId with different payload or sequence is treated as DUPLICATE and original is protected.
  6. Resending previously accepted events alongside new event commits only the new event.
  7. Retrying final submission returns exact same receipt without re-signing or duplicate rows.
  8. Concurrent final submissions return identical receipts and do not create duplicate rows.
  9. Lifecycle events batch submission is idempotent against duplicate eventIds.
  10. Help request creation is idempotent for duplicate requestId and open requests.
  11. Resolving already resolved help request is idempotent and does not duplicate audit entries.
  12. Login while active session exists is blocked with 409 SESSION_EXISTS to prevent session hijacking.

---

## Completed — Phase 1 Reliability Hardening: P1.4 Crash Recovery & Examination Continuity

### Crash Recovery & Examination Continuity (`:app` service/persistence & `:engine`)
- **Implemented:**
  - **Fail-Closed Startup & Recovery Gating (`ExamServerService.kt`):**
    - Wired `persistenceReady = report.isHealthy` inside `HostController.initialize` (replacing the hardcoded `true`) so unhealthy post-crash integrity checks always block server start.
    - Added a fail-closed signing key guard on startup: if an exam is recovered in a non-initial state (`ACTIVE`, `PAUSED`, or `ENDED`) and its persisted Ed25519 receipt signing key file is missing, `HostController.initialize` transitions immediately to `HostRuntimeState.ERROR` with an actionable error instead of allowing unsigned or re-keyed receipts.
    - Explicitly wired `teacherMessageRepository = store` and `helpRequestRepository = store` in `HostController`'s `ExamEngine` construction so teacher announcements and student help requests always survive restarts via Room/SQLite WAL.
    - Added `@VisibleForTesting` lifecycle helpers (`resetForTesting`, `setReceiptKeyProviderForTesting`) on `HostController` to enable deterministic crash/reboot verification.
  - **Unclean Shutdown Detection & WAL Recovery:** Confirmed that abrupt process termination leaves `cleanShutdown = 0` in `host_meta`, SQLite WAL automatically rolls back any uncommitted in-flight transactions on reopen, committed answers/sessions/receipts/messages/help requests remain intact, and `RecoveryReport` surfaces both `cleanShutdown = false` and full `PRAGMA integrity_check` + `PRAGMA foreign_key_check` + audit hash-chain status.
  - **Session, Deadline & Audit Continuity:** Verified that student bearer tokens remain authorized post-crash without re-login, elapsed wall-clock downtime is enforced against active deadlines (while paused exams preserve exact remaining time upon resume), pre-crash and post-crash Ed25519 receipts verify with the same restored key, and the SHA-256 audit hash chain continues unbroken across restarts.
- **Tested (local Robolectric + Ktor + Room + SQLite):** `CrashRecoveryContinuityTest` (**13/13 passed**) covering:
  1. Process kill during active exam preserves `ACTIVE` status, detects unclean shutdown (`cleanShutdown = false`), and recovers cleanly via WAL.
  2. Student session tokens remain valid post-crash without re-login and restore `identityConfirmed` and sequence state.
  3. In-flight uncommitted answers are rolled back cleanly by WAL while prior committed answers remain intact and subsequent retries succeed.
  4. Retrying pre-crash committed answers post-crash returns `DUPLICATE` with `originalStatus = ACCEPTED` without duplicate rows.
  5. Deadline continuity enforces elapsed wall-clock time during server downtime (past-deadline student `LATE_REJECTED`, extended student `ACCEPTED`).
  6. Paused exam continuity preserves exact remaining time by accounting for downtime when resumed post-crash.
  7. Cryptographic Ed25519 receipt signing key is restored across crash and verifies both pre-crash and post-crash receipts.
  8. Linear SHA-256 audit hash chain links continuously across crashes and passes full `verifyChain()`.
  9. Teacher live dashboard accurately reconstructs roster progress, open help requests, submission status, and post-crash disconnect/reconnect transitions without exam reset.
  10. Ending an exam post-crash auto-finalizes confirmed unsubmitted students and produces accurate grading reports.
  11. Teacher broadcast messages (monotonic `messageSeq`) and student help requests maintain continuity across crash.
  12. Unclean crash recovery via `HostController.initialize` restores `ACTIVE` status, join code, and `RecoveryReport` (`cleanShutdown = false`, `isHealthy = true`) and unlocks cleanly for the teacher.
  13. Recovering an `ACTIVE` exam with a missing persisted Ed25519 signing key fails closed into `HostRuntimeState.ERROR`.

---

## Completed — Phase 1 Reliability Hardening: P1.5 Audit Log Integrity

### Audit Log Integrity (`:engine` & `:app` persistence/backup)
- **Implemented:**
  - **Shared Structural & Cryptographic Chain Verification (`Repositories.kt`, `InMemoryRepositories.kt`, `RoomExamStore.kt`):**
    - Centralized hash-chain verification into `AuditChainHasher.verifyEntries(entries)` and input validation into `AuditChainHasher.validateAppendInputs(timestampMs, eventType, actorType)`, delegating both `RoomExamStore` and `InMemoryExamStore` to it.
    - Enforces strict contiguous 0-based indexing (catching gaps, duplicates, and head truncation), non-negative timestamps, non-blank `eventType`/`actorType`, well-formed 64-character lowercase SHA-256 hex digests, exact genesis/previous hash linkage, and recomputed SHA-256 entry hash verification.
  - **Durable Security Denial Auditing (`ExamEngine.kt`):**
    - Fixed transaction rollback bugs where `LOGIN_CONFLICT_SESSION_EXISTS` (`ExamEngine.login`) and `ADMIN_PASSWORD_CHANGE_FAILED` (`ExamEngine.changeAdminPassword`) were appended inside `runInTransaction` right before throwing `EngineException`, causing SQLite to roll back the security audit records. Both now commit durably before returning HTTP 409 / 401.
    - Wrapped `STUDENT_TOKEN_REJECTED_ON_ADMIN` audit recording (`ExamEngine.authenticateAdmin`) inside `txRunner.runInTransaction` so unauthorized student attempts on teacher operations are serialized cleanly with all other writes.
  - **Serialized Atomic Append & Wiped-Log Detection (`RoomExamStore.kt`):**
    - Serialized `RoomExamStore.appendAudit` with `writeQueueLock.withLock` + SQLite transaction boundary (reentrant inside outer transactions so failed transactions still roll back audit entries atomically, while direct calls cannot race on `entryIndex`).
    - Hardened `RoomExamStore.runIntegrityAndRecoveryCheck()` to fail closed (`auditChainResult.valid = false`, `isHealthy = false`) if `audit_entries` is empty while recorded exam activity exists (`sessionCount > 0 || answerEventCount > 0 || submissionCount > 0`), catching complete audit-table erasure.
  - **Backup Export & Pre-Write Restore Audit Verification (`ExamBackupService.kt`):**
    - Hardened `exportEncryptedBackup()` to verify the full audit hash chain (and reject wiped audit logs with recorded exam activity) inside the export transaction, failing closed with `BackupCryptoException` rather than exporting a tampered or un-restorable backup.
    - Added pre-write audit chain and wiped-log validation in `restoreEncryptedBackup()` before mutating live storage (in addition to post-write transactional verification).
- **Tested (local Robolectric + Room + SQLite):** `AuditLogIntegrityTest` (**16/16 passed**) covering:
  1. Full exam lifecycle produces a contiguous 0-indexed SHA-256 hash chain from genesis.
  2. Security denial audit events commit durably on login conflict (`409`), failed admin password change (`401`), and student token on admin (`403`).
  3. Tampering `summary` in SQLite breaks `verifyChain()` at the exact tampered index.
  4. Tampering `timestampMs`, `eventType`, `actorType`, or `actorId` breaks `verifyChain()` at the exact index.
  5. Tampering genesis `previousHashHex` or writing malformed hex hashes is detected.
  6. Deleting a middle audit row creates an index discontinuity detected by `verifyChain()`.
  7. Deleting entry 0 (head truncation) is detected by `verifyChain()`.
  8. Wiping all audit rows (`DELETE FROM audit_entries`) while exam activity exists fails `runIntegrityAndRecoveryCheck()`.
  9. `appendAudit` rejects blank `eventType`, blank `actorType`, and negative `timestampMs` on both stores.
  10. Failed transaction before durable commit rolls back the audit entry atomically and keeps the chain valid.
  11. Concurrent multi-threaded mutations produce a strictly ordered, unbroken audit chain.
  12. Audit log never stores student PINs, admin passwords, bearer tokens, or teacher message text.
  13. Student tokens receive `403 FORBIDDEN` on `getAuditEntries` and `verifyAuditChain`, with rejections audited.
  14. `HostController.initialize` fails closed into `HostRuntimeState.ERROR` (`persistenceReady = false`) and `startServerFromUi` refuses start when SQLite audit entries are tampered.
  15. Audit chain survives make-up exam reset intact and continues linking cleanly.
  16. Backup export rejects tampered or wiped audit chains, and backup restore rejects tampered/wiped audit backups before mutating live data.

---

## Completed — Phase 1 Reliability Hardening: P1.6 Backup & Restore Reliability

### Backup & Restore Reliability (`:engine` backup/crypto & `:app` SAF/service layer)
- **Implemented:**
  - **Backup Schema Version Validation (`BackupModels.kt`, `ExamBackupService.kt`):**
    - Added explicit `BackupBundlePayload.CURRENT_SCHEMA_VERSION = 2` and `SUPPORTED_SCHEMA_VERSIONS = 1..2` (supporting backward-compatible v1 backups without messages/help requests while rejecting unknown/future or zero schema versions fail-closed with `BackupCryptoException`).
    - Wrapped `examDefinition?.toDomain()` validation failures (`IllegalArgumentException`) into `BackupCryptoException` so malformed definitions always fail cleanly before mutating storage.
  - **Pre-Write Referential & Domain Consistency Validation (`ExamBackupService.kt`):**
    - Added `validateRestorableConsistency(...)` before touching live storage: verifies unique roster `studentId`s, unique `sessionId`s, valid student/session foreign-key references across `sessions`, `answerEvents`, `acceptedAnswers`, `submissions`, `lifecycleEvents`, and `helpRequests`, non-null `examDefinition` when exam activity exists, and valid/non-empty audit hash chain.
    - Re-checked `examState.status == ExamStatus.ACTIVE` inside `txRunner.runInTransaction` to eliminate TOCTOU races during restore.
  - **Scrubbed-Credential Post-Restore Safety (`CryptoPrimitives.kt`):**
    - Fixed a real production defect in `Pbkdf2HmacSha256PinHasher.verifyPin`: when restoring a backup whose roster entries contain `SCRUBBED_CREDENTIAL_SENTINEL` (`"SCRUBBED_BACKUP_NO_SECRET"`) for `pinSaltHex`/`pinHashHex`, `verifyPin` previously threw an unhandled `IllegalArgumentException` (`HTTP 500`) on `saltHex.hexToBytes()`. It now fails closed cleanly by catching `IllegalArgumentException` on both `expectedHashHex` and `saltHex` and returning `false` (`HTTP 401 INVALID_CREDENTIALS`) until the teacher resets the student's PIN.
  - **Atomic File Writes, Fail-Closed SAF Export & Post-Restore Integrity (`SafBackupManager.kt`):**
    - Added `exportToFileAtomically(targetFile, ...)` writing encrypted bytes to a sibling `.tmp` file, forcing `fos.fd.sync()`, verifying byte count and SHA-256 digest on disk, atomically renaming to `targetFile`, and cleaning up `.tmp` on any error without clobbering any prior backup file.
    - Updated `exportEncryptedBackupToUri` and `writeAutomaticBackupToTree` to encrypt and verify the backup completely in memory **before** opening/truncating SAF URIs or creating SAF documents, with best-effort `DocumentsContract.deleteDocument` orphan cleanup on write failure and complete `recordFailure` recording in `backup_history`.
    - Hardened `restoreFromStream` to execute `roomStore.runIntegrityAndRecoveryCheck()` after WAL checkpoint and fail closed with `BackupCryptoException` if `!postReport.isHealthy`.
    - Recorded failure history in `restoreEncryptedBackupFromUri` whenever `openInputStream` returns `null`.
  - **HostController Restore State Guard & Error Recovery (`ExamServerService.kt`):**
    - Restricted `HostController.restoreBackupFromUri` to allow restore only when `state == HostRuntimeState.STOPPED || state == HostRuntimeState.ERROR` (blocking `RUNNING`, `STARTING`, and `STOPPING`).
    - Synchronized `state = if (report.isHealthy) STOPPED else ERROR`, `persistenceReady = report.isHealthy`, and `errorMessage` after successful restore so a verified backup cleanly recovers a host from `HostRuntimeState.ERROR`.
- **Tested (local Robolectric + Room + SQLite + Engine):** `BackupAndRestoreReliabilityTest` (**14/14 passed**) covering:
  1. Full-fidelity v2 export and clean-install restore preserves all tables, receipts, messages, help requests, and assets.
  2. Restoring schema v1 backup without messages or help requests succeeds cleanly.
  3. Unsupported future or zero backup schema version fails closed without touching live database.
  4. Backups scrub all secrets and restored student PINs and session tokens cannot authenticate (verifying `401 INVALID_CREDENTIALS` instead of `500`).
  5. Empty, truncated, garbage, wrong passphrase, and tampered backup files fail closed and log failure history.
  6. Restore rejects orphaned sessions, orphaned answer events, duplicate roster, and missing exam definition before touching DB.
  7. Restore fails closed with `BackupStateException` while target exam is `ACTIVE` and preserves live answers.
  8. `exportToFileAtomically` writes verified file cleanly and leaves existing file untouched on export failure.
  9. Mid-stream `IOException` during export propagates and records failure in backup history.
  10. Storage failure during restore transaction rolls back completely and preserves pre-existing target data.
  11. Consecutive backup exports generate unique random salts and IVs with identical payload hash.
  12. Grading results report and exported CSV match identically after clean-install restore.
  13. Restored `PAUSED` exam can be resumed, student PIN reset, answers continued, and ended with unbroken audit chain.
  14. `HostController` blocks locked backup actions and recovers from `ERROR` state when healthy backup is restored.

---

## Files Changed / Added (Phase 1: P1.6 Backup & Restore Reliability)

- `engine/src/main/kotlin/com/exammaker/engine/backup/BackupModels.kt` (added `CURRENT_SCHEMA_VERSION = 2` and `SUPPORTED_SCHEMA_VERSIONS = 1..2`)
- `engine/src/main/kotlin/com/exammaker/engine/backup/ExamBackupService.kt` (schema version validation, `validateRestorableConsistency`, wrapped `examDefinition.toDomain()` errors, transactional `ACTIVE` state re-check)
- `engine/src/main/kotlin/com/exammaker/engine/crypto/CryptoPrimitives.kt` (hardened `Pbkdf2HmacSha256PinHasher.verifyPin` to catch non-hex scrubbed salts cleanly instead of throwing `IllegalArgumentException`)
- `app/src/main/java/com/example/host/backup/SafBackupManager.kt` (`exportToFileAtomically` with `fsync` + SHA-256 verification, encrypt-before-open/create SAF safety, orphan cleanup, failure history logging, post-restore integrity check)
- `app/src/main/java/com/example/host/service/ExamServerService.kt` (strict `STOPPED`/`ERROR` restore guard and post-restore `ERROR` recovery state sync in `HostController.restoreBackupFromUri`)
- `app/src/test/java/com/example/host/BackupAndRestoreReliabilityTest.kt` (NEW — 14 comprehensive P1.6 backup & restore reliability tests)
- `handover.md` (Updated with P1.6 architecture, Phase 1 completion status, and 195-test matrix)
- `STATUS.md`

---

## Tests Run (Exact Commands & Observed Results)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :app:minifyReleaseWithR8 --console=plain` | **PASSED** (exit 0) | Release R8 minification, resource shrinking, and ProGuard keep rules (`kotlinx.serialization`, Ktor/Netty reflection, Room, BouncyCastle, `Log` stripping) verified (P2.5). |
| `./gradlew :engine:test :loadtest:test --console=plain` | **PASSED** (91/91 tests, 0 failures, 0 skipped) | `:engine:test`: **90/90 passed** across 14 test classes (including 2 new tests in `SecurityP26DataAuditEngineTest`, 4 in `SecurityP24ApiIntegrityEngineTest`, 3 in `SecurityP23TlsEngineTest`, 5 in `SecurityP22CryptoEngineTest`, and 7 in `SecurityP21AuthEngineTest`).<br>`:loadtest:test`: **1/1 passed** (`LoadTestRunnerTest`). |
| `./gradlew :app:testDebugUnitTest --console=plain` | **PASSED** (155/155 tests, 0 failures, 0 skipped) | `:app:testDebugUnitTest`: **155/155 passed** across 21 test classes (including 4 new tests in `SecurityP26DataAuditHostTest`, 5 in `SecurityP25PlatformHostTest`, 3 in `SecurityP24ApiIntegrityHostTest`, 5 in `SecurityP23TlsNetworkHostTest`, 5 in `SecurityP22CryptoHostTest`, 8 in `SecurityP21AuthHostTest`, plus all Phase 1 reliability suites).<br>**Combined Total: 246/246 passed across 36 test classes (0 failures, 0 errors, 0 skipped).** |
| `./gradlew :engine:test :loadtest:test :app:testDebugUnitTest :app:assembleDebug --console=plain` | **PASSED** (exit 0) | Full local verification of engine tests, load-test unit test, Android Robolectric/unit tests, and debug APK assembly after fixing `ExamBackupService` `CharArray` overloads and CI-deterministic `HostController.setLanIpProviderForTesting` in `SecurityP23TlsNetworkHostTest`. |
| `compile_applet` | **PASSED** | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Awaiting a green GitHub run** | Prior run (`49322584792`) failed in `SecurityP23TlsNetworkHostTest` because the runner's real `eth0` LAN IP overrode the test's simulated IP; fixed via `HostController.setLanIpProviderForTesting` and awaiting push + green re-run. |

---

## Phase 2 Security Audit & Hardening Summary (See `SECURITY_AUDIT.md`)

- **Initial Security Audit:** COMPLETE (`SECURITY_AUDIT.md` — 0 Critical, 8 High, 20 Medium, 5 Low, 4 Informational findings).
- **P2.1 Authentication & Authorization (`SEC-P2.1-01` .. `SEC-P2.1-09`):** COMPLETE & VERIFIED (`SecurityP21AuthEngineTest`: 7/7 passed; `SecurityP21AuthHostTest`: 8/8 passed).
- **P2.2 Password & Key Cryptography (`SEC-P2.2-01` .. `SEC-P2.2-03`):** COMPLETE & VERIFIED (`SecurityP22CryptoEngineTest`: 5/5 passed; `SecurityP22CryptoHostTest`: 5/5 passed).
- **P2.3 TLS, Certificates & Network Security (`SEC-P2.3-01` .. `SEC-P2.3-05`):** COMPLETE & VERIFIED (`SecurityP23TlsEngineTest`: 3/3 passed; `SecurityP23TlsNetworkHostTest`: 5/5 passed).
- **P2.4 API Authorization & Examination Integrity (`SEC-P2.4-01` .. `SEC-P2.4-03`):** COMPLETE & VERIFIED (`SecurityP24ApiIntegrityEngineTest`: 4/4 passed; `SecurityP24ApiIntegrityHostTest`: 3/3 passed).
- **P2.5 Android Platform & Local Device Security (`SEC-P2.5-01` .. `SEC-P2.5-05`):** COMPLETE & VERIFIED (`SecurityP25PlatformHostTest`: 5/5 passed; `:app:minifyReleaseWithR8` passed).
- **P2.6 Data Protection, Audit & Backup Security (`SEC-P2.6-01` .. `SEC-P2.6-04`):** COMPLETE & VERIFIED (`SecurityP26DataAuditEngineTest`: 2/2 passed; `SecurityP26DataAuditHostTest`: 4/4 passed):
  - Removed `cause.message` from Ktor `StatusPages` unhandled exception logs (`ExamMakerKtorApp.kt`).
  - Normalized `\r`, `\n`, and `\u0000` in audit fields on append across `InMemoryExamStore` and `RoomExamStore` (`Repositories.kt`, `InMemoryRepositories.kt`, `RoomExamStore.kt`).
  - Purged cached student review PDFs from `cacheDir/review_pdfs/` immediately on `HostController.lockTeacher()` (`ExamServerService.kt`, `HostViewModel.kt`).
  - Stored in-memory and pending backup passphrases as `CharArray?` wiped in place with `'\u0000'` across `ExamBackupService`, `SafBackupManager`, `HostController`, `HostViewModel`, and `MainActivity` (including restored `ExamBackupService` `CharArray` overloads).
- **CI Test Stabilization (`SecurityP23TlsNetworkHostTest` / `ExamServerService.kt`):** Added `@VisibleForTesting HostController.setLanIpProviderForTesting` so TLS certificate rotation/SAN mismatch tests do not pick up the GitHub Actions runner's host interface IP.
- **P2.7:** Pending owner approval to proceed.

---

## Phase 1 Reliability Hardening Summary

- **P1.1 Database Migration Safety:** COMPLETE & VERIFIED (`DatabaseMigrationSafetyTest`: 11/11 passed)
- **P1.2 Answer Submission & Persistence Reliability:** COMPLETE & VERIFIED (`AnswerSubmissionPersistenceReliabilityTest`: 11/11 passed)
- **P1.3 Idempotency & Duplicate Submission Protection:** COMPLETE & VERIFIED (`IdempotencyAndDuplicateProtectionTest`: 12/12 passed)
- **P1.4 Crash Recovery & Examination Continuity:** COMPLETE & VERIFIED (`CrashRecoveryContinuityTest`: 13/13 passed)
- **P1.5 Audit Log Integrity:** COMPLETE & VERIFIED (`AuditLogIntegrityTest`: 16/16 passed)
- **P1.6 Backup & Restore Reliability:** COMPLETE & VERIFIED (`BackupAndRestoreReliabilityTest`: 14/14 passed)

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
