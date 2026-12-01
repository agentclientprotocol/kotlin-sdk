# Issue drafts for bugs left out of the subagents PR

**Sources checked:** acp-kotlin-sdk `eugenethedev/subagents` @ `1f80e39` (uncommitted `ClientSessionHolder.kt` KDoc
edit ignored) and `master` @ `ed806e0`; agent-client-protocol @ `927e3186` (2026-11-26, `git pull --ff-only` clean);
`gh issue list --repo agentclientprotocol/kotlin-sdk --state all --limit 200` (2026-12-01, 36 issues, newest #167).
**Confidence:** high for verdicts 1, 3, 5, 6, 7, 8a (confirmed by reading the code on both branches); medium for 2 and
8b (confirmed by reading, no test run; 2 also needs a design choice, since v1 doesn't define re-opening an open
session).

No candidate duplicates an existing issue. Related but different: #164 (prompt flow loses updates on the *error*
path; candidate 6 is the success path), #67 (closed, `usage_update` decode; candidate 4 is `PromptResponse.usage`),
#74 (closed, load routing).

## Summary

| # | Candidate | Verdict | Reason | Draft title |
|---|-----------|---------|--------|-------------|
| 1 | Agent: new/resume/fork keep the root when the response fails | REAL BUG | `onCompletion` removes the root only while the replay window is open, which only a load opens. Pre-existing on `master` for all four methods, and this PR fixed only load | Agent: a failed `session/new`, `session/resume` or `session/fork` response leaves the session registered |
| 2 | Agent: a replaced root's turn keeps running | REAL BUG (needs a design choice) | The old turn keeps sending under the id but is unreachable: `session/cancel` and `session/close` go to the new root, and a new prompt can run beside it. Pre-existing on `master` | Agent: after `session/load` or `session/resume` re-opens an open session, its running turn can't be cancelled |
| 3 | Client: a failed `session/close` leaves the id taken | NOT A BUG | Documented and recoverable: a retry of `close()` sends the request again (`ClientSession.close` KDoc, `closeTarget` returns `OPEN` for a closing root) | none |
| 4 | Model: `PromptResponse.usage` decodes strictly | NIT | Unknown keys are already ignored (`ACPJson.ignoreUnknownKeys`). Only a malformed value fails. Rust's `DefaultOnError` there is SDK leniency, "not protocol behavior" (spec `AGENTS.md:33`), so the peer is non-conforming. Robustness enhancement at most | none (optional enhancement, see below) |
| 5 | Client: `elicitation/complete` failed-holder quirk | ALREADY FIXED on the branch | `completedSessionOrNull` never suspends and returns `null` for a failed holder. The quirk (suspending `runCatching { getSessionOrThrow }`) is still on `master` and goes away when this PR merges | none |
| 6 | Client: a post-response update overtakes the turn's buffered updates | REAL BUG | After `endTurn`, the next update goes to `notify` while `channelJob` still feeds older updates to the flow. Updates outside a turn are legal in v1. Pre-existing on `master` | Client: an update sent right after the `session/prompt` response can reach `notify` before the turn's last updates reach the flow |
| 7 | `Event.SessionUpdateEvent` drops `_meta` | REAL BUG (needs an API addition) | Client: a turn's updates lose the notification `_meta`, which `notify` gets outside a turn. Agent: the flow can't set one, and the SDK sends the `session/prompt` request's `_meta` on every update. Pre-existing on `master` | Client, Agent: `Event.SessionUpdateEvent` has no `_meta`, so a turn's `session/update` metadata is lost or replaced |
| 8a | Fresh-context close deadlock | ALREADY FIXED on the branch | `de68045` stopped joining subagent openings on close. `removeSessionTree` stops them without a join. Branch-only code, not on `master` | none |
| 8b | Dropped pre-marker update | REAL BUG (low severity) | A cancellable `receive`/`receiveCatching` on a `Channel` without `onUndeliveredElement` loses an element taken just before the cancellation. The `GlobalSessionUpdateHandler` KDoc says it gets the updates of dropped sessions. The root path is pre-existing on `master` (`deliverEarly`'s `for` loop) | Client: an update queued before a session's opening finishes can be lost when the opening is cancelled |

### Notes on the verdicts

- **3.** The close marks the root closing first (`ClientSessionRegistry.markClosing`), and the mark stays after an
  error other than `-32002`. So while the session stays open, its permission requests are answered `cancelled`. The
  `ClientSession.close` KDoc says so ("even if the close then fails"), and also that "a call after a failed close sends
  the request again". `closeTarget` returns `OPEN` for an `Open(closing = true)` root, so a retry is possible. A
  re-open of the id is rejected as for any open id. The app can recover, so this isn't filed.
- **4.** `Usage` is a plain `@Serializable` class (`acp-model/.../model/Requests.kt`). With `ACPJson`
  (`ignoreUnknownKeys = true`), an unknown key is ignored, but a missing `inputTokens` or a non-integer value fails the
  whole `session/prompt` response. Upstream marks `PromptResponse.usage` and each optional `Usage` field
  `x-deserialize-default-on-error` (`schema/v1/schema.unstable.json`, Rust `src/v1/agent.rs` `PromptResponse.usage`
  with `DefaultOnError`), but the spec's own `AGENTS.md:31-33` says these markers are SDK leniency and not protocol
  behavior. The field is `@UnstableApi` (Draft end-turn-usage RFD). Inside this SDK, `SubagentState`'s idle `usage`
  already decodes a malformed value as `null` (`decodeOrNull`). If the user wants it filed anyway, as an
  enhancement: "Model: a malformed `PromptResponse.usage` fails the whole prompt response".
- **8b.** For a closing subagent, the `ClientSession.close` KDoc partly covers this ("The opening may hand that
  `notify` at most the one event it took before the cancellation"). It doesn't say the event can vanish. It doesn't
  cover the failure cascade or a root whose caller is cancelled, and `GlobalSessionUpdateHandler` promises those
  updates. So I filed it as a low-severity bug. Drop it if the user counts the close KDoc as by design.

---

<!-- issue -->
Title: Agent: a failed `session/new`, `session/resume` or `session/fork` response leaves the session registered
Labels: bug

## Problem

`Agent.createSession` registers the new root session before the handler builds its response. If the request fails
after that, the session stays registered on the connection: the client got an error, but the agent keeps the
`AgentSession`, never calls its `close()`, and keeps the id taken until the connection ends.

`session/load` cleans up: its `RequestOutcome.onCompletion` removes the root when the load response never reached the
transport, and `RequestOutcome.mapResponse` calls `onCompletion` when the response mapping throws. But that
`onCompletion` removes the root only while the load's replay window is open. `session/new`, `session/resume` and
`session/fork` open no window, so their `onCompletion` does nothing.

The request fails after registration when:
- the response mapping throws, for example when the app returns a non-empty `availableModes` without overriding
  `defaultMode` (its default getter throws `NotImplementedError`), or a getter of `availableModels`, `defaultModel` or
  `configOptions` throws;
- the handler is cancelled (`$/cancel_request`) after `createSession` returned, so `Protocol` answers `-32800`
  instead of the response;
- the response frame doesn't reach the transport.

Example: an `AgentSession` with two modes and no `defaultMode`. `session/new` fails with an internal error, the
client has no session, and the agent holds an `AgentSession` that nobody can close. For `session/resume` the client
thinks the resume failed while the agent treats the session as open.

On `master` all four methods have this, `session/load` included (`createSession` removes the root only when
`beforeResponse` throws). Branch `eugenethedev/subagents` fixes it for `session/load` only.

## Suggested fix

Remove the root in `onCompletion` whenever the success response never reached the transport, for every opening
method, not only while a replay window is open. For example, record in `onResponseQueued` that the response was
accepted, and in `onCompletion` call `removeRoot` (by identity, as now) if it wasn't.

Open question: whether the SDK should also call the app's `AgentSession.close()` for a session the client never
learned about. Today nothing does.

## Tests

For each of `session/new`, `session/resume` and `session/fork`, plus a `session/load` control:
- a session whose response mapping throws (e.g. modes without `defaultMode`): the request fails, and a following
  `session/prompt` for the id fails with "Session not found";
- a request cancelled after the app's factory returned: same.

Check that a successful opening still keeps the session.
<!-- issue -->

---

<!-- issue -->
Title: Agent: after `session/load` or `session/resume` re-opens an open session, its running turn can't be cancelled
Labels: bug

## Problem

The v1 agent accepts `session/load` and `session/resume` for a session id that is already open on the connection.
`Agent.createSession` then replaces the registered root with a new one, built around the `AgentSession` that the
app's `loadSession`/`resumeSession` returned. The old root's turn, if one is running, keeps running, but the SDK no
longer routes anything to it:

- `session/cancel` for the id reaches only the new root. Its `RootSessionWrapper.cancel` finds no active turn, so it
  calls only the new `AgentSession.cancel()`. The old turn's job is never cancelled, and its `session/prompt` never
  answers `cancelled`. If the app returned a new `AgentSession` object, nothing reaches the old one at all.
- `session/close` calls only the new `AgentSession.close()`. ACP requires the agent to "cancel any ongoing work for
  that session as if `session/cancel` had been called" (v1 `session-setup.mdx`, "Closing active sessions"). The SDK
  doesn't do that for the old turn, and the old `AgentSession` is never closed.
- A new `session/prompt` for the id starts a turn on the new root while the old one still runs, so two turns run for
  one session. That breaks the SDK's one-turn-at-a-time rule. If the app returned the same `AgentSession` object, its
  `prompt()` runs twice at once.
- The old turn's updates keep going out under the same id, so the client sees them as live updates of the session it
  just re-opened.

Scenario: a client that keeps a turn running and sends `session/resume` for the same id to resynchronize, then sends
`session/cancel`. The cancel has no effect on the running turn.

The v1 spec doesn't define re-opening an open session. The v2 docs say that resuming an active session keeps
"ongoing work" going (v2 `session-setup.mdx`). So keeping the turn alive is reasonable, but it must stay reachable.

Pre-existing on `master` (`createSession` replaces the map entry the same way). The Kotlin client never sends this,
because it rejects re-opening an open id. Other clients can.

## Suggested fix

Pick one:
- **Carry the turn over:** the new root takes the old root's active turn, so `session/cancel` and `session/close`
  reach it and a new prompt is rejected until it answers. This is closest to the v2 behavior.
- **Cancel it:** cancel the old root's turn as `session/cancel` would before the replacement, and let it answer
  `cancelled`.
- **Reject:** fail `session/load`/`session/resume` while the id has a running turn.

Whichever is chosen, decide whether the old `AgentSession` (when it isn't the same object) gets `close()` or
`cancel()`.

## Tests

Start a turn that waits, then re-open its id with `session/resume` (and with `session/load`):
- a following `session/cancel` ends the old turn, and its `session/prompt` answers `cancelled` (or the chosen
  behavior);
- `session/close` stops it;
- a second `session/prompt` doesn't run beside it.

Control: the same steps without the re-open.
<!-- issue -->

---

<!-- issue -->
Title: Client: an update sent right after the `session/prompt` response can reach `notify` before the turn's last updates reach the flow
Labels: bug

## Problem

In the v1 client, `ClientSessionImpl.prompt` routes a turn's `session/update` notifications through an unlimited
channel into the returned flow. When the response arrives, `prompt` calls `endTurn`, which clears `activePrompt` and
closes the channel. Then it waits for `channelJob` to forward the buffered updates to the collector, and only after
that emits `PromptResponseEvent`.

From `endTurn` on, `handleNotification` sends every new update for the session to `ClientSessionOperations.notify`.
`channelJob` may still be forwarding older updates to a slow collector. So an update that the agent sent after the
response can reach `notify` before updates that it sent during the turn reach the flow, and before the
`PromptResponseEvent`.

ACP allows updates outside a turn, for example `current_mode_update`, `config_option_update`,
`available_commands_update` and `session_info_update` (v1 `session-modes.mdx`, `session-config-options.mdx`,
`slash-commands.mdx`, `prompt-turn.mdx`). The app then applies them out of order.

Scenario:
1. During the turn the agent sends `current_mode_update(plan)`, answers `session/prompt`, then sends
   `current_mode_update(code)`.
2. The flow's collector does real work per event, so `plan` is still buffered when `code` arrives.
3. `notify` applies `code`, then the collector applies `plan`. The app ends up showing `plan`, but the agent is in
   `code`.

The SDK's own state (`currentMode`, `configOptions`, subagent values) is applied at arrival, so it is right. Only what
the app sees is out of order.

Pre-existing on `master`, where `handleNotification` takes the same path once the channel is closed for send.

## Suggested fix

Keep later updates behind the turn's drain. For example, `endTurn` leaves a "draining" marker with a deferred that
the `prompt` flow completes in its `finally`, after `channelJob` ends or is cancelled. `handleNotification` waits for
that deferred before calling `notify`. Deliveries already go one at a time under the holder's `liveDelivery` mutex, so
the updates after it wait too.

The wait then depends on the flow's collector, like the existing rule that `notify` must not wait for a later update
of its own session. A collector that waits for a post-turn update of the same session would deadlock, so document
that. Fixing #164 (drain on the error path) should use the same barrier.

## Tests

- An agent sends update A during the turn, answers, then sends update B. A slow collector (`delay` per event) sees A
  and the `PromptResponseEvent` before `notify` receives B.
- Control: with an immediate collector the order is the same.
- A collector that stops collecting early doesn't block later `notify` calls.
<!-- issue -->

---

<!-- issue -->
Title: Client, Agent: `Event.SessionUpdateEvent` has no `_meta`, so a turn's `session/update` metadata is lost or replaced
Labels: bug

## Problem

`SessionNotification` has a notification-level `_meta`, but `Event.SessionUpdateEvent` carries only the
`SessionUpdate`. Both v1 runtimes lose that `_meta` during a prompt turn:

- **Client:** outside a turn, `ClientSessionOperations.notify` receives the notification's `_meta`. During a turn,
  `ClientSessionImpl.handleNotification` puts only the `SessionUpdate` into the turn's channel, and the flow emits
  `Event.SessionUpdateEvent(update)`. So an app can't read the `_meta` of updates that arrive during a turn. That is
  where extension data such as W3C trace context would be (v1 `extensibility.mdx`).
- **Agent:** `RootSessionWrapper.prompt` sends each `Event.SessionUpdateEvent` from the app's prompt flow with
  `clientOperations.notify(event.update, _meta)`, where `_meta` is the `session/prompt` request's `_meta`. So every
  update of the turn carries the request's metadata, and the app can't set its own. Updates sent through
  `client.notify` directly are not affected.

Example: an agent that attaches `{"com.example/seq": 7}` to an update can do that only outside a prompt flow. A
Kotlin client sees it only outside a turn, and during a turn it gets the prompt request's `_meta` instead.

Pre-existing on `master`.

## Suggested fix

Add `_meta: JsonElement? = null` to `Event.SessionUpdateEvent`. It is a public class, so keep a one-argument
constructor for binary compatibility and update the API dump.
- **Client:** carry `(update, _meta)` through the turn's channel.
- **Agent:** send `event._meta` instead of the request's `_meta`.

Whether the agent should still copy the request's `_meta` when the event has none is a compatibility choice. Today's
copying looks unintentional, since nothing documents it.

## Tests

- Client: an update with `_meta` sent during a turn reaches the flow with that `_meta`, and the same update outside a
  turn reaches `notify` with it.
- Agent: a prompt flow that emits an update with `_meta` produces a `session/update` with exactly that `_meta`. One
  without `_meta` produces none (or the chosen fallback), even when the `session/prompt` request had a `_meta`.
<!-- issue -->

---

<!-- issue -->
Title: Client: an update queued before a session's opening finishes can be lost when the opening is cancelled
Labels: bug

## Problem

The v1 client queues a session's `session/update` notifications in a `Channel` until its opening hands them to the
app. The consumer takes them with a suspending, cancellable receive:
- `RootSessionHolder.deliverEarly`: `receiveCatching()`, in the opening caller's coroutine;
- `RootSessionHolder.drainHistory`: `receive()`, in the opening caller's coroutine;
- on branch `eugenethedev/subagents`, `SubagentSessionHolder.runOpening`: `receiveCatching()`, cancelled by the
  failure cascade or by the root's `close()`.

The channel has no `onUndeliveredElement`. In kotlinx.coroutines, when a suspended receive has already been handed an
element but its coroutine is cancelled before it resumes, the element is dropped. The opening then fails, and
`failAndDrainQueue` hands the remaining queued updates to the `GlobalSessionUpdateHandler`. The one taken by the
cancelled receive reaches neither `notify` nor the handler.

The `GlobalSessionUpdateHandler` KDoc says it receives the updates of sessions the client dropped (a failed opening,
a closed root's tree, a failed subagent), so this breaks that contract. The `ClientSession.close` KDoc mentions "at
most the one event it took before the cancellation" for a closing subagent, but doesn't say that event can be lost.

Scenario (multi-threaded dispatcher): the app calls `newSession` (or `loadSession`) with `notify` delivery during the
opening, and the opening is suspended waiting for the next queued update. The agent sends an update just as the
caller is cancelled. The read loop hands the update to the waiting receive, the cancellation wins, and the update is
gone. The client shows a gap even though the update reached the client.

On `master` the root path has the same window (`ClientSessionHolder.deliverEarly` iterates the channel with `for`).
The subagent paths exist only on branch `eugenethedev/subagents`.

## Suggested fix

Options:
- Wait without taking: suspend on a separate wake-up signal, where losing a signal is harmless, then take items with
  the non-suspending `tryReceive` after `ensureActive()`, as the post-marker loops already do.
- Give the queue an `onUndeliveredElement` that puts the item into a "returned head" slot, and have
  `failAndDrainQueue` deliver that slot first, which keeps the order.

## Tests

The race needs a cancellation exactly when an element is handed over, so a unit test on the holder is the practical
level. Make the consumer's receive resume, and cancel its job in the same step, for example with a test dispatcher
that resumes the receive only after `cancel()`. Then assert that `failAndDrainQueue`'s handler receives every queued
update, the handed one included, in order.

Control: the same steps without the cancellation deliver every update to `notify`.
<!-- issue -->

## Open questions

- Candidate 1: whether the SDK should call `AgentSession.close()` for a session whose opening response failed. ACP
  doesn't say. That is a design choice for whoever fixes it.
- Candidate 2: carry-over vs. cancel vs. reject is a design choice. The v1 spec is silent, and v2 (`session-setup.mdx`
  line 55) keeps ongoing work on a re-resume. Route it to the user.
- Not checked against the Rust SDK's runtime behavior for candidates 2 and 6. Ask a researcher with `check-rust-sdk`
  if the fix choice should match Rust.
