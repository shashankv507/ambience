---
version: 2
updated: 2026-12-19
---
# Problem Statement

## Goal
Build **Ambience**, an Android-first equalizer app that:
1. Is a complete EQ for everything the phone plays (graphic and parametric, presets, per-output-device profiles), whether the output is Bluetooth or a cable.
2. Measures the playback setup (speaker + room) with sweeps through the phone's mic or an external mic, and explains what it found (room modes, dips that can't be fixed with EQ, reverb, placement tips).
3. Generates a **room correction** from that measurement and lets the user apply it as an **optional overlay with adjustable strength**, on top of their own EQ ("sound style"). Correction makes the speaker sound right in the room; the user's EQ adds taste.

## Why This Exists
- Powered PA speakers and big home speakers (for example a Mackie Thump 15A driven by a Roland TD-17 module, playing drums and Bluetooth music) boom in small rooms. Room modes below about 300 Hz, strongly excited by 15" woofers, dominate the sound.
- Most owners don't know how to EQ. Default speaker voicings assume open space, not a 3×4 m room.
- Existing tools are split:
  - HouseCurve (iOS) measures and fits filters but can't apply them.
  - Wavelet and JamesDSP (Android) apply system-wide EQ, but their auto-EQ is for headphones only.
  - Sonos Trueplay does the whole thing, but only for Sonos speakers.
  - REW is powerful but desktop-only and needs expertise.
- No app found combines measuring a room, fitting an EQ and applying it system-wide, for any speaker, in one phone app.

## Success Criteria
- [ ] On a real setup (Thump 15A in the drum room), the corrected response at the listening area has peaks below 300 Hz reduced to within ±3 dB of the target (averaged over several positions), confirmed by a verification sweep.
- [ ] The Python reference matches REW's measurement of the same recording within ±1 dB (20 Hz–20 kHz, 1/6-octave smoothing).
- [ ] A non-expert can go from "new speaker" to "correction applied" in under 5 minutes with the guided wizard.
- [ ] The user's EQ, room correction (0–100%) and safety settings combine predictably. Total boost never exceeds the configured cap, and output never clips.
- [ ] The EQ applies system-wide to common players (Spotify, YouTube Music, local players) on most Android 10+ phones, and switches profiles automatically when the output device changes.

## Scope
**In:**
- Android app (Kotlin/Compose) with system-wide EQ: graphic, parametric, presets, profiles, auto-switch by output device.
- Measurement: log sweep and pink noise, measuring at several positions, quality checks, automatic Bluetooth delay handling.
- Mic support: built-in mic (with a calibration table per phone model), USB measurement mic plus its calibration file, user-supplied calibration files.
- Room analysis report: frequency response, room modes, dips that can't be fixed with EQ, RT60, placement tips.
- Correction fitting with safety limits, a verification sweep, and the correction layer with adjustable strength.
- Import and export (AutoEQ, Equalizer APO, REW filter formats).
- A shared DSP core (C++) with a Python reference implementation used as the test oracle.

**Out (for now):**
- iOS (can't process other apps' audio). It may come later as a measurement-only companion.
- Correcting timing and phase across the full range with FIR filters in v1. That needs capture mode (M4).
- Multiple speakers or subwoofer alignment, crossovers, controlling speakers' own DSP.
- Cloud features, accounts.
- Root-only audio processing (the JamesDSP style).

## Constraints
- **Android audio limits:** the realistic system-wide route is the `DynamicsProcessing` audio effect on the global session or on sessions players announce. Its EQ is defined by band frequencies and gains (no Q), and support varies by phone maker. True filters with Q, or FIR, need `AudioPlaybackCapture`, which adds friction and delay, and some apps block it.
- **Phone mics:** automatic gain control and noise suppression must be off (`UNPROCESSED`, which not every device supports). Built-in mics are weak below about 100 Hz, exactly where room modes are.
- **Bluetooth delay** of 150–300 ms that varies: the measurement method must not depend on it.
- **Speaker safety:** limited boosts, automatic headroom, an always-on limiter.
- **Development machine:** Windows. No Android SDK or Java installed yet (needed from M1).

## Decisions (2026-12-19)
- Name: **Ambience**, package `dev.ambience.app`.
- Distribution: **developer/sideload builds first**, chosen for fast iteration and experiments on the device. Publishing (Play Store or F-Droid) is decided later, if needed.
- License: **deferred**. The repo is public with no license file, which means all rights reserved by default: others can read the code but not reuse it. Until decided, don't copy GPL code (e.g. JamesDSP) into the codebase; reference it only. This keeps every licensing option open.
- Code hosting: https://github.com/shashankv507/ambience

## Open Questions
- Is a USB measurement mic (UMIK-1) available for validation? It strongly affects how much we can trust measurements below 100 Hz.
- Minimum Android version: 10 (API 29) assumed.
