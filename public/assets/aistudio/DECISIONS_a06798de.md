# ExamMaker — Decisions

**Purpose:** Answers to the 16 open questions in `QUESTIONS.md`, plus the
changes required before Milestone 2 (real network client and TLS).
**Source of truth for shared behavior:** `handover.md` (Revision 2). If
`handover.md` is missing from the workspace, attach it before starting.
**Status key:**

-   **Decided** — follow it.
-   **Proposed** — follow it unless the owner changes it; also add it to
    `handover.md`.
-   **Owner** — needs a decision from the project owner.

Nothing here claims anything is built or tested.

------------------------------------------------------------------------

## 1. Wire protocol and QR format

### Q1. QR payload format — Decided

Canonical format is a URI:

```text
exammaker://join?v=1&host=192.168.1.20&port=8443&code=K7M2QX&fp=<64 hex>&pk=<base64url>
```

-   `v`: QR format version (integer).
-   `host`, `port`: server address and port.
-   `code`: exam join code.
-   `fp`: certificate fingerprint (see Q2).
-   `pk`: Ed25519 receipt-verification public key, base64url, no
    padding (see Q11).

The host emits only this URI form. The client may keep accepting the
JSON form for tests, but must not rely on it. Reject unknown `v` with a
clear "update ExamMaker" message.

### Q2. Fingerprint encoding and protocol — Decided

-   Fingerprint = SHA-256 of the server certificate's
    SubjectPublicKeyInfo (SPKI), shown as 64 lowercase hex characters,
    compared case-insensitively. The client converts it to whatever
    form its TLS library needs.
-   Transport: **HTTPS** (TLS 1.2 or newer) for REST and **WSS**
    (WebSocket over TLS) for live events. No raw TLS sockets. No special
    ALPN requirement.
-   The host chooses the port (suggested default 8443) and puts it in
    the QR code.

### Q3. Typed-address verification code — Decided

Typing an address cannot prove server identity by itself. Therefore:

-   The client connects over TLS, reads the presented certificate, and
    computes its SPKI fingerprint.
-   Both sides compute a **verification code** =
    first 40 bits of `SHA-256("exammaker-verify-v1" || joinCode || fp)`,
    shown as 8 Base32 characters, for example `K7M2-QX4P`.
-   The teacher screen shows the code; the student compares it to their
    screen and confirms.
-   A different certificate gives a different code, so a fake server is
    detected. Be honest in the UI and docs: this path is **weaker than
    scanning the QR code**, because an attacker could try many keys to
    match a short code. High-security exams must require the QR path.

### Q4. API version negotiation — Decided

-   Integers, not SemVer.
-   Unauthenticated `GET /v1/hello` returns only:
    `apiVersion`, `minClientApiVersion`, and the server name. No student
    data.
-   The client has `CLIENT_API_VERSION` and `MIN_SERVER_API_VERSION`.
    Compatible if and only if
    `CLIENT_API_VERSION >= minClientApiVersion` **and**
    `apiVersion >= MIN_SERVER_API_VERSION`.
-   If incompatible, show: "Please update ExamMaker before joining." and
    do not continue.

------------------------------------------------------------------------

## 2. Authentication, recovery, and "Not me"

### Q5. "Not me" — Decided

-   The server invalidates the session just created and **locks login
    for that `student_id`** until the teacher clears the alert.
-   The teacher sees an alert and an audit event is written.
-   The client returns to the login screen with a neutral message
    ("Please ask your teacher for help.").
-   Reaching the confirmation screen already requires the correct PIN,
    so this cannot be used to lock out other students without their PIN.

### Q6. Resuming after app kill — Decided

-   Keep the encrypted session token in Room so a killed app can resume
    without re-entering the PIN, **while the token is still valid**.
-   The token is exam-scoped, expiring, and revocable by the server
    (teacher reset, session replacement, exam end).
