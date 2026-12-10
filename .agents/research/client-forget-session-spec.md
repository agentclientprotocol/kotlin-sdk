# May a client stop tracking a session locally (no `session/close`), and what happens to in-flight agent-to-client requests? (protocol v1)

**Sources checked:**
- `check-specification` checkout (`/Users/eugene/Documents/JetBrains/projects/agent-client-protocol-2`) @ `e77d2c924254338fc80940396a8151d361fba1c1` (2026-12-09), after `git pull --ff-only`.
- `check-rust-sdk` checkout (`/Users/eugene/Documents/JetBrains/projects/acp-rust-sdk`) @ `1e6f090ed714158e0cdda63eb3f01a6362c69f0b` (2026-12-07), after `git pull --ff-only` (already up to date).
- Spec paths below are relative to `docs/protocol/v1/` unless they start with `docs/` or say otherwise. Rust paths are relative to `src/agent-client-protocol/` unless they start with another crate.
- Spec = stable v1 docs ("Latest" group in `docs/docs.json:67-92`) unless marked "v1 draft" (`docs/docs.json:96`, hidden "Draft: In Progress and May Change") or "v2" (Preview).

**Confidence:** high for "the spec is silent / states X" findings, high for the Rust behavior (read code and tests). Medium for the Rust drop-then-notification parking behavior: read from code, no test for the session-drop case.

## Short answers

**1. Abandoning a session without `session/close`; re-load of an active id.**
- v1 SILENT on a client that merely stops listening. It states no MUST/SHOULD for abandoning, and no rule that the client must close first.
- The only lifetime statement is in the unknown-session rule: "A session is active once it is created, loaded or resumed on the connection, until it is closed" (`error.mdx:53`). Connection end is not mentioned for v1 sessions.
- Closing is capability-gated: a client MUST NOT call `session/close` without `sessionCapabilities.close` (`session-setup.mdx:293`). The closing RFD says that before `session/close` the only way to free an agent's per-session resources was ending the whole process (`docs/rfds/session-close.mdx:24`).
- v1 does NOT say whether `session/load` or `session/resume` of an id already active on this connection is legal or illegal. Nothing forbids it. Nothing says the replay goes to the same connection, but nothing else is possible on a stdio/WebSocket connection.
- Indirect v1 evidence that a re-load/re-resume is anticipated:
  - "When the Client sends `session/load` or `session/resume` for a session, it MUST discard the state and capabilities it holds for that session's children" (`subagents.mdx:499`).
  - v1 draft (unstable) says "A load rebuilds the session's cursors. The Client SHOULD discard the cursors it held for the session" (`draft/session-setup.mdx:156`).
- v2 (Preview, not v1) is explicit: "Resuming a session that is already active on the connection synchronizes it again... Ongoing work continues, and the request's MCP servers and workspace roots replace the previous ones" (`docs/protocol/v2/session-setup.mdx:55`).

**2. Pending `session/request_permission`.**
- v1 defines `cancelled` only in the context of `session/cancel`:
  - "If the current prompt turn gets cancelled, the Client MUST respond with the `cancelled` outcome" (`tool-calls.mdx:195`).
  - The schema doc says "The prompt turn was cancelled before the user responded" (`agent-client-protocol-schema/src/v1/client.rs:3035-3041`).
  - The v2 migration guide says it directly: "In v1, `cancelled` meant the prompt turn was cancelled" (`docs/protocol/v2/migration.mdx:725`).
- v1 does NOT say a client may or may not answer `cancelled` for other reasons (user dismissal, policy, session abandoned). It is silent, not forbidden. No v1 rule says "only".
- The Rust SDK reference clients do use `Cancelled` for non-`session/cancel` reasons (see Q6).
- A JSON-RPC error as the answer is not addressed in `tool-calls.mdx`. The generic cancellation page lets a party that cancels a request send either a valid response (naming "`session/request_permission` with the `cancelled` outcome") or an error `-32800` (`cancellation.mdx:20-22`). That covers cancelling a request, not abandoning a session.
- Agent behavior is unspecified for an error answer in v1. The only normative agent-side statement is "Agents SHOULD NOT treat an outcome they don't recognize as approval" (`tool-calls.mdx:248`).
- v2 states more (informative only for v1):
  - `cancelled` is also sent on user dismissal and policy decline, and the Agent MUST NOT proceed (`docs/protocol/v2/tool-calls.mdx:344`).
  - "The Agent MUST NOT treat an error response as approval. The same holds when the connection ends before the Client answers" (`docs/protocol/v2/tool-calls.mdx:346`).
