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

## Done: PR #180 review
- #180, #181, #182 merged (master `bf8c2d6`). Open: #183 08-agent (on master) ← #184 09-client ← #185 10-client-tests
  ← #186 11-sample. Origin tips: 08 `ad91a98`, 09 `9956384`, 10 `fa13575`, 11 `6d16ee7`; 11's tree == subagents
  minus excluded paths. Local stack branches 09–11 in `../acp-kotlin-sdk-stack` are stale (pre-rebase); origin wins.
  `../acp-kotlin-sdk-2` has 08-agent checked out.

## Done: rename `SessionEvent.Opened` → `SessionEvent.Setup` (2026-12-08)
- Research: `.agents/research/opening-marker-terminology.md` (spec "Session Setup" page, v2 "setup response";
  spec never says "open"; Rust `SessionSetup` is a v2 return value, not a stream marker).
- Decisions (user, 2026-12-08): name `Setup` (noun, pairs with `Update`). Rename related code and comments: names
  that denote the marker (`markOpened`, `showOpened`, `opened` flags, `ClientSessionOpenedTest`, "`Opened` marker"
  in KDoc/AGENTS.md/README/samples). Keep the "opening call"/"opening" wording for the client's call (that one is the
  user's action). `docs/` stays untouched (excluded from the stack).
- Plan (user): rename in the final state, carry each layer's share into 08–11 so each layer compiles and `check`s,
  restack, force-push 08–11; mirror as one commit onto `eugenethedev/subagents`, identity holds, push it.
- Done: layers amended (08 `4a16ee9`, 09 `13c5a64`, 10 `912502b`, 11 `d1a6ac6`), each `check` green, force-pushed;
  subagents `ecc2308` (`check` green, identity holds), pushed. Also renamed: `SubagentPendingPermissions.onOpened` →
  `onSetup` (merged code, carried in 09), sample/README output "Session opened" → "Session set up". PR bodies of
  #183–#186: titles and bodies updated (no `Opened` left).

## Current: client-local forget (review #184 r4842569203, 2026-12-10)
- Comment (slapoguzov): a second load/resume of an open id fails before the request, so `close()` is the only way
  to free the id; no `session.close` or a failed close locks it until the connection ends.
- Research: `.agents/research/client-forget-session-spec.md` (spec silent on forgetting; locking is SDK policy;
  v1 ties permission `cancelled` to `session/cancel` but doesn't forbid it; elicitation `cancel`; `-32800` closest
  for fs/terminal; Rust has no forget), `.agents/research/client-forget-session-impl.md` (master's second load
  misrouted to the old object, so no pass-through; forget reuses `detachSessionTree`/`settleSessionTree` and the
  elicitation cleanup; v2 has no gap).
- Decisions (user, 2026-12-10):
  - API `ClientSession.forget()`: acts on its own holder; sends nothing; removes the root and its subagent tree.
  - Forget answers the tree's pending/later permission requests `cancelled` and cancels its running
    fs/terminal/elicitation handlers (elicitation answers action `cancel`, fs/terminal `-32800`). The handler
    cancellation applies to `close()` as well.
  - After forget, the forgotten object's sending methods (prompt, cancel, setMode, setModel, setConfigOption,
    close) throw `IllegalStateException`.
  - Reproduce the suspected hang first (close succeeds while the root's opening is finishing, the opening then
    fails, waiting requests hang): failing test, fix in its own slice if it reproduces.
- Proposed, awaiting sign-off: forget sends no `session/cancel` (KDoc: call `cancel()` first); allowed on open
  roots incl. closing/failed-close; no-op on failed/closed; throws while opening.
- Landing: code in 09-client, tests in 10-client-tests, restack 11; each layer `check`ed; mirror onto subagents.
- User (2026-12-10): implement on `eugenethedev/subagents` first, DO NOT COMMIT; the user reviews the working-tree
  diff, then we commit and port to the stack. Proposed defaults above stand unless the user objects in review.
  Order: programmer A reproduces the hang (+ fix if real), then programmer B does handler cancellation + forget.
