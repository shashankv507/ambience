# New ADR

Create an Architecture Decision Record for a significant design choice.

## Steps

1. Count files in `.project_cognition/decisions/` to determine the next NNN.
2. Create `.project_cognition/decisions/ADR_NNN.md`:

```markdown
---
id: ADR_[NNN]
date: [today's date]
status: ACCEPTED
---

## Context
[What situation, constraint, or question prompted this decision — from $ARGUMENTS]

## Decision
[What was decided, precisely and unambiguously]

## Alternatives
- **[Option A]**: [why not chosen]
- **[Option B]**: [why not chosen]

## Rationale
[Why this decision over the alternatives]

## Consequences
- Positive: [what improves]
- Negative: [what this costs or constrains]
```

3. Add a row to the Key Decisions table in `.project_cognition/implementation/architecture.md`:
`| [decision summary] | [rationale one-liner] | ADR_[NNN] |`

## When to Use
Only for significant architectural or strategic choices — not every implementation decision. A decision warrants an ADR if it affects module boundaries, involves meaningful tradeoffs, or future developers would ask "why did we do it this way?"

## Arguments
$ARGUMENTS — title or brief description of the decision to record
