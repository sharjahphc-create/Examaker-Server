# ExamMaker — Android Handover

**Document type:** Platform handover (Android)\
**Project:** ExamMaker\
**Companion to:** `handover.md` (Revision 2), which remains the source of
truth for shared architecture, security, and API behavior\
**Status:** Proposed — not yet implemented or verified\
**Delivery order:** Student client alongside the Windows host; Android
host after the Windows host passes its tests (main handover, Phases 3
and 4)\
**Roles:** (A) Android student client, (B) Android server host

------------------------------------------------------------------------

## 1. Purpose and scope

This document tells the next developer or AI coding agent what to build,
check, and test for the **Android** side of ExamMaker. It has two
distinct parts:

-   **Part A — Android student client:** the app students use to join
    and take the exam. Needed early, because it is the main student
    path and the tool for testing any host.
-   **Part B — Android server host:** a teacher's Android device
    running the shared server engine. Built after the Windows host, and
    certified per device model.

Out of scope here: the Windows host (see `handover_windows.md`) and
shared engine rules (see `handover.md`).

**Important:** this is a design handover, not evidence that anything is
built or tested. Do not claim 200-student support on an Android host
until the Section 14 tests pass on that device model and a real Wi-Fi
network.

## 2. Dependencies on the shared engine

The Android apps must not contain exam rules. They follow
`handover.md` for:

-   Answer events, idempotency, acknowledgement, and submission
    receipts (6.3, 6.4).
-   Server-authoritative timing (6.5).
-   Roster identification and PIN login (6.6, 9.3).
-   TLS and certificate pinning from the QR code (9.2).
-   Screen-capture protection (9.7).
-   Student-visible save states, practice mode, notices, and
    accessibility (Section 10).
-   API version negotiation (4.4).

If Android needs a rule that differs from Windows, raise it as a
decision in `handover.md`; do not fork behavior.

------------------------------------------------------------------------

# Part A — Android student client

## 3. Joining the exam

-   **Scan the QR code** from the teacher screen. The QR carries the
    server address and port, the exam or join code, and the certificate
    fingerprint.
-   **Typed address fallback:** the student enters the address and join
    code; the app verifies the server identity with a short verification
    code shown on both screens (9.2).
-   The app pins the certificate fingerprint. On mismatch it refuses to
    continue and shows: "This is not the expected exam server. Ask your
    teacher."
-   Camera permission is requested only when the scanner opens, with a
    plain explanation. Provide the typed fallback if the student denies
    it.
-   The student enters `student_id` and PIN. The server returns the
    roster name, and the app asks "Hi Sara Ahmed, is this you?" with a
    "Not me" option that alerts the teacher (6.6).
-   Check version compatibility at connection; if too old or too new,
    show "Please update ExamMaker before joining" (4.4).
-   Show the information notice (what is stored and monitored, how long
    data is kept) before the first exam (10.5).

## 4. Answers, storage, and sync

-   Save every answer to **app-private local storage** before showing
    it as saved. Queue an answer event with the fields in 6.3 (event ID,
    exam and session IDs, question ID, payload, monotonic sequence,
    timestamp, schema version).
-   Show the save states from 10.1: saved on device, syncing, saved on
    server, not connected, submitting, submission pending, submitted
    with receipt.
-   Retry unacknowledged events after reconnect; retries must not create
    duplicates. Handle offline answer changes with the ordering rules
    agreed in the shared engine.
-   Reconnect with exponential backoff and re-sync state from the
    server. Send heartbeats at the agreed interval.
-   The countdown uses the server time offset; the client never decides
    when time is up (6.5). Pause and extensions arrive from the server.
-   Final submission follows 6.4. Never show "Submitted" until the
    server's signed receipt arrives. Let the student view or save the
    receipt.
-   Encrypt the exam payload and queue where practical, using keys held
    in the Android Keystore. Delete exam content and queue after
    confirmed submission, or when the teacher ends the session.
-   Never request or store answer keys before authorized release (6.2).

## 5. Screen protection and exam behavior

