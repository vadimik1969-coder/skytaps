# Next integrated assistant release

**Persistent project journal:** see [`PROJECT_JOURNAL.md`](./PROJECT_JOURNAL.md). Update it after every material code change, discovered defect, test, and build. Read it before resuming work after a session break.

This branch is the implementation branch for the next integrated SkyTaps debug release.
Do not merge to main or publish a signed release until the user has tested the unsigned APK.

## Architecture invariants
- Gemini is the only conversational voice and decision-making agent in Gemini mode.
- The controller owns task state, cancellation, action dispatch, and verification.
- SkyTaps is the subordinate phone executor; never run a second transcript executor in Gemini mode.
- Never report success without fresh evidence that the requested result is present.
- A failed or interrupted sequence is cancelled before a new observation and plan are started.

## Required work
- [x] Implement a Gemini-owned spoken disconnect flow: wait for the model's brief goodbye, drain its audio, mute further user audio during farewell, then stop the live session and release the microphone. CI/device verification pending.
- [x] Add Nimbus floating-panel training toggle and voice start/stop commands; stopping training must not stop Gemini or the assistant session. CI/device verification pending.
- [x] Add natural Russian semantic guidance for ledger quick-entry commands (expense/income, description, amount, synonyms and inflections) and require value plus saved-record verification. CI/device verification pending.
- [ ] Implement durable experience memory (separate from user facts): record app/context, generalized task intent, action pattern, verification evidence, and outcome. Persist only privacy-safe, useful lessons; never store passwords, codes, dictated private field contents, or raw screen trees. Reuse verified successful workflows on later sessions, but re-observe the live screen and revalidate every target before acting. A failed or ambiguous attempt must never be promoted to a successful lesson. Record failure causes and user corrections as lessons; let the user correct, replace, or forget them. Keep this on-device and encrypted.
- [ ] Add a feedback path: when the user says an action was not done or corrects the method, mark the related lesson as rejected/corrected, do not keep repeating it, and persist the correction for future sessions.
- [ ] Enforce a controller-owned truth gate: distinguish requested, attempted, action-dispatched, screen-changed, and outcome-verified states. A tap, tool response, model statement, text entry, navigation, spinner, or changed screen alone is not proof of task completion. For data-entry tasks, verify both exact field value before submission and the resulting saved item/value after submission. For other tasks, define outcome-specific evidence (opened app/package, selected state, playback state, etc.).
- [ ] Do not accept model free text or a model-issued `done` as proof. The controller may return `completed=true` only when its own verification predicate passes for the user's requested outcome. Otherwise return `completed=false` with a truthful status (`not_attempted`, `attempted_unverified`, `failed`, `blocked`, or `needs_user_input`) and a concise reason. Spoken success wording must be derived from this controller result, never from the model's unsupported claim.
- [ ] On verification failure, stop the old action sequence, capture a fresh observation, record a privacy-safe failure lesson, and either retry with a materially different evidence-based action or report the problem. Never blindly repeat a tap or pretend the action succeeded.
- [ ] Improve app launch matching using the actual installed launcher app inventory, localized labels, package/component identity, and Russian/English aliases. Ask only when the match is genuinely ambiguous.
- [ ] Make screen observation on-demand by default. Capture a fresh screen image when needed for navigation or verification; continuous screen viewing is explicit opt-in and can be stopped by voice.
- [ ] Keep camera access on-demand. Support the rear camera only, with explicit start/stop; send frames only while the user has requested visual assistance. Do not add front-camera access.
- [x] Harden the direct Gemini action path: a local action-sequence summary now returns a fresh screen with `attempted_unverified`; it cannot end the task as completed without outcome evidence. CI/device verification pending.
- [ ] Add robust verification gates so a tool call, tap, or typed value alone never counts as completion.
- [ ] Diagnose and fix permissions/session restoration after device reboot on Xiaomi/Android 12; do not assume the cause without testing.

## Implementation progress from the diagnostic log

