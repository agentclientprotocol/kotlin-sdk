# State: split PR #158 (`eugenethedev/subagents`) into a stack of reviewable PRs

Started 2026-12-01. History of the earlier goals (the subagents implementation and its readiness pass) is in this
file's git history before this rewrite and in `.agents/research/`.

## Settings
mode: single · branch: eugenethedev/subagents (source of truth; test cleanup lands here first) · reviews: on ·
programmers on `opus`

## Working style (user, final)
- Test-cleanup slices: commit each slice and push it to `origin/eugenethedev/subagents` (user, 2026-12-01).
  Otherwise never push unless asked. Commits carry no attribution or trailer lines.
- NEVER put a Claude Code session link or any attribution line in the user's PR descriptions, PR comments or
  commit messages (user, 2026-12-02).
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

## Done (stack)
- Stack built in `../acp-kotlin-sdk-stack` on `eb1cde4`, every layer `check`ed, top `11-sample` (`c1f5164`) tree ==
  `d41c266` minus the excluded paths. Pushed and opened (2026-12-02): #176 01-tooling ← master, #177 02-build,
  #178 03-samples, #179 04-moves, #180 05-protocol, #181 06-models, #182 07-v2-close, #183 08-agent, #184 09-client,
  #185 10-client-tests, #186 11-sample (each based on the previous). Bodies from `scratch/stack-pr-notes.md`.

## Next
- Review feedback on a stack PR: amend that layer's commit, restack above it (`git rebase --update-refs`), force-push;
  mirror the change into #158 so the identity holds.
- After each squash-merge: `git rebase --onto master <merged> <next>`, force-push the next branch.
- If `master` moves: merge it into #158 again and rebase the stack's bottom onto it.
- Optional cleanup when the user says: worktrees `../acp-kotlin-sdk-stack` and `../acp-kotlin-sdk-js-ice` (branch
  `js-ice`).
- Before #158 is ever merged: delete `.agents/prompt.md`, `.agents/state.md`, `.agents/research/`, keep `docs/` out.

## Current: PR #180 review (2026-12-04)
- Main checkout is on `eugenethedev/subagents-stack/05-protocol` (= origin, 152924f, rebased on master after
  #176–#179 merged). `.agents/research/` and `state.md` here are untracked copies from `eugenethedev/subagents`,
  listed in `.git/info/exclude` (new research files there need `git add -f` on `eugenethedev/subagents`); the
  tracked originals stay on `eugenethedev/subagents`. `../acp-kotlin-sdk-stack` is on `11-sample`, current with
  origin.
- Reviewer (slapoguzov) comments: (1) `ReadLoopOrderingTest` would pass with parallelism > 1 — add a deterministic
  test; (2) `require(additionalContext[ContinuationInterceptor] == null)` in `setRequestOutcomeHandlerRaw` /
  `setNotificationHandlerRaw`. Assessments: `.agents/research/pr180-review-parallelism-test.md`,
  `.agents/research/pr180-review-dispatcher-guard.md`.

- Assessments done. (1) holds: `:255` fails only 0–2% under `parallelism = 2`, the rest race; proposed a
  latch-blocked first handler + bounded negative wait (200 ms), 20/20 fail under mutation, 20/20 pass on the
  code. (2) doesn't hold as a `require`: `additionalContext` is public stable API, master honored dispatchers, KDoc
  already states the limit, no runtime passes a context, 2 tests pass a dispatcher on purpose. Optional KDoc
  sentence. Side finding: a `Job` in `additionalContext` detaches the body from cancellation (also on master).
- User approved (2026-12-04): add the two blocking tests + KDoc clauses; no `require`; push and reply in each
  comment's thread (replies, not new comments).
- Fix `f0d2eaa` squashed into 05 → `d6b3b74`; 06–11 restacked (`2259b86` top), mirrored into
  `eugenethedev/subagents` (`7b91b13`), identity holds, `check` green on top. Force-pushed 05–11, pushed
  subagents, replied in both threads (r4801921595, r4801921965). Done; waiting on the reviewer.

## Open questions (waiting on the user)
- None.
