---
id: PLAN_001
created: 2026-12-19
status: SUPERSEDED
based_on: problem_statement v1
supersedes: —
---
# Plan 001: Modular Room-Aware EQ Platform (DSP library → Android app)

## Objective
Ship a production-quality Android app that is a complete system-wide EQ and can measure a speaker and room, explain the result, and apply a room correction as an optional overlay with adjustable strength. It's built on a modular DSP library, so advanced features (FIR, capture engine, measuring with music, ML) plug in without rewrites.

## Approach
1. **Design the domain model and extension points first.** Every concern that will grow is an interface plus a registry.
2. **Python library `ambience_dsp`.** The reference implementation and source of truth. Production quality, fully tested against synthetic ground truth, with command-line tools for real-world validation.
3. **C++17 core** that mirrors the Python modules one-to-one, tested against golden vectors exported from Python.
4. **Android app** in separate Gradle modules, with the audio engine behind `EqEngine`.

---

## Domain model (shared vocabulary for Python, C++ and Kotlin)

| Type | Meaning |
|---|---|
| `FrequencyGrid` | Log-spaced frequencies (default 20 Hz–20 kHz, 48 points/octave) that every curve is evaluated on |
| `FrequencyResponse` | freqs + magnitude dB (+ optional phase), metadata (smoothing, source) |
| `ImpulseResponse` | samples, fs, peak index/delay, metadata |
| `FilterSpec` | type (from the registry), fc, gain dB, Q / slope / order, enabled. Plain data, serializable |
| `FilterSet` | ordered FilterSpecs + preamp. Evaluates to a curve, can be scaled by strength |
| `Measurement` | one position: IR, response, quality metrics, mic/calibration ID, timestamp |
| `MeasurementSession` | multiple positions + excitation config + device/room metadata → averaged response |
| `Finding` | analysis result: kind, frequency, severity, value, plain-language text, suggestion |
| `RoomProfile` | session summary + findings + correction FilterSet + target + limits |
| `SoundStyle` | user EQ (a FilterSet, or a graphic EQ converted to a FilterSet) |
| `ChainConfig` / `CombinedCurve` | layer list + safety settings → final curve, headroom, warnings |

Everything serializes to versioned JSON (`schema_version`), so profiles can move between Python, Android and export files.

## Extension points (Protocol + registry)

| Extension point | Interface | v1 implementations | Later (plug-ins) |
|---|---|---|---|
| Filter types | `FilterType.response(freqs, fs, spec)`, `.coefficients()` | peaking, low/high shelf, high/low-pass (Butterworth orders 1–8, RBJ Q), notch, band-pass, all-pass | FIR (in `FilterSet` as convolution) |
| Excitation | `Excitation.generate()`, `.extract_ir(recording)` | log sweep (ESS) | pink noise two-channel, MLS, music reference |
| Smoothing | `Smoother.apply(resp)` | fractional octave, psychoacoustic (REW-style), variable | ERB |
| Averaging | `Averager.combine(responses)` | power, dB mean, weighted | position-weighted, coherence-weighted |
| Mic calibration | `CalibrationProvider.lookup(mic_id)` | file (UMIK .txt), flat, built-in table | ML mic model |
| Analysis steps | `AnalysisPass.run(ctx) -> [Finding]` | modes, dips that can't be fixed, RT60/decay, Schroeder frequency, spread across positions, level/SNR | waterfall resonances, placement estimate |
| Targets | `TargetCurve.evaluate(grid)` | flat, house (parametric), custom points, file | ML/preference targets |
| Fitting | `Fitter.fit(measured, target, constraints) -> FilterSet` | constrained PEQ (greedy + least squares) | FIR (min/mixed phase), ML fitter |
| Chain layers | `Layer.curve(grid)` | headroom, correction (strength), style, protection high-pass, limiter (config) | loudness compensation, dynamic EQ |
| Renderers | `Renderer.render(combined) -> EngineConfig` | DynamicsProcessing bands, biquad cascade | FIR kernel |
| File formats | `FilterFormat.read/write` | Equalizer APO, REW, AutoEQ ParametricEQ, Ambience JSON | Wavelet, CamillaDSP YAML |

---

## Python package layout (`src/ambience_dsp`)
```
core/        grid.py, types.py (FrequencyResponse, ImpulseResponse), registry.py, serialization.py
filters/     spec.py (FilterSpec, FilterSet), biquad.py (RBJ designs), types.py (registry of FilterTypes)
measurement/ excitation.py (protocol), sweep.py (ESS), conditioning.py (resample, drift, trimming), quality.py (SNR, clipping, repeatability)
response/    transform.py (IR→response, windowing), smoothing.py, averaging.py, calibration.py
analysis/    base.py (AnalysisPass, Finding, context), modes.py, nulls.py, decay.py, schroeder.py, spread.py, runner.py
targets/     curves.py (flat, house, points), normalization.py
fitting/     constraints.py, peq.py (greedy + least squares), metrics.py
chain/       layers.py, combine.py (cap, headroom), render.py (bands, biquads)
session/     session.py (MeasurementSession → RoomProfile pipeline), profile.py
io/          wav.py, calibration_file.py, formats.py (APO/REW/AutoEQ/JSON)
sim/         room.py (synthetic speaker + room + noise + delay)
```
Command-line tools in `scripts/`: `make_sweep.py`, `analyze.py` (recordings → report JSON + filters + optional PNG), `export_golden.py` (C++ golden vectors).

