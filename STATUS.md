# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S0–S2  
**Branch / Git:** No `.git` directory in this AI Studio workspace (see `QUESTIONS.md` #1).  
**Build status:** `compile_applet` **PASSED**; `./gradlew :engine:test :app:testDebugUnitTest --rerun-tasks` **PASSED** (`BUILD SUCCESSFUL in 21s`).  
**API contract:** `public/assets/aistudio/openapi_7ea9c8ed.yaml` (draft `0.1.0-draft`) — **NOT modified**.

---

## Baseline (S0 — before changes)

- **Modules:** Single `:app` module (AI Studio Android template: `Greeting("Android")`, `com.example`, `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36.1`, AGP `9.1.1`, Kotlin `2.4.21`).
- **Existing student client / CI workflow / `handover.md`:** Not present in this workspace (logged in `QUESTIONS.md`).
- **Baseline test command:** `./gradlew :app:testDebugUnitTest` -> `BUILD SUCCESSFUL in 5s` (template `ExampleUnitTest` + `ExampleRobolectricTest` from cache).
- **Signing configs:** Existing `release` and `debugConfig` signing configs in `app/build.gradle.kts` were left completely untouched.

---

## Completed

### Implemented & Tested — Pure-JVM Engine (`:engine`, zero Android imports)
- Separate Gradle module `:engine` (`org.jetbrains.kotlin.jvm`, JVM toolchain 11, no Android SDK on classpath).
- OpenAPI-faithful student models (`ContractModels.kt`) + WSS `/v1/live` message models (`LiveModels.kt`, documented TODO for S3).
- Server-internal domain models (`DomainModels.kt`) keeping `AnswerKey` strictly separated from student response DTOs.
- Cryptography (`CryptoPrimitives.kt`):
  - SHA-256 & Base32 verification code (`VerificationCode.compute`, matches `CZPR-PZS3`).
  - Canonical JSON & `answersSha256Hex` omitting cleared answers (`CanonicalJson`, matches `bd67a918...`).
  - Ed25519 signing/verification via pure-Java `net.i2p.crypto:eddsa:0.3.0` (`ReceiptSigner`, matches contract vector, rejects modified receipts).
  - Pure-JVM RFC 2898 PBKDF2-HMAC-SHA256 PIN hasher over `javax.crypto.Mac("HmacSHA256")` (API 24+ compatible).
  - Random 256-bit exam-scoped session tokens stored only as SHA-256 hashes.
- Policies (`Policies.kt`): `Clock` / `MutableTestClock`, `LateAnswerPolicy` (default `RejectAfterDeadlinePolicy` returning `LATE_REJECTED`), `SlidingWindowRateLimiter`, `EngineSecurityConfig`, and placeholder interfaces `TlsCertificateProvider` (S3) & `BackupPort` (S4).
- Persistence interfaces (`Repositories.kt`) and thread-safe transactional `InMemoryExamStore` (`InMemoryRepositories.kt`) with failure-injection hooks before and after durable commit.
- `ExamEngine.kt`:
  - Exam state machine (`NOT_STARTED`, `ACTIVE`, `PAUSED`, `ENDED`) with pause-adjusted deadlines and per-student extensions.
  - All student routes: `/v1/hello`, `/v1/login`, `/v1/session/confirm`, `/v1/session/not-me`, `/v1/session/state`, `/v1/exam`, `/v1/assets/{assetId}`, `/v1/answers`, `/v1/heartbeat`, `/v1/submission` (POST & GET), `/v1/lifecycle-events`.
  - Per-student question/option shuffle order stored on session.
  - Idempotent answer events (`DUPLICATE`), strict sequence enforcement (`SEQUENCE_GAP` + `expectedSequence`), ack-after-commit, explicit `cleared: true` handling.
  - `"Not me"` revocation + `studentId` lock + teacher alert.
  - Lockout after repeated wrong PIN attempts + teacher unlock.
  - Server finalization at exam end (`serverFinalized = true`), idempotent single-receipt final submission.
  - Hash-chained append-only audit log with tamper detection.
  - Strict token separation: student tokens rejected on admin methods (`403` + audit entry); admin tokens rejected on student routes (`403`).

### Implemented & Tested — Android Host Skeleton (`:app`)
- Unique `applicationId` set to `com.aistudio.exammaker.host.kmpzq` (`namespace = "com.example"` unchanged, `signingConfigs` unchanged).
- `ExamMakerKtorApp.kt`: Ktor 3.1.2 routing adapter exposing all student REST routes + `GET /v1/live` returning `501` with S3 TODO; exact 8 KB `413 PAYLOAD_TOO_LARGE` body check; secret-free structured request logging.
- `ExamHttpServer.kt`: Direct Ktor `CIOApplicationEngine` host (`CIO.create(...)` + `Application`, bypassing `EmbeddedServer` so Android never instantiates/finalizes `LinuxWatchService` -> fixes `ClosedWatchServiceException`), enforcing **debug-only plain HTTP** (impossible to start without TLS in release builds; throws `IllegalStateException`).
- `ExamServerService.kt`: Foreground service declared with `android:foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` justification, off-main-thread Ktor CIO start/stop on `Dispatchers.IO`, ongoing status notification with `Stop` action, `onTimeout` handler, and graceful stop.
- `LocalNetworkMonitor.kt`: Resolves active Wi-Fi/Ethernet site-local IPv4 address.
- `HostViewModel.kt` & `HostStatusScreen.kt`: Material 3 status UI (light + dark mode) with `Start Server` / `Stop Server` button, live uptime, address, port, prominent `"NOT SECURE - development only"` banner in debug builds, release TLS-required guard, `POST_NOTIFICATIONS` runtime request on Android 13+, local `/v1/hello` probe button, and honest upcoming-milestone list.
- Custom adaptive launcher icon generated and placed across all density mipmaps (`.webp` templates removed).
- Platform metadata synced: `ExamMaker Host` in `strings.xml`, `settings.gradle.kts`, and `metadata.json`.

---

## Not Completed (Planned for Later Milestones)

- **S3 (Secure serving):** TLS 1.2+ certificate generation, Android Keystore key storage, QR URI (`exammaker://join?...`) with SPKI fingerprint & Ed25519 public key, WSS `/v1/live`, admin password setup UI, and client certificate-pinning tests.
- **S4 (Persistence & backup):** SQLite/Room WAL database implementing `:engine` repository interfaces, versioned migrations, crash/process-death recovery UI, integrity checks, passphrase-encrypted backups & restore.
- **S5 (Power & readiness):** CPU wake lock & Wi-Fi lock while exam active, battery/charging/thermal/free-storage checks, readiness screen.
- **S6 (Teacher features):** Teacher API contract, roster CSV import, sections, practice mode, live dashboard, pause/extend UI, results, regrade, export, make-up exam.
- **S7 (Device certification):** Multi-tier real-device/real-Wi-Fi load tests and device capacity register.
- **Student client integration:** Not in this workspace; must stay a separate app without `INTERNET` from server work.

---

## Files Changed / Added

### Root & Gradle
- `settings.gradle.kts` (added `:engine`, set `rootProject.name = "ExamMaker Host"`)
- `build.gradle.kts` (registered `kotlin-jvm` and `kotlin-serialization` plugins)
- `gradle/libs.versions.toml` (added `kotlinx-serialization-json:1.8.0`, `ktor:3.1.2`, `eddsa:0.3.0`, `kotlin-jvm`, `kotlin-serialization`)
- `metadata.json` (synced `name` and `description`, preserved `majorCapabilities`)
- `STATUS.md` (new)
- `QUESTIONS.md` (new)

### Pure-JVM Engine (`:engine`)
- `engine/build.gradle.kts`
- `engine/src/main/kotlin/com/exammaker/engine/model/ContractModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/model/LiveModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/model/DomainModels.kt`
- `engine/src/main/kotlin/com/exammaker/engine/crypto/CryptoPrimitives.kt`
- `engine/src/main/kotlin/com/exammaker/engine/policy/Policies.kt`
- `engine/src/main/kotlin/com/exammaker/engine/persistence/Repositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/persistence/InMemoryRepositories.kt`
- `engine/src/main/kotlin/com/exammaker/engine/ExamEngine.kt`
- `engine/src/test/kotlin/com/exammaker/engine/ContractTestVectorsTest.kt`
- `engine/src/test/kotlin/com/exammaker/engine/ExamEngineTest.kt`

### Android Server Host (`:app`)
- `app/build.gradle.kts` (updated `applicationId`, added `:engine` + Ktor + serialization deps, commented unused template deps, kept `signingConfigs` intact, added local `.m2` fallback for Robolectric in container root environment)
- `app/src/main/AndroidManifest.xml` (host permissions + `ExamServerService` `specialUse`)
- `app/src/main/java/com/example/MainActivity.kt`
- `app/src/main/java/com/example/host/network/LocalNetworkMonitor.kt`
- `app/src/main/java/com/example/host/server/ExamMakerKtorApp.kt`
- `app/src/main/java/com/example/host/server/ExamHttpServer.kt`
- `app/src/main/java/com/example/host/service/ExamServerService.kt`
- `app/src/main/java/com/example/host/ui/HostViewModel.kt`
- `app/src/main/java/com/example/host/ui/HostStatusScreen.kt`
- `app/src/main/java/com/example/ui/theme/Color.kt`
- `app/src/main/java/com/example/ui/theme/Type.kt`
- `app/src/main/java/com/example/ui/theme/Theme.kt`
- `app/src/main/res/values/strings.xml`
- `app/src/main/res/values/themes.xml`
- `app/src/main/res/drawable/exammaker_host_icon_1797076989855.jpg`
- `app/src/main/res/drawable/ic_launcher_foreground.xml`
- `app/src/main/res/drawable/ic_launcher_background.xml`
- `app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` & `ic_launcher_round.png` (replaced template `.webp` files)
- `app/src/test/java/com/example/host/ExamMakerKtorRoutesTest.kt`
- `app/src/test/java/com/example/ExampleRobolectricTest.kt`

---

## Tests Run

| Command | Result | Notes |
|---|---|---|
| `./gradlew :app:testDebugUnitTest` (S0 baseline) | PASSED | Template tests from cache (`5s`) |
| `./gradlew :engine:test --rerun-tasks --info` | PASSED | All 3 OpenAPI `x-test-vectors` (`CZPR-PZS3`, `bd67a918...`, Ed25519 signature) + modified receipt rejection + all engine scenario tests passed. |
| 200-student slow PIN hash benchmark (inside `ExamEngineTest`) | PASSED (measured) | `PBKDF2-HMAC-SHA256`, `iterations=20000`: **1268.84 ms total (6.34 ms/login)** sequentially on container JVM. |
| `./gradlew :engine:test :app:testDebugUnitTest --rerun-tasks` | PASSED | `:engine:test` + `ExamMakerKtorRoutesTest` (live `ExamHttpServer` CIO socket `/v1/hello` & `/v1/login` + graceful stop, all student HTTP routes, 413 check, release-mode plain HTTP guard, secret-free logs) + `ExampleRobolectricTest` (app name, `specialUse` service manifest type, Compose UI) + `ExampleUnitTest` (`BUILD SUCCESSFUL in 21s`). |
| `compile_applet` | PASSED | Full Android debug APK compiled after `ClosedWatchServiceException` fix. |

**Not tested yet:** Real Android device runtime, real Wi-Fi LAN connections, multi-hour foreground service survival, Android API 24 device execution, thermal/battery behavior, 10–200 client load tiers. No student capacity is claimed.

---

## Security Notes

- **Debug plain HTTP ONLY:** `ExamHttpServer` strictly refuses to start plain HTTP when `BuildConfig.DEBUG == false`. Do **not** use debug HTTP builds for real exams.
- **Persistence is in-memory only (S2):** Restarting the app loses all runtime exam state, sessions, answers, and audit logs. Do not use until S4 SQLite WAL persistence is built.
- **No secrets in logs:** Ktor request logging emits only method, path, HTTP status, and latency. Engine audit entries never record PINs, tokens, or private keys. Verified in `ExamEngineTest` and `ExamMakerKtorRoutesTest`.
- **No answer keys leaked:** `ServerQuestion.answerKey` is never mapped into `QuestionPayload` / `ExamPayload` or any other student response.
- **Ephemeral receipt key (S2):** `HostController` generates a fresh in-memory Ed25519 key pair on process start. Persistent Keystore-backed key storage is planned for S3.
- **Ed25519 & PBKDF2 compatibility:** Pure-Java `net.i2p.crypto:eddsa:0.3.0` and custom RFC 2898 PBKDF2 over `HmacSHA256` avoid Android API 26+/33+ JDK crypto gaps.

---

## Decisions Made

1. Created a true pure-Kotlin/JVM `:engine` Gradle module (enforcing zero Android imports at compile time).
2. Used Ktor 3.1.2 CIO (`ktor-server-cio`) for its pure-Kotlin coroutine model and lightweight footprint on Android API 24+.
3. Used `net.i2p.crypto:eddsa:0.3.0` for Ed25519 compatibility down to Android API 24.
4. Used `android:foregroundServiceType="specialUse"` to avoid Android 15+ `dataSync` 6-hour timeout limits during multi-hour proctored exams.
5. Defaulted `LateAnswerPolicy` to `RejectAfterDeadlinePolicy` (`LATE_REJECTED`) pending owner decision.
6. Left `api/openapi.yaml` untouched and kept student client isolation explicit in `QUESTIONS.md`.

---

## Next Steps

1. Merge `:engine` and `:app` host code into `sharjahphc-create/examaker` alongside the student client (keeping student client separate with no `INTERNET` added by this work), and update GitHub Actions to run `:engine:test` + `:app:testDebugUnitTest`.
2. Answer open items in `QUESTIONS.md` (especially `handover.md`, late-answer rule, distribution channel, and `FORBIDDEN` error code).
3. Start **Milestone S3**: TLS 1.2+ certificate generation, Keystore-backed Ed25519 & TLS keys, QR URI with `fp` + `pk`, WSS `/v1/live`, admin password setup, and real SPKI pinning test against the student client.
