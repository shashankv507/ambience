# Ambience

## Start of Session
Load context by concern:
- **Understanding the problem** → read `.project_cognition/problem_statement/`
- **Planning or implementing** → read `.project_cognition/implementation/`
- **Both** → read both folders
- **Recent direction** → read `.project_cognition/log.md` (last 2–3 entries)

## How We Work
- Gather constraints before suggesting solutions. Never jump to implementation.
- State approach + get approval before writing any code.
- Production quality, modular design with extension points (user direction 2026-12-19) — not MVP/PoC.
- Write one module / file at a time. Report and confirm after each unit.
- Small files only. Flag anything that would grow large before creating it.

## Session Discipline
- Use TodoWrite to track tasks for this session.
- After meaningful design changes: update `implementation/architecture.md`.
- After significant architectural choices: run `/new-adr [title]`.
- When scope, approach, or constraints shift significantly: run `/new-plan`.
- Append a brief note to `log.md` at the end of any meaningful session.
- For completed features: run `/update-docs [feature]`.

## Cognition Folders
- Problem + philosophy + research → `.project_cognition/problem_statement/`
- Architecture + philosophy + plans → `.project_cognition/implementation/`
- Decision records → `.project_cognition/decisions/`
- Feature docs → `.project_cognition/docs/`
- Session notes → `.project_cognition/log.md`

## Project-Specific Rules
- The Python reference (`src/ambience_dsp`) is the source of truth for DSP behaviour; the Android C++ core must match it via golden-vector tests.
- Safety invariants are non-negotiable: never boost dips, cap total boost, auto-headroom, limiter always on.
- Run tests with `uv run pytest`.
