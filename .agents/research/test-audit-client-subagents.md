# Test audit: v1 client subagents (jvmTest)

Branch `eugenethedev/subagents` at `31de2ec`, compared with `master` (merge base `ed806e0`).

Files audited (verdicts owned here), all under `acp/src/jvmTest/kotlin/com/agentclientprotocol/client/`:
`ClientSubagentSessionsTest.kt` (S, 1192 lines), `ClientSubagentCloseTest.kt` (C, 1153),
`ScriptedAgentTransport.kt` (206), `SubagentTreeOperations.kt` (196).

Test ids below are `S<line>` / `C<line>`, the line of the `fun` declaration at `31de2ec`. Reasoned from the code
only: no Gradle run, as instructed.

## Summary

| Verdict  | Count | Lines saved (in my files) | Extra lines saved in sibling files |
|----------|-------|---------------------------|------------------------------------|
| KEEP     | 30    | 0                         | 0                                  |
| MERGE    | 11 merges, 18 tests in total | ~265 | 0                         |
| REMOVE   | 4     | ~97                       | 0                                  |
| SIMPLIFY | 8     | ~145                      | ~165 (needs the owners of ClientSessionOpenedTest, ClientEarlySession*Test, ClientPromptTurnTest) |
| **Total** |      | **~507 of 2747 (~18%)**   | **~165**                           |

Top savings:
1. MERGE C87 + C334 + C278 into one close-coverage test: ~65 lines.
2. SIMPLIFY shared subagent wire helpers (companions, `openLive`, reload assertion) between S and C: ~55 lines.
3. MERGE C390 into C153 (make `inNotify` swallow its cancellation): ~40 lines.
4. REMOVE C240 (covered by C153 `inFactory` and registry `removing a tree...`): ~37 lines.
5. SIMPLIFY one scripted-client harness for S and C: ~36 lines (~70 more if the four sibling files adopt it).

Not possible: a helper shared with `acp-integration-test`'s `SubagentTestSupport` (see H6).

Regression tests found from the `fix:` commits that touch my files, and where each one ends up:

| Fix commit | Regression test(s) here | After this audit |
|---|---|---|
| 7e3b69d (drop tree at response, cancelled close) | C588, C628, C682, C715 | all kept (C628 simplified) |
| 799b2b6 (close from one snapshot load) | C914 | kept, and also takes over C892 |
| 2beda46 (answer only pending perms on cancel) | S451 | removed: `ClientSubagentSessionTest` `cancel answers the pending permission requests and later ones reach the app while the subagent runs` was rewritten in the same commit and fails for the same reason |
| d33808b (live updates one at a time) | S1012 | kept |
| 9f0220d (-32002 for unclaimed id) | S847 | kept |
| a015588 (-32002 close is success) | C802, C820 | parameterised together |
| ca58895 (close own holder) | C783, C835, C844, C874, C892 | C783 goes into C756, C835 into C844, C892 is covered by C914; C874 kept |
| 9395c5d (own-consumer and held-cancel gaps) | S382, C432, C499 | S382 merged with S344; C432 and C499 parameterised |
| 537da3e (waiting perms, failed subagents) | S468, S502, S980, C334, C360 | all kept inside merges |
| b8c0171 (review gaps) | renamed to C334, C432 | inside merges |

---

## MERGE (most valuable first)

### M1. C87 + C334 + C278 -> one test: "close answers every subagent's permission requests, including subagents announced while it runs, and removes them all" (~65 lines saved)

- C87 `close answers the pending permission requests of every subagent level before its response` (87-110).
- C334 `a subagent announced after the close started has its permission requests answered before the response` (333-357).
- C278 `an announcement racing the close registers nothing that survives it` (277-331).

All three open a root with a child and a grandchild, start `session.close()`, act between the close request and its
response, and answer the close. The merged test keeps C87's body and adds:
- after `receiveRequest(CLOSE)`, announce `late` under root and `lateGrandchild` under child (from C334). Send a
  permission request for each, and assert `CANCELLED` and that it doesn't reach the app;
