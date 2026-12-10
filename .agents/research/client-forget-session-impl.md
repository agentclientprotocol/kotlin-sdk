# What would a client-only `forgetSession` have to do in the v1 client, and what can it reuse?

**Sources checked:** this repo, branch `eugenethedev/subagents` @ `c49a449`, and `origin/master` @ `9c40bea`;
agent-client-protocol (spec) @ `e77d2c9` (2026-12-09). Rust SDK not checked: the question is about this SDK's
internal session map, and no ACP wire behavior is in question (see Open questions).
**Confidence:** high for Q1, Q2, Q3, Q6, which I read directly from the code. Medium for the race analysis in
Q4/Q5, which is reasoning over code, not tests. One adjacent finding is labeled as a hypothesis.

All paths below are relative to the repo root unless they name the spec repo. `C` = `acp/src/commonMain/kotlin/com/agentclientprotocol/client`.

## Short answers

1. **Master.** A second factory `loadSession`/`resumeSession` (or a `newSession`/`forkSession` answered with that
   id) of an id that a factory call had opened **reused the same holder**. The request went out, and the call returned
   a **new** `ClientSessionImpl`, but the holder kept routing everything to the **old** one. Updates, the replay,
   permission requests, fs/terminal/elicitation requests and `getSession` all went to the old object. The new object got
   nothing: its `prompt` flow got only the response, and its `cancel()` answered no pending permissions. If the second
   call failed, nothing changed. A second early (operations) overload, or a mixed factory/operations pair, failed before
   the request, as on the branch. Master had **no** way to drop a session locally: `removeSessionHolder` was internal and
   ran only after a successful `session/close`. A failed close, `-32002` included, left the holder in place.
2. **Branch close path.** A forget can reuse `detachSessionTree` + `settleSessionTree` unchanged, along with the
   elicitation cleanup in `detachClosedSession` and the permission closes from `markClosing`. What depends on a
   `session/close` response is only the timing: the detach in the response hook, on the read loop, and the `-32002`
   detach when the call resumes. A forget has no response, so it detaches at once in the caller. It doesn't need the
   "closing" mark either: if the detach CAS and the permission closes run as one step (detach first, then close the
   permissions of the snapshot it replaced), no child can register in between. `closeTarget` is **not** reusable as-is
   (see 4).
3. **What must be settled.** Permissions: `permissions.close()` on the root and every descendant. In-flight handlers
   are left running, as close does. Elicitation entries: `removeBySessions(removedIds)`. The turn: nothing ends it
   locally today. Subagent openings: the settle. An in-progress opening: reject it, or it leaks (see 4). Later updates:
   the global handler, via the existing map miss. `canCancel`/`cancel`: the settle's `markClosed`. StateFlows: they
   freeze, and nothing needs doing.
4. **Legal states.** With `ClientSession.forget()`, only Answered, Open, Failed and gone are reachable. With an id-based
   forget, Speculative, Claimed and subagent ids are reachable too. A forget should apply to **Open**, and to
   **closing**, which is Open or Answered with `closing = true`. It should be a no-op for gone or Failed. It should
   reject, or carefully define, Speculative, Claimed and Answered. Close and forget race safely: both detaches are
   identity-based, and a second detach removes nothing. However, `closeTarget` would report **CLOSED** for a forgotten
   root, so a later `close()` on the forgotten object returns success without sending anything. That is v2's choice,
   but in v1 it hides the fact that the agent's session is still open. A FORGOTTEN target needs a mark on the holder.
5. **API shape.** `ClientSession.forget()`, or `Client.forgetSession(session: ClientSession)`, is safe against id
   reuse and follows the "acts on its own holder" rule. `Client.forgetSession(id: SessionId)` is not: a stale call
   would drop a session that was reopened under that id. It also reaches every state of the map. A third option is a
   "reopen replaces" pass-through: loading an open id forgets the old tree first. Tradeoffs are below.
6. **v2.** v2 has no such gap. It has no `loadSession`, and `resumeSession` of an open id replaces the open session
   (`C/v2/Client.kt:263-269`). v2 already has an internal local forget, `removeSession` plus `markEnded`
   (`C/v2/Client.kt:640-657`), which `deleteSession` uses.

