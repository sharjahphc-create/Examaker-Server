# ExamMaker — Android Server Host Handover

**Document type:** Platform handover (Android server host only)\
**Project:** ExamMaker\
**Companion to:** `handover.md` (Revision 2, shared rules) and
`handover_android.md` (Part B is expanded here; Part A, the student
client, is built separately)\
**Status:** Proposed — not yet implemented or verified\
**Scope:** The teacher's Android device running the exam server\
**Not in scope:** the Android student client, the Windows host

------------------------------------------------------------------------

## 1. Purpose

This document guides the next developer or AI coding agent (for example
Google AI Studio Build mode) to build and test the **Android server
host**: a phone or tablet that runs the shared ExamMaker server engine
for a local, offline classroom exam.

**Important:** this is a design handover, not evidence that anything is
built or tested. Do not claim any student capacity until tests pass on
that device model and a real Wi-Fi network. Android hosting is a
portable option; the Windows host remains the reference for 200
students.

## 2. Prerequisites and ordering

-   The **student client** exists (or is being built) against a server
    interface. The server must match the same API contract.
-   The **API contract** is `api/openapi.yaml` (draft 0.1.0, student
    routes only), decided in `DECISIONS.md`. Server and client both
    follow it; neither invents endpoints or fields. Changes go through
    `QUESTIONS.md` and a reviewed edit to the contract, never silently
    in code. The contract includes known-answer test vectors that both
    sides must reproduce.
-   Ideally the **Windows host** reaches its tests first, so the shared
    engine is proven off-device. If the Android server is built first,
    keep the engine in a separate pure-Kotlin module so Windows can
    reuse it unchanged.
-   Do not create a second, divergent exam engine for Android.

## 3. Architecture for this repo

Recommended module layout (adjust after repository inspection):

```text
/api            API contract (OpenAPI), error formats, event schemas
/engine         Pure Kotlin/JVM. No Android classes.
                Exam and session state machines, answer events,
                idempotency, submission + receipts, grading,
                audit chain, roster, sections.
                Repository INTERFACES for persistence.
/host-android   Android app: foreground service, Ktor server,
                persistence implementation, teacher UI, readiness.
/tests          Engine tests run on the JVM without a device.
```

Rules:

-   Everything in `/engine` runs and is tested on a plain JVM, so the
    same code can later run in the Windows host.
-   `/host-android` contains only Android-specific concerns: service
    lifecycle, notification, wake and Wi-Fi locks, Keystore, file
    access, network detection, and the teacher screens.
-   Persistence is behind interfaces in `/engine`. Share the schema
    where practical (for example with a multiplatform SQL layer, if the
    repository already uses one). Do not introduce a second database
    abstraction if a sound one exists.

## 4. Responsibilities of the Android server host

### 4.1 Foreground service and lifecycle

-   Starts **only through a visible teacher action**, never silently.
-   Runs in a **foreground service** with a persistent notification
    showing status and a **Stop** action. Request the notification
    permission on versions that require it.
-   Choose and justify the **foreground service type**. Requirements and
    runtime limits for these types have changed across recent Android
    versions and some types are time-limited; verify against current
    Android documentation and test multi-hour sessions on the oldest
    and newest supported versions.
-   Assume Android can kill the process. Persist enough state to
    recover exam state, sessions, and pending commits; do not rely on
    automatic restart behavior.
-   **Cold start after an unclean stop:** run integrity checks, verify
    the audit chain, and show the teacher what was recovered.
-   **Graceful stop:** stop accepting connections, finish in-flight
    commits, checkpoint the database, flush the audit log.
-   Hold a CPU wake lock and a Wi-Fi lock only while an exam is active,
    and release them afterwards.

### 4.2 Network

-   Run an HTTPS (TLS) server with WebSocket support (proposed:
    Ktor; evaluate its engines for Android compatibility, TLS support,
    and performance on real devices).
-   Bind to the active Wi-Fi or Ethernet interface; never expose a
    public address; no router port forwarding.
-   Show address, port, short address, and a **QR code** containing the
    address, join code, and certificate fingerprint (9.2 in main
    handover).
-   Detect network changes and address changes, warn the teacher, and
    refresh the QR code.
-   Do not depend on mDNS or discovery as the only way to join.
-   Hotspot hosting (phone is both server and hotspot) gives
    unpredictable addresses and lower capacity. Treat it as small-group
    use only and test it separately.

### 4.3 Security

-   TLS for all traffic. Generate the server key and certificate on
    first start; store the private key with the Android Keystore where
    practical. Verify the certificate-generation approach on supported
    Android versions; it may need a library.