- after `closing.await()`, send an update to `late` and assert it is unconnected, then
  `assertReloadRegisters(root to child, child to grandchild, root to late, child to lateGrandchild)` (the
  `duringRequest` part of C278).

C278's other parts are covered elsewhere:
- announcements after the response go unconnected: C588 for updates sent after the response before `close()`
  resumes, plus S868 (an announcement for an unknown parent registers nothing);
- the cancelled in-notify opening: C153 `inNotify`.

Rule covered: "A close marks its root closing ... a child registered later sees the mark in its own update and has
its permissions closed." Registry `a subagent registered after the close started has its permission requests
answered cancelled` covers the same rule at unit level. Keep both, because only the wire test proves that
`Client.closeSession` marks the root before it sends.

### M2. C390 into C153: one "close stops unfinished subagent openings" test (~40 lines saved)

- C390 `a subagent's opening stopped by the close hands the updates it has not taken to the global handler`
  (389-429): the app's notify swallows the cancellation and returns normally. Asserts that the next queued item is
  never delivered and goes to the global handler.
- C153 `close fails the subagents that have not finished opening and hands their queues to the global handler`
  (152-237): its `inNotify` subagent already has exactly that shape. It is blocked in notify on a history update,
  with its marker and `announce(notSetUp)` queued behind it. Today it rethrows after `releaseNotify`.

Change: make `inNotify`'s catch return normally instead of `throw ce`. Its existing assertions then prove C390's
rule: `announce(notSetUp)` is handed on (line 222), and `OPENED !in inNotify events` holds after release (line 227),
so the opening took no further item. The rethrow path stays covered by C432, C499 and C278/M1's held notify, and at
unit level by registry `an opening whose notify fails after the close cancelled it leaves its holder to the close`.
Add a one-line comment at the catch.

### M3. C432 + C499 -> one parameterised test "a close started in another coroutine from a subagent's notify cancels that notify without waiting for it" (~24 lines saved)

- C432 (431-464): a close launched in the app's scope with the notify's context minus `Job`, while notify waits
  forever.
- C499 (498-529): a close started with `appScope.async` in a fresh context, which the notify awaits.

The setup, the agent's answer and the assertions (close returns `CloseSessionResponse`, notify sees
`CancellationException`, the tree is gone) are the same. Use a variant list of
`(String, suspend (CoroutineScope, ClientSession) -> Unit)` as in C467. Keep C432's
`getSession(root)` failure and C499's `after` unconnected assertion for every variant. Both 9395c5d regressions are
kept as variants.

### M4. C532 into C467 as a fourth variant (~20 lines saved)

C532 `a close that a subagent's own notify starts finishes` (531-551) is C467
`a close that a subagent's own notify waits for under a replaced job finishes` (466-496) with the variant "called
directly": `"directly" to { _, close -> close() }`. The assertions are the same: the response is returned, and the
root and child are unconnected afterwards. Rename the merged test to
`a close that a subagent's own notify starts finishes, also under a replaced job`.

### M5. S227 into S184 (~22 lines saved)

- S227 `a second subagent_update before the setup is applied as a patch and the factory runs once` (226-253): factory
  openings, two announcements before the answer; at each notify `subagents.single().title` is `first` then `second`,
  and the setup log has one entry.
- S184 `a subagent exists with its operations and announced values inside the parent's notify for its announcement`
  (183-222) already loops over `factoryOpenings` with `beforeAnswer = true` and records the values at the
  announcement's notify.

Merged: in every iteration, also send `announce(child, title = "second")` right after the announcement. Record the
title seen at each `SubagentUpdate` notify, and assert `[title, second]`, `log.count { "$root -> $child" } == 1` and
the final `subagents.single().title == "second"`. That is the rule that the consumer applies each patch before it
delivers the event that carries it. S256 keeps the same check for the live path with a suspended factory. Also move
the `childContext` field (S224, declared between two tests) into the test as a local.

