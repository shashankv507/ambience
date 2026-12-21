---
id: PLAN_002
created: 2026-12-21
status: ACTIVE
based_on: problem_statement v2
supersedes: PLAN_001
---
# Plan 002: Measurement v2: noise-aware, uncertainty-driven measurement

## Objective
Make every number the app measures trustworthy and honest about its own precision. Corrections are applied only where the measurement supports them, results are judged per frequency region, and measuring becomes quicker and more pleasant. The safety invariants and the Python-first golden-vector discipline (ADR_003) are unchanged.

## What Changed
PLAN_001 delivered the platform (M0–M2 code complete, M3/M4 still apply, carried forward below). On-device work on 2026-12-20 (ADR_008, ADR_009 results) showed that the bottleneck is now measurement reliability, not features:
- Identical EQ-off measurements differ between playbacks (about 1.7 dB averaged at 1/3 octave, 3+ dB in some bands). The bass is steady within one playback (±0.6 dB).
- The TD-17 link is SBC-only. A pure-tone sweep is its worst case: ±1–3 dB treble jitter.
- Quality numbers were single broadband RMS values. Thresholds (1.5 dB) were rules of thumb, and noise was argued about, not quantified per frequency.
- User direction (2026-12-21):
  - profile the room's noise per frequency
  - compare and decide per region
  - window and average per region
  - smarter sweeps
  - other excitations, including something more pleasant than a sweep
  - music-as-reference only if it earns its longer measurement time; otherwise the smart sweep is the default
  - music source left to Claude's choice

## Approach
1. **One concept carries the plan: every response point has an uncertainty.** `FrequencyResponse` gains an optional per-frequency `uncertainty_db`. It comes from the measured noise (per-frequency SNR) combined with the sweep-to-sweep spread, and it is reduced honestly by averaging. Everything downstream consumes it: position averaging, fitting weights, correction gating, verification, thresholds.
2. **Regions are first-class.** A `RegionPlan` (default: bass 20–250 Hz, low-mid 250 Hz–1 kHz, mid 1–5 kHz, treble 5–20 kHz) assigns each region its window length, smoothing, minimum SNR and averaging target. Reports, verification and quality checks are per region.
3. **Evidence before adoption.** New excitations are built behind the existing `Excitation` extension point and compared on the real device against the sweep, on accuracy per region, repeatability and time. The default changes only when the data says so.
4. **Music source (decision):** procedurally generated, music-like excitation synthesised in the app, using known-random-phase harmonic textures with controlled per-band energy. It is pleasant, licence-free, fully reproducible and spectrally designed for coverage. As an option, the user's own audio files can be used, with coverage reported from coherence. No bundled copyrighted tracks. Other apps' playback (Spotify etc.) cannot be captured on Android, so it is out of scope.

## Phases
1. **P1 — Noise profile and uncertainty model (foundation).**
   - `NoiseProfile`: an explicit 3–5 s ambient capture per session. It gives a PSD on the analysis grid, 1/3-octave levels and stationarity (steady vs bursty), and a pre-flight check that the sweep level clears the noise per region.
   - Per-frequency uncertainty from SNR and repeat spread. `QualityReport` reports per region instead of only broadband.
   - Engine-check and stability metrics move to smoothed, per-region values.
   - Offline validation on the saved recordings: predicted noise-only variation vs observed variation, per band.
   - ADR for the uncertainty model.
2. **P2 — Use the uncertainty.** ✅ Done 2026-12-21 (ADR_011).
   - Inverse-variance position averaging (absorbs review item 2.2).
   - Uncertainty-weighted fitting; no correction where the error bar is at least the correction size.
   - Per-region verification ("bass improved 4.1 ± 0.4 dB").
   - Noise-relative thresholds replace fixed ones.
