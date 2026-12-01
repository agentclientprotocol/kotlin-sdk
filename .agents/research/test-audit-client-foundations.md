# Test audit: v1/v2 client foundations

Branch `eugenethedev/subagents` at `31de2ec`, compared with merge base `ed806e0`. I read the code only; I ran
nothing, and in particular no Gradle. "Sub" says whether a test involves subagents (its PR in the stack). Line
ranges refer to `HEAD`.

## Summary

| Verdict | Tests (or groups) | Lines saved (est.) |
|---|---|---|
| MERGE | 8 merges covering 18 tests (M2 points to S1/S2) | ~150 |
| REMOVE | 1 | ~30 |
| SIMPLIFY | S1-S4, S6 | ~110 net in my files (~200 across all scripted-transport client tests) |
| SIMPLIFY (cost) | S5, needed for the split | about -30 |
| KEEP | 27 tests (merge targets included), plus 5 small-edit files | 0 |
| **Total in my files** | | **~260** (~290 without S5) |

There are also some optional removals of **master** tests in `ClientEarlySessionUpdatesTest` that the new
`ClientSessionOpenedTest` subsumes (about 40 lines). They are listed separately and not counted above.

The biggest savings:
1. Sharing the `Opening` table and the `withClient` harness across the scripted-transport client tests: about 80 lines in my files and about 150 overall.
2. Merging the three `notify`-throws tests in `ClientSessionOpenedTest` into one stage × kind table: about 30 lines, with more coverage.
3. Merging the v2 replaced-session close chain (three tests into one): about 30 lines.
4. Removing the v2 `a request still waiting when the next prompt is sent ...`, which duplicates master tests: about 30 lines.
5. Folding `a notify that suspends forever ...` into `a caller cancelled while the marker is delivered ...`: about 20 lines.

Two split blockers that cost lines rather than save them:
- `ClientEarlySessionRequestsTest` has no subagents, but it is built on `SubagentWorld`/`TreeOperations`. `TreeOperations` implements `SubagentOperations`, so the test can't compile in a pre-subagent PR.
- `ClientPromptTurnTest` mixes two non-subagent tests with one subagent test.

