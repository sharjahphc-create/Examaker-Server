# ExamMaker — Tier 1 Prompts for Google AI Studio

Tier 1 features:

1.  Teacher review of each student's answers, plus PDF reports.
2.  "Review before submit" screen for students.
3.  Teacher broadcast messages.
4.  "I need help" button for students.
5.  Question CSV import.

**Order of work**

1.  If you have not run the client **alignment prompt** yet (contract
    0.2.0, Room migrations, Ed25519 library), run it first.
2.  Commit the two contract files to **both** repos:
    `api/openapi.yaml` (student, 0.3.0-draft) and
    `api/teacher-openapi.yaml` (teacher, 0.2.0-draft). Do not let AI
    Studio edit them.
3.  Run **Prompt A** (server), then **Prompt B** (client). They can run
    in parallel because the contract is fixed.
4.  Check that CI is green on both repos.
5.  Run the two-phone integration checklist, including the new
    features.

Nothing here is implemented or tested yet.

------------------------------------------------------------------------

## Prompt A — Server (repository `Examaker-Server`)

Attach: `api/openapi.yaml` (0.3.0-draft), `api/teacher-openapi.yaml`
(0.2.0-draft), `DECISIONS.md`, `handover.md`,
`handover_android_server.md`.

```text
You are continuing the ExamMaker ANDROID SERVER HOST in this repository (modules :engine and :app). This is the TIER 1 FEATURE milestone: teacher review and PDF reports, teacher messages, student help requests, and question CSV import. Do not start unrelated work.

CONTEXT
Read STATUS.md, QUESTIONS.md, DECISIONS.md, and the attached handover files. The attached api/openapi.yaml (student, 0.3.0-draft) and api/teacher-openapi.yaml (teacher, 0.2.0-draft) are the source of truth. Replace the repository's copies with them. Do NOT edit them, add endpoints, or add fields; if something is wrong or missing, log it in QUESTIONS.md. Do not claim anything is tested or passing unless you actually ran it. CI is verified only by a green GitHub run reported by the owner.

GENERAL RULES
- Exam rules and data logic stay in :engine (pure Kotlin, no Android imports). The Android layer only renders and shares.
- Every database change needs an explicit, tested, NON-destructive migration. Never drop data. Never run migrations during an active exam. New tables must be included in encrypted backups, exports, and restores.
- Never put PINs, tokens, private keys, or answer keys in logs, PDFs, messages, or responses to student routes. Correct answers and scores appear only on teacher routes, and only when requested.
- All new user-visible text goes in string resources. No hard-coded strings.
- Every teacher route rejects student tokens with 403 FORBIDDEN and writes an audit entry; student routes reject teacher tokens the same way.

FEATURE 1 - STUDENT REVIEW AND PDF
Engine: add getStudentReview(studentId, includeCorrectAnswers = false, includeScore = false) returning the StudentReview shape of the teacher contract. Build it from the student's accepted answers, the exam definition, and the existing grading logic. Answers are shown exactly as given (short answers unchanged, including non-Latin and right-to-left text). includeCorrectAnswers and includeScore both default to FALSE and each controls its fields independently. A student with no submission returns 404. Add teacher routes GET /v1/teacher/students/{studentId}/review and /review.pdf as in the contract.
PDF: create a layout-neutral ReviewDocument model in :engine and a renderer interface. In :app implement the renderer with android.graphics.pdf.PdfDocument (add no new dependency unless you justify it in QUESTIONS.md). A4 pages; header with exam title, student name, student ID, section, and submitted time; one block per question with its options and the student's answer; long short-answers must wrap and paginate; footer with page "n of m", the receipt ID, the answers hash, and a notice that the file contains personal data and should be shared only with the student. Right-to-left text must be laid out right-to-left (use StaticLayout with an appropriate text direction heuristic). Generate on a background thread.
Teacher UI (Compose): a Review area: section list, then student list with status (submitted, server-finalized, not logged in), then a student review screen with two switches "Show correct answers" and "Show score" (both OFF by default), a "Create PDF" button, and "Share". Before sharing show a confirmation dialog: the file contains a student's personal data and should be shared only with that student. Share through the Android share sheet using a FileProvider and a cache file; delete cached PDFs after sharing, when leaving the screen, and on app start. Add "Export section" that creates one PDF per student with a submission, packed in a single ZIP file (java.util.zip), with progress, bounded memory for 200 students, and a summary of students skipped because they have no submission.
Tests: review excludes correct answers and score by default; each flag independently; unanswered question; multiple-select and true/false display; short answer with 5,000 characters and with Arabic text preserved exactly; no submission gives 404; student token gives 403; serialized review output and PDF metadata contain no PIN, token, or key strings; ReviewDocument pagination for very long answers; PDF renderer produces a file beginning with %PDF and more than one page for a long review (Robolectric or instrumented as appropriate). State clearly in STATUS.md that visual layout and Arabic rendering are NOT verified until a real-device check.

FEATURE 2 - TEACHER MESSAGES
Database: table teacher_messages (global messageSeq increasing, examId, targetType ALL|SECTION|STUDENT, targetSection, targetStudentId, text, severity, sentAtMs). Migration plus migration test preserving existing data.
Engine and routes: POST /v1/teacher/messages (text trimmed, control characters stripped, 1 to 280 characters, plain text only, severity INFO or WARNING, target validated against the roster and sections). Rate limit teacher sends (one per 5 seconds). Allowed while the exam is ACTIVE or PAUSED; after ENDED return 409. Audit every send with messageSeq and target (do not log message text). Student route GET /v1/messages?after=N returns up to 50 messages visible to that student (ALL, that student's section, or that student), in order, with latestMessageSeq and hasMore. Heartbeat response includes latestMessageSeq (highest seq visible to that student) and helpRequestOpen. If the WSS /v1/live channel exists, also push teacher.message; otherwise leave a documented TODO, because REST plus heartbeat is sufficient and required.
Teacher UI: a compose screen with a text field and character counter, severity switch, target picker (All, a section, one student), quick phrases as string resources ("10 minutes left", "5 minutes left", "Please check your answers", "Please stay seated"), and a result line "Sent to N students".
Tests: visibility per student (ALL, section, one student); ordering and paging with hasMore; 281 characters rejected; HTML-like text stored literally; rate limit; rejected after exam end; student token on teacher route gives 403; reconnecting student receives missed messages; migration test.

FEATURE 3 - HELP REQUESTS
Database: table help_requests (requestId, studentId, examId, kind, status OPEN|RESOLVED, createdAtMs, resolvedAtMs) with migration and test.
Engine and routes: POST /v1/help-request (idempotent by requestId; at most one OPEN request per student, a new request while one is open returns the existing one; rate limit one new request per 30 seconds; no free text), GET /v1/help-request (latest, 404 if none). Raise a TeacherAlert when a request is created. Teacher routes GET /v1/teacher/help-requests (status filter) and POST /v1/teacher/help-requests/{requestId}/resolve. Add openHelpRequestCount to the dashboard summary. Open requests auto-resolve when the exam ends. Audit create and resolve.
Teacher UI: a badge on the dashboard and a list (oldest first) showing student name, section, and kind, with a Resolve button.
Tests: idempotent retry; second request while open; rate limit; resolve; heartbeat helpRequestOpen true then false; auto-resolve at exam end; student token on teacher route gives 403; migration test.

FEATURE 4 - QUESTION CSV IMPORT
Implement the format in the teacher contract's x-question-csv-format block exactly. Engine parser: UTF-8 with or without BOM, comma or semicolon separators, RFC 4180 quoting including commas and newlines inside quotes, all fields treated as text (cells beginning with = + - @ stay plain text), maximum 500 rows. All-or-nothing: if any row has an error nothing is imported. Every error names the exact row (header is row 1) and column and says in plain language how to fix it. dryRun validates and returns a preview without saving. Not allowed after the exam has started (409). Answer keys are stored server-side only; option IDs are assigned by the server. Routes: GET /v1/teacher/exam/questions/template (UTF-8 with BOM, sample rows for all four types) and POST /v1/teacher/exam/questions/import. Never log file contents.
Teacher UI: pick a CSV with the system file picker, run a dry run, show the preview with counts and the error list, and a Confirm import button that is enabled only when there are no errors; also a "Download template" action.
Tests: each of the four types valid; missing column; unknown type; fewer than 2 options; gaps in options; correct out of range; TRUE_FALSE with a bad value; SHORT_ANSWER with several accepted answers; duplicate question_id; more than 500 rows; semicolon separator; BOM; quoted commas and newlines; a cell starting with "=" stays text; non-Latin text; invalid points; dry run saves nothing; import after exam start returns 409; error text includes row and column.

CI
Keep .github/workflows/build.yml green. Validate both contract files in CI. Run :engine:test, :app:testDebugUnitTest, and assembleDebug. Do not add secrets or release signing.

OUTPUT
- Update STATUS.md: Completed, Not completed, Files changed, Tests run (exact commands and results), Known issues, Security notes, Decisions made, Next steps, and a section "Required client changes". Separate implemented, tested, and merely planned work. List what needs a real-device check: PDF layout, Arabic text, share sheet, file picker.
- Update QUESTIONS.md. Say "workflow prepared, awaiting a green GitHub run" until the owner confirms.
```