- v1 subagents page has a general client rule that fits the abandonment case: "If the Client learns that the work behind a request has ended and the request no longer applies, it SHOULD dismiss the control and send the matching cancellation response" (`subagents.mdx:473`). It is written for children, but it is the closest v1 statement.

**3. Pending `elicitation/create`.**
- Elicitation is STABLE in this checkout, not unstable: v1 page `elicitation.mdx`, RFD `docs/rfds/elicitation.mdx` is in the Completed group (`docs/docs.json:269`), and history line "2026-07-22: Moved to Completed and stabilized" (`docs/rfds/elicitation.mdx:941`).
- Responses are `accept`, `decline`, `cancel` (`elicitation.mdx:139-143`). `cancel` = "the user dismissed the interaction without choosing" (`elicitation.mdx:143`).
- Agents "MUST NOT assume an elicitation succeeds. They MUST handle `decline`, `cancel`, and failures by safely falling back, retrying, or failing the originating operation" (`elicitation.mdx:151-153`).
- v1 has NO session-end or session-abandon guidance for elicitations. What exists:
  - `session/cancel`: nothing in v1 for elicitations alone. The subagents page says on cancelling a session's work the Client "SHOULD dismiss that session's elicitations and respond with the `cancel` action" (`subagents.mdx:471`).
  - `session/close`: v1 is silent. v2 says the Agent MUST cancel every pending elicitation for the session before responding to `session/close`, and the Client SHOULD dismiss the UI (`docs/protocol/v2/elicitation.mdx:298`).
- `elicitation/complete` for a URL elicitation of a forgotten session: the Agent MAY send it, only to the same Client that received the original request, with the original `elicitationId`; "Clients MUST ignore unknown or already-completed IDs" (`elicitation.mdx:155-164`). So a client that forgot the session MUST ignore it. This is a MUST.

**4. Other in-flight agent-to-client requests (`fs/*`, `terminal/*`) and terminals.**
- v1 SILENT on a client dropping a session for fs and terminal requests. There is no rule for in-flight `fs/read_text_file`, `fs/write_text_file` or `terminal/*` requests when the client stops tracking the session.
- Generic `-32800` internal-cancellation guidance applies to a request the client can no longer serve: "On the Client, the user closes the IDE or switches projects, or a file becomes unavailable... the executing party SHOULD send the same `-32800`" (`cancellation.mdx:28-37`).
- Unknown terminal: "Clients SHOULD respond with `-32002` when ... a `terminal/*` method names an unknown terminal" (`error.mdx:61`). v1 has no equivalent rule for a request that names an unknown session on the client side (the unknown-session rule at `error.mdx:53` binds the Agent only).
- Terminals: "The Agent MUST release the terminal using `terminal/release` when it's no longer needed" (`terminals.mdx:109`, also `terminals.mdx:249`). `terminal/release` kills a still-running command and frees resources (`terminals.mdx:266`). This is an obligation on the AGENT. The spec states no client-side obligation to release or kill terminals it created when the session goes away, and no rule for what the client should do with agent-owned terminals after forgetting the session. `session/close` and `session/cancel` do not mention terminals in v1 (v2 does: `docs/protocol/v2/session-setup.mdx:464`).

