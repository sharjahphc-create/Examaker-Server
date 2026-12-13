# ExamMaker Android Server Host — Questions & Open Decisions

This file records repository gaps, decided choices, and open items across Milestones S0–S2 and the Fix & Hardening milestone. Nothing here is guessed silently.

---

## 1. Repository / Workspace Items

1. **Existing student client and Git history not present in workspace**
   - This AI Studio workspace began from an Android `:app` template rather than a git clone containing the existing student client.
   - Attached reference files in `public/assets/aistudio/` (`handover_android_server_12ec571c.md`, `handover_android_5e0fa4f9.md`, `openapi_7ea9c8ed.yaml`, `DECISIONS_a06798de.md`) were used as design inputs, and `/api/openapi.yaml` (`0.2.0-draft`) was created as the working copy of the student contract.
   - **Action needed:** Keep the student client and server host as separate apps/modules when integrating in the GitHub repository (do not add `INTERNET` or Ktor dependencies to the student client), and apply the contract `0.2.0-draft` client updates listed in `STATUS.md`.

2. **Missing `handover.md` (main shared handover)**
   - Referenced by `handover_android_server.md` and `DECISIONS.md`, not attached in this workspace. Please attach before Milestone S3 so shared rules in Sections 6, 8, 9, and 14 can be cross-checked directly.

3. **Separate Gradle module `:engine` — Decided**
   - Implemented as a pure Kotlin/JVM Gradle module (`:engine`) with zero Android imports.

---

## 2. Contract & Engine Decisions (`0.2.0-draft` + Fix & Hardening)

4. **Late-answer rule (`LATE_REJECTED`) — Decided (`0.2.0-draft` / Fix 1)**
   - **Decided:** Default remains strict rejection after `studentDeadlineMs` via `LateAnswerPolicy` (`RejectAfterDeadlinePolicy` returning `AnswerAckStatus.LATE_REJECTED`).
   - Terminal rejections at the expected sequence (including `LATE_REJECTED`, unknown question, and invalid answer payload) now record the outcome in the event log, advance `lastAcceptedSequence`, and never update `acceptedAnswers`, preventing sequence stalls.
   - `api/openapi.yaml` (`0.2.0-draft`) documents that clients must **stop retrying** `ACCEPTED`, `REJECTED`, `LATE_REJECTED`, and `DUPLICATE`, and resend only after `SEQUENCE_GAP` from `expectedSequence`.

5. **Sequence rules, metadata bugs, and duplicate outcomes — Decided (`0.2.0-draft` / Fix 1)**
   - **Decided:** Events with invalid metadata (blank `eventId`, `sequenceNumber < 1`, `schemaVersion < 1`) or `examId`/`sessionId` mismatches are client bugs and return `REJECTED` without consuming a sequence number.
   - Previously processed `eventId`s return `status = DUPLICATE` with `originalStatus` set to the stored outcome (`ACCEPTED`, `REJECTED`, or `LATE_REJECTED`).
   - Stale unknown events (`sequenceNumber < expectedSequence`) and invalid in-sequence payloads consume sequence cleanly if sequence matches or reject without altering accepted answers.

6. **Wrong token type & lockout / login hardening — Decided (`0.2.0-draft` / Fix 5)**
   - **Decided:** Wrong token type (student token on admin functions, or admin token on student routes) returns HTTP `403` with `ErrorCode.FORBIDDEN` (added to `api/openapi.yaml` `0.2.0-draft`) instead of `INVALID_CREDENTIALS`.
   - `ACCOUNT_LOCKED` remains HTTP `401` (`retryAfterMs` when time-locked, `retryable = false` when locked via `"Not me"`).
   - Login hardening: constant-time `joinCode` comparison, dummy PBKDF2 verification on unknown `studentId` or wrong `joinCode` (equalizing failure timing), per-client failed-login limiter (`maxFailedLoginsPerClientPerMinute = 10`, across all student IDs), and per-student lockout (`5` failures -> `5` min lockout) raising a `TeacherAlert` naming both `studentId` and remote client address.