- A done (uncommitted): hang reproduced (`ClientEarlySessionRequestsTest`, timed out before the fix) and fixed:
  registry `closedOpenings` + `withoutClosedTree`, `endOpeningCall` fails the closed root with `FailedAfterClose`
  (waiting requests get "Failed to create session"), `closeTarget` treats it as CLOSED; AGENTS.md + close KDoc.
  `check` green. Follow-up (not fixed): opening fails first, then a close's success detaches during `failRootTree`
  → a later `close()` throws although the agent confirmed the close.
- B done (uncommitted, `check` green, 428 jvm tests): `ClientSession.forget()` (suspend), new
  `client/internal/PendingHandlers.kt`, `CloseTarget.FORGOTTEN`, holder-local forgotten mark, new
  `ClientSessionForgetTest` (10), `acp.api` +1 line. Close start now ends running AND later fs/terminal/elicitation
  requests (-32800 / cancel) until detach, then -32002; 3 existing tests' expectations changed (failed-close tree no
  longer serves fs reads). Waiting for the user's review.
- Follow-ups (not done): accepted URL elicitation answered after detach keeps its id → later `elicitation/complete`
  may reach a reopened session (pre-existing); `settleSessionTree` says "closed" for forgotten subagents.
- Pending fixes (user review, 2026-12-10; apply after the discussion, uncommitted):
  1. Composition refactor: delete `PendingHandlers`; the holder owns `ended: CompletableDeferred<Unit>` (protected),
     `answerUnlessEnded()` and `end()` (replaces `endPendingRequests()`); `Root/SubagentPendingPermissions(ended)`
     take it by constructor; drop `PendingPermissions.close()` and the `CLOSED` sentinel and its special cases;
     `answerUnlessCancelled` races `listOf(ended, signal.value)`. `answerUnlessCompleted(signals: List<Deferred<Unit>>,
     signalledAnswer, answer)` (explicit list, not vararg) moves to its own `client/internal/AnswerUnlessCompleted.kt`
     (precedent `CallApp.kt`).
  2. Keep the name `withoutCall` (it removes the call from the state). Rewrite only its KDoc: it runs when an opening
     call ends (`endOpeningCall`); it removes the call from `openingCalls`, marks the root that the call claimed `Open`
     on success or `Failed` on failure, and, when the last call ends, removes the speculative roots that no call
     claimed. `closedOpenings` only keeps the call→root link for a root that a close detached mid-opening.
  3. Allow forget during the opening, like close: from `Answered` on (from the app's `notify` on `Setup`), and
     throw before the answer (`Speculative`/`Claimed`), as `markClosing` does. Forget follows close's path:
     `closeTarget` check → `markForgotten()` → `markClosing()` → `detachClosedSession()` → `settleSessionTree()`;
     `forgetSessionTree` goes away. Tests: forget during the opening, then the opening succeeds / fails
     (`FailedAfterClose`, waiters answered, queue drained).
  4. Replace `closedOpenings` with `openingCalls: PersistentMap<OpeningCall, RootSessionHolder?>`: the value is the
     root the call claimed, written in the claim's update. `claimedBy(call)` becomes `openingCalls[call]` (no scan);
     the link survives the detach. `withoutCall` decides from that entry: root still owns its id → `Open`/`Failed`
     as today; root gone (closed/forgotten) and the call failed → fail the holder alone (`FailedAfterClose`).
     `closedOpenings` and `withoutClosedTree` go away; `detachSessionTree` uses plain `withoutTree`.
  5. Rename `markClosing` → `markEnding` (and the `closing` flag in `RootState.Answered/Open` → `ending`,
     `isClosing` → `isEnding`). KDoc: runs at the start of both a `session/close` and a client-only forget; it ends the
     tree's current and later pending requests, and a subagent registered after it ends its own. On the client the
     two differ only in when the tree leaves the map (forget at once; close on a success or `-32002`, never on a
     failed close) and in that a forgotten object's sending methods throw. Update AGENTS.md wording that says
     "marks its root closing". Also rename `closeTarget`/`CloseTarget` → `endTarget`/`EndTarget` (forget uses it too).
  6. Remove `ClientSessionHolder.isFailed`; its one call site (`SubagentSessionHolder.kt:178`) becomes
     `parent.failure != null`.
  7. (Pre-existing, found in A) The detach must decide in its own CAS: `detachSessionTree` leaves a root that is
     `Failed` in the map (its `failRootTree` cascade removes it after the drains) and reports whether it removed the
     root. Today a close's success hook / `-32002` path removes a `Failed` root mid-drain (updates then skip the
     queue; a later `close()` throws although the agent confirmed). Fix 3 makes forget reachable to it too. Close
     still returns the agent's answer; a later `close()` on that holder throws "failed to open". Regression test.
  8. `markForgotten()` becomes `compareAndSet(false, true)` returning whether it won; `forgetSession` returns if it
     lost, so the mark is the forget's deciding write and a second `forget()` is an explicit no-op. Keep the order
     mark → detach (documented in `endTarget` KDoc). No new AGENTS.md exception; fix AGENTS.md's "decides from one
     snapshot load" claim for `close()` (it also reads the forgotten mark and `failure` when the root is gone).
