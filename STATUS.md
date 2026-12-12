# ExamMaker Android Server Host — STATUS

**Last updated:** Milestone S3 — Secure Serving (S4 SQLite/Backup not started)  
**Branch / Git:** No `.git` directory inside this AI Studio container (see `QUESTIONS.md` #1).  
**CI workflow:** `/.github/workflows/build.yml` — **workflow prepared, awaiting a green GitHub run** (not claimed verified until an owner-reported GitHub Actions run succeeds).  
**API contract:** `/api/openapi.yaml` (`0.2.0-draft`) — single working copy preserved unchanged since Fix & Hardening; all three `x-test-vectors` preserved unchanged.

---

## Baseline (S0–S2 + Fix & Hardening)

- Modules `:app` (Android Ktor Netty host + Compose admin/status UI) and `:engine` (pure Kotlin/JVM exam engine, zero Android imports).
- Baseline S0–S2 and Fix & Hardening passed `:engine:test`, `:app:testDebugUnitTest`, `:app:assembleDebug`, and `compile_applet`.
- Existing `release` and `debugConfig` `signingConfigs` in `app/build.gradle.kts` remain untouched.

---

## Completed in Milestone S3 (Secure Serving)

### Tested Locally — Pure-JVM Engine & Crypto (`:engine`)
- **TLS X.509 & SPKI Fingerprint (`TlsPrimitives.kt`):**
  - Pure-JVM self-signed EC P-256 (`secp256r1`, `SHA256withECDSA`) X.509 v3 certificate generator in pure DER (`BasicConstraints cA=false`, `KeyUsage digitalSignature | keyEncipherment`, `ExtKeyUsage id-kp-serverAuth`, `SAN` with active LAN IP + `127.0.0.1`), packaged as PKCS#12.
  - Separate TLS key identity from the Ed25519 receipt signing key; computes canonical `fp` (`64`-char lowercase hex SHA-256 of SubjectPublicKeyInfo) and `VerificationCode` (`XXXX-XXXX` Crockford Base32 from `SHA-256(fp || pk)`).
  - `TlsCertificateProvider` interface + `InMemoryTlsCertificateProvider` with fail-closed `TlsCertificateException` when corrupted or `allowCreate = false`.
- **Canonical Join URI (`JoinQrUri.kt`):**
  - Formats and strictly validates `exammaker://join?v=1&host=...&port=8443&code=...&fp=...&pk=...` (rejects invalid version, non-IPv4/loopback/blank host, non-positive port, invalid `fp`/`pk` hex lengths).
- **Teacher Admin Password & Live WebSocket Authorization (`ExamEngine.kt`, `DomainModels.kt`, `Repositories.kt`, `InMemoryRepositories.kt`):**
  - First-run admin password setup (`>= 8` chars), salted PBKDF2-HMAC-SHA256 (`20,000` iterations) verification, 5-attempt / 5-minute lockout (`AdminAuthLockedException` + `TeacherAlert`), password change, admin logout (`adminToken` revocation), and `FORBIDDEN` (`403`) rejection when student tokens invoke admin actions.
  - `ExamEngine.authorizeLiveWebSocket` enforces per-client WebSocket connection rate limiting and `Authorization: Bearer <studentSessionToken>` (`authenticateStudent`: rejects revoked/missing/expired sessions with `401` and admin tokens with `403 FORBIDDEN`) and emits `LiveDispatchEvent` callbacks (`ExamStatusChanged`, `DeadlineExtended`, `SessionRevoked`) on state changes.

### Tested Locally — Ktor Netty TLS, WSS `/v1/live`, QR & Compose Admin UI (`:app`)
- **HTTPS Server (`ExamHttpServer.kt`):**
  - Switched from Ktor `CIO` to Ktor `Netty` (`ktor-server-netty:3.1.2`) serving `TLSv1.2` / `TLSv1.3` with `enableHttp2 = false` (HTTP/1.1 + WebSockets over TLS on port `8443` or dynamic `0` in tests).
  - Plain HTTP (`DEBUG_HTTP_TEST_ONLY`) and wildcard `0.0.0.0` bind remain strictly prohibited outside `BuildConfig.DEBUG`.
  - Verified over real localhost TLS with OkHttp `CertificatePinner` (`sha256/...` of SPKI): matching pin returns `200 OK` on `/v1/hello` and `/v1/login` over TLS 1.2/1.3; mismatched pin fails closed with `SSLPeerUnverifiedException`.
- **`WSS /v1/live` (`ExamMakerKtorApp.kt`, `LiveWebSocketHub.kt`):**
  - Enforces student Bearer token strictly in the `Authorization` header via a route-scoped Ktor plugin (`LiveWsAuth`) — rejects query-string tokens (`?token=...`) and missing tokens with `401`, rejects admin tokens with `403 FORBIDDEN`, and leaves all non-`/v1/live` REST routes unaffected.
  - Pushes initial `time.sync` and `exam.status`, broadcasts `exam.status` transitions (`ACTIVE` -> `PAUSED` -> `ACTIVE`), sends `time.extension` to targeted students, and pushes `session.revoked` (`NOT_ME` / `REPLACED`) before closing targeted student sockets.
- **QR Rendering & Admin Lock/Unlock Compose UI (`QrCodeRenderer.kt`, `HostViewModel.kt`, `HostStatusScreen.kt`, `MainActivity.kt`):**
  - ZXing `QRCodeWriter` renders `exammaker://join?...` QR bitmaps (round-trip tested with ZXing `QRCodeReader`).
  - `HostStatusScreen` gates server controls behind first-run admin password setup (`>= 8` chars + confirmation) and password unlock, shows TLS status (`8443`, `fp` fingerprint), displays QR code + `XXXX-XXXX` verification code + explicit honest notice explaining QR pinning vs manual join code comparison, and surfaces a prominent network-change warning banner when host IP changes mid-exam with a one-tap **Rebind Server** action.
  - UI flows verified in `ExampleRobolectricTest` (admin setup validation, QR card, verification code, honest notice, and network-change warning banner).

### Implemented, NOT Device-Tested
- **`AndroidKeystoreTlsCertificateProvider` (`app/src/main/java/com/example/host/crypto/AndroidKeystoreTlsCertificateProvider.kt`):**
  - Stores host EC P-256 private key + self-signed cert in a PKCS#12 file wrapped by an `AndroidKeyStore` AES-256-GCM master key (separate alias from receipt signing key) with atomic file replacement and fail-closed startup guard (`HostRuntimeState.ERROR`).
  - **Status:** implemented, not device-tested (JVM/Robolectric lacks hardware/OS `AndroidKeyStore`).
- **`AndroidKeystoreReceiptKeyProvider` (`app/src/main/java/com/example/host/crypto/AndroidKeystoreReceiptKeyProvider.kt`):**
  - Implemented with fail-closed wrapping in `AndroidKeyStore`; **not device-tested**.
- **`FileAdminPasswordStore` (`app/src/main/java/com/example/host/crypto/FileAdminPasswordStore.kt`):**
  - Atomic file persistence (`0600`) for admin PBKDF2 password hash/salt and server-side lockout state; **file-backed path on physical Android OS not device-tested** (`InMemoryAdminPasswordStore` exercised in JVM/Robolectric tests).
- **`LocalNetworkMonitor.registerNetworkChangeCallback` & `ExamServerService` live Wi-Fi rebind:**
  - `ConnectivityManager.NetworkCallback` detects IPv4 link changes and notifies `ExamServerService` / `HostController` to surface the banner and rebind; **not tested on physical Wi-Fi / hotspot hardware**.

### Prepared, Awaiting Green GitHub Run
- **`/.github/workflows/build.yml` (`Android Server CI`):**
  - Configured for `api/openapi.yaml` schema validation, `:engine:test`, `:app:testDebugUnitTest`, and `:app:assembleDebug`.
  - **Status:** workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes).