7. **End-of-exam finalization (`endExam`) — Decided (Fix 2)**
   - **Decided:** `endExam` finalizes **only** students whose session has `identityConfirmed = true` and no submission yet (`serverFinalized = true`).
   - Absent students (never logged in) and unconfirmed students (`identityConfirmed = false`) receive NO submission (`GET /v1/submission` returns `NOT_SUBMITTED`; `POST /v1/submission` returns `409 EXAM_ENDED`).
   - Added admin-only `getRosterStatuses(adminToken)` returning `NOT_LOGGED_IN`, `LOGGED_IN`, `SUBMITTED`, or `SERVER_FINALIZED`. Student tokens are rejected with `403 FORBIDDEN`.

8. **Request & security limits — Decided defaults (`0.2.0-draft` / Fix 4 & Fix 5)**
   - **Decided:** `POST /v1/answers` enforces `8192` bytes (8 KB) and all other JSON POST routes (`/v1/login`, `/v1/heartbeat`, `/v1/submission`, `/v1/lifecycle-events`) enforce `4096` bytes (4 KB) **before** reading/buffering the stream (checking `Content-Length` upfront and aborting chunked streams at `limit + 1` bytes with `413 PAYLOAD_TOO_LARGE`).
   - Other defaults in `EngineSecurityConfig`: `50` events/batch, `5,000` chars `SHORT_ANSWER`, `5` failed logins -> `5` min lockout, `10` failed logins/min per client IP, `30 s` heartbeat threshold. Tune before S7 if needed.

9. **Ed25519 library & Android API 24 compatibility — Decided & Upgraded (Milestone S7)**
   - **Decided:** Replaced unmaintained `net.i2p.crypto:eddsa:0.3.0` with actively maintained **BouncyCastle lightweight Ed25519** (`org.bouncycastle:bcprov-jdk18on:1.78.1`, `Ed25519Signer` / `Ed25519PrivateKeyParameters` / `Ed25519PublicKeyParameters`) in `:engine`.
   - Uses lightweight classes directly without registering a global JCA provider so it never conflicts with Android's built-in provider and works identically on JVM 11+ and Android API 24+. All three `api/openapi.yaml` `x-test-vectors` (including the exact Ed25519 receipt signature) pass bit-for-bit.
   - `Pbkdf2HmacSha256PinHasher` continues using `javax.crypto.Mac("HmacSHA256")` (API 1+ / JVM 11+).

10. **PBKDF2 iteration count — Decided baseline (`20,000`), benchmark on real devices in S7**
    - Measured on container JVM (`20,000` iterations): `1,268.84 ms` for 200 logins (`6.34 ms/login`). Keep `20,000` until benchmarked on target budget Android host hardware in Milestone S7.

11. **Ktor Netty & TLS (`1.2+` / WSS `/v1/live`) — Decided (Milestone S3)**
    - **Decided:** Switched `ExamHttpServer` from Ktor `CIO` (`3.1.2`, which lacks JVM HTTPS server support) to Ktor `Netty` (`ktor-server-netty:3.1.2`) with `ktor-server-websockets:3.1.2`, direct `NettyApplicationEngine` instantiation (avoiding `WatchService` leak), `enableHttp2 = false` (HTTP/1.1 + WebSockets over TLS on Android API 24+ without ALPN agents), `TLSv1.2`/`TLSv1.3` only, and default HTTPS port `8443`.
    - Verified via JVM integration test (`ExamMakerKtorRoutesTest`) with OkHttp `CertificatePinner` SPKI SHA-256 pinning and `WSS /v1/live`.

12. **Foreground service type (`specialUse`) — Decided**
    - **Decided:** Keep `android:foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` for multi-hour exams. Confirm Play Console justification vs direct/MDM distribution before publishing.