-   Apply `FLAG_SECURE` to every sensitive exam window **before** any
    exam content is rendered, and keep it for the whole exam, including
    dialogs, reviews, and the submission screen (9.7).
-   Ensure recent-apps previews, casting, and alternate activities do
    not expose content.
-   If protection cannot be enabled, show a clear warning and apply the
    exam policy (block join or require teacher approval). Never fail
    silently.
-   Report app-exit or background events as **observable events** for
    teacher review, not as proof of misconduct. Process death, a call,
    or a notification can look similar (7 in main handover).
-   Optional high-security mode: investigate Android screen pinning or
    a managed-device kiosk mode. These depend on Android version and
    device management, are not available on every student device, and
    must not be claimed as universal.
-   Test that TalkBack, font scaling, and other assistive technology
    work while `FLAG_SECURE` is on (10.6).

## 6. Student client UX and device care

-   Plain-language, translated messages with next steps; keep a short
    code for support (10.6).
-   Warn about low battery and low storage before and during the exam.
-   Handle interruptions: phone calls, rotation, split screen, and app
    restart must not lose answers or break protection.
-   Support light and dark themes and large text.
-   After submission, show the receipt and clear confirmation; follow
    the teacher's review policy for scores and answers (10.7).

------------------------------------------------------------------------

# Part B — Android server host

## 7. Role and limits

An Android host lets a teacher run the exam server from a phone or
tablet. It is a portable option, not the default for 200 students.

-   It runs the **same shared engine and API** as Windows.
-   Capacity is **device-specific**. Claim only what has been validated
    on that model, with that network (main handover Section 12).
-   Do not make a phone hotspot the standard deployment for a large
    class. The recommended topology is a router, switch, and
    access points on a wired backhaul (main handover Section 5).
-   Warn the teacher about limits before the exam: battery, heat, power
    saving, Wi-Fi, and storage.

## 8. Foreground service and lifecycle

-   The server starts **only through a visible teacher action**, never
    silently in the background.
-   Run the server in a **foreground service** with a persistent
    notification showing server status and a Stop action. Request the
    notification permission on versions that require it.
-   Choose and declare the correct **foreground service type** and
    justify it. Verify against current Android policy: requirements and
    runtime limits for foreground service types have changed across
    recent Android versions, and some types can be time-limited. Test
    long sessions (several hours) on the oldest and newest supported
    versions.
-   Android may restart or kill a service. Do not depend on it staying
    alive; persist enough state to recover (exam state, sessions,
    pending commits) and rely on database recovery, not on restart
    flags.
-   Handle process death and cold start: detect the unclean stop, run
    integrity checks, and show what was recovered.
-   Graceful stop: stop accepting connections, finish commits,
    checkpoint the database, flush the audit log.
-   Keep the CPU and Wi-Fi awake during an exam using the appropriate
    wake lock and Wi-Fi lock, and release them afterwards. Avoid
    holding locks when no exam is active.

## 9. Battery, heat, and power

-   Strongly recommend keeping the device **plugged in** and ideally on
    a cool, ventilated surface.
-   Detect battery level, charging state, and battery-saver mode; show
    these in the readiness check and block or warn on unsafe states.
-   Guide the teacher to exclude ExamMaker from aggressive battery
    optimization. Verify what is permitted by the distribution channel's
    policy and device-specific "protected apps" settings; manufacturers
    differ, so document per device model.
-   Monitor thermal state where the platform provides it, warn on
    overheating, and decide the behavior (warn, throttle, or advise
    stopping) based on testing.
-   Document known problem brands or models found in testing.

## 10. Network behavior on Android

-   Bind the server to the active Wi-Fi or Ethernet interface and show
    the address, port, QR code (with fingerprint), and short address.
-   Detect network changes (Wi-Fi switching, address change, losing the
    network), warn the teacher, and refresh the QR code (scenario 15).
-   TLS is required. Plain HTTP is restricted by default on modern
    Android, which supports the TLS decision (9.2).
-   Store the server private key in the Android Keystore where
    practical.