**5. Prompt turn in flight when the client forgets the session.**
- v1 does NOT require the client to cancel first. Cancelling is optional: "Clients MAY cancel an ongoing prompt turn at any time" (`prompt-turn.mdx:634`). No rule says a client SHOULD or MUST cancel or close before it stops listening.
- v1 does NOT define "client hung up" for the agent. The agent keeps running the turn. It cannot tell the difference between a client that stopped routing the session and a slow one. The only behavior a client can trigger is `session/cancel` or `session/close`.
- The agent's responses still arrive for the pending `session/prompt` request id unless the client also drops that. This is JSON-RPC correlation, not session state.
- The `-32002` unknown-session rule binds the Agent for requests the client sends (`error.mdx:53`). It does not tell the client what to do with notifications and requests that arrive for an id it no longer tracks.
- v1 connection loss is defined only for subagent display (`subagents.mdx:487-489`): after the connection ends, the client MUST NOT keep presenting a child's last `running` or `requires_action` state as confirmed activity, and MUST NOT infer the outcome. v1 does not define "a session ended on a still-open connection".
- v2 (informative): on connection end sessions stop being active; the Agent MAY continue or cancel foreground work (`docs/protocol/v2/session-setup.mdx:57`).

**6. Rust SDK (client side, v1 `ActiveSession`).**
- There is NO client-local "forget/drop session" operation. There is no `Drop` impl on `ActiveSession` that sends `session/cancel` or `session/close`, and none that answers pending requests.
- The `ActiveSession` docs say it has no helpers for `session/cancel`, `session/set_mode`, `session/set_config_option`, `session/close` or `session/fork`; the app sends them through `connection()` (`session.rs:1114-1119`).
- Dropping `ActiveSession` drops its `DynamicHandlerGuard` (`session.rs:1139-1143`; `jsonrpc.rs:4641-4650`). That deactivates the routing handler, calls `remove_dynamic_handler`, drops the per-session MCP registrations (`README.md:166-168`), and drops the update channel receiver.
- After the drop, agent messages for that session id reach no session handler. What happens to them is below ("Detail: after a session is dropped").
- Nothing in the Rust SDK sends `session/cancel` or `session/close` implicitly. The only places that construct a `CloseSessionRequest` are the v2 explicit `close()` helper (`session/v2.rs:1045`) and the schema impls.
- Second load of an id already loaded: NOT detected, NOT rejected. `prepare_session_routing` creates a new handler per call without checking for an existing registration (`session.rs:283-296`; `jsonrpc.rs:4502-4520`). Two handlers for the same session id coexist. The incoming actor tries dynamic handlers in `FxHashMap` iteration order and the first that matches wins (`jsonrpc/incoming_actor.rs:533-556`), so which `ActiveSession` receives updates is unspecified. No test covers it (`tests/session_restore.rs` tests load, resume, ordering, failed restore, cancelled restore only).

## Requirements

