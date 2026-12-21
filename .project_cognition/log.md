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

## 2026-12-20 — M2 measurement, level check fix, tone correction
- Kotlin port of the measurement pipeline (`:acoustics`). The fitter had stalled (peak RMS 0.87 vs Python 0.09) because the cosine-polynomial |H|² lost about 7 digits for high-Q bass filters, which made the cost surface jagged. Complex-form evaluation fixed it (0.14). Python's fitter can emit duplicate +3 dB boosts at the same frequency, a quirk to clean up later.
- The user measured with the phone's own speaker and the level check flipped from "too quiet" straight to "too loud". It demanded 63/125 Hz SNR that a phone speaker can't produce. It now judges the lowest bands within 20 dB of the strongest band.
- The user asked about corrections beyond booms. ADR_006 adds a separate broad tone layer above the modal region. Tuning lesson: with a dip weight of 0.25 the tone fit never lifted a broad 3 dB treble deficit (score 0.73 < 1 dB tolerance), so the tone layer uses 0.5.
- Windows gotcha: Python's default file encoding here is cp1252, so scripted edits must pass `encoding="utf-8"`.
- The user picked the phone mic for measuring; drum-path export is still pending confirmation. Rule kept: ask before playing any audio.

## 2026-12-20 — Custom EQ editor redesign
- The user found the style editor complicated. Approved redesign (ADR_007): one editor with Simple (faders) and Advanced (free bands) modes, an interactive graph, live preview on by default, and undo. The user also asked for a 31-band option "or an incremental menu", which became a 5/10/15/31 band picker, plus direct editing by dragging points on the curve.
- Band-count changes fit fader gains to the response (damped fixed-point iteration, 30 steps, converges to 1e-9 dB at the centres) instead of interpolating, because overlapping 1/3-octave bands would otherwise change the sound. 10 → 31 reproduces the 10-band curve's ripple faithfully.
- Preview swaps only the style layer in `AppGraph`, so the safety layers can't be bypassed. Not yet tried on the device (the phone was disconnected when the build finished).

## 2026-12-20 — Critical review, then the "Now" tier
- The user asked for a critical review of the app and its algorithms, then said to proceed in the suggested order: Now (SNR bug, engine check, tone cap at 5 kHz), Next (repeated sweeps + distortion, position consistency, tone window + drift), Then (placement advice, loudness-matched before/after, real-data regression tests), Later.
- Lesson: assumptions outlive their scope. "Drift is negligible <300 Hz", the 500 ms window and trusting the phone mic were all valid until the tone layer (ADR_006) widened the band. Write each assumption's frequency range next to it.
- The SNR fix exposed a second bug: the fixed 4 s window ended before a 5 s sweep reached about 5 kHz, so the 8 and 16 kHz bands read 0 dB SNR. With the 2 s level-check sweep, every band was diluted by about 13 dB. This is probably part of the Go 3 hall flip-flop.
- The first engine-check design failed its own test: the models differed by only 0.33 dB RMS over 40 Hz–12 kHz because most of that range is 0 dB under both. Judging only where the models differ gives a 0.9 dB margin.

## 2026-12-20 — Engine check on the device: the bass resolution finding
- The user connected the phone (TD-17 → Thump) and allowed experiments. 7 engine-check runs.
- Key finding: at Android's default 10 ms frame, DynamicsProcessing's frequency resolution smears bass cuts upward (a −9 dB block at 45–90 Hz reached −12 dB at 103 Hz and −4 dB at 150 Hz). This is probably why boom correction felt weak. `setPreferredFrameDuration(80)` fixes it at a cost of about 85 ms of extra delay. Default changed to 80 ms (ADR_008 results).
- The measurement chain itself repeats to only 1–2 dB per band. The mic is VOICE_RECOGNITION on the bottom mic (no UNPROCESSED on the S25). The first sweep after attach has longer Bluetooth delay (+250 ms) and larger deviations. Needs a warm-up sweep and averaging (item 2.3).
- Automation lessons: `uiautomator dump` fails while a progress spinner animates, and Compose layout shifts after results arrive, so fixed-coordinate taps are fragile. Group results by what was recorded (`frame_ms` in result.txt), not by what the script intended.

## 2026-12-20 — Repeated sweeps (review item 2.3a)
- Built `SweepSequence` (warm-up + N sweeps in one playback, coherent IR average, repeat spread in quality), Python + Kotlin + goldens (ADR_009). Wired into positions, verification and the engine check.
- Gotcha found in the tests: segment slicing must include the recording tail. The app records 1 s past playback; the test simulations initially didn't, which made the last segment look cleaner than the others.
- Not yet validated on the device: the phone was locked when the build was ready. Next: engine check with sequences (expect EQ-off repeatability well under the earlier 3.5–5 dB), then a room re-measure at the 80 ms frame.