## Requirements

| # | Requirement | Tier | Binds | Stable/unstable | Citation |
|---|---|---|---|---|---|
| 1 | Clients MUST check `sessionCapabilities.close` before calling `session/close`, and MUST NOT call it without the capability | capability:`sessionCapabilities.close` | client | stable (v1) | spec `docs/protocol/v1/session-setup.mdx:276,293` |
| 2 | Close is idempotent, and the agent SHOULD answer an unknown or inactive session with an empty result | SHOULD | agent | stable | spec `docs/protocol/v1/session-setup.mdx:326-327` |
| 3 | Clients SHOULD treat `-32002` from `session/close` as a successful close | SHOULD | client | stable | spec `docs/protocol/v1/session-setup.mdx:328-329` |
| 4 | Loading or resuming a session that is already active on the connection | not defined | — | — | spec `session-setup.mdx` is silent (grep for "already", "again" finds only line 327 and 360, which is unrelated) |
| 5 | Client-local forgetting of a session | not defined; this is an SDK design choice | client (SDK) | — | no spec text |

Row 1 is the reviewer's case: an agent without `session.close` gives the client no wire way to free an id. The branch
then locks the id until the connection ends (`AGENTS.md:192`, `ClientSessionRegistry.kt:485-491`).

## Evidence

### Q1: Master (`origin/master`)

- Lookup: `getOrCreateSessionHolderOrNull` returns the existing non-failed holder (`master:C/Client.kt:62-89`).
- Claim: `Opener.FACTORY -> opener.compareAndSet(null, FACTORY) || opener.value == FACTORY` (`master:C/ClientSessionHolder.kt:82-85`).
  The KDoc says so explicitly: "a second factory load of an open session keeps its old behavior" (`:76-77`). An
  `OPERATIONS` claim needs a holder with no owner and no session (`:84`).
- A factory load claims before the request (`master:C/Client.kt:710-724`). `newSession`/`forkSession` claim after the
  answer through the same `claimFactorySessionHolder` (`:431`, `:555`, `:686-690`), so they passed through too.
- The second call's `createSession` builds a new `ClientSessionImpl` and calls `drainEventsAndCompleteSession`
  (`master:C/Client.kt:662-680`). That call closes an already closed channel, drains nothing, and its
  `sessionDeferred.complete(session)` returns `false`, which is ignored (`master:C/ClientSessionHolder.kt:87-97`). The
  new object is returned anyway.
- Updates during and after the second load: the queue is closed and the deferred holds the old session, so
  `handleOrQueue` → `deliverToSession` → **old** `session.handleNotification` (`master:C/ClientSessionHolder.kt:160-193`).
  The replay therefore reached the old operations, or the old active prompt.
- Agent requests: `getSessionOrThrow` → `holder.session.await()` → old session (`master:C/Client.kt:795-797`).
  Permissions were raced against the **old** object's `PendingPermissionCancellation` (`master:C/ClientSessionImpl.kt:40,204-212`).
  The new object's `cancel()` and `close()` touched only its own, empty, `pendingPermissions` (`:94-112`).
- `getSession(id)` kept returning the old object (`master:C/Client.kt:788-793`).
- A failed second call: `failSessionHolder` → `failAndDrainQueue` on the shared holder is a no-op. The channel is
  already closed and `completeExceptionally` returns `false` (`master:C/ClientSessionHolder.kt:107-117`). The reap
  skips successfully completed holders (`master:C/Client.kt:847-850`). The old session stayed live.
- The new object's `close()` → `removeSessionHolder(sessionId)` removed the shared holder **by id**
  (`master:C/ClientSessionImpl.kt:103-112`, `master:C/Client.kt:97-103`). After that, the old object's
  `pendingPermissions` were never closed.
- Early (operations) overload on an open id: fails before the request (master test
  `ClientEarlySessionUpdatesTest.kt:406-425`, where the open session was opened with operations, so both overloads fail).