13. **Build plugins, toolchain, and `metadata.json` — Decided**
    - **Unused Gradle plugins removed:** Removed `secrets` and `google-services` plugins from `build.gradle.kts` and `app/build.gradle.kts`; verified `compile_applet`, unit tests, and `:app:assembleDebug` succeed. (Kept `signingConfigs` in `app/build.gradle.kts` untouched as required by AI Studio.)
    - **Platform metadata (`metadata.json`):** Kept `"majorCapabilities": ["MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API"]` in `metadata.json` because AI Studio's environment constraints explicitly forbid removing that platform metadata field; the app itself has zero Gemini/Firebase code, plugins, or dependencies.
    - **Java toolchain / CI choice:** Kept `:engine` on `jvmToolchain(11)` while running `.github/workflows/build.yml` on Temurin JDK 21 with `settings.gradle.kts`'s existing `foojay-resolver-convention` (`1.0.0`). This lets AGP 9.1.1 / Compose run on JDK 21 while Gradle resolves JDK 11 cleanly for `:engine`.

14. **Milestone S3 Decisions (`DECISIONS.md` Q1, Q2, Q3, Q11) — Decided**
    - **Join QR & Verification Code (`Q1`):** Host generates `exammaker://join?v=1&host=<ip>&port=8443&code=<joinCode>&fp=<64-hex-spki-sha256>&pk=<64-hex-ed25519>` (`JoinQrUri`) rendered via ZXing, plus an 8-character Crockford Base32 verification code (`XXXX-XXXX` derived from `SHA-256(fp || pk)`) displayed separately. The UI explicitly tells teachers that QR scans pin both keys whereas manual typed join relies on manual comparison unless the student app receives the fingerprint separately.
    - **Key separation (`Q2` / `Q11`):** TLS server identity uses a per-host EC P-256 self-signed X.509 certificate (`fp = SHA-256(SPKI)`), separate from the Ed25519 receipt signing key (`pk`) and stored in a distinct Android KeyStore alias + AES-256-GCM wrapped PKCS#12 file (`AndroidKeystoreTlsCertificateProvider`). Self-signed X.509 cert is assembled directly in pure JVM/ASN.1 DER (`TlsPrimitives.kt`) using `KeyPairGenerator("EC", "secp256r1")` and `SHA256withECDSA` without BouncyCastle.
    - **Teacher admin password & lockout (`Q3`):** First-run password setup requires `>= 8` chars, hashes via PBKDF2-HMAC-SHA256 (`20,000` iterations) with 16-byte salt persisted in `FileAdminPasswordStore` (mode `0600`), enforces 5 failed unlock attempts -> 5-minute lockout (`AdminAuthLockedException`), and gates session start, join QR reveal, pause/resume/end, and password change behind an active admin session (`FORBIDDEN` on student tokens). No remote teacher REST API is exposed in S3 (reserved for Milestone S6).

15. **Milestone S4 Decisions (SQLite WAL Persistence, Migrations, & Encrypted Backups) — Decided**
    - **Room/SQLite WAL settings:** App-private SQLite database (`exammaker_host.db`, Room `2.7.0` + KSP) runs in `WRITE_AHEAD_LOGGING` mode with `PRAGMA foreign_keys = ON`, `PRAGMA busy_timeout = 5000`, `PRAGMA synchronous = FULL`, fair `ReentrantLock(true)` single-writer transaction queue, and `@Upsert` (avoiding `INSERT OR REPLACE` parent-row deletion against `ON DELETE RESTRICT` foreign keys). Benchmark real flash write latency (`FULL` vs `NORMAL`) on target hardware in S7.
    - **Versioned migrations & active-exam guard:** Schema `v2` ships a real `MIGRATION_1_2` (`host_meta` shutdown/checkpoint columns + `backup_history` table) with zero destructive fallback. Before opening Room, `ExamHostDatabase.assertMigrationSafe` inspects `PRAGMA user_version` and `exam_runtime_state.status` and throws `ActiveExamMigrationBlockedException` if a migration would run while an exam is `ACTIVE`.
    - **Zero-secret backup scrubbing:** Encrypted backups (`exammaker-backup-v1`: PBKDF2-HMAC-SHA256 `100,000` iterations + AES-256-GCM + AAD + outer/inner SHA-256 integrity hashes) strictly strip `pinHashHex`, `pinSaltHex`, `tokenHashHex`, admin credentials, and TLS/Ed25519 private keys. Restored roster/session rows receive non-loginable sentinel placeholders (`SCRUBBED_BACKUP_NO_SECRET`) so answers, submissions, receipts, and audit chains restore cleanly onto a fresh install without leaking credentials; teacher re-issues PINs if resuming an in-progress exam.
    - **Backup storage method:** Uses zero-permission Android Storage Access Framework (`OpenDocumentTree` for automatic periodic + final backups, `CreateDocument` for "Export Everything Now", `OpenDocument` for restore). Automatic backup passphrases are held strictly in memory for the current unlocked session and never persisted to disk.

