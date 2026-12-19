# New Plan

Create a new versioned implementation plan when scope, constraints, or approach has shifted significantly.

## Read First
- `.project_cognition/problem_statement/problem.md` (note current version)
- `.project_cognition/implementation/plans/` (find the ACTIVE plan)
- `.project_cognition/implementation/architecture.md` (current state)

## Steps

1. Open the current ACTIVE plan and change `status:` to `SUPERSEDED`.
2. Determine next NNN (current highest + 1).
3. Create `.project_cognition/implementation/plans/plan_NNN.md`:

```markdown
---
id: PLAN_[NNN]
created: [today's date]
status: ACTIVE
based_on: problem_statement v[current version]
supersedes: PLAN_[previous NNN]
---
# Plan [NNN]: [Brief descriptive title]

## Objective
[What this plan achieves]

## What Changed
[Why the previous plan was superseded]

## Approach
[High-level strategy]

## Phases
1. [Phase 1 — goal]
2. [Phase 2 — goal]

## Assumptions
[What this plan relies on being true]

## Risks
[What could derail this plan]

## Out of Scope
[Explicitly excluded]
```

4. Update `architecture.md` frontmatter: `active_plan: plan_NNN`.
5. If problem statement changed: update `problem_statement/problem.md` and increment version.
6. Append a note to `log.md` explaining why a new plan was created.

## Arguments
$ARGUMENTS — brief description of what changed to require a new plan