-   If the device is both hosting and running a hotspot, expect
    unpredictable addresses and lower capacity; treat this as
    small-group use only and test it separately.
-   The teacher interface should not be reachable by student
    credentials (9.4). Decide whether the teacher UI is in the same app
    (local only) or a separate paired client, and document it.
-   Do not use mDNS or discovery as the only joining path; QR and typed
    address remain primary.

## 11. Data, storage, and backup on Android

-   Keep the database and secrets in **app-private storage**.
-   Use WAL, foreign keys, explicit transactions, a controlled write
    queue, and integrity checks as in main handover Section 8. Test the
    chosen settings on real flash storage; write latency varies widely
    between devices.
-   Check free storage before and during the exam.
-   Automatic backups during the exam to a **second location** using
    the platform's file-access mechanism (for example a user-chosen
    folder or removable storage) and a final backup after the exam
    (8.1). Warn if no second location is available.
-   **Export everything now**: encrypted export of answers,
    submissions, and audit events.
-   Encrypt backups and exports with the teacher's passphrase (9.5).
-   Device-level encryption is a baseline; state this in setup help.
-   Exports of results and sections follow 10.7.

## 12. Teacher interface on Android host

-   Provide the readiness check, roster import, sections, practice
    mode, live dashboard, pause and extensions, results, regrade,
    export, and make-up exam (main handover Sections 6, 7, 10).
-   Screens must be usable on a phone-sized display without clutter;
    prioritize the status line and the "Needs review" list.
-   Admin password at first run and timeout after inactivity.
-   Show clear warnings that an Android host may not support large
    classes, with the validated capacity for the current device if one
    is recorded.
-   Importing CSV and exporting results use the platform's file picker;
    test with common file apps and cloud-backed locations.

## 13. Implementation tasks

Ordered, small, reviewable. Mark each as planned, implemented, or
tested in the session report.

**A0 — Discovery**

-   Inspect the repository, existing Android client and server code,
    minimum SDK, build tooling, and language versions.
-   Record branch, commit, build status, and baseline test results.
-   List existing behavior that must not regress.

**A1 — Student client (Part A)**

-   QR join with certificate pinning, typed-address verification code.
-   Roster login (ID and PIN), name confirmation, "Not me".
-   Local encrypted storage, answer queue, sync with acknowledgements.
-   Save states, countdown from server time, reconnect and heartbeat.
-   Submission with signed receipt; cleanup after submission.
-   `FLAG_SECURE`, protection status, information notice, version check.
-   Practice mode support, accessibility, and translations.

**A2 — Host skeleton (Part B)**

-   Foreground service running the shared engine, started by a visible
    action, with notification and Stop.
-   Status screen and health endpoint.
-   Process death recovery.

**A3 — Network and security**

-   Interface binding, address-change detection, certificate and QR.
-   Admin password, route separation, Keystore-protected secrets.

**A4 — Power, heat, and readiness**

-   Wake and Wi-Fi locks, battery and thermal checks, storage checks.
-   Readiness check and clear teacher warnings.

**A5 — Persistence, backup, recovery**

-   Database settings, integrity checks, backup to a second location.
-   Export everything now; restore onto a clean install.

**A6 — Teacher features**

-   Roster, sections, dashboard, results, regrade, export, make-up
    exam, adapted to phone screens.

**A7 — Device certification**

-   Run tiered tests per device model (Section 14), starting small.
-   Record a device and capacity table; update warnings in the app.

## 14. Android test plan

Run the shared scenarios in main handover Section 14, plus the
following.

**Student client**

1.  `FLAG_SECURE` blocks screenshots and built-in screen recording on
    supported devices; recent-apps preview hides content (9.7 tests).
2.  Protection survives rotation, dialogs, reconnect, and activity
    recreation, and is active before content renders.
3.  Wrong certificate fingerprint is refused with the plain warning.
4.  Airplane mode on and off during answering: no answer lost and no
    duplicates (scenarios 4–8).
5.  Kill the app during an exam and reopen: answers and state recover.
6.  Phone call, notification, split screen, and low battery do not lose
    answers or break protection.
