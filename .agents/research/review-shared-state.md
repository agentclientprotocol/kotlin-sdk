# Review: the `### Shared state` rule in the v1 runtimes (`23e86ce..c5afd13`)

## Overview

- blocker: 0
- should-fix: 2
- nit: 2

The product commits do what the milestone says. Every rule now has one atomic. The CAS lambdas in v1 and common code
are pure: they only allocate, throw to reject, or build a `Lazy` holder at most once. The two locks
(`SubagentSessionWrapper.lock`, and the `liveDelivery` mutex, which suspends) hold only sends or suspending
deliveries. Deferreds and jobs are completed or cancelled after the deciding write. No `.api` dump changed over the
range, and `apiCheck` passes. The decisions listed in the brief match the code: C2, #2/#3, #12 "each", #19, sample
option A, the agent-only replay fix, the plain fields in `SubagentPendingPermissions`, and #13 option B.

I traced these paths and found no defect in them:
- client opening, claim, answer, end of call and speculative reap;
- close, fail cascade and subtree removal;
- one `Opened` marker per subagent;
- permission races (exactly one answer per request);
- live delivery order and the turn's wait for it;
- agent held cancels, replay window, prompt `Cancels`.

The findings are one public KDoc that the replay fix made wrong, and missing tests for half of that fix.

---

## 1. should-fix: the public replay KDoc contradicts the replay fix's "closing" behaviour

**Where:** `acp/src/commonMain/kotlin/com/agentclientprotocol/agent/AgentSubagents.kt:159-163` (class KDoc, `### Replay`).
The behaviour it describes is in `acp/src/commonMain/kotlin/com/agentclientprotocol/agent/internal/RootSessionWrapper.kt:108-117`.

**Defect:** The KDoc says that until the transport has accepted the load response, "every update sent for them is
history ... a cancel grant is never in effect". Since `cee1b06`, a `SubagentUpdate` whose `notify` starts after
`replayHistory` returns and before the response is queued no longer counts as history. It suspends until the window
closes, then goes out live, and a grant in it takes effect. The public docs also don't say that a subagent's
`client.notify(SubagentUpdate)` can now suspend until the load response is queued, or that this wait never ends for a
request batched with the load (the known limitation, which is documented only in the internal `startSubtreeUpdate`
KDoc).

**Scenario:** During `replayHistory`, the app announces a child and starts a coroutine on `Dispatchers.IO` that sends
`SubagentUpdate(child, capabilities = cancel)`. If that send starts after `replayHistory` returns, but before
`onResponseQueued`, it waits and then goes out after the response. `isCancelGranted` becomes `true`, and a later
`session/cancel` for the child reaches `AgentSubagentSession.cancel()`. The public contract says that grant is history
and never in effect, so an app written against the docs expects the cancel to be ignored. The KDoc also gives no hint
that the `notify` call can block until the response is queued.

**Confidence:** confirmed by reading (`startSubtreeUpdate` returns `false` after `first { it == null }`, and
`sendOnParentStreamLocked(isLive = true)` applies the grant).

**Suggested fix:** In `### Replay`, say that history ends when `AgentSession.replayHistory` returns. A child's
`SubagentUpdate` sent after that and before the response is queued waits for the response and is live. Add one
sentence on the batched-request limitation, for example in the KDoc of `AgentSubagentContext.client` or of
`AgentSession.replayHistory`.

---

## 2. should-fix: no tests for the second half of the replay fix (the wait while closing, and its release on a failed load)

**Where:**
- `acp/src/commonMain/kotlin/com/agentclientprotocol/agent/internal/RootSessionWrapper.kt:108-117` (`startSubtreeUpdate`, `closing` branch);
- `RootSessionWrapper.kt:135-141` (`endReplay`: "A failed load closes it after removing this root, so the sends waiting for it fail");
- `acp/src/commonMain/kotlin/com/agentclientprotocol/agent/Agent.kt:419-427` and `:435-440` (the `endReplay()` calls on the two failure paths).

**Defect:** `cee1b06` adds one test,
`a grant whose send starts in the replay window precedes the load response, however late the transport takes it`.
It covers only a history send that is in flight when the handler starts waiting. Nothing tests either of these:
- a send that starts after `awaitHistoryUpdates` has set `closing` waits for the window, follows the response, and counts as live;
- a send that waits while `closing` fails when the load fails, through the `endReplay()` calls added in the catch block and in `onCompletion`.

AGENTS.md requires failure, cancellation and cleanup tests for lifecycle code. I checked: no test file references
this path (`grep` for the new members finds only build output).

**Scenario:** Two regressions would pass the whole suite:
- A change that makes `startSubtreeUpdate` count a send as history while `closing` reintroduces the original bug (a history grant after the response).
- A change that drops `sessionWrapper.endReplay()` from the `catch` in `createSession` leaves a child's `notify(SubagentUpdate)`, started during `closing`, suspended forever when `awaitHistoryUpdates` is cancelled or the load fails. The app's coroutine hangs, and so does the subagent's factory if the factory sent it.

**Confidence:** confirmed by reading.