### M6. S344 + S382 -> "a subagent's state before the root's answer is held back: promoted after a resume, new or fork, dropped after a load" (~22 lines saved)

- S344 `capabilities and state before the answer are dropped after a load and promoted otherwise` (343-379).
- S382 `an idle cancelled before the answer answers the requests pending at its arrival after a resume and not after
  a load` (381-412, regression 9395c5d).

Both loop over `allOpenings`, announce a state before the answer, and split their assertions on
`opening.replayRequested`. In the merged test:
1. Before the answer, send `announce(child, title, cancelGrant, Running)`, permission `cancelled-work`,
   `announce(child, idle(cancelled))` and permission `later`.
2. Answer, then send the live patch.
3. Assert S344's values at `Opened`, with the state now `Idle(Cancelled)` for the non-load openings and `null`
   after a load.
4. Assert S382's permission answers.
5. Assert the live patch applies.

This is the only wire-level coverage that each of the six openings passes the right `appliesHeldState`. The unit
tests in `ClientSubagentSessionTest` and `SubagentPendingPermissionsTest` drive `onParentOpened` or `onState`
directly.

### M7. C360 into S468, parameterised over the cancel signal (~21 lines saved)

- S468 `a permission request that waits for its subagent's setup is answered cancelled when the subagent reports
  idle cancelled` (467-499).
- C360 `close answers a permission request that waits for its subagent's setup` (359-387).

Both are 537da3e regressions of the rule "a permission request ... joins the cancel race when it arrives: the
handler takes the holder before it suspends". They share the same setup: a blocking root factory, `announce(child)`
and a permission request sent while the factory waits. They differ only in the signal (a live `idle(cancelled)` or
`session.close()`) and in the cleanup. Make S468 loop over `listOf("idle cancelled", "close")`. Both variants assert
`CANCELLED` before the factory is released and that `permissionRequests` stays empty afterwards. S502, which cancels
from the root's `Opened` before the answer, stays separate because its setup is different.

### M8. S980 into S946 (~20 lines saved)

- S946 `a subagent's notify that throws before its Opened fails it, and after its Opened fails nothing` (945-977).
- S980 `a subagent whose notify fails before its Opened stays listed but is closed` (979-1009, regression 537da3e).

Their `early` and `failed` subagents are built the same way: load, announce, a history update whose notify throws,
then the answer. After S946's `assertFalse(OPENED in early events)`, add S980's checks on `early`:
- a later patch with a title, a grant and a state is delivered to the root, but the subagent keeps title `announced`,
  state `null` and `canCancel == false`;
- `cancel()` throws `IllegalStateException`;
- the subagent stays in `session.subagents`.

### M9. C783 into C756 (~14 lines saved)