-   Admin password set at first run (hashed, lockout on failures).
    Teacher and student credentials use different token types.
    Teacher/admin routes must not accept student credentials (9.4).
-   PINs and session tokens stored **hashed**; tokens are random,
    exam-scoped, expiring, and revocable (9.3).
-   Rate limits on login and request size and validation limits on
    every payload.
-   Hash-chained audit log and signed receipts (9.6).
-   No PINs, tokens, keys, or credentials in logs, URLs, backups, or
    source control.
-   Answer keys never leave the server before authorized release.

### 4.4 Persistence

-   Database and secrets in **app-private storage**.
-   SQLite with WAL, foreign keys, explicit transactions for answer
    writes and submissions, a controlled write queue, versioned
    migrations, and integrity checks (Section 8 of main handover).
-   Acknowledge an answer **only after durable commit** (6.3).
-   Test the chosen settings on real flash storage; write latency
    varies widely between devices.
-   Never run migrations while an exam is active.

### 4.5 Power, heat, storage

-   Strongly recommend keeping the device plugged in, cool, and
    ventilated.
-   Readiness check reads battery level, charging state, battery-saver,
    free storage, and (where available) thermal state, and warns or
    blocks on unsafe states.
-   Guide the teacher to exclude the app from aggressive battery
    optimization. What is allowed depends on the distribution channel
    and on manufacturer settings; document findings per device model.
-   Warn clearly: "An Android host may not support large classes."
    Show the validated capacity for the current device if one is
    recorded.

### 4.6 Backup and recovery

-   Automatic backups during the exam to a **second location**
    (user-chosen folder or removable storage via the platform file
    access mechanism) and a final backup after the exam (8.1).
-   **Export everything now:** encrypted export of answers,
    submissions, and audit events.
-   Backups encrypted with the teacher's passphrase; warn that a lost
    passphrase cannot be recovered. Carry an integrity hash; verify on
    restore.
-   Restore onto a clean install must work and be tested.

### 4.7 Teacher interface (phone-sized)

-   Readiness check, roster CSV import, sections, practice mode, live
    dashboard, pause and extensions, student recovery, results,
    question analysis, regrade, export, and make-up exam, staged as in
    main handover 10.7.