**Suggested fix:** Add two `AgentSubagentsTest` cases. Hold the load response in the test transport's `onSend` (it
already supports blocking a send), so the window stays `closing`:
- Send a grant from another thread. Assert that it arrives after the response and that `isCancelGranted` is `true`.
- Make the load fail while such a send waits: cancel the handler, or make the response's mapping throw. Assert that the waiting `notify` fails with `IllegalStateException` within a timeout and doesn't hang.

---

## 3. nit: `ClientSessionRegistry.isOpen` decides from two sources while the snapshot already holds the answer

**Where:** `acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionRegistry.kt:241`, used by
`acp/src/commonMain/kotlin/com/agentclientprotocol/client/internal/ClientSessionImpl.kt:132-135`.

**Defect:** `isOpen` reads `_sessions.value.owns(root)` and then `root.isFailed`, which is the holder's deferred.
Since C2, the snapshot records `RootState.Failed` in the same update that starts the cascade. `root.isFailed` turns
`true` only after `failAndDrainQueue` has run the global handler (app code) for every queued update. In that window,
`isOpen` returns `true` for a root that has failed. The rule says "Decide from one `value` load. If a decision needs
two atomics, a rule connects them: fold them." The line predates the milestone, but the milestone added the folded
state and left this read alone.

**Scenario:**
1. The app keeps the `ClientSession` it gets from `clientSession` inside `notify(SessionEvent.Opened)`.
2. A queued update delivered right after the marker throws in `notify`, so `completeOpening` fails and `endOpeningCall` runs `failRootTree`.
3. While the drain is calling a slow `GlobalSessionUpdateHandler`, another coroutine of the app calls `close()` on the kept session.
4. `isOpen()` returns `true`, so the client sends `session/close` for a session whose opening failed, removes the tree early, and returns success. The KDoc and AGENTS.md say this call throws "failed to open".

**Confidence:** plausible. The interleaving needs app code that escapes the opening; I didn't run it.

**Suggested fix:** Answer from one snapshot: open (owned and not `Failed`), failed, or gone. For example, return a
small enum from the registry, so `ClientSessionImpl.close` throws for a `Failed` root even before its drain finishes.

---

## 4. nit: a replayed child's own-stream updates still race the load response

**Where:** `acp/src/commonMain/kotlin/com/agentclientprotocol/agent/internal/SubagentSessionWrapper.kt:291-297`
(`sendOnOwnStream`), next to the counted `sendOnParentStream` at `:302-309`.

**Defect:** The fix counts and orders only `SubagentUpdate`s on the parent's stream. An update on the child's own
stream (`agent_message_chunk`, `tool_call`, ...) sent from another coroutine while the replay ends can still reach the
transport after the load response. No SDK state depends on it, so the agent's tracking stays right. But the AGENTS.md
v1-agent bullet still says "everything sent for the subtree is history until the transport has accepted the
response".

**Scenario:** A replayed child's history chunk, sent from an app coroutine during `replayHistory`, reaches the client
after the root's answer. The client delivers it after the child's `Opened`, as a live update, so a UI that splits
history from live shows it as new output.

**Confidence:** plausible, by reading. The brief accepted an agent-only fix scoped to the grant/state race, so treat
this as a follow-up unless it was already weighed.

**Suggested fix:** Either count own-stream sends of a replaying subtree in the same `ReplayWindow`, or narrow the
AGENTS.md bullet and the `### Replay` KDoc to the parent-stream `SubagentUpdate`s that the SDK tracks.

---

## Verified

- `./gradlew :acp:jvmTest :samples:kotlin-acp-client-sample:test :acp-integration-test:jvmTest :acp:apiCheck --continue`: exit 0.
- `./gradlew apiCheck`: all modules, exit 0. `git diff 23e86ce..c5afd13 -- '*.api'` is empty, so there was no public signature change.
- `:acp:jvmTest --rerun` for `AgentSubagentsTest`, `ClientSubagentSessionsTest`, `ClientPromptTurnTest` and `ClientSessionRegistryTest`: 3 times, all green, no flake seen.
- I read the full diff of every product file in the range and the current versions of `ClientSessionRegistry`, `ClientSessionHolder`, `RootSessionHolder`, `SubagentSessionHolder`, `PendingPermissions`, `ClientSubagentSession`, `ClientSessionImpl`, `RootSessionWrapper`, `SubagentSessionWrapper` and the `Agent.kt` session table. I checked the AGENTS.md "Shared state", "v1 agent" and "v1 client" bullets against the code; apart from finding 4, they match.
- I found no reference to `.agents/` in product code, no single-line KDoc, no consecutive `//` lines, and no stale references to the removed symbols (`lateDeliveries`, `claimForOpening`, `startClosing`, `isCancelRequested`, `startAfterReplay`, the latch).
- The new tests use deferreds, channels and test dispatchers, not sleeps. `withTimeout` serves only as a hang guard. Blocked drains and factories are released in `finally`. The replay regression test fails for the original reason: with the old code the response is sent while the grant is held in `onSend`.

## Not verified

- I didn't run the full `./gradlew check`, so the JS, Native and `build-logic` tasks didn't run.
- I didn't reproduce the interleavings in findings 3 and 4.
- I didn't run any stress or multi-threaded repetition beyond the 3 reruns, so rare orderings in the `liveDelivery` mutex handoff and the replay window are reasoned about, not tested.
