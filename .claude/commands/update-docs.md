# Update Docs

Write or update documentation for a completed or recently changed feature or module.

## Read First
- `.project_cognition/implementation/architecture.md` (the module's role and boundaries)
- The relevant source files for the feature being documented

## Steps

1. Target file: `.project_cognition/docs/[feature-name].md` (use kebab-case)

2. Write or update:

```markdown
# [Feature / Module Name]

## What It Does
[Behavior and purpose — from the user's perspective]

## How to Use
[Inputs, outputs, examples — concrete and practical]

## Important Constraints
[Edge cases, limits, or behaviors that would surprise a reader]

## Related Decisions
[Links to ADRs if design choices were non-obvious]
```

3. If `docs/index.md` exists, add or update an entry for this doc.
   If this is the second or later doc and no index exists, create one.

## Documentation Rules
- Explain behavior and usage, not code internals.
- Do not restate what well-named identifiers already say.
- Write for someone who needs to use the feature, not someone who wrote it.

## Arguments
$ARGUMENTS — feature or module name to document
