# Measuring a Real Room with the Reference Tools

## What It Does
Measures a real speaker + room (e.g. Thump 15A driven by the TD-17) with sweeps, produces a plain-language room report, a room correction, and the band configuration the Android engine will use. This is PLAN_001 task 0.12: validating the DSP on real hardware before the app exists.

## How to Use
1. **Make the sweep** (from the repo root):
   ```
   uv run python scripts/make_sweep.py out/sweep.wav
   ```
   This writes `out/sweep.wav` (≈9 s: 1 s silence, 5 s sweep 15 Hz–20 kHz at −12 dBFS, 3 s silence) and `out/sweep.json`. Keep the JSON: analysis needs it.
2. **Copy `sweep.wav` to your phone.** Play it over Bluetooth into the TD-17, so the measurement covers the real chain (phone → Bluetooth → TD-17 → Thump).
3. **Record at 3–6 positions** around where you sit and play (move about 0.5–1 m between them, at ear height). Record on the laptop (USB mic ideal, e.g. UMIK-1) or with another phone's voice recorder app (uncompressed WAV if possible). Start recording, then start playback; stop after playback ends. One WAV per position.
   - Set the volume to a normal-loud playing level. The report warns if it's too quiet or clipped.
   - Keep the room quiet during the sweep.
4. **Analyze:**
   ```
   uv run python scripts/analyze.py out/sweep.json rec1.wav rec2.wav rec3.wav --out out/drum_room --room 4.0x3.2x2.6 --plot
   ```
   `--room` (L×W×H in metres) is optional but enables mode identification and the Schroeder frequency. Add `--mic-cal umik.txt` for a calibrated mic, and `--target flat` / `--bass-gain 2` to change the target.
5. **Read the results** in `out/drum_room/`:
   - `report.txt`: findings (booms, dips EQ can't fix, reverb, bass extension, Bluetooth delay) and the correction filters.
   - `profile.png`: measured vs target vs predicted, plus the correction curve.
   - `correction_apo.txt` / `correction_rew.txt`: import into REW, Equalizer APO, or enter by hand into a hardware DSP between the TD-17 and the Thump.
   - `android_bands.json`: what the Android engine (M1) will load.
   - `profile.json`: the full room profile (the app's format).
6. **Cross-check with REW (success criterion):** import the same WAVs into REW (File → Import sweep recordings) and compare the averaged response; they should agree within ±1 dB at 1/6-octave smoothing.

## Important Constraints
- Phone and laptop mics are weak below about 80 Hz. Bass readings there are approximate unless you use a calibrated USB mic. The report flags noisy bass bands.
- Analysis is done in 48 kHz. Recordings at other rates are resampled automatically.
- Clock drift between the playback and recording devices is ignored. This is fine for sweeps ≤ 5 s (it only blurs the top octave, not the bass).
- The correction only cuts peaks and gently lifts broad dips (≤ +3 dB, Q ≤ 2). It never boosts below the speaker's measured bass limit, and never touches dips marked as unfixable.

## Related Decisions
ADR_001 (separate layers, correction strength), ADR_002 (DynamicsProcessing band rendering), ADR_003 (Python reference + golden vectors), ADR_004 (log sweep measurement).