C783 `a retry after a failed close sends the close again and removes the tree` (782-799, regression ca58895) repeats
C756's setup: a failed close on a tree with subagents. Add to the end of C756 `after a failed close the tree stays
and keeps delivering, and its permission requests stay cancelled`: `closeSession(c, session)`, then updates to root,
child and grandchild are unconnected. C682 also closes again after a failed cancelled close, so the retry path is
covered twice after the merge.

### M10. C802 + C820 -> one parameterised test over the error code (~10 lines saved)

- C802 `a close answered with resource not found counts as a successful close` (801-817).
- C820 `a close answered with another error fails and leaves the session registered` (819-832).

C820 is the control case for C802, as "Test Placement and Design" asks: same setup, different error code. Write one
test over `RESOURCE_NOT_FOUND -> success, tree unconnected, reload registers` and
`INVALID_PARAMS -> AcpExpectedError, getSession same, updates delivered`. Both a015588 regressions are kept.

### M11. C835 into C844 (~7 lines saved)

C835 `a second close of a closed session returns an empty response without sending anything` (834-841) is the first
half of C844 `a second close after the id was opened again sends nothing and leaves the new session working`
(843-871). Both are ca58895 regressions. In C844, call `first.close()` and `assertNoRequest()` once right after
`closeSession(c, first)`, while the id is free, and again after the id is reopened. This keeps both `closeTarget`
branches: "gone and free" and "gone and owned by another holder".

---

## REMOVE

### R1. C240 `a grandchild whose setup runs while close runs gets no opening and leaves its id free` (239-275, ~37 lines)

Covered by C153's `inFactory` subagent. That is the same scenario one level up: an opened parent, a setup suspended
in `createSubagentOperations` while `close()` runs, a queued update and a request. C153 asserts the request fails with
`Session <id> closed`, the queued update is unconnected, the factory's late return is dropped from the sealed list,
a later update is unconnected, and a reload registers the id again. Registry
`removing a tree frees its ids and fails its unopened subagents and starts no opening afterwards` asserts that every
holder's list is sealed, child level included. C240 came from refactor 563865d and is not a regression test.

### R2. C892 `a close of a session whose opening failed throws and sends nothing` (891-911, ~21 lines)

C914 `a close while the failed opening's queue drains throws and sends nothing` (regression 799b2b6) ends with the
same scenario (lines 952-955): after the failed opening's cascade has finished, `close()` throws `Session root failed
to open and can't be closed` and sends nothing. C914 would fail for the same reason C892 was added in ca58895.

### R3. S320 `subagents grow in announcement order and an earlier read stays unchanged` (319-341, ~23 lines)

Covered by:
- `ClientSubagentSessionTest` `the root's subagents are the holder's list in announcement order and an earlier read
  stays unchanged`, which is the same contract on the holder that `ClientSession.subagents` reads;
- S184, which shows a subagent is listed inside the notify for its announcement;
- S132, which checks the order `[child, late]` across the answer;
- `SubagentsTest` `an announced child is in the parent's subagents inside the notify for its announcement`, which
  shows the per-notify snapshots growing (`announcements[1].children == [child, second]`).

### R4. S451 `a permission request that arrives after the client cancels a running subagent reaches the app` (450-465, ~16 lines)

This is a regression test of 2beda46. The same commit rewrote `ClientSubagentSessionTest`
`cancel answers the pending permission requests and later ones reach the app while the subagent runs` to assert
exactly this: a request after `cancel()` reaches the app and gets its answer. That unit test runs through
`holder.answerPermissionRequest`, the path the request handler calls, so it fails for the same reason.
`SubagentPendingPermissionsTest` `after cancel by the client later requests reach the app whatever the state` covers
it too.

---

## SIMPLIFY

### H1. One scripted-client harness (~36 lines in my files, ~70 more in sibling files)

These are the same Protocol, ScriptedAgentTransport, Client, runBlocking, Default and 60 s scaffold:
- S's `withClient` and `withUnconnectedRecorder` (1126-1154, 29 lines);
- C's `Connection` and `withConnection` (1031-1069, 39 lines);
- the copies in `ClientPromptTurnTest` (172-186), `ClientEarlySessionUpdatesTest` (521-541),
  `ClientSessionOpenedTest` (740-769) and `ClientEarlySessionRequestsTest` (246-262).

Move C's `Connection` with an `unconnected` recorder, plus one
`withScriptedConnection(options, onUnconnected, onDefault = true)`, into `ScriptedAgentTransport.kt` (~32 lines).
`ClientPromptTurnTest` needs the flag, because its body deliberately runs on runBlocking's single thread.

### H2. Shared subagent wire helpers for S and C (~55 lines)

The two files' companions and private helpers are near-identical:
- `text`, `announce` (S also has `cwd`), `cancelGrant` / `CANCEL_GRANT`, `permissionRequest`, `decode`,
  `loadResponse` and the counter (S 1156-1191, C 1114-1152);
- `openLive`, `awaitUnconnected` and `cancelledSessionId` (S 1087-1124, C 1071-1112);
- S's `assertRetryRegistersAgain` and C's `assertReloadRegisters` (C's vararg-edges version subsumes S's).