The regression-test check turned up something worth knowing. `e1af69a` ("keep a waiting permission request
cancellable when the next prompt starts") makes no behavioral change relative to master.
- Old code: `if (current === CLOSED || !current.isCompleted) current else new`.
- New code: `if (current.isCompleted && current !== CLOSED) new else current`.
- By De Morgan, these are the same predicate.

So the three tests that commit added would pass on master. They are not regression tests, and the constraint
that protects regression tests doesn't cover them. I confirmed this by reading `git show e1af69a`.

---

## MERGE

### M1. `ClientSessionOpenedTest`: three `notify`-throws tests become one stage × kind table (no subagents), about 30 lines

- `a notify that throws for the marker fails the opening` (584-601)
- `a notify that throws a cancellation for a history update fails the opening` (603-624), the regression test for `b8c0171`
- `a notify that throws for an update queued after the marker fails the opening` (652-689), the regression test for `69c74ee`

All three open, make `notify` throw at one point, and then assert three things:
- the failure message (the original message, or `ClientSessionOperations.notify was cancelled` for a cancellation);
- the events the operations saw;
- `assertHolderFailed`.

The merged test loops over `stage ∈ {history, marker, afterMarker}` × `kind ∈ {failure, cancellation}` × all six
openings. It asserts:
- the message per kind;
- `events` = `[]` for history and marker, `[OPENED]` for afterMarker;
- the update behind the failing one reaches the unconnected handler (`queued` for marker, `behind` for afterMarker);
- `assertHolderFailed`.

This keeps every current case and both regression scenarios, and it adds two cases that are missing today:
marker × cancellation and history × failure. History × failure overlaps master's
`ClientEarlySessionUpdatesTest.a failing notify fails the load ...`.

### M2. Shared `Opening` table and `withClient` harness: see S1 and S2

### M3. v2 `ClientSessionTest`: the replaced-session close chain becomes one test (no subagents), about 30 lines

These come from `4ae65f2`, a v2 fix, so they are regression tests:
- `a session replaced by a resume of its id can still close the session and ends the replacement` (298-315)
- `the session another object's close removed sends nothing when it closes` (316-331)
- `a replaced session closed once does not close a later resume of the id` (332-349)

The three share setup line for line, and each later one is the previous one plus one step. The merged test runs
the steps in order:
- `replaced.close()` removes the id and ends `replacing`'s updates, and the close count is 1;
- `replacing.close()` returns an empty response, and the count is still 1;
- `later = resumeSession(id)`, then `replaced.close()` again: the count is still 1 and `getSession(id) == later`.

Every assertion is kept. It also checks `replacing.close()` against a later resume, which nothing checks today.

### M4. `ClientPermissionCancellationTest`: two new v1 tests become one (no subagents), about 20 lines

- `a request still waiting when the next turn starts is answered by a later cancel` (153-179)
- `a turn started after a cancel lets new requests reach the app even if an earlier turn kept a request` (181-210)

Lines 183-194 of the second repeat the first test's setup step for step: first turn, kept request, answer, second
turn, cancel, `Cancelled`. Append the second test's third turn (lines 196-209) to the first as its control. The
v2 counterpart already uses this pattern ("Control: ..."). The merged test asserts:
- `Cancelled` for the kept request;
- the handler was cleaned up;
- no second response;
- after a third prompt, a new request reaches the app (`ALLOWED`) and the app saw `["kept", "next"]`.

Neither test is a regression test (see the summary), but the first is the only v1 test of "a request pending from
an earlier turn is answered by a later cancel", so one of them must stay.

### M5. `ClientSessionOpenedTest`: `a notify that suspends forever ...` joins `a caller cancelled while the marker is delivered ...` (no subagents), about 20 lines

- `a caller cancelled while the marker is delivered fails the opening` (445-472)
- `a notify that suspends forever does not keep the caller's scope from being cancelled` (559-582)

Both are regression tests for `69c74ee`, and both fail for the same original reason: the marker was delivered in
`NonCancellable`.

In the first test, `beforeOpened` awaits `release`, which is cancellable, so cancelling `open` already cancels
`notify`, and `release.complete` after the cancel has no effect. The two tests therefore exercise the same path.
- The first test also checks that the queued update reaches the unconnected handler.
- The second test adds a bounded join.

The merged test uses `beforeOpened = { entered.complete(Unit); awaitCancellation() }`, cancels the caller, and
asserts all of the following:
- `assertNotNull(withTimeoutOrNull(5.seconds) { open.join() })`;
- `open.isCancelled`;
- the queued update is unconnected;
- `operations.updates` is empty;
- `assertHolderFailed`.

### M6. `ClientSessionOpenedTest`: `the marker comes first when no update came before the answer` joins the race test (no subagents), about 16 lines

- `the marker falls between the updates sent before and after the answer` (125-150)
- `the marker comes first when no update came before the answer` (152-167)

The second test is the first with an empty `beforeAnswer`. In the race test, send no history in round 0 of each
opening, so `beforeAnswer = if (round == 0) emptyList() else listOf(...)`. The existing assertion
`beforeAnswer + OPENED + afterAnswer` and the `openedResponses` check then cover it.

### M7. `ClientSessionOpenedTest`: error answer and undecodable answer, parameterized (no subagents), about 14 lines

- `an error answer delivers no marker and fails the holder` (169-182)
- `an answer that does not decode delivers no marker and fails the holder` (184-197)

The two are identical except for `agent.fail(request)` versus `agent.answerRaw(request, JsonPrimitive(...))`. Both
cases are real: an error response, and a success response whose decode fails after the hook. Loop over
`listOf("error" to { agent.fail(it) }, "undecodable" to { agent.answerRaw(it, ...) })` inside the openings loop.

### M8. v2 `ClientSessionTest`: `a second close without opening the id again sends nothing` joins `a second close after the id was resumed again ...` (no subagents), about 13 lines

- `a second close after the id was resumed again sends nothing and leaves the new session open` (229-249)
- `a second close without opening the id again sends nothing` (250-263)

The second test is the first one's state just before `resumeSession`. In the first test, call `first.close()`
twice before the resume and assert `CloseSessionResponse()` and `closeRequestCount() == 1` at that point. Then
continue as today. The plain second-close path is also exercised by the tail of
`close treats a resource not found answer as a successful close` (lines 276-278).

### M9. `ClientEarlySessionRequestsTest`: the no-opening case joins test 1 (no subagents), about 5 lines

- `a request for an unknown session with no opening in flight fails with resource not found` (232-238), the regression test for the `-32602` → `-32002` change in `9f0220d`
- `a request before the answer of a new or forked session fails at once and the session still opens` (103-133)

Put the three `assertNotFound` calls at the top of test 1, before its openings loop, so that they run with no
opening in flight. The regression case is kept.

---

## REMOVE

### R1. v2 `ClientSessionTest.a request still waiting when the next prompt is sent is answered by a later cancel` (108-133), no subagents, about 30 lines

Two master tests already cover it:
- `cancel answers a permission request that was pending when another prompt started` (438-455) asserts `Cancelled` and `cleanedUp`.
- `a prompt after a cancel lets the app answer new permission requests` (457-475) is the control.

The new test differs only in starting without a first prompt, and in one "exactly one response" check through
`toListNow()`. That check runs right after the first response is received, so it passes unless a second response
has already arrived; it is weak.

The test comes from `e1af69a`, which made no behavioral change, so it is not a regression test. If the
exactly-one-response check is wanted, add the single line `assertTrue(agent.responsesTo(permission).isEmpty)` to
the master test, which is the pattern lines 176 and 207 use. Removing the test also removes its only helper,
`Channel.toListNow` (765-767).

---

## SIMPLIFY

### S1. One shared `withScriptedClient` harness (no subagents), about 37 lines net in my files and about 75 overall

The same 17-21-line `withClient` is copied into:
- `ClientSessionOpenedTest` (748-768);
- `ClientEarlySessionRequestsTest` (246-262);
- `ClientEarlySessionUpdatesTest` (521-541);
- `ClientSubagentSessionsTest` (1135-1155), owned by others;
- `ClientSubagentCloseTest.withConnection` (1045-1068), owned by others, a variant with options and an unconnected recorder.

Put one `withScriptedClient(globalSessionUpdateHandler = null, options = ProtocolOptions(), onDefault = true, block)`
next to `ScriptedAgentTransport` (about 22 lines). `ClientPromptTurnTest.withClient` (172-186) runs the block on
the `runBlocking` thread on purpose, because test 2 relies on it (lines 89-92), so it needs `onDefault = false` or
stays as it is.

This belongs in the first PR of the stack, the `SessionEvent.Opened` one, since `ScriptedAgentTransport.kt`
arrives there (`e877e66`).

### S2. One shared root-`Opening` table (no subagents), about 41 lines net in my files and about 90 overall

Three files define their own `Opening` class and the six openings:
- `ClientSessionOpenedTest` (63-123, about 55 lines), with `answeredId`, `factory`, and tagged `_meta` responses;
- `ClientEarlySessionRequestsTest` (60-101, about 42 lines);
- `ClientSubagentSessionsTest` (80-123), with `replayRequested`, owned by others.

Make one `RootOpening` with:
- `open(client, id, parameters, operationsFor: (SessionId) -> ClientSessionOperations)`;
- `answer(agent, request, id, tag): AcpCreatedSessionResponse`;
- the flags `answeredId`, `factory` and `replayRequested`;
- the lists `allOpenings`, `knownIdOpenings` and `factoryOpenings`.

That is about 55 lines in a shared test file in the `Opened` PR.

Along the way, add `openWithFactory(client, id, parameters, ClientOperationsFactory)`. That removes the `when` in
`a factory that throws a cancellation fails the opening` (631-640), about 8 more lines.

### S3. `ClientSessionOpenedTest`: an `occupyCaller` helper (no subagents), about 10 lines

`a call cancelled after its response hook ran ...` (222-256) and `a new session cancelled after its hook ...`
(260-295) both repeat the executor, dispatcher, latch, `try`/`finally` block. A helper
`withOccupiableCaller { dispatcher, occupy: () -> (release: () -> Unit) -> ... }`, or a small class, removes the
duplicated lines.

### S4. `ClientSessionOpenedTest`: a hold-queued-update helper (no subagents), about 12 lines

The `releaseOpened` / `entered` / `release` / `beforeEach { if (update == queued) ... }` setup appears three times:
- `updates that miss the closed queue ...` (409-421);
- `a caller cancelled while an update queued after the marker ...` (522-533);
- in a reduced form, `a notify that throws for an update queued after the marker ...` (668-672).

A small `HeldQueue(queued)` that returns the operations and the handles shortens all three.

### S5. `ClientEarlySessionRequestsTest`: stop depending on `SubagentWorld`/`TreeOperations` (no subagents). This costs about 30 lines but is needed for the split.

All four tests use `SubagentWorld`, `TreeOperations.OPENED`, `TreeOperations.ALLOWED`, `answerPermission` and
`onNotify`, from `SubagentTreeOperations.kt`. `TreeOperations` implements `SubagentOperations`, so the file can't
land before the subagent API, although the behavior it tests is root-only:
- `9f0220d`: the `-32002` change;
- `162c785`: the root's permission request joins the cancel race when it arrives.

There are two options:
- give `RecordingOperations` a permission answer, an `onNotify` hook and `FileSystemOperations.fsReadTextFile`, about 25 lines;
- split `TreeOperations` into a root-only base and the subagent subclass.

The 2-line nit about TERMINAL (S6) applies here too.

### S6. Nits in `ClientEarlySessionRequestsTest` (no subagents), about 2 lines

In test 1 (119) and test 5 (237), `TERMINAL` goes through the same `handleSessionRequest` → `awaitSession` path as
`READ` (`Client.kt:58-68`), so one of the two is enough. Keep `PERMISSION`, because it has its own path
(`Client.kt:157-170`).

### Runtime-only notes (0 lines)

- `ClientPromptTurnTest.an update sent right behind the prompt response ...` runs `ROUNDS = 20_000` (189). It is a stress test that "correct code never fails", and its own comment says so. A few thousand rounds would keep it a meaningful race probe at a fraction of the cost.
- `ClientSessionOpenedTest` 4 × 4 matrices:
  - `a session can be loaded again after it is closed` (352-378) runs 16 open/close/reopen cycles. The close path doesn't depend on the first opening's overload, so `first = loadWithOperations` × four `second` values covers the same cases.
  - The two refusal matrices (298-350) are cheap and can stay.

---

## KEEP

### `ClientSessionOpenedTest` (none involve subagents; PR: `SessionEvent.Opened`)

| Test | Lines | Why |
|---|---|---|
| `the marker falls between the updates sent before and after the answer` | 125-150 | The only end-to-end test that the marker keeps its wire position, for all six openings ("Until the switch ... the opening call's response hook queues the marker"). It is absorbed by M6. |
| `a call cancelled before the answer delivers no marker and fails the holder` | 199-218 | "a failed or cancelled request delivers none". Cancel before the hook. |
| `a call cancelled after its response hook ran ...` | 220-257 | The only test of "the hook may have run for a call that then ends with `CancellationException`; an opening undoes it". |
| `a new session cancelled after its hook claimed the holder releases the session id` | 259-296 | The same rule while another opening keeps the reap from releasing the id, so only the failure path can. The test above can't express this case, because `assertHolderFailed` expects no opening in flight. Keep it, with the S3 helper. |
| `an opening of an open session fails before its request` | 298-323 | "a second opening of an open or opening id fails, for every overload". Subsumes master tests (see the optional list). |
| `an opening of a session being opened fails before its request` | 325-350 | The same rule for the opening state. |
| `a session can be loaded again after it is closed` | 352-378 | Reopening after a close, with `Opened` and the response. It overlaps only partly with `ClientSubagentCloseTest.a second close after the id was opened again ...`, which checks the stale close, not the reopened marker. |
| `a session that answers with the id of an open session fails` | 380-403 | The only test of a new/fork answer that collides with an open id. |
| `updates that miss the closed queue wait for the updates queued after the marker` | 405-443 | The only end-to-end test of ordering across the switch (queue → late path). `ClientSessionHolderTest.the marker goes only into an open queue` is the unit-level counterpart; keep both. |
| `a caller that times out while the marker is delivered fails the opening` | 474-513 | Regression test for `69c74ee` (timeout). Its exception path differs from a plain cancel (`TimeoutCancellationException` reaches the caller). |
| `a caller cancelled while an update queued after the marker is delivered fails the opening` | 515-557 | Regression test for `69c74ee`. It is the only test where a cancellation after the marker hands both the late path and the rest of the queue to the global handler. |
| `a factory that throws a cancellation fails the opening` | 626-650 | Regression test for `537da3e`. |

### `ClientEarlySessionRequestsTest` (none involve subagents, but see S5; PR: `-32002` early requests)

| Test | Lines | Why |
|---|---|---|
| `a request before the answer of a new or forked session fails at once and the session still opens` | 103-133 | Regression test for `9f0220d`: an update-created speculative holder doesn't make a request wait. `SimpleAgentTest.unknown session request during init should fail fast with not found` covers only the before-update case, across transports; keep both. |
| `a request during a load or resume of its session waits and reaches the app after the opening` | 135-163 | The only root test of "a load/resume claims before the request, so its requests wait", and that the app sees them after `Opened`. |
| `a request waiting for a load or resume is answered cancelled by a cancel or close during the opening` | 165-206 | The only root test of "a permission request joins the cancel race when it arrives". The subagent counterparts are in `ClientSubagentSessionsTest` (502) and `ClientSubagentCloseTest` (360). |
| `a request waiting for a load gets the error of the failed opening and not cancelled` | 208-230 | The only test that a waiting request gets the opening's failure, for both an error answer and a failing `notify`. |

### `ClientPromptTurnTest`

| Test | Lines | Sub | Why |
|---|---|---|---|
| `an update sent right behind the prompt response reaches the turn or the operations` | 42-67 | no | Regression test for `a136aed` (`trySend` with a fallback to `notify`). See the runtime note on `ROUNDS`. |
| `a finished turn's cleanup leaves the next turn registered` | 69-107 | no | Regression test for `a136aed` (a turn clears only its own registration). |
| `the turn's updates that wait behind a slow subagent setup precede its response event` | 109-148 | **yes** | Regression test for `d33808b` ("A turn waits for [`liveDelivery`] before its response event"). Only a subagent setup holds `liveDelivery` during a turn, so it can't be made root-only. For the split, move it into `ClientSubagentSessionsTest`, which has the same harness and `SubagentWorld`. That also drops the second `openSession` overload here (153-163), so `ClientPromptTurnTest` no longer imports subagent helpers. |

### `ClientPermissionCancellationTest`

The merged test from M4 is kept, with no subagents. The `notify(event)` adaptation (388) is mechanical and stays,
in the `Opened` PR.

### v2 `ClientSessionTest` (none involve subagents; PR: v2 close fix `4ae65f2`)

| Test | Lines | Why |
|---|---|---|
| `a second close after the id was resumed again ...` (with M8 merged in) | 229-249 | The stale-close guard: the regression scenario. |
| `close treats a resource not found answer as a successful close` | 264-280 | Close returning `-32002` counts as success. |
| `close fails on any other error and keeps the session` | 281-297 | The control for the case above. |
| merged replaced-session chain (M3) | 298-349 | The replaced, removed-by-another, and later-resume cases. |
| `close after the session was deleted sends nothing` | 350-364 | The only test of delete marking the session. |
| `deleteSession treats a resource not found answer as a successful delete` | 365-380 | Delete returning `-32002` counts as success. |
| `deleteSession fails on any other error and keeps the session` | 381-393 | The control for the case above. |

The `-32002` and other-error pairs for close and for delete could share a small `{close, delete}` table. That
saves about 12 lines, but the two APIs return different types and `close` also checks a second close. It is
optional, and I didn't count it.

The new `ScriptedAgent` hooks (825-855, 1007-1011) are needed.

The v1 counterparts are in `ClientSubagentCloseTest` (802-873), and the runtimes diverge, so keep both sides.

### Small edits

All of these are mechanical, and none involve subagents unless noted.
- `ClientHangingSessionUpdateDeliveryTest`, `ClientSessionUpdateDeliveryTest` and `ClientSessionUpdateForUnconnectedSessionTest`: `notify(event: SessionEvent)` adaptations plus comment rewording for the removed `initializingSessionsCount`. They belong in the `Opened` PR (`e877e66`), and the comment edits in the PR that removes the counter (`4ad36e4`).
- `ClientEarlySessionUpdatesTest`: moving the private `RecordingOperations` and `ScriptedAgentTransport` (-130 lines) to the shared `ScriptedAgentTransport.kt` is a saving; the `Opened` PR. The `@Suppress("DEPRECATION")` and TODO comments on three tests belong with `1508fa4`, the deprecation of `currentMode` and `configOptions`. The TODOs follow the `AGENTS.md` comment rules.
- `internal/ElicitationSessionMapTest`: the package move (`d42a7f9`) and the `removeBySession` → `removeBySessions(set)` change (`7e3b69d`). Keep it. It goes with the PR that introduces `removeBySessions`, which is the subagent tree-close PR (**subagents**, by origin).

---

## Overlaps with other auditors' files

| Mine | Theirs | Keep where |
|---|---|---|
| Opened `the marker falls between ...` (roots) | `ClientSubagentSessionsTest.each stream gets its history then exactly one Opened then its live updates` (132) | Root ordering stays in Opened. The subagent test only needs to assert the subagents' streams; whether its root assertions are redundant is that auditor's call. |
| Opened `updates that miss the closed queue ...` | `ClientSessionHolderTest.the marker goes only into an open queue` / `early delivery stops at the marker ...` (commonTest) | Both. The end-to-end test checks the observable order, the unit tests check holder internals. Whether the unit tests pin private order is the commonTest auditor's call. |
| Opened `a call cancelled after its response hook ran ...` / `a new session cancelled after its hook ...` | `ClientSessionRegistryTest.a call that has ended claims nothing while another opening runs` (242) | Both. The registry test checks a hook that runs after its call ended; mine check a hook that ran before the cancel. |
| EarlyRequests test 1 | `SimpleAgentTest.unknown session request during init should fail fast with not found` (943) | Both. Integration covers before-update across transports; mine covers after a speculative holder exists. |
| EarlyRequests test 3 (root) | `ClientSubagentSessionsTest` 468 and 502, `ClientSubagentCloseTest` 360 (subagent) | Both. They test the same rule on different holders. |
| PromptTurn test 3 | `SubagentsTest.a child announced during a prompt is delivered to the prompt flow ...` (176) | Both. Mine is the slow-setup ordering regression; the integration test checks the happy path. |
| v2 close tests | `ClientSubagentCloseTest` 802-873 (v1 `-32002`, other error, second close, stale close after reopen) | Both, because v1 and v2 diverge. Note for the split: `a second close of a closed session ...` (835) and `a close answered with another error ...` (820) don't use subagents. The other two only add a child to the setup. They test v1 fixes `a015588`/`ca58895`/`799b2b6`, which could land before the subagent PR if their auditor strips the child. |
| `ClientSessionUpdateDeliveryTest` and similar | `ClientSubagentSessionsTest.a session's live updates reach notify one at a time` (1012) | That test loops over `root` and `child`. Its root half is the only test of `d33808b` for roots: non-subagent behavior inside a subagent file. Flagged for its auditor and the split. |

## Optional: master tests in `ClientEarlySessionUpdatesTest` that the new Opened tests subsume (not counted)

- `a second load of an open session fails before its request` (424-443, 20 lines) is fully covered by Opened `an opening of an open session fails before its request`. That test covers both load overloads, asserts the message and no request, keeps the same session, and checks that later updates still arrive.
- `a load with operations fails before its request while a factory load is in flight` (445-463, 19 lines) is fully covered by Opened `an opening of a session being opened fails before its request` with `first = loadWithFactory, second = loadWithOperations`. That test asserts that the refused opening gets no event and the first gets history then `Opened`.
- `failed load releases the session id` (193-225) is only partly covered by Opened `an error answer ...`. The master test also asserts that the failed operations got the early replay and nothing after. It could be removed only after Opened's error test asserts `operations.updates == [before-error]` for the operations overloads.
- `updates racing the answer keep their order and arrive once` (93-117) is ordering that Opened's race test covers. Its only unique part is the deprecated `currentMode` assertion, so delete it together with `ClientSession.currentMode`, as its TODO says.

## Open questions and follow-ups

- `e1af69a` makes no behavioral change, but its message describes a fix. The branch's release notes or changelog should not list it as a bug fix. Its tests: M4 and R1.
- The "exactly one response" checks through `toListNow()` right after the first response (`ClientPermissionCancellationTest` 175, v2 124) pass unless a second response has already arrived. The `awaitHandled` barrier would make them meaningful, and v1 has it on `ScriptedV1Agent`; I didn't check which helper is available there.
