# PR #180 review comment #1: do the ordering tests catch `parallelism > 1`, and should we add a deterministic overlap test?

**Sources checked:** this repository @ `152924f` (branch `eugenethedev/subagents-stack/05-protocol`); `eugenethedev/subagents` has the same `handlerDispatcher` and barrier (`Protocol.kt:70`, `:451`). No upstream ACP or Rust sources are needed: this is an SDK guarantee that ACP doesn't define.
**Confidence:** high. I mutated a throwaway `git archive` copy in `/tmp` (since deleted; this checkout was never touched) and ran the tests hundreds of times.

## Answer

The comment is partly right. Only the test it is anchored on, `notificationHandlersRunTheirSynchronousPartsInArrivalOrderWithoutWaitingForEachOther` (`ReadLoopOrderingTest.kt:255`), "mostly still passes" with `parallelism = 2`: it failed in 0 to 2% of runs. The two tests after it fail most of the time:

- `notificationHandlerRunsUntilItSuspendsBeforeAFollowingResponseIsHandled` (`:283`) failed in about 96% of warm runs.
- `requestHandlerRunsUntilItSuspendsBeforeAFollowingNotificationIsHandled` (`:303`) failed in about 65% of warm runs, and in 100% of cold runs.

So the class went red in every one of 19 cold runs with `parallelism = 2`, and in every run with plain `Dispatchers.Default`. Even so, every one of these catches is a race that a run can win. None of them fails deterministically. A test that blocks the first handler inside its synchronous part does fail deterministically when handlers overlap. It is never red on correct code, and it caught 40 out of 40 overlaps under each mutation. It costs one bounded wait, and nothing can replace that wait. **Recommendation: fix it by adding that one test.** It is small, it pins the property that the `parallelism = 1` KDoc (`Protocol.kt:60-69`) admits no test checks, and it doesn't touch product code.

## Requirements

ACP doesn't define handler ordering. This is an SDK guarantee, so the only tier is "SDK contract".

| # | Requirement | Tier | Binds | Stable/unstable | Citation |
|---|---|---|---|---|---|
| 1 | Handlers start in arrival order. Each runs until its first suspension or return before any later handler starts. | SDK contract | both runtimes (`Protocol`) | both | `AGENTS.md:157`; `RpcMethodsOperations.kt:25-30`, `:57-62` |
| 2 | A notification's first part runs before the next message, a response included. | SDK contract | both | both | `RpcMethodsOperations.kt:57-60`; `Protocol.kt:447-452` |
| 3 | Handler remainders may interleave with later handlers, at suspension points. | SDK contract (permission) | both | both | `RpcMethodsOperations.kt:60-62` |
| 4 | Handlers "run one at a time on a single thread". This is mutual exclusion of all handler-dispatcher code, not only first parts. | SDK class KDoc | both | both | `Protocol.kt:44-47` |
| 5 | None of the above holds if `additionalContext` contains a dispatcher. | SDK contract | both | both | `RpcMethodsOperations.kt:29-30`, `:64-66` |

## Details

### How handlers are started

`handlerDispatcher = Dispatchers.Default.limitedParallelism(parallelism = 1)` (`Protocol.kt:70`) is the dispatcher of `handlerScope` (`:72-73`). The read loop runs in `scope`, on the parent's dispatcher, which is `Dispatchers.Default` in tests (`ProtocolTestSupport.kt:64`), at `Protocol.kt:157-160`.

- **Notification.** `handlerScope.launch { … }`, then `withContext(handlerDispatcher) {}` (`:448-451`). The empty block is a barrier: it queues on the same single-worker FIFO behind the handler. The read loop therefore resumes only after the handler has suspended or returned. Ordering needs both the barrier and `parallelism = 1`.
- **Request.** A lazy `handlerScope.launch`, then `start()` (`:497`, `:521`), with no barrier. The read loop moves on at once, which is why a response may overtake the request handler. Ordering against later handlers comes from `parallelism = 1` alone.
- **Response.** Handled inline in the read loop (`:454`, `:597-625`).

### Scope of the guarantee

With `parallelism = 1`, everything on `handlerDispatcher` is mutually exclusive: first parts, resumed parts, the code after `withContext` in `handleRequest` (`:539-542`), and `afterResponse` (`:565`). So "two handlers run at the same time" never happens on a single thread.

- The public contract (`RpcMethodsOperations.kt:57-62`, `AGENTS.md:157`) promises only first-part ordering, and lets remainders "interleave".
- The class KDoc (`Protocol.kt:44-45`) claims the stronger property.
- `IncomingRequest.cancelByCounterpart` relies on the stronger property (`Protocol.kt:666-670`, "Both run on the one handler thread"). The reply completion that it races against runs after the handler's `withContext` returns, which can be a resumed part.

### Empirical results (throwaway copy, mutation of `Protocol.kt:70` only)

