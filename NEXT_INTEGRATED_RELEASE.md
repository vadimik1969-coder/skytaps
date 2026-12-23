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
- [ ] Add a spoken disconnect flow: say a brief goodbye, stop the live session, stop listening, and release the microphone.
- [ ] Implement durable experience memory (separate from user facts): record app/context, generalized task intent, action pattern, verification evidence, and outcome. Persist only privacy-safe, useful lessons; never store passwords, codes, dictated private field contents, or raw screen trees. Reuse verified successful workflows on later sessions, but re-observe the live screen and revalidate every target before acting. A failed or ambiguous attempt must never be promoted to a successful lesson. Record failure causes and user corrections as lessons; let the user correct, replace, or forget them. Keep this on-device and encrypted.
- [ ] Add a feedback path: when the user says an action was not done or corrects the method, mark the related lesson as rejected/corrected, do not keep repeating it, and persist the correction for future sessions.
- [ ] Enforce a controller-owned truth gate: distinguish requested, attempted, action-dispatched, screen-changed, and outcome-verified states. A tap, tool response, model statement, text entry, navigation, spinner, or changed screen alone is not proof of task completion. For data-entry tasks, verify both exact field value before submission and the resulting saved item/value after submission. For other tasks, define outcome-specific evidence (opened app/package, selected state, playback state, etc.).
- [ ] Do not accept model free text or a model-issued `done` as proof. The controller may return `completed=true` only when its own verification predicate passes for the user's requested outcome. Otherwise return `completed=false` with a truthful status (`not_attempted`, `attempted_unverified`, `failed`, `blocked`, or `needs_user_input`) and a concise reason. Spoken success wording must be derived from this controller result, never from the model's unsupported claim.
- [ ] On verification failure, stop the old action sequence, capture a fresh observation, record a privacy-safe failure lesson, and either retry with a materially different evidence-based action or report the problem. Never blindly repeat a tap or pretend the action succeeded.
- [ ] Improve app launch matching using the actual installed launcher app inventory, localized labels, package/component identity, and Russian/English aliases. Ask only when the match is genuinely ambiguous.
- [ ] Make screen observation on-demand by default. Capture a fresh screen image when needed for navigation or verification; continuous screen viewing is explicit opt-in and can be stopped by voice.
- [ ] Keep camera access on-demand. Support rear and front camera selection, explicit start/stop, and send frames only while the user has requested visual assistance.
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
- [ ] Switch rear/front camera by voice; confirm camera is off after stop.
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
- [x] Audited Gemini `watch` completion path: a media pause key is now treated as dispatched-but-unverified; a fresh screen is returned and Gemini must verify playback state before reporting completion.
- [ ] Add/extend automated coverage for the watch truth gate and complete the audit of media activation, panel transitions, photo capture, launch, sendDraft and approval completion paths.
- [ ] Run one final CI verification/build only after the remaining audit fixes are complete. Do not distribute intermediate APK artifacts.- [x] Audit video activation: playback is reported only when a fresh screen exposes an explicit Pause control; added unit coverage for positive and negative evidence.- [x] Audit voice-approved actions: approval and a changed screen no longer produce terminal task completion; a fresh screen is returned for Gemini to verify the requested outcome.- [ ] Implement camera support in the integrated Gemini phone tool: permission-gated on-demand camera session, rear/front selection, explicit stop, and camera frames only while visual assistance is requested. The existing external-camera shutter helper does not satisfy this requirement.- [ ] Add a Gemini-owned spoken goodbye before disconnect; currently the stop phrase ends the service immediately, so no farewell is spoken. Preserve microphone release and do not add a second TTS voice.
