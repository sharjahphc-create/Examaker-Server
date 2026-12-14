# ExamMaker Android Server Host — System Architecture & Handover Documentation

**Last updated:** Phase 2 Security Hardening — Workstream P2.6 (Data Protection, Audit & Backup Security)  
**Status:** Phase 1 Complete (P1.1–P1.6); Phase 2 P2.1–P2.6 Complete & Verified (**246/246** tests passing across `:engine`, `:loadtest`, and `:app` + `:app:minifyReleaseWithR8` verified; P2.7 pending approval)  
**Target Environment:** Android API 24+ (Min SDK 24, Target SDK 35), Kotlin 2.1+, Jetpack Compose (Material 3), Gradle 8.13+

---

## 1. System Overview & Architecture

ExamMaker Android Server is an on-device examination host enabling an Android device (tablet or phone) to act as a secure, high-integrity examination server over local Wi-Fi. It hosts examinations without requiring internet connectivity or external cloud services.

```
+-------------------------------------------------------------------------------+
|                             ExamMaker Android Host                            |
|                                                                               |
|  +-------------------------------------------------------------------------+  |
|  |                            UI Layer (:app)                              |  |
|  |     Jetpack Compose M3 (5 Tabs: Dashboard Grid, Questions, Roster,     |  |
|  |                      Review, Settings & Status)                         |  |
|  +-------------------------------------------------------------------------+  |
|                                     |                                         |
|  +-------------------------------------------------------------------------+  |
|  |                       Service & Controller Layer                        |  |
|  |  ExamServerService (Foreground Service with specialUse type)             |  |
|  |  HostController (Lifecycle, StateFlow, Readiness, Locks)               |  |
|  |  DeviceCertificationEvaluator & HostReadinessEvaluator                  |  |
|  +-------------------------------------------------------------------------+  |
|                                     |                                         |
|  +-------------------------------------------------------------------------+  |
|  |                      Network Layer (Ktor Netty TLS)                     |  |
|  |  Ktor Netty (TLS 1.2/1.3, HTTPS port 8443, WSS /v1/live)                |  |
|  |  SPKI SHA-256 Certificate Pinning via QR Code                           |  |
|  |  Strict Content-Length & Stream Size Limiting (4KB / 8KB)               |  |
|  |  Constant-Time Comparisons & Anti-Brute-Force Limiters                  |  |
|  +-------------------------------------------------------------------------+  |
|                                     |                                         |
|  +-------------------------------------------------------------------------+  |
|  |                     Examination Engine (:engine)                        |  |
|  |  Pure Kotlin/JVM Module (Zero Android dependencies)                     |  |
|  |  ExamEngine, StudentSession, Sequence Tracker, Event Reducer            |  |
|  |  RFC 4180 Question CSV Parser, Grading & Regrade Engine                 |  |
|  |  BouncyCastle Ed25519 Receipt Signer, PBKDF2 PIN Hasher, Audit Chain   |  |
|  +-------------------------------------------------------------------------+  |
|                                     |                                         |
|  +-------------------------------------------------------------------------+  |
|  |                      Persistence Layer (Room / SQLite)                  |  |
|  |  ExamHostDatabase (Room v4, SQLite WAL mode)                           |  |
|  |  Fail-Closed Migration Safety (assertMigrationSafe, validateOpen)      |  |
|  |  Pre-Migration Byte-for-Byte Snapshot Preservation (.bak)              |  |
|  |  RoomExamStore (Synchronous Commit & Audit Hash Verification)           |  |
|  +-------------------------------------------------------------------------+  |
+-------------------------------------------------------------------------------+
```

---

## 2. Persistence Architecture & Schema Versions

The host uses Android Room backed by SQLite in Write-Ahead Logging (`WAL`) mode (`journal_mode = WAL`).

### Schema Evolution:
- **Version 1 (Baseline):**
  - `exam_definition` (singleton): Exam metadata and serialized definition.
  - `exam_runtime_state` (singleton): Exam status (`NOT_STARTED`, `ACTIVE`, `PAUSED`, `ENDED`), timestamps, extension allocations.
  - `roster_entries`: Student roster, PIN hash, salt, status flags.
  - `student_sessions`: Active tokens, session state, randomized question/option orders.
  - `answer_events`: Immutable append-only log of answer submissions (`eventId`, `sequenceNumber`, `payloadJson`, `ackStatus`, timestamp).
  - `accepted_answers`: Current materialized state of accepted answers per student/question.
  - `submissions`: Final submission state, Ed25519 cryptographic receipts (`receiptJson`), finalized flags.
  - `audit_events`: Linear cryptographic hash chain of audit logs (`entryIndex`, `previousHashHex`, `entryHashHex`, `payloadJson`).
  - `host_meta`: Server identity and administrative metadata.