16. **Milestone S5 Decisions (Power Locks, Readiness Thresholds & Battery Optimization) — Decided (device tuning in S7)**
    - **Active-exam power locks (`HostPowerLockManager` + `PowerLockPolicy`):** Acquires a non-reference-counted `PowerManager.PARTIAL_WAKE_LOCK` (`6h` safety ceiling) and a `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY` on API 29+, `WIFI_MODE_FULL_HIGH_PERF` on API 24–28) strictly when `serverRunning && examStatus == ExamStatus.ACTIVE`. Releases both unconditionally when the exam is `NOT_STARTED`, `PAUSED`, or `ENDED`, or when the service stops/errors/times out/destroys.
    - **Readiness thresholds (`HostReadinessThresholds` in `:engine`):**
      - Battery: `BLOCK` if unplugged `< 15%` or plugged `< 5%`; `WARN` if unplugged `>= 15%` or plugged `< 30%`; `PASS` if plugged `>= 30%`.
      - Storage (app-private internal `StatFs`): `BLOCK` if `< 100 MB`; `WARN` if `< 500 MB`; `PASS` if `>= 500 MB`.
      - Thermal: `PowerManager.currentThermalStatus` on API 29+ (`SEVERE`+ -> `BLOCK`, `MODERATE` -> `WARN`, `NONE`/`LIGHT` -> `PASS`), plus battery temperature fallback (`>= 45°C` -> `BLOCK`, `>= 40°C` -> `WARN`) for API 24–28 or elevated battery heat.
      - Battery Saver ON, Doze optimization active, and likely phone hotspot mode produce `WARN` (do not hard-block so small-group or emergency operation remains possible with clear warnings). Missing LAN IPv4 `BLOCK`s in release builds and `WARN`s in debug builds.
    - **Battery optimization exclusion (Google Play Policy compliance):** Does **not** declare the restricted `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permission. Reads `PowerManager.isIgnoringBatteryOptimizations` (zero permission) and opens `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (fallback `ACTION_APPLICATION_DETAILS_SETTINGS`) so the teacher can exclude the app manually, paired with an OEM guidance note (Samsung/Xiaomi/OnePlus/Huawei vendor background limits must be documented per model in S7).
    - **Device capacity register:** `DeviceCapacityRegister.certifiedEntries` remains intentionally empty until physical multi-device acceptance tests pass on real Wi-Fi hardware in Milestone S7; UI always displays *"An Android host may not support large classes."*

