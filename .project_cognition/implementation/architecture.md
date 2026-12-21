---
updated: 2026-12-19
active_plan: plan_002
---
# Architecture

## Overview
Two deliverables share one DSP design:
1. **`src/ambience_dsp/` (Python reference).** Measurement, analysis, fitting and the EQ chain. It defines correct results, provides command-line tools for real-world validation, and acts as the test oracle for the C++ core.
2. **`android/` (Android app, from M1).** A Kotlin/Compose UI, a C++ DSP core called through JNI (a port of the reference), and an `EqEngine` interface that applies the combined curve system-wide.

### The audio chain (ADR_001)
```
source → [headroom gain] → [room correction × strength] → [sound style (user EQ)]
       → [speaker protection high-pass] → [limiter] → output
```
- The layers are combined into one target magnitude curve (in dB) on a dense log-frequency grid.
- Correction strength scales each correction filter's gain in dB (so 0.5 means half the correction).
- After combining, a **boost cap** limits the total at each frequency, and headroom = −max(total boost).

### Measurement pipeline
```
sweep generation → playback (any route, incl. Bluetooth) + recording → resample to the sweep rate
  → deconvolution (inverse filter) → IR + delay (peak) → remove distortion products → window
  → frequency response → mic calibration → per-position responses → power average
  → smoothing → analysis (modes, dips, RT60, Schroeder freq) → fit against target → filters
```

## Tech Stack
- **Reference:** Python 3.13, numpy, scipy (signal, optimize, io.wavfile), pytest. Managed with `uv`.
- **App (M1+):** Kotlin, Jetpack Compose, minimum Android 10 (API 29), C++17 DSP core (NDK, JNI), Oboe, Room DB, Gradle.

## Structure
Package layout, domain model and the full list of extension points: see `plans/plan_001.md` (sections "Domain model", "Extension points", "Python package layout", "Android layout").

| Package | Responsibility | Extension point |
|--------|---------------|-------|
| `core` | Frequency grid, response/IR types, registry, versioned JSON | `Registry[T]` |
| `filters` | FilterSpec/FilterSet, RBJ + Butterworth designs, exact responses | `FilterType` |
| `measurement` | Excitations (ESS), deconvolution, conditioning, quality | `Excitation` |
| `response` | IR→response, windows, smoothing, averaging, mic calibration | `Smoother`, `Averager`, `CalibrationProvider` |
| `analysis` | Modes, dips, decay/RT60, Schroeder frequency, spread → Findings | `AnalysisPass` |
| `targets` | Target curves + normalization | `TargetCurve` |
| `fitting` | Constrained PEQ fitting, metrics | `Fitter` |
| `chain` | Layers, combining, boost cap, headroom, renderers | `Layer`, `Renderer` |
| `session` | Measurement session → RoomProfile pipeline | — |
| `io` | WAV, calibration files, filter formats | `FilterFormat` |
| `sim` | Synthetic speaker + room for tests | — |
| `android/` | App (M1+), Gradle modules mirroring the packages | `EqEngine` |

## Key Decisions
| Decision | Rationale | ADR |
|----------|-----------|-----|
| EQ as separate layers, correction is an optional overlay with strength | Keeps taste and the room fix separate and makes correction easy to undo | ADR_001 |
| v1 applies EQ through DynamicsProcessing (band-sampled curve) behind an `EqEngine` interface | The only system-wide route without root or capture | ADR_002 |
| Python reference first, C++ core for Android, tested against Python | Validate the algorithms quickly; one source of truth | ADR_003 |
| ESS as the main measurement method | Robust to delay, separates distortion | ADR_004 |
| Control-path DSP in Kotlin (JVM, golden-tested); C++ only for real-time paths | Faster iteration; microsecond-scale maths doesn't need native code | ADR_005 |
| Separate broad "tone correction" layer above the room-mode region | Fixes speaker coloration and balance without chasing position-specific comb filtering | ADR_006 |
| One custom-EQ editor (Simple 5/10/15/31 faders ↔ Advanced free bands) on an interactive graph, with live preview via a style-layer override | Edit what you hear, hear it while editing, safety layers stay in the chain | ADR_007 |
| On-device engine check (step vs blended bands) before trusting the renderer model | OEM engines may differ; a measurement replaces the assumption | ADR_008 |
| Warm-up + repeated sweeps in one playback, coherently averaged | Bluetooth start-up corrupts a cold sweep; repeats give SNR and a consistency check | ADR_009 |
| Per-frequency uncertainty from in-sweep residual noise, reported per region | Honest error bars at the resolution used; leading silence misses bursts | ADR_010 |
| Random-effects weighted room average; 2σ-gated fitting; per-region verification; region warnings | Correct only what the measurement can confirm; equals plain average when data is good | ADR_011 |
| Recorder clock-drift compensation via the analytic stretched sweep; FDW not default | Bluetooth drift chirps the IR and clips bass; measured 1.99 → 0.72 dB bass repeatability | ADR_012 |
| Smart sweep: shaped piecewise-exponential sweeps, no-harm planner from the level check, ~8 kHz band limit, targeted top-ups merged level-aligned; repeat variance pooled over 1/3 octave | Noise is negligible on loud chains (slow drift dominates), so planning must never hurt; two-sweep uncertainty was under-stated | ADR_013 |
| Periodic pink / multitone (splitmix64 phases, drift by sinc resampling), harmonic distortion from the sweep, outlier-sweep rejection, one-playback cross-excitation check | Tests whether the chain treats sweeps like music (SBC hypothesis); reports distortion honestly against its floor; removes glitched sweeps | ADR_014 |

