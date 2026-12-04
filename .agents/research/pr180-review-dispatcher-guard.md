# PR #180 review comment #2: should `Protocol` reject a dispatcher in `additionalContext`?

**Sources checked:** this repo @ `152924f` (branch `eugenethedev/subagents-stack/05-protocol`), `origin/master` @ `7ff355a`, `eugenethedev/subagents` (final code). No upstream ACP or Rust SDK sources: ACP does not define how an SDK dispatches handlers, so this is SDK-internal.
**Confidence:** high. Every claim below comes from code and tests in this repo.

## Answer

The comment is right that nothing enforces the rule, but adding `require` is the wrong fix. A dispatcher in `additionalContext` is part of the public API. Master already honored it, the KDoc documents what it costs, and two existing tests pass a dispatcher on purpose. The dispatcher only takes away ordering for the handler that asks for it. Other handlers keep their order, and no SDK runtime passes a context. A `require` would break legitimate public callers and those two tests, and it would protect no SDK invariant. **Recommendation: don't add the guard.** Reply on the PR with pointers to the existing KDoc. Optionally, add one sentence to the KDoc saying the loss applies only to that handler.

## Details

### How `additionalContext` is applied (HEAD)

- Requests: `setRequestOutcomeHandlerRaw` stores `RequestHandler(additionalContext, handler)` (`Protocol.kt:332-338`, `:708-711`). `handleRequest` enters it with `withContext(JsonRpcRequestContextElement(request) + handler.context)` (`Protocol.kt:535`). The comment at `Protocol.kt:533-534` already handles a cancellation "at the boundary of the handler's dispatcher", so the code expects a dispatcher here.
- Notifications: `setNotificationHandlerRaw` wraps the handler in `withContext(additionalContext)` (`Protocol.kt:345-349`).
- Both start on `handlerScope`, which uses the single-thread `handlerDispatcher` (`Protocol.kt:70-73`, `:448`, `:497`). The read loop gives a notification handler one turn with `withContext(handlerDispatcher) {}` (`Protocol.kt:451`).

### What a dispatcher breaks

- **The ordering of that one handler.** `withContext` with a different interceptor dispatches before the body runs. The handler suspends at once, and the read loop moves on. So later messages, including responses and their hooks, can be handled before this handler's first part. `ReadLoopOrderingTest.kt:329-347` (`aDispatcherInTheAdditionalContextLetsAFollowingResponseOvertakeTheHandler`) asserts exactly this.
- **Nothing shared.**
  - Other handlers still start on the one handler thread, in arrival order. The dispatched handler leaves that thread, so it doesn't hold it up either.
  - The race reasoning in `cancelByCounterpart` (`Protocol.kt:666-670`) still holds. After `withContext` returns, `handleRequest` is back on `handlerDispatcher`, and `ensureActive` and `slot.response.complete` run there without a suspension (`Protocol.kt:539-542`).
  - The response hooks run in the read loop (`Protocol.kt:604-610`), so the handler's dispatcher doesn't affect them.
- *Hypothesis, not verified by a test:* with `Dispatchers.Unconfined`, a continuation resumed by `handleResponse` (`Protocol.kt:610`) would run inline in the read loop and could stall it. App code can cause the same stall without `additionalContext`, and master behaves the same.

### Who passes `additionalContext`

- Production code on HEAD and on `eugenethedev/subagents`: **no caller passes one.** That covers the agent and client runtimes, v2, the Ktor modules, samples and e2e. Every runtime registration takes the default `EmptyCoroutineContext`, for example `Agent.kt:121-296` on `eugenethedev/subagents`. The only places that forward it are the typed extensions (`RpcMethodsOperations.extensions.kt:97`, `:116`, `:135`, `:155`).
- Tests that pass a dispatcher on purpose:
  - `BatchProtocolTest.kt:775-791` (`cancellationBeforeHandlerEntryDoesNotStrandBatch`) uses a custom `CoroutineDispatcher` to hold handler entry, and so tests cancellation at the dispatcher boundary. It has been on master since before this PR.
  - `ReadLoopOrderingTest.kt:329-347` (above).

### Public API and history

- `additionalContext: CoroutineContext = EmptyCoroutineContext` is a parameter of the public `RpcMethodsOperations` interface (`RpcMethodsOperations.kt:33-37`, `:47-53`, `:70-74`) and of the public typed extensions (`RpcMethodsOperations.extensions.kt:92-157`). It appears in `acp/api/acp.api:775-777` and `:810-825`. `setNotificationHandlerRaw`, `setRequestHandlerRaw` and the typed `setRequestHandler`/`setNotificationHandler` are stable. Only `setRequestOutcomeHandler*` is `@UnstableApi`.
- Master honors a dispatcher in the same way: `withContext(additionalContext)` in both wrappers (`origin/master:Protocol.kt:305-317`, `:326-330`), and its comment mentions the dispatcher boundary (`:312`). This PR only moved the request side into `handleRequest`'s single `withContext`.
- The KDoc already states the limitation: `RpcMethodsOperations.kt:29-30` (requests), `:66-68` (notifications, with the reason), and `RpcMethodsOperations.extensions.kt:148`. AGENTS.md puts the rule on code "that relies on this", which today means only the SDK's own registrations.

### Alternatives

| Option | Verdict |
|---|---|
| `require(additionalContext[ContinuationInterceptor] == null)` at registration | Rejected. It breaks a documented, tested, stable public behavior and both tests above, and it guards no SDK invariant. The key also matches every `ContinuationInterceptor`: test dispatchers, `Unconfined`, custom interceptors. So it would reject legitimate uses such as running a blocking handler on `Dispatchers.IO`. |
| Strip or ignore the interceptor (`additionalContext.minusKey(ContinuationInterceptor)`) | Rejected. It silently changes where user code runs. That is worse than failing, and it also breaks both tests. |
| Enforce only in the runtimes' own registrations | Pointless. They pass nothing, and the parameter defaults to `EmptyCoroutineContext`. |
| Debug assertion | Not available in common code. `assert` is JVM-only, and it would still contradict the documented contract. |
| KDoc only (status quo, optional wording) | **Chosen.** It is already documented in three places. Optionally add to `RpcMethodsOperations.kt:66-68`: "Only that handler loses the guarantee; other handlers keep their order." |

## SDK implications

- No change is needed. If the optional KDoc sentence is added: edit `acp/src/commonMain/kotlin/com/agentclientprotocol/protocol/RpcMethodsOperations.kt` only. There is no code change and no API dump change, because KDoc doesn't appear in `.api`. No new test is needed: `ReadLoopOrderingTest.kt:329` already pins the behavior.
- If a guard were added anyway, it would be a breaking behavior change in stable public API. It would need `BatchProtocolTest.kt:775` and `ReadLoopOrderingTest.kt:329` removed or rewritten, and a release note. The `.api` dump would not change, which hides the break from `apiCheck`.

## Discrepancies

None between the code, the KDoc and AGENTS.md. The reviewer's premise that "nothing enforces that" is correct, but enforcement was never part of the contract.

## Open questions

- Adjacent and unguarded, for the orchestrator to route if wanted: a `Job` in `additionalContext` would make `withContext` parent the handler body to that job instead of the handler job. A counterpart `$/cancel_request` (`Protocol.kt:672`) and `Protocol.close` would then not reach the body. This is the same on master. It is out of scope for comment #2. If the team wants any guard, `require(additionalContext[Job] == null)` would be easier to defend than an interceptor check, because no legitimate use of a foreign `Job` comes to mind. That is still a behavior change and needs its own decision.