- **Version 2 (Sections & Teacher Messages):**
  - Added `section_name` to `roster_entries`.
  - Added `teacher_messages` table for broadcast and student-targeted teacher announcements.

- **Version 3 (Help Requests):**
  - Added `help_requests` table (`requestId`, `studentId`, `kind`, `status`, `requestedAtMs`, `resolvedAtMs`).

- **Version 4 (Current):**
  - Added `active_sections` table for managing multiple student groups.
  - Added `question_review_stats` table for cached teacher grading analytics.
  - Total tables: 15 managed entities.

---

## 3. Workstream P1.1: Database Migration Safety (Implemented & Verified)

In accordance with strict examination reliability principles, database inspection and migration safety are designed to **fail closed**.

### Key Reliability Invariants:
1. **Fail-Closed Inspection (`assertMigrationSafe`):**
   - Unreadable, missing, locked, or corrupted database files throw `DatabaseInspectionException` or `DatabaseCorruptException`. They are **never** caught silently or assumed safe.
   - `PRAGMA quick_check(1)` is executed before examining schema tables.
   - Prohibits version downgrades: If `existingVersion > targetVersion`, throws `IncompatibleDatabaseVersionException`.
   - Prohibits unversioned corruption: If `version == 0` but user tables exist, throws `DatabaseInspectionException`.
   - Never deletes or recreates a database containing examination records. Destructive migration (`fallbackToDestructiveMigration`) is strictly prohibited.

2. **Active Examination Lockout:**
   - If a database with schema version `< targetVersion` has an `ACTIVE` examination recorded in `exam_runtime_state`, migration is **refused** (`ActiveExamMigrationBlockedException`).
   - The original database file and WAL logs are left untouched at the existing version.

3. **Pre-Migration Snapshot Preservation:**
   - Before Room executes any migration steps on an existing database, `createPreMigrationBackup` creates an exact byte-for-byte snapshot of the database and its WAL files:
     - `${dbFile.name}.pre_migration_v${fromVersion}.bak`
     - `${dbFile.name}-wal.pre_migration_v${fromVersion}.bak` (if present)
     - `${dbFile.name}-shm.pre_migration_v${fromVersion}.bak` (if present)
   - If migration fails or power is lost mid-migration, the pre-migration snapshot is preserved on disk for forensic recovery.

4. **Post-Migration Schema & Integrity Validation (`validateOpenDatabase`):**
   - Immediately upon opening the database, `validateOpenDatabase` validates:
     - `sqlite.version == targetVersion` (exact version match).
     - `PRAGMA quick_check(1) == "ok"`.
     - All 15 required v4 tables exist in `sqlite_master`.
     - `PRAGMA foreign_key_check` returns zero violations.
   - Any anomaly aborts startup with `DatabaseMigrationValidationException`.

5. **Server Startup & UI Blocking:**
   - If database initialization fails, `HostController` transitions to `HostRuntimeState.ERROR` and records the actionable failure message.
   - `ExamServerService.startServerFromUi` explicitly checks `roomStore == null || !current.persistenceReady` and blocks server startup with an error log.
   - In `HostStatusScreen`, the "Start Server" button is disabled whenever `errorMessage` is present, `runtimeState == ERROR`, or `!persistenceReady`.

---

## 4. Workstream P1.2: Answer Submission & Persistence Reliability (Implemented & Verified)

In accordance with strict examination data integrity principles:
- **No Early Acknowledgments:** Student answers (`POST /v1/answers`) and final submissions (`POST /v1/submission`) are acknowledged with HTTP 200 / `ACCEPTED` **only after** SQLite Write-Ahead Logging (`WAL`) transaction has executed an `fsync` (`PRAGMA synchronous = FULL`) and committed durably to persistent storage.
- **Atomic Batch Rollback:** Multi-event batches execute inside a single transaction. If any database write fails prior to commit, the entire batch rolls back completely. Zero ghost answers or partial sequence advances exist.
- **Fail-Safe Server Responses:** On database write or commit failure, Ktor `StatusPages` catches the failure, records structured diagnostic logs without leaking credentials or answer text, and returns HTTP 500 (`INTERNAL`, `retryable = true`).
- **Post-Submission Tamper Resistance:** Submitting new answer events after final exam submission is explicitly blocked with HTTP 409 (`EXAM_ENDED`), while retries of already-committed events return HTTP 200 with `DUPLICATE` to support network retries cleanly.
- **Concurrent Write Serialization:** Concurrent requests from multiple students are serialized through `writeQueueLock` (`ReentrantLock(true)`) within `RoomExamStore`, preventing SQLite table locks, busy-wait timeouts, and sequence races.

