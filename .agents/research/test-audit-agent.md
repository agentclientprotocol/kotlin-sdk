# Test audit: v1 agent subagents tests

Branch `eugenethedev/subagents` at `31de2ec`, against `master` (merge base `ed806e0`). This audit reasons from the code
only. No Gradle task ran, as the brief asked.

Files covered:

- `acp/src/jvmTest/kotlin/com/agentclientprotocol/agent/AgentSubagentsTest.kt` (2975 lines, 96 tests). Line numbers
  below refer to this file unless another file is named.
- `acp/src/jvmTest/kotlin/com/agentclientprotocol/agent/AgentTest.kt` (+67: 1 test and 1 helper)
- `acp/src/jvmTest/kotlin/com/agentclientprotocol/agent/TestTransport.kt` (+7)
- `acp/src/commonTest/kotlin/com/agentclientprotocol/agent/internal/ReplayWindowTest.kt` (77 lines, 4 tests)

## Summary

| Verdict  | Items                                    | Tests before -> after | Lines saved (est.) |
|----------|------------------------------------------|-----------------------|--------------------|
| REMOVE   | 3 items                                  | 7 -> 0                | ~130               |
| MERGE    | 18 groups                                | 39 -> 18              | ~265               |
| SIMPLIFY | 5 helper changes                         | n/a                   | ~120               |
| KEEP     | 54 subagent tests, AgentTest test, TestTransport hook | 56 -> 56   | 0                  |
| **Total**|                                          | **101 -> 73 tests**   | **~515 of ~3,126 (about 16%)** |

The estimates are ±20%. Some SIMPLIFY savings overlap with MERGE savings. S1 is counted after M2 and M3 are applied.

### Regression tests

These tests were added by `fix:` commits. Each one stays, either kept as it is or kept as a case of a parameterised
test:

- `66f5cd9` added:
  - NES accessor;
  - child request session ids;
  - factory cancellation after the announcement;
  - grant still being sent;
  - held cancel without a grant, and with a revoked grant;
  - replaying factory not held;
  - connection end at every depth;
  - load response can't be built;
  - grant once the load response is queued.
- `4251026` added the six re-open tests.
- `b8c0171` added: id free while the old root is cleaned up.
- `29e3516` added:
  - session opened with a subagent's id;
  - re-open while the old close runs.
- `0da96b6` added:
  - close of a child id;
  - close of an unknown or closed id.
- `cee1b06` and `deed1e4` added the four replay-window ordering tests.

### Cross-file overlap

Other auditors own these files. I checked them against mine:

- `acp-integration-test/.../SubagentsTest.kt` overlaps in a few places, and in each one my unit test is the superset:
  - feed end: the integration test covers 2 states, the unit tables 7 with and without failure;
  - held cancel: the integration test checks one cancel, the unit test two, plus their context;
  - child requests: the integration test covers 2 request types, the unit test 9;
  - capability gating: the integration test covers 2 update kinds, the unit test 4.

  So nothing in my files goes because of it, apart from two small tests that it also covers, merged here anyway: the
  null accessor without the capability (`SubagentsTest.kt:117`) and the grandchild on the child's stream
  (`SubagentsTest.kt:291`). The integration auditor may want to drop
  `a feed that ends while running reports unknown and one that ends after idle reports nothing`
  (`SubagentsTest.kt:539`), which my feed-end tables already cover.
- `ReadLoopOrderingTest.kt` tests protocol-level hooks only. It does not overlap with my files.
- The samples' tests (`SubagentsSampleTest`, `DelegatedWorkTest`, `AwaitSettledTest`) test sample behavior. None of
  them replaces an SDK unit test.

---

## REMOVE

### R1. ReplayWindowTest.kt, all 4 tests (save ~77 lines, the whole file)

`ReplayWindow` is an internal class. It was extracted in the refactor `2b19108`, not a fix. Each of its tests
duplicates an end-to-end test in `AgentSubagentsTest` that checks the observable load ordering:

| ReplayWindowTest | Already covered by (AgentSubagentsTest) |
|---|---|
| `a send in an open window is history and the response waits for it` (17-32) | `a child's own update whose send starts in the replay window precedes the load response, however late the transport takes it` (2104) and the grant variant (2085) |
| `a send started while the window is closing waits for it to close and is live` (34-46) | `updates whose send starts while the load is being answered follow the response and are live` (2119) |
| `close runs the deferred starts once and later ones run at once` (48-63) | `replayed collections start without waiting for postInitialize` (1916), and `subagents announced from postInitialize are live, however the session was opened` for load (2229). Calling `close()` twice cannot be observed: `Agent.kt:435` checks `isOpen` before the second `close()`. |
| `a window closed at construction sends live and runs starts at once` (65-76) | Every non-load test, such as `session cancel on a granted child calls its cancel in the child's context` and `events follow the factory's announcement...` |

AGENTS.md says to test observable behavior rather than private implementation order. The only real loss is speed: these
tests are fast and deterministic (`runTest`), while their JVM equivalents use threads and latches. If the team values
that for diagnosing failures, keep the file. Nothing in this audit depends on removing it.

### R2. `collections are cancelled when the protocol closes` (975-982) and `collections are cancelled when the transport ends` (984-991), plus their only helper `announceEndlessChild` (2888-2900) (save ~32 lines)

`the connection's end cancels the collections at every depth` (1711-1731), the `66f5cd9` regression, covers both ways
the connection ends, `protocol.close()` and `transport.close()`, for a child and a grandchild. It fails for the same
reason. Both removed tests come from the feat commit `6e9f85d`.

### R3. `a failing collection does not affect a sibling` (954-973) (save ~21 lines)

Two tests already cover it:

- `a feed that ends while active does not affect a sibling's collection` (1556-1578) has the same scenario: the child's
  feed throws and the sibling's events are still collected. It also checks the `unknown` that the failing child is owed.
- `a feed that ends while the child is not active sends nothing` with case `none`, `fails = true` (1459-1485) covers
  the remaining assertion, that the failed child stays registered.

---

## MERGE

Ordered by savings.

### M1. Failed load: `a failed load drops its subagents and a retried load can announce the same ids` (1968-2016) + `a load whose response can't be built drops the session and its replayed subagents` (2018-2051) (save ~30 lines)

Make one test that takes the failure as a parameter: `replay throws` or `responseFailure set`. Each case replays a child
with a grandchild and asserts:

- an error response;
- the child and the grandchild are not registered;
- `assertSendFailsPromptly` for the child;
- an announce on the failed root's subagents fails;
- `session/prompt` on `loadedId` fails;
- a retried load announces the same ids.

The second test is the `66f5cd9` regression, and it stays as a case.

### M2. Factory throws, after and before the announcement (save ~26 lines in total)

- **M2a.** `a factory that throws after announcing an active child revokes the grant and reports unknown` (667-697) +
  `a cancellation thrown by the factory after announcing, while the caller is active, surfaces as IllegalStateException`
  (743-764). Parameterise by the thrown value:
  - an `UncopiedException`, where the test asserts the same instance comes back;
  - a `CancellationException`, where it calls `assertWrapsCancellation` and checks that the caller is still active.

  Both cases assert the announcement, the `capabilities: null` plus `unknown` correction, and that nothing more is sent.
  The `UncopiedException` case keeps its extra checks: the grant is gone, `session` is null, a duplicate announce
  fails, and the child's client still sends. The second test is the `66f5cd9` regression, kept as a case. Saves ~18.
- **M2b.** `a cancellation thrown by the factory while the caller is active surfaces as IllegalStateException`
  (644-653) + `a factory that throws before announcing fails announce and frees the id` (655-665). Same
  parameterisation: an `IllegalArgumentException` found among the causes, or a wrapped cancellation. Both assert the id
  is freed and can be announced again. Saves ~8.

`a factory that throws after announcing an idle child without grant sends nothing more` (699-714) checks a different
branch, so it stays.