| # | Requirement | Tier | Binds | Stable/unstable | Citation |
|---|-------------|------|-------|-----------------|----------|
| 1 | Client must not send `session/close` without `sessionCapabilities.close` | MUST (capability) | client | stable | `docs/protocol/v1/session-setup.mdx:293` |
| 2 | Agent MUST cancel work as if `session/cancel`, then free resources on `session/close` | MUST (capability: close) | agent | stable | `session-setup.mdx:314` |
| 3 | `session/close` is idempotent; client SHOULD treat `-32002` as successful close | SHOULD | client | stable | `session-setup.mdx:326-329` |
| 4 | Agent SHOULD answer `-32002` for session-scoped requests naming an unknown/inactive session; "active" = created/loaded/resumed until closed | SHOULD | agent | stable | `error.mdx:53` |
| 5 | Client MUST respond to every pending `session/request_permission` with `cancelled` when it sends `session/cancel` | MUST | client | stable | `prompt-turn.mdx:648`, `tool-calls.mdx:195`, `cancellation.mdx:42` |
| 6 | Client MAY auto-allow/reject permission requests by user settings | MAY | client | stable | `tool-calls.mdx:193` |
| 7 | Agents SHOULD NOT treat an unrecognized permission outcome as approval | SHOULD NOT | agent | stable | `tool-calls.mdx:248` |
| 8 | Receiver of a cancelled request MUST answer with a valid response or `-32800` | MUST (per cancelled request) | both | stable | `cancellation.mdx:20-22` |
| 9 | Executing party SHOULD send `-32800` on internal cancellation (e.g. client user closes IDE) | SHOULD | both | stable | `cancellation.mdx:28-37` |
| 10 | If the client learns the work behind a request ended, it SHOULD dismiss the control and send the matching cancellation response (written for subagent work) | SHOULD | client | stable | `subagents.mdx:473` |
| 11 | A request MUST NOT get more than one response | MUST | both | stable | `subagents.mdx:475` |
| 12 | Elicitation actions are `accept`/`decline`/`cancel`; agent MUST handle `decline`, `cancel`, failure | MUST | agent | stable | `elicitation.mdx:139-153` |
| 13 | Client MUST ignore unknown or already-completed `elicitationId` in `elicitation/complete` | MUST | client | stable | `elicitation.mdx:162-164` |
| 14 | Agent MUST release terminals with `terminal/release` | MUST | agent | stable | `terminals.mdx:109`, `terminals.mdx:249` |
| 15 | Client MAY cancel a prompt turn at any time | MAY | client | stable | `prompt-turn.mdx:634` |
| 16 | On `session/load`/`session/resume` the client MUST discard child state/capabilities it holds for that session | MUST | client | stable | `subagents.mdx:499` |
| 17 | After connection end, client MUST NOT present a child's last running state as confirmed or infer its outcome | MUST NOT | client | stable | `subagents.mdx:489` |
| 18 | Replay MUST NOT re-send recorded permission/elicitation/other agent requests | MUST NOT | agent | stable | `subagents.mdx:532` |
| 19 | (v2 only) Resuming an already-active session re-synchronizes it | MUST-ish statement of behavior | both | unstable v2 | `docs/protocol/v2/session-setup.mdx:55` |
| 20 | (v2 only) `cancelled` is also sent on dismissal/policy; Agent MUST NOT treat an error response as approval | MUST NOT | agent | unstable v2 | `docs/protocol/v2/tool-calls.mdx:344-346` |
| 21 | (v2 only) `session/close`: Agent MUST `$/cancel_request` pending permissions and elicitations of the session first | MUST | agent | unstable v2 | `docs/protocol/v2/session-setup.mdx:464`, `docs/protocol/v2/elicitation.mdx:298` |

## Details

### Where the spec is silent (v1)

The v1 spec says nothing about:
- a client that stops tracking or routing a session without closing it;
- load or resume of an id already active on the same connection (legal or not, and what the agent does);
- answering pending permission requests, elicitations, `fs/*` or `terminal/*` requests when the session is dropped locally;
- whether `cancelled` is allowed for reasons other than `session/cancel`;
- a JSON-RPC error as the answer to `session/request_permission` (and what the agent then does);
- any agent behavior to detect or react to a client that "hung up" on a session while the connection stays open;
- client-side behavior for agent notifications and requests that name a session id the client no longer tracks (the `-32002` rule is Agent-side only);
- a client-side release obligation for terminals.

### Where the spec states a rule that matters

- Closing is the ONLY protocol operation that frees an agent's per-session resources (`docs/rfds/session-close.mdx:14-26`, "Status quo"). It is optional: an agent without `sessionCapabilities.close` cannot be asked, and the spec accepts that. So the spec contemplates sessions that live until connection end.
- `session/close` response semantics for a failed close: idempotent; `-32002` counts as success (`session-setup.mdx:326-329`). A different error leaves the state undefined in v1.
- Pending request obligations that DO exist: `session/cancel` answers permissions (MUST), and each request gets exactly one response (`subagents.mdx:475`).

### Permission response wire shapes (v1)

- Selected: `{"outcome":{"outcome":"selected","optionId":"..."}}` (`tool-calls.mdx:183-190`).
- Cancelled: `{"outcome":{"outcome":"cancelled"}}` (`tool-calls.mdx:195-206`).
- Error alternative: JSON-RPC error, `-32800` (`cancellation.mdx:22`) for a cancelled request; any other error is not defined for this method in v1.

### Elicitation response and scope

