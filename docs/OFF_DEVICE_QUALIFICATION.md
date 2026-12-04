# JARVIS: qualification without a phone

This checklist complements the [canonical roadmap](JARVIS_ROADMAP_MACRO_CATEGORIES.md).
It does not move release gates or mark any area as device-verified.

| Area | Work that can continue without an Honor 200 | Hardware or prerequisite gate |
| --- | --- | --- |
| A / B · Offline Beta and knowledge | JVM and emulator regressions for retrieval, citations, missing sources and failed import writes; synthetic turn cancellation and late replies. Keep synthetic fixtures separate from real-model benchmarks. | Beta acceptance in airplane mode, real archive and model performance; Pass 14B artifacts before Pass 15. |
| C · Reminders / automations | Recovery windows, duplicate checks, rescheduled occurrence receipts, reboot plan and per-step failure/timeout isolation. | Actual reboot, notification permissions, background delivery and MagicOS scheduling. |
| D · Voice | Microphone ownership and state transitions with deterministic inputs; non-device codec/parser checks. | Bluetooth audio routing, latency, VAD/AEC and interruption behavior on hardware. |
| E · Actions and UI | Tool authorization/parameter checks and lifecycle policy; UI/integration checks on emulator where supported. | Permissions and real foreground service behavior, then end-to-end acceptance. |
| F · Backup | Synthetic manifests, dependency-aware retention, refusal to prune an incomplete inventory, and rewriting unchanged bytes when their local archive is missing or fails SHA-256 (one read per candidate archive). | Restore of a synthetic encrypted dataset on an isolated install, including SAF and optional cloud destinations. Never use live personal data for the first trial. |
| I · PC Core and protocol | Fake-provider HTTP/SSE conformance, terminal events, error handling and conversation persistence. | Actual local model on the PC; Honor on the intended LAN; offline fallback and user settings. Optional and not a prerequisite for Android offline. |
| G / H / J · Later expansions | Readiness, dependency reconciliation and defensive design review only where it does not bypass roadmap gates. | Keep expansion and post-release implementation behind their documented gates. |

## How to label evidence

- **JVM / Python:** pure behavior and simulated providers. Does not verify network, storage or audio behavior on the phone.
- **CI build / emulator:** record the actual job and distinguish a compiled instrumented suite from one that executed.
- **Device:** record the APK commit, model, input fixture and observed result on the isolated installation.
- **Independent review:** record the reviewer and reviewed commit; unassigned or unavailable is pending, not passed.
- Keep the phone's offline path working with Core disabled. Do not merge or publish solely because one of these checks passes.

## Next device session (deferred)

Group the isolated Beta checks rather than install once per fix: a supported and
an unsupported answer, a synthetic backup/restore with an older retained
archive, one reboot/background reminder, then a short microphone handover.
Run the optional PC stream interruption and local fallback separately, so a
PC or LAN problem does not hide an Android-only regression.
