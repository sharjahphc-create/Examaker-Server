# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S4 — Persistence & Backup (S5 Power/Readiness not started)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (not claimed verified until an owner-reported GitHub Actions run succeeds).  
**API contract:** `/api/openapi.yaml` (`0.2.0-draft`) — single working copy preserved unchanged; all three `x-test-vectors` preserved unchanged.

---

## Baseline (S0–S3 + Netty Android NIO Fix)

- Modules `:app` (Android Ktor Netty TLS host + Room SQLite WAL persistence + Compose admin/status UI) and `:engine` (pure Kotlin/JVM exam engine + encrypted backup codec, zero Android imports).
- Netty native transport probing (`io.netty.transport.noNative=true`) configured before initialization so Android ART uses standard Java NIO sockets cleanly.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Milestone S4 (Persistence & Backup)

### Tested Locally — Pure-JVM Encrypted Backup Codec & Service (`:engine`)
- **`BackupModels.kt`, `BackupCodec.kt`, `ExamBackupService.kt`, `BackupSnapshotPort`:**
  - Pure-JVM authenticated backup format (`exammaker-backup-v1`): PBKDF2-HMAC-SHA256 (`100,000` iterations default, 16-byte random salt) + AES-256-GCM (12-byte random IV, AAD over header metadata) + outer ciphertext SHA-256 + inner canonical payload SHA-256 integrity verification, with key/plaintext byte zeroization.
  - Strictly strips all PINs, PIN hashes, PIN salts, session tokens, token hashes, admin credentials, and TLS/Ed25519 private keys before encryption; restored roster/session records receive non-loginable sentinel placeholders (`SCRUBBED_BACKUP_NO_SECRET`).
  - Refuses passphrases `< 8` characters, refuses restore while target exam is `ACTIVE` (`BackupStateException`), and fails closed (`BackupCryptoException`) on wrong passphrase, modified ciphertext, tampered AAD header, or broken audit chain.

### Tested Locally — Room SQLite WAL Persistence, Migrations, Recovery & Restore (`:app`)
- **`ExamHostDatabase.kt`, `ExamHostEntities.kt`, `ExamHostDao.kt`, `RoomExamStore.kt`:**
  - App-private Room SQLite database (`exammaker_host.db`, schema version `2`) configured with `JournalMode.WRITE_AHEAD_LOGGING`, `PRAGMA foreign_keys = ON`, `PRAGMA busy_timeout = 5000`, `PRAGMA synchronous = FULL`, and NO `allowMainThreadQueries()` or destructive migration fallback.
  - Implements every `:engine` repository interface + `BackupSnapshotPort` behind a fair `ReentrantLock(true)` single-writer transaction queue (`database.runInTransaction`) with `@Upsert` preserving `ON DELETE RESTRICT` foreign keys.
  - Real versioned `MIGRATION_1_2` upgrades v1 databases to v2 (`host_meta` shutdown/checkpoint columns + `backup_history` table) without losing any exam, roster, session, answer, submission, or audit rows.
  - `ExamHostDatabase.assertMigrationSafe` blocks running migrations when an existing older database has `exam_runtime_state.status == 'ACTIVE'` (`ActiveExamMigrationBlockedException`).
  - Cold-start recovery check (`runIntegrityAndRecoveryCheck`) runs `PRAGMA integrity_check`, `PRAGMA foreign_key_check`, and `auditRepository.verifyChain()`, detects unclean stops (`cleanShutdown == 0`), and reports recovered counts (`RecoveryReport`).
  - Graceful stop drains Ktor Netty connections, runs a final automatic encrypted backup if configured, executes `PRAGMA wal_checkpoint(TRUNCATE)`, and sets `cleanShutdown = 1`.
- **`SafBackupManager.kt`, `HostController`, `ExamServerService`, `HostViewModel`, `PersistenceBackupSection.kt`, `HostStatusScreen.kt`, `MainActivity.kt`:**
  - Zero-permission Android Storage Access Framework (`OpenDocumentTree`, `CreateDocument`, `OpenDocument`) for selecting a second-location auto-backup folder, exporting encrypted backups on demand ("Export Now"), and restoring onto a clean install.
  - Automatic periodic backups every 5 minutes while serving + final backup on graceful stop whenever both a SAF folder and an in-memory session passphrase are armed (passphrase is never persisted to disk and is cleared on teacher lock).
  - Compose UI surfaces `RecoveryIntegrityBanner` (clean, unclean-stop recovery summary, or fail-closed integrity error) and `PersistenceBackupCard` (WAL/integrity status, passphrase warning, Export/Restore controls with Restore disabled while running, and recent backup activity).

