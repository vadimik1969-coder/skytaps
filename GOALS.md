# Goals (Erfan)

These goals were written for Joyride and are applied to this Skytaps fork, except the ChatGPT login part (Skytaps already has Gemini, Local and optional ChatGPT Skydive, so login, onboarding, default mode and Skydive stay unchanged).

Additional requirements for this fork:

- Fully hands-free: every approval or confirmation is asked and answered by voice; simple device actions do not ask.
- Reply in the language the user speaks (Persian, English or any other).
- Gemini sees the screen consistently (screen images on by default; Computer Use when labels fail).
- Short-term and long-term memory, stored only on the device.
- Keep the Skytaps look unchanged: features are only added (this replaces the Joyride goal "Remove decorative avatar").
- Long-press of the power / side key (default digital assistant) starts listening in place over the current app with the small floating overlay; it never opens the Skytaps main screen.
- Multiple providers chosen in Settings: Gemini, OpenAI and any OpenAI-compatible endpoint (base URL, key, model). No provider or model is a default or locked in.
- Multi-step tasks: a generic observe, plan, act, verify loop with up to 40 steps and 10 minutes per task.
- Every task, command and permission works by voice.
- Joyride strengths ported: live screen frames (up to 30 fps locally, keyframes to the model) and Android speech recognition and text-to-speech for providers without native audio.

## Status (2026-12-21)

- Done on branch `erfan-goals`: everything above; debug build and 218 unit tests pass.
- Checked on an Android emulator: Skytaps set as default assistant, the assist key opens the floating overlay over the current app without opening the main screen.
- Not yet verified: live sessions with each provider (need real API keys on a device).

---

```text
JOYRIDE — PROJECT GOALS

Our Intended Transformation

We want to evolve the existing Joyride Android application into a standalone, independent Android assistant while preserving its existing identity, interface, architecture, and working capabilities.

Required Changes

Action| Feature| Goal
Remove| ChatGPT login| Completely remove mandatory ChatGPT sign-in.
Remove| Registration and user accounts| No mandatory registration or personal account.
Remove| Mandatory OpenAI connection| Joyride must not depend on an OpenAI account.
Add| AI Provider configuration| Allow provider and API key selection exclusively through Settings and Management.
Preserve| Main application interface| Keep the existing Joyride environment and core experience.
Add| Power / Side Key activation| Support assistant activation through the device's supported power or side-button mechanism.
Preserve| Screen-sharing consent| Keep the standard Android screen-sharing confirmation dialog.
Add| Return to main screen| After successful screen-sharing approval and session startup, return to Joyride's main screen where Android permits.
Preserve| Floating controller| Keep the existing floating controller fully functional.
Remove| Decorative avatar| Remove unnecessary decorative avatar elements.
Add| Default Android assistant| Allow Joyride to be selected as the device's default digital assistant.
Exclude| Always-on voice wake-up| No permanent background listening or wake-word functionality.

Overall Principles

- Keep the existing Joyride application. Do not replace it with another product.
- Preserve existing working features.
- Avoid unnecessary rewrites and architectural changes.
- Make AI provider configuration independent of the core Joyride control engine.
- Do not make any specific AI provider mandatory.
- Avoid performance degradation and instability.

Desired Outcome

A standalone, usable Android application that retains Joyride's existing capabilities, does not force ChatGPT/OpenAI login, and allows independent AI provider configuration.
```
