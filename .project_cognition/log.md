# Session Log

Brief notes after meaningful sessions — pivots, dead ends, context that won't appear in git diffs.
Append entries; do not edit or remove past entries.

---

## 2026-12-19 — Project initialized
- Schema setup done without an input file. Content comes from the research and design conversation with the user (Thump 15A + TD-17 drum-room problem → Android auto-EQ app).
- Decisions: Android first; correction is an optional overlay with strength on top of the user's EQ; Python reference before Android.
- No Android SDK or Java on the machine yet. M0 needs only Python.
- Next: M0 tasks 0.1–0.11, then a real-world check on the Thump (needs the user).

## 2026-12-19 — Direction change: production quality, modular
- The user asked for a proper plan and implementation instead of an initial version, kept modular for advanced features.
- PLAN_001 rewritten in place (it was minutes old, no code yet): domain model, extension-point table, package layout for Python and Android.
- Implementation philosophy changed from MVP to production quality.

## 2026-12-19 — M0 reference DSP implemented
- `ambience_dsp` built package by package, each tested against the synthetic room (`sim`) as ground truth. 82 tests.
- Lessons that shaped the design (not visible in the code alone):
  - 1/3-octave psychoacoustic smoothing hides Q≈12 room modes. Fitting now uses `RoomEqSmoothing` (1/12 oct below 200 Hz).
  - Without role-specific bounds the fitter placed narrow +3 dB boosts (filling nulls). Boost filters are now restricted to Q ≤ 2.
  - The soft penalty let the boost cap overshoot (3.005 dB). Added a hard post-fit cap: safety invariants must be hard guarantees.
  - Masking out-of-range values with −1000 broke scipy peak prominence (a "1008 dB" mode). Detect on slices instead.
  - Dip "protected bands" could cover neighbouring modes and block their correction. They're now trimmed away from modes.
  - "RMS improvement" is the wrong success metric, since dips are left alone on purpose. Success is now measured with *peak RMS* (error above target only).
- The ±/→/‼ characters broke Windows cp1252 consoles. User-facing text is now ASCII.
- Next: user runs the real-world check (docs/measurement-cli.md). M1 needs the Android SDK installed.

## 2026-12-19 — Toolchain + M1 Android app
- User approved installing the toolchain and accepting the Android SDK license. Decisions: name "Ambience"; sideload builds first; license deferred (the repo is public with no license, so no GPL code is copied in); repo at github.com/shashankv507/ambience.
- Install gotchas: the winget JDK waited on a UAC prompt; `sdkmanager` is deprecated (new `android sdk` CLI) and package paths now use `/`; calling the `.bat` from bash splits on `;`. I deleted a portable JDK while sdkmanager was still running on it, which killed that install, so it was rerun.
- Compose BOM 2026.12 requires compileSdk **37.1** (AGP 9 DSL `release(37) { minorApiLevel = 1 }`).
- ADR_005: control-path DSP in Kotlin (golden parity with Python at 1e-6 dB, renderer band edges identical on the first run).
- Next: on-device test (which phone/OEM matters for global DynamicsProcessing support), then M2 measurement.
- On-device (S25 Ultra, Android 17): global DP works and moves onto the A2DP thread. Lesson: check the media route, not just which devices are connected. Never play test audio without asking: the phone was connected to TD-17 → Thump.
