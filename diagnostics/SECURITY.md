# Diagnostic channel: security boundary

The repository is public. Never publish raw speech, screenshots, accessibility trees, credentials, API keys, device identifiers, or raw logs here.

Initial test: synthetic messages only, with request IDs and no device actions. No automatic upload or remote execution is enabled.

Proposed next stage:
- Separate private repository or authenticated HTTPS service for diagnostic data; verify access from both the phone and the assistant connector before enabling upload.
- Phone-side explicit opt-in, visible status and stop control. Upload only user-approved, redacted diagnostic events; exclude transcripts by default.
- Use narrowly scoped, revocable credentials stored in Android Keystore, never in source, APK, logs or URLs. No repository-wide personal access token embedded in the app.
- Treat incoming tasks as untrusted. Initially allow only a bounded request for a sanitized diagnostic report, with unique ID, expiry and replay protection. No arbitrary shell commands, file access, UI control or silent screen capture.
- Require explicit user consent before any future screen capture or remote action. No continuous monitoring.
- Test with synthetic data first. Confirm end-to-end delivery and revocation before real logs. Do not publish signed releases.

This document is a design proposal, not an implemented or verified phone agent.