- No local drop on master: the only removal was `removeSessionHolder`, which is `internal` and has one call site, after
  a successful close (`master:C/ClientSessionImpl.kt:110`). An exception from `SessionClose`, `-32002` included,
  skipped it.

So "the old pass-through" never re-bound the session. It sent a second load whose results went to the first object,
and it handed the app a disconnected second object.

### Q2: Branch close path, reuse map

`Client.closeSession` (`C/Client.kt:100-134`):

| Step | Code | Reusable by forget? |
|---|---|---|
| Decide target | `closeTarget` (`ClientSessionRegistry.kt:263-267`) | Partly. Its `null && !isFailed → CLOSED` branch can't tell "closed" from "forgotten". |
| Close permissions | `markClosing` (`:275-290`): CAS sets `closing`, then `permissions.close()` on the root and on `before.descendantsOf(root)` | The permission closes, yes. The `closing` mark only covers the wait for the response (`AGENTS.md:203`). A forget that detaches first doesn't need it, because `registerChild` rejects a child of a gone root (`:453-468`). `markClosing` also `error`s on Speculative/Claimed (`:280`). |
| Send `session/close` | `protocol.sendRequest(..., onResponse = { detachClosedSession })` (`C/Client.kt:120-122`) | No, the forget doesn't send. |
| Detach in response hook | `detachClosedSession` → `detachSessionTree` (`C/Client.kt:140-145`, `ClientSessionRegistry.kt:313-327`) | Yes, unchanged. It doesn't suspend, it is identity-based (`withoutTree` removes the root only if it still owns it, `:179-187`), and "a second call for [root] removes nothing" (`:310-311`). The response-hook timing is specific to close: it guarantees that no message after the response reaches the tree. A forget runs in the caller's coroutine instead, so updates and requests already past the lookup may still land. Close has the same caveat (`C/ClientSession.kt:85-88`). |
| `-32002` → detach on resume | `C/Client.kt:123-130` | Not applicable. |
| Elicitation cleanup | `_elicitationToSession.removeBySessions(detached.removedIds)` (`C/Client.kt:143`) | Yes, unchanged. |
| Settle | `settleSessionTree` (`ClientSessionRegistry.kt:333-352`): cancels `Running` openings, then under `NonCancellable` fails the holders whose stop settled them, or calls `markClosed` | Yes, unchanged. Its failure message is "Session X closed" (`:346`), which would read oddly for a forget. Consider a cause parameter. |

So a forget could be implemented as one non-suspending detach (`detachSessionTree` + permission closes + elicitation
cleanup), followed by `settleSessionTree`.

### Q3: What a forget must settle