### M3. A held cancel ends without a call: `a held session cancel ends without a call when the factory throws` (1168-1203) + `closing the root while a granted factory runs ends its held cancels before the factory returns` (1205-1242) (save ~22 lines)

Both:

1. announce a granted child whose factory is held;
2. start `child.cancel()`;
3. send a cancel and the probe;
4. assert the held cancel waits;
5. end the factory one of two ways;
6. assert the held cancel completes and that the app's cancel is never called.

Pass the ending as a lambda, `{ release; await failure }` or `{ close(closingId); held.await() before release }`, and
run both cases under the `closing` root. They were added in the refactor `440f8f2`, and both cases stay.

### M4. A held cancel is not delivered: `session cancel while the factory runs without a grant is not delivered` (1283-1309) + `a held session cancel is dropped when the grant is revoked before the factory returns` (1311-1339) (save ~22 lines)

The two tests have the same skeleton. They differ only in the grant at the announcement and in the update the factory
sends before it returns:

- no grant at the announcement, then a grant before return: the grant in effect on arrival decides;
- a grant at the announcement, then `capabilities: null` before return: the grant in effect on delivery decides.

Parameterise by that pair. Both cases assert that only the probe's cancel runs, before and after the factory returns
and after the collections end. Both are `66f5cd9` regressions, and both stay as cases.

### M5. Removal while a factory runs before its announcement: `closing a root while a factory runs before its announcement fails its sends and its announce` (1647-1676) + `an announce on a replaced root fails, including one whose factory was running` (2464-2495) (save ~22 lines)

Parameterise by how the subtree is removed: `session/close` of the root, or re-opening it with `session/resume`. Both
cases assert:

- the pending announce fails with `IllegalStateException`;
- the factory's late `notify` fails;
- the id is not registered;
- a new announce on the old subagents fails;
- nothing is sent;
- the id can be announced under the live root.

The second test is the `4251026` regression, kept as a case.

### M6. Root send checks: six tests at 888-950 become three, plus `subagents accessor is null without the capability` (346-349) (save ~22 lines)

Each notify test also runs the same updates through a prompt flow, because AGENTS.md requires one check that every root
path sends through. Then the prompt-flow cases cover all four `subagentsDefinedUpdates()`, not just the first.

- **M6a.** `a root prompt flow fails on a SubagentUpdate` (899-904) goes into
  `a root rejects any SubagentUpdate, with and without the capability` (888-897). The loop over the capability also
  calls `assertPromptFails` with a prompt flow that emits the announcement.
- **M6b.** `a root prompt flow without the capability fails on a session message` (931-937) and
  `subagents accessor is null without the capability` (one line, `assertNull(f.rootContext.subagents)`) go into
  `a root without the capability rejects subagents updates` (906-921). For each update, the test asserts the `notify`
  failure and a prompt-flow failure.
- **M6c.** `a root prompt flow with the capability sends a session message` (939-950) goes into
  `a root with the capability sends subagents updates` (923-929). The test emits each update from a prompt flow and
  asserts `END_TURN` and the notifications.

### M7. Cancel ignored without a grant in effect: `session cancel on a child without a grant is ignored` (1016-1027) + `session cancel after the grant is revoked is ignored` (1029-1051) + `session cancel for a child whose factory threw after announcing is ignored` (1108-1122) (save ~20 lines)

Make one test, parameterised by how the child ends up without a grant:

- it was never granted;
- the grant was revoked with `capabilities: null`;
- the grant was revoked with capabilities that have no `cancel`;
- the factory granted cancel and then threw.

Each case runs `announceProbe` and `assertCancelIgnored`. The factory case also asserts the child stays registered.

### M8. Replay basics: `a replayed child's announcement and history precede the load response and its events follow it` (1761-1784) goes into `a replaying factory replays its own subagents the same way` (1878-1914) (save ~20 lines)

The nested test already asserts announcements and grandchild history before the response, and live events after it. Add
two things to it:

- the child's own `text("history")` before the grandchild's announcement;
- `assertSame(session, announced)` for the value the child's announce returns.