Put one copy, about 65 lines, in `SubagentTreeOperations.kt` or a new `SubagentWireSupport.kt`, built on H1's
connection. This removes ~120 lines. `ClientEarlySessionRequestsTest` can also drop its `permissionRequest`,
`decode` and `text`.

### H3. One `Opening` table (~93 lines across files, about 0 in my files alone)

S 80-129 (50 lines), `ClientEarlySessionRequestsTest` 59-101 (43) and `ClientSessionOpenedTest` 63-120 (55) each
define the same six openings (load or resume with operations, load or resume with a factory, new, fork). They differ
in the operations parameter (`SubagentWorld` or `RecordingOperations`) and in the flags (`replayRequested`,
`answeredId`, `factory`). One shared `Opening` in `ScriptedAgentTransport.kt` would take an operations provider
`(SessionId) -> ClientSessionOperations` and carry all three flags (~55 lines). Worth doing only if the owners of
those two files agree.

### H4. Replace `PlainOperations` with `RecordingOperations` (~20 lines)

`PlainOperations` (`SubagentTreeOperations.kt` 174-196) is used only by S564 and S693's "missing interface" case.
`RecordingOperations` (`ScriptedAgentTransport.kt` 45-105) also implements no mixin and records `events` with the
same `"Opened"` constant. Neither test sends a permission request to these operations, so `RecordingOperations`'
`error(...)` is never reached. In S693, read `events.value` after `awaitEvents(4)`.

### H5. S693: remove the dead branch (~5 lines)

In `a failed setup fails only that subagent and the parent keeps getting its updates` (737-744), both branches of
`expectedParentEvents` build the same list. Hoist the list, and keep only the non-"missing interface" extra
assertions in the `if`.

### H6. Not possible: a helper shared with `acp-integration-test` `SubagentTestSupport`

- `:acp-integration-test` depends on `:acp`, and its helpers live in `commonTest`, which no other module can
  consume. Sharing would need a new test-support module, a build-logic and layout change that costs more than the
  ~40 lines it could save.
- The two fixtures model different things. `ScriptedAgentTransport` scripts raw JSON-RPC frames to pin wire order.
  `SubagentTestSupport` drives a real `Agent` (`ScriptedAgentSupport`, `ScriptedRoot`).
- `TreeOperations.contextSession()` reads the `internal` `ClientSessionContextElement`, which the integration module
  can't see.

Saving: 0.

### H7. S868: drop the failed-parent half (~11 lines)