- Defaults taken without a user answer (2026-12-11): keep the 3 changed test expectations from B (a failed close no
  longer serves fs/terminal/elicitation); the B follow-ups (URL elicitation id after detach, "Session X closed" for
  forgotten subagents) stay out.
- Plan (2026-12-11), single mode, nothing committed, programmers on `opus`:
  - Slice C: fixes 1 and 6 (pending-requests composition, `isFailed` removal).
  - C done (uncommitted, `check` green): `PendingHandlers` deleted, holder `ended`/`answerUnlessEnded`/`end()`,
    `AnswerUnlessCompleted.kt` (list), `CLOSED` gone, `isFailed` gone. Also v2 `ClientSession` now passes its own
    `closeStarted` deferred to `RootPendingPermissions` (it used `close()`); no API change.
  - Slice D: fixes 2, 3, 4, 5, 7, 8 (registry + Client + AGENTS.md + KDoc + tests), on top of C.
  - D done (uncommitted, `check` green, `withoutCall` layout kept): `openingCalls` map, `closedOpenings`/
    `withoutClosedTree`/`forgetSessionTree` gone, renames done, detach returns `DetachedTree?` and skips a `Failed`
    root (regression test failed on old code: order `[queued-1, late, queued-2]`), `markForgotten` CAS. Deviations
    for user review: `call` dropped from `RootState.Claimed`/`Answered` (Claimed now a `data object`); `endTarget`
    for a gone root checks a real failure before the forgotten mark; "throws before the answer" unreachable from
    public API, so untested. Waiting for the user's diff review.
  - Then `./gradlew check`; the user reviews the working-tree diff; then commit and port to 09/10/11.
- DO NOT reformat `SessionsStorage.withoutCall`: the user hand-formatted it for readability. Keep its layout when
  applying the fixes above (KDoc changes only, plus what fix 4 requires inside it, in the same style).
- Committed and pushed (user, 2026-12-11): `3d7b306` on `eugenethedev/subagents`.
- Port (user, 2026-12-11): 09 rebased onto master (drops the merged 08 commit, force-push OK); the fix lands as a
  SEPARATE commit on 09 (#184 has a reviewer; no amend). Split by layer: 09 gets code, AGENTS.md, acp.api,
  commonTest, `ScriptedAgentTransport`; 10 gets a separate commit with the jvm tests + `ClientSessionForgetTest`.
  10 and 11 rebased onto the new 09, each layer `check`ed, force-push 09–11, identity with `3d7b306`.
  - 09: `ada432c` (rebased, tree == `13c5a64`) + `93ad091` (fix), `check` green.
  - 10: `d4f63ad` (rebased) + `fc7b731` (tests); 11: `75ad09a`; 11's tree == `3d7b306` minus excluded paths.
    `check` green on 09, 10, 11. Force-pushed 2026-12-11: #184 `ada432c,93ad091`, #185 `d4f63ad,fc7b731`,
    #186 `75ad09a`, all MERGEABLE.
- Next: optional reviewer run on `3d7b306` (reviews on); PR bodies of #184/#185 don't mention forget yet; reply to
  r4842569203 only if the user asks.
