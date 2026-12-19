---
updated: 2026-12-19
---
# Project Philosophy

## Guiding Principles
1. **Measurement before machine learning.** Getting the measurement right and applying limits sensibly beats any model. Use ML only where classic DSP can't do the job (for example compensating for unknown phone mics, or measuring while music plays).
2. **Correction is optional and separate from taste.** Room correction is a separate layer with adjustable strength. It never silently rewrites the user's EQ.
3. **Do no harm.** Never risk speakers or ears: limited boosts, automatic headroom, an always-on limiter, and never filling dips.
4. **Explain, don't just do.** Every correction comes with a plain-language reason ("boom at 63 Hz from the room's length"). Advanced plots exist for experts.
5. **One reference DSP implementation.** The Python reference defines correct results. The Android C++ core is tested against it.

## Priorities
Correctness of measurement and safety > ease for non-experts > depth of features for experts > visual polish > performance beyond "real-time and responsive".

## Accepted Tradeoffs
- v1 applies EQ through Android's band-based effect (true filters are approximated by sampling the combined curve onto many bands). In return it works system-wide without root or capture setup.
- Correction is limited to low frequencies by default (up to about 300 Hz), where EQ actually helps. Higher-frequency issues are reported, not corrected.
- Android only at first.

## Behavioral Posture
When unclear, pick the conservative, reversible option: smaller correction, more headroom, keep the user's settings. Record the question in `problem.md` → Open Questions.
