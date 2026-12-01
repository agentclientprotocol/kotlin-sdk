# State: split PR #158 (`eugenethedev/subagents`) into a stack of reviewable PRs

Started 2026-12-01. History of the earlier goals (the subagents implementation and its readiness pass) is in this
file's git history before this rewrite and in `.agents/research/`.

## Settings
mode: single · branch: eugenethedev/subagents (source of truth; test cleanup lands here first) · reviews: on ·
programmers on `opus`

## Working style (user, final)
- Test-cleanup slices: commit each slice and push it to `origin/eugenethedev/subagents` (user, 2026-12-01).
  Otherwise never push unless asked. Commits carry no attribution or trailer lines.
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

- Test cleanup: apply `.agents/research/test-audit-consolidated.md` (5 audits reconciled). User calls: keep
  `ReplayWindowTest`; add a test for the grant restored when its `SubagentUpdate` send fails
  (`SubagentSessionWrapper` ~343-352); drop the `markClosing`-unanswered and `markOpened`-unclaimed guard assertions;
  don't remove master's tests (`ClientEarlySessionUpdatesTest` optional removals stay out).

- Stack shape (user, 2026-12-01): layering per `.agents/research/stack-layering.md`, with Option H — the v1
  runtime splits into an agent PR then a client PR. Allowed non-final content: one
  `import com.agentclientprotocol.common.notify` line in each of master's `client/ClientSessionHolder.kt` and
  `client/ClientSessionImpl.kt` in the agent PR. Branch prep for it: remove the 3 unused imports in
  `common/ClientSessionOperations.kt` (incl. `client.clientSubagentSession`) and move the 2 changed tests into
  client-layer files (report names them). No separate "client foundations" layer.

- Signed off (user, 2026-12-01): plan of `.agents/research/stack-layering.md` "Final plan at 8dc52e6", with
  `AgentSubagentsTest` in the agent PR and L9+L10 as one test-only PR: 11 PRs. Branches
  `eugenethedev/subagents-stack/NN-name`: 01-tooling, 02-build, 03-samples, 04-moves, 05-protocol, 06-models,
  07-v2-close, 08-agent, 09-client, 10-client-tests, 11-sample. Built in the worktree `../acp-kotlin-sdk-stack`, each
  layer `check`ed; ask the user before pushing or opening PRs.

## Done (test cleanup)
- S1 model+protocol tests — `b5d7e82` — −166 net, `check` green.
- S2 integration+samples tests — `2ee3083` — −496 net, `check` green. Sample runs computed once (X-S1; one broken run
  fails all 12 sample tests, revertible). Later slices must keep the covers S2 relied on (listed in S3/S4/S5 briefs).
- S3 agent tests — `d177467` — −368 net (96→73 tests), new grant-restore test (fails without the restore),
  `ReplayWindowTest` kept, `check` green.
- S4 client commonTest — `307531d` — −622 net (new `client/internal/ClientTestSupport.kt`), mutation-checked
  `2beda46`/`9395c5d`/`0fde14d`, CSRT 146 kept for S5, `check` green.
- S5A Option H prep — `c82ca99` — 3 unused imports dropped from `ClientSessionOperations.kt`; the `9f0220d`
  unknown-session test moved to new `ClientUnknownSessionRequestTest` (+ Stdio/WebSocket). The
  `ClientPermissionCancellationTest` test stays: it passes on master's client (`e1af69a` changed no behavior).
- S5B client jvmTest — `8dc52e6` — −804 net, new `RootOpening.kt`, `check` green. C390 merged away: it didn't catch
  the `537da3e` shape even before (mutation check), so no detection lost.
- Cleanup total `31de2ec..8dc52e6`: +2282 −4691 (−2.4k net), all pushed.

## Next
- Build the stack from source `3999a51` (product tree = `8dc52e6`): batch A 01–05, batch B 06–08, batch C 09–11 +
  top-identity check. Then ask the user to push and open the PRs.

## Open questions (waiting on the user)
- None.