17. **Milestone S6 Decisions (Teacher API Contract, Grading, Regrade, CSV & Room v3) — Decided**
    - **Separate Teacher API contract (`/api/teacher-openapi.yaml`, `0.1.0-draft`):** Kept student contract `/api/openapi.yaml` (`0.2.0-draft` and all 3 `x-test-vectors`) completely untouched and defined all `/v1/teacher/*` endpoints in a dedicated OpenAPI 3.1.0 spec.
    - **Strict token separation & query-string guard:** Every `/v1/teacher/*` route requires an admin `Bearer` token; student tokens are rejected with `403 FORBIDDEN`. Query-string token parameters (`token`, `access_token`, `auth`, `authorization`) are rejected with `401`, and teacher request bodies are bounded before buffering (`16 KB` for JSON, `256 KB` for roster CSV). Student routes (`/v1/exam`) continue omitting answer keys and regrade records.
    - **Formula-injection-safe Results CSV export:** `ResultsCsvExporter` prefixes any cell starting with `=`, `+`, `-`, `@`, tab, or carriage return with a single quote (`'`), excludes all credentials/secrets/tokens, and exports only through zero-permission Android SAF (`CreateDocument("text/csv")`).
    - **Roster CSV import & one-time PIN handling:** Supports UTF-8 BOM, quoted fields, optional `section` column, and optional PIN column (auto-generating 6-digit PINs via `SecureRandom` when omitted). Generated PINs are held strictly in memory for the current unlocked teacher session, shown in a dismissible one-time card, and cleared immediately when the teacher locks the console or stops the host.
    - **Room schema `v2 -> v3` (`MIGRATION_2_3`):** Adds `section TEXT NOT NULL DEFAULT ''` to `roster_entries` with zero destructive fallback while preserving `ExamHostDatabase.assertMigrationSafe` so migrations cannot run during an `ACTIVE` exam.
    - **Make-up exams & audit integrity:** `createMakeUpExam` clones exam settings/questions, links `parentExamId`, filters only selected students (defaulting to absent/unsubmitted roster entries), and resets per-exam runtime/submission/answer tables in child-before-parent order under `ON DELETE RESTRICT` while preserving `audit_entries` and `admin_tokens` intact.

18. **Milestone S7 Decisions (Device Certification Tooling, Isolated Diagnostics & Capacity Register Guard) — Decided**
    - **Physical-only capacity certification (Handover Section 7):** `CertificationEvaluator` and `ExamHostLoadRunner` strictly forbid certifying classroom capacity from localhost or simulated tests. Loopback hosts (`127.0.0.1`, `localhost`, `::1`) are automatically downgraded to `LOCALHOST_SELF_BENCHMARK` / `LOOPBACK_NON_CERTIFYING`, and `DeviceCapacityRegister.certifiedEntries` remains empty until real multi-device Wi-Fi field runs pass on target hardware.
    - **External pure-JVM `:loadtest` CLI module:** Placed external HTTPS load-test tooling in a dedicated `:loadtest` Gradle module so `:engine` stays minimal and engineers can run tiered bursts (`10`, `30`, `60`, `100`, `200`) from a laptop over real classroom Wi-Fi with TLS 1.2+ SPKI pinning, Ed25519 receipt verification, negative security probes (wrong SPKI refusal + student-token `403` refusal), and zero-secret Markdown/JSON evidence export.
    - **Isolated on-device storage & CPU diagnostic (`DeviceCertificationBenchmark`):** Measures real SQLite WAL `PRAGMA synchronous = FULL` vs `NORMAL` flash write latencies and `20,000`-iteration PBKDF2 login CPU cost inside a throwaway temp database in `cacheDir` (deleted in `finally`), disabled while an exam is `ACTIVE`, and labeled `NON-CERTIFYING` everywhere.
    - **Zero-permission report export:** Certification reports export via Android SAF (`CreateDocument("text/markdown")`) with zero extra manifest permissions.

---

## 3. Summary of `api/openapi.yaml` (`0.2.0-draft`) Edits

1. Top `# Changelog (0.2.0-draft)` comment and `info.version: 0.2.0-draft`.
2. `AnswerBatchResponse.lastAcceptedSequence`: documented as highest sequence number consumed (accepted OR terminally rejected).
3. `AnswerAck.originalStatus`: optional enum `[ACCEPTED, DUPLICATE, SEQUENCE_GAP, REJECTED, LATE_REJECTED]` returned when `status == DUPLICATE`.
4. `AnswerAck.status`: documented stop-retry rule (`ACCEPTED`, `REJECTED`, `LATE_REJECTED`, `DUPLICATE` stop retrying; resend only after `SEQUENCE_GAP` from `expectedSequence`).
5. `Error.code`: added `FORBIDDEN` (HTTP `403`, wrong token type) and updated `responses.Forbidden` example.

---

## 4. Tier 1 Feature Milestone Decisions & Contract Notes (Prompt A — Server)