In `an announcement for an unknown or failed parent registers nothing` (867-887), lines 876-886 (a root factory
throws, then an announcement under the failed child and the grandchild's update are unconnected) repeat S693 lines
720-732: a failed subagent's `announce(grandchild)` and the grandchild's update are unconnected. Registry
`a failed subagent keeps its id while its root lives and its subtree fails with it` also asserts that nothing
registers under a failed subagent. Keep the unknown-parent half, and rename the test to
`an announcement for an unknown parent registers nothing`.

### H8. C628: drop the `inFactory` part (~18 lines, optional)

`a cancelled close that the agent answers while the client waits for the cancel's answer removes the tree` (627-679)
is a regression test of 7e3b69d. It must prove that both the detach and the settle run for a cancelled close:
- the detach is proven by root and child updates being unconnected and `getSession` failing;
- the settle is proven by `childSession.canCancel == false` and `cancel()` throwing, because only the settle marks a
  listed subagent closed.

The extra `inFactory` subagent (setup, its request failing `closed`, its queue handed on, the factory release and
the reload) checks a second settle effect that C153 already covers for a normal close. Dropping it keeps the
regression intact. Optional: it trims a slow, multi-deferred test.

---

## KEEP (only test of a contract or rule, or a regression test with no equivalent)

ClientSubagentSessionsTest:
- S132 `each stream gets its history then exactly one Opened then its live updates`: the only wire test of "each
  subagent gets its Opened marker exactly once" across all six openings, including subagents registered after the
  answer. It also checks the setup order through the parents' operations. It overlaps registry `a subagent registered
  before the answer gets its marker at the answer and one registered after gets it first` (unit) and `SubagentsTest`
  `session load with early delivery ...` and `... operations factory delivers the same sequence` (load only). The
  integration side could keep just one of its two load tests.
- S184: absorbs S227 (M5). It overlaps `SubagentsTest` `an announced child is in the parent's subagents inside the
  notify for its announcement`, a new-session smoke test. S184 is the full matrix of 6 openings × before or after the
  answer, plus the operations' identity, the inherited directories and the child's context. The integration test
  could drop its client-side assertions.
- S256 `a factory that suspends delays the parent's later updates and not other sessions'`: setup in stream order,
  other sessions not blocked, a patch applied at delivery on the live path.
- S344 + S382 (M6).
- S415 `a subagent's permission requests follow the wire order of its state, not the parent's delivery`: the only
  test of "`SubagentPendingPermissions` is fed in wire order from the sorting at arrival, not from the parent's
  consumer".
- S468 (with M7), S502 `... answered cancelled by a cancel in the root's Opened`: 537da3e regressions of the cancel
  race joined at arrival, before the root's answer.
- S532 `requests on a subagent reach its operations once its holder completes`: a subagent request waits for its
  holder before the root's answer, for all four request kinds, and runs in the child's context. It overlaps
  `SubagentsTest` `a child's permission and file requests reach its operations ...` (live only).
- S564 `a request that the subagent's operations don't override fails with their default error`: proves the request
  goes to the child's operations and not the root's (the root's would answer it successfully).
- S578 `a subagent's update and request right after its announcement reach it while the parent's notify is blocked`:
  registration at arrival before anything suspends, and no speculative path (nothing unconnected).
- S624 `a failed opening delivers no Opened to its subagents and their ids register again on a retry`: the wire
  version of registry `a failed root's tree leaves the session map ...`, for six openings.
- S656 `an opening that fails while it delivers its Opened fails every subagent below`: "a subagent's opening
  completes its holder only after its parent's holder has completed".
- S693 `a failed setup fails only that subagent ...` (with H4, H5): the throws, cancels and missing-interface
  variants, the failed id staying taken, and later patches not setting it up again. It overlaps `SubagentsTest`
  `a child whose setup fails on the client ...`, which could stay as the cross-module smoke test.
- S760 `a malformed announcement reaches the parent as a plain update and registers nothing`: seven id-conflict
  kinds on the wire. Registry `an announcement whose id another holder owns ...` covers three of them at unit level.
- S810 `an announcement rejected for a speculative holder stays rejected when that holder is reaped before
  delivery`: the only test that the consumer acts on the tag without reading the map again. The registry version
  delivers before the reap.
- S847 `a request for an unknown id during an opening leaves the id free for a later announcement`: a 9f0220d
  regression, and the only test of the "would block a later subagent" half of the `awaitSession` rule.
- S868 (with H7): an announcement under an unknown parent.
- S890 `an unrelated opening that ends does not fail a subagent waiting for its operations`: the end of the last
  call removes only speculative roots.
- S918 `a subagent's mode and config updates reach its notify and leave the root's state alone`: the only test of
  this routing.
- S946 (with M8).
- S1012 `a session's live updates reach notify one at a time`: a d33808b regression and the only test of
  `liveDelivery` for a root and a subagent.
- S1057 `a subagent's updates keep their order across the switch to synchronous delivery`: the subagent version of
  `ClientSessionOpenedTest` `updates that miss the closed queue wait for the updates queued after the marker`.

ClientSubagentCloseTest:
- C87 (with M1).
- C113 `after a successful close the tree is unconnected and the closed subagents keep their values`: "a listed
  subagent is marked closed when its root's tree is removed, even if it had opened. It stays in its parent's
  subagents", plus no `session/cancel` and requests failing. It overlaps `SubagentsTest`
  `closing the root answers a pending child permission request cancelled and ends the child`, whose client-side
  closed-value checks (canCancel, cancel throws, title, list kept, reload) duplicate C113. The integration side could
  keep only the agent-side effects.
- C153 (with M2): four unfinished-opening states at close. It is the wire version of registry `removing a tree ...`.
- C432 + C499 (M3), C467 + C532 (M4).
- C554 `two roots that close each other from their subagents' notify under NonCancellable both finish`: the only
  test against a cross-tree deadlock (de68045).
- C588 `an update that arrives after the close response reaches no session of the tree, even before close returns`:
  a 7e3b69d regression, detach in the response hook.
- C628 (with H8), C682 `a cancelled close that the agent answers with an error ...`, C715 `... keeps its response
  while the close's drain suspends`: 7e3b69d regressions.
- C756 (with M9): a failed close leaves the root closing, and the subagents' permissions stay cancelled. It is the
  subagent version of `ClientPermissionCancellationTest` `close answers a pending permission request even if the
  close fails` and `a closed session stays cancelled when a prompt starts after the close`.
- C802 + C820 (M10), C844 + C835 (M11).
- C874 `two closes in flight both send and the second removal leaves the id free`: a ca58895 regression.
- C914 `a close while the failed opening's queue drains throws and sends nothing`: a 799b2b6 regression. It now
  also covers C892.
- C960 `close removes the elicitation entries of the subagents' ids`: the only test of
  `removeBySessions(detached.removedIds)` for subagent ids. `ElicitationSessionMapTest` tests only the map.
- C987 `the connection ending while a subagent's operations are created cancels the setup without failing it`: the
  only test of the connection-end path, both from the parent's consumer and from a subagent's opening.

Helpers: `ScriptedAgentTransport.kt` and `SubagentTreeOperations.kt` stay, absorbing H1 and H2 and losing
`PlainOperations` (H4). Every public member is used by at least two test files.

## Overlaps flagged for other auditors (their side decides)

- `SubagentsTest` `an announced child is in the parent's subagents inside the notify for its announcement` is a
  subset of S184 plus R3's coverage. Keep it only as a cross-module smoke test.
- `SubagentsTest` `session load with early delivery ...` and `session load with an operations factory delivers the
  same sequence` duplicate each other on the client side, and S132 covers both. One is enough on the integration
  side.
- `SubagentsTest` `closing the root answers a pending child permission request cancelled and ends the child`: its
  client-side closed-value block duplicates C113.
- `SubagentsTest` `a child whose setup fails on the client leaves the parent's stream working and its requests fail`
  duplicates S693's missing-interface case.
- Registry tests `a subagent registered after the close started ...`, `removing a tree ...` and `a subagent whose
  opening finished counts as opened and closed after the removal` pair with C87/M1, C153 and C113: unit and wire
  versions of one rule. Keep both sides, because the wire tests prove that `Client` calls the registry at the right
  point.
- `ClientSubagentSessionTest` `cancel answers the pending permission requests and later ones reach the app while the
  subagent runs` becomes the only regression test for 2beda46 (R4). Its owner must keep it.
- `ClientEarlySessionRequestsTest` `a request waiting for a load or resume is answered cancelled by a cancel or close
  during the opening` is the root version of S468/M7. It is not a duplicate.
- H1 and H3 change `ClientPromptTurnTest`, `ClientEarlySessionUpdatesTest`, `ClientEarlySessionRequestsTest` and
  `ClientSessionOpenedTest`, which belong to other auditors.

## Not verified

No test was run. The line estimates come from the line ranges at `31de2ec`. M2 changes an existing test's behavior
(`inNotify` swallows its cancellation instead of rethrowing). Run it to confirm that the opening still takes no item
on that path, as registry `a subagent opening that the failure cascade stops takes no item once its notify returns`
shows for the failure cascade.