---

## 5. Workstream P1.3: Idempotency & Duplicate Submission Protection (Implemented & Verified)

In accordance with strict examination fault tolerance and retry safety:
- **Per-Event Idempotency (`POST /v1/answers`):** Retrying any previously processed `eventId` returns HTTP 200 with `status = DUPLICATE` and `originalStatus` set to its recorded outcome (`ACCEPTED`, `REJECTED`, or `LATE_REJECTED`). The sequence number is not re-consumed and the accepted answer is not modified.
- **Intra-Batch De-duplication:** Duplicate occurrences of the same `eventId` within a single batch are handled safely: the first occurrence is processed normally and subsequent occurrences return `DUPLICATE` without throwing constraint violations.
- **Tamper Protection Against EventId Reuse:** If an attacker or buggy client resends an existing `eventId` with a different question, different sequence, or different answer payload, the server returns `DUPLICATE` (`originalStatus = ACCEPTED`) and refuses to overwrite the original payload or advance sequence.
- **Out-of-Order & Partial Batch Retries:** Resending previously accepted events alongside new uncommitted events returns `DUPLICATE` for the prior events and commits the new event at its expected sequence.
- **Final Submission Idempotency (`POST /v1/submission`):** Multiple submissions with the same (or different) `idempotencyKey` return the exact same `SubmissionResult` and Ed25519 signed receipt without re-signing, changing timestamps, or creating duplicate rows in `submissions`.
- **Concurrent Submission Safety:** Concurrent final submissions from multiple threads serialize through `writeQueueLock`, all receiving the identical receipt with zero crashes or duplicate records.
- **Lifecycle & Help Request Idempotency:** Resending lifecycle event batches or creating help requests with the same `requestId` returns the existing record idempotently. Resolving an already-resolved help request returns the resolved record without generating duplicate audit entries.
- **Active Session Collision Guard:** Duplicate login attempts while an active session exists are rejected with HTTP 409 (`SESSION_EXISTS`), preventing accidental session hijacking.

---

## 6. Workstream P1.4: Crash Recovery & Examination Continuity (Implemented & Verified)

In accordance with strict examination continuity and fail-closed startup guarantees:
- **Unclean Shutdown Detection & WAL Recovery:** Running the host sets `cleanShutdown = 0` in `host_meta`. After an abrupt process kill or power loss, reopening SQLite WAL rolls back any uncommitted in-flight writes while preserving all durably committed transactions bit-for-bit. `runIntegrityAndRecoveryCheck()` verifies `PRAGMA integrity_check`, `PRAGMA foreign_key_check`, and the full audit hash chain, surfacing `cleanShutdown = false` in `RecoveryReport`.
- **Fail-Closed Recovery Startup (`HostController.initialize`):**
  - `persistenceReady` strictly mirrors `report.isHealthy` so any post-crash integrity violation blocks server startup.
  - Recovering a non-initial exam (`ACTIVE`, `PAUSED`, or `ENDED`) without its persisted Ed25519 signing key file fails closed immediately into `HostRuntimeState.ERROR`, preventing unsigned or re-keyed receipts.
  - `teacherMessageRepository` and `helpRequestRepository` are explicitly wired to `RoomExamStore`, ensuring announcements and help requests survive restarts.
- **Zero Re-Login Session Continuity:** Persisted `student_sessions` token hashes, `identityConfirmed` flags, and `lastAcceptedSequence` counters restore seamlessly across restarts so student devices resume without re-authenticating and can safely retry pre-crash events (`DUPLICATE` with `originalStatus = ACCEPTED`).
- **Deadline & Pause Continuity:** Active exam deadlines (`baseDeadlineMs` + per-student `extraTimeMs`) enforce elapsed wall-clock time across server downtime, while `PAUSED` exams preserve exact remaining time by shifting `baseDeadlineMs` by total paused duration upon resume.
- **Dashboard, Grading & Audit Continuity:** Teacher live dashboard, open help requests, broadcast message sequences, server-finalized submissions on `endExam`, and the linear SHA-256 audit hash chain all reconstruct and continue seamlessly from Room/SQLite WAL.

