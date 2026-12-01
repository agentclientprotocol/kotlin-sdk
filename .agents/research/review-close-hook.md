# Review: v1 `ClientSession.close()` detach-in-hook / settle-in-caller (uncommitted diff on `c215aa1`)

Scope: `git diff` of the working tree (AGENTS.md, `client/Client.kt`, `client/ClientSession.kt`,
`client/internal/ClientSessionImpl.kt`, `client/internal/ClientSessionRegistry.kt`, three test files).
Tests were not re-run; every finding is confirmed by reading unless marked plausible.

Overall: the mechanism fits. Doing the detach in the response hook is the right fix for bug 2, and putting the
settle in the caller's `finally` fixes bug 1 for the grace-wait window. The hook/settle split matches the AGENTS.md
rule "the first stop settles; decide from the state that the stop replaced". The hook is the first stop, it records
the replaced states in `StoppedSubagent.replaced`, and the settle acts only on those. A later
`failSubagentTree`/`claimCompletion` sees `Stopped` and does nothing, so nothing else fails these holders.

The weak point is the handoff of `DetachedTree` from the read loop to the caller. It is a plain captured `var`, and it
relies on a `Protocol` guarantee that doesn't hold: "the hook doesn't run for a response that arrives after this call
has returned". Unlike the opening hooks, the close hook has no guard in the registry snapshot.

## Findings

### 1. should-fix (borderline blocker): a hook that races the grace timeout detaches the tree, and nothing settles it

- Where:
  - `acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionImpl.kt:143-163`
  - root cause in `acp/src/commonMain/kotlin/com/agentclientprotocol/protocol/Protocol.kt:225-240` and `:583-599`
- Confidence: confirmed by reading.

**Problem.** `handleResponse` takes the pending entry with `getAndUpdate { remove }` and only then runs the hook and
completes the deferred. The cancelled caller's grace wait (`withTimeoutOrNull { response.await() }`) can time out in
that window. The caller then:
1. runs `response.cancel()`;
2. rethrows;
3. runs `sendRequestRaw`'s `finally`, whose removal finds nothing;
4. runs `ClientSessionImpl.close`'s `finally`, which reads `detached == null` and skips the settle.

Meanwhile the read loop runs `detachClosed()`. That removes the tree from the map, seals the lists, marks every
subagent opening `Stopped` and removes the elicitation entries. It writes `detached`, which nobody reads any more.

**Result.** This is worse than either accepted limit, because the tree is half removed:
- No holder is ever failed or closed.
- `NotStarted` subagents never complete their `session` deferred. An agent request that arrived before the response
  and waits for such a holder (the permission/fs handlers wait for the holder) never gets a response, which breaks
  "each request gets exactly one response".
- `Running` openings are neither cancelled nor completed. `claimCompletion` sees `Stopped`, so they stay uncompleted
  forever, and their queues are never drained to the global handler.
- `close()` has thrown `CancellationException`, so per the new KDoc the user believes "removes nothing, the session
  can be closed again". A retry finds `closeTarget == CLOSED` and sends nothing.

The window is narrow: a success response must land within microseconds of the grace timeout (1 s by default). But the
outcome is an unbounded hang, and the code doesn't defend against it.

The same race exists on the other early exits of the catch block:
- the protocol is inactive;
- the `$/cancel_request` send fails;
- `response.isCancelled`.

The same class of race also exists for any response that arrives while `sendRequestRaw` is in its `finally`.

**How the opening hooks avoid this.** They put the decision into the registry snapshot:
- `claimOnAnswer` → `claim` requires `call in openingCalls`;
- `markOpened` requires `RootState.Claimed`, and a failed call has already turned that into `Failed`.

So a late opening hook changes nothing. The close hook (`detachSessionTree`) removes unconditionally.

