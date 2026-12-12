# ExamMaker Android Server Host — STATUS

**Last updated:** Fix & Hardening + CI Workflow Milestone (pre-S3)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (not claimed verified until an owner-reported GitHub Actions run succeeds).  
**API contract:** `/api/openapi.yaml` (`0.2.0-draft`) — single working copy with the 4 reviewed changelog edits; all three `x-test-vectors` preserved unchanged.

---

## Baseline (S0 — before Fix & Hardening)

- Modules `:app` (Android Ktor CIO host + Compose status UI) and `:engine` (pure Kotlin/JVM exam engine, zero Android imports).
- Baseline S0–S2 passed `:engine:test`, `:app:testDebugUnitTest`, and `compile_applet` (including `ClosedWatchServiceException` fix via direct `CIO.create(...)` + `Application`).
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed

### Implemented & Tested — API Contract & Pure-JVM Engine (`:engine`)
- **`api/openapi.yaml` (`0.2.0-draft`):**
  - Updated `lastAcceptedSequence` semantics (highest sequence consumed: accepted or terminally rejected), added optional `AnswerAck.originalStatus`, added `ErrorCode.FORBIDDEN` (403 wrong token type), and documented client stop-retry rules.
  - Validated YAML syntax cleanly via SnakeYAML (`0.2.0-draft`); full `openapi-spec-validator` schema validation is wired into `.github/workflows/build.yml` for CI.
- **Fix 1 (Sequence stall eliminated):**
  - In-sequence terminal rejections (`LATE_REJECTED`, unknown question, invalid payload, stale valid-metadata sequence) durably record in event log + history, advance `lastAcceptedSequence`, and never modify `acceptedAnswers`.
  - Pre-sequence invalid metadata (`blank eventId`, `sequenceNumber < 1`, `schemaVersion < 1`) and `examId`/`sessionId` mismatches return `REJECTED` without consuming a sequence number.
  - Duplicates return `DUPLICATE` with `originalStatus` set to the original outcome (`ACCEPTED`, `REJECTED`, or `LATE_REJECTED`).
  - `SEQUENCE_GAP` does not advance `lastAcceptedSequence` and returns `expectedSequence`.
- **Fix 2 (`endExam` absent-student guard & roster status):**
  - `endExam` finalizes **only** students with `identityConfirmed = true` and no prior submission (`serverFinalized = true`).
  - Absent and unconfirmed students receive no submission record (`GET /v1/submission` -> `NOT_SUBMITTED`; `POST /v1/submission` -> `409 EXAM_ENDED`).
  - Added admin-only `getRosterStatuses(adminToken)` returning `NOT_LOGGED_IN`, `LOGGED_IN`, `SUBMITTED`, `SERVER_FINALIZED`; student tokens receive `403 FORBIDDEN`.
- **Fix 3 (`ReceiptKeyProvider` abstraction + `InMemoryReceiptKeyProvider`):**
  - `ExamEngine` accepts `ReceiptKeyProvider`. `startExam` permits initial key creation; subsequent active/paused/ended paths pass `allowCreate = false` and fail closed (`ReceiptKeyException`) if the key is missing or corrupt.
- **Fix 5 (Login hardening & `FORBIDDEN`):**
  - Constant-time `joinCode` comparison (`MessageDigest.isEqual`).
  - Dummy PBKDF2-HMAC-SHA256 verification executed on missing exam, wrong `joinCode`, and unknown `studentId`.
  - Per-client failed-login limiter across all student IDs (`maxFailedLoginsPerClientPerMinute = 10`, configurable) in addition to per-student lockout (`5` attempts -> `5` min lockout).
  - Lockout `TeacherAlert` names both `studentId` and client address.
  - Wrong token types now throw HTTP `403` `ErrorCode.FORBIDDEN`.

### Implemented & Tested — Android Host (`:app`)
- **Fix 4 (Bounded request body reading BEFORE buffering/parsing):**
  - Added `readBoundedBodyBytes` in `ExamMakerKtorApp.kt`: checks `Content-Length` before reading any bytes and reads chunked/unknown-length streams up to `limit + 1` bytes, aborting immediately with `413 PAYLOAD_TOO_LARGE`.
  - Enforces `8192` bytes (`8 KB`) on `POST /v1/answers` and `4096` bytes (`4 KB`) on `POST /v1/login`, `POST /v1/heartbeat`, `POST /v1/submission`, and `POST /v1/lifecycle-events`.
  - Verified with `Virtual256KbChannel` early-abort unit test, real `ExamHttpServer` chunked `HttpURLConnection` tests, and exact `4096`/`8192` boundary tests in `ExamMakerKtorRoutesTest`.