## 2026-12-20 — Measurement repeatability investigation (on the device)
- Added Diagnostics → "Measurement microphone path" (persisted `mic_source`) and "Stability test" (8 sweeps in one playback). `MeasurementIo.holdingOutput` keeps one output stream across the engine-check sweeps.
- Findings are in the ADR_009 results: the TD-17 is SBC-only; bass is stable within a playback but varies between playbacks; the mic path is not the cause; holding the stream did not help in one run.
- Automation lessons: verify that each run actually started (check the busy text) before waiting on logcat. A missed tap cost about 5 minutes of idle waiting while the user asked why nothing was running.
- The phone was left with mic source = Voice performance. The user disconnected the phone.

<!-- 2026-12-21T00:00:00 [planning] [new-plan] PLAN_002: Measurement v2 (noise profiling, per-frequency uncertainty, region-aware analysis, smart sweep, evidence-gated alternative excitations) -->
## 2026-12-21
- Created PLAN_002: Measurement v2. Noise profiling, per-frequency uncertainty, region-aware analysis, smart sweep, alternative excitations (pink, multitone, music-like) gated by evidence. Decisions: music source is Claude's pick (procedurally generated music-like excitation, plus optional user files; no bundled copyrighted tracks). Music-as-reference is adopted only if the data shows it is worth the longer time; otherwise the smart sweep is the default.
- Superseded PLAN_001 (platform delivered; remaining M3/M4 items carried forward in PLAN_002).

## 2026-12-21 — PLAN_002 P1: noise profile and uncertainty (ADR_010)
- Built the per-frequency uncertainty model (analytic noise floor through deconvolution and window, validated against Monte Carlo; grid-capped cell count; residual-based noise), with regions, Kotlin port and goldens. The app captures room noise and shows accuracy per region.
- Answer to the user's question about noise, from the saved device recordings: steady noise predicts 0.01–0.15 dB of variation from 63 Hz to 8 kHz, against 0.7–2.2 dB observed (1.3 of 4.1 dB at 31 Hz). The in-sweep residuals agree, so the variation between playbacks is the chain changing, not noise.
- Two lessons: (1) a script bug (rebuilding from signal() instead of the sweep body) briefly made the residual look like it explained everything. Simulation with known truth caught it. (2) Kotlin's grid start was 19.999999999999996, not 20 (numpy pins both ends), which shifted a region median. Fixed in `Grid`.
- Next: P2 (use the uncertainty: weighted averaging and fitting, per-region verification, noise-relative thresholds). A short on-device check of the noise capture and region display is pending, for when the phone is connected.

## 2026-12-21 — PLAN_002 P2: using the uncertainty (ADR_011)
- Room average: random-effects weights 1/(u² + τ²); equals the plain power average when positions are well measured (goldens unchanged to 1e-6). The fitter gets the average's uncertainty and only keeps filters larger than 2σ. Verification is per region with verdicts. Warnings are per region, naming the cause.
- Pitfall: τ² estimated from unsmoothed responses was about 3× too large (comb notches at each position) and blocked real corrections. It must be estimated at the resolution the uncertainty refers to.
- Pitfall: the app verifies at one position. Comparing with the room average would credit position differences to the EQ, so `verify_regions` takes the same-position "before".
- Side effect: in the e2e coloured-speaker test, small corrections (a +1.8 dB lift at 500 Hz, several ±2 dB room filters) are now skipped as inside the 4-position error bar. The tone-check bar went from 40 % to 30 % improvement.
- Next: P3 (frequency-dependent window and region-aware analysis). Still pending on the device: install, a noise and accuracy display check, and the first per-region verification on the TD-17/Thump.