- Implemented: passive Accessibility scroll events no longer trigger manual-takeover cancellation by themselves; explicit click/long-click takeover remains active.
- Implemented: Gemini's visual `DONE` response is no longer accepted as proof. The controller reports an unverified outcome instead of returning success.
- Implemented: encrypted on-device execution lessons are stored separately from user facts. Only app package, coarse task category, action kinds, outcome and evidence category are retained; dictated content and raw screen trees are excluded.
- Implemented: relevant lessons are supplied to the visual planner; failed and unverified attempts are recorded; verified app launches can be retained as successful examples; user corrections reject the latest matching lesson. Experience memory is included in clear/forget operations.
- Added unit tests for privacy filtering, scoping, persistence, rejection and forgetting. Workflow #59 passed: unit tests, lint and APK build completed successfully. Device verification remains pending.
- Still required before release: outcome-specific verification for general visual tasks and forms, stronger stale-tool/session ownership handling, robust recovery after provider interruption, and device acceptance checks.

## Acceptance tests on the user's Redmi Note 9 / Android 12
- [ ] Add a record in the budget app; verify field contents before submit and the resulting table row after submit.
- [ ] Confirm no delayed/duplicate cursor or stale action sequence after completion or interruption.
- [ ] Say “Отключись”; hear one short goodbye, then confirm listening stops and microphone is released.
- [ ] Launch apps by Russian and English spoken names, including alternate pronunciations, using installed-app inventory.
- [ ] Confirm ordinary conversation does not continuously stream screen frames.
- [ ] Request screen inspection and confirm one fresh observation is used; opt into and stop continuous viewing by voice.
- [ ] Start and stop the rear camera from the panel; confirm no front-camera path exists and the camera is off after stop.
- [ ] Reboot the phone and verify required permissions and services remain functional.

## Release policy
- Build one unsigned/debug APK after the integrated changes and automated checks are complete.
- Keep this work isolated on this branch. Do not modify main, merge, or sign a release without explicit user approval.


## 2026-12-24 — explicit executor feedback contract
- [x] Treat Gemini's phone tool as its hands/body, not as a disconnected optional helper.
- [x] Return separate action-level and task-level state for ordinary Accessibility and screenshot-coordinate actions.
- [x] Keep `completed=false` after an individual action; require Gemini to inspect the fresh screen and continue.
- [x] Prevent a newer push from cancelling an active Android CI run.
- [ ] Run CI for these changes and inspect the reports.
- [ ] Continue auditing special completion paths (`watch`, `confirm`, `sendDraft`, media activation and direct visual tasks) so each `completed=true` is backed by controller-owned, outcome-specific evidence.
- [ ] Add unit tests for the response contract and stale terminal results.
- [ ] Device acceptance on Redmi Note 9 / Android 12 remains pending.


### Additional truth-gate hardening
- [x] An approved individual action no longer ends the entire request as completed; Gemini receives a fresh screen and must verify the user's goal.
- [x] Pressing Send or clearing the draft is no longer reported as successful delivery. The controller returns `attempted_unverified` and forbids an automatic duplicate send.
- [ ] Verify these changes with unit tests, lint and Android build.

## 2026-12-24 audit update
- [x] Audit Gemini `watch` completion: a media pause key is treated as dispatched-but-unverified; a fresh screen is returned for Gemini to verify actual playback state.
- [x] Audit video activation: playback is reported only when a fresh screen exposes an explicit Pause control; unit coverage checks positive and negative evidence.
- [x] Audit voice-approved actions: approval and a changed screen no longer produce terminal task completion; Gemini receives a fresh screen to verify the requested outcome.
- [x] Audit active-camera shutter: pressing the shutter in an already-open camera no longer implies that the photo was saved; the controller returns an unverified result and fresh observation.
- [ ] Complete rear-camera support in the integrated Gemini phone tool: runtime permission, on-demand session, explicit stop/release, and camera frames only while visual assistance is requested. Front-camera access is intentionally excluded.
- [ ] Add Gemini-owned spoken goodbye before disconnect; currently the stop phrase ends the service immediately. Preserve the single Gemini voice and release the microphone.
- [ ] Complete remaining truth-gate audit (photo result path, panel transitions, launch, form entry and saved-value verification), stale tool/session ownership tests, and final automated verification.