-   Prioritize a one-line plain status ("198 of 200 submitted. 2
    disconnected; their answers are safe on their devices.") and the
    **Needs review** list.
-   Use the platform file picker for CSV import and result export.

## 5. Milestones

Mark each as planned, implemented, or tested in the session report.

**S0 — Discovery**

-   Inspect the repository, existing Android code, API contract,
    minimum SDK, build tooling.
-   Record branch, commit, build status, baseline tests.

**S1 — Engine and contract (no Android needed)**

-   Confirm the existing `api/openapi.yaml` draft; do not fork or
    rewrite it. Reproduce its three test vectors (verification code,
    answers hash, receipt signature) in engine tests.
-   Implement in `/engine`: session and exam state machines, answer
    events with idempotency, submission with receipt, audit hash chain,
    roster, token handling.
-   JVM unit tests for scenarios 3–9, 24, 26, 27 of main handover
    Section 14.

**S2 — Host skeleton**

-   Foreground service, notification with Stop, status screen, health
    endpoint, structured logging without secrets.
-   Process-death recovery and graceful stop.

**S3 — Secure serving**

-   TLS, certificate generation, QR with fingerprint, admin password,
    route separation, rate limits.

**S4 — Persistence and backup**

-   Database implementation, integrity checks, backups, export,
    restore.

**S5 — Power and readiness**

-   Wake and Wi-Fi locks, battery, thermal, storage checks, readiness
    screen.

**S6 — Teacher features**

-   Roster, sections, practice mode, dashboard, pause and extensions,
    results, regrade, export, make-up.

**S7 — Device certification**

-   Tiered tests per device (10, 30, 60, 100, 200) with real student
    devices on real Wi-Fi; fill the capacity register (Section 8).

## 6. Test plan

Run the shared scenarios in main handover Section 14 where they apply,
plus:

1.  Host runs a multi-hour exam on the oldest and newest supported
    Android versions without the service being stopped.
2.  Swipe the app from recents, lock the screen, enable battery saver:
    behavior recorded and warnings shown where needed.
3.  Force-stop during answer traffic; restart; confirm recovery, no
    acknowledged answer lost, and audit chain intact.
4.  Switch Wi-Fi or change the device address: teacher warned, QR
    refreshed, students reconnect.
5.  Student credential against teacher routes is rejected; wrong
    certificate fingerprint is refused by the client.
6.  Low battery and low storage before and during an exam.
7.  Overheating test with full load and charger connected.
8.  Backup to chosen storage and restore on a clean device.
9.  Login burst, answer bursts, and simultaneous submissions at each
    tier, with representative student devices on real Wi-Fi.
10. Hotspot mode tested separately and labeled small-group only.
11. Logs, crash reports, and backups inspected: no PINs, tokens, keys,
    or credentials.

Record per test: device model, Android version, battery and charging
state, network topology, client count, duration, CPU and memory,
database write latency, p50/p95/p99 latency, TLS handshake time,
disconnects, reconnect time, failed requests, answer acknowledgements,
submissions verified, and failures.

## 7. Cautions

-   Do not claim student capacity from simulated or localhost tests.
-   Do not make a phone hotspot the standard large-class setup.
-   Do not start the server without a visible teacher action.
-   Do not rely on the service staying alive; design for process death.
-   Do not put exam rules in `/host-android`; use `/engine`.
-   Do not invent API endpoints outside the contract.
-   Do not log secrets; do not send answer keys early.
-   Do not run migrations or updates during an active exam.
-   Do not replace working features without a migration and regression
    plan.

## 8. Device and capacity register

  -----------------------------------------------------------------------
  Device model   Android   Network    Validated   Notes
                 version   setup      capacity
  -------------- --------- ---------- ----------- -----------------------
  (not tested)   —         —          —           —
  -----------------------------------------------------------------------

Only record a capacity that passed the acceptance tests on that device.

## 9. Open decisions

  -----------------------------------------------------------------------
  Decision                            Notes
  ----------------------------------- -----------------------------------
  Server framework and engine for     Compatibility, TLS, performance on
  Android                             real devices

  Foreground service type             Must match current platform policy

  Certificate generation method       May require a library; verify

  Teacher UI in the host app or a     Route separation and pairing (9.4)
  paired client?

  Backup storage method               Folder, removable storage, or
                                      another device

  Minimum supported Android version   Affects service rules, TLS, storage

  Supported host device models        Needed for the capacity register

  Distribution channel                Affects permitted permissions
  -----------------------------------------------------------------------

## 10. Session reporting format

After each session, update this file with: **Completed**, **Not
completed**, **Files changed** (exact paths), **Tests run** (commands
and results), **Known issues**, **Security notes**, **Decisions made**,
**Next steps**, **Build status**, and **Device and capacity evidence**.
Clearly distinguish implemented, tested, and merely planned work.

## 11. How to use with Google AI Studio

1.  Open the **existing student-client repository** (Import from
    GitHub) so the server lives next to the client and shares the
    contract. Keep the student app working; its CI must stay green.
2.  Attach: `handover.md`, `handover_android.md`,
    `handover_android_server.md`, `DECISIONS.md`, and
    `api/openapi.yaml`.
3.  Turn on GitHub sync so each change is pushed, then share the repo
    link for review.
4.  Run **Prompt 1** first. Use one prompt per milestone.
5.  **Module caveat:** the current repository is a single `:app`
    module with AI Studio signing settings that must not be modified.
    If AI Studio cannot add new Gradle modules, it must say so in
    `QUESTIONS.md` and keep the engine as a separate package with **no
    Android imports**, so it can be extracted into a pure-Kotlin module
    later without rewriting.

## 12. Prompt for AI Studio

### Prompt 1 — Engine and host skeleton against the existing contract (S0–S2)

```text
Build the ANDROID SERVER HOST for "ExamMaker", an offline, local-network exam system. The Android student client already exists in this repository and its CI is green. Keep it working.

CONTEXT
Attached: handover.md (shared rules), handover_android.md, handover_android_server.md (this scope), DECISIONS.md (decided answers), and api/openapi.yaml (draft contract). They describe a DESIGN, not existing server code. Follow them exactly. If something is unclear or contradictory, write it to QUESTIONS.md instead of guessing. Do not claim anything is secure, tested, or complete unless it is.

FIRST (S0)
Inspect the repository: modules, build tooling, signing configs (do NOT modify the existing signingConfigs, they are required by AI Studio), CI workflow, and the student client's models. Record branch, build status, and baseline tests in STATUS.md before changing anything. If you cannot add a new Gradle module, say so in QUESTIONS.md and put the engine in a separate package with no Android imports.

SCOPE OF THIS MILESTONE (S1 + S2)
1. CONTRACT: api/openapi.yaml is the source of truth. Do NOT rewrite it, add endpoints, or add fields. If it is wrong or incomplete, log it in QUESTIONS.md. Implement the student routes as written: /v1/hello, /v1/login, /v1/session/confirm, /v1/session/not-me, /v1/session/state, /v1/exam, /v1/assets/{assetId}, /v1/answers, /v1/heartbeat, /v1/submission (POST and GET), /v1/lifecycle-events, and document the WSS /v1/live behavior as a TODO for a later milestone.
2. ENGINE (pure Kotlin/JVM, NO Android imports): exam state machine (NOT_STARTED, ACTIVE, PAUSED, ENDED); per-student deadlines with extensions; roster and sessions (one active session per student; replacement needs teacher approval); login with hashed PINs (use a deliberately slow hash and measure its cost for a 200-student login burst); random exam-scoped session tokens stored hashed, with expiry and revocation; rate limiting and lockout; "not me" locks that student_id and raises a teacher alert; answer events with idempotency (same eventId returns DUPLICATE, never a second record) and strict sequence rules (accept only the next expected sequence, otherwise SEQUENCE_GAP with expectedSequence); acknowledge ONLY after a durable commit (repository interface plus an in-memory implementation with failure injection before and after commit); explicit "cleared" answers; server finalization at exam end (serverFinalized = true); idempotent final submission; signed receipt using Ed25519 over the exact canonical string in the contract; hash-chained append-only audit log; separate admin/teacher token type that student tokens can never use. Define persistence as repository INTERFACES.
3. ED25519 NOTE: the engine must not depend on Android classes. Use the JDK's Ed25519 or a small pure library, and record in QUESTIONS.md whether it works on the lowest Android API level you plan to support.
4. LATE ANSWERS: the late-answer rule is undecided. Put it behind a policy interface, default to rejecting answers after the student's deadline with status LATE_REJECTED, and log the open decision.
5. TEST VECTORS (required): add JVM tests that reproduce the three vectors in the contract's x-test-vectors block: verification code CZPR-PZS3, answers hash bd67a918..., and the Ed25519 receipt signature. Also add a test that verifies a modified receipt FAILS.
6. OTHER ENGINE TESTS: valid and invalid login; lockout after repeated failures; duplicate answer events; answer changed several times; ack-after-commit with simulated failure before and after commit; sequence gap handling; two simultaneous submissions; expired, revoked, and replaced tokens; student token rejected on admin functions; "not me" lock; server finalization at exam end; audit chain tamper detection; no answer keys ever appear in any response.
7. HOST (Android): a FOREGROUND SERVICE that runs the engine behind a local Ktor server (or the repository's existing stack; justify the choice). Start ONLY from a visible button, show a persistent notification with a Stop action, stop gracefully, declare and justify the foreground service type. Status screen (running, uptime, address, port) and /v1/hello. For this milestone the server may listen over plain HTTP in DEBUG builds ONLY, clearly labeled "NOT SECURE - development only" and impossible to enable in release builds. TLS, certificate generation, QR fingerprint, database persistence, backups, and teacher features are LATER milestones; leave interfaces and TODO markers and do not present them as done.
8. The student app must not receive new permissions or dependencies from this work. Do not add INTERNET to the student app. Keep the server and student as separate apps.

RULES
- Never send answer keys to clients.
- No exam rules in the Android host layer; they belong in the engine.
- No PINs, tokens, or keys in logs or URLs.
- Never run migrations during an active exam.
- Keep CI green: update the GitHub Actions workflow only as needed to run the new tests.
- Small commits with clear messages.

OUTPUT
- STATUS.md updated with: Completed, Not completed, Files changed, Tests run (commands and results), Known issues, Security notes, Decisions made, Next steps. Clearly separate implemented, tested, and merely planned work.
- QUESTIONS.md for anything unclear or contradictory.
```

### Later prompts (one per milestone, keep each small)

-   **Prompt 2 (S3):** TLS, certificate generation, QR with
    fingerprint (`fp`) and receipt key (`pk`), rate limits, route
    separation tests, and a real certificate-pinning test against the
    student client.
-   **Prompt 3 (S4):** SQLite persistence (WAL, transactions, write
    queue, integrity checks), real migrations, backups, export,
    restore, recovery tests.
-   **Prompt 4 (S5):** wake and Wi-Fi locks, battery, thermal, storage
    checks, readiness screen.
-   **Prompt 5 (S6):** roster CSV import, sections, practice mode,
    dashboard, results, regrade, export, make-up exam, and the teacher
    API contract.
-   **Prompt 6 (S7):** load-test tooling and the device capacity
    register.
-   **Client Milestone 2:** real HTTPS/WSS client against this server,
    SPKI pinning, `/v1/hello`, Ed25519 verification, and the contract's
    test vectors as client tests.

------------------------------------------------------------------------

**End of Android server host handover.**