## Constraints
- Never boost dips; total boost capped (default +3 dB); headroom applied automatically; limiter always on.
- Room (boom) correction range by default 20–300 Hz (up to the Schroeder frequency). Above it, only the broad tone layer (ADR_006): 1/3-octave smoothing, ≤5 filters, Q ≤ 2, boosts ≤ +2 dB, up to 5 kHz without a mic calibration (10 kHz with one).
- Measurement must not depend on output delay or route.

## Current State
- 2026-12-19: **M0 tasks 0.1–0.11 done.** `ambience_dsp` complete, with every extension point implemented and registered. 82 tests pass (`uv run pytest`), including an end-to-end loop: measure → profile → corrected playback → verification sweep.
  - Verified on the simulated room: Bluetooth delay recovered exactly; RT60 within 3%; modes found within ±4%; peak RMS above target cut by about 95%; worst residual peak about 0.4 dB; DynamicsProcessing band render RMS error < 0.5 dB at 128 bands.
  - CLI tools: `scripts/make_sweep.py`, `analyze.py`, `simulate.py`, `export_golden.py` (golden vectors in `golden/`).
- **Pending:** 0.12 real-world check on the Thump vs REW (needs the user; see `docs/measurement-cli.md`).
- 2026-12-19: **Toolchain installed**: JDK 17 (Temurin, system), Android SDK (platforms 36/37.0/37.1, build-tools 36.0/36.1, NDK r29, CMake 3.31.6, platform-tools), Android Studio. `JAVA_HOME`/`ANDROID_HOME` set at user level.
- 2026-12-19: **M1 code complete, builds** (`android/`, AGP 9.5.3, Gradle 9.9.4, Kotlin 2.5.0, Compose BOM 2026.12.00, compileSdk 37.1, targetSdk 36, minSdk 29). 16 Kotlin tests pass, including golden parity with Python.
  - Modules: `:dsp` (pure JVM), `:engine` (DynamicsProcessingEngine, 128 fixed bands, limiter always on), `:data` (JSON file store, setups per output device, OutputDeviceMonitor), `:app` (AppGraph pipeline, EqService foreground service, Compose UI: Home / Styles / Rooms / Diagnostics).
  - 2026-12-19 **On-device check, Samsung S25 Ultra (SM-S938B, Android 17 / API 37, One UI 9):**
    - The global (session 0) DynamicsProcessing attaches, is enabled, and has control at priority Int.MAX_VALUE.
    - AudioFlinger moves it onto the active output thread: with playback to Bluetooth A2DP (TD-17 AUDIO), the effect sits on the A2DP mixer thread together with the track.
    - Samsung's own "MySpace Library" effect runs on the player's own session; it doesn't conflict with ours.
    - Output detection now follows the real media route (`getAudioDevicesForAttributes`, API 33+) and updates when playback changes. Ranking connected devices had wrongly shown "Phone speaker" while A2DP was connected.
    - Still to confirm: a listening A/B by the user.
  - Deviations from PLAN_001 M1: JSON file store instead of Room DB (simpler, same format as the Python tools); session broadcast receiver registered dynamically in the service (Android 8+ doesn't deliver these implicit broadcasts to manifest receivers); no Hilt (manual AppGraph); quick settings tile deferred to M3.
- Open technical question for M1: does AOSP DynamicsProcessing apply band gains as steps or interpolate between bands? The renderer assumes steps; check on a device and adjust `BandEqConfig.reconstruct_db` if needed.
- 2026-12-20: **M2 in-app measurement built** (`:acoustics` pure-JVM port of the measurement pipeline, matching Python at ≤1e-6 per stage; `:audio` with AudioTrack playback and UNPROCESSED/VOICE_RECOGNITION recording; wizard in Rooms; an override channel in AppGraph so the service stays the only engine owner during sweeps).
  - The level check judges the speaker's own range: the lowest octave within 20 dB of its strongest band, not always 63/125 Hz. Phone speakers could never pass the old rule.
  - Tone correction layer (ADR_006) in Python, Kotlin, profile documents, setups (`tone_enabled`/`tone_strength`), the Home slider, the wizard result and verification. 91 Python and 34 Kotlin tests pass.
  - Pending: the first real measurement by the user (TD-17 → Thump, and the phone speaker), then the drum-path export.
- 2026-12-20: **Custom EQ editor redesigned** (ADR_007). `ui/eq/` contains `EqDraft` (pure editing rules), `EqEditorViewModel` (undo, copy-on-edit, preview), `EqGraph` (drag/paint), `Faders`, `BandPanel`, `EqEditor` and `StyleList` (curve thumbnails; tap to use). `AppGraph.setPreviewStyle` gives live preview. `GraphicEq` moved to its own file with 5/10/15/31 layouts and `fromResponse` (golden parity). 102 Python and 43 Kotlin tests pass.
- 2026-12-20: **Review fixes, "Now" tier.**
  - Band SNR is now measured while the sweep is in each octave (`swept_band_snr_db`). The old fixed 4 s window understated every band by about 8–13 dB, and above about 5 kHz it saw silence (it read 0 dB), which hurt the level check (2 s sweep).
  - The tone band is capped at 5 kHz without a mic calibration.
  - Engine check (ADR_008) run on the S25 Ultra → TD-17 → Thump. At Android's default 10 ms frame, DynamicsProcessing smeared bass cuts up to about 170 Hz (a 50 Hz cut acted at 70–150 Hz). An 80 ms frame places them correctly and adds about 85 ms of delay. The default `engine_frame_ms` is now 80.
  - Repeated-sweep measurement (ADR_009): every position, verification and engine-check phase is warm-up + 2 sweeps, averaged; quality reports sweep agreement.
  - PLAN_002 P1 done (ADR_010): noise profile, analytic noise floor, in-sweep residual, per-region SNR/uncertainty/repeat in every measurement (Python + Kotlin + goldens); app captures 4 s of room noise before the level check and shows accuracy per region per position; engine check reports EQ-off repeatability per region.
  - PLAN_002 P2 done (ADR_011): uncertainty-weighted room average (random effects), uncertainty-gated PEQ fit (room + tone), per-region verification against the same position, per-region quality warnings, uncertainty stored in profiles; app shows "How sure" on the result and per-region check lines. Python + Kotlin + goldens (`WeightedGoldenTest`).
  - PLAN_002 P3 done (ADR_012): drift estimation (band arrivals; sweep-to-sweep for sequences), compensated deconvolution with `LogSweep.stretched`, frequency relabel, drift-aware sequence slicing, `drift_ppm`/`drift_method` in quality, app line. Python + Kotlin + goldens (`DriftGoldenTest`); earlier goldens bit-identical.
  - 139 Python and 26 Kotlin acoustics tests pass.
  - PLAN_002 P4 done (ADR_013): `measurement/shape.py` + shaped `LogSweep`, `session/plan.py` (band limit, `plan_sweep`, `plan_top_up`), `session/measurement.py` (`Measurement` with `parts`, level-aligned `merge`), `add_top_up`, `swept_regions`, repeat-variance pooling. Kotlin port (`SweepShape`, `Plan`, `Measurement`, `PlanGoldenTest`). App: band-limited measurement sweep, sweep plan from the level check, "Improve …" top-up per position.
  - PLAN_002 P5 done (ADR_014): `measurement/periodic.py`, `periodic_analysis.py`, `resample.py`, `distortion.py`, `robust.py`; `session/excitation_check.py` + `excitation_compare.py`; `RegionQuality.distortion_pct/limited`, `QualityReport.rejected_sweeps`. Kotlin port (`Periodic`, `PeriodicAnalysis`, `Resample`, `Distortion`, `Robust`, `ExcitationCompare`, `ExcitationCheck`, `P5GoldenTest`). App: distortion line per position, Diagnostics "Test-sound check" (saves its recording), shared `ensureEngineAttached`.
  - 173 Python and 34 Kotlin acoustics tests pass.
  - 2026-12-21 device run: drift veto fix (`clean_fit`; ADR_012 amendment); the excitation check feeds the periodic stream drift to its sweeps (`add_sequence(drift=…)` / `processSequence(known=…)`). 175 Python and 36 Kotlin acoustics tests pass.