## 2026-12-21 — PLAN_002 P3: clock drift, not windows (ADR_012)
- Tested the planned frequency-dependent window on the 8 saved real-room engine-check runs before building it. Short windows made playback-to-playback agreement worse (0.4 → 2.2 dB at 250–500 Hz), and the window choice moved band levels by up to 6.5 dB. The simulator had said the opposite: it has almost no reverberant field and no drift.
- Root cause: band arrival times in the real IRs moved linearly with when the sweep plays each band, i.e. recorder clock drift of 0.02–0.27 % per playback. Bass lands ~7 ms before the peak and the window lead-in clips it.
- Built drift compensation (analytic stretched sweep + frequency relabel; band-arrival estimator; sweep-to-sweep estimator for sequences, which avoids the speaker's group-delay bias, ~150 ppm on the Thump). On the real runs: bass pair difference 1.99 → 0.72 dB, treble 2.57 → 1.69 dB.
- FDW not adopted as default. The `RegionWindow` prototype stays in the scratchpad; to be revisited with P5 data.
- Next: P4 smart sweep. On the device: install, check that the drift line appears (expect ~0.2 % on the TD-17), and rerun the engine check to confirm the repeatability gain live.

## 2026-12-21 — PLAN_002 P4: smart sweep, scoped by the real data (ADR_013)
- First split the real uncertainty: on the TD-17 → Thump chain room noise adds ~0.02 dB per region, while sweep-to-sweep variation is 0.07–0.39 dB. A noise-shaped sweep cannot help there, so the planner was built to do no harm: on the real data it returns the plain sweep. In simulation with noise-limited bass it gives 0.98 → 0.68 dB, and a planned top-up 0.55 dB (0.52 predicted).
- Found in the 8-sweep stability run:
  - sweep-to-sweep differences grow with time lag (slow drift), and averaging more consecutive sweeps barely helps;
  - single mid outlier sweeps (1.4 dB);
  - the first sweep after the warm-up is 0.8 dB quiet (the BT sink is still ramping);
  - P1's two-sweep uncertainty was ~25 % low (the median of 1-dof estimates). Fixed by pooling the variance over 1/3 octave.
- Pitfalls:
  - Merging playbacks without level alignment made a 0.8 dB ramp look like 0.36 dB of bass uncertainty.
  - The shaped-sweep drift estimate was 14 % low until the d·L(f) term (frequency scaling × local rate) was modelled. It is constant for plain sweeps, so it never showed before.
- Band limit set at ~8 kHz (not 5): the tone fit's smoothing and the 4 kHz drift band need data above 5 kHz.
- Next: P5 (periodic pink / multitone, distortion, SBC cross-excitation, FDW revisit). Worth adding: robust outlier-rejecting sweep averaging. On the device: install P1–P4, confirm the plan line says "plain" on the TD-17, try a top-up, test sweep length against repeatability, and the Go 3 hall retest.


## 2026-12-21 — PLAN_002 P5: alternative excitations, distortion, cross-excitation check (ADR_014)
- Built periodic pink noise and a log multitone with synchronous averaging. Drift is undone by windowed-sinc resampling, because periodic averaging needs exact periods (0.2 % drift moves each period ~130 samples). In simulation pink matches the sweep to 0.002–0.007 dB, the multitone to 0.003 dB at its tones, and drift is exact to 0.004 ppm.
- Pitfalls:
  - The first-pass drift lag was ~3.5 ppm off because drift also scales frequency (27 bins at 10 kHz), which decorrelates the high bins. Fixed with a second pass after resampling.
  - Parabolic peak interpolation left 0.3 ppm of bias. Fixed with a phase-slope fraction.
  - Interpolating the sparse multitone onto the grid aliased the room's comb filtering (1.6 dB of spurious difference). It must be compared at the tones.
  - Outlier deviation must be a median: RMS was dominated by deep nulls (1–2 dB "deviation" in the bass).
- Real data (8-sweep TD-17/Thump run):
  - Harmonic distortion is at the floor in every region (~2 %, i.e. not resolvable). The Thump is not distorting at that level.
  - Outlier rejection picks exactly the two sweeps found by eye in P4 (the sink-ramp first sweep and the mid glitch). That helps the mids (0.58 → 0.31 dB) and was mixed once (low mids 0.16 → 0.39).
- Diagnostics "Test-sound check" (~39 s) runs sweep + pink + multitone in one playback and saves the recording. This is the SBC test, waiting for the phone.
- Next on the device: install P1–P5, run the test-sound check on the TD-17/Thump, pull `measurements/excitation-*`. Its verdict gates P6: if pink and sweep differ, music-like excitation is worth building; if they agree, the smart sweep stays. Also pending: plan line, top-up, sweep length vs repeatability, Go 3 hall retest.

## 2026-12-21 — Test-sound check on the device; drift veto bug
- Five checks on the TD-17/Thump (one on the Voice performance mic, four on Auto) plus one accidental stability test. Results are in the ADR_014 results.
- Bug found: in two-sweep sequences a failed band fit (−11 549 ppm, residual 4 ms) vetoed the correct sweep-to-sweep drift (1961 ppm), so normal measurements on this chain were not drift-corrected. Only a clean band fit may veto now. The check uses the periodic parts' drift for its sweeps. Python + Kotlin + tests; the goldens moved only in the check case (~0.07 ppm).
- Findings: bass agrees across excitations. Dense signals read +1–2 dB in the low mids and lower in the treble (tones −2…−7 dB, fits SBC). The Voice performance mic suppresses steady noise, so the mic source is back on Auto.
- Automation: a scrolled layout sent a tap to "Run stability test". Locate the button by its text from the uiautomator dump each time.
- Recordings are in `data/device/` (gitignored).
- Next: cable control measurement (attributes the low-mid lift); re-measure the room now that drift correction works; then P6 for the treble.
