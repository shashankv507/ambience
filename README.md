# Ambience

Android-first equalizer with room measurement and automatic room correction.
Measure your speaker + room with a sweep, understand what the room is doing
(modes, nulls, decay), and optionally overlay a correction — with adjustable
strength — on top of your own EQ.

## Status
M0: Python reference DSP (`src/ambience_dsp`): done. M1: Android EQ app (`android/`): code complete, on-device testing next.

## Getting started (reference DSP)
```
uv sync --extra plot
uv run pytest
uv run python scripts/make_sweep.py out/sweep.wav          # play this through your speaker
uv run python scripts/simulate.py out/sweep.json out/sim   # or simulate recordings
uv run python scripts/analyze.py out/sweep.json out/sim/pos1.wav out/sim/pos2.wav --out out/report --plot
```

## Android app (`android/`)
Requires JDK 17 and the Android SDK (`ANDROID_HOME`).
```
cd android
./gradlew test                 # Kotlin unit + golden-parity tests
./gradlew :app:installDebug    # build and install on a USB-connected phone
```

Measuring a real room: `.project_cognition/docs/measurement-cli.md`.

## Project memory
Problem statement, research, architecture, plans and decisions live in
`.project_cognition/`. Start by reading `CLAUDE.md`.
