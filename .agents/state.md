# State: split PR #158 (`eugenethedev/subagents`) into a stack of reviewable PRs

Started 2026-12-01. History of the earlier goals (the subagents implementation and its readiness pass) is in this
file's git history before this rewrite and in `.agents/research/`.

## Settings
mode: single · branch: eugenethedev/subagents (source of truth; test cleanup lands here first) · reviews: on ·
programmers on `opus`

## Working style (user, final)
- Never push unless asked. Commits carry no attribution or trailer lines.
- No `.agents/` references in code, tests, samples, docs or build scripts.
- Don't trade a better design for our own test stability; tests get updated.
- The orchestrator edits product files only when the user explicitly asks.

## Decisions (final)
- Stacked PRs: each PR targets the previous PR's branch; the bottom one targets `master`. One commit per PR,
  structured by concern, not by the branch's history. Merge bottom-up with squash/rebase, restack with
  `git rebase --onto` / `--update-refs`.
- Size goal: under ~3k changed lines per PR; tests count half. No synthesized intermediate code ("fake" states that
  never existed): accept a bigger PR instead.
- PR #158 stays open as the source of truth; the user deletes it after the stack merges.
- `.agents/research/`, `.agents/state.md`, `.agents/prompt.md` and `docs/` go into no stacked PR. The orchestration
  tooling (`.agents/agents`, `.agents/skills`, `.claude/agents`) gets its own PR.
- The top of the stack is byte-identical to `eugenethedev/subagents` minus those excluded paths:
  `git diff eugenethedev/subagents <top> -- . ':!.agents/research' ':!.agents/state.md' ':!.agents/prompt.md' ':!docs'`
  is empty.
- Before slicing: parallel reviewers audit the branch's tests (keep / merge / remove / simplify), programmers apply the
  findings on `eugenethedev/subagents`, then the PR plan is updated and the user signs off.
- Scope stays protocol v1; the v2 items listed in the previous state stay out (separate v2 PR).

## Draft stack (before the test audit; to be re-sized after it)
1. Build: `buildSrc` → `build-logic`, KT-79514, schema checksums removal.
2. Samples restructure (packages, `registerSampleTask`, READMEs).
3. `internal` packages for existing classes + `checkInternalPackagesNotPublic` + `MaybeUndefined` move.
4. `Protocol` hooks and read-loop ordering.
5. v1 subagent models.
6. v1 client foundations (non-subagent client changes: `SessionEvent.Opened`, registry, early requests, close).
   Must precede the agent (agent implements `notify(SessionEvent)`). Cut points without synthesized code: TBD.
7. v1 agent subagents (one PR, ~4.7k raw).
8. v1 client subagents (likely one PR).
9. Cross-transport `SubagentsTest`.
10. Subagents sample.
+ orchestration tooling PR.

## Next
- Test audit running: reports `.agents/research/test-audit-*.md`.
- Then programmer slices for the accepted findings, then the re-sized PR plan for sign-off.

## Open questions (waiting on the user)
- None.