| Item | Current mechanism | What forget does / needs |
|---|---|---|
| Pending root permission requests | The handler takes the holder before suspending (`C/Client.kt:157-171`) and races in `answerUnlessCancelled` (`PendingPermissions.kt:33-47`) | `root.permissions.close()` (`:52-54`) answers them `cancelled`. `clearCancellation` never replaces `CLOSED` (`:83`), so a later `prompt()` on the forgotten object doesn't reopen them. |
| Pending subagent permission requests | `SubagentPendingPermissions`, fed at arrival (`ClientSessionRegistry.kt:439-443`) | `close()` on each holder in the detached snapshot's `descendantsOf(root)`, as `markClosing` does (`:288-289`). `answerPending` keeps `CLOSED` (`PendingPermissions.kt:151-153`). |
| Later permission or other requests for the ids | `holderForRequest` → `-32002` when the id is not in the map (`ClientSessionRegistry.kt:371-382`) | Automatic after the detach. If the id is reopened, they go to the new holder, which is correct. The agent sees `-32002` for a session it believes is open. Spec-legal, but worth documenting. |
| In-flight fs/terminal/elicitation handlers | `handleSessionRequest` / `createSessionElicitation`: `awaitSession` then `executeWithSession { ops.call }` (`C/Client.kt:59-80`) | Close doesn't cancel them (`C/ClientSession.kt:85-88`), and no per-session handler-job tracking exists (`Protocol` owns the jobs). A forget would leave them running too. For a subagent that hasn't finished opening, its waiting requests fail through the settle's `failHolder` (`ClientSessionRegistry.kt:626-633`). An Open root's deferred is already complete, so its waiters have already resumed. |
| `ElicitationSessionStore` | `removeBySessions` (`ElicitationSessionStore.kt:39-42`), via `detachClosedSession` | Reuse. A later `elicitation/complete` is then ignored (`C/Client.kt:224-233`). |
| `prompt` in progress | `ClientSessionImpl.prompt` waits for the `session/prompt` response (`internal/ClientSessionImpl.kt:66-102`) | Nothing ends it locally. Its updates go to the global handler after the detach. The flow then emits only the response, which arrives whenever the agent ends the turn. A forget without a send can't stop the agent's turn. Cancelling the collector cancels `sendRequest`, which sends `$/cancel_request` (`C/ClientSession.kt:106-110` describes the same protocol behavior for close). Options: leave it, and document that the app should `cancel()` first if the agent is still reachable. Or end the flow locally, which would need a new hook into `activePrompt`, since none exists today. |
| Subagent openings in `subagentOpeningScope` | `detachSessionTree` → `markOpeningStopped` (`ClientSessionRegistry.kt:320`), then `settleSessionTree` cancels `Running` jobs without joining them (`:339`) | Reuse. As with close, a subagent's `notify` may run after the forget returns (`AGENTS.md:206`). |
| Opening call in progress, early delivery (Speculative/Claimed/Answered) | `openSession` holds the holder across the request (`C/Client.kt:669-707`). `claimedRootOrNull` is read after the request (`:691`). `endOpeningCall` fails only `before.claimedBy(call)`, which reads the map (`ClientSessionRegistry.kt:661-666`, `:138-140`). | Not settled by close's helpers. If a forget detaches a Claimed or Answered root, then either `claimedRootOrNull` misreports "already open" (`:691`), or the opening completes and returns a session that isn't in the map. And if the opening fails afterwards, nothing fails the holder (see the hypothesis in Discrepancies). Recommend rejecting Speculative/Claimed, as `markClosing` does at `:280`, and deciding Answered explicitly. |
| Updates after the forget | `deliverSessionUpdate`: a map miss → `handleUnconnectedSessionUpdate` → `GlobalSessionUpdateHandler` or a debug log (`ClientSessionRegistry.kt:402-416`, `:560-567`) | Automatic. While some other opening call runs, the id gets a speculative holder (`:214-225`), whose updates reach the global handler when the last call ends (`:669-674`). Updates that took the old holder before the detach still reach the old session through `liveDelivery` (`ClientSessionHolder.kt:293-304`). Subagents' queued items go to the global handler via `failAndDrainQueue` (`:172-187`). |
| `ClientSubagentSession.canCancel` / `cancel` | `markClosed` → `closed = true` → `allowsCancel` false, and `cancel()` throws (`C/ClientSubagentSession.kt:98,186-189,240-241`) | Reuse, via the settle (`ClientSessionRegistry.kt:346-348`, `:627`). |
| `currentMode`/`currentModel`/`configOptions` StateFlows | `MutableStateFlow` in `ClientSessionImpl` (`internal/ClientSessionImpl.kt:48-64`), updated only by `trackState` (`:208-222`) | Nothing to settle. They freeze at their last value, and StateFlows never complete. This matches close. |
| `subagents` lists | `sealSubagents` in the detach (`ClientSessionRegistry.kt:318-319`) | Reuse. |
| Methods of the forgotten `ClientSession` object | `prompt`, `cancel`, `setMode`, `setModel`, `setConfigOption` have no ended check (`internal/ClientSessionImpl.kt:66-182`) | After an id reuse they send with the id of the **new** session. The same gap exists after `close()` today, but a forget makes reuse the expected next step. Consider gating them on a forgotten mark, which needs the same mark as Q4. |

### Q4: States and races

Root states (`ClientSessionRegistry.kt:62-88`):