---

## 7. Workstream P1.5: Audit Log Integrity (Implemented & Verified)

In accordance with tamper-evident examination auditing and fail-closed startup guarantees:
- **Centralized Structural & Cryptographic Verification (`AuditChainHasher`):** Both `RoomExamStore` and `InMemoryExamStore` validate append inputs (`timestampMs >= 0`, non-blank `eventType` and `actorType`) and verify the full chain via `AuditChainHasher.verifyEntries(...)`, enforcing contiguous 0-based indexing, 64-character lowercase SHA-256 hex hashes, genesis/previous hash linkage, and exact SHA-256 entry hash recomputation.
- **Durable Security Denial Recording:** Fixed transaction rollback defects so `LOGIN_CONFLICT_SESSION_EXISTS` (`409`) and `ADMIN_PASSWORD_CHANGE_FAILED` (`401`) commit durably before throwing `EngineException`, and wrapped `STUDENT_TOKEN_REJECTED_ON_ADMIN` (`403`) in a synchronized transaction.
- **Serialized Atomic Appends & Erasure Detection:** `RoomExamStore.appendAudit` acquires `writeQueueLock` inside a SQLite transaction (rolling back atomically when an outer transaction fails, while preventing concurrent index races on direct calls). `runIntegrityAndRecoveryCheck()` fails closed (`auditChainResult.valid = false`, `isHealthy = false`) if `audit_entries` is wiped empty while recorded exam activity (sessions, answers, or submissions) exists.
- **Fail-Closed Startup & Backup Guards:** Any tampered, deleted, or wiped audit chain causes `HostController.initialize` to enter `HostRuntimeState.ERROR` (`persistenceReady = false`) and block server start. `ExamBackupService` refuses to export a broken/wiped audit chain and validates backup audit integrity before mutating live database state on restore.
- **Zero Secret Leakage & Make-Up Continuity:** Verified that PINs, admin passwords, session/admin tokens, and teacher message text never enter `audit_entries`, and that the audit hash chain continues unbroken across make-up exam resets.

---

## 8. Workstream P1.6: Backup & Restore Reliability (Implemented & Verified)

In accordance with fail-closed encrypted backup durability, cross-device restore fidelity, and zero secret exposure:
- **Explicit Schema Versioning & Backward Compatibility (`BackupModels.kt`, `ExamBackupService.kt`):** Enforces `BackupBundlePayload.SUPPORTED_SCHEMA_VERSIONS = 1..2` (`CURRENT_SCHEMA_VERSION = 2`), supporting backward-compatible v1 bundles while rejecting zero or future unsupported schema versions with `BackupCryptoException` before modifying live storage.
- **Pre-Write Referential & Transactional Consistency (`ExamBackupService.kt`):** Validates unique roster `studentId`s, unique `sessionId`s, valid foreign-key references across all session/answer/submission/lifecycle/help-request records, non-null `examDefinition` when exam activity exists, and valid/non-empty audit chains prior to mutating storage; re-checks `ExamStatus.ACTIVE` inside the restore transaction to prevent TOCTOU races.
- **Zero-Secret Scrubbing & Safe Post-Restore Login Handling (`CryptoPrimitives.kt`):** Encrypted backups scrub student PIN hashes/salts and session token hashes with `SCRUBBED_CREDENTIAL_SENTINEL`. Hardened `Pbkdf2HmacSha256PinHasher.verifyPin` so non-hex sentinel salts/hashes fail closed cleanly (`false` -> HTTP 401 `INVALID_CREDENTIALS`) rather than throwing an unhandled `IllegalArgumentException`, allowing teachers to reset PINs cleanly after restoring and resuming a paused exam.
- **Atomic File Writes, Encrypt-Before-Open SAF & Post-Restore Verification (`SafBackupManager.kt`):**
  - `exportToFileAtomically` writes to a sibling `.tmp` file, executes `fos.fd.sync()`, verifies byte length and SHA-256 digest on disk, and atomically renames over the target (preserving any existing file untouched on failure).
  - SAF exports encrypt and verify the full payload before opening/truncating URIs or creating SAF documents, attempt orphan cleanup (`DocumentsContract.deleteDocument`) on write failure, and log failures cleanly to `backup_history`.
  - `restoreFromStream` executes `runIntegrityAndRecoveryCheck()` after WAL checkpoint and fails closed if the restored database is unhealthy.