---

## Not Completed (Planned for Later Milestones — Not Started)

- **S4 (Persistence & backup):** Room/SQLite WAL database implementing `:engine` repository interfaces, versioned migrations, crash/process-death recovery, integrity checks, and passphrase-encrypted backup/restore.
- **S5 (Power & readiness):** Partial wake lock & Wi-Fi lock during active exams, thermal/battery/storage readiness checks.
- **S6 (Teacher features):** Teacher API, roster CSV import, live dashboard, pause/extend controls, results, regrade, export, make-up exam.
- **S7 (Device certification):** Physical Wi-Fi & 200-student burst benchmarks on target hardware, and review replacing `net.i2p.crypto:eddsa:0.3.0`.

---

## Tests Run (Milestone S3 Verification)

| Check / Command | Result | Exact Observed Scope |
|---|---|---|
| `./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug --rerun-tasks --stacktrace --console=plain` | PASSED (`2m 19s`, 52 tasks executed) | `:engine:test`: **31/31 passed** (`ContractTestVectorsTest`: 3, `ExamEngineTest`: 25 — including S3 admin password setup/lockout/rotation + WS auth tests, `TlsAndQrTest`: 3 — EC P-256 cert + SPKI pin + `JoinQrUri` + `VerificationCode`).<br>`:app:testDebugUnitTest`: **13/13 passed** (`ExamMakerKtorRoutesTest`: 8 — bounded streaming, chunked 4 KB/8 KB limits, full HTTP lifecycle, Netty TLS + OkHttp SPKI pinning & mismatch failure, WSS `/v1/live` header auth/FORBIDDEN/events/revocation, ZXing QR round-trip; `ExampleRobolectricTest`: 4 — app name, `specialUse` service, debug-only cleartext, S3 Compose admin setup/QR/network warning UI; `ExampleUnitTest`: 1).<br>`:app:assembleDebug`: debug APK built cleanly. |
| `compile_applet` | PASSED | Full AI Studio Android build succeeded. |
| `.github/workflows/build.yml` (GitHub Actions) | **Prepared, not yet verified** | Workflow prepared, awaiting a green GitHub run (not claimed verified until an owner-reported GitHub Actions run passes). |

---

## Known Issues & Security Notes

- **Hardware KeyStore & physical network paths not device-tested:** `AndroidKeystoreTlsCertificateProvider`, `AndroidKeystoreReceiptKeyProvider`, `FileAdminPasswordStore`, and `ConnectivityManager.NetworkCallback` Wi-Fi IP roaming must be verified on a real Android device or streaming emulator.
- **Ed25519 provider (`net.i2p.crypto:eddsa:0.3.0`):** Works on Android API 24+ and JVM 11+, but should be security-reviewed or replaced with a maintained provider before production release.
- **Plain HTTP restricted to debug builds:** `ExamHttpServer` throws `IllegalStateException` if plain HTTP or `0.0.0.0` wildcard bind is attempted outside `BuildConfig.DEBUG`.
- **In-memory exam state (S2–S3):** Roster, sessions, answers, and audit logs remain in-memory (`InMemoryExamStore`) until Milestone S4 SQLite WAL persistence is built. (Only TLS cert, receipt signing key, and admin password hash persist across app restarts via encrypted/private files.)
- **No physical Wi-Fi / capacity claims:** Real multi-device Wi-Fi LAN stability, foreground service survival, thermal throttling, and 200-student hardware load remain untested until Milestones S5–S7.