7.  Submission with the network lost: shows pending, then confirms and
    shows the receipt only after server confirmation.
8.  TalkBack, large text, and a non-default language work for the full
    flow with protection on (scenario 35).
9.  Old client version is told to update (scenario 36).
10. Exam data is removed from the device after confirmed submission.

**Android host**

11. Host runs an exam for several hours on the oldest and newest
    supported Android versions without the service being stopped.
12. Swipe the app from recents, lock the screen, and enable battery
    saver: server behavior is recorded and warnings appear where needed.
13. Force-stop the app during answer traffic; restart and confirm
    recovery and audit chain integrity (scenarios 11, 12, 26).
14. Switch Wi-Fi networks or change the device address: teacher is
    warned and QR refreshes (scenario 15).
15. Overheating test with a full class load and charger connected;
    thermal warnings behave as designed.
16. Low battery and low storage before and during an exam.
17. Backup to removable or chosen storage and restore on a clean
    device (scenario 18).
18. Login burst, answer bursts, and simultaneous submissions at tiers
    10, 30, 60, 100, 200 with representative student devices on real
    Wi-Fi. Record each device model's highest validated tier.
19. Hotspot mode tested separately and labeled small-group only.

Record, per test: device model, Android version, battery and charging
state, network topology, client count, duration, CPU and memory,
database write latency, p50/p95/p99 latency, disconnects, reconnect
time, failures, answer acknowledgements, and submissions verified.

## 15. Device and capacity register

Maintain a table in this file (or a linked one) updated after testing:

  -----------------------------------------------------------------------
  Device model   Android   Role       Network    Validated   Notes
                 version              setup      capacity
  -------------- --------- ---------- ---------- ----------- ------------
  (not tested)   —         —          —          —           —
  -----------------------------------------------------------------------

Only list a capacity that passed the acceptance tests on that device.

## 16. Open decisions (Android)

  -----------------------------------------------------------------------
  Decision                            Notes
  ----------------------------------- -----------------------------------
  Minimum supported Android version   Affects `FLAG_SECURE`, service
                                      rules, TLS, storage APIs

  Foreground service type and         Must match platform policy and be
  justification                       tested for long sessions

  Teacher UI in the host app or a     Route separation and pairing (9.4)
  separate paired client?

  Backup storage method               User-chosen folder, removable
                                      storage, or another device

  Battery optimization guidance       Policy and per-manufacturer
                                      differences

  Kiosk or screen pinning for         Availability depends on devices
  high-security exams?                and management

  Which device models are supported   Needed for the capacity register
  as hosts?

  Distribution channel                Affects permitted permissions and
                                      policy review
  -----------------------------------------------------------------------

## 17. Cautions

-   Do not claim 200-student capacity on a phone from simulated tests.
-   Do not use a phone hotspot as the standard large-class setup.
-   Do not start the server without a visible teacher action.
-   Do not rely on the service staying alive; design for process death.
-   Do not treat app-exit events as proof of misconduct.
-   Do not claim `FLAG_SECURE` stops photographs of the screen,
    rooted-device bypasses, or all capture methods.
-   Do not place exam rules in the Android apps; use the shared engine.
-   Do not log PINs, tokens, private keys, or credentials.
-   Do not run migrations or updates during an active exam.
-   Do not replace working existing features without a migration and
    regression plan.

## 18. Session reporting format

At the end of each session, update this file (and the main handover if
shared behavior changed) with:

-   **Completed:** verified changes and behavior.
-   **Not completed:** remaining work.
-   **Files changed:** exact paths.
-   **Tests run:** commands and results.
-   **Known issues:** reproducible defects and risks.
-   **Security notes:** new, changed, weakened, or deferred behavior.
-   **Decisions made:** changes and rationale.
-   **Next steps:** small, ordered tasks.
-   **Build status:** student client and host build and test status.
-   **Device and capacity evidence:** device models, Android versions,
    client counts, network, duration, metrics, and failures.

Clearly distinguish implemented, tested, and merely planned work.

------------------------------------------------------------------------

**End of Android handover.**