- **Controller State Gating & Error Recovery (`ExamServerService.kt`):** `HostController.restoreBackupFromUri` permits restore only in `STOPPED` or `ERROR` states and synchronizes `state`, `persistenceReady`, and `errorMessage` after restore so a healthy backup cleanly recovers a host from `HostRuntimeState.ERROR`.

---

## 9. Verification & Test Suite Matrix

The entire project test suite executes cleanly and is verified:

| Module | Test Class | Tests | Status |
|---|---|---|---|
| `:engine` | `ExamEngineTest` | 25 | **PASSED** |
| `:engine` | `TeacherFeaturesTest` | 11 | **PASSED** |
| `:engine` | `CertificationSuiteTest` | 8 | **PASSED** |
| `:engine` | `HostReadinessEvaluatorTest` | 7 | **PASSED** |
| `:engine` | `SecurityP21AuthEngineTest` (P2.1) | 7 | **PASSED** |
| `:engine` | `SecurityP22CryptoEngineTest` (P2.2) | 5 | **PASSED** |
| `:engine` | `Tier1FeaturesTest` | 5 | **PASSED** |
| `:engine` | `SecurityP24ApiIntegrityEngineTest` (P2.4) | 4 | **PASSED** |
| `:engine` | `DashboardGridEngineTest` | 4 | **PASSED** |
| `:engine` | `SecurityP23TlsEngineTest` (P2.3) | 3 | **PASSED** |
| `:engine` | `BackupCodecTest` | 3 | **PASSED** |
| `:engine` | `TlsAndQrTest` | 3 | **PASSED** |
| `:engine` | `ContractTestVectorsTest` | 3 | **PASSED** |
| `:engine` | `SecurityP26DataAuditEngineTest` (NEW for P2.6) | 2 | **PASSED** |
| **:engine Subtotal** | **14 test classes** | **90** | **ALL PASSED** |
| `:loadtest` | `LoadTestRunnerTest` | 1 | **PASSED** |
| **:loadtest Subtotal** | **1 test class** | **1** | **ALL PASSED** |
| `:app` | `AuditLogIntegrityTest` (P1.5) | 16 | **PASSED** |
| `:app` | `BackupAndRestoreReliabilityTest` (P1.6) | 14 | **PASSED** |
| `:app` | `CrashRecoveryContinuityTest` (P1.4) | 13 | **PASSED** |
| `:app` | `IdempotencyAndDuplicateProtectionTest` (P1.3) | 12 | **PASSED** |
| `:app` | `AnswerSubmissionPersistenceReliabilityTest` (P1.2) | 11 | **PASSED** |
| `:app` | `DatabaseMigrationSafetyTest` (P1.1) | 11 | **PASSED** |
| `:app` | `ExamMakerKtorRoutesTest` | 9 | **PASSED** |
| `:app` | `SecurityP21AuthHostTest` (P2.1) | 8 | **PASSED** |
| `:app` | `DashboardGridHostTest` | 8 | **PASSED** |
| `:app` | `RoomPersistenceAndBackupTest` | 8 | **PASSED** |
| `:app` | `Tier1HostTest` | 6 | **PASSED** |
| `:app` | `SecurityP25PlatformHostTest` (P2.5) | 5 | **PASSED** |
| `:app` | `SecurityP23TlsNetworkHostTest` (P2.3) | 5 | **PASSED** |
| `:app` | `SecurityP22CryptoHostTest` (P2.2) | 5 | **PASSED** |
| `:app` | `ExampleRobolectricTest` | 5 | **PASSED** |
| `:app` | `SecurityP26DataAuditHostTest` (NEW for P2.6) | 4 | **PASSED** |
| `:app` | `PowerAndReadinessTest` | 4 | **PASSED** |
| `:app` | `TeacherUiTest` | 4 | **PASSED** |
| `:app` | `SecurityP24ApiIntegrityHostTest` (P2.4) | 3 | **PASSED** |
| `:app` | `DeviceCertificationTest` | 3 | **PASSED** |
| `:app` | `ExampleUnitTest` | 1 | **PASSED** |
| **:app Subtotal** | **21 test classes** | **155** | **ALL PASSED** |
| **TOTAL** | **36 test classes** | **246** | **246 / 246 PASSED (0 failures, 0 skipped)** |