| State | Reachable via `ClientSession` object? | Forget should |
|---|---|---|
| Speculative | No. Only `session/update` creates it (`AGENTS.md:195`). | Reject or no-op. Removing it is harmless to correctness, but it is not "a session the app holds". |
| Claimed | No. `ClientSessionImpl` is built after the answer (`C/Client.kt:696`). | Reject (see Q3, opening row). |
| Answered | Yes, from `notify` during `completeOpening` (`RootSessionHolder.kt:141-156`, run inside `withOpeningCall`, `C/Client.kt:676`). The state becomes Open only in `withoutCall` (`ClientSessionRegistry.kt:193-197`). `ClientSession.kt:119-121` documents that the app can see the object then. | Either reject, or mirror close, which already allows Answered (`:281`) and has the same follow-on risk (see Discrepancies). |
| Open (closing or not) | Yes | Apply. A forget of a closing root also frees an id whose close failed (`AGENTS.md:203`), which is the reviewer's second case. |
| Failed | Yes, during the cascade | No-op. `failRootTree` removes it anyway (`:573-577`). |
| Gone (closed, reaped, forgotten) | Yes | No-op. |

Races with `close()`:
- **Close in flight, then forget.** `markClosing` has run. The forget detaches. The close's response hook then runs
  `detachSessionTree` again: `before.descendantsOf(root)` is empty and `before.owns(root)` is false, so `removedIds` is
  empty and the settle is a no-op (`:313-327`). The close returns the agent's response, which is correct. If the id was
  reopened in between, the identity checks keep the new tree (`:117`, `:161`, `:183`).
- **Forget, then close on the same object.** `closeTarget` sees `stateOf(root) == null` and `root.isFailed == false`, so
  it returns `CLOSED` (`:263-267`), and `close()` returns an empty response without sending (`C/Client.kt:104`). Sending
  must stay off, because the id may be reused (`C/ClientSession.kt:114-117`). The open question is success versus an
  error:
  - *Return empty (CLOSED).* This matches v2, where `deleteSession` marks the object ended and a later `close` returns
    empty (`C/v2/Client.kt:446-451`, `C/v2/ClientSession.kt:143-147,154`). But `close()` would report success while
    the agent's session stays open.
  - *New `FORGOTTEN` target that throws.* This is truthful, but it needs a mark that `closeTarget` can read.
    `closeTarget` already reads two atomics: the snapshot, then `root.isFailed`. It relies on "its holder is failed
    before it leaves" (`:260-262`). A forgotten mark set on the holder before the detach CAS would follow the same
    ordering, but `AGENTS.md` "Shared state" discourages extending that pattern. The alternative is a snapshot-resident
    tombstone, but a tombstone would hold the id, which defeats the point. A holder-local flag written before removal
    is the least bad option. Flag it in review.
- **Forget versus a concurrent forget.** The second one finds the root gone and is a no-op.
- **Forget versus a subagent registration.** If the forget's single CAS removes the tree and the permission closes use
  the replaced snapshot, a later `registerChild` sees `isLive(root) == false` and drops the child (`:453-468`). There is
  no window, unlike close's `markClosing`, which runs before its separate detach.

### Q5: API shape