The warm runs are 200 iterations in one JVM. The candidate tests are the ones sketched below, at 20 iterations each.

| Test | p=1 (as is) | p=2 | `Dispatchers.Default` |
|---|---|---|---|
| `:255` notif→notif | 0/200 | 4, 4, 0 /200 | 148, 145 /200 |
| `:283` notif→response | 0/200 | 193, 194, 192 /200 | 200, 200 /200 |
| `:303` request→notif | 0/200 | 116, 135, 148 /200 | 26, 51 /200 |
| `:329` dispatcher in context | 0/200 | 0 | 0 |
| `:75` hook before notification | 0/200 | 0 | 0 |
| candidate notif→notif (blocking) | 0/20 | 20/20 | 20/20 |
| candidate request→notif (blocking) | 0/20 | 20/20 | 20/20 |

In cold single runs of the class with p=2 (19 runs), the class failed every time. `:303` failed in every run, and `:283` failed in about half of them. The failure messages were `expected:<[request, notification]> but was:<[notification]>` and `expected:<[notification, hook]> but was:<[hook]>`. The same class with `Dispatchers.Default` failed 3 out of 3.

### Deterministic overlap test (verified sketch)

```kotlin
@Test
fun aHandlerBlockedInItsSynchronousPartKeepsTheNextHandlerFromStarting() = test { protocol, transport ->
    val firstEntered = CompletableDeferred<Unit>()
    val releaseFirst = CountDownLatch(1)
    val secondEntered = CompletableDeferred<Unit>()
    protocol.setNotificationHandlerRaw(rawNotification) { notification ->
        when (notification.params!!.jsonPrimitive.content) {
            "first" -> { firstEntered.complete(Unit); releaseFirst.await() } // blocks, never suspends
            "second" -> secondEntered.complete(Unit)
        }
    }
    transport.receive(rawNotification("first"))
    transport.receive(rawNotification("second"))
    firstEntered.await()
    try {
        // Only an overlapping handler can end this wait, so it runs out its bound when the guarantee holds.
        assertNull(withTimeoutOrNull(200.milliseconds) { secondEntered.await() })
    } finally {
        releaseFirst.countDown()
    }
    secondEntered.await()
}
```

The request→notification variant has the same shape: a request handler that blocks on the latch, and a notification as the second message. It covers the path without a barrier. Both variants were verified, and the table above shows the results.

- **Determinism.** It never false-fails. With one worker, the second handler cannot start while the first one occupies it. With more than one worker, the second handler starts within microseconds. It would be missed only if starting it took longer than the bound, and that gives a false pass, never a flake. The bound is unavoidable, because the test proves that something did *not* happen. On a single thread, the read loop is parked at the barrier (or the worker is taken), so there is no positive event to wait for instead. That fits the testing rule in `AGENTS.md`, "avoid sleeps when a channel … can express the condition deterministically": here none can.
- **No deadlock.** The blocking handler occupies only the handler worker. The read loop is suspended in `withContext`, not blocked, and the test thread (`runBlocking`) is separate. The `finally` releases the latch, so a failing assertion can't hang the run. The whole thing is inside `test {}`'s 5 s `withTimeout` (`ProtocolTestSupport.kt:63`).
- **Scope.** It checks exactly the documented guarantee: a handler that hasn't suspended or returned keeps later handlers from starting. Blocking counts as "not yet suspended". It doesn't depend on a resumed part being exclusive.

## SDK implications

- The new test belongs in `acp/src/jvmTest/.../protocol/ReadLoopOrderingTest.kt`, next to `:255`. It is JVM-only because of `CountDownLatch`, which the file already imports (`:15`).
- The comment at `Protocol.kt:63-68` says that raising the parallelism "would not fail those tests". That remains true of the barrier users in `BatchProtocolTest.kt:25-31` and `AgentTest.kt:183-189`. Once the test lands, the comment could name the one test that does fail. Updating it is optional.
- No product code changes, no API dump changes, no stable/v2 split: `Protocol` is shared.

## Discrepancies

- The reviewer says "these tests would mostly still pass". The measurements show that only `:255` mostly passes. `:283` and `:303` mostly fail, but probabilistically.
- `Protocol.kt:44-45` says handlers "run one at a time on a single thread", which is mutual exclusion of everything. `RpcMethodsOperations.kt:60-62` and `AGENTS.md:157` promise only first-part ordering. The implementation provides the stronger property, and `Protocol.kt:666-670` relies on it.

## Open questions

- Should the stronger property, that resumed handler parts are mutually exclusive too, be promised and tested? `cancelByCounterpart` depends on it (`Protocol.kt:666-670`), but the public KDoc doesn't promise it. A second blocking test could pin it: block in a resumed part instead of the first part. That is a contract decision for the orchestrator or the user, not for this comment.