------------------------------------------------------------------------

## Prompt B — Student client (repository `examaker`)

Attach: `api/openapi.yaml` (0.3.0-draft), `DECISIONS.md`,
`handover_android.md`.

```text
You are continuing the ExamMaker ANDROID STUDENT CLIENT in this repository. This is the TIER 1 CLIENT milestone: a review-before-submit screen, a help button, and teacher messages. Do not add other features, permissions, or dependencies.

CONTEXT
Read STATUS.md, QUESTIONS.md, DECISIONS.md, and handover_android.md. The attached api/openapi.yaml (0.3.0-draft) is the source of truth; replace the repository's copy at api/openapi.yaml with it and do NOT edit it. If it seems wrong or incomplete, log it in QUESTIONS.md. Do not claim anything is tested or passing unless you actually ran it; CI is verified only by a green GitHub run reported by the owner.

GENERAL RULES
- Any Room schema change needs an explicit Migration with a migration test. Do not use destructive migration or silently drop data.
- All new text goes in string resources (English now). Layouts must be right-to-left safe (use start/end, not left/right). Do not guess Arabic translations; the owner will supply them.
- Keep FLAG_SECURE, SPKI pinning, fail-closed crypto, and the 0.2.0 behavior (terminal ack statuses, honest save states). Never log PINs, tokens, or message contents.
- Exam rules stay on the server. Keep all new screens accessible (TalkBack labels, large text).

FEATURE 1 - REVIEW BEFORE SUBMIT
- Add a "Review answers" screen reachable before final submission. It lists every question with a status: Answered, Not answered, Flagged, or "Not counted" (an answer the server terminally rejected, for example late). Tapping a row jumps to that question.
- Add a "Flag for review" toggle on each question. Flags are local only (never sent to the server), stored with the exam data in Room, and deleted with it after submission.
- Final submit shows a confirmation dialog with plain counts, for example "2 questions are not answered and 1 is flagged. Submit anyway?". The student may still submit.
- If any answers are not yet saved on the server, show how many and wait for the queue to drain before sending the submission request (keep the existing submission rules). A REJECTED or LATE_REJECTED answer must show "Not counted", never "Saved".
- TalkBack: each row reads like "Question 3, not answered, flagged".
Tests: statuses for every state; flags survive process death; counts in the dialog; rejected and late answers show "Not counted"; flags are wiped after submission; Room migration test for any new table or column.

FEATURE 2 - HELP BUTTON
- Add "Ask teacher for help" in the exam screen menu with two choices: "I need help" and "Technical problem". No free text.
- Send POST /v1/help-request with a UUID requestId that is stored locally so retries are idempotent. Show "Your teacher has been notified" while heartbeat reports helpRequestOpen = true, and clear it when it becomes false. On 429 show a short cooldown message. If offline, queue the request and show "Will be sent when you are connected".
- Do not allow rapid repeated taps; disable the button while a request is open.
Tests with FakeExamServer: first request; retry with the same requestId; request while one is open; 429 cooldown; offline queue then send; resolved state clears the notice; no crash when GET /v1/help-request returns 404.

FEATURE 3 - TEACHER MESSAGES
- When a heartbeat returns latestMessageSeq greater than the last shown, call GET /v1/messages?after=lastShown and repeat while hasMore is true. If a WSS client already exists, also handle the teacher.message push; otherwise heartbeat polling is enough.
- Show each message as a non-blocking banner at the top of the exam screen: INFO normal, WARNING stronger styling, dismissible, announced to TalkBack as a live region. Keep recent messages in a "Messages" list reachable from the menu. Never show the same message twice; store lastShownSeq per session in Room.
- Render text strictly as plain text: no link detection, no markup. The text "<b>hi</b>" must appear literally.
- Messages must never cover, disable, or change screen protection. Delete messages after submission or when the session ends.
Tests: ordering; paging with hasMore; no duplicates after process restart; old messages are not shown again; plain-text rendering; WARNING styling; messages wiped at submission; behavior when the server returns an error.

FAKE SERVER AND CI
Extend FakeExamServer for the 0.3.0 routes and heartbeat fields. Keep .github/workflows/build.yml green, including the throwaway debug keystore step and the contract diff step against the server repository (warn instead of fail if the server repository cannot be fetched). Add no secrets or permissions.

OUTPUT
- Update STATUS.md: Completed, Not completed, Files changed, Tests run (exact commands and results), Known issues, Security notes, Decisions made, Next steps. Separate implemented, tested, and merely planned work. List what needs a real-device check (TalkBack reading order, banner behavior with FLAG_SECURE, large text).
- Update QUESTIONS.md. Say "workflow prepared, awaiting a green GitHub run" until the owner confirms.
```

------------------------------------------------------------------------

**End of Tier 1 prompts.**