The integration test `session load with early delivery replays children before the response...` also covers this path
end to end.

### M9. Session methods on a subagent or unknown id: `session methods on a child id fail because it is a subagent` (1383-1398) + `a close of a child id is rejected with invalid params` (1400-1409) + `session methods that look sessions up keep answering not found for an unknown id` (1425-1434) (save ~19 lines)

Merge them into one test:

- For a child id, it asserts `INVALID_PARAMS` and `"Session child is a subagent"` for every method. This is plausible:
  every method goes through `checkNotSubagent`, which calls `acpFail`, so confirm that `acpFail` maps to
  `INVALID_PARAMS`. After the loop, it asserts the child is still announced.
- For an unknown id, it asserts that `prompt`, `set_mode`, `set_model` and `set_config_option` answer
  `"Session unknown not found"`. The other methods only must not answer "is a subagent".

`a close of an unknown or closed id answers an empty result` (1411-1423), the `0da96b6` regression, stays as it is.

### M10. Feed end: `a feed that ends while the child is active reports unknown` (1438-1457) + `a feed that ends while the child is not active sends nothing` (1459-1485) (save ~15 lines)

Use one table of `(name, states, owesUnknown)` crossed with `fails`. The loop body is the same in both tests; only the
expected `unknown` differs.

`a cancellation thrown by the app's feed reports unknown and completes the collection` (1487-1502) stays separate,
because it asserts the collection job is not cancelled.

### M11. A factory that doesn't announce: `a factory that sends nothing but another session's update first fails announce` (629-642) goes into `a factory that returns without announcing fails announce, never collects the events and frees the id` (603-627) (save ~12 lines)

Inside the target test's factory, add
`assertFailsWith<IllegalArgumentException> { it.client.notify(announcement(siblingId)) }` before it returns.

The other test's `text("too early")` check is already covered by `operations fail before the announcement`.

### M12. `announce through the factory` (388-400) goes into `operations fail before the announcement` (436-457) (save ~11 lines)

The target already sends the announcement and then a child update from the factory, and asserts both on the wire. Add
`assertSame` for the session that `announce` returns.

### M13. Replay-window sends: `a grant whose send starts in the replay window precedes the load response, however late the transport takes it` (2085-2102) + `a child's own update whose send starts in the replay window precedes the load response, however late the transport takes it` (2104-2117) (save ~8 lines)

Both already share `loadWithReplaySendHeld`. Parameterise by the update and its expected notification. The grant case
also asserts that the grant is not in effect and that a cancel is ignored. These are the `cee1b06` and `deed1e4`
regressions, one per case, and each case fails for its own reason.

### M14. `a grandchild announced from the child's context goes on the child's stream` (862-870) goes into `an explicit parent naming a descendant puts the announcement on that parent's stream` (872-884) (save ~8 lines)

The target already announces the grandchild from the child's context, but discards the result with
`f.nextNotification()` at 876. Assert that notification instead, and give the grandchild a `flowOf(text("grand"))`.

### M15. `an unknown parent is rejected` (536-544) goes into `a parent outside the bound session's subtree is rejected` (546-558) (save ~7 lines)

Add the unknown parent as a third rejected case, and keep its "factory not called" and "not registered" assertions.

---

## SIMPLIFY

### S1. One announce helper (save ~45 lines)

These do the same thing: announce with a factory that sends the announcement and returns a `TestSubagent`, and capture
the context.

- `announceChild` (2877);
- `announceGranted` (2690);
- `announceReplayedChild` (2766);
- 19 inline `lateinit var context` / `context = it` blocks;
- 16 inline `TestSubagent(onCancel = { cancels.send(id) })` factories.

One `announce(subagents, id, granted = false, state = null, session = TestSubagent(), cancels = null): AgentSubagentContext`
helper replaces the three helpers and most inline blocks, at 3-5 lines per site. Some tests keep inline factories
because their factory does something unusual.

### S2. A held-factory helper (save ~25 lines)

