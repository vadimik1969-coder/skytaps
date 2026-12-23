# Next integrated assistant release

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
- [ ] Learn from user corrections and successful workflows across sessions using the existing on-device memory system; do not claim model-weight training. Store only durable, useful preferences and corrections, and allow correction/forgetting.
- [ ] Improve app launch matching using the actual installed launcher app inventory, localized labels, package/component identity, and Russian/English aliases. Ask only when the match is genuinely ambiguous.
- [ ] Make screen observation on-demand by default. Capture a fresh screen image when needed for navigation or verification; continuous screen viewing is explicit opt-in and can be stopped by voice.
- [ ] Keep camera access on-demand. Support rear and front camera selection, explicit start/stop, and send frames only while the user has requested visual assistance.
- [ ] Add robust verification gates so a tool call, tap, or typed value alone never counts as completion.
- [ ] Diagnose and fix permissions/session restoration after device reboot on Xiaomi/Android 12; do not assume the cause without testing.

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