**Suggested direction, preferred: fix it in `Protocol`.** Make the existing KDoc claim true: "doesn't run for a
response that arrives after this call has returned".
- On every exit path of `sendRequestRaw`, decide ownership with one CAS on `pendingOutgoingRequests`: whoever removes
  the entry owns the outcome.
- If the caller's removal finds the entry already gone, `handleResponse` (or `cancelPendingOutgoingRequests`) has
  taken it and completes or cancels the deferred right after the non-blocking hook. The caller then waits for
  `response` under `NonCancellable`; the wait is bounded because the hook may not block. It must not cancel `response`
  before that removal.
- This removes the race for every hook user and makes "success after the timeout removes nothing" exact.
- It is a `Protocol` lifecycle change and needs a focused test, for example in `ReadLoopOrderingTest` or a protocol
  lifecycle test with a hook that holds the read loop at the timeout. It may warrant its own slice before this one
  merges.

**Local alternative.** Hand the obligation over in `ClientSessionImpl` with one atomic (`Waiting` / `Detached(tree)` /
`CallerGone`):
- the hook detaches, then `getAndSet(Detached(tree))`;
- if the previous value was `CallerGone`, the hook launches the settle in a connection-scoped scope
  (`Protocol.newConnectionScope` or the client's scope);
- the caller's `finally` does `getAndSet(CallerGone)` and settles if it got `Detached`.

This leaves the documented "a later success removes nothing" slightly untrue, so update the KDoc as well.

### 2. should-fix: the cancelled-close regression test doesn't check that the settle ran

- Where: `acp/src/jvmTest/kotlin/com/agentclientprotocol/client/ClientSubagentCloseTest.kt:650` (and the test at
  `:628-653`)
- Confidence: confirmed by reading.

**Problem.** `assertFailsWith<IllegalStateException>("the subagent is closed") { childSession.cancel() }` passes
whether or not `settleSessionTree` ran:
- The child is announced with `announce(child)`, which grants no `cancel` capability.
- `ClientSubagentSession.cancel()` throws `IllegalStateException` ("doesn't allow cancel") for an unclosed session
  too.
- The first argument of `assertFailsWith` is the assertion's failure message, not an expected exception message.

Every other assertion in the test, the unconnected updates, `getSession` and `assertReloadRegisters`, depends only
on the detach. So the half of bug 1 that this change is about is untested: the suspending settle in a cancelled
caller under `NonCancellable`. If the `finally` were dropped, the test would still pass.

**Suggested direction.**
- Announce the child with a cancel capability and assert `!childSession.canCancel` (or the "is closed" message).
- Add a not-yet-opened subagent, for example one whose operations factory is held, with an agent request waiting on
  it. Assert that it fails with `Session … closed` and that its queue reaches the global handler, after the cancelled
  `close()` ends.

### 3. should-fix: there is no control case for a cancelled close that doesn't remove the tree

- Where: `acp/src/jvmTest/kotlin/com/agentclientprotocol/client/ClientSubagentCloseTest.kt:628`; the contract is in
  `acp/src/commonMain/kotlin/com/agentclientprotocol/client/ClientSession.kt:103-109`
- Confidence: confirmed by reading (no such test in `ClientSubagentCloseTest`).

**Problem.** The new `### Cancellation` KDoc promises: "A successful response that arrives later, or an error,
`-32002` included, removes nothing, and the session can be closed again." Nothing tests it. AGENTS.md asks for "a
control case that differs only in the setting under test".

**Suggested direction.** Add the same scenario with the cancel answered by `-32800` (the usual answer). Assert that
the tree stays registered and keeps delivering, and that a second `close()` sends again and removes it. If finding 1
is fixed in `Protocol`, also cover "success after the timeout removes nothing" there.

### 4. should-fix: the general hook rule in AGENTS.md and `Protocol` KDoc now contradicts the close's use

- Where:
  - `AGENTS.md:171` ("…so the caller's failure path must undo what the hook did")
  - `acp/src/commonMain/kotlin/com/agentclientprotocol/protocol/Protocol.kt:184-186` ("…so the caller's failure path
    must undo it")
- Confidence: confirmed by reading.

**Problem.** The close's failure path deliberately finishes what the hook did instead of undoing it. The new v1 client
bullet at `AGENTS.md:203` and the comment at `ClientSessionImpl.kt:146-150` say so, but the shared rule a future
reader checks first still says "must undo". The two rules disagree. A later change could "fix" the close to undo the
detach and reintroduce bug 1.

**Suggested direction.** Phrase the shared rule as "must undo or complete what the hook did", in both places. The
choice depends on whether the counterpart has acted on the request: an opening undoes, a close completes.

### 5. nit (design): the close choreography is spread over four lambdas, and a registry type leaks into `ClientSessionImpl`

- Where:
  - `acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionImpl.kt:47-50, 143-163`
  - `acp/src/commonMain/kotlin/com/agentclientprotocol/client/Client.kt:88-107`
- Confidence: confirmed by reading.

**Problem.** `ClientSessionImpl` now holds `closeTarget`, `markClosing`, `detachClosed` and `settleClosed`, and it
carries `ClientSessionRegistry.DetachedTree` across a plain `var`. The obligation "every detach must be settled" is
split three ways:
- the registry (`detachSessionTree` KDoc: "must pass the result to `settleSessionTree`");
- `Client` (the elicitation cleanup);
- `ClientSessionImpl` (the `finally`).

The test fakes then have to build `DetachedTree(emptySet(), emptyList())`
(`ClientSubagentSessionTest.kt:729`, `ClientSessionRegistryTest.kt:779`). The opening side keeps its whole
choreography, hook and failure path alike, in one function, `Client.openSession`, with a
`request: suspend (onResponse) -> R` parameter.

**Suggested direction.** Mirror that: one `Client.closeSession(holder, send: suspend (onResponse: () -> Unit) -> R)`
(or one `close` lambda passed to `ClientSessionImpl`) that owns `closeTarget`/`markClosing`/detach/settle. This keeps
`DetachedTree` private to `Client` and the registry. It is also the natural home for the handoff atomic of finding
1's local alternative.

### 6. nit: the elicitation cleanup scans the whole store once per removed id, now on the read loop

- Where: `acp/src/commonMain/kotlin/com/agentclientprotocol/client/Client.kt:101-105`;
  `ElicitationSessionStore.removeBySession` at `client/internal/ElicitationSessionStore.kt:39-41`
- Confidence: confirmed by reading (cost); impact plausible.

**Problem.** Each id does a full-map `removeAll` CAS, over up to `MAX_ELICITATION_ENTRIES = 10_000` entries. That
cost moved from the caller into the response hook, which holds back every later message of the connection.

**Suggested direction.** Add one `removeBySessions(ids: Set<SessionId>)` CAS, or keep this cleanup in the caller's
settle. The latter is harmless for correctness: elicitation entries only route `elicitation/complete` and are keyed by
id, and the ids are already gone from the session map.

### 7. nit (plausible, pre-existing): "a close called from one keeps its response" holds only if the settle doesn't suspend after cancelling

- Where: `acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionRegistry.kt:332-350`;
  `AGENTS.md:203`
- Confidence: plausible.

**Problem.** When `close()` runs inside a subagent opening's `notify`, the settle's
`(replaced as? Running)?.job?.cancel()` cancels the caller's own job. Then `withContext(NonCancellable)` runs
`failHolder` drains for not-yet-opened siblings. If such a drain suspends, for example a suspending
`GlobalSessionUpdateHandler`, the resumption out of `withContext` is cancellable for the now-cancelled outer job. The
`finally` then throws `CancellationException` and replaces the response. The old code had the same order, so this
isn't a regression, but the new AGENTS.md sentence states the guarantee unconditionally.

**Suggested direction.** Either:
- skip cancelling the job that is the caller's own (`currentCoroutineContext()[Job]` or its ancestors), or cancel it
  last after the drains; note that the drains must still follow the cancellation of the other openings;
- or weaken the AGENTS.md sentence.

### 8. nit: formatting breaks in the diff

- Where:
  - `acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionImpl.kt:76`: the closing brace of
    `_configOptions by lazy` lost a space (`   }`). This is an accidental edit outside the goal. Revert it.
  - `acp/src/commonTest/kotlin/com/agentclientprotocol/client/internal/ClientSessionRegistryTest.kt:780`:
    `settleClosed = {},` is indented 8 spaces instead of 12.
- Confidence: confirmed by reading.

### 9. nit: the new test helper is inserted between `assertClaimable`'s KDoc and `assertClaimable`

- Where: `acp/src/commonTest/kotlin/com/agentclientprotocol/client/internal/ClientSessionRegistryTest.kt:788-797`
- Confidence: confirmed by reading.

**Problem.** Two KDocs now stand back to back. The "Asserts that [id] left the session map…" KDoc is dangling, and
`assertClaimable` has lost its documentation.

**Suggested direction.** Move `removeTree` (with its KDoc) above that KDoc block, or below `assertClaimable`.

## Assessments of the programmer's notes

**Moving the job cancellation to the settle is coherent with AGENTS.md.**
- The "first stop" is the hook's `markOpeningStopped`. The decision is taken from the replaced state, carried in
  `StoppedSubagent.replaced` and acted on only by the settle.
- `markOpeningStopped`'s own KDoc ("without cancelling a running one") already allowed this split.
- Between the hook and the settle, a `Running` opening keeps delivering only items queued before the response, since
  later ones go to the global handler. It can no longer complete or fail its holder, because `claimCompletion` and
  `failSubagentTree` see `Stopped`.
- The cost is finding 1: the settle obligation now lives in an unshared value that can be lost.
- `stopSettles` is a good extraction. `stopOpening` stays correct for `failSubagentTree`.

**Possible race.** It is real; see finding 1. The opening hooks guard against it with snapshot state (call tokens,
`RootState.Claimed`). The close hook has no such guard. The best fix is the `Protocol` guarantee. If that is out of
scope for this slice, use a handoff atomic in the close path.

**Indentation.** It is a formatting break; see finding 8.

**Names.** `DetachedTree`, `StoppedSubagent`, `detachSessionTree`, `settleSessionTree` and `stopSettles` describe the
lifecycle well, and the nested-class placement matches `CloseTarget`. `detachClosed` and `settleClosed` are fine as
names, but the four-lambda shape is the weaker part; see finding 5.

**Test level.** The two new tests belong in `jvmTest`: the first needs a dedicated single-thread executor to hold the
caller, and it is a deterministic, sound regression for bug 2 that fails on the old code. The registry-level tests
were adapted through a `removeTree` helper, which is fine. What is missing is coverage of the settle half of bug 1
(finding 2), a control case (finding 3), and, if `Protocol` is fixed, a protocol-level test of the timeout race.

## Follow-ups (out of scope)

- The v2 `ClientSession.close()` (`acp/src/commonMain/kotlin/com/agentclientprotocol/client/v2/ClientSession.kt:153-169`)
  has both bugs in the same shape:
  - `onClosed()` and `markEnded()` run after the response, so a cancelled close that the agent answered during the
    grace wait keeps the session registered;
  - updates handled between the response and the caller's resume still reach its inbox.

  AGENTS.md asks to check both paths when they can diverge; this deserves its own slice.
- `-32002` still detaches in the caller, so updates handled between that error and the caller's resume still reach
  the tree (bug 2 for `-32002`). The design accepts this, but the public KDoc at `ClientSession.kt:75-77` says "When a
  successful response arrives, before the client handles any later message…". Consider stating explicitly that the
  read-loop timing applies to a success response only.