-   On `401` or `expired`, require PIN entry again.
-   Delete the token on confirmed submission, on exam end, and when the
    teacher releases the session.

------------------------------------------------------------------------

## 3. Answer events, ordering, and sync

### Q7. Field names and schema version — Proposed (provisional)

The authoritative contract will be `api/openapi.yaml`, written with the
server (see `handover_android_server.md`, Prompt 1). Until it exists,
treat these as **provisional**, keep `schemaVersion = 1`, and do not
invent additional fields:

```json
{"type":"SINGLE_CHOICE","selected":"optionId"}
{"type":"MULTIPLE_SELECT","selected":["optionIdA","optionIdC"]}
{"type":"TRUE_FALSE","value":true}
{"type":"SHORT_ANSWER","text":"..."}
{"type":"SINGLE_CHOICE","cleared":true}
```

Rules:

-   Options are identified by **option ID, never by position**, so
    per-student shuffling works (6.2 in `handover.md`).
-   The envelope keeps the fields already implemented: `eventId`,
    `examId`, `sessionId`, `questionId`, `payload`, `sequenceNumber`,
    `clientTimestampMs`, `schemaVersion`.
-   When `api/openapi.yaml` is published, it overrides this section.

### Q8. Heartbeat and backoff — Decided

-   Heartbeat every **10 seconds**. The server treats a student as
    disconnected after **30 seconds** without one (server-side, one
    configuration value).
-   Backoff: 1 s doubling to a **30 s ceiling**, with ±20% random
    jitter so 200 clients do not reconnect at the same instant.
-   The 5 s demo interval may stay behind the simulator setting only.

### Q9. Clearing an answer — Decided

Yes. Send an explicit event with `"cleared": true`. The server records
the event in history and treats the current accepted answer as empty.
Never rely on an empty string to mean "cleared".

------------------------------------------------------------------------

## 4. Timing, pause, and submission

### Q10. When the exam ends — Proposed (add to `handover.md` 6.4/6.5)

-   The **server finalizes** the student's last accepted answers when
    the exam ends (time up or teacher ends it), and marks the
    submission as server-finalized.
-   The client locks editing immediately on `ENDED`, sends any queued
    events it can, then requests the submission status or receipt
    ("Exam ended — confirming your submission…").
-   The student is never required to tap Submit after the server has
    ended the exam. Late events follow the late-answer rule decided in
    `handover.md` Section 18.
-   Normal early submission by the student keeps the idempotent flow in
    6.4 and still shows "Submitted" only after the receipt arrives.

### Q11. Receipt signature and key — Decided

-   **Ed25519.** The server creates a signing key on first start,
    separate from the TLS key, stored in protected storage.
-   The public key reaches the client in the QR code (`pk`). For
    typed-address joins it is returned over the verified TLS
    connection after the verification code is confirmed.
-   The signature covers fixed fields in this exact order, UTF-8,
    newline-separated:

```text
exammaker-receipt-v1
<receiptId>
<examId>
<studentId>
<submissionId>
<serverTimestampMs>
<answersSha256Hex>
```

-   The client verifies the signature before showing "Submitted". If
    verification fails, show the pending/unknown state and a plain
    error; never show success.
-   Until the real server exists, the fake receipt must be labeled
    "unverified (simulator)" in the UI.

### Q12. Receipt retention — Proposed

-   Delete all exam content (questions, answers, queue) immediately on
    confirmed submission, as implemented.
-   Keep **only the receipt** (no questions or answers; contains
    student ID, exam ID, hash, timestamps), encrypted, until the student
    saves it or **7 days** pass, whichever is first (configurable).
-   Provide a small "My receipts" list so a student who closed the app
    before saving can still retrieve it.

------------------------------------------------------------------------

## 5. Security policy and device care

### Q13. When `FLAG_SECURE` cannot be confirmed — Decided

-   Default is the current behavior: **hard-block** joining and viewing
    questions.