These tests open-code the same `announced` / `release` / `async { announce { notify; announced.complete; release.await(); ... } }`
/ `try { ... } finally { release.complete }` block:

- 1125;
- M3 (1168, 1205);
- 1246;
- M4 (1283, 1311);
- in part, 1647 and 2464.

A helper that returns `(announcing: Deferred<Result<AgentSubagentSession>>, release)` removes about 6-8 lines per site.
This estimate assumes M3 and M4 are already applied.

### S3. Merge the "running child" helpers (save ~22 lines)

- `announceActive` (2593-2607) and `announceActiveGranted` (2613-2628) differ only in the grant and `onCancel`. Fold
  them into one helper with `cancels: Channel<SessionId>? = null`.
- `ReplayedTree.endlessEvents` (2677-2683) duplicates the top-level `endlessEvents` (2634-2642). Make the top-level
  helper's `started` optional and reuse it.

### S4. An `assertSentBeforeResponse` helper (save ~15 lines)

`received.dropLast(1).map { it.sessionNotificationOrNull() }`, followed by `assertIs<JsonRpcSuccessResponse>(received.last())`
or the error-response variant, appears 11 times. Write a helper
`assertSentBeforeResponse(received, expected, success = true)`.

### S5. Fixture request helpers (save ~12 lines)

- Give `Fixture.load` an optional `RequestId` so that 2192-2203 can reuse it.
- Add a `Fixture.fireWithoutReply(method, params, id)` for the hand-encoded close at 2429-2433 and prompt at 2552-2559.

---

## KEEP

Each of these is the only test of a contract or rule, or a regression test:

- **Context:**
  - `subagents accessor fails outside a session context`;
  - `subagents accessor fails in a NES session context` (`66f5cd9`);
  - `child context resolves its own client, subagents and agent`.
- **Announcement:**
  - `events follow the factory's announcement, and their first item is not special`;
  - `announce returns after the factory and a parent message sent then follows it`;
  - `operations fail before the announcement` (M12 target);
  - `an announced child's requests are sent for the child's session` (`66f5cd9`; covers 9 request types, the
    integration test only 2);
  - `grant is recorded before the update is sent, on every path` (the only test of the "record before send" rule on
    the revoke, regrant and events paths; the routed test below covers only the client path).
- **Errors:**
  - `a parent outside the bound session's subtree is rejected` (M15 target);
  - `an unannounced child cannot announce grandchildren`;
  - `a duplicate id is rejected, including a root session id`;
  - `a session opened with a subagent's id fails and the subagent stays registered` (`29e3516`);
  - `a factory that returns without announcing...` (M11 target);
  - `a factory that throws after announcing an idle child without grant sends nothing more`;
  - `a caller cancelled while the factory runs after announcing still sends the correction`;
  - `a caller cancelled before the announcement unregisters the child`;
  - `a caller cancelled after the announcement keeps the child registered and never collects its events`.
- **Routing:**
  - `the opening marker can't be sent through the root's or a child's operations`;
  - `a SubagentUpdate for another session is rejected by a child's operations`;
  - `a child's session messages and session references go on the child's stream`;
  - `updates sent through the child's coroutine context go on the child's stream`;
  - `an explicit parent naming a descendant...` (M14 target).
- **Cancel:**
  - `session cancel on a granted child calls its cancel in the child's context`;
  - `session cancel handled while the grant is still being sent is routed` (`66f5cd9`);
  - `a throwing cancel does not break the connection`;
  - `each session cancel held while a granted factory runs is delivered after it returns`;
  - `a held session cancel is dropped when the root is closed before it resumes` (the only test of that race; rule: no
    app code runs for removed children);
  - `session cancel while a replaying factory runs is not held` (`66f5cd9`);
  - `session cancel is still routed after the feed ended`.
- **Close:** `a close of an unknown or closed id answers an empty result` (`0da96b6`).
- **Feed end:**
  - `a cancellation thrown by the app's feed reports unknown and completes the collection`;
  - `a collection the SDK cancels sends nothing, however the feed ends` (rule: a cancelled collection sends nothing);
  - `state sent through the child's client operations does not make a feed owe unknown`;
  - `a child whose feed ended keeps its id and can be named as a parent`;
  - `a feed that ends while active does not affect a sibling's collection`.
