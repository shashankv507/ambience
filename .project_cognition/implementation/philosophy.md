---
updated: 2026-12-19
---
# Implementation Philosophy

## How to Implement
- **Production quality, not an MVP.** (User direction, 2026-12-19: "I am not looking for initial version here. Plan it properly and implement the right things. Keep it modular for advanced features.") The Python package is a real library, not a throwaway prototype.
- **Modular, with extension points.** Each concern that will grow (measurement methods, smoothing, analysis steps, targets, fitting methods, EQ layers, renderers, file formats) is an interface (`Protocol`) plus a registry. Advanced features (FIR, capture engine, measuring with music, ML) are added as new implementations, not by rewriting.
- **Plain data at the boundaries.** Modules exchange immutable dataclasses (`FrequencyResponse`, `ImpulseResponse`, `FilterSpec`, `Finding`…) that serialize to versioned JSON. This mirrors the C++/Kotlin types later.
- One module per file, small focused files. Flag anything over about 300 lines.
- Approval: the user approved executing PLAN_001. Report at milestone boundaries and for any design choice that needs their input.

## Testing Approach
- Every module has unit tests. DSP is tested against **synthetic ground truth** (simulated speaker + room with known modes and delay).
- End-to-end pipeline tests: simulated measurement session → room profile → correction → combined chain, checked against the success criteria.
- The Python reference is the oracle: the C++ core (M1+) is tested against golden vectors exported from Python.
- Real-world check: compare against REW on a real recording.
- pytest, fast (< 15 s total). Run with `uv run pytest`.

## Documentation Approach
- Docstrings on public interfaces explain behaviour, units and invariants. Comments explain WHY.
- Feature docs via `/update-docs [feature]` once a feature is verified.

## Handling Deviations
If the plan changes or a gap is discovered:
1. Note it in `.project_cognition/log.md`
2. Create a new plan via `/new-plan` if the deviation is significant
3. Update `architecture.md` if the design changed