-   Later, add an exam setting `protectionPolicy`: `REQUIRED` (default,
    block) or `TEACHER_APPROVAL` (the student requests, the teacher
    approves, and an audit event is written).
-   Keep `FLAG_SECURE` on from the PIN screen onward, not only on exam
    screens, and re-verify it on every resume.

### Q14. Post-exam review of scores and answers — Decided (later release)

-   Not part of Milestone 2.
-   When built: the client asks an authenticated endpoint after the exam
    is closed; the server returns score, wrong answers, or correct
    answers **only if the teacher released them** (10.7 in
    `handover.md`). Answer keys never reach the client before release.
-   Show it as a separate "Results" section on the receipt screen when
    available.

### Q15. Languages — Owner

-   Proposal: English first, then Arabic (right-to-left already enabled
    in the manifest). Keep every string in resources; no hard-coded
    text; test RTL layout.
-   Owner to confirm the language list and who reviews translations.

### Q16. Minimum SDK and other platform choices — Proposed

-   Student client: keep `minSdk 24` for now; revisit after device
    testing and the supported-device list is known.
-   Android server host: decided later (see
    `handover_android_server.md`, Section 9).
-   Foreground service type: Part B only.
-   Kiosk or screen pinning: **not in version 1.** Revisit for
    high-security exams once device management options are known.

------------------------------------------------------------------------

## 6. Changes required before Milestone 2

From the repository review. Complete these first, in small commits.

1.  **Remove AI Studio template leftovers** the app does not use: the
    Google Services plugin and `google-services` configuration, the
    Secrets plugin, the unused Firebase and Gemini entries in
    `libs.versions.toml`, and the Gemini `.env.example` text. The app
    must stay fully offline-capable.
2.  **Fail closed on crypto.** In `KeystoreCryptoManager`, do not fall
    back silently to an in-memory key in production. Move the test key
    into test code only. If the Keystore fails, show a clear error and
    do not store exam data. Rename `isHardwareKeystoreBacked` to
    something accurate (it only shows that a Keystore exists), or check
    key information properly.
3.  **Keep `FLAG_SECURE` on from login onward** (Q13) and re-verify on
    resume.
4.  **Label stubs honestly:** certificate pinning and receipt
    verification are stubs until Milestone 2; the UI must not present
    the receipt as verified (Q11).
5.  **Logging:** do not pass secrets to the logger at all. Keep
    `SafeLogger` as a safety net, not the main protection, and remove
    patterns tied to the fake server's token format.
6.  **Add CI** (for example GitHub Actions) to run all unit tests
    online, including the Robolectric test, and add real Room/SQLite
    tests.
7.  **Permissions:** add `INTERNET` (and `ACCESS_NETWORK_STATE` only if
    needed) in Milestone 2, not before.
8.  **Repository visibility:** consider making the repository private;
    it contains design documents.
9.  **Attach `handover.md`** to the workspace and keep `QUESTIONS.md`
    for new questions only; move answered ones here.

## 7. Milestone 2 scope (for the next AI Studio prompt)

-   Real TLS client using the pinned SPKI fingerprint (Q2), with
    mismatch refusal and the typed-address verification code (Q3).
-   Real HTTPS REST and WSS client behind the existing
    `ExamServerApi` interface; keep `FakeExamServer` for tests.
-   `GET /v1/hello` version negotiation (Q4).
-   Ed25519 receipt verification (Q11).
-   Heartbeat and backoff values from Q8.
-   Explicit "cleared" events (Q9) and server-finalized submissions
    (Q10).
-   Follow `api/openapi.yaml` once it exists; log any mismatch as a
    question, do not guess.
-   Update `STATUS.md` with Completed, Not completed, Files changed,
    Tests run, Known issues, Decisions made, and Next steps, keeping
    implemented, tested, and planned work separate.

------------------------------------------------------------------------

**End of decisions.**