19. **Student contract `api/openapi.yaml` (`0.3.0-draft`) — Synced & Verified**
    - Synced `/api/openapi.yaml` verbatim from the attached `0.3.0-draft` contract (preserving all three `x-test-vectors` unchanged) and audited every Tier 1 student endpoint (`GET /v1/messages?after=N`, `POST /v1/help-request`, `GET /v1/help-request`), `HeartbeatResponse` fields (`latestMessageSeq`, `helpRequestOpen`, always serialized in JSON), and WSS `/v1/live` `teacher.message` frame for exact schema alignment.

20. **Schema placement typo in `api/teacher-openapi.yaml` (`0.2.0-draft`) — Flagged (contract untouched)**
    - In the attached `api/teacher-openapi.yaml` (`0.2.0-draft`), `openHelpRequestCount` appears under `TeacherStudentRow` rather than `LiveDashboardSummary`.
    - Because contract files must not be edited during implementation, `/api/teacher-openapi.yaml` was kept byte-for-byte identical to the attachment, while the server exposes `openHelpRequestCount` on `LiveDashboardSummary` as specified in `tier1-prompts.md`.
    - **Action needed:** Move `openHelpRequestCount` from `TeacherStudentRow` to `LiveDashboardSummary` in the next revision of `teacher-openapi.yaml`.

21. **PDF rendering (`PdfDocument` + `StaticLayout`) & Robolectric verification limits — Decided**
    - `AndroidPdfReviewRenderer` uses Android's built-in `android.graphics.pdf.PdfDocument` and `StaticLayout` (`TextDirectionHeuristics.FIRSTSTRONG_LTR`) with zero third-party PDF libraries, sharing files via `FileProvider` from `cacheDir/review_pdfs/` (zero storage permissions) and cleaning up cache files on share return, screen leave, and app startup.
    - Because Robolectric's JVM runtime lacks native Android Skia PDF libraries, `Tier1HostTest` verifies the real `StaticLayout` pagination pipeline, Arabic text preservation, cache lifecycle, and streaming Section ZIP export locally, while native `PdfDocument` visual output, Arabic glyph shaping, Android Share Sheet, and SAF pickers remain flagged for real-device testing.

22. **Room schema `v3 -> v4` (`MIGRATION_3_4`) & backup compatibility — Decided**
    - Added `teacher_messages` and `help_requests` tables via `MIGRATION_3_4` with zero destructive fallback while preserving `ExamHostDatabase.assertMigrationSafe` so upgrades cannot run while an exam is `ACTIVE`.
    - Extended `exammaker-backup-v1` snapshots to include `teacherMessages` and `helpRequests` (defaulting to empty lists when restoring older backups) with zero secrets persisted.

23. **GitHub Actions CI status — Pending owner verification**
    - `/.github/workflows/build.yml` already validates both `/api/openapi.yaml` and `/api/teacher-openapi.yaml` and runs `:engine:test`, `:loadtest:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug` with zero embedded secrets. Status remains **workflow prepared, awaiting a green GitHub run**.

---

## 5. Dashboard Grid Milestone Decisions & Contract Notes

24. **Missing `api/teacher-openapi.yaml` (`0.3.0-draft`) attachment — Flagged (existing `0.2.0-draft` untouched)**
    - The Dashboard Grid milestone prompt referenced an attached `api/teacher-openapi.yaml` (`0.3.0-draft`) to replace the repository's copy, but no `0.3.0-draft` teacher OpenAPI file was attached in this session (`/public/assets/aistudio/` still contains only `teacher-openapi_eb4b3ec8.yaml`, which is `0.2.0-draft`).
    - Per contract rules, `/api/teacher-openapi.yaml` (`0.2.0-draft`) was **not** hand-edited.
    - All required engine and UI features (`helpRequestId`, `helpRequestKind`, `helpRequestedAtMs` on `TeacherStudentRow`, cleared on resolve/exam end, stable roster ordering, adaptive 200-student tile grid, filter chips, wiggle/reduced-motion bell, bottom sheet actions, preset warning composer, vibration setting, and TalkBack semantics) were implemented and tested.
    - **Action needed:** Attach `api/teacher-openapi.yaml` (`0.3.0-draft`) so it can be copied verbatim into `/api/teacher-openapi.yaml` and cross-checked against `TeacherStudentRow`.