### Implemented, NOT Device-Tested
- **Physical Android flash storage & real SAF document tree providers:** `SafBackupManager` stream/encryption/restore paths are verified in Robolectric tests, but interactive SAF folder picker (`OpenDocumentTree` + `DocumentsContract.createDocument`) and real eMMC/UFS flash write latency under `PRAGMA synchronous = FULL` have **not been tested on a physical Android device**.
- **Hardware KeyStore & physical network paths (from S3):** `AndroidKeystoreTlsCertificateProvider`, `AndroidKeystoreReceiptKeyProvider`, `FileAdminPasswordStore`, and `ConnectivityManager.NetworkCallback` Wi-Fi IP roaming remain **implemented, not device-tested**.

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Configured for `api/openapi.yaml` schema validation, `:engine:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`.
  - **Status:** workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Not Completed (Planned for Later Milestones — Not Started)

- **S5 (Power & readiness):** Partial wake lock & Wi-Fi lock during active exams, thermal/battery/storage readiness checks, and readiness screen.
- **S6 (Teacher features):** Teacher API contract, roster CSV import, sections, practice mode, live dashboard, pause/extend controls, results, regrade, export, make-up exam.
- **S7 (Device certification):** Physical Wi-Fi, flash write-latency benchmarks, and tiered student load tests (10–200) on target hardware; review replacing `net.i2p.crypto:eddsa:0.3.0`.

---

## Files Changed / Added in Milestone S4

- `app/build.gradle.kts` (enabled pre-configured `androidx.room.runtime`, `androidx.room.ktx`, `ksp(androidx.room.compiler)`; `signingConfigs` untouched)
- `engine/src/main/kotlin/com/exammaker/engine/persistence/Repositories.kt` (`BackupSnapshotPort`)
- `engine/src/main/kotlin/com/exammaker/engine/persistence/InMemoryRepositories.kt` (`BackupSnapshotPort` implementation)
- `engine/src/main/kotlin/com/exammaker/engine/backup/BackupModels.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/backup/BackupCodec.kt` (NEW)
- `engine/src/main/kotlin/com/exammaker/engine/backup/ExamBackupService.kt` (NEW)
- `engine/src/test/kotlin/com/exammaker/engine/BackupCodecTest.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/ExamHostEntities.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/ExamHostDao.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/ExamHostDatabase.kt` (NEW)
- `app/src/main/java/com/example/host/persistence/RoomExamStore.kt` (NEW)
- `app/src/main/java/com/example/host/backup/SafBackupManager.kt` (NEW)
- `app/src/main/java/com/example/host/service/ExamServerService.kt` (wired `RoomExamStore`, startup integrity check, unclean-stop flag, periodic/final auto-backup, graceful WAL checkpoint)
- `app/src/main/java/com/example/host/ui/PersistenceBackupSection.kt` (NEW)
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`, `HostStatusScreen.kt`, `MainActivity.kt`, `app/src/main/res/values/strings.xml`
- `app/src/test/java/com/example/host/RoomPersistenceAndBackupTest.kt` (NEW)
- `app/src/test/java/com/example/ExampleRobolectricTest.kt` (added S4 Compose UI test)
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run (Milestone S4 Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --console=plain` | PASSED (`1m 7s`, 52 tasks executed) | `:engine:test`: **34/34 passed** (`BackupCodecTest`: 3 — encryption/decryption, secret scrubbing, tamper/wrong-passphrase fail-closed, active-exam restore guard; `ContractTestVectorsTest`: 3; `TlsAndQrTest`: 3; `ExamEngineTest`: 25).<br>`:app:testDebugUnitTest`: **19/19 passed** (`RoomPersistenceAndBackupTest`: 5 — SQLite WAL/FK/synchronous pragmas + unclean crash recovery + WAL checkpoint, real v1->v2 `MIGRATION_1_2`, active-exam migration block, SQLite rollback/idempotency ack-after-commit, encrypted export & clean-install restore; `ExamMakerKtorRoutesTest`: 8; `ExampleRobolectricTest`: 5 — includes S4 recovery banner & encrypted backup UI test; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Known Issues & Security Notes

- **Physical device verification pending:** Real SAF document-tree permissions, physical flash write latency under `PRAGMA synchronous = FULL`, hardware `AndroidKeyStore` wrapping, and physical Wi-Fi roaming have not been exercised on device hardware yet.
- **Ed25519 provider (`net.i2p.crypto:eddsa:0.3.0`):** Works on Android API 24+ and JVM 11+, but should be security-reviewed or replaced with a maintained provider before production release.
- **No physical capacity claims:** Real multi-device Wi-Fi LAN stability, foreground service survival, thermal throttling, and 200-student hardware load remain untested until Milestones S5–S7.