## 2026-12-24 — direct-task truth gate and Gemini goodbye
- [x] Direct Gemini/local action sequences no longer return `completed=true` merely because the local executor returned a summary. The controller now captures a fresh screen and returns `completed=false`, `taskStatus=attempted_unverified`, and an explicit verification instruction. Photo shutter remains separately identified as unverified.
- [x] Removed the misleading Gemini instruction that implied camera capture was already available through the phone tool. Until a real camera tool exists, Gemini must not claim it took a photo or viewed through the camera.
- [x] Voice disconnect in Gemini mode now requests a short goodbye from Gemini itself. Phone actions are interrupted, post-request microphone audio is replaced with silence, and the service waits for the model turn and playback drain before releasing the microphone. A timeout fallback prevents a hung session. Non-Gemini modes retain immediate stop.
- [ ] CI compilation, unit tests and lint for these changes.
- [ ] Device verification of goodbye timing, single voice and microphone release.
- [ ] Integrated rear/front camera support remains unimplemented; no camera tool is advertised to Gemini.


## Visual input / Nimbus panel acceptance criteria (2026-12-24)
- [x] Voice-only session startup: no automatic screen-share consent request.
- [x] Screen sharing starts only from Nimbus via Android's consent dialog; stop is available in Nimbus.
- [x] Rear camera starts only from Nimbus after runtime permission; no front camera path or switch control.
- [x] Stop camera from Nimbus; camera and screen capture are closed at session end.
- [x] Nimbus panel uses a translucent surface; the bubble remains visible while Gemini is active and is removed only when the session fully ends.
- [ ] CI build and tests pass on the latest branch head.
- [ ] Verify on Redmi Note 9 / Android 12: voice starts with no visual indicators; Nimbus stays visible and draggable; panel start/stop for screen and rear camera; voice stop removes the bubble after Gemini farewell.
- No intermediate APK or signed release until these checks are complete.


## 2026-12-24 — Nimbus bubble lifecycle and lint fix
- [x] Keep the floating bubble available throughout the live session; remove the `Скрыть значок` and idle `Hide Nimbus` actions. The existing captions preference remains the only text-window toggle.
- [x] Keep screen sharing, rear camera, pause, and optional Stop in the expanded live panel. The stop phrase remains voice-first (`Отключись` / `SkyTaps, отключись`); `liveEnded()` removes the bubble only after the Gemini farewell playback drain and session shutdown.
- [x] Add the optional `android.hardware.camera` feature declaration so camera permission does not imply mandatory camera hardware on ChromeOS/large-screen devices.
- [ ] Re-run CI and verify on Redmi Note 9 / Android 12. No APK until CI and device checks are complete.


## 2026-12-24 — stop phrase and live-panel coverage
- [x] Keep screen-share and rear-camera controls available in every live session state (listening, tool execution, approval, and paused).
- [x] Recognize both bare `Отключись` and wake-name-prefixed `SkyTaps, отключись` / `Скайтапс, отключись` as the same disconnect event; added unit tests.
- [ ] Confirm Gemini farewell, playback drain, microphone release, and bubble removal on Redmi Note 9 / Android 12.


## 2026-12-24 — Nimbus teaching and natural-language quick entry
- [x] Add `Обучение` / `Стоп обучение` to the floating Nimbus controls.
- [x] Start teaching by voice or panel button; stop by voice (`стоп`, `остановить обучение`, `обучение закончено`) or panel button. The recorder toggle does not stop Gemini or hide the panel.
- [x] Give Gemini semantic Russian command rules for examples such as `добавь трату сахар 38` and `добавь приход подарок 100`, including synonyms and decimal comma.
- [x] Allow voice-started lessons to span apps while preserving app scoping for lessons begun with a known app.
- [x] Retrieve newly saved workflows dynamically through the encrypted Gemini memory tool during the same live session.
- [ ] CI tests, lint and APK build on the updated branch.
- [ ] Verify on Redmi Note 9 / Android 12: train a «Траты» add-entry workflow, stop via the button and voice, then execute both expense and income commands with different values and confirm the exact saved rows.
- Limitation until device acceptance: learned workflows are supplied to Gemini as semantic selectors and instructions; end-to-end replay is not yet verified.