### P1.6 Test Suite Breakdown (`BackupAndRestoreReliabilityTest`):
1. `full-fidelity v2 export and clean-install restore preserves all tables, receipts, messages, help requests, and assets`
2. `restoring schema v1 backup without messages or help requests succeeds cleanly`
3. `unsupported future or zero backup schema version fails closed without touching live database`
4. `backups scrub all secrets and restored student PINs and session tokens cannot authenticate`
5. `empty, truncated, garbage, wrong passphrase, and tampered backup files fail closed and log failure history`
6. `restore rejects orphaned sessions, orphaned answer events, duplicate roster, and missing exam definition before touching DB`
7. `restore fails closed with BackupStateException while target exam is ACTIVE and preserves live answers`
8. `exportToFileAtomically writes verified file cleanly and leaves existing file untouched on export failure`
9. `mid-stream IOException during export propagates and records failure in backup history`
10. `storage failure during restore transaction rolls back completely and preserves pre-existing target data`
11. `consecutive backup exports generate unique random salts and IVs with identical payload hash`
12. `grading results report and exported CSV match identically after clean-install restore`
13. `restored PAUSED exam can be resumed, student PIN reset, answers continued, and ended with unbroken audit chain`
14. `HostController blocks locked backup actions and recovers from ERROR state when healthy backup is restored`

---

## 10. Security & Cryptographic Constraints

- **Receipt Signing:** BouncyCastle lightweight Ed25519 (`Ed25519Signer`) signs student answer receipts.
- **PIN Hashing:** PBKDF2-HMAC-SHA256 (`20,000` iterations) with unique salt per student; fails closed cleanly on scrubbed post-restore sentinel credentials.
- **Encrypted Backups:** AES-256-GCM with unique random salt/IV per export, SHA-256 payload digest verification, atomic `.tmp` + `fsync` + rename writes, and scrubbed credentials.
- **Audit Hash Chain:** SHA-256 linear hash chain (`previousHashHex` -> `entryHashHex`), verified on startup, recovery, backup export, and backup restore.
- **HTTPS & TLS:** Ktor Netty TLS 1.2/1.3 on port 8443, SPKI SHA-256 certificate pinning transmitted via QR code.
- **Sensitive Data Redaction:** Student PINs, auth tokens, and message contents are strictly forbidden from log outputs, audit records, and backups.

---

## 11. Phase 1 & Phase 2 Hardening Roadmap

### Phase 1 Reliability Hardening (All Workstreams Complete)
- **P1.1 Database Migration Safety:** COMPLETE and VERIFIED.
- **P1.2 Answer Submission and Persistence Reliability:** COMPLETE and VERIFIED.
- **P1.3 Idempotency and Duplicate Submission Protection:** COMPLETE and VERIFIED.
- **P1.4 Crash Recovery and Examination Continuity:** COMPLETE and VERIFIED.
- **P1.5 Audit Log Integrity:** COMPLETE and VERIFIED.
- **P1.6 Backup and Restore Reliability:** COMPLETE and VERIFIED.

### Phase 2 Security Audit & Hardening (See `SECURITY_AUDIT.md`)
- **P2.1 Authentication & Authorization (`SEC-P2.1-01` .. `SEC-P2.1-09`):** COMPLETE and VERIFIED (15 regression tests across `:engine` and `:app`).
- **P2.2 Password & Key Cryptography (`SEC-P2.2-01` .. `SEC-P2.2-03`):** COMPLETE and VERIFIED (10 regression tests across `:engine` and `:app`).
- **P2.3 TLS, Certificates & Network Security (`SEC-P2.3-01` .. `SEC-P2.3-05`):** COMPLETE and VERIFIED (8 regression tests across `:engine` and `:app`).
- **P2.4 API Authorization & Examination Integrity (`SEC-P2.4-01` .. `SEC-P2.4-03`):** COMPLETE and VERIFIED (7 regression tests across `:engine` and `:app`).
- **P2.5 Android Platform & Local Device Security (`SEC-P2.5-01` .. `SEC-P2.5-05`):** COMPLETE and VERIFIED (5 regression tests in `SecurityP25PlatformHostTest` + `:app:minifyReleaseWithR8` verified).
- **P2.6 Data Protection, Audit & Backup Security (`SEC-P2.6-01` .. `SEC-P2.6-04`):** COMPLETE and VERIFIED (6 new regression tests across `:engine` and `:app`, including `ExamBackupService` `CharArray` overloads and `HostController.setLanIpProviderForTesting` CI test stabilization; 246/246 total tests passing + `:app:assembleDebug` verified).
- **P2.7 Dependency & Build Security:** PENDING approval.