- Scope fields: `sessionId` (optional `toolCallId`) or `requestId` (`elicitation.mdx:63-67`). Agents MUST bind each elicitation to the receiving connection (`elicitation.mdx:69`).
- `accept` may carry `content`; omitted and `null` are equivalent; `content` is ignored for `decline` and `cancel` (`elicitation.mdx:145-148`).

### Detail: Rust SDK after a session is dropped (v1 `ActiveSession`)

A. Registration and drop (`session.rs`, `jsonrpc.rs`, `jsonrpc/incoming_actor.rs`):
- Restore (`load_session`/`resume_session`) installs a per-id handler before publishing the request (`session.rs:283-296`, `session.rs:466`, `session.rs:500`). `ActiveSessionHandler` claims any message whose `routing_session_id` equals its id and pushes it to the session's channel (`session.rs:1396-1450`). A send failure becomes an internal error returned from the handler.
- Dropping the `ActiveSession` drops the guard: it deactivates the handler, closes cleanup, and queues removal (`jsonrpc.rs:4641-4650`).

B. Agent messages for a dropped session id (client side runs `Agent::default_handle_dispatch_from`):
- The role default handler returns `Handled::No` with `retry = true` for any message that has a session routing field, when the protocol version is v1 or not yet known (`role/acp.rs:290-313`).
- A NOTIFICATION with retry is PARKED (`ParkReason::Requested`), not discarded, up to `MAX_PARKED_MESSAGES = 1024`; beyond that the oldest is rejected, which for a notification means ignored (`jsonrpc/incoming_actor.rs:580-619`, `625-631`, `650-652`, `700-715`). Parked messages are re-offered when any new dynamic handler is added (`jsonrpc/incoming_actor.rs:330-363`). So after a drop, session notifications for that id queue up and would be delivered to a later `load_session`/`resume_session` of the same id. This is my reading of the code, no test covers it.
- A REQUEST (such as `session/request_permission`) with retry is parked only while a deactivated handler awaits removal (`ParkReason::AwaitingHandlerChange`); otherwise it is rejected at once with `-32601` Method not found, data = method name (`jsonrpc/incoming_actor.rs:597-619`, `633-642`). So an unclaimed permission request after the drop is answered `-32601`. It is neither `cancelled` nor an `-32002`.
- Requests that were already queued in the dropped session's channel, unread, are dropped with the receiver. Their `Responder` is dropped without a response, and the SDK auto-answers `-32603` Internal error ("request handler dropped its responder for `...` without responding"), or `-32800` if the peer had sent `$/cancel_request`, unless the connection is shutting down (`jsonrpc.rs:4785-4812`; documented at `concepts/error_handling.rs:49-58` and `jsonrpc.rs` "Drop behavior" doc above `ResponderDropGuard`; tests `tests/jsonrpc_dropped_responder.rs`). This is my reading of the code, not shown by a session-drop test.
- A prompt response for a pending `send_prompt` is simply discarded when the channel is closed: "A closed channel means the session was dropped... so nobody reads the response" (`session.rs:1229-1231`).

C. Reference clients and `Cancelled` (non-`session/cancel` uses):
- `examples/yolo_one_shot_client.rs:79-81` ("No allow option in permission request, cancelling") and `src/yopo/src/lib.rs:159` answer `RequestPermissionOutcome::Cancelled` when no allow option exists, i.e. a policy decision with no `session/cancel`. This confirms practice, not a spec rule.

D. v2 (not asked, for contrast): `v2::ActiveSession::close()` sends `session/close`, resolving `-32002` as success (`session/v2.rs:1015-1054`). Dropping a returned `v2::ActiveSession` does not unregister its MCP handlers (`README.md:168-171`).

## SDK implications