- **Fix 6 (Debug-only cleartext + LAN IP bind):**
  - Cleartext config moved strictly to `app/src/debug/AndroidManifest.xml` and `app/src/debug/res/xml/network_security_config.xml`; `app/src/main/AndroidManifest.xml` has zero cleartext flags (verified by `ExampleRobolectricTest`).
  - `ExamServerService` binds `ExamHttpServer` to `LocalNetworkMonitor.resolveLocalLanIpv4Address()` when available, falling back to `0.0.0.0` strictly in `BuildConfig.DEBUG` with explicit bind-host logging. Release mode prohibits plain HTTP and `0.0.0.0` wildcard fallback.
  - Updated `HostViewModel.probeLocalHello()` to probe the bound LAN IP when present (`127.0.0.1` only if no LAN IP was detected).
- **Build cleanup:**
  - Removed unused `secrets` and `google-services` plugins from `build.gradle.kts` and `app/build.gradle.kts` (keeping `signingConfigs` untouched and preserving `MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API` in `metadata.json` per AI Studio platform constraints).

### Implemented, NOT Device-Tested
- **`AndroidKeystoreReceiptKeyProvider` (`app/src/main/java/com/example/host/crypto/AndroidKeystoreReceiptKeyProvider.kt`):**
  - Implemented over `AndroidKeyStore` AES-256-GCM wrapping key + atomic file storage (`exammaker/receipt_signing_key.enc`) with fail-closed decryption and key zeroization, wired into `HostController` and `ExamServerService` startup checks (`HostRuntimeState.ERROR` banner if corrupt).
  - **Status:** **implemented, not device-tested** (JVM/Robolectric tests do not have hardware/OS `AndroidKeyStore`; must be exercised on a real Android device or emulator).