## Android layout (`android/`, M1+)
```
:app              Compose UI, navigation, DI (Hilt)
:feature-eq       graphic/parametric editors, presets, combined graph
:feature-measure  wizard, report, correction screens
:core-model       Kotlin data classes ≙ the domain model, JSON serialization (kotlinx)
:core-dsp         C++17 core (CMake, JNI) + Kotlin facade; mirrors ambience_dsp
:core-audio       Oboe measurement I/O, mic source selection, USB mic detection
:engine           EqEngine interface; DynamicsProcessingEngine; (M4) CaptureEngine
:data             Room DB, repositories, output-device registry, active-setup resolver
:service          foreground EQ service, session broadcast receiver, quick settings tile
```

---

## Phases

### M0 — DSP library `ambience_dsp` ← CURRENT (0.1–0.11 DONE 2026-12-19; 0.12 waiting on the user)
| # | Work | Done when |
|---|------|-----------|
| 0.1 | Project setup (uv, pytest), `core` (grid, types, registry, serialization) | Types round-trip through JSON |
| 0.2 | `filters`: FilterSpec/FilterSet, every RBJ type + Butterworth high/low-pass, registry, exact complex response, strength scaling | Peaking/shelf gains exact; high-pass −3 dB at fc for Butterworth; matches `scipy.signal.freqz` |
| 0.3 | `measurement`: Excitation protocol, ESS (Farina, amplitude-compensated inverse), deconvolution, delay, harmonic gating, conditioning (resampling, trimming), quality (SNR, clipping, repeatability) | Recovers known IR + 250 ms delay; distortion separated; SNR estimate within ±3 dB |
| 0.4 | `response`: IR→response with windows (full, gated, frequency-dependent), smoothers, averagers, calibration | Flat stays flat; calibration subtracts correctly; averages correct |
| 0.5 | `sim`: speaker model + modal room (resonances with Q/decay), reflections, per-position variation, noise, delay, nonlinearity | Used by every test |
| 0.6 | `targets`: flat, house, points, normalization to the passband | |
| 0.7 | `fitting`: constraints, greedy + least-squares PEQ, never fill dips, error metrics | On simulated rooms: RMS error 20–300 Hz ↓ ≥ 50%, max peak ≤ +3 dB |
| 0.8 | `analysis`: pass framework + modes, dips, RT60 (T20/T30, EDT per octave), Schroeder frequency, position spread, findings text | Simulated modes found within ±3% |
| 0.9 | `chain`: layers, combining, boost cap, headroom, renderers (DynamicsProcessing bands, biquads) | Strength 0 = style only; cap holds; band render error < 0.5 dB |
| 0.10 | `session` + `io`: pipeline to RoomProfile; WAV; calibration files; APO/REW/AutoEQ/JSON formats | End-to-end test passes |
| 0.11 | Command-line tools + golden-vector export | Simulated WAV works end to end |
| 0.12 | **Real-world check with the user:** Thump in the drum room, compare with REW | Within ±1 dB of REW |

### M1 — Android platform and EQ engine ← CODE COMPLETE 2026-12-19, awaiting on-device test
**Requires:** Android Studio / SDK / JDK 17.
1. Gradle multi-module setup (above), version catalog, CI-ready lint and unit tests.
2. `:core-dsp` C++ port of filters, grid, chain, render + JNI + golden tests.
3. `:engine` `EqEngine` + `DynamicsProcessingEngine` (session 0 + per-session), limiter mapping.
4. `:data` Room DB: OutputDevice, SoundStyle, RoomProfile, ActiveSetup; device detection + auto-switch.
5. `:service` foreground service, session receiver, quick settings tile.
6. `:feature-eq` UI: home, graphic EQ (10/31 band), parametric editor with combined graph, presets, devices, compatibility check.

### M2 — Measurement and correction on Android
Status 2026-12-20: steps 1–3 built. Deviations:
- Kotlin `AudioTrack`/`AudioRecord` instead of Oboe (deconvolution makes timing irrelevant; ADR_005 note).
- `:acoustics` instead of `:core-dsp`.
- Tone correction layer added (ADR_006).
1. `:core-audio` Oboe sweep playback + `UNPROCESSED` recording, level calibration, USB mic detection.
2. `:core-dsp` port of measurement, response, analysis, fitting, session. Golden tests.
3. `:feature-measure` wizard (pre-check, positions, quality per measurement, retry), report, correction screen (target, limits, preview, strength, verification sweep).

### M3 — Calibration, interoperability, polish
Calibration library and import, format import/export, Goal mode, widgets, safety review, accessibility, localization structure.

### M4 — Advanced engines and ML
CaptureEngine (true filters, FIR), measuring with music, FIR fitter, ML mic compensation / target suggestion. Each is a new implementation of an existing extension point.

## Assumptions
- DynamicsProcessing on session 0 works on enough phones; per-session covers the main players.
- Phone mics are usable above about 80–100 Hz with calibration; a USB mic is recommended for bass.
- The Python modules port to C++ one-to-one.

## Risks
| Risk | Impact | Mitigation |
|---|---|---|
| Phone makers ignore global effects | EQ doesn't apply | Per-session fallback, compatibility screen, CaptureEngine (M4) |
| Phone mic bass rolloff / processing | Wrong bass correction | UNPROCESSED, calibration, conservative limits, recommend USB mic, SNR warnings |
| Bluetooth clock drift | Smeared IR | Short sweeps, drift estimation in conditioning, repeatability check |
| Over-correction | Speaker damage, bad sound | Boost cap, headroom, limiter, never fill dips, strength |
| Abstractions drift between Python, C++ and Kotlin | Bugs | One shared domain model, versioned JSON, golden vectors |

## Out of Scope
iOS, multiple speakers/subwoofer alignment, controlling speakers' own DSP, cloud/accounts, root-only engines.