| Option | Pros | Cons |
|---|---|---|
| `ClientSession.forget()`, or `Client.forgetSession(session: ClientSession)` | Acts on its own holder, the same rule as `close()` (`AGENTS.md:205`). Safe against id reuse: `detachSessionTree` is identity-based. Reaches only Answered/Open/Failed/gone, never Speculative/Claimed. The app has the object in both of the reviewer's cases. | Needs a public API, an API dump, and KDoc. The forgotten object still exposes methods that send with the id (Q3, last row). |
| `Client.forgetSession(id: SessionId)` | Works without the object. Mirrors v2's id-based `deleteSession`. | A stale or delayed call drops a reopened session of the same id. It reaches Speculative/Claimed and subagent ids, so every state needs a definition. For a subagent id, should it forget only the subtree, or refuse? `failSubagentTree` exists (`:585-586`), but subtree removal from the map doesn't. |
| "Reopen replaces": `claimBeforeRequest` on an Open root forgets the old tree, then claims (the reviewer's "keep the pass-through") | No new API. Mirrors the agent runtime, where "a load or resume replaces an open root" (`AGENTS.md` v1 agent), and v2 resume (`C/v2/Client.kt:268`). Unlike master, it would re-bind correctly. | The old tree is dropped **before** the request, so a rejected load leaves nothing. Keeping it until the answer conflicts with "one holder per id" (`AGENTS.md:192`). The implicit forget surprises an app whose old object is in a turn. It goes against the branch's documented "close it first" (`C/Client.kt:435-436`). And it still doesn't help an agent that rejects re-loading. |

### Q6: v2

- No `loadSession` exists (public functions are at `C/v2/Client.kt:243,273,304`).
- `resumeSession` of an open id replaces it, and a failed resume leaves the old one live (`C/v2/Client.kt:263-295`,
  inbox reservation `:567-604`).
- A local forget exists internally: `removeSession` (`:640-657`) plus `ClientSession.markEnded` (`C/v2/ClientSession.kt:55-60`).
  `deleteSession` uses it (`:459-467`).
- There is no lock-until-close gap. One v2 quirk: `close()` of a replaced object closes the replacing one too, by id
  (`C/v2/ClientSession.kt:149-151`, `onClosed = { removeSession(sessionId) }` at `C/v2/Client.kt:488`). That is
  documented, but it is the id-based shape that Q5 warns about.

## SDK implications

- Where it lands: `:acp`, v1 client. Public entry on `ClientSession`/`Client` (`C/ClientSession.kt`, `C/Client.kt`).
  The registry part goes in `ClientSessionRegistry`, the permission closes on the holders. There is no stable/v2
  counterpart to add, because v2 already behaves this way.
- What a test should observe for a conforming forget of an Open root with a subagent, sending nothing (`agent.assertNoRequest()`):
  - pending root and subagent permission requests are answered `cancelled`;
  - later requests for both ids get `-32002`;
  - later updates reach the `GlobalSessionUpdateHandler`;
  - `getSession(id)` throws;
  - the subagent's `canCancel` is false;
  - `loadSession(id, …)` now sends its request and gets a fresh holder;
  - the old object's `close()` sends nothing, whether it returns empty or throws per the chosen design.
- Race tests:
  - a close in flight, then a forget, then the close response: the close returns normally and the reopened session survives;
  - a forget from `notify` during `completeOpening` (Answered).

## Discrepancies

- **Master versus branch.** Master's factory pass-through returned a disconnected second `ClientSession`. The branch
  rejects it (`ClientSessionRegistry.kt:485-491`). So "keep the old pass-through" would restore a known misrouting
  rather than a working reload.
- **Hypothesis, not reproduced: close or forget during Answered, then opening failure.** If a close's response hook
  detaches an Answered root and `completeOpening` then throws (for example, a later `notify` throws), `endOpeningCall`
  finds `before.claimedBy(call) == null`, because the root has left the map. It then calls neither `failRootTree` nor
  `failAndDrainQueue` (`ClientSessionRegistry.kt:661-666`). The root holder's `_session` would never complete. An
  fs/terminal handler that had passed `holderForRequest` and waits on `session.await()` (`:387`) would hang until the
  connection ends, and items still in the root's queue would never reach the global handler. A forget allowed in
  Answered would inherit this. It needs a test before it is relied on.
- **Spec.** It is silent on loading or resuming an already active session and on client-local forgetting. No conflict.

## Open questions

- A product decision for the orchestrator or user: after a forget, should `close()` on that object return empty, as v2
  does, or throw (a FORGOTTEN target)? And should the forgotten object's sending methods be gated?
- Should a forget end an active `prompt` flow locally? That would need a new hook. Or should it leave the flow waiting
  for the agent's response?
- Should the Answered-state hypothesis above be confirmed with a test? It may also affect today's close.
- Rust SDK: not checked. If a reference point for client-side session bookkeeping is wanted, route a `check-rust-sdk`
  question: "does the Rust client track sessions locally, and can it drop one without `session/close`?"