- **Subtree:**
  - `closing a root sends the children's final updates before the response and nothing about them after it`;
  - `after a root is closed its subagents are gone at every depth`;
  - `a close that throws leaves the subagents registered and working`;
  - `the connection's end cancels the collections at every depth` (`66f5cd9`);
  - `a feed that ends leaves the collections of the child's subagents running`.
- **Replay:**
  - `a history grant does not route session cancel, a fresh grant after the response does`;
  - `a history running state does not make an ending feed owe unknown`;
  - `a replaying factory that throws after announcing sends no correction`;
  - `a replaying factory that returns without announcing fails announce and frees the id`;
  - `a replaying factory replays its own subagents the same way` (M8 target);
  - `replayed collections start without waiting for postInitialize`;
  - `replayed collections keep running when postInitialize throws`;
  - `a grant sent once the load response is queued is live, before the after-response work starts` (`66f5cd9`; the
    only test that the window closes in `onResponseQueued`, not `afterResponse`);
  - `updates whose send starts while the load is being answered follow the response and are live` (`deed1e4`);
  - `sends waiting for the load to be answered fail when its response can't be built` (`deed1e4`);
  - `sends waiting for the load to be answered fail when the load is cancelled` (`deed1e4`);
  - `subagents announced from postInitialize are live, however the session was opened` (new, resume and load; the
    integration test covers resume only).
- **Re-open:** all of these are regressions from `4251026`, `29e3516` and `b8c0171`:
  - `reloading an open root replaces its subagents...`;
  - `resuming an open root stops its subagents...`;
  - `a factory that throws on re-opening leaves the open root and its subagents working`;
  - `a failed replay on reloading an open root leaves no subagents behind`;
  - `a re-open while the old root's close runs keeps the new root and its subagents`;
  - `an id whose subagent's root is being cleaned up is free for another root`;
  - `a turn running on a replaced root keeps running and answers`.
- **AgentTest.kt:**
  - `a turn cancelled twice answers only after both of the session's cancels return` (1060-1106) is the only test of
    "every such `AgentSession.cancel()` has returned". The test on master, `a cancelled turn answers only after the
    session's cancel returns`, has one cancel and a cooperative stop, so the two can't be merged without changing the
    master test's scenario.
  - The 300 ms `withTimeoutOrNull` checks that the turn has not answered, which no signal can show. It follows the
    pattern of the master test, so it is not a sleep in place of a deterministic signal.
  - Its helper `receiveAgentMessageText` (+12) is used only here, and it is fine.
- **TestTransport.kt:** the `onSend` hook (+7) is used by 7 tests in `AgentSubagentsTest`. It is the only way to act at
  the moment a message is sent.

---

## Follow-ups (outside the scope of the verdicts)

- **Coverage gap.** The "v1 agent" rule says the grant is restored if its send fails:
  `SubagentSessionWrapper.kt:343-352` restores `state.value = current` in the catch. No test makes a `SubagentUpdate`
  send fail. A test where `onSend` throws for the grant, followed by a `session/cancel`, would show that the cancel is
  ignored. Note that only the read-loop thread may block in `onSend`.
- **Ordering.** R3 assumes `a feed that ends while active does not affect a sibling's collection` stays. M6b and M14
  also drop small checks that the integration test covers. If the integration auditor removes
  `without the subagents capability the agent has no subagents and sends nothing about them`, keep the
  `assertNull(f.rootContext.subagents)` line from M6b.
- **For the integration auditor.** `SubagentsTest.kt:539`
  (`a feed that ends while running reports unknown and one that ends after idle reports nothing`) and `:502`
  (`a cancel that arrives while the child's factory runs is delivered once the factory returned`) are covered on the
  agent side by my M10 tables and by `each session cancel held while a granted factory runs is delivered after it returns`.
  They still add a check of the client-side state.