- A client-only `Client.forgetSession(id)` is not forbidden by v1. The spec states no requirement to close, to cancel, or to notify the agent. The spec's cost for forgetting is on the agent side (resources stay until connection end, or until `session/close` is possible).
- What the spec does require for the local state you drop (stable v1):
  - Each pending agent request still needs exactly one response (`subagents.mdx:475`). Dropping the registry entry does not remove that obligation. Choose an answer deliberately instead of leaving the request unanswered.
  - For `session/request_permission`, `cancelled` is the only defined "no" that does not allow the operation (`tool-calls.mdx:195`). It is defined for `session/cancel` in v1, but v1 does not forbid using it here; v2 and the Rust reference clients use it for non-cancel reasons. This is a SHOULD-level judgement call, not a spec requirement. A JSON-RPC error is not defined for this method in v1, so an agent's handling is unspecified (v2 only says it MUST NOT treat it as approval).
  - For `elicitation/create`, the `cancel` action is the matching "dismissed" answer (`elicitation.mdx:143`), and agents MUST handle it (`elicitation.mdx:151`). Send `cancel` for pending elicitations of the forgotten session. This is the same answer `subagents.mdx:471` gives for cancelled work.
  - For `fs/*` and `terminal/*`, the spec is silent. `-32800` is the generic "client cannot or no longer wants to serve this" answer (`cancellation.mdx:28-37`); `-32002` is defined only for unknown terminals/files (`error.mdx:61`).
  - Late `elicitation/complete` for the forgotten session must be ignored (MUST, `elicitation.mdx:163`).
  - Terminal release remains an agent obligation. The client may kill or release the processes it hosts for the session as local cleanup, but the spec requires neither.
- Re-load or re-resume of an id the client still holds is not forbidden in v1, and the spec expects the client to discard child state when it does (`subagents.mdx:499`). So failing a second `loadSession` before sending is an SDK policy, not a spec requirement. `forgetSession` plus load is a consistent way to allow it. If the SDK keeps rejecting an open id, the reason is its own invariant (one holder per id), not ACP.
- If the agent keeps the turn running after a forget, the client gets session updates and agent requests for an id it no longer tracks. v1 gives no rule for them. Rust parks notifications (bounded) and rejects requests with `-32601`. The SDK must decide: ignore notifications; answer requests (permission `cancelled`, elicitation `cancel`, `-32601` or `-32002` for others). A conformance test of an agent cannot rely on any of these, because the spec defines none.
- A test would observe: after `forgetSession`, no `session/close` or `session/cancel` frame on the wire; every agent request pending at the moment of forgetting gets exactly one response; a later notification for the id causes no crash and no new holder (Rust-like); a later `loadSession`/`resumeSession` of the id is sent and gets its replay.
- Where it lands: client runtime (`:acp`, `client`/`client.internal`, `ClientSessionRegistry`/`PendingPermissions`), with v1 and v2 counterparts to check. The v2 spec already treats "active" as ending at connection end and allows re-resume, so a v2 forget is less contentious.

## Discrepancies

- The question calls `elicitation/create` unstable. In this checkout it is stable v1 (see Q3).
- Stable v1 `cancelled` outcome is documented as tied to `session/cancel` (`tool-calls.mdx:195`, schema doc `agent-client-protocol-schema/src/v1/client.rs:3035-3041`), while v2 broadens it (`docs/protocol/v2/tool-calls.mdx:344`; `docs/protocol/v2/migration.mdx:725`). v1 never says the wider use is wrong, so this is a version difference, not a v1 conflict.
- The Rust SDK does not enforce "one session handle per id" and does not answer pending agent requests on drop. The spec gives no rule either way. It rejects unclaimed requests with `-32601` and auto-answers `-32603` for unread queued ones, neither of which the spec names for this situation.

## Open questions

- Should the SDK send `cancelled` / `cancel` / an error for forgotten sessions' pending requests? The spec leaves it to the implementation (see SDK implications). This is a design decision for the orchestrator and user.
- Should `forgetSession` also answer `fs/*` and `terminal/*` requests already in flight, or only stop starting new ones? Spec silent.
- Do real agents (not the spec) tolerate `-32601` for requests after a forget, or a second `session/load` of an active id? That needs agent testing (`e2e/`), not spec reading.
- Behavior of the Kotlin v1/v2 client runtimes today (holder/registry) was not examined; the question was spec and Rust only.