- **LAN interface binding over real Wi-Fi / hotspot:**
  - `LocalNetworkMonitor` + `ExamServerService` bind host logic compiles and logs bind selection; **not tested on physical Wi-Fi hardware**.

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Includes `permissions: contents: read`, `concurrency` cancellation, Temurin JDK 21 (`foojay` resolves `:engine`'s JDK 11 toolchain), `chmod +x gradlew`, throwaway `debug.keystore` generation, `pyyaml` + `openapi-spec-validator` check on `api/openapi.yaml`, separate `:engine:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug` steps, and artifact uploads for test reports (`if: always()`) and debug APK. No secrets or release builds.
  - **Status:** workflow prepared, awaiting a green GitHub run.

---

## Not Completed (Planned for Later Milestones — Not Started)

- **S3 (Secure serving):** TLS 1.2+ X.509 certificate generation in Android Keystore, `exammaker://join?...` QR URI with SPKI SHA-256 `fp` and Ed25519 `pk`, WSS `/v1/live`, teacher admin password setup UI, and SPKI certificate-pinning tests.
- **S4 (Persistence & backup):** Room/SQLite WAL database implementing `:engine` repository interfaces, versioned migrations, crash/process-death recovery, integrity checks, and passphrase-encrypted backup/restore.
- **S5 (Power & readiness):** Partial wake lock & Wi-Fi lock during active exams, thermal/battery/storage readiness checks.
- **S6 (Teacher features):** Teacher API, roster CSV import, live dashboard, pause/extend controls, results, regrade, export, make-up exam.
- **S7 (Device certification):** Physical Wi-Fi & 200-student burst benchmarks on target hardware, and review replacing `net.i2p.crypto:eddsa:0.3.0`.

---

## Required Client Changes (for Student App Alignment with `0.2.0-draft`)

When updating the student Android client against `api/openapi.yaml` `0.2.0-draft`:
1. **Stop-retry rules on `POST /v1/answers`:** Clients **must stop retrying** any `AnswerEvent` that receives `ACCEPTED`, `REJECTED`, `LATE_REJECTED`, or `DUPLICATE`. Resend **only** after `SEQUENCE_GAP` starting from `expectedSequence`.
2. **Read `AnswerAck.originalStatus`:** When `status == DUPLICATE`, inspect optional `originalStatus` (`ACCEPTED`, `REJECTED`, or `LATE_REJECTED`) so the client records the true original outcome rather than assuming acceptance.
3. **`lastAcceptedSequence` semantics:** Treat `lastAcceptedSequence` as the highest sequence number *consumed* (both accepted and terminally rejected). Do not stall or retry when a terminal rejection (`REJECTED` or `LATE_REJECTED`) advances `lastAcceptedSequence`.
4. **Handle `ErrorCode.FORBIDDEN` (`403`):** Wrong-token-type errors now return `code = FORBIDDEN` instead of `INVALID_CREDENTIALS`.
5. **Unconfirmed / absent end-of-exam state:** After exam end, unconfirmed sessions (`identityConfirmed = false`) receive `state = NOT_SUBMITTED` on `GET /v1/submission` and `409 EXAM_ENDED` on `POST /v1/submission`.

---

## Files Changed / Added in Fix & Hardening Milestone

- `api/openapi.yaml` (new working copy, version `0.2.0-draft`)
- `.github/workflows/build.yml` (new CI workflow)
- `build.gradle.kts`, `app/build.gradle.kts` (removed unused `secrets` & `google-services` plugins; preserved `signingConfigs`)
- `engine/src/main/kotlin/com/exammaker/engine/model/ContractModels.kt` (`AnswerAck.originalStatus`, `ErrorCode.FORBIDDEN`)
- `engine/src/main/kotlin/com/exammaker/engine/model/DomainModels.kt` (`CommittedAnswerEvent` status/reason, `RosterStudentStatus`)
- `engine/src/main/kotlin/com/exammaker/engine/crypto/CryptoPrimitives.kt` (`ReceiptKeyProvider`, `ReceiptKeyException`, `InMemoryKeyBlobStore`, `InMemoryReceiptKeyProvider`, `seedBytesCopy()`)
- `engine/src/main/kotlin/com/exammaker/engine/policy/Policies.kt` (`SlidingWindowRateLimiter.checkAllowed()`/`record()`, `maxFailedLoginsPerClientPerMinute`)
- `engine/src/main/kotlin/com/exammaker/engine/persistence/Repositories.kt`, `InMemoryRepositories.kt` (`saveRejectedEvent`)
- `engine/src/main/kotlin/com/exammaker/engine/ExamEngine.kt` (Fixes 1, 2, 3, 5 + `FORBIDDEN`)
- `engine/src/test/kotlin/com/exammaker/engine/ExamEngineTest.kt` (all Fix 1–3, 5 + `FORBIDDEN` unit tests)
- `app/src/main/java/com/example/host/crypto/AndroidKeystoreReceiptKeyProvider.kt` (new, implemented, not device-tested)
- `app/src/main/java/com/example/host/server/ExamMakerKtorApp.kt` (Fix 4 `readBoundedBodyBytes`, `8 KB`/`4 KB` limits)
- `app/src/main/java/com/example/host/server/ExamHttpServer.kt` (explicit bind host logging + release wildcard guard)
- `app/src/main/java/com/example/host/service/ExamServerService.kt` (fail-closed `AndroidKeystoreReceiptKeyProvider` wiring + LAN IP bind)
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`, `app/src/main/java/com/example/MainActivity.kt` (key initialization + LAN hello probe target)
- `app/src/debug/AndroidManifest.xml`, `app/src/debug/res/xml/network_security_config.xml` (debug-only cleartext)
- `app/src/test/java/com/example/host/ExamMakerKtorRoutesTest.kt`, `app/src/test/java/com/example/ExampleRobolectricTest.kt`
- `QUESTIONS.md`, `STATUS.md`

---

## Tests Run

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `jshell` + SnakeYAML YAML parse check | PASSED | Parsed `api/openapi.yaml` (`version=0.2.0-draft`) and `.github/workflows/build.yml` (`name=Android Server CI`) cleanly as valid YAML. (`openapi-spec-validator` schema check did not run locally because `pyyaml` is not installed in the container; it is configured to run in CI.) |
| `./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --stacktrace` | PASSED (`49s`, 52 tasks executed) | `:engine:test`: **26/26 passed** (`ContractTestVectorsTest`: 3, `ExamEngineTest`: 23 — Fixes 1, 2, 3, 5, `FORBIDDEN`, and all 3 `x-test-vectors`).<br>`:app:testDebugUnitTest`: **9/9 passed** (`ExamMakerKtorRoutesTest`: 5 — bounded streaming `Virtual256KbChannel`, chunked CIO 4 KB / 8 KB limits, exact boundary limits, `403 FORBIDDEN`; `ExampleRobolectricTest`: 3 — app name, `specialUse` service, no cleartext in main manifest + debug config present; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly without `secrets` or `google-services` plugins. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded after removing `secrets` & `google-services` plugins. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Known Issues & Security Notes

- **AndroidKeyStore key provider (`AndroidKeystoreReceiptKeyProvider`):** Implemented with fail-closed semantics, **not device-tested** (JVM/Robolectric lacks real `AndroidKeyStore`; must be exercised on a physical device or emulator).
- **Ed25519 provider (`net.i2p.crypto:eddsa:0.3.0`):** Works on Android API 24+ and JVM 11+, but should be security-reviewed or replaced with a maintained library before production release.
- **Plain HTTP in debug builds only:** `ExamHttpServer` throws `IllegalStateException` if started in non-debug builds or if `0.0.0.0` wildcard fallback is attempted outside debug; cleartext network config lives strictly in `app/src/debug`.
- **In-memory exam state (S2):** Sessions, answers, and audit logs remain in-memory (`InMemoryExamStore`) until Milestone S4 SQLite WAL persistence is built.
- **No device / Wi-Fi / capacity claims:** Real Wi-Fi LAN socket behavior, physical multi-hour foreground service survival, thermal/battery throttling, and 200-student hardware load remain untested until Milestones S5–S7.
