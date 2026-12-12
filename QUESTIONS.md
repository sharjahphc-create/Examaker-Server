# ExamMaker Android Server Host — Questions & Open Decisions

This file records gaps, contradictions, and open decisions found during Milestone S0–S2. Nothing here is guessed silently.

---

## 1. Repository / Workspace Gaps Found in S0

1. **Existing student client and Git metadata not present in workspace**
   - This AI Studio workspace started from a single-module `:app` template (`com.example`, `Greeting("Android")`).
   - `.git`, `.github/workflows/`, `api/openapi.yaml`, `handover.md`, and the student client source files referenced in the prompt (`https://github.com/sharjahphc-create/examaker`) were not present on disk in this container.
   - Four reference files were provided as attachments in `public/assets/aistudio/`: `handover_android_server_12ec571c.md`, `handover_android_5e0fa4f9.md`, `openapi_7ea9c8ed.yaml`, and `DECISIONS_a06798de.md`.
   - **Action needed:** When integrating into the real `examaker` GitHub repository, keep the student client and server host as separate apps/modules (do not add `INTERNET` or Ktor dependencies to the student client) and update the existing GitHub Actions workflow to run `:engine:test` alongside `:app:testDebugUnitTest`.

2. **Missing `handover.md` (main shared handover)**
   - Referenced by both `handover_android_server.md` and `DECISIONS.md`, but not attached in this workspace.
   - We followed `openapi_7ea9c8ed.yaml`, `DECISIONS_a06798de.md`, and the Android handover attachments. Please attach `handover.md` before Milestone S3 so any shared rules in Sections 6, 8, 9, and 14 can be cross-checked directly.

3. **Separate Gradle module `:engine`**
   - Unlike the handover's caveat (which anticipated AI Studio might block new Gradle modules), adding a pure Kotlin/JVM `:engine` module succeeded cleanly (`org.jetbrains.kotlin.jvm` + `org.jetbrains.kotlin.plugin.serialization`). `:engine` has zero Android plugins or imports.

---

## 2. Open Contract & Engine Decisions

4. **Late-answer rule (`LATE_REJECTED`) — undecided**
   - `api/openapi.yaml` (`x-open-questions`) notes that the post-deadline rule (grace window vs strict reject) is undecided.
   - Implemented behind `LateAnswerPolicy` in `:engine`. Default is `RejectAfterDeadlinePolicy`, which returns `AnswerAckStatus.LATE_REJECTED` for events arriving after `studentDeadlineMs` without advancing `lastAcceptedSequence`.
   - **Question:** If an answer is `LATE_REJECTED`, should the student's client stop retrying that event, and should later events in the same batch remain blocked at that sequence number?

5. **Stale unknown `eventId` (`sequenceNumber < expectedSequence`)**
   - `api/openapi.yaml` defines `ACCEPTED`, `DUPLICATE`, `SEQUENCE_GAP`, `REJECTED`, and `LATE_REJECTED`.
   - For an unknown `eventId` with `sequenceNumber < lastAcceptedSequence + 1`, the engine currently returns `REJECTED` (`"Stale sequence number"`). Please confirm if a different status/reason is preferred.

6. **HTTP status code for `ACCOUNT_LOCKED` and wrong token type**
   - `api/openapi.yaml` documents `ACCOUNT_LOCKED` under `'401'` (`InvalidCredentials`), so `/v1/login` returns `401` with `code = ACCOUNT_LOCKED` (with `retryAfterMs` when time-locked, or `retryable = false` when locked by `"Not me"`).
   - Wrong token type (student token on admin functions, or admin token on student routes) returns `403` with `code = INVALID_CREDENTIALS` because `ErrorCode` does not define a separate `FORBIDDEN` enum value. Consider adding `FORBIDDEN` to `api/openapi.yaml` in a reviewed contract edit.

7. **POST `/v1/submission` when already submitted or after `ENDED`**
   - Per `api/openapi.yaml`, `POST /v1/submission` is idempotent by `idempotencyKey`. Currently, at most one submission record is committed per `(examId, studentId)`, and repeated or concurrent calls return that same signed receipt (preventing duplicate receipts).
   - When the exam is `ENDED`, unsubmitted students are finalized by the server (`serverFinalized = true`), and `GET /v1/submission` returns that receipt. New `POST /v1/submission` attempts when no prior submission exists return `409 EXAM_ENDED`.

8. **Limits (`api/openapi.yaml` `x-open-questions`)**
   - Provisional defaults used in `EngineSecurityConfig`: max 50 events/batch, max 8 KB answer request body (`413 PAYLOAD_TOO_LARGE`), max 5,000 chars for `SHORT_ANSWER`, max 5 failed PIN attempts before 5-minute lockout, 30 s heartbeat disconnect threshold. Confirm final values before S6/S7.

9. **Ed25519 library & minimum Android API level**
   - JDK `Signature.getInstance("Ed25519")` requires Java 15+ and Android API 33+ (built-in Conscrypt); it is **not** available on `minSdk 24`.
   - `:engine` uses **`net.i2p.crypto:eddsa:0.3.0`** (pure Java, ~110 KB, zero transitive dependencies, zero Android imports). It works identically on JVM 11+ and Android API 24+, and passed the exact `x-test-vectors.receiptSignature` test vector.
   - Similarly, `SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")` requires Android API 26+, so `Pbkdf2HmacSha256PinHasher` implements RFC 2898 PBKDF2-HMAC-SHA256 directly over `javax.crypto.Mac("HmacSHA256")` (available on API 1+ and JVM 11+).

10. **PBKDF2 iteration count for 200-student login burst**
    - Measured on container JVM (`20,000` iterations): **1,268.84 ms total (6.34 ms/login)** sequentially.
    - Real Android phone CPUs (especially budget classroom devices) will be slower. Confirm target host device models and benchmark on-device in S7 before locking the production iteration count.

11. **Ktor server engine & TLS (Milestone S3)**
    - S2 uses **Ktor 3.1.2 CIO** (pure Kotlin coroutines, lightweight, runs on Android API 24+ and JVM `testApplication`).
    - **Important for S3:** Verify whether Ktor CIO server supports TLS (`sslConnector`) cleanly on Android API 24+, or switch to a Ktor engine / TLS termination approach that supports TLS 1.2+ and SPKI pinning on target Android devices.

12. **Foreground service type (`specialUse`) & distribution channel**
    - `ExamServerService` declares `android:foregroundServiceType="specialUse"` with `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`. Unlike `dataSync` (which Android 15+ limits to 6 hours per 24h) and `shortService` (~3 min), `specialUse` has no runtime timeout for multi-hour proctored exams.
    - If distributed on Google Play, `specialUse` requires Play Console review justification. Confirm intended distribution channel (Play Store vs direct APK / MDM).

13. **AI Studio template plugins kept in `app/build.gradle.kts`**
    - Unused Firebase/Retrofit/Room/Moshi runtime dependencies were commented out to reduce APK size and stay offline-capable.
    - The template `google-services` / `secrets` plugins and `signingConfigs` were kept intact so AI Studio builds and `MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API` platform metadata remain valid. When extracting into the dedicated server app repo on GitHub, remove unused template plugins.
