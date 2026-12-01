# State: v1 subagents PR (#158, `eugenethedev/subagents` → `master`): readiness pass

Flushed 2026-12-01. The full history of earlier goals and decisions is in this file's git history (before
`9277b59`) and in `.agents/research/`.

## Settings
mode: single · branch: eugenethedev/subagents · reviews: on (opt-in per milestone or on request) · programmers on `opus`

## Working style (user, final)
- Discuss items one at a time. Slices stay uncommitted for the user's review unless the user says otherwise.
- Never push unless asked. Commits carry no attribution or trailer lines.
- No `.agents/` references in code, tests, samples, docs or build scripts.
- Don't trade a better design for our own test stability; tests get updated.
- The orchestrator edits product files only when the user explicitly asks (small in-place edits).

## Decisions (final)
- Scope: protocol v1. v2 runtime changes go to a separate v2 PR (v2 close items, v2 `onClosed` lambda, the v2
  close bugs, the v2 agent `_activePrompt`/`_turn` fold).
- `docs/superpowers/specs/2026-11-07-v1-subagents-architecture.md` is NOT merged in this PR (the user may use it
  later). It was brought up to date in `78c59ec` and is stale again for the close detach/settle and the
  owner-reference refactoring; the user didn't ask to update it.
- The release note lives in the PR description only.
- Owner references (AGENTS.md "Architecture and Dependency Direction"): within one runtime a component reaches its
  owner by direct reference and calls its `internal` members; lambdas only for strategies, callbacks, and lower
  layers' dependencies on a runtime.
- Close: the `session/close` response hook detaches the tree on the read loop; the caller settles it under
  `NonCancellable` (also after a cancelled call whose answer arrived in the grace wait); `-32002` detaches when the
  caller resumes. `Protocol.sendRequestRaw`: whoever removes the pending entry owns the response, so a hook has
  finished before the call returns or throws.
- Kotlin/JS: `kotlin.incremental.js.ir=false` works around KT-79514 (fixed in Kotlin 2.3.0; remove after upgrading).

## Done (this readiness pass, 2026-12-01, all pushed)
- `7be521e` KT-79514 workaround; `36b1410` `failSubagentTree` KDoc.
- `7e3b69d` close detach/settle + `Protocol` hook-ownership fix (deferred items 1 and 2; reviewed:
  `.agents/research/review-close-hook.md`, 0 blockers, all findings fixed).
- `82747f8` owner-reference refactoring (holders take `registry`; `client.closeSession`; AGENTS.md rule).
- `2291870` stop check moved into `failTree`, `stopOpening` inlined (deferred item 4). Item 3 (review of
  `0fde14d`/`9c09d43`/`a4d18cc`) skipped by the user: code rewritten since, covered by later reviews.
- `8763c7f` `V1ClientCapabilities.toV2()` rejects `subagents` (bug introduced on this branch by `bb9361b`).
- `9a9624a` test: two concurrent `session/cancel`s on one turn. `9277b59` test: failed-load child sends that pass the
  replay window are bounded by `assertSendFailsPromptly` (5 s).
- Issues filed (label `bug`, assignee EugeneTheDev): #169, #170, #171, #172, #173 (older out-of-scope bugs; drafts in
  `.agents/research/issue-drafts.md`), #175 (v2 `newSession`/`forkSession` silently replace an open session).

## Next
Nothing is running. Every review finding and deferred item is addressed. Remaining candidates, none started:
- Optional, in PR (user didn't pick them): comment at `Agent.kt` ~424/436 on why `removeRoot` precedes
  `replayWindow.close()`; `ClientSubagentSession` could take `protocol` from `holder.registry`.
- Could be filed (user didn't ask): v2 `ClientSession.close()` has both v1 close bugs (cancelled close skips cleanup,
  late update after the response); `-32002` errors carry no `data.sessionId` (spec requirement unverified; needs a
  researcher first).
- Known, documented limits: a root's own updates during `session/load` aren't counted in the replay window;
  `SubagentsSampleTest` last-message flake (~0.01% under load; user chose not to file); `session/fork` copying a
  child's history is ambiguous upstream.
- Follow-up slice, user decides: Kotlin 2.3 upgrade (then drop the KT-79514 property).

Finish steps:
- Remove the worktree `../acp-kotlin-sdk-js-ice` and branch `js-ice` when the user says.
- Remind the user: delete `.agents/prompt.md` (if present), `.agents/state.md` and `.agents/research/` before the PR
  merges, and keep the spec out of the merge. Put the same reminder in the PR description.

## Open questions (waiting on the user)
- None blocking. The candidates under "Next" wait for the user's pick.