3. **P3 — Region-aware analysis.** ✅ Done 2026-12-21, rescoped on evidence (ADR_012). Real-room data showed short windows make things worse on the Bluetooth chain, because recorder clock drift chirps the IR. P3 delivered drift estimation and compensation (bass playback-to-playback difference 1.99 → 0.72 dB). The FDW stays a non-default extension point, to be revisited with P5 data.
4. **P4 — Smart sweep.** ✅ Done 2026-12-21, scoped on evidence (ADR_013). On the TD-17 chain noise adds ~0.02 dB; slow sweep-to-sweep drift dominates.
   - Shaped (piecewise-exponential) sweeps, exact under drift compensation.
   - A no-harm planner from the level check: extra time only where noise would break the target. It returns the plain sweep on the user's chain.
   - Band limit ~8 kHz with a phone mic.
   - Targeted top-ups (noise: shaped; repeatability: one more playback), merged level-aligned with random effects.
   - Fixed P1's two-sweep under-estimate by pooling the sweep-to-sweep variance over 1/3 octave.
5. **P5 — Alternative excitations and the cross-excitation check.** ✅ Done 2026-12-21 (ADR_014). On the TD-17/Thump, bass agrees across excitations; dense signals read lower in the treble (fits SBC) and higher in the low mids (cause not yet attributed). The gate for P6 is met for the treble. The device runs also exposed a drift bug: the sweeps went uncorrected (ADR_012 amendment).
   - Periodic pink noise (synchronous averaging) and a log multitone, with drift removed by resampling.
   - Distortion estimate from the sweep harmonics (review item 2.3b). On the real run it sits at the floor (~2 %).
   - Sweep vs noise vs multitone per region in one playback (Diagnostics "Test-sound check"), which tests the SBC hypothesis.
   - Added: outlier-sweep rejection (3+ sweeps).
   - FDW revisit deferred until real P5 recordings exist.
6. **P6 — Music-like excitation, gated.**
   - The synthesised music-like signal and the user's file as the reference.
   - Dual-channel transfer function with coherence-based validity per frequency.
   - On-device trial vs the smart sweep: accuracy, repeatability, time, pleasantness. **Adopt as an option or default only if it earns it; otherwise stop at the smart sweep.**
   - If adopted, it enables closed-loop refine (review item 3.3) later.
7. **Carried forward (after P1–P4, order to be revisited):**
   - SBIR placement advice (2.4)
   - loudness-matched A/B (3.1)
   - real-data regression corpus (3.4; P1–P5 recordings seed it)
   - decay-prioritised cuts (2.5)
   - speaker-aware target (2.6)
   - volume-dependent loudness (3.2)
   - drum-path hardware EQ export (3.5)
   - PLAN_001 M3/M4 items
   - a cable (non-Bluetooth) control measurement whenever the user can connect one

## Assumptions
- Ambient noise is roughly stationary over a measurement (checked by the stationarity metric, which flags it when it is not).
- The phone mic's processing is stable within a recording (supported by the 2026-12-20 stability test).
- Regularised spectral division recovers the IR for any excitation with sufficient per-band energy (holds for shaped sweeps and periodic noise; music needs coherence gating).
- Python stays the reference; every new algorithm gets golden vectors for Kotlin.

## Risks
- **Between-playback variation may come from the TD-17/Thump chain rather than Bluetooth.** Uncertainty then stays high whatever we do, and the fix becomes "measure more, in one stream" or hardware advice. Mitigation: the cable control measurement, and the cross-excitation check in P5.
- **Music-like excitation may need more than 60 s per position for bass precision.** Mitigation: the P6 gate; the smart sweep remains the default.
- **The uncertainty model could be miscalibrated (over- or under-confident).** Mitigation: validate the predicted vs observed spread on real recordings (P1), and keep validating through the regression corpus.
- **Scope creep across six phases.** Mitigation: P1–P4 deliver the core value; P5–P6 are explicitly evidence-gated.

## Out of Scope
- Capturing other apps' playback as a reference (blocked by Android and app policies).
- Bundled commercial or copyrighted music.
- External calibrated-mic workflows beyond the existing calibration import (PLAN_001 M3).
- Laptop-side processing.
