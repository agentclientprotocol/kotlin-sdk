# v1 subagents: architecture

Status: implemented. Every question in the "Decision log" at the end is decided, including the gaps an implementer
review found ("Open questions"), and the decisions are written into the sections above. This file is the only
design document for v1 subagents; the earlier discussion notes were removed, and are in commit `9d1dafb`.

The descriptive sections (agent side, client side, tests) describe the code at `6e60b32`, after the shared-state
refactoring and the fixes that followed it. Names, signatures and code sketches follow the code; a sketch marked
"abbreviated" leaves out bodies or members. The history sections ("Side findings", "Decision log") keep their
original entries, with a note where the code has since superseded one, and add the later decisions.

## Sources

- Spec: `agent-client-protocol` at `01a54c84` (2026-11-22). The subagents RFD is Completed (2026-11-20), and its v1
  rules are on the stable v1 pages, which are normative and are what this file cites. Short forms, all in
  that repository, with line numbers at `01a54c84` (valid for any later revision until the file changes):
  - `sub:N-M` = `docs/protocol/v1/subagents.mdx`;
  - `pt:N-M` = `docs/protocol/v1/prompt-turn.mdx`;
  - `tc:N-M` = `docs/protocol/v1/tool-calls.mdx`;
  - `init:N-M` = `docs/protocol/v1/initialization.mdx`;
  - `rfd:N-M` = `docs/rfds/subagents.mdx`, only for what the stable pages do not carry;
  - `v2sub:N-M` = `docs/protocol/v2/subagents.mdx`.

  The design was written against the RFD at `c392d7e9`, then `13b76582` (Preview, v1 behind `unstable_subagents`).
- Rust v1 models at `13b76582`, behind the `unstable_subagents` feature at that revision (not re-derived at
  `01a54c84`):
  - in `agent-client-protocol-schema/src/v1/client.rs`:
    - `SessionMessageChunk` (`:210`) and `SessionMessage` (`:256`);
    - `SubagentUpdate` (`:974`);
    - `SubagentSessionCapabilities` (`:1141`) and `SessionCancelCapabilities` (`:1197`);
    - `StateUpdate` (`:1244`), `IdleStateUpdate` (`:1308`) and `IdleStopReason` (`:1420`);
    - `ClientCapabilities.subagents: Option<SubagentCapabilities>` (`:3526`, in the struct at `:3492`);
  - in `agent-client-protocol-schema/src/v1/tool_call.rs`: `ToolCallContent::Session` (`:564-565`) and
    `SessionReference` (`:598`).
- Use the `check-specification` skill to re-read the subagents pages and the Rust models before writing models or
  serializers.
  Do not rely on this summary for wire shapes.

## Prerequisites

- This branch (`eugenethedev/subagents`) is stacked on PR #156 (`9941000`, branch
  `eugenethedev/permission-cancellation-fix`). #156 makes the v1 client answer pending permission requests with
  `cancelled` on `cancel()`/`close()`, through `PendingPermissionCancellation.kt`, which is now
  `client/internal/PendingPermissions.kt`.
- #156 is based on master with PR #155 (`f858693`: one v1 turn at a time, cancel targets its own turn), so this
  branch includes #155. If #156 changes again, rebase onto its new head.
- Scope: protocol v1 only. v2 follows separately (see "Looking ahead to v2"). Do not change v2 runtimes.

## Implementation order

This is the order the work was planned and done in, kept as history. `CLAUDE.md` is now a link to `AGENTS.md`, and
some names below were renamed later (see the sections above and the decision log). Read `AGENTS.md` and this file
first. Resolve "Open questions (from the implementer review)" with the user before starting the parts they affect.
All of them are decided now.
Then:

1. **Model layer** and its serialization tests. Re-read the subagents pages and the Rust models with `check-specification` first.
   Run `:acp-model:apiDump` and review the diff.
2. **Agent side:** `announce`, routing, per-child tracking, incoming requests on child ids, feed end, lifetimes and
   replay, with the agent tests.
3. **The opening boundary** (see "History and live updates"), as its own PR before the client side. Before it, as
   its own commit: the `clearCancellation()` fix to #156 (see "Pending permission requests"). The PR's first commit
   extracts `ClientSessionRegistry` from `Client` (see "Session registry"), replaces `ClientSessionImpl`'s call to
   `client.removeSessionHolder` with the close callbacks (see "Close and connection end"), and adds the
   session-request helper (see "Session registry"): no behaviour or API change, and the existing client and
   `ClientSessionHolderTest` tests pass unchanged. A second commit deprecates `ClientSession.client`. Then: the
   internal `Protocol` response hook, the `Opened` marker in the holder's queue, `SessionEvent` in
   `ClientSessionOperations.notify`, and the one-opening rule for holders (see "Holders"). It's a breaking change to
   stable v1 API and behaviour, so it needs a release note and reviewed API dumps on its own.
4. **Client side:** types, registration, setup and delivery, effective grants and pending permissions, close, with
   the client tests.
5. **End-to-end** tests in `:acp-integration-test`.
6. **Docs and checks:** the `Protocol` KDoc and `CLAUDE.md` updates, `:acp:apiDump` with a reviewed diff, then
   `./gradlew check` (see "Deliverables").

## What the spec requires (v1)

- **Opt-in.** The client advertises `clientCapabilities.subagents: {}`. Without it, the agent MUST NOT send
  `subagent_update`, `session_message` or `session_message_chunk`, including during replay (`sub:52-59`, `sub:525`).
  It sends `session` tool call content only to a client that advertised it, without the MUST NOT keyword
  (`sub:59`, `tc:357`).
- **Announcement.** The first `subagent_update` for an unknown `update.sessionId` announces a child. Later ones patch
  it. The outer `sessionId` is the immediate parent, which allows arbitrary nesting (`sub:86`, `sub:142`). The
  announcement MUST precede every request or notification bearing the child's id, including live `session_message`s
  naming it (`sub:88-95`). The agent MUST NOT guess parentage (`sub:150`). Only `update.sessionId` is required, and it
  is unique on the connection (`sub:97-101`).
- **Patches.** `title`, `description`, `capabilities`, `state`, `cwd`, `additionalDirectories` and `_meta`: omitted
  means unchanged, `null` clears, a value replaces. `capabilities` is replaced as a whole, and in v1 `_meta` is too.
  `{ "cancel": null }` and `capabilities: null` both revoke cancel (`sub:131-136`). The `_meta` rule is not on the page: it
  comes from the RFD (`rfd:139`, `rfd:141-145`) and the schema.
- **Streams.** A `subagent_update` goes on the parent's stream (outer `sessionId` = parent). Everything else about the
  child goes on the child's stream (outer = child). In v1, the child's work state exists only as
  `subagent_update.state` on the parent's stream, and nothing is duplicated (`sub:332`, `rfd:1246-1249`).
- **Work state** (`sub:330-420`). `running`, `requires_action`, `idle` (optional `stopReason`, including `error` with an
  optional JSON-RPC `error`, plus `usage` and `_meta`) and `unknown`. Unrecognized states and stop reasons are kept.
  - The agent MUST report `running`/`idle` when it observes child foreground work starting, resuming or stopping.
  - It MUST report `unknown` when observability is actually lost.
  - Work may start and stop many times (`sub:352`). The subagents page ties state reports to observed work, not to
    assignments (`sub:372-373`), so work may also start without the parent assigning anything.
  - A v1 child has no prompt and no prompt response (`sub:332`, `sub:380`).
- **Messages** (`pt:40-116`, `sub:274-285`, `sub:318-329`). `session_message` (an upsert with participant ids and links between the two views) and
  `session_message_chunk`. Each view goes on the stream of the session whose transcript it belongs to. Delivery is
  the agent's own business, and the agent reports only views it observed.
- **Restrictions** (`sub:422-436`). The client must not prompt, load, resume or close a child. `session/cancel` is
  allowed only while the child's current `capabilities.cancel` is granted. The agent ignores a `session/cancel` for a
  child without the grant, and SHOULD reject any other request that is not permitted for a child with `-32602`
  (`sub:433`).
- **Cancellation** (`sub:438-485`):
  - Cancelling work also cancels the descendant work it waits on, while background children may continue.
  - The agent reports cancellation from actual evidence: a cancellation that races with already-ended work does not
    change that work's outcome (`sub:455-456`).
  - Closing a parent cancels all descendant work and needs no terminal notification (`sub:480`, `sub:483`).
- **Replay** (`sub:493-533`):
  - `session/load` replays child associations and history best-effort, and everything replayed MUST be sent before
    the response.
  - Snapshots of state and grants sent before the response are history. Fresh snapshots come after it, as ordinary
    patches; no new announcement phase is needed.
  - `session/resume` has no replay, but controls still wait for a successful answer.

## Model layer (`:acp-model`, all `@UnstableApi`)

- **Move `MaybeUndefined`** from `model.v2` (`acp-model/.../model/v2/MaybeUndefined.kt`) to
  `com.agentclientprotocol.model`, which v2 models already import from (for example `Usage`). v1 models must not
  import a v2 type.
  - Update every v2 usage in the same change. A deprecated typealias wouldn't keep v2 source-compatible, because
    Kotlin doesn't reach nested classes (`MaybeUndefined.Value`, `.Undefined`) through a typealias, and it wouldn't
    cover top-level extensions either.
  - Regenerate the API dump and review it.
- **New capability:** `ClientCapabilities.subagents: SubagentCapabilities? = null` in `model/Capabilities.kt`,
  appended as the last constructor parameter. `ClientCapabilities` is a data class, so this changes its constructor
  and `copy`; that's accepted for an `@UnstableApi` member. `SubagentCapabilities` is an empty marker with `_meta`.
- **New `SessionUpdate` variants** in `model/SessionUpdate.kt`, with the discriminators `subagent_update`,
  `session_message` and `session_message_chunk`. Add them to the hand-written `SessionUpdateSerializer`, which today
  decodes unknown discriminators as `UnknownSessionUpdate`.
  - `SubagentUpdate`: `sessionId`, then `MaybeUndefined` `title`, `description`, `capabilities`, `state`, `cwd`,
    `additionalDirectories` and `_meta`;
  - `SessionMessage`: `messageId` (the existing v1 `MessageId`), then `MaybeUndefined` `senderSessionId`,
    `recipientSessionId`, `senderMessageId`, `recipientMessageId`, `content: List<ContentBlock>` and `_meta`. For
    `content`, `null` **or `[]`** clears it, and an unparseable block is skipped, not fatal (Rust `VecSkipError`);
  - `SessionMessageChunk`: `messageId`, one `ContentBlock` and `_meta: JsonElement?` (plain optional, not
    `MaybeUndefined`).
- **Lenient decoding (Rust `DefaultOnError`).** A malformed value becomes its default instead of failing the whole
  update:
  - `SubagentUpdate`: `title`, `description`, `capabilities`, `state` and `_meta` become absent. **`cwd` and
    `additionalDirectories` are strict**: a malformed value fails the update.
  - `SessionMessage`: every `MaybeUndefined` field becomes absent. `SessionMessageChunk._meta` becomes `null`.
  - Every field of `SubagentSessionCapabilities`, `SessionCancelCapabilities` and `SubagentCapabilities`, each
    state's `_meta`, `ErrorStopReason.error`, `Idle.usage`, and `ClientCapabilities.subagents` itself.
  - Check what the existing `MaybeUndefined` decoding helper does with errors before reusing it: the strict fields
    must not be swallowed. Re-check each field against `client.rs` with `check-specification`.
- **Capabilities and state types:**
  - `SubagentSessionCapabilities(cancel: SessionCancelCapabilities?, _meta)` and `SessionCancelCapabilities(_meta)`;
  - open unions `StateUpdate` (Rust `v1::client::StateUpdate`, `client.rs:1244`) and `IdleStopReason` (Rust
    `client.rs:1420`), with the Rust names in the v1 package `com.agentclientprotocol.model`:
    - `StateUpdate`: `Running`, `Idle`, `RequiresAction`, `Unknown` (the real `unknown` state, `sub:367-370`, `sub:413-420`) and `Other`
      (an unrecognized state; keeps the discriminator and payload). Use `Other` for unrecognized values, as Rust
      does, because `Unknown` is a real state here. Note this differs from v2's Kotlin `StateUpdate`, where `Unknown`
      means unrecognized.
    - `IdleStopReason`: the v1 `StopReason` values, `Error` (with an optional JSON-RPC `error`) and `Other`.
  - **Why dedicated v1 types.** In Rust, v1 `StateUpdate` exists only for subagents: it's behind
    `unstable_subagents` and used only by `SubagentUpdate.state` (`client.rs:1013`), since v1 has no `state_update`.
    - Reusing v2's `model.v2.StateUpdate` would cross the version boundary (v1 models must not import v2 types).
      It also lacks `error` and the real `unknown` state, and it would tie v1 deserialization to future v2-only
      states. Rust keeps the v1 and v2 types separate, with the same shape.
    - Reusing v1's `StopReason` for `Idle.stopReason` doesn't work: it's a closed, stable enum used by
      `PromptResponse`, with no `error` payload and no way to keep unrecognized values. Rust keeps it as is and adds
      `IdleStopReason` too.
    - A version-neutral shared type (like `MaybeUndefined`) was rejected: it would tie two separate schemas together,
      unlike `MaybeUndefined`, which is a serialization helper with no protocol meaning.
  - Kotlin shape: `StateUpdate.Idle(stopReason: IdleStopReason? = null, usage: Usage? = null, _meta: JsonElement? =
    null)`; `IdleStopReason` is a sealed class with `EndTurn`, `MaxTokens`, `MaxTurnRequests`, `Refusal`,
    `Cancelled`, `Error(error: JsonRpcError? = null)` and `Other`.
  - Decoding edge cases, all from Rust: a malformed or known-but-invalid `stopReason` decodes as no stop reason.
    `Other` only takes unrecognized discriminators, so a malformed *known* state is not `Other`: through
    `DefaultOnError` on `SubagentUpdate.state` it becomes an absent `state`. `IdleStopReason.Other` keeps its fields
    except `stopReason`, `usage` and `_meta`. Test each case.
  - `Idle` (Rust `IdleStateUpdate`, `client.rs:1308`) has the flattened stop reason, `usage: Usage?` (the existing v1
    `Usage` model; omitted or `null` means not reported) and `_meta`. In Rust, `usage` sits behind
    `unstable_end_turn_token_usage` and is deserialized with `DefaultOnError`, so a malformed `usage` becomes
    `null` without failing the snapshot. Match that, and test it.
- **New `ToolCallContent` variant:** `ToolCallContent.Session(sessionId: SessionId, _meta: JsonElement? = null)`,
  `@UnstableApi`, with the discriminator `session` (`tc:336-360`, `sub:314-316`; Rust `ToolCallContent::Session(SessionReference)`
  behind `unstable_subagents`, `tool_call.rs:564-598`). It's a display-only reference to a session that the tool
  call operates on, such as a child it spawned or waits on.
  - Upstream doesn't change stable v1: `SessionReference` is only in `schema/v1/schema.unstable.json`. Kotlin has no
    feature gates, so the variant lives in the stable sealed class, marked `@UnstableApi`, as `PlanUpdateV2`,
    `PlanRemoved`, `SessionInfoUpdate` and `UsageUpdate` do in the stable `SessionUpdate`.
  - It's a **source-breaking** addition to a stable sealed class: an exhaustive `when` over `ToolCallContent` needs
    a new branch (with an opt-in) or an `else`, and code compiled earlier throws `NoWhenBranchMatchedException` if
    it meets the variant. Only a client that advertises `subagents` can receive it. Rust's enum is
    `#[non_exhaustive]`, so Rust has no such break. It goes into the release note.
  - Leaving it out is worse: `ToolCallContent` has no fallback for unknown variants, so a client that advertises
    `subagents` would fail to decode every `tool_call` and `tool_call_update` carrying a reference, and lose the
    whole update (see "Side findings").
  - `_meta` decodes leniently (Rust `DefaultOnError`), with the same helper as the other subagent models.
  - Its KDoc says that in v1 it needs the `subagents` client capability, that the referenced session must already
    be known through session setup or an announcement, and that the reference is display-only: it grants no
    controls and says nothing about the referenced session's work.
  - `V1ToolCallContent.toV2OrNull` (`model/v2/conversion/ToolCallConversions.kt`) is exhaustive, so it gets a
    `Session -> null` branch until v2 has its own variant.
- **Serializers.** Write them by hand, like other structs with `MaybeUndefined` fields. Add JSON tests for:
  - absent versus `null` on every patch field;
  - `capabilities` replaced as a whole;
  - round-tripping unrecognized states and stop reasons;
  - `idle` with `error`.

## Agent side

### Model

The SDK doesn't run subagents. A child's work may be a coroutine in this process or a subroutine inside a native agent
process the SDK wraps. The app gives the SDK an object with the child's event stream and a cancel callback. The SDK:

1. collects the events and routes each one to the parent's or the child's stream;
2. routes `session/cancel` to the child while it is granted;
3. ties the collection to the parent's lifetime;
4. reports `unknown` when the stream ends while the child is active.

The app reports everything else itself, including `running`/`idle`, following the spec. This mirrors the v2 runtime,
where the app reports state and the SDK only closes what the app left open (`agent/v2/Agent.kt`, `runTurn`). v1
children use the v2 state model (`rfd:838`).

### Public API (`com.agentclientprotocol.agent`, all `@UnstableApi`)

The shape follows v2's agent API, because the RFD gives v1 and v2 subagents one ownership and directed-message model (`rfd:838`, `rfd:1236`), and the
user wants one shape for both versions. "One shape" means similar structure, not shared types. The v2 types will most likely be separate
declarations in `agent.v2`, because `SessionUpdate` and the client operations differ between versions. Keep the two
shapes as close as reasonably possible without contradicting the established patterns of each version. The SDK hands
the child's operations to an app factory, as v2's `AgentSupport.createSession(parameters, client)` does. During the
parent's replay, the factory replays the child's history through those operations before it returns, as v2's
`resumeSession` does.

The declarations below match `agent/AgentSubagents.kt`; their KDoc is abbreviated.

```kotlin
/**
 * What the SDK gives the factory that builds a child: the child's own operations, bound to its id.
 *
 * @property client the child's operations. They apply the routing rule (see "Routing"), and fail until the child's
 * announcement has been sent, except for sending the announcement itself
 * @property subagents the child's own subagents, for announcing grandchildren
 */
@UnstableApi
public class AgentSubagentContext internal constructor(
    public val sessionId: SessionId,
    public val client: ClientSessionOperations,
    public val subagents: AgentSubagents,
)

/**
 * A subagent the app exposes to the client. Built by an [AgentSubagentFactory].
 */
@UnstableApi
public interface AgentSubagentSession {
    /**
     * The child's live work after its announcement, as the subagents spec defines it.
     *
     * A SubagentUpdate for this child goes on the parent's stream, where it patches the child and carries its work
     * state. Every other update goes on the child's own stream. The SDK collects this once, after the factory
     * returns, in the child's session context, so it should be cold (or hot with replay). For a child replayed
     * during the parent's `session/load`, collection starts once the transport has accepted the load response. It
     * may be empty for a history-only child.
     */
    public val events: Flow<SessionUpdate> get() = emptyFlow()

    /**
     * Called on `session/cancel` for this child while the current cancel grant is in effect. Report the outcome
     * through [events]. The SDK does not stop the collection. A cancel that arrives with a grant in effect while the
     * factory still runs is held until it returns; each held cancel is then delivered if the grant still holds and
     * the child is still registered.
     */
    public suspend fun cancel() {}
}

/**
 * Builds a child for [AgentSubagents.announce]. Follows `ClientOperationsFactory` on the client side.
 */
@UnstableApi
public fun interface AgentSubagentFactory<out S : AgentSubagentSession> {
    /**
     * Builds the child. When called from the parent's replay, send the child's announcement and recorded history
     * through [context] before returning. The SDK collects the returned session's events afterwards.
     */
    public suspend fun createSubagent(context: AgentSubagentContext): S
}

@UnstableApi
public class AgentSubagents internal constructor(private val bound: SessionWrapper) {
    /**
     * Registers [sessionId] under [parent], calls [factory] with the child's context, then collects the returned
     * session's events. Returns the session once the child's announcement has been sent and [factory] has returned.
     *
     * [parent] defaults to the session this object is bound to. It may name a live, announced descendant of that
     * session, for relays that learn about nested children from a flat event stream.
     */
    public suspend fun <S : AgentSubagentSession> announce(
        sessionId: SessionId,
        factory: AgentSubagentFactory<S>,
        parent: SessionId? = null,
    ): S { /* ... */ }
}

/**
 * The subagents of the current session: a root session or a subagent. `null` when the client didn't advertise
 * `subagents`: run the child without exposing it.
 */
public val CoroutineContext.subagents: AgentSubagents?
```

- `AgentSubagentContext` and `AgentSubagents` are final classes with internal constructors, like the client's
  `ClientSubagentSession`: only the SDK creates them, the app only consumes them, and no SDK API takes either
  as input, so a final class can gain members later without breaking apps. The types the app implements,
  `AgentSubagentSession` and `AgentSubagentFactory`, are interfaces.
- The accessor is nullable instead of an `isSupported` flag, so the compiler forces the capability check. No other
  SDK API uses a support flag. It also matches the provisional v2 shape, a nullable `subagents` parameter (see
  "Looking ahead to v2"). `AgentSubagentContext.subagents` stays non-null, because a child exists only when the
  client supports subagents.

- `factory` comes before `parent`, so a call that names no parent reads `announce(id, factory)`. Because `parent` is
  the last parameter, the trailing-lambda syntax isn't available: a lambda goes inside the parentheses, wrapped in
  `AgentSubagentFactory { context -> ... }` (the SAM constructor of the `fun interface`). The app can also implement
  the factory as a named class (for example `RestoreReviewer(record)` and `StartReviewer(queue)`).
- The id goes to `announce`, not to the session, because the SDK needs it before the factory runs, to bind the
  child's operations. This is the same reason v2's `resumeSession` receives the id. `AgentSubagentSession` has no
  `sessionId`, so the two ids can't disagree.
- There's no `isReplay` flag. The app calls `announce` either from the parent's replay code or from its live code, so
  it already knows the mode, as the v2 SDK knows it by calling `resumeSession` or `createSession`. The SDK uses the
  timing only internally (see "Replay").
- There's no per-child `replayHistory()` hook. The v1 root hook exists only because v1's `AgentSupport.loadSession`
  gets no client operations (#150, `e5f8c31`). v2's `AgentSession` has no hooks, and a hook would bring a v1-only
  pattern into the shared shape.
- `AgentSubagents` is bound to one session and stays valid for that session's lifetime, not only inside the call that
  obtained it. After the session is closed, `announce` fails. There is no SDK-side handle type and no `update`
  method, because patches are ordinary events.
- No subagent factory on `AgentSupport`: the agent starts children itself, so nothing on the client side triggers
  their creation, and the SDK would never call such a method on its own.

### `announce` semantics

1. No capability check: without `subagents` the accessor is `null`, so `announce` can't be reached.
2. Resolve the parent (`AgentSubagents.resolveParent`):
   - If the bound session is itself a child, it must be announced and still registered, or
     `IllegalStateException` (`SubagentSessionWrapper.checkAnnounced`). Otherwise a factory could announce a
     grandchild before its own announcement and put traffic on an unannounced stream.
   - `parent == null`, or the bound session's own id: the bound session;
   - otherwise it must be an announced subagent that is still registered and lies below the bound session
     (`isDescendantOf` walks the `parent` links), or `IllegalArgumentException`. "Registered" means not yet removed
     by subtree cleanup; a child whose feed has ended still counts.
3. Register a `SubagentSessionWrapper` (below) under the parent with `Agent.registerSubagent`. It is one update of
   the connection's `SessionTable` (see "What the SDK tracks per child"), which checks both rules that span roots and
   subagents:
   - the child's root is still the root registered under its id, or `IllegalStateException` ("Session … is
     closed"): it was closed, replaced by a re-opening, or its load failed;
   - `sessionId` is not registered on the connection, as a root or a subagent, or `IllegalArgumentException`.
4. Call `factory.createSubagent(context)` in the child's context (`executeWithSession`).
5. **Enforce the announcement first.** The first thing sent for the child must be a `SubagentUpdate` whose
   `sessionId` is the child's, and the factory must send it through `context.client.notify` before it returns, live
   and during a replay. `events` are collected only afterwards, so their first item isn't special.
   - Until the announcement has been sent, the child's client operations (permission, fs, terminal, elicitation,
     `notify` of anything else) fail with `IllegalStateException`, so nothing about the child can overtake it. Every
     operation but `notify` calls `checkCanSend`, which is `checkAnnounced`, and an own-stream update checks it
     under the child's lock.
   - If **nothing has been sent yet** and the factory throws or returns, the child is dropped: `endFactory` moves it
     from pending to dropped in the same write that ends the factory's run, and `unregisterSubagent` removes it from
     the table by identity, so its id is free again. Nothing more is sent, and `announce` throws
     `IllegalStateException`. This includes a `CancellationException` from the app's factory while the caller is
     active. `announce` must never pass it on as a `CancellationException`: the caller's coroutine is still active,
     and a foreign one would tear down its scope, usually the parent's prompt flow. That's the bug class #131 fixed
     for a peer's `-32800`. A cancelled caller's own `CancellationException` passes as is.
   - If the factory throws **after** the announcement went out, the child exists on the wire. A
     `CancellationException` from a cancelled caller is handled the same way.
     - The child stays registered until subtree cleanup, like a child whose feed ended: its id stays unique and it
       can still be named as a `parent`.
     - `announce` rethrows the factory's exception unchanged. No collection starts, because there is no session.
       The one exception is a `CancellationException` that the app's factory throws while the caller is still
       active, the same case as for `events` below: `announce` wraps it in an `IllegalStateException` with the
       original as its cause, so it can't tear down the caller's scope. A `CancellationException` of a cancelled
       caller passes as is.
     - The child's context stays valid: `context.client` and `context.subagents` belong to the child, not to the
       factory call, so work the factory launched before throwing can keep sending.
     - `session/cancel` for the child is logged and ignored: the factory's session deferred completes with `null`,
       so there is no `cancel()` to call.
     - For a live child, the SDK sends one `SubagentUpdate` for the child (`reportFactoryFailure`) that sets
       `capabilities = null` if a grant is in effect, and `state = StateUpdate.Unknown` if the last state the factory
       sent (`factoryState`, see "What the SDK tracks per child") is `Running`, `RequiresAction` or `Other`. If
       neither applies, it sends nothing. The caller can't correct the child itself: a second `announce` fails on the
       registered id, and the root's `notify` rejects any `SubagentUpdate`. The client also learns that cancel no
       longer works, because `session/cancel` is a notification and an ignored cancel can't report an error.
     - The correction is sent at once, under the child's lock and without suspending, so a cancelled caller doesn't
       prevent it. It is wrapped in `runCatching`, as the feed-end `unknown` is: if the child was removed meanwhile,
       or the protocol is closed, nothing is sent.
     - While the root's replay window is open, the SDK sends nothing: history grants are never in effect, and the
       client treats the child's state as unconfirmed after the load anyway.
6. After the factory returns, the collection of `events` starts in the child's context, in a scope owned by the root
   session (see "Lifetimes"), through `root.replayWindow.runAfterClose`: right away for a live announcement, and
   when the window closes, after the parent's load response, for a replayed child.
7. Return the session once the factory has returned, after the announcement. This is the caller's ordering point.
   For example, the parent may then send its own `session_message` naming the child (`sub:88-93`). `announce` waits
   for nothing else: a cancelled caller reaches the factory, and is handled as a factory failure in step 5.

### Routing

The rule applies to every update sent for the child: from `events`, from `context.client.notify`, or from
`currentCoroutineContext().client.notify` in the child's context. It's implemented in the child's operations,
`SubagentClientOperations` (a subclass of the root's `RemoteClientSessionOperations` in
`agent/internal/RemoteClientSessionOperations.kt`), and the collector sends through the same path:

| Update | Outer `sessionId` |
|---|---|
| `SubagentUpdate` with `sessionId` = this child | the child's parent |
| `SubagentUpdate` for any other id | rejected with `IllegalArgumentException`: announce grandchildren through `subagents.announce` |
| anything else, including `session_message`/`session_message_chunk` | the child |

- In a root session's context, any `SubagentUpdate` through `client.notify` or the prompt flow's
  `Event.SessionUpdateEvent` is rejected with `IllegalArgumentException` pointing to `subagents.announce`. The SDK must
  see every announcement and grant.
- In a root session's context, `session_message` and `session_message_chunk` fail with `IllegalStateException`
  ("Client does not support subagents capability") when the client didn't advertise `subagents`. The subagents page
  says an agent MUST NOT send those updates unless the client advertised `subagents` (`sub:59`, `init:241-242`).
  - The check sits in the root's `RemoteClientSessionOperations.notify`. `client.notify`, the prompt flow's
    `Event.SessionUpdateEvent` (`agent/internal/RootSessionWrapper.kt`, `RootSessionWrapper.prompt`) and replay all go through it, so one
    check covers every path. It follows the fs, terminal and elicitation checks in the same file, which use
    `error(...)` with the same message format.
  - It throws rather than dropping with a log: the app made an explicit call that breaks a MUST NOT, and a silent
    drop would hide the bug and lose content the app meant to show. Inside a prompt flow the throw fails the turn.
    The app checks first with `currentCoroutineContext().subagents != null`.
  - The same check covers a `tool_call` or `tool_call_update` whose `content` contains `ToolCallContent.Session`
    (`needsSubagentsCapability`): the pages say an agent sends `session` content only to a client that advertised
    the capability, without the MUST NOT keyword of the three updates (`tc:357`, `sub:59`), so this check goes beyond
    the stated keyword. It's a scan of one list per tool-call update.
  - Children need no check, because a child exists only when the client advertised `subagents`. `subagent_update`
    needs none either: a root's `notify` always rejects it (above).
  - The KDoc of `SessionUpdate.SessionMessage` and `SessionUpdate.SessionMessageChunk` says they need the
    `subagents` client capability.
- The SDK doesn't validate or rewrite patch contents.
- A child's own `SubagentUpdate` goes through `SubagentSessionWrapper.sendSubagentUpdate`, everything else through
  `sendSessionUpdate`. Both send under the child's lock, without suspending, inside `root.replayWindow.send`, which
  suspends only while the root's load is being answered (see "Replay"). So each sender's updates reach `Protocol` in
  emission order, and per-session ordering holds.

### What the SDK tracks per child (`SubagentSessionWrapper`)

The state that the child's rules connect is one immutable value in one atomic, written only under the child's lock
and read without it (abbreviated from `agent/internal/SubagentSessionWrapper.kt`):

```kotlin
private enum class Phase { PENDING, ANNOUNCED, DROPPED, REMOVED }

private data class State(
    val phase: Phase = Phase.PENDING,
    val cancelGranted: Boolean = false,
    val factoryRunning: Boolean = true,
    val factoryState: StateUpdate? = null,
)

private val lock = SynchronizedObject()
private val state = atomic(State())

// The session the factory returned, or null if it threw or the child was removed first.
private val factorySession = CompletableDeferred<AgentSubagentSession?>()
```

- **`phase`:**
  - `PENDING` until the announcement has been sent;
  - `ANNOUNCED` only once it was, so an operation that sees it can't overtake the announcement;
  - `DROPPED` for a child that was never announced: its factory failed or returned first, or its root was removed
    while it was pending;
  - `REMOVED` for an announced child that subtree cleanup removed.

  Every operation fails outside `ANNOUNCED`, except the announcement itself while `PENDING`.
- **`cancelGranted`:** whether cancel is currently granted. It's updated from each own `SubagentUpdate` that goes
  out live, from every path (`events`, `context.client.notify`, the context's `client`), because the grant decides
  which `session/cancel` the client may send:
  - `capabilities` omitted: unchanged;
  - `capabilities` `null`, or `cancel` null/absent: no grant;
  - `cancel` non-null: granted.

  The grant is published **before** the update is sent, so a `session/cancel` that the client sends right after
  receiving the grant is routed, and restored if the send fails; a reader may have seen the new grant meanwhile.
  The initial value is no grant. Only live updates count; see "Replay" for history.
- **`factoryRunning` and `factoryState`:** whether the factory still runs, and the last live `state` snapshot that
  the child's operations sent while it ran, from any path. `factoryState` is used only when the factory throws after
  the announcement (see "`announce` semantics", step 5). Ending the factory's run and dropping a child that never
  announced itself is one write (`endFactory`).
- **The lock** (a `SynchronizedObject`) makes each own `SubagentUpdate` send atomic with its tracking, and orders
  every send, own-stream updates included, against dropping or removing the child. It is held only around
  non-suspending sends.
- **`factorySession`:** completed after the write that ends the factory's run or removes the child, outside the lock.
  Held cancels wait on it (see "Incoming requests on a child id").
- **The state sent through `events`:** the collection keeps the last `state` it sent in a local: none, a state, or
  cleared. It's used only to decide whether a feed that ends owes `unknown`. State sent through `client.notify` is
  not seen. This follows the existing runtimes: v1's `RootSessionWrapper.prompt` and v2's `runTurn`
  (`terminalIdleSent`) inspect only the flow they collect, and `client.notify` goes straight to the wire.
- **Its parent,** for the nesting check (`isDescendantOf`) and for the stream its `SubagentUpdate`s go on, and its
  **root** (`parent.root`), whose subtree scope and replay window it uses. The wrapper doesn't record its children:
  subtree cleanup finds a root's subagents in the `SessionTable`.
- **The child's context.** `RootSessionWrapper` and `SubagentSessionWrapper` extend `SessionWrapper`
  (`agent/internal/SessionWrapper.kt`), the supertype of sessions with client operations, which NES sessions don't
  extend. It declares `sessionId`, `clientOperations`, `root` and `subagents`, so `CoroutineContext.client` and
  `CoroutineContext.subagents` resolve the session through `sessionWrapper(...)` and return a child's own
  operations in its context, and `.agent` works as for roots. The child's `client` is a `SubagentClientOperations`
  for the child's id, gated until the announcement, and applies the routing rule.

`Agent` keeps the roots and subagents of a connection in one atomic `SessionTable(roots, subagents)`, so each rule
that spans both is checked and applied in one update: a subagent registers only while its root is registered, a
root is opened, replaced or removed together with its subagents, and root and subagent ids stay apart.

### Incoming requests on a child id

- **`session/cancel`** (`SubagentSessionWrapper.cancel`, which the `SessionCancel` handler calls before it looks for
  a root):
  - The grant is checked on arrival, before anything suspends. Without a grant in effect, the cancel is logged and
    ignored, since a notification can't get an error. A cancel without a grant is never held. That includes a cancel
    while a replaying factory runs: a grant sent in the replay window is history.
  - With a grant in effect, the handler awaits `factorySession`. Once the factory has returned, that's immediate.
    While it still runs, the cancel is **held** until it returns: the factory can send a grant, and the client can
    send `session/cancel` for it, before the factory returns, so a cancel that arrives then must not be lost. Every
    cancel held this way is delivered once the factory returns, each by its own handler, outside the call to
    `announce`.
  - At delivery, the grant and the registration are checked again: a held cancel whose grant was revoked
    meanwhile, or whose child was removed, is dropped.
  - A factory that throws completes `factorySession` with `null`, so its held cancels are dropped, and so is every
    later cancel for that child: there is no session to call, and the SDK has already revoked the grant on the wire.
    Removing the root completes it with `null` too, so held cancels end even if the factory never returns.
  - Delivery calls `AgentSubagentSession.cancel()` in the child's context. If it throws, the exception is logged; a
    notification has no response to fail. Only the handler's own cancellation propagates.
  - The SDK doesn't stop the collection, and doesn't report `cancelled` itself. The app reports the actual outcome
    (`sub:455-456`).
  - Cancel is still routed after the feed has ended, because `unknown` doesn't revoke a grant (`sub:419`).
- **Every other session method on a child id** fails with an explicit "session X is a subagent" error through
  `acpFail`. That covers `session/prompt`, `set_mode`, `set_model`, `set_config_option`, `close`, `delete`, `fork`,
  `load` and `resume`, which the page doesn't permit for a child (`sub:430`, `sub:434`). `acpFail` throws
  `AcpExpectedError`, which `Throwable.toJsonRpcError` (`protocol/Exceptions.kt`) maps to `-32602` Invalid params. So
  the agent answers the `-32602` that the page says it SHOULD send for a request that is not permitted for a child
  (`sub:433`). `Agent.checkNotSubagent` (`agent/Agent.kt`) raises it, and `getSessionOrThrow` calls it before it
  answers "not found".
- **A root opened with a subagent's id.** `session/load` and `session/resume` reject the id up front through
  `checkNotSubagent`. For `session/new` and `session/fork`, the app chooses the id, so `createSession` checks it in
  the same table update that registers the root, and fails the request with `IllegalStateException` ("already
  registered on this connection as a subagent"). The subagent stays registered.

### Feed end and failure

- If the collection **completes or throws** while the last `state` sent through `events` is `StateUpdate.Running`,
  `StateUpdate.RequiresAction` or `StateUpdate.Other` (an unrecognized state), send
  `SubagentUpdate(sessionId = child, state = StateUpdate.Unknown)`. Log the exception at `warn`: the SDK is
  recovering as the spec intends, and the app's work didn't necessarily fail.
  - The send runs under the child's lock as a live update (a collection starts only once the replay window has
    closed), in `runCatching`, as `reportIdle` does in `v2/Agent.kt`: a dead protocol or a removed child must stay
    silent.
  - A thrown flow means the SDK lost its view of the child, not that the work failed. In a relay the native child
    may still be running. `idle(error)` would invent an outcome, which the subagents page forbids: `unknown` means the agent
    cannot currently determine the foreground activity (`sub:367-370`), `error` is only for "a failure that ends the
    child's foreground work" (`sub:380`), and a lost feed is reported as `unknown`, with no final status invented
    for the child's unfinished work (`sub:415`, `sub:420`).
  - This differs from v2's `runTurn`, which reports `idle` with no stop reason when the prompt flow throws. There the
    flow is the turn, so a throw proves the turn ended. Here `events` only observes work that runs elsewhere.
  - When the app knows its own work failed, it catches the failure and emits `idle(error)` through `events` before
    the flow ends. The last state is then `idle`, so the SDK sends nothing. The KDoc of `events` says so. The same
    holds for `idle(cancelled)` after the app's `cancel()` stopped the work.
- If the last `state` is `StateUpdate.Idle`, `StateUpdate.Unknown`, none or cleared, send nothing.
- If the collection is **cancelled** because the parent closed or the connection ended, send nothing (`sub:480`, `sub:483`).
- A `CancellationException` from `events` counts as cancelled only if the collector's own job is no longer active.
  If the job is still active, the exception came from the app's flow (for example an uncaught `withTimeout`, or a
  channel cancelled elsewhere), and it's a feed failure like any other: log it, send `unknown` under the rule above,
  and let the collector complete normally without rethrowing.
  - The question is not who threw it, but whether the client can still see the child. When the SDK cancels the
    collection, the child is being torn down with its parent or the connection, and the page needs no terminal
    notification for that (`sub:480`, `sub:483`). When the app's flow ends while the parent is alive, the client still
    shows the child, and the page says an agent that can no longer observe a child's work reports `unknown`
    (`sub:415`, `sub:420`).
  - The SDK doesn't send `idle(cancelled)` for it, even after a routed `session/cancel`. On the client, a child's
    `idle(cancelled)` marks its tool calls cancelled and answers its pending permission and elicitation requests
    (`sub:463`, `sub:472`). For a relay, a dead feed doesn't show that the native child stopped, and the page says
    that an agent which can no longer observe the child reports `unknown` (`sub:455`), so the SDK doesn't invent a
    cancelled outcome. An app that knows its work
    was cancelled emits `idle(cancelled)` through `events` before the flow ends, as it does for `idle(error)`.
    The KDoc of `events` says both.

  The collection, abbreviated from `SubagentSessionWrapper.startCollection`:

  ```kotlin
  root.subtreeScope.launch(asContextElement() + CoroutineName("Subagent $sessionId events")) {
      var eventsState: StateUpdate? = null
      val failure = try {
          session.events.collect { update ->
              clientOperations.notify(update)
              if (update is SessionUpdate.SubagentUpdate) eventsState = update.state.update(eventsState)
          }
          null
      } catch (e: CancellationException) {
          // A cancellation from the app's flow while this job is active is a feed failure.
          if (currentCoroutineContext().isActive) e else throw e
      } catch (e: Throwable) {
          e
      }
      onFeedEnd(failure, eventsState)  // logs; sends `unknown` if this job is active and eventsState is active
  }
  ```
- After the feed ends, the child stays registered: its id stays unique, cancel routing still works, and it can still
  be named as a parent. It's removed only by subtree cleanup.

### Lifetimes

- Each `RootSessionWrapper` owns a supervisor scope for its subtree's collections, `subtreeScope`. It's created
  lazily, so a session without subagents keeps no job on the connection, and `cancelSubtreeScope()` cancels it when
  the root is removed: when the root session is closed, after `AgentSession.close()` returns, when a re-opening of
  its id replaces it, and when its load fails. The connection's end cancels it too. One child's collection failing
  doesn't affect others.
- The root gets that scope from an internal `Protocol` method, so the connection's end cancels it without a hook:

  ```kotlin
  /**
   * Creates a scope for work that belongs to this connection but outlives a request; it ends with the protocol. It
   * uses the dispatcher of the scope passed to this protocol, not the handlers', so slow work in it doesn't delay
   * handlers.
   */
  internal fun newConnectionScope(name: String): CoroutineScope =
      CoroutineScope(scope.coroutineContext + SupervisorJob(protocolJob) + CoroutineName(name))
  ```

  - It's parented on `protocolJob`, which `close()` cancels and which the read loop's end closes (`protocolJob` and `close()` in `protocol/Protocol.kt`).
    That covers an explicit close, the transport's end and the cancellation of the parent scope.
  - It uses the dispatcher of the scope the app passed to `Protocol`, not the handler dispatcher. An in-process
    child's `events` is often the work itself and may run long or do CPU work. On the single handler thread it would
    delay every handler on the connection, `session/cancel` included, and serialize all children with each other.
    No guarantee depends on that thread: per-child order comes from the sequential collection, and the ordering
    points (`announce` returning, grants recorded before the send) are suspensions and atomic state. Using the
    app's dispatcher also keeps test schedulers in effect.
  - It's `internal` because `Agent` is in `:acp` with `Protocol`. It carries no ACP knowledge. The client uses it
    too, for the subagents' openings.
- **Subtree cleanup** is what the SDK does for every descendant of a removed root, at every depth. `Agent.removeRoot`
  (on close and on a failed load) and the replacement in `createSession` (on a re-opening) do it in this order:
  1. One update of the `SessionTable` removes or replaces the root, and removes every subagent whose root it is, so
     no child can be registered under a root that is gone. `removeRoot` removes the root by identity, so a root that
     replaced it stays. The ids are free from then on, `session/cancel` for them is ignored, and they can't be named
     as a `parent`.
  2. `cleanUpSubtree` cancels the root's subtree scope, and with it every collection of `events`. No `unknown` is
     sent, because the feed ended by cancellation. For an in-process child whose flow is the work, this also stops
     the work. For a relay it only stops forwarding.
  3. It calls `remove()` on each removed subagent: under the child's lock, a pending child becomes dropped and an
     announced one removed, so no send follows, and `factorySession` completes with `null`, which ends its held
     cancels. Its `AgentSubagents` and client operations then fail with `IllegalStateException`.

  The SDK calls no app code for the children: not `cancel()`, and there is no per-child close hook. Stopping the
  descendants' work, background children included (`sub:480`), and freeing their resources belongs to the app's
  root `AgentSession.close()`.
  - `cancel()` doesn't fit: it stops only foreground work, reports an outcome nobody needs after close, and is tied
    to the client's grant.
  - A per-child close hook was considered and deferred. v2 has no per-session close hook
    (`AgentSupport.closeSession`), and the app already owns the tree it announced. It can be added later without
    breaking anything.
- **When it runs.** In v1 only a root can be closed, since `session/close` on a child id is rejected. So subtree
  cleanup runs in these cases:
  - **`session/close` on the root** (only when the agent advertises `close`): first the app's `close()`, then subtree
    cleanup, then the response. No child *update* reaches the wire after the close is answered. Children may still
    send final updates while the app's `close()` runs, which is harmless. If `close()` throws, there is no
    cleanup: the parent stays registered (the `SessionClose` handler in `agent/Agent.kt` calls `removeRoot` only after `close()` returned), so its children do too.
    Updates are the only guarantee. A request that a child already had in flight (permission, fs, terminal or
    elicitation), and the `$/cancel_request` the SDK sends for one whose call the cleanup cancelled, are accepted
    and may still reach the client after the response. This is documented in the KDoc of `AgentSubagents`.
    A close of an id that is neither a root nor a subagent, unknown or already closed, gets an empty result without
    any app code, since ACP makes close idempotent (`docs/protocol/v1/session-setup.mdx`, "Closing a session").
  - **`session/load` or `session/resume` of an id that is still open:** the SDK keeps accepting it, as the agent
    did before subagents, and the new root replaces the old one. Once the app's `loadSession` or `resumeSession`
    has returned, before the replay and the response, `createSession` replaces the root and drops the old subtree in
    one table update, then cleans it up, so the replay can announce the same ids again and no update for an old
    child follows the response. The old root's turn and `AgentSession` are left alone: the SDK doesn't close them,
    so stopping the old children's work is up to the app. A factory that throws leaves the old root and its subtree
    as they were. If the new load fails, the id is absent afterwards, and the old root isn't restored. A re-opening
    while the old root's close runs keeps the new root, because that close removes its root by identity.
  - **The connection ends:** subtree cleanup without calling the app's `close()`. Only step 2 needs work, and the
    connection scope's cancellation does it. Steps 1 and 3 follow on their own: no request can arrive any more, and
    sends fail on a closed protocol. Today v1 calls no app code on disconnect, for roots either. A "connection
    closed" hook for apps would be a separate change for roots and children together.
- A child whose feed ends doesn't cancel its descendants' collections. In a relay, they may still be running natively.
- Cancelling a child calls only that child's `cancel()`. Stopping the descendants its work waits on (`sub:459`) is
  the app's job.

### Replay (`session/load`)

The spec defines history by timing: during the parent's `session/load`, everything sent before the response is
history, and fresh snapshots come after it (`sub:508`). The app starts every child replay itself, because child
registrations don't survive a reconnect and only the app knows which children existed. So children are replayed from
the parent's `AgentSession.replayHistory()`, which runs inside the replay window of the whole subtree.

- The parent's `replayHistory()` calls `announce` for each recorded child, with a factory that replays:
  - the factory sends the child's announcement and recorded history through `context.client` before returning;
  - it announces recorded grandchildren through `context.subagents`, which repeats the same pattern;
  - it returns the live session, or one with empty `events` for a history-only child.
- **The window.** A root that `session/load` opens gets an open `ReplayWindow` (`agent/internal/ReplayWindow.kt`),
  which it owns as `RootSessionWrapper.replayWindow`. Every other root gets one that is closed from the start, so the
  same code serves both. Its state is one value in one `MutableStateFlow`: `null` once closed, otherwise
  `Open(historySends, closing, deferredStarts)`. Abbreviated:

  ```kotlin
  internal class ReplayWindow(open: Boolean) {
      val isOpen: Boolean                                     // open or closing
      fun runAfterClose(start: () -> Unit)                    // runs start now, or once when the window closes
      suspend fun <T> send(send: (isLive: Boolean) -> T): T   // counts a history send, or waits while closing
      suspend fun awaitHistorySends()                         // marks it closing, waits until no history send runs
      fun close()                                             // closes it and runs the deferred starts
  }
  ```
- **History sends are counted.** Every send of the root's subtree, a child's own `SubagentUpdate`s and its
  own-stream updates alike, runs inside `replayWindow.send`:
  - while the window is open and not closing, the send is history: it's counted before it starts and uncounted once
    it has reached the transport, and it gets `isLive = false`, so its grant is never in effect and its state
    doesn't count as the factory's last state;
  - while the window is closing, the send waits until the window closes, and is then live;
  - once the window is closed, the send is live at once.
- **Answering the load.** After `replayHistory()` returns, `createSession` calls `awaitHistorySends()`, which marks
  the window closing and waits until no history send is in flight. So every history send reaches the transport
  before the response, and each update lands on the side of the response it counts for. Without it, a send that
  read the window as open could reach the transport after the response, which the client would take as live while
  the agent had recorded it as history (`cee1b06`, `deed1e4`).
- **The root's own updates aren't counted**: they go straight through `RemoteClientSessionOperations`. So only those
  that the replay sends before it returns are surely history.
- The window closes from the `onResponseQueued` hook of the load's `RequestOutcome`, which runs right after the
  transport accepted the response, before `afterResponse`. It doesn't close in `afterResponse`: that runs a dispatch
  later, and the client already treats everything that follows the response on the wire as live.
- Closing runs the starts that `runAfterClose` deferred, so the SDK starts collecting a replayed child's `events`
  after the parent's load response. Its updates are fresh patches, not a new announcement (`sub:508`, `sub:512`).
  - The collections are launched into the root's subtree scope, without waiting for them. `afterResponse` then calls
    the root's `postInitialize()`. In the other order, a slow `postInitialize()` would keep every child's state
    unconfirmed and its cancel disabled on the client (`sub:499-502`).
  - A child's fresh `SubagentUpdate`s and the parent updates from `postInitialize()` share the parent's stream and
    may interleave. The SDK orders only each sender's own updates, and both come after the response.
  - If `postInitialize()` throws, the started collections keep running. If the protocol is closing, the launch into
    the cancelled scope does nothing.
  - `session/new` and `session/resume` have no replayed children, so this order applies only to `session/load`.
- **A failed load** drops every registration made during the attempt, and the root with them:
  - if the replay throws, `createSession` removes the root (`removeRoot`) and then closes the window, so the sends
    that wait for it wake up and fail on the removed children;
  - if the response never reaches the transport, because it can't be built or the load is cancelled, the window is
    still open when the request's `onCompletion` runs, and it does the same.
- **Known limitation.** A request batched with the `session/load` that sends such an update for the loaded subtree
  after the replay hangs, and the load with it: the batch's one response frame waits for both. The `AgentSubagents`
  KDoc says so.
- Children of a resumed parent (`session/resume`, no replay) are announced live, for example from `postInitialize`.
  Snapshots sent before a resume response are current observations, not history (`sub:507`). The client applies
  their grants only after the resume succeeds, which needs nothing on the agent side.
- Ancestor chains: before live traffic for a child, its ancestors must be announced in parent-before-child order
  during this load/resume (`sub:512`). This follows from the parent check in `announce`.
- **Forks need no SDK work.** A v1 `session/fork` replays nothing (only `session/load` passes a replay to
  `createSession`), and copying history "does not itself create live child runtimes" (`rfd:1099-1106`; the stable
  page has no fork rule), so a fork starts with no children and the source keeps its own. If the app's fork copies
  child history, the app MUST remap the copied ids in message participant fields and in `session` tool call content,
  including references to the forked root. The SDK doesn't rewrite update contents, so the remap stays with the app.
  The copied children reach the wire only when the fork is loaded later, from its `replayHistory()` through
  `announce`. The duplicate-id check in `announce` catches a missing remap only when both trees are loaded on one
  connection.
  - KDoc on `AgentSupport.forkSession` (documentation only, stable API) states both points: the remap, and that
    copied children are announced from `replayHistory()` when the fork is loaded.

### Examples

In-process child, with separate factories for the live and replay paths:

```kotlin
class Reviewer(private val ctx: AgentSubagentContext, private val work: ReceiveChannel<Task>) : AgentSubagentSession {
    override val events: Flow<SessionUpdate> = channelFlow {
        send(SessionUpdate.SubagentUpdate(ctx.sessionId, title = MaybeUndefined.Value("Reviewer"),
            capabilities = MaybeUndefined.Value(SubagentSessionCapabilities(cancel = SessionCancelCapabilities()))))
        for (task in work) {
            send(SessionUpdate.SubagentUpdate(ctx.sessionId, state = MaybeUndefined.Value(StateUpdate.Running())))
            // the task, as the incoming view in the child's transcript, before the child responds to it
            send(SessionUpdate.SessionMessage(task.messageId, senderSessionId = MaybeUndefined.Value(task.parentId),
                content = MaybeUndefined.Value(task.content)))
            // ... the child's own updates via send(...); requests via ctx.client
            val idle = StateUpdate.Idle(IdleStopReason.EndTurn)
            send(SessionUpdate.SubagentUpdate(ctx.sessionId, state = MaybeUndefined.Value(idle)))
        }
    }
    override suspend fun cancel() { /* stop the current task; the loop reports idle(cancelled) */ }
}

class StartReviewer(private val queue: ReceiveChannel<Task>) : AgentSubagentFactory<Reviewer> {
    override suspend fun createSubagent(context: AgentSubagentContext) = Reviewer(context, queue)
}

class RestoreReviewer(private val record: ChildRecord) : AgentSubagentFactory<AgentSubagentSession> {
    override suspend fun createSubagent(context: AgentSubagentContext): AgentSubagentSession {
        context.client.notify(record.announcement)
        record.history.forEach { context.client.notify(it) }
        record.children.forEach { context.subagents.announce(it.id, RestoreReviewer(it)) }
        return if (record.runtimeAlive) Reviewer(context, record.resumeQueue()) else object : AgentSubagentSession {}
    }
}

// in the parent's AgentSession.prompt flow
currentCoroutineContext().subagents?.announce(SessionId("rev-1"), StartReviewer(queue))

// in the parent's AgentSession.replayHistory()
val subagents = currentCoroutineContext().subagents ?: return
store.children(sessionId).forEach { subagents.announce(it.id, RestoreReviewer(it)) }
```

Relay over a native agent process, with flat spawn events and explicit parents:

```kotlin
override suspend fun postInitialize() {
    val subagents = currentCoroutineContext().subagents ?: return
    scope.launch {
        native.spawned.collect { info ->
            subagents.announce(
                SessionId(info.id),
                AgentSubagentFactory { ctx -> NativeChild(ctx, native, info) },
                parent = info.parentId?.let(::SessionId),
            )
        }
    }
}

class NativeChild(val ctx: AgentSubagentContext, val native: NativeAgent, val info: NativeInfo) : AgentSubagentSession {
    override val events = flow {
        emit(SessionUpdate.SubagentUpdate(ctx.sessionId, title = MaybeUndefined.Value(info.name), ...))
        emitAll(native.events(info.id).map { it.toSessionUpdate(ctx.sessionId) })
    }
    override suspend fun cancel() = native.interrupt(info.id)
}
```

Messages need no API. A parent → child message is the parent's outgoing `session_message` on its own path (prompt flow
or `client.notify`), plus the child's incoming view in the child's `events`. The app links them with
`senderMessageId`/`recipientMessageId`.

The task a parent gives a child, the first one included, SHOULD be reported as that incoming `session_message`,
before the child's response to it, and SHOULD NOT be a `user_message_chunk`, which would attribute it to the human
user (`sub:282-285`). When the agent doesn't know the sender, it omits `senderSessionId` and must not assume the
parent. A one-shot child, announced for one delegation and never given more work, conforms (`sub:146`): its
`events` ends after its `idle`, and the SDK sends nothing more (see "Feed end and failure").

## Client side

The user decided the client's type structure in the earlier discussion, and confirmed the delivery and routing
details below (decision log, question 7).

### Operations

- `SubagentOperations` is a client-only interface in `com.agentclientprotocol.client` (decision log, question 20):

  ```kotlin
  @UnstableApi
  public interface SubagentOperations {
      public suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations
  }
  ```

  - `ClientSessionOperations` doesn't inherit it. The app's operations implement it to support children, and the
    client checks `operations as? SubagentOperations`, as it checks `as? FileSystemOperations` today
    (`Client.handleSessionRequest` in `client/Client.kt`). Nested children work through the same interface on the child's operations.
  - It stays a plain interface, not a `fun interface`: the client finds it by `as?` on the operations object, and a
    lambda couldn't also be the `ClientSessionOperations`.
  - Not in `common`: `common` imports nothing from `client` or `agent` today, and `ClientSessionOperations` is also
    the agent's view of the client (`RemoteClientSessionOperations`), where the method would compile and throw. The
    fs, terminal and elicitation mixins live in `common` because both sides implement them; this one has no agent
    counterpart.
  - It's `suspend`, like `ClientOperationsFactory.createClientOperations` and every operations method.
  - It gets only the child's id, as `RemoteClientSessionOperations` does on the agent side. The operations don't hold
    their session: inside every call, the context names it, as for roots. The SDK builds the `ClientSubagentSession`
    from the result, so the child's `operations` is valid for the object's whole life (see "Types").
  - Its KDoc, and the KDoc of `ClientSubagentSession` and of the `subagents` client capability, point to each other,
    because nothing in `ClientSessionOperations` hints at it. It also warns that the parent's stream waits while it
    runs, so it must not wait for a later event of that stream (see "Routing and delivery").
  - **The context it runs in.** The call runs with the parent session in the coroutine context
    (`coroutineContext.baseClientSession`), with one exception. When `loadSession` or `resumeSession` gets ready
    `ClientSessionOperations`, the subagents announced in the root's stream before the answer are set up on the early
    path, before the root's `ClientSession` exists, so the context has no session then. That is the same as for the
    root's own `notify` calls at that point. The KDoc of `SubagentOperations` says so.
  - Unlike `ClientOperationsFactory`, which is to be deprecated (see "Side findings"), this factory is needed: the
    agent creates children, so the app learns about one only when it appears.

### Types

- `BaseClientSession` is a sealed v1 interface (`client/BaseClientSession.kt`). The name follows the `Base` prefix of
  `BaseSessionWrapper`. Its direct subtypes are the `ClientSession` interface and the `ClientSubagentSession` class.
  - Members: `sessionId`, `operations`, `subagents` (the children, named the same on both), and the effective
    `cwd`/`additionalDirectories` (inherited from the parent unless set).
  - No `client`. `ClientSession.client` is deprecated (see "Close and connection end"), so the base type doesn't
    get it and `ClientSubagentSession` never has it.
  - `subagents: List<ClientSubagentSession>` lists the children in announcement order. It only grows: a child that
    failed setup is never in it (see "Failed setup"), and a child whose holder fails after its setup stays in it,
    marked closed (see "Reaping and failure"). The list is sealed, too, when its session's holder fails or its root
    is closed: a setup that finishes later drops its child instead of adding it, and the list stays as it was (see
    "Close and connection end"). A load needs a closed session (question 19), so a reloaded parent is a new object
    with a new list; the old object's list stays as it was. Each read returns a snapshot.
  - The list lives in the parent's holder (`ClientSessionHolder.subagents`), because on the early path children are
    added before the root's `ClientSession` exists. Its KDoc says that a `subagent_update` whose child isn't in
    `subagents` is one the SDK didn't accept (the child's setup failed, the update arrived after the session was
    closed or failed, or the id belongs to another session, see "Malformed announcements"), and that a listed child
    may be closed because its own stream or an ancestor's failed or its root was closed. It also says that a
    session's list has every child its history announced at that session's own `Opened`, while each child's list
    completes at the child's `Opened`, which nothing orders against its parent's.
  - `cwd: String` and `additionalDirectories: List<String>` are computed on read: the child's own value if it has
    one, otherwise its parent's effective value (`sub:232`). A root's come from its `parameters`, with
    `additionalDirectories ?: emptyList()`. The root's parameters are known when the opening call is made, so the
    root's holder keeps them (`RootSessionHolder.recordOpening`) and a child's values work on the early path too.
    Clearing either field with `null` makes the child inherit it again (`sub:136`), and the two are inherited
    independently.
  - `operations` is valid on both kinds for the object's whole life, because both are built after their operations
    exist: a root from the opening call, a child from `createSubagentOperations` (question 20). It's the app's link
    from a session to its own per-session object, so the app needs no map.
  - Shared KDoc lives on `BaseClientSession` and its members. Overrides add KDoc only where their behaviour differs
    in an important way.
  - A new context accessor, `coroutineContext.baseClientSession`, returns `BaseClientSession`.
    `coroutineContext.clientSession` (`client/BaseClientSession.kt`, kept in the JVM class `ClientSessionImplKt`)
    stays as it is. A third, `coroutineContext.clientSubagentSession`, returns the `ClientSubagentSession` and
    throws for a root session or none.
  - Adding `subagents` to `ClientSession` breaks external implementations of that interface. This is accepted
    because the member is `@UnstableApi`.
- `ClientSubagentSession` has no prompt, mode, model, config or close, and no config or mode state either (decision
  log, question 8). A child's `config_option_update` and `current_mode_update` (`sub:265-272`) reach its
  `notify` like any other update, as in v2, where the client keeps no config flow and reports changes as updates.
  `ClientSessionImpl.trackState` is root-only: a child's update must never touch a root's `currentMode` or
  `configOptions`.
- `ClientSubagentSession` is a final class with an `internal` constructor, `(holder, operations, protocol)`, not an
  interface with an `Impl` (decision log, question 18). Only the SDK creates children, when the agent announces them;
  v2's `ClientSession` sets the precedent; and adding a member to a final class is non-breaking. The cost: app tests
  can't fake a child. The parent's consumer builds it when it reaches the child's announcement, from the operations
  that `createSubagentOperations` returned and the announcement's patch, so it never exists without operations.
  Registration creates only the internal holder. Its public members:
  - `parentSessionId: SessionId`. There's no `parent` object: on the early path a child is built while its root's
    history is delivered, before the root's `ClientSession` exists (it's built from the response), so a `parent`
    getter would have nothing to return then. The app already links the two in its own objects, because the
    parent's operations created the child's;
  - `title: String?` and `description: String?`, `null` when not reported or cleared;
  - `state: StateUpdate?`. `null` means no confirmed current state: before a fresh snapshot arrives after the
    boundary (see "History and live updates"), and after a live `state: null` patch, which leaves the child's activity
    unconfirmed and does not report `idle` (`sub:135`). `StateUpdate.Unknown` is different: the agent confirmed that observability
    is lost. There's no last-known value: a history snapshot is never shown as current;
  - `canCancel: Boolean`, the effective cancel grant (see "Effective cancel grant");
  - `cancel()`, which throws `IllegalStateException` locally when no grant is in effect or the child is closed, like
    `Client.authStatus`. It checks the grant itself, from the same snapshot as the closed flag, so it never acts on a
    stale read of `canCancel`. It answers the child's permission requests pending at that moment, even if the send
    fails; later requests reach the app (see "Pending permission requests").

  **These members, and `subagents` and the effective directories on both kinds, are plain getters, not
  `StateFlow`s** (decision log, question 21). Every change to them reaches the app as an event in a stream it
  already receives: a patch or an announcement in the parent's `notify`, applied before that `notify` runs
  (question 18), or the parent's `Opened`, at which held-back values are applied or dropped. A flow beside the
  stream would be a second change channel with different timing: a collector on another thread could see a value
  before the event that caused it, and conflation would skip values `notify` sees. That's the mixed model question
  18 rejected, and the reason `currentMode` and `configOptions` are deprecated.
  - **Contract:** inside a `notify` of the parent's operations, the getters reflect every event delivered so far,
    including the current one. Elsewhere they return the latest applied value.
  - **One value.** Everything the agent reported for the child, and whether it is closed, is one immutable `Values`
    in one atomic, so a patch lands in one write, and closing and the parent's `Opened` can't interleave with it.
    Each getter reads one snapshot, so any thread may read them, but values read one after the other may come from
    different moments, and a computed `cwd` may combine ancestors' values from different moments.
  - During a turn, a root's updates come from the buffered `ClientSession.prompt` flow, so the getters may be ahead
    of it. The KDoc says to read the update, which carries the patch, to show what it changed.
  - A UI that wants a flow updates its own from `notify`, for example `roster.value = parent.subagents`, so it
    follows stream order.

  Both `state` and `canCancel` stay public: the SDK computes them anyway to enforce the grant and to drive pending
  permissions, and the app would otherwise have to copy the page's grant rules (`sub:134`, `sub:424-433`). `cancel()` is not on the base type.
  Its internal members `applyPatch(update, streamOpened)` and `onParentOpened(applyHeld)` are how the parent's
  consumer updates it (see "History and live updates"), and `markClosed()` ends it when its holder fails or its
  root is closed. The `capabilities` and `state` patches held back until the parent's `Opened` are plain fields,
  `heldCapabilities` and `heldState`, because only the parent's consumer writes them.

### History and live updates (the opening boundary)

**The problem.** During `session/load` the agent replays history as `session/update` before it answers, and the
answer carries the current state. The subagents page makes the successful response the freshness boundary for child work
state and grants when replay is requested (`sub:508`). Without replay (v1 `session/resume`), updates before the
response are current, but controls wait for success (`sub:502`, `sub:507`). A failed attempt invalidates whatever
arrived during it (`sub:503`). The client has to know where the response fell among the updates, and v1 couldn't
tell the app before this change: the factory got the response before the older history drained into `notify`, and
the early overloads returned it only after delivering some live updates. The same gap is behind the deprecated root
`configOptions`/`currentMode` (see "Side findings").

**Public API: the response goes into the stream** (a breaking change, decision log, question 18). It follows the v1
prompt `Event` (`common/Event.kt`) and Rust's `SessionMessage::PromptResponse`. The declarations below match
`common/SessionEvent.kt` and `common/ClientSessionOperations.kt`; the KDoc of `SessionEvent` is abbreviated:

```kotlin
public sealed class SessionEvent {
    public class Update(public val update: SessionUpdate, public val _meta: JsonElement? = null) : SessionEvent()

    /**
     * Marks the point from which this stream is live: updates before it came before the answer of the call that
     * opened the root session, and updates after it are current.
     *
     * ### Delivery
     *
     * - A successful opening delivers exactly one [Opened] to its operations, before any live update.
     * - An opening call that fails before the agent's answer arrives delivers none.
     * - Once the answer has arrived, the call can still fail: if its caller is cancelled, or `notify` throws, while the
     *   call delivers [Opened] and the updates that arrived before the session took over. [Opened] may already have
     *   been delivered then, so treat a failed opening call as a failed opening, whatever events the operations got.
     *
     * Only the client runtime delivers it; agent code can't create one.
     *
     * @property response the answer of the call that opened this session, with its state at this point; `null` for a
     * subagent, which no call opens: its state starts unconfirmed and comes from later updates
     */
    public class Opened internal constructor(public val response: AcpCreatedSessionResponse?) : SessionEvent()
}

// ClientSessionOperations
public suspend fun notify(event: SessionEvent)

// A non-overridable extension, so agent code keeps calling client.notify(update)
public suspend fun ClientSessionOperations.notify(notification: SessionUpdate, _meta: JsonElement? = null) {
    notify(SessionEvent.Update(notification, _meta))
}
```

- `SessionEvent` lives in `common` next to `Event`, and is stable API, because a stable signature uses it.
- **One rule for every stream:** every operations object, root or child, gets at most one `Opened`, before any live
  update, and exactly one unless its stream fails. Everything after it is live. An opening that fails before its
  answer gets no `Opened`: the marker is delivered only after the request has returned, so a call that fails or is
  cancelled delivers none, and failing the holder drops a marker that is still queued. An opening can still fail
  *after* its answer, while the marker and the updates queued behind it are delivered (see "Delivering the
  marker"). The operations may then already have had their `Opened`, but the call still throws, and the id can be
  opened again.
- **One event at a time.** The KDoc of `ClientSessionOperations.notify` states that the client delivers a session's
  events one at a time, in arrival order: the next one, and the updates of a running prompt turn, wait until
  `notify` returns. So `notify` must not wait for a later event of its own session (see "Delivering the marker").
- **The shared interface.** `ClientSessionOperations` is also the agent's view of the client, so the change must not
  leak there:
  - `Opened` has an `internal` constructor, so agent code can't send it. `RemoteClientSessionOperations.notify`
    throws `IllegalStateException` for it (`requireUpdate`), since only an SDK bug could reach that branch. Its KDoc
    says only the client runtime delivers it.
  - The extension must not be a member with a default body: a client implementer could override the wrong
    `notify` and miss `Opened`. Agent call sites stay source-compatible but need recompiling.
- **Whether history was replayed stays internal.** It's a fact about the client's own request, the app already
  knows it, and `Opened` arrives after the events it would describe. Adding a property to `Opened` later is
  non-breaking.

**Where the response is observed: an internal `Protocol` hook.** `Protocol` runs a hook synchronously in the read
loop when a successful response arrives, before it reads the next message. It knows nothing about ACP. Like Rust's
ordered response handling, but without a barrier: Kotlin's read loop calls it inline.
- `OutgoingRequest` (`protocol/Protocol.kt`) has `onResponse: ((JsonElement) -> Unit)? = null`. The entry goes
  into `pendingOutgoingRequests` before `sendFrame`, so the hook is registered before the request is sent. The batch
  path keeps `null`.
- `handleResponse` (`Protocol.kt`) calls it in the `JsonRpcSuccessResponse` branch only, just before
  `response.complete(...)`, inside `runCatching`: a failing hook is logged, and the caller still gets its response.
- An `internal` `sendRequestRaw(method, params, sessionId, onResponse)` overload on `Protocol`. The public override
  delegates to it with `null`. `RpcMethodsOperations` doesn't change.
- An `internal` typed `Protocol.sendRequest(method, request, onResponse: (TResponse) -> Unit)` in
  `protocol/Protocol.extensions.kt`. `RpcMethodsOperations.extensions.kt` stays generic and doesn't know
  `Protocol`. It decodes the response once, inside the raw hook, calls `onResponse` with it, and returns the same
  value. A decoding failure skips `onResponse`, and the caller sees the same error as with the plain overload. The
  encode, `JsonNull`→`{}` and decode steps are `encodeRequestParams` and `decodeResponseResult`, `internal` helpers in
  `RpcMethodsOperations.extensions.kt` that both overloads use.
- The hook must not suspend, block or throw. Waiting on it would hold every session's inbound traffic and deadlock on
  any hook that waits for the connection.
- It doesn't run for an error, for a closed protocol, or for a response that arrives after the call has returned.
  A cancelled call keeps its hook while it waits, a bounded time, for the peer's answer to its `$/cancel_request`, so
  the hook may run for a call that then ends with a `CancellationException`, also for a response that arrives during
  that wait. The caller's failure path must undo what the hook did, which is why a failed opening call fails its
  holder. An earlier version stripped the hook before that wait; `9e17613` removed that, since the failure path
  undoes it anyway.
- Rejected:
  - `await()` on the response: the caller resumes through a dispatch, after later notifications may have been
    queued;
  - `invokeOnCompletion`: it works, but the ordering is hidden, it also runs on errors and cancellation, and a
    failing handler goes to the coroutine exception handler;
  - `RequestOutcome.afterResponse`: it's for this side's reply to an incoming request, and it's launched, so
    dispatched;
  - a suspending hook: no benefit here, and it blocks the connection and can deadlock;
  - a public hook on `RpcMethodsOperations`: binary-breaking for callers and breaking for implementers, and its
    contract is easy to misuse. It can become public later as an additive overload.

**Where the marker goes.** The four opening calls (new, load, resume and fork in `client/Client.kt`) all run one
private `Client.openSession` inside `ClientSessionRegistry.withOpeningCall`, and give the typed overload this hook
(from `openSession`):

```kotlin
val sessionResponse = request { response ->
    val sessionHolder = claimedBeforeRequest ?: sessions.claimOnAnswer(call, sessionIdOf(response), sessionParameters)
    sessionHolder?.let { sessions.markOpened(it, response) }
}
```

- For load and resume, the root's holder was claimed before the request (`claimBeforeRequest`). For new and fork, the
  id first appears in the response, so the hook claims it (`claimOnAnswer`) and marks it, back to back.
- `ClientSessionRegistry.markOpened(root, response)` moves the root's state from `Claimed(call)` to
  `Answered(call, closing = false)` in one update of the registry's snapshot (see "Session registry"), queues
  `Opened(response)` into the root's queue with `trySend` (`RootSessionHolder.queueOpened`), and then queues
  `Opened(null)` into every descendant in the snapshot that update replaced (`SubagentSessionHolder.markOpened`,
  which also resolves the child's held permission state). It returns `false` and queues nothing if the root has no
  claim, was already answered, or its holder failed.
- The hook runs on the read loop's coroutine, not on `handlerDispatcher`, so it touches only the queues and the
  atomic snapshot.
- A child registered once the root is answered gets `Opened(null)` as its first queue item, from `registerChild`,
  right after its registration, on the read loop, before any of its updates. The answer and the registration are
  updates of one atomic, so they order themselves: a child in the snapshot that the answer replaced gets its marker
  from the answer's walk, and a child whose registration replaced an answered snapshot gets it from the
  registration. So each child gets its marker exactly once.
- **Invariant:** when the hook runs, every descendant's queue is still open. A child's queue closes only after
  it has delivered its `Opened` and its parent's holder has completed (see "Holders"), and one opening per holder
  means the root's queue is open whenever its response can arrive (see "Holders"). So the marker never has to go
  through live delivery.
- With a `ClientOperationsFactory`, the order is still correct: the factory runs after the response, then the drain
  delivers history, `Opened` and live updates in queue order. Only the factory's `sessionResponse` argument stays
  early, which is why the factory is to be deprecated (see "Side findings").

**Delivering the marker.** The consumer of a root's queue (`RootSessionHolder.deliverEarly` for ready operations,
run as an `async` in `openSession`, and `drainHistory` for a factory) stops at the marker and returns it without
delivering it: only the opening call knows whether its request succeeded.
- After the request has returned, the opening call runs `RootSessionHolder.completeOpening(session, opened)` in its
  own coroutine, cancellably. It resolves the children's held-back values, delivers the marker as
  `SessionEvent.Opened` to `notify` (no prompt can be active yet), closes the queue, delivers the rest of it, checks
  for cancellation once more, and completes the holder's `session`. That is app code, so it doesn't run in
  `NonCancellable`.
- A cancellation of the caller, or a `notify` that throws, while it runs fails the opening like any failed opening:
  `withOpeningCall` ends the call in one update that makes the root `Failed`, then `failRootTree` fails the holder
  and its tree, the rest of the queue goes to `globalSessionUpdateHandler`, and the id can be opened again once the
  tree has left the map. This holds even though the operations may already have the marker. Delivering in
  `NonCancellable` instead would leave a cancelled caller without its session but with the id still taken, and would
  run app code uncancellably.
- A `CancellationException` that app code throws while the caller is still active becomes an
  `IllegalStateException`, so a caller never mistakes a failed opening for its own cancellation. One helper,
  `callApp` (`client/internal/CallApp.kt`), does it for `createClientOperations`, the early delivery, every delivery
  during the opening (`deliverDuringOpening`, the factory path's history drain included), and
  `createSubagentOperations`. A cancellation of the caller itself passes as is.
- Before the switch to the session, every update and the marker pass the one queue with its one consumer at a time,
  so the arrival order holds by construction.
- **After the switch,** a holder delivers its updates one at a time, in arrival order, under its fair
  `liveDelivery` mutex (`ClientSessionHolder.handleOrQueue`):
  - an update that finds the queue closed takes the mutex, waits for the holder's `session` deferred to complete
    (`join`, so a failed holder doesn't fail the update), and then delivers it, or reports it undelivered for a
    failed holder, so the registry hands it to `globalSessionUpdateHandler`;
  - the handlers reach the mutex in arrival order, nothing before it on the non-suspending arrival path takes it,
    and it is fair, so the next update waits until `notify` returns;
  - a prompt turn calls `holder.awaitLiveDeliveries()` after its response arrives and before it closes its update
    channel, so the turn's updates held behind a slow delivery, such as a subagent's setup, precede its response
    event;
  - so `notify` must not wait for a later event of its own session.

  This replaced a late-delivery chain plus a fast path for an open session, under which a `notify` that suspended
  was overtaken by the session's next update, so a subagent's message chunks could reorder (`d33808b`).

**Replay requested.** The opening call claims the root's holder with
`claimBeforeRequest(call, sessionId, replayRequested, parameters)`: `replayRequested` is `true` for `session/load`
and `false` for resume. `claimOnAnswer`, for new and fork, passes `false`. The claim's winner stores the opening's
`replayRequested` and parameters on the root's holder (`recordOpening`), where they outlive the claim. Only a root has
it; child holders read `root.appliesHeldState`, which is `replayRequested != true`. It's read only at `Opened`. It
describes the request, not the method: in v2 it would be `replayFrom != null`.

**Applying child state, in queue order.** A child's work state and grants come from `subagent_update` patches in its
*parent's* stream. The holder of that stream, not `ClientSessionImpl`, applies them, because on the early path its
consumer runs before any `ClientSessionImpl` exists (`RootSessionHolder.deliverEarly`). For each queued item, the
consumer applies it before handing it to the prompt flow or `notify` (`ClientSessionHolder.deliverItem`): an
announcement sets the child up, and a patch is applied through `SubagentSessionHolder.applyPatch(update,
streamOpened)`. So the app never sees an update whose effect isn't visible yet, and never sees state ahead of the
stream. Each consumer phase passes `streamOpened` as a constant (`false` before the marker, `true` after it, and
`true` in live delivery), so the held-back fields have one writer by construction. After the switch, live delivery
keeps arrival order (above).

| Item | Before `Opened` | After `Opened` |
|---|---|---|
| `title`, `description`, `cwd`, `additionalDirectories` | applied (history the client already shows can stay visible, `sub:501`) | applied |
| `capabilities`, `state` | held back on the child | applied: `canCancel` becomes `capabilities.cancel != null`, and `state` becomes a confirmed snapshot |
| `Opened` itself | n/a | before delivering it, `resolveHeldSubagentState()` calls `onParentOpened(applyHeld = root.appliesHeldState)` on each listed child: the held-back values are dropped after a load and applied otherwise |

If the opening call fails before its answer, nothing gets `Opened`. However it fails, the held-back values go away
with the failed holders: the root's failure cascades to every descendant (see "Holders"), also when it comes after
the answer, and a child may then already have had its `Opened(null)`.

A child's pending permission requests are the exception to applying in queue order: they follow wire order, at
arrival (see "Pending permission requests").

### Routing and delivery

- **Registration.** The client's `session/update` handler (`client/Client.kt`) calls
  `ClientSessionRegistry.deliverSessionUpdate` (see "Session registry"). That function sorts each update when it
  arrives, synchronously, before anything that can suspend (`queuedItemFor`), and registers a
  `SubagentSessionHolder` for a newly announced child as part of it (`registerChild`). The update is then handed to
  the parent's holder, tagged with the result (see "Sorting at arrival"). The parent's consumer creates the
  `ClientSubagentSession` when it reaches the announcement (see "Setup"), and applies later patches just before
  they're delivered (see "History and live updates").
  - **Why synchronously:** `Protocol` runs each notification handler up to its first suspension point before it
    handles the next message (`Protocol.handleIncomingFrame` in `protocol/Protocol.kt`, on the single-threaded `handlerDispatcher`), but it
    doesn't wait for the handler to finish. Delivering to the parent's `notify` runs app code and can suspend. If the
    holder were created after that, the child's next update would go to `globalSessionUpdateHandler` as
    "unconnected", and its next request would fail with "session not found".
  - **Layering:** the check lives in `ClientSessionRegistry`, which `Client`'s handler calls with the decoded
    `SessionNotification`, and which also creates speculative holders. `Protocol` learns nothing about
    `SessionUpdate` types. Its only addition is the ACP-agnostic internal response hook (see "History and live
    updates"), and its only ACP-specific knowledge stays `$/cancel_request` and the caller-supplied `SessionId` on
    outgoing requests.
  - **Guards:**
    - the lookup and the sorting are functions that aren't `suspend`, so the compiler keeps them from suspending,
      and a comment in `deliverSessionUpdate` says why they must stay that way;
    - regression tests (see "Tests");
    - the ordering guarantee written into the KDoc of `RpcMethodsOperations.setNotificationHandlerRaw`
      (implemented in `Protocol.setNotificationHandlerRaw`), of `setRequestOutcomeHandlerRaw`, and of the
      `setNotificationHandler` extension (`protocol/RpcMethodsOperations.extensions.kt`), so it's a stated contract
      rather than a comment in the read loop. It notes there that an `additionalContext` with a dispatcher would
      break it, because `withContext` dispatches before the handler runs. `AGENTS.md` ("Read-loop ordering and
      hooks") repeats it.
- **Sorting at arrival.** For an update on parent `P`'s stream, the handler finds `P`'s holder
  (`getOrCreateSessionHolderOrNull`; it may create a speculative root holder while an opening call runs; with none,
  the update is unconnected and nothing is registered). It then gives the update one tag:

  | Tag | When | Parent's consumer |
  |---|---|---|
  | `Patch(update, meta, child)` | a `subagent_update` whose `sessionId` is registered as `P`'s child, failed or not (`childOrNull`) | applies the patch to the child object, then delivers the update; if the child's setup failed, there's no object, and it only delivers it |
  | `Announcement(update, meta, child)` | a `subagent_update` whose `sessionId` has no entry in the session map, while `P` and its root are live; `registerChild` creates `child` | runs "Setup" with the holder from the tag |
  | `Update(update, meta)` | every other update, and a rejected `subagent_update` | delivers it |

  - The consumer acts on the tag and never reads the session map again. It runs much later than the handler (it
    waits for the factory, for the app's `notify`, and on the factory path for the response), and the map changes
    meanwhile. For example: an announcement for an id with a speculative holder is rejected; if that holder were
    reaped before the consumer reached the announcement, a consumer that checked again would see a new id and
    register it off the handler thread, after the id's earlier traffic had gone to `globalSessionUpdateHandler`.
  - The handler runs on the single-threaded `handlerDispatcher`, so the tags follow arrival order, which is also
    queue order. Only the sorting adds children.
  - A second `subagent_update` for a child that the consumer hasn't built yet already finds the child registered
    under `P`, so it's a `Patch`. The queue order means the consumer builds the child before it applies the patch.
    "The first `subagent_update` for a child `sessionId` announces that the parent created and owns the child"
    (`sub:86`) works because "first" is decided at arrival.
  - After the switch, every item, an announcement included, goes through live delivery under the holder's mutex
    (see "Delivering the marker"), so the updates after an announcement wait for its setup, which may suspend in
    `createSubagentOperations`, as they do in the queue. The tag and the code that handles it
    (`ClientSessionHolder.deliverItem`) are the same.
- **Malformed announcements.** A child id is "unique on the connection" and the agent "MUST NOT reuse it for an
  unrelated session" (`sub:98-100`), and a `subagent_update` "cannot move an existing session to another parent, name
  its own outer session as the child, or create a cycle" (`sub:142`). The page doesn't say what a client does with a
  violation.
  - A `subagent_update` whose `sessionId` has an entry in the session map and isn't `P`'s child is rejected. It's
    delivered to `P`'s `notify` as a plain update, it isn't applied to any child, it registers nothing, and the SDK
    logs a warning. The holder that owns the id keeps its own traffic. A holder in the map owns its id, failed or not
    (see "Holders"), so "has an entry" is the whole rule.
  - This one rule covers an update that names its own parent, an ancestor (a cycle), another parent's child (a
    reparent), a root that is open or being opened, and an id with a speculative holder (only an update creates
    one, and announcements precede child traffic, so a speculative holder means a root is being opened under that
    id). The tree is never walked to look for a cycle.
  - An unknown parent and a failed or removed parent are already covered: nothing is registered, without a warning,
    and the update goes the way of any update for that parent (see "Holders", "Creation").
  - Failing the connection was rejected: `session/update` is a notification, so there's nothing to answer, and the
    parent's other traffic is fine. Dropping the update was rejected: the app would lose the parent's view of it.
- **Setup.** When the parent's consumer reaches a child's announcement, in queue order, it:
  1. calls `createSubagentOperations(childId)` on the parent's operations, through `callApp`;
  2. builds the `ClientSubagentSession` from the result and applies the announcement's patch to it;
  3. adds it to the parent's `subagents` (`listSubagent`);
  4. starts the child's opening (see "Holders");
  5. delivers the announcement to the parent's prompt flow or `notify`.

  Steps 1 to 4 are `setUpSubagent`, a private method of the parent's `ClientSessionHolder`. The base holder takes the
  connection's `protocol`, the scope for the subagents' openings (`openingScope`) and the `failSubagentTree`
  callback, and a `SubagentSessionHolder(sessionId, parent)` takes them from its parent. Step 4 is
  `SubagentSessionHolder.startOpening(session)`.

  So inside the parent's `notify` for the announcement, the child exists, with its operations and its state.
  - The parent's stream waits while the factory runs, as a root's stream waits for `ClientOperationsFactory`. A
    factory that waits for a later event of the parent's own stream never returns, and the KDoc says so.
  - Meanwhile the child's holder queues its updates and its requests wait for the holder. A permission request has
    joined the child's cancel race at arrival, though, so a cancel, an `idle(cancelled)` or a close still answers it
    while it waits (see "Pending permission requests").
  - If the parent failed or was closed while the factory ran, the parent's `subagents` is sealed, so the child is
    dropped: it is neither listed nor started, and the failure or close that ended the parent also ends the child's
    holder. If only the child's own holder was stopped meanwhile (failed or removed), the child is listed and closed,
    with no opening: `startOpening` finds the opening stopped, keeps the session there for its own subagents'
    directories, and marks it closed. A second setup of one holder throws.
  - The parent's consumer is the one that has the parent's operations: on the early path it's `deliverEarly`, so
    a replayed child gets its operations as soon as its announcement is delivered; on the factory path it's the
    drain after the factory, so the child waits for its parent's answer first. The main case is `session/load` with
    a factory: the agent replays children before the response, and the factory runs only after it.
  - This holds at every depth: a grandchild waits for its child, which waits for the root.
  - Running the factory in the child's own opening was rejected: the child would appear only after the parent's
    `notify` saw its announcement, so the app couldn't look it up there.
  - Each session's updates keep their order. Follow the single-queue rule for `ClientSessionHolder` in `AGENTS.md`.
- **After setup.** All of the child's updates go to its `notify`. There's no prompt flow, because the client never
  prompts a child. Its permission, fs, terminal and elicitation requests go to its operations.
- **Failed setup.** If the parent's operations don't implement `SubagentOperations`, or `createSubagentOperations`
  throws, no `ClientSubagentSession` is created, and only that child's holder fails, through `failSubagentTree`:
  - its queued and later updates go to `globalSessionUpdateHandler`;
  - its requests get an error;
  - the failure is logged, naming the missing interface when that's the cause;
  - the parent's `notify` still gets the announcement and later patches as plain updates, and the child never
    appears in `subagents`;
  - the parent and its other children keep working.

  A `CancellationException` from the factory while the consumer is still active counts as a failure, through
  `callApp`. A real cancellation, such as the connection ending, is rethrown. A setup that fails after the consumer
  was cancelled, or after the child's opening was stopped, fails nothing (`failSetupUnlessStopped`): its stopper
  settles the holder.

  The same holds for a child that was set up and whose holder fails later, for example because its `notify` throws
  before its `Opened`: its later updates go to `globalSessionUpdateHandler` and its requests get an error. Its object
  was already in the parent's `subagents`, so it stays there, **marked closed**: `canCancel` is `false`, `cancel()`
  throws, and later patches in the parent's stream are not applied to it. The list only grows, so removing it was
  rejected. The KDoc of `subagents` says that a listed child may be closed because its stream failed or its root
  closed.

  A grandchild of a failed child can't get operations, because they come from its failed parent, so its holder fails
  the same way, through the cascade in "Holders".

### Holders

Every session id, root or child, has one `ClientSessionHolder` (`client/internal/ClientSessionHolder.kt`): a
`RootSessionHolder` for a root, a `SubagentSessionHolder` for a child (each in its own file in `client/internal`).
Before this change, a holder couldn't host a child: one was created only while an opening was in progress, the
reaping at the end of the last opening failed every holder that hadn't completed, and the holder was typed to
`ClientSessionImpl`. The rules below fix that and keep the invariant of "History and live updates": when the root's
response hook runs, every descendant's queue is still open.

A holder has:
- its `sessionId`, `protocol`, `openingScope` and the `failSubagentTree` callback;
- its `root`, itself for a root;
- one unbounded queue of `QueuedItem`s, with one consumer at a time (a full queue would suspend the read loop
  before it reads the answer that starts the drain);
- the fair `liveDelivery` mutex for the updates that miss the closed queue;
- its `session: Deferred<BaseClientSession>`, which completes when the session takes over and fails when the holder
  fails (`isFailed`);
- its session's `permissions` (see "Pending permission requests");
- the public `subagents` list, with its own seal.

The tree itself is not on the holders: it lives in the registry's snapshot (see "The tree").

- **Type.** The holder holds a `BaseClientSession`, and request handlers look sessions up as `BaseClientSession` and
  call its `operations`.
  - Kotlin doesn't allow `internal` members in an interface (checked by compiling: "Modifier 'internal' is not
    applicable inside 'interface'"), so the sealed type can't carry the runtime's hooks.
  - The few behaviours that differ by type are internal extension functions with an exhaustive `when` over the
    sealed type, in `client/internal/BaseClientSessionRuntime.kt`: `deliverUpdate` (a root's update goes to its
    prompt flow or `notify`, a child's to `notify`), and `executeWithSession` with the context element.
  - Permissions don't need one: each holder owns its session's `PendingPermissions`, a `RootPendingPermissions` or a
    `SubagentPendingPermissions`, and one `session/request_permission` handler serves both (see "Pending permission
    requests").
- **One opening per holder.** A claim (`claimBeforeRequest` or `claimOnAnswer`) succeeds only for a free id, which
  gets a new holder, or for a speculative root holder, and only while the claiming call runs, for every opening
  overload. Opening an id that is open, being opened, failing or a subagent's fails before the request with
  "Session … is already open or being opened" (for new and fork, when the answer names such an id, the call fails
  and sends nothing for it). To load it again, close it first. The `Opener` enum went away.
  - Why: the response hook can put `Opened` only into an open queue, and it must not suspend, so a completed holder
    can't take a second marker. Two concurrent openings of one id would race for the same queue.
  - Before this change, a factory call could claim a holder that a factory call already owned, even a completed one.
    Before #146, holders had no owner, and nothing stopped a second opening; #146 kept that for factory calls to
    limit its scope. Such a reopen returned a session the client never registered, and the replay went to the open
    session as if it were live. `ClientSessionOpenedTest` now pins the refusal ("an opening of an open session fails
    before its request", "an opening of a session being opened fails before its request").
  - It's a behaviour change for factory callers, so it goes into the release note of step 3 (see "Implementation
    order").
- **Creation.** A child's holder is created only by the registration in the `session/update` handler (see
  "Routing and delivery"), through `registerChild`, not through the speculative path. It doesn't depend on the
  running opening calls. It needs a live parent and a live root: each owns its id and hasn't failed. A speculative
  parent counts, because a new or forked session can send updates before its response. Child ids never get
  speculative holders, because a registered child's id is in the map, and malformed announcements are rejected (see
  "Routing and delivery").
- **The tree.** It lives only in the registry's one snapshot: each subagent's entry is
  `Entry.Subagent(holder, failed)`, and each `SubagentSessionHolder` knows its `parent` (and through it its
  `root`). The registry finds a holder's children and a root's descendants by filtering the snapshot (`childrenOf`,
  `descendantsOf`); the map keeps insertion order, so parents come before their children.
  - `registerChild` is one update of the snapshot: it puts the child's entry in only if the root and the parent are
    live and the id is free. If it doesn't, it registers nothing and the update is plain. There's no rollback.
  - From the snapshot that update replaced, it reads whether the root is answered, to queue the child's `Opened`
    (see "Where the marker goes"), and whether the root is closing, to close the child's permissions (see "Close and
    connection end"). So a child registered after the answer, or after the close started, takes its effect from its
    own update.
  - A removed or failed root's entry fails the liveness check, so a registration after the removal, or after the
    failure, stays out of the map. Without that check in the same update, a subagent registered between the
    removal and the end of the close would stay in the map with nothing left to remove it.
  - The public `subagents` list is separate, in the holder, in announcement order, which the parent's consumer
    builds. It has its own seal (`sealSubagents`), set when the holder fails or its root is closed, after the
    snapshot update.
- **One opening per child, until `Opened` and its parent's completion.** Once the parent's consumer has built the
  child (see "Setup"), the child's own opening (`SubagentSessionHolder.runOpening`, started by `startOpening`)
  delivers the child's queue to its operations, setting up grandchildren the way the parent's consumer sets up the
  child. After it has delivered `Opened(null)`, it waits until the parent's holder has completed. Only then does it
  close the queue, deliver the rest, claim the completion and complete the holder. From then on, the child's updates
  go through live delivery under its own mutex, as for roots.
  - **The opening state** is one value in one atomic, which also carries the set-up session (abbreviated):

    ```kotlin
    sealed interface OpeningState {
        val subagent: ClientSubagentSession?
        object NotStarted : OpeningState                                         // setup not finished
        class Running(val job: Job, override val subagent: ClientSubagentSession) : OpeningState
        class Completing(override val subagent: ClientSubagentSession) : OpeningState  // completes the holder next
        class Stopped(override val subagent: ClientSubagentSession?) : OpeningState    // no opening starts any more
    }
    ```

    Patches, the nested subagents' directories and the close reach the session through it before the holder
    completes. `startOpening(session)` launches `runOpening` lazily into `openingScope`, then decides in one update:
    from `NotStarted` it moves to `Running` and starts the job; from `Stopped(null)` it keeps the session closed in
    `Stopped(session)` and cancels the job; any other state means a second setup, and it throws.
  - **Why it waits for the parent's holder.** The root's opening can still fail after its answer, while it delivers
    its marker and the updates queued behind it, and every holder below fails with it. A child that had already
    completed couldn't be failed that way, and would stay live under a failed root. So the later updates of the
    child stay in its queue, and its holder stays incomplete, until the parent's holder has completed. If the
    parent's holder has failed instead, the opening returns and the cascade drains the queue. This holds at every
    depth: a grandchild waits for its parent, which waits for the root.
  - The cost: a child's live updates, and the agent's requests for it, wait until the opening call of the root has
    returned and the root's queue is delivered. During that time the child is already visible in the parent's
    `subagents`, with its state live. An app whose parent's `notify` waits for a live event of a child's stream
    never returns, like any `notify` that waits for a later event of a stream. The KDoc of `ClientSubagentSession`
    says so.
  - An opening checks for cancellation (`ensureActive()`) before it takes each item, before and after `Opened`, and
    nowhere between taking an item and handing it to the operations. The failure cascade and the close cancel openings
    without joining them (see "Reaping and failure" and "Close and connection end"), so an opening that was cancelled
    in the middle of a `notify` leaves the rest of its queue for the drain. Only an item that it took just after
    passing the check can still reach its `notify`.
  - A failure before or at the marker fails the holder. After the marker, a failing `notify` is logged, as for any
    live update (`deliverLive`), and only the opening's own cancellation ends it. A failure after the opening was
    stopped or cancelled fails nothing (`failOpeningUnlessStopped`): its stopper settles the holder.
  - `openingScope` is a scope from `Protocol.newConnectionScope` (see "Lifetimes" on the agent side), which `Client`
    creates once and passes to the registry. So the openings end with the connection, and they don't run on the
    handler thread.
  - Running it in the coroutine of the `session/update` handler that registered the child was rejected (it was the
    first version of question 19). For a parent that is already open, that coroutine is the one delivering the
    announcement to the parent's `notify`, so the child's history and requests would wait until that `notify`
    returned.
  - A child registered after the root's answer finds `Opened(null)` at the head of its queue, so its opening
    completes the holder right after delivering what's queued, once the parent's holder has completed. A child
    registered before the answer, on the early path, gets its history as it arrives, like the root's `deliverEarly`,
    until the root's response adds `Opened`.
  - The app sees a request on a child id only once its holder completes, so during a load that is after the root's
    opening call has returned, as for the root's own requests (`awaitSession`). A permission request is the
    exception in one respect: it joins the child's cancel race when it arrives, and the wait for the holder happens
    inside that race (see "Pending permission requests"). The other request kinds simply wait.
  - Switching a child to live delivery as soon as it has operations was rejected: on the early path that happens
    before the root's response, and the hook would find a closed queue.
- **Reaping and failure.** Only speculative roots are reaped: when the last opening call ends, the same update that
  removes the call removes the speculative roots from the map (`withoutCall`), and `endOpeningCall` then fails each
  of them with its tree (`failRootTree`). A subagent is never speculative, so it isn't reaped when an unrelated
  opening finishes while it waits for its operations. A child holder ends only when:
  - its own setup fails: the parent's operations don't implement `SubagentOperations`, `createSubagentOperations`
    throws, or its `notify` throws before or at `Opened`. A `notify` failure after `Opened` is only logged, as for any
    live update;
  - its parent's holder fails: the failure cascades down the tree, parent first, and each queue goes to
    `globalSessionUpdateHandler`. A speculative parent that gets reaped takes its children with it;
  - its root closes (see "Close and connection end").

  The cascade (`failTree`, under `NonCancellable`) first marks the failing holder failed in the snapshot
  (`withFailed`), so it takes no children from then on, seals its `subagents`, fails the holder
  (`failHolder`: marks its object closed and drains its queue with `failAndDrainQueue`), and then goes on to each child
  of the snapshot it replaced. It stops each child's opening the way close does (`stopOpening`), so an opening can't
  start after its holder has failed. It only cancels a running opening, and doesn't join it: it must not wait for the
  app's `notify`. A subagent's object, once built, is marked closed, and stays in its parent's `subagents`.

  **The first stop settles the holder.** Whoever stops a subagent's opening first fails its holder
  (`markOpeningStopped` returns the state the stop replaced), unless the stop found the opening `Completing`, which
  then completes it. Nothing else fails it:
  - the cascade skips a subagent whose opening is already completing or stopped, with its subtree, and
    `failSubagentTree` returns `false` for it. Both decide through one helper, `stopOpening`, which returns whether
    its stop settles the holder;
  - the close leaves one that an earlier failure or close stopped;
  - an opening, or a setup in `createSubagentOperations`, that fails after its coroutine was cancelled only logs the
    failure. App code that turns the cancellation into another exception would otherwise fail the holder while the
    stopper fails it too: a waiting request could get the wrong error, and two drains of one queue could reorder its
    updates on their way to `globalSessionUpdateHandler`.

  A genuine failure of a running, unstopped opening, or an app `CancellationException` while it is active, still
  fails the holder, through the same stop.

  **A holder in the session map owns its id,** failed or not.
  - A failed subagent keeps its id until its root's tree leaves the map. So its later patches are sorted as patches
    of a failed child, the parent's later `subagent_update`s for it don't announce a second holder, an update for its
    id doesn't get a speculative holder, and no opening claims the id.
  - A failed root keeps its id while its cascade runs: the snapshot marks it `Failed`, so it takes no subagents at any
    depth and an agent request for it fails at once with `-32002`.
  - `failRootTree` removes the root's tree from the map once the cascade has ended, not before its drains, so an
    update that arrives during a drain still follows the queued ones. A retried load can then register the same
    child ids again, and failed subagents of repeated failed loads don't pile up under fresh ids.

### Session registry

`ClientSessionRegistry` (`client/internal/ClientSessionRegistry.kt`) is a new internal class. It owns the session
map and every rule about which holder owns an id, and it delivers `session/update`s from start to end.

- **One snapshot.** Its whole state is one immutable value in one atomic, so each rule that spans the tree, the map,
  the opening calls and a close is checked and applied in one pure update (abbreviated):

  ```kotlin
  class OpeningCall internal constructor()  // one run of withOpeningCall; only its identity matters

  private sealed interface RootState {
      data object Speculative : RootState                                    // created by an early update, unclaimed
      data class Claimed(val call: OpeningCall) : RootState                  // claimed by a running call
      data class Answered(val call: OpeningCall, val closing: Boolean) : RootState  // its opened marker is queued
      data class Open(val closing: Boolean) : RootState                      // its call succeeded
      data object Failed : RootState                                         // its call failed; cascade running
  }

  private sealed interface Entry {
      val holder: ClientSessionHolder
      data class Root(override val holder: RootSessionHolder, val state: RootState) : Entry
      data class Subagent(override val holder: SubagentSessionHolder, val failed: Boolean = false) : Entry
  }

  private data class SessionsStorage(
      val openingCalls: PersistentSet<OpeningCall> = persistentSetOf(),
      val sessions: PersistentMap<SessionId, Entry> = persistentMapOf(),  // insertion order: parents first
  )

  private val _sessions = atomic(SessionsStorage())
  ```

  - A root's state goes `Speculative` (an update for an unknown id while a call runs) or nothing, then
    `Claimed(call)`, `Answered(call, closing)` at the answer, and `Open(closing)` when the call succeeds or `Failed`
    when it fails. `markClosing` sets `closing`.
  - A claim needs its call in `openingCalls`, so a response hook that runs after its call ended claims nothing.
  - The end of a call is one update (`withoutCall`): a successful call's root opens, a failed call's root fails, and
    when the last call ends, the speculative roots leave the map. `endOpeningCall` then fails what that update left
    without an owner.
  - Each effect that can't be part of the value (a queue, a deferred, a job, the permissions) follows from the
    snapshot that the deciding update replaced, read from what `getAndUpdate` returns.
- **Its functions,** by concern:
  - opening calls: `withOpeningCall(block)`, `claimBeforeRequest`, `claimOnAnswer`, `claimedRootOrNull` and
    `markOpened`;
  - updates: `deliverSessionUpdate`, with the private `getOrCreateSessionHolderOrNull`, `queuedItemFor`,
    `registerChild`, `feedSubagentPermissions` and `handleUnconnectedSessionUpdate`;
  - lookups: `holderForRequest`, `awaitSession`, `completedSessionOrNull`, `getRootSession` (for
    `Client.getSession`) and `childOrNull`;
  - close: `closeTarget`, `markClosing` and `removeSessionTree` (see "Close and connection end");
  - failure: `failRootTree` and `failSubagentTree`, with the private `failTree`, `stopOpening` and `failHolder`.
- **Request lookup.** `holderForRequest(sessionId)` reads the snapshot once, never changes it, and doesn't suspend,
  so a request handler can take the holder before its first suspension. It returns a subagent's holder, failed or
  not, or a root's holder that an opening call has claimed and that hasn't failed (`Claimed`, `Answered` or
  `Open`). Anything else (no entry, a speculative root, a failed root) fails at once with `-32002` (`JsonRpcException`
  with `RESOURCE_NOT_FOUND`), also when no opening is in progress. `awaitSession` is
  `holderForRequest(sessionId).session.await()`, so a failed subagent's request gets its failure.
  - The Rust SDK never waits for routing either: it answers a request for an unrouted session at once.
  - Creating a holder for a request was dropped: the wait would have no bound, because an unclaimed holder is
    reaped only when the last opening on the connection ends, and the holder would block a later announcement of a
    child with that id.
- **Its constructor takes the `GlobalSessionUpdateHandler?`,** and also the `Protocol`, for a subagent's
  `session/cancel`, and a scope from `Protocol.newConnectionScope` for the subagents' openings. `Client` passes on
  its `globalSessionUpdateHandler` and `protocol.newConnectionScope("Subagent sessions")`. That property stays,
  because it's public API, but nothing else in `Client` reads it.

  ```kotlin
  internal class ClientSessionRegistry(
      private val globalSessionUpdateHandler: GlobalSessionUpdateHandler?,
      private val protocol: Protocol,
      private val subagentScope: CoroutineScope,
  ) {
      suspend fun deliverSessionUpdate(sessionId: SessionId, update: SessionUpdate, _meta: JsonElement?) {
          val holder = getOrCreateSessionHolderOrNull(sessionId) ?: return handleUnconnectedSessionUpdate(sessionId, update, _meta)
          val item = queuedItemFor(holder, update, _meta)
          // The holder may have failed or been reaped since the lookup.
          if (!holder.handleOrQueue(item)) {
              handleUnconnectedSessionUpdate(sessionId, update, _meta)
          }
      }
  }
  ```

  `Client`'s handler is `sessions.deliverSessionUpdate(params.sessionId, params.update, params._meta)`.
- **`Client` keeps** the protocol handlers, the public opening API, and the private `openSession`, which runs an
  opening call inside `withOpeningCall`. Its one catch, in `withOpeningCall`, fails the claimed holder when the call
  fails. It replaced three opening flows (`d09bf88`).
- **Why a separate class:** the subagent work adds rules that are all about the map (the child path, the tree, the
  reaping, the ownership of ids, the cascade, the close order), and `Client.kt` was already 875 lines. They can be
  tested without a `Protocol` (`ClientSessionRegistryTest`).
- **`QueuedItem`.** The holder's queue carries an internal sealed item type in `ClientSessionHolder.kt`:
  `Received` items (`Update(update, meta)`, `Announcement(update, meta, child)` and `Patch(update, meta, child)`),
  and `Opened(response)`, where `response` is `null` for a subagent's. Step 3 added it with `Update` and `Opened`;
  the client side added the other two. The consumers and `failAndDrainQueue` switch over it.
- **A helper for session-scoped request handlers,** in `Client`. The fs and terminal handlers repeated the same
  steps: look up the session, cast its operations to the mixin or call `sessionMethodNotFound`, then
  `executeWithSession`. One helper does that, so the `BaseClientSession` lookup is written once:

  ```kotlin
  private inline fun <reified Ops : Any, P : AcpRequest, R : AcpResponse> handleSessionRequest(
      method: AcpMethod.AcpRequestResponseMethod<P, R>,
      crossinline sessionIdOf: (P) -> SessionId,
      crossinline call: suspend Ops.(P) -> R,
  ) {
      protocol.setRequestHandler(method) { params ->
          val session = sessions.awaitSession(sessionIdOf(params))
          val ops = session.operations as? Ops ?: sessionMethodNotFound<Ops>(method)
          session.executeWithSession { ops.call(params) }
      }
  }
  ```

  The session-scoped half of `elicitation/create` (`Client.createSessionElicitation`) uses the same lookup and cast.
  Permission stays separate: it races the request against the session's signal (see "Pending permission
  requests"). `elicitation/complete` looks the session up once, without suspending, with
  `completedSessionOrNull` (`a136aed`).
  - An `ElicitationRegistry` was rejected: it would move about 50 lines and need three dependencies (the session
    lookup, `protocol.getOutgoingRequestSessionId`, `globalElicitationHandler`), and its only state is already in
    `ElicitationSessionStore`. Answering elicitations on cancel doesn't need it either (see "Side findings").

### Close and connection end

The subagents page: closing a parent ends the work of all its descendants and needs no terminal notification
(`sub:480`, `sub:483`), and the client handles "the pending requests of the closed session's descendants together
with the parent's own" (`sub:482`). In v1 only a
root can be closed.

- **Before the request:** `ClientSessionImpl.close` runs its `markClosing` callback, which is
  `ClientSessionRegistry.markClosing(root)`:
  - one update of the snapshot sets `closing` on the root's `Answered` or `Open` state; it throws for a root that
    isn't answered yet, which a session object can't be, and changes nothing for a failed or removed root;
  - then it closes the root's permissions and every descendant's in the snapshot it replaced, for the same reason
    as the root's: the agent's close may wait for child work that waits for a permission answer. Each close only
    completes a signal, so the order doesn't matter.
  - `registerChild` reads the mark in the snapshot its own update replaced, and closes the new child's permissions
    if the root is closing. So a child registered after the mark, during the walk or before the response, has its
    permissions closed by its own registration. One atomic decides it, with no lock.
  - The mark stays set if the close fails, as the closed permissions do, so a child announced after a failed close
    gets closed permissions too.
- **After a successful response, before `close()` returns,** `onClosed` calls `Client.removeClosedSession`, which
  calls `ClientSessionRegistry.removeSessionTree(root)`:
  1. one update removes the root, by identity, and every descendant from the snapshot (`withoutTree`), so no
     half-removed tree is ever visible. A registration after this update finds the root gone and registers nothing;
  2. it seals the root's and every subagent's `subagents` list, so a setup that finishes later drops its child;
  3. it stops the opening of every subagent in the subtree (`stopOpening`), which keeps one that hasn't started from
     starting and one that runs from completing its holder, then cancels the running ones without joining them. So
     a child's `notify`, or a `createSubagentOperations` it runs, may still run after `close()` returns, and the
     opening hands that `notify` at most the one item it took before the cancellation. A subagent's own operations
     may call `close()` from their `notify`: nothing waits for that opening;
  4. the rest runs under `NonCancellable`, because the agent has already dropped the sessions, so a cancelled caller
     can't leave a half-closed tree. Bottom-up, it fails each subagent whose stop settled it (waiting in
     `createSubagentOperations`, not yet set up, still in its `notify` before `Opened`, or still delivering its
     queue) with "Session … closed", so its waiting requests get the error and its queue goes to
     `globalSessionUpdateHandler`, and it marks every other subagent's object closed. A child that an earlier
     failure or close had stopped is left to that stopper. It doesn't close the permissions again: `markClosing`
     closed those of the tree it replaced, and a child registered later closed its own (`72cdd34`);
  5. it returns the removed ids, and `Client` removes their elicitation entries.

  After that, updates for those ids are unconnected, as a closed root's are.
- **The opening's completion claim.** Without a join, an opening that passed its last cancellation check before the
  close cancelled it can find its queue empty and complete its holder after the close stopped it, before or after the
  close read the holder's state. The closed child would then count as opened: a request already waiting in
  `awaitSession` would get the session, and a late update waiting for live delivery would reach its `notify`. So
  the opening state has a `Completing` stage. The opening completes its holder only after it moves the state from
  `Running` to `Completing` in one update (`claimCompletion`), and returns without completing it otherwise.
  `markOpeningStopped` swaps the state to `Stopped` and returns the one it replaced, so exactly one of them wins,
  and the close decides from that result, not from a later read of the holder:
  - `Running`: the opening never completes the holder, so the close cancels it and fails the holder;
  - `Completing`: the child counts as opened and then closed; it is marked closed and not failed;
  - `NotStarted`: the close fails the holder;
  - `Stopped`: an earlier failure or close stopped it and settles the holder, so this close leaves it alone.

  The failure cascade meets the claim the same way, through the same `stopOpening`.
- **If the request fails,** nothing is removed, as for a root before this change and as on the agent side. An answer
  with `-32002` (resource not found) is not a failure: the agent no longer knows the session, and ACP asks the client
  to treat it as a successful close (`docs/protocol/v1/session-setup.mdx`, "Closing a session"), so the subtree is
  removed and `close()` returns an empty response. The permissions stay closed, as the root's do, and the root stays
  closing.
- **Closed child objects keep their last values.** `subagents` on the closed parent stays as it was. `canCancel`
  becomes `false`, and `cancel()` throws `IllegalStateException`, so a closed child never sends `session/cancel` for
  an id the agent has dropped. Later `subagent_update`s are not applied to it. The removal marks every child of the
  tree closed, also one whose holder had completed. A child whose holder failed, because its own `notify` threw
  before its `Opened` or an ancestor's holder failed, is closed the same way, and stays in its parent's `subagents`:
  a listed child may be closed because its stream or an ancestor's failed, or because its root closed. `operations` stays valid as a link. An update that was already being delivered when `close()`
  ran can still reach it once, because the removal doesn't wait for deliveries.
- **On connection end, nothing more happens.** The subagents' openings live in the connection scope, so they're
  cancelled, and `runOpening` and `setUpSubagent` rethrow that cancellation rather than failing the holder.
  `Protocol` cancels the incoming permission handlers, so no answer is sent. The holders stay, as roots' do.
  Cleaning up on disconnect would be one change for roots and children together, as on the agent side.
- **The race the opening state closes.** Once a parent's holder is complete, its announcements are delivered
  in live delivery, so a grandchild's setup can be inside `createSubagentOperations` while `close()` runs. Its holder
  is in the subtree but has no opening yet. Without a guard, the setup would return and launch an opening for a
  closed session. `startOpening` starts none once `markOpeningStopped` has run, and marks the session closed
  instead.

**`ClientSessionImpl` no longer calls its `Client`.** It used `client` only for `client.removeSessionHolder` after
a close (`ClientSessionImpl.close`, `client/internal/ClientSessionImpl.kt`). It gets callbacks instead, as v2's
`ClientSession` gets `onClosed` (`client/v2/ClientSession.kt`, passed by `client/v2/Client.kt`). Abbreviated from the
code:

```kotlin
internal class ClientSessionImpl(
    @Suppress("OVERRIDE_DEPRECATION")
    override val client: Client,                        // kept only to implement the deprecated getter
    override val sessionId: SessionId,
    override val parameters: SessionCreationParameters,
    override val operations: ClientSessionOperations,
    private val createdResponse: AcpCreatedSessionResponse,
    private val protocol: Protocol,
    private val closeTarget: () -> ClientSessionRegistry.CloseTarget,  // what a close of its holder may do now
    private val markClosing: () -> Unit,                // marks the root closing, answers the tree's permissions
    private val onClosed: suspend () -> Unit,           // removes the tree and its elicitation entries
    private val holder: RootSessionHolder,
) : ClientSession {

    override suspend fun close(_meta: JsonElement?): CloseSessionResponse {
        when (closeTarget()) {
            ClientSessionRegistry.CloseTarget.OPEN -> {}
            ClientSessionRegistry.CloseTarget.FAILED -> error("Session $sessionId failed to open and can't be closed")
            ClientSessionRegistry.CloseTarget.CLOSED -> return CloseSessionResponse()
        }

        /*
         * Answer before waiting for the response: an agent whose close waits for its work to end, a subagent's
         * included, would otherwise wait for the permission answer while the client waits for the close response.
         */
        markClosing()

        val response = try {
            AcpMethod.AgentMethods.V1.SessionClose(protocol, CloseSessionRequest(sessionId, _meta))
        } catch (e: JsonRpcException) {
            // ACP asks the client to treat `-32002` as a successful close.
            if (e.code != JsonRpcErrorCode.RESOURCE_NOT_FOUND.code) throw e
            CloseSessionResponse()
        }
        onClosed()
        return response
    }
}

// Client.createClientSession
ClientSessionImpl(
    this, sessionId, sessionParameters, operations, sessionResponse, protocol,
    closeTarget = { sessions.closeTarget(sessionHolder) },
    markClosing = { sessions.markClosing(sessionHolder) },
    onClosed = { removeClosedSession(sessionHolder) },
    holder = sessionHolder,
)
```

- **A close acts on its own holder, not on the id.** v1 `session/close` carries only the id, and the id can be
  opened again after a close, so a close found by id from a session object that is gone would close the later
  session of that id. `ClientSessionRegistry.closeTarget(root)` decides from one snapshot load:
  - `OPEN`: the holder still owns the id and the snapshot doesn't mark it failed. The session sends the request.
    While that holds, a claim refuses every other opening of the id, so no later holder can appear while the close
    is in flight;
  - `FAILED`: the snapshot marks the root failed, even while its cascade still drains, or the holder is gone and
    has failed. The opening failed, and only `notify` could have read the session from its context during the
    opening. `close()` throws `IllegalStateException` and sends nothing; the agent's session stays open until the
    connection ends, as for any opening that fails on the client after the answer;
  - `CLOSED`: the holder is gone and hasn't failed. A root's tree leaves the map only through `removeSessionTree`
    or, failed, through `failRootTree`, so the session was closed. `close()` returns an empty
    `CloseSessionResponse`, the answer an agent gives for a closed id.

  An earlier `isOpen` read the snapshot and then the holder's failed flag, which is set only after a failed root's
  drain, so a close during that drain sent `session/close`, removed the tree early and returned success
  (`799b2b6`).

  A retry after a failed close finds its holder still registered and closing, and sends again. Two closes in
  flight on the open session both send, and the second removal removes nothing.
- The session keeps the order: answer permissions, send the request, clean up only on success. `Client` decides
  what cleanup means, because it has the registry and the elicitation store. `removeClosedSession` is a private
  `Client` function that calls `sessions.removeSessionTree` and the store.
- Passing the registry to the session was rejected: it would give the session claiming, sorting, reaping and every
  other session's holders, and keep a cycle (registry → holder → session → registry). A single `onClose(_meta)`
  doing all of close was rejected: the request would move into a map component. The session gets its holder too, for
  `subagents` and the root's permissions, and the callbacks do the registry's part.
- **`ClientSession.client` is deprecated** at WARNING level, on the interface member. Nothing in the repo reads it,
  the app already has the `Client` it opened the session with, v2 has no such member, and it makes a cycle
  (`Client` → map → holder → session → `Client`). The message says to keep that `Client`. `ClientSessionImpl`
  keeps the reference only to implement the getter. `ClientNesSessionImpl` could take the same callback shape, as a
  separate cleanup.

**The registry and holder parts, abbreviated from the code** (signatures as in the code, bodies left out except
where the logic is the point):

```kotlin
// ClientSessionRegistry
enum class CloseTarget { OPEN, FAILED, CLOSED }

fun closeTarget(root: RootSessionHolder): CloseTarget = when (_sessions.value.stateOf(root)) {
    null -> if (root.isFailed) CloseTarget.FAILED else CloseTarget.CLOSED
    RootState.Failed -> CloseTarget.FAILED
    else -> CloseTarget.OPEN
}

fun markClosing(root: RootSessionHolder)
fun markOpened(root: RootSessionHolder, response: AcpCreatedSessionResponse): Boolean

suspend fun removeSessionTree(root: RootSessionHolder): Set<SessionId> {
    val before = _sessions.getAndUpdate { it.withoutTree(root) }  // a registration after this sees the root gone
    val subagents = before.descendantsOf(root)

    root.sealSubagents()
    for (holder in subagents) holder.sealSubagents()
    val mustFail = subagents.associateWith(::stopOpening)          // running openings are cancelled, not joined

    return withContext(NonCancellable) {
        for ((holder, mustFailHolder) in mustFail.entries.reversed()) {  // bottom-up
            if (mustFailHolder) failHolder(holder, AcpExpectedError("Session ${holder.sessionId} closed")) else holder.markClosed()
        }
        buildSet {
            if (before.owns(root)) add(root.sessionId)
            subagents.mapTo(this) { it.sessionId }
        }
    }
}

suspend fun failRootTree(root: RootSessionHolder, cause: Throwable)             // the tree leaves the map after the cascade
suspend fun failSubagentTree(child: SubagentSessionHolder, cause: Throwable): Boolean  // false: already completing or stopped

// The one place that decides who settles a stopped subagent, for the close and the failure cascade alike
private fun stopOpening(holder: SubagentSessionHolder): Boolean =
    when (val replaced = holder.markOpeningStopped()) {
        is OpeningState.Running -> {
            replaced.job.cancel()  // not joined
            true
        }
        OpeningState.NotStarted -> true
        is OpeningState.Completing, is OpeningState.Stopped -> false  // the opening or an earlier stopper settles it
    }

// ClientSessionHolder, with a subclass per kind of session
internal sealed class ClientSessionHolder(
    val sessionId: SessionId,
    val protocol: Protocol,
    val openingScope: CoroutineScope,
    val failSubagentTree: suspend (SubagentSessionHolder, Throwable) -> Boolean,
) {
    val session: Deferred<BaseClientSession>
    val subagents: List<ClientSubagentSession>       // the public BaseClientSession.subagents
    abstract val root: RootSessionHolder
    abstract val permissions: PendingPermissions
    val isFailed: Boolean

    fun listSubagent(subagent: ClientSubagentSession): Boolean  // false once sealed
    fun sealSubagents()
    suspend fun failAndDrainQueue(cause: Throwable, onQueuedUpdate: suspend (SessionUpdate, JsonElement?) -> Unit)
    suspend fun handleOrQueue(item: QueuedItem): Boolean        // false: the holder ended without a session
    suspend fun awaitLiveDeliveries()

    // "Setup" steps 1 to 4
    private suspend fun setUpSubagent(announcement: QueuedItem.Announcement, operations: ClientSessionOperations, streamOpened: Boolean)
}

internal class RootSessionHolder(/* the base's parameters */) : ClientSessionHolder(/* ... */) {
    val appliesHeldState: Boolean                    // false after a call that replayed the history
    override val permissions: RootPendingPermissions

    fun recordOpening(replayRequested: Boolean, parameters: SessionCreationParameters)
    fun queueOpened(response: AcpCreatedSessionResponse): Boolean
    suspend fun drainHistory(session: ClientSessionImpl): QueuedItem.Opened
    suspend fun deliverEarly(operations: ClientSessionOperations): QueuedItem.Opened?
    suspend fun completeOpening(session: ClientSessionImpl, opened: QueuedItem.Opened)
}

internal class SubagentSessionHolder(sessionId: SessionId, val parent: ClientSessionHolder) :
    ClientSessionHolder(sessionId, parent.protocol, parent.openingScope, parent.failSubagentTree) {
    override val permissions: SubagentPendingPermissions

    fun markOpened(applyHeld: Boolean)              // from the root's answer, or at the registration after it
    fun applyPatch(update: SessionUpdate.SubagentUpdate, streamOpened: Boolean)  // the parent's Patch branch
    fun markClosed()                                // when this holder fails or its root's tree is removed
    fun startOpening(session: ClientSubagentSession)
    fun markOpeningStopped(): OpeningState          // swaps in Stopped and returns the state it replaced

    private suspend fun runOpening()                // delivers up to Opened, waits for the parent, then switches
}

// ClientSubagentSession, which gets its holder as a private constructor argument
public val canCancel: Boolean get() = values.value.allowsCancel  // !closed && capabilities?.cancel != null
public suspend fun cancel() {
    val current = values.value
    check(!current.closed) { "Subagent session $sessionId is closed" }
    check(current.capabilities?.cancel != null) { "Subagent session $sessionId doesn't allow cancel" }
    try {
        AcpMethod.AgentMethods.V1.SessionCancel(protocol, CancelNotification(sessionId))
    } finally {
        holder.permissions.onClientCancel()
    }
}
internal fun markClosed() { values.update { it.copy(closed = true) } }  // applyPatch and onParentOpened then do nothing
```

### Effective cancel grant

- The latest stored `capabilities.cancel` is non-null. `null`, `{}` and `{cancel: null}` all mean no grant, and there
  is no grant until `capabilities` has been sent. `unknown` doesn't revoke it.
- **Load or resume of a parent:** grants reset to none, because a load or resume builds new child objects. Grants
  before `Opened` are held back (see "History and live updates").
  - `session/load` (replay requested): they are history and never take effect.
  - `session/resume` (no replay): they take effect at `Opened`, when the call has succeeded.
  - A failed attempt discards everything received during it.

### Pending permission requests (builds on #156)

The subagents page: when the client cancels a session's work, it MUST answer that session's pending permission
requests with `cancelled` (`sub:471`). A descendant's requests are cleaned up once it reports `idle` with
`cancelled`, "as if it had cancelled the descendant directly"; until then the user can still answer them, and a
descendant that keeps running keeps its requests (`sub:472`). `idle` alone "does not cancel the requests of unrelated
work that continues" (`sub:473`). A v1 agent MUST report `running` or `idle` when it sees foreground
work start or stop (`sub:372`), and a cancel that races with ended work "does not change that work's outcome"
(`sub:456`), so no new `idle` follows it. This covers `session/request_permission` only; fs, terminal and
elicitation requests are unaffected (see "Side findings" for elicitation).

| Event | Root (#156) | Child |
|---|---|---|
| Work starts | `prompt()` → `clearCancellation()` | nothing |
| Client cancels it directly | `cancel()` → `cancelPending()`: the pending requests, and later ones until the next `prompt()` | `cancel()` → `onClientCancel()`: only the requests pending then; later ones reach the app |
| Its work is cancelled, by anyone | n/a | a live `idle` + `cancelled` → the requests pending then; before the root's answer it is held back, see `onOpened` below |
| Root closed | `markClosing` → `close()` | `close()` on every descendant before the request (see "Close and connection end") |

- **Every live `idle(cancelled)` answers the pending requests,** not only one that follows an ancestor's cancel. The
  client can't tell who cancelled the child, and doesn't need to: the snapshot confirms that the work was cancelled,
  and a late answer is not meant to restart cancelled work (the agent SHOULD NOT use it for that, and MUST NOT use it to
  permit a new task, `sub:475`), so the requests no longer apply (`sub:473`). An
  `idle` with any other reason leaves them alone.
- **After the client's `cancel()`, later requests reach the app** (`2beda46`, decision log, question 30).
  `cancel()` answers the requests pending at that moment, even if sending `session/cancel` fails, and nothing more.
  The earlier design also answered later requests while the child's last live state was `running` or
  `requires_action`, until its next live state; that window silently denied every request of a child that kept
  working without a new state, while ACP asks the client to answer only the requests pending at the cancel and lets
  the user answer a descendant's later ones.
- **`clearCancellation()` replaces `startTurn()`** for roots, in `RootPendingPermissions`. It replaces only a
  signal that a cancel has completed:

  ```kotlin
  /**
   * Lets later requests reach the app again after a cancel. A signal that no cancel has completed is kept, so
   * requests already waiting on it are still answered by the next cancel.
   */
  fun clearCancellation() {
      signal.update { current -> if (current.isCompleted && current !== CLOSED) CompletableDeferred() else current }
  }
  ```

  `answerUnlessCancelled` reads the signal once, when the request starts. The old `startTurn()` always replaced
  it, so a request already waiting kept the old signal and no later cancel reached it. For a root, that happens when
  an agent ends a turn with a request still waiting and `prompt()` starts the next one. A signal no cancel has
  completed is equivalent to a fresh one, so nothing else changes for roots. The name says what changes: the
  completed cancel stops applying to new requests. This was a fix to #156 on its own, so it landed as its own commit
  before step 3 (see "Implementation order"). A child doesn't need it: each of its answers replaces the signal with
  a fresh one as it completes the old one (below), so a later request never waits on a completed signal.
- **A child's requests follow wire order.** The parent's consumer applies visible state in queue order (question
  18), and it can lag behind by as long as the app's `notify` takes. If permissions followed it, an `idle(cancelled)`
  could answer a request that arrived after it, or miss one that arrived before it, while the consumer is still in an
  earlier `notify`. So the sorting in `ClientSessionRegistry` drives a child's permissions at arrival, on the handler
  thread, through the child's holder from the `Patch` or `Announcement` tag (`feedSubagentPermissions`, with
  `live` = whether the snapshot shows the root answered). The child object may not exist yet then, because the
  parent's consumer builds it later. `state` and `canCancel` keep their one writer, that consumer; the permission
  state isn't visible to the app, so updating it at arrival shows nothing ahead of the stream.
- **A permission request joins the cancel race when it arrives,** a root's as well as a child's (`162c785`). The
  wire order matters for the requests too: a request that waits for its holder, which can take as long as the root's
  opening call and the child's factory, must still be answered `cancelled` by a later live `idle(cancelled)`, by
  `cancel()` and by the root's close, and not only by what happens after the holder completed. So the
  `session/request_permission` handler takes the holder from the registry in its non-suspending prefix, before
  anything suspends, and waits for **that** holder **inside** the race, as the first step of the `answer` block,
  before the app's `requestPermissions`. `Protocol` starts request handlers in arrival order, so that prefix runs
  before any later notification is sorted (the `setRequestOutcomeHandlerRaw` KDoc states the guarantee; a response
  that follows the request isn't ordered against it). From `Client`:

  ```kotlin
  protocol.setRequestHandler(AcpMethod.ClientMethods.V1.SessionRequestPermission) { params: RequestPermissionRequest ->
      val holder = sessions.holderForRequest(params.sessionId)
      holder.permissions.answerUnlessCancelled(
          cancelledAnswer = { RequestPermissionResponse(RequestPermissionOutcome.Cancelled) },
      ) {
          val session = holder.session.await()
          session.executeWithSession {
              session.operations.requestPermissions(params.toolCall, params.options, params._meta)
          }
      }
  }
  ```

  It never looks the id up again, so it can't reach a holder registered later under the same id. The app still sees
  the request only after the holder has completed. A request that is cancelled meanwhile is answered `cancelled`
  without waiting for the holder.
- **`PendingPermissions.kt`** (`client/internal`) holds three internal classes. The sealed base `PendingPermissions`
  owns the signal, `answerUnlessCancelled` and `close`, so the `CLOSED` rule lives in one place.
  `RootPendingPermissions` adds the root's commands, `cancelPending` and `clearCancellation`.
  `SubagentPendingPermissions` holds the rules above, and its `on…` names are events: the class decides the effect.
  Abbreviated:

  ```kotlin
  internal sealed class PendingPermissions {
      protected val signal = atomic(CompletableDeferred<Unit>())
      suspend fun <T> answerUnlessCancelled(cancelledAnswer: () -> T, answer: suspend () -> T): T
      fun close()                                    // swaps in CLOSED, which is never replaced
      protected companion object { val CLOSED = CompletableDeferred(Unit) }
  }

  internal class RootPendingPermissions : PendingPermissions() {
      fun cancelPending()                            // completes the signal: pending and later requests
      fun clearCancellation()                        // replaces only a completed signal that isn't CLOSED
  }

  internal class SubagentPendingPermissions : PendingPermissions() {
      // Plain fields: only the read loop, or a handler's non-suspending first part, calls onState and onOpened.
      private var opened = false
      private var setAside: CompletableDeferred<Unit>? = null

      fun onState(state: StateUpdate?, live: Boolean)  // from the sorting, at arrival
      fun onOpened(applyHeld: Boolean)                 // with the child's Opened marker
      fun onClientCancel()                             // from ClientSubagentSession.cancel()
  }
  ```

  - Both answers of a child, `onClientCancel()` and a live `idle(cancelled)`, go through the private
    `answerPending()`: it swaps in a fresh signal, unless the session is closed, and completes the one it replaced.
    So it answers exactly the requests pending then, and later requests reach the app.
  - `onState(state, live = true)`: an `idle(cancelled)` answers the pending requests; any other state, `state: null`
    included, changes nothing.
  - `onState(state, live = false)`, before the root's answer: it holds the effect back, as in "History and live
    updates". An `idle(cancelled)` sets aside the requests pending at its arrival (the private
    `setPendingAside()`: the signal they wait on is replaced by a fresh one, which completes the old one when it
    completes, so the next cancel or close still answers them). Only the latest set-aside signal is kept, and
    completing it also completes the earlier ones. "Live" comes from the root's `Answered` state, which the response
    hook reaches in wire order.
  - `onOpened(applyHeld)` runs once, with the child's `Opened` marker: from `markOpened` at the root's answer, or at
    the registration of a child after it. After a resume, the requests set aside by a held `idle(cancelled)` are
    answered `cancelled`, as that `idle` would have answered them live; a later held state doesn't undo that, and a
    request that arrived after the `idle` isn't answered by it. After a load, nothing is answered: the requests set
    aside stay pending like the others. Requests can be pending then, because a request joins the race when it
    arrives, also while it waits for its holder, which completes only after the answer, so the app never sees a
    request that a held `idle(cancelled)` answers.
  - The earlier `activeWork` state, and the rule for a cancel that races a state, went with question 30.
  - **Ownership:** each holder creates its session's permissions, so a load or resume, which needs new holders
    (question 19), starts with fresh ones. The child's holder keeps them for the sorting and `markOpened`, and the
    `ClientSubagentSession`, which gets its holder as a private constructor argument, reaches them through the holder
    for `cancel()`. The root's `RootPendingPermissions` moved from `ClientSessionImpl` to `RootSessionHolder`
    (`162c785`), and `ClientSessionImpl` reaches them through its holder. The holder is never public, so neither
    session object exposes the queue, the tree or the opening.
  - The root's `RootPendingPermissions` adds no rules: its only inputs are `prompt()`, `cancel()` and the close,
    which are local calls with no wire order to follow.

### Discovery

- Children are discovered only from announcements. There's no list or query.
- After `session/resume`, the client sees only the children the agent re-announces.
- Child history is available only through the parent's `session/load`.

## Tests

The tests that exist at `6e60b32`, by class, summarized. Unit tests that need no transport are in `commonTest`; the
runtime tests that run an agent and a client over an in-process transport are in `acp` `jvmTest`; tests that cross
transports are in `:acp-integration-test`. They cover externally observable behaviour, plus the internal classes
that hold the shared state.

**Model** (`:acp-model` `commonTest`)
- `SubagentSessionUpdatesSerializationTest`: absent versus `null` versus a value on every `SubagentUpdate` and
  `SessionMessage` patch field; `capabilities` replaced as a whole; lenient fields decode as absent without
  disturbing their siblings, while a malformed `cwd` or `additionalDirectories` fails the update; unrecognized states
  and stop reasons round-trip; `idle` with `error`; a malformed known state is an absent state, never `Other`;
  `SessionMessage` content (`null` versus `[]`, unparseable blocks skipped); `SessionMessageChunk`;
  `ToolCallContent.Session` alone and inside `tool_call`/`tool_call_update`, with malformed `_meta`; the three
  discriminators inside a full notification.
- `SubagentStateSerializationTest`: the known states and stop reasons, the real `unknown` versus an unrecognized
  state, `idle` with `error` and `usage` (a malformed `usage` decodes as `null` without failing the snapshot), the
  stop-reason edge cases.
- `SubagentCapabilitiesSerializationTest`: `ClientCapabilities.subagents` and the subagent session and cancel
  capabilities, including lenient `_meta` and `cancel`.
- `model.v2.SessionUpdateConversionTest` ("v1 session tool call content does not cross to v2"): the v1 → v2
  conversion drops `ToolCallContent.Session`.

**Agent**
- `AgentSubagentsTest` (`jvmTest`, the main agent suite):
  - the capability gate: `CoroutineContext.subagents` is `null` without `subagents`, and fails outside a session and
    in a NES session; a child's context resolves its own `client`, `subagents` and `agent`;
  - the announcement: through the factory, first and before anything else; `announce` returns after it, and a parent
    `session_message` sent then follows it; operations fail before it; a factory that returns without announcing, or
    sends another session's update first, fails `announce`, never collects `events` and frees the id;
  - factory failure: before the announcement (the id is free again; an app `CancellationException` surfaces as
    `IllegalStateException`; a cancelled caller unregisters the child); after it (an active child's grant is revoked
    and `unknown` reported; an idle child without a grant gets nothing; a cancelled caller still sends the
    correction; an app `CancellationException` surfaces as `IllegalStateException`; the child stays registered and its
    `events` are never collected);
  - the grant is recorded before the update is sent, on every path;
  - nesting: an unknown parent, a parent outside the bound subtree and an unannounced child announcing grandchildren
    are rejected; a duplicate id, a root's included, is rejected; a root opened with a subagent's id fails and the
    subagent stays registered; an explicit parent naming a descendant;
  - routing: the opening marker can't be sent through either kind of operations; a foreign `SubagentUpdate` is
    rejected; a child's messages and session references, and updates through its context, go on its stream; a
    grandchild's announcement goes on the child's stream; a root rejects every `SubagentUpdate`, in `notify` and in
    its prompt flow; a root without the capability rejects the subagents updates, in both paths, and one with it
    sends them;
  - collections: a failing collection doesn't affect a sibling; collections are cancelled when the protocol closes
    and when the transport ends, at every depth;
  - cancel routing: with a grant, in the child's context; ignored without a grant, after a revocation, and for a
    child whose factory threw; routed while the grant is still being sent; a throwing `cancel()` doesn't break the
    connection; still routed after the feed ended; held cancels: each held cancel is delivered after the factory
    returns, none when the factory throws, none when the root is closed first (also while the factory still runs),
    none without a grant or after a revocation, and none while a replaying factory runs;
  - other methods on a child id fail as a subagent's, a close of a child id is rejected with invalid params, and a
    close of an unknown or closed id answers an empty result;
  - feed end: `unknown` when the feed ends or the app's flow throws a `CancellationException` while active;
    nothing when not active, when the SDK cancelled the collection, or when the active state was sent only through
    the client operations; a child whose feed ended keeps its id and can be a parent; its subagents' collections
    keep running;
  - close: the children's final updates precede the response and nothing about them follows it; the subagents are
    gone at every depth; a factory running before its announcement fails; a close that throws leaves the subagents
    registered and working;
  - replay: a replayed child's announcement and history precede the load response and its events follow it; a
    history grant doesn't route `session/cancel`, a fresh one does; a history `running` doesn't make the feed owe
    `unknown`; a replaying factory that throws or doesn't announce; nested replay; collections start without
    waiting for `postInitialize()` and survive its failure; a failed load, or one whose response can't be built,
    drops the subagents, and a retried load can announce the same ids; a grant sent once the response is queued is
    live; a grant, and a child's own-stream update, whose send starts in the window precede the response however
    late the transport takes them; sends that start while the load is answered follow the response and are live,
    and fail when the response can't be built or the load is cancelled; subagents announced from `postInitialize()`
    are live;
  - re-opening: reloading or resuming an open root replaces its subagents and frees their ids; a factory that throws
    on re-opening leaves the old tree working; a failed replay leaves no subagents behind; a re-open while the old
    close runs keeps the new root; `announce` on a replaced root fails; an id freed by a cleanup is free for another
    root; the replaced root's turn keeps running and answers.
- `agent.internal.ReplayWindowTest` (`commonTest`): a send in an open window is history and the response waits for
  it; a send started while the window closes waits and is live; `close` runs the deferred starts once and later ones
  run at once; a window closed at construction.
- `AgentTest` (`jvmTest`) covers the turn rules that `PromptSession` keeps, such as a cancelled turn answering only
  after the session's `cancel()` returns, a cooperatively stopped turn answering `cancelled`, and a late cancel
  leaving the next prompt alone.

**Protocol** (`ReadLoopOrderingTest`, `jvmTest`)
- The response hook runs before the caller resumes and before a following notification; it doesn't run for an
  error response or after the protocol closes; it runs for a cancelled call whose response arrives during the
  graceful wait; a throwing hook is isolated.
- The typed overload passes the decoded response and returns the same value, reads a `null` result as `{}`, and
  skips the hook on a decoding failure; batch calls are unaffected.
- Handlers run their synchronous parts in arrival order; a notification handler, and a request handler, run until
  they suspend before a following message is handled; a dispatcher in the additional context breaks that.

**Client: the opening boundary**
- `ClientSessionOpenedTest` (`jvmTest`): the marker falls between the updates before and after the answer, or first;
  an error answer, an undecodable answer and a call cancelled before the answer, or after its hook ran, deliver no
  marker and fail the holder; a new session cancelled after its hook claimed the holder frees the id; an opening of
  an open or opening session fails before its request, and a closed session can be loaded again; an answer naming
  an open session fails; late updates wait for those queued after the marker; a caller that is cancelled or times
  out while the marker or a later update is delivered, a `notify` that throws (also a `CancellationException`) and a
  factory that throws a `CancellationException` all fail the opening; a `notify` that never returns doesn't keep the
  caller's scope from being cancelled.
- `ClientEarlySessionRequestsTest` (`jvmTest`): a request before the answer of a new or forked session, or with no
  opening, fails at once with `-32002`, and the session still opens; a request during a load or resume waits and
  reaches the app after the opening, is answered `cancelled` by a cancel or close during the opening, and gets the
  opening's error when the load fails.
- `ClientEarlySessionUpdatesTest` (`jvmTest`): the early-delivery overloads, including "mode and config options after
  an early load equal those after a buffered load" (see "Side findings").
- `ClientSessionHolderTest` (`commonTest`): early delivery hands updates one at a time and in arrival order, stops at
  the marker without delivering it, and leaves the rest queued; a failed early delivery's updates go to the
  unconnected handler; a failed opening drops its marker, and the marker goes only into an open queue; updates
  during or after a reap.

**Client: subagent sessions**
- `ClientSubagentSessionTest` (`commonTest`): the member rules without a `Client`: `title`, `description` and the
  directories (omitted, `null`, value, inheritance over two levels, applied before the answer); `capabilities` and
  `state` held back before the answer, then applied after a call without replay or dropped after a load, latest
  wins; live `state` rules; `canCancel` and the grant values (`unknown` keeps it, closed clears it); `cancel()`
  without a grant, with a held-back grant or after the close throws and sends nothing, and otherwise sends
  `session/cancel` for its id; `cancel()` answers the pending requests, also when the send fails, and later ones
  reach the app; the `subagents` lists and their seal; the context accessors for root and subagent calls.
- `ClientSubagentSessionsTest` (`jvmTest`): each stream gets its history, exactly one `Opened`, then its live
  updates; the child exists with its operations and values inside the parent's `notify` for its announcement; a
  second `subagent_update` before the setup is a patch and the factory runs once; a suspending factory delays only
  the parent's later updates; the lists grow in announcement order; held-back values are dropped after a load and
  applied otherwise; a held `idle(cancelled)` after a resume and a load; permission requests follow the wire order
  of the child's state, and one that arrives after a client cancel reaches the app; a request waiting for the
  child's setup or holder is answered `cancelled` by an `idle(cancelled)` or by a cancel in the root's `Opened`;
  requests reach the child's operations once its holder completes, and fail with the default error for a mixin the
  operations don't override; the registration race (an update and a request right after the announcement, with the
  parent's `notify` blocked); a failed opening delivers no `Opened` to its subagents, and their ids register again on
  a retry; an opening that fails while it delivers its `Opened` fails every subagent below; a failed setup fails only
  that child; a malformed announcement is a plain update; an announcement rejected for a speculative holder stays
  rejected after the reap; a request for an unknown id during an opening leaves the id free; an announcement for an
  unknown or failed parent registers nothing; an unrelated opening doesn't fail a child waiting for its operations;
  a child's mode and config updates leave the root's state alone; a child's `notify` that throws before its `Opened`
  fails it and leaves it listed but closed, and after its `Opened` fails nothing; a session's live updates reach
  `notify` one at a time; a child's updates keep their order across the switch to live delivery.
- `ClientSubagentCloseTest` (`jvmTest`): the close answers every level's pending permission requests before its
  response, also for a child announced after the close started and for a request waiting for its child's setup;
  after a successful close the tree is unconnected and the closed children keep their values; the children that
  hadn't finished opening fail, and their queues go to the global handler; a grandchild whose setup runs during the
  close gets no opening; an announcement racing the close registers nothing that survives it; closes started from a
  child's own `notify`, from a copied context, under a replaced job, from another scope, and two roots closing each
  other under `NonCancellable`, all finish; a failed close leaves the tree working with its permissions cancelled,
  and a retry sends again; `-32002` counts as success, another error doesn't; a second close of a closed session
  sends nothing, also after the id was opened again; two closes in flight both send; a close of a session whose
  opening failed, also while its queue drains, throws and sends nothing; the close removes the children's
  elicitation entries; the connection ending during a child's setup cancels it without failing it.
- `ClientPromptTurnTest` (`jvmTest`): an update right behind the prompt response reaches the turn or the operations;
  a finished turn's cleanup leaves the next turn registered; the turn's updates that wait behind a slow subagent
  setup precede its response event.

**Client: the registry and pending permissions** (`commonTest`, without a `Protocol`)
- `ClientSessionRegistryTest`: a child registered before the answer gets its marker at the answer and one
  registered after gets it first; a child registered after the close started has its permissions closed; only an
  answered root is marked closing, and the mark stays; a failed subagent keeps its id while its root lives; an
  opening of a subagent's id is refused; one call claims a root and its answer is marked once; a call that has ended
  claims nothing; a failed call fails its root, and the end of the last call fails the unclaimed ones; a failing
  root stops its subagents' openings; removing a tree frees its ids, fails its unopened subagents and starts no
  opening afterwards; an opening starts once, and stopping it returns the running one; an opening stopped after its
  last cancellation check doesn't complete its holder; an opening or a setup that fails after its stop leaves the
  holder to its stopper; a subagent whose opening finished counts as opened and closed; an announcement for an owned
  id is a plain update; a failed root's tree leaves the map with it, also while another opening runs, keeps its id
  until its cascade ends, and takes no subagents and serves no request meanwhile; an opening stopped by the cascade
  takes no item once its `notify` returns.
- `SubagentPendingPermissionsTest`: a live `idle(cancelled)` answers the pending requests, with or without a client
  cancel, and later requests reach the app; other live states leave them alone; a client cancel answers the pending
  requests whatever the state, and later requests reach the app; a request pending at `requires_action` is answered
  by a later cancel, and one after a cancel by the next; a state that isn't live answers nothing; a held
  `idle(cancelled)` answers its requests after a resume, also after a later held state, is dropped after a load, and
  its requests are still answered by a cancel or a close; close answers everything.
- `ClientPermissionCancellationTest` (`jvmTest`): the root rules of #156 and the `clearCancellation()` regression:
  a request still waiting when the next turn starts is answered by a later cancel.

**End-to-end**
- `:acp-integration-test`: the abstract `SubagentsTest` (`commonTest`), run over STDIO by `StdioSubagentsTest` and
  over WebSocket by `WebSocketSubagentsTest`: no subagents without the capability; a child listed inside the
  `notify` for its announcement, and one announced during a prompt delivered to the prompt flow; a live child's
  work on the right streams; a grandchild and a relayed child with an explicit parent; a child's permission and file
  requests; cancel with and without a grant, a revoked grant, and a cancel held while the factory runs; feed end;
  `session/load` with early delivery and with a factory; `session/resume`; closing the root; a child whose setup
  fails on the client.
- The subagents sample's tests in `:samples:kotlin-acp-client-sample` (`SubagentsSampleTest`, `DelegatedWorkTest`,
  `AwaitSettledTest`) run the sample's agent and client against each other, live and through a load.

## Deliverables

All of these are done, except where marked.

- KDoc for every public type, following the `AGENTS.md` KDoc rules.
- `apiDump` for `:acp-model` and `:acp`, run separately, with the diff reviewed. Then run `./gradlew check`.
- Rules in `AGENTS.md`, now in "Runtime and Lifecycle Rules": "Shared state", "Read-loop ordering and hooks",
  "v1 agent" and "v1 client". They cover:
  - one atomic per rule, pure CAS updates, and when a lock or a `Mutex` is allowed;
  - `Protocol`'s ordering guarantee for handlers, which the registration and the permission handler rely on, its
    response hook, `RequestOutcome.onResponseQueued`, and `Protocol.newConnectionScope` for work that outlives a
    request;
  - on the agent: the `SessionTable` snapshot, the announcement first, the routing rule and the root's checks, the
    grant recorded before the send, the SDK reporting only `unknown`, subtree cleanup and its order, the replay
    window with its counted history sends, and the child's lock;
  - on the client: one holder per id and one opening per root, the registry's snapshot with one entry per id, the
    single queue and the `Opened` marker until the switch and live delivery under the fair mutex after it, the
    sorting at arrival, the tree in the snapshot, each child's one `Opened`, the child's opening that waits for its
    parent, the permissions that each holder owns and that join the race at arrival, the held-back states, no flows
    beside the stream, the close mark, the ownership of ids, the close decided by `closeTarget`, the close without
    a join, the first stop that settles a holder, and closed children that stay listed.
- A release note for the breaking `ClientSessionOperations.notify(SessionEvent)` change, and the samples moved to
  it. It also says that opening a session that is already open, or being opened, now fails for the factory
  overloads too, so a client must close a session before loading it again, that `ClientSession.client` is
  deprecated, and that `ToolCallContent` gets the `@UnstableApi` `Session` variant, so an exhaustive `when` over it
  needs a new branch or an `else`. (unverified: the repository has no release-note file; the samples use
  `SessionEvent`.)
- KDoc for `setNotificationHandlerRaw`, `setRequestOutcomeHandlerRaw` and the `setNotificationHandler` extension
  stating that ordering guarantee (see "Routing and delivery").
- Run the `check-specification` skill before writing the models (see "Sources").
- A sample in `:samples:kotlin-acp-client-sample`, using only public APIs: the `subagents` sample, with its own
  README and tests.

## Looking ahead to v2 (do not implement now)

- v2 has no capability, because subagents are baseline. The child reports state with an ordinary `state_update` on its
  own stream, and the SDK mirrors the same snapshot onto the parent's `subagent_update.state` before collecting the
  next event (`rfd:788-797`, `v2sub:331`, `v2sub:352`). A child `SubagentUpdate` carrying `state` would be rejected.
- v2 merges `_meta` patches by key.
- Replay uses `session/resume` with `replayFrom`.
- The same `AgentSubagentSession` shape should carry over.
- **Provisional:** a root session would likely get its `AgentSubagents` as a separate parameter of
  `AgentSupport.createSession`/`resumeSession`/`forkSession`, possibly nullable with a `null` default.
  - Rejected: a member on `agent.v2.ClientOperations`. Subagents are SDK bookkeeping on the agent side, not
    something the session asks of the client.
  - Also considered: a per-session context object (`client` + `subagents`) replacing the `client` parameter.
  - To check then: a default value doesn't help implementers of an interface method, so a new parameter breaks
    overrides anyway (an overload with a delegating default would not). And v2 subagents are baseline, not an
    optional capability, so what `null` would mean needs a reason.
  - In v2 the session owns its id, so `subagents` needs the same late binding as `ClientOperations.notify`.
- **The opening boundary in v2** (decision log, question 18): v2's `ClientSession` has the same gap, a
  `configOptions` snapshot from the response next to an `updates` flow that contains replayed history. Give it the
  same shape and names as v1's `SessionEvent`, as a separate v2 type: the payloads differ, and a shared sealed type
  would tie stable v1 to unstable v2. `updates` becomes a flow of events, the snapshot goes away, and replay is
  requested when `replayFrom != null`. New, resume and fork have separate response types, so `Opened` needs a shared
  supertype or just the state.
- **Per-item cancels on a child** (RFD `7ec5185c`, `rfd:1078-1081`, `v2sub:375`): a child's tool call or terminal that advertises
  its own `capabilities.cancel` enables `tool_call/cancel` or `terminal/cancel` with the child's `sessionId`, even
  without the child's `cancel` grant. Both methods exist only in v2 (`schema/v2/schema.unstable.json`), so v1's
  "every other session method on a child id fails" still holds. The v2 agent must route them to the child, and
  the v2 client may need a way to send them for a child.
- **`session` tool call content in v2:** v2's `ToolCallContent` gets the same variant. v2 receivers that don't know
  it keep it as unknown content, which Kotlin's v2 `ToolCallContent.Unknown` already does. The conversion then maps
  it between versions instead of dropping it.
- **A per-child `prompt` capability** is the RFD's expected follow-up (FAQ "Why not allow prompting or steering a
  subagent?", `rfd:1641-1645`). `ClientSubagentSession` is a final class, so adding `prompt()` later breaks nothing.
- **Operations on v2 sessions:** v2's `ClientSession` keeps its operations in a private constructor field
  (the private `operations` constructor property in `client/v2/ClientSession.kt`), while v1 exposes `operations` on both roots and children (question 20). Decide
  in the v2 work whether v2 children follow v1 or v2 roots.

## Side findings

- **v1 `ToolCallContent` has no fallback for unknown variants** (`ToolCallContent` in `acp-model/.../model/ToolCall.kt`), unlike `SessionUpdate`
  with `UnknownSessionUpdate` and v2's `ToolCallContent.Unknown`. Any future content type makes a v1 client fail to
  decode the whole `tool_call` or `tool_call_update`, as `session` would without the new variant. Adding
  `ToolCallContent.Unknown` would change how stable v1 decodes, from failing to keeping the raw value, so it's a
  stable model decision of its own, not part of subagents.
- **Neither v1 client cancels a cancelled session's elicitations.** The subagents page says the client SHOULD dismiss
  a cancelled session's elicitation controls and answer them with the `cancel` action (`sub:471`), and
  that a request whose work has ended and that no longer applies SHOULD be dismissed (`sub:473`). The
  `elicitation/create` handler calls `ops.createElicitation` directly (`Client.createSessionElicitation` in
  `client/Client.kt`), so nothing
  races it against a cancel. Children follow roots here; fix both together, separately from subagents.
  - The fix needs no new state: run the session-scoped call through the same session's signal, whose
    `answerUnlessCancelled` is already generic, with
    `cancelledAnswer = { CreateElicitationResponse(ElicitationAction.Cancel) }`.
    A root then follows the root rules and a child the #24 rules. Elicitations outside any session, handled by
    `globalElicitationHandler`, stay out of it.
  - In that fix, rename `PendingPermissions` to `PendingInteractions`, and `RootPendingPermissions` and
    `SubagentPendingPermissions` to match (the RFD's term is "interactive request", `rfd:1193`, where the page says "request"; `PendingRequests` would be too
    broad, since fs and terminal requests aren't answered on cancel), and
    update `AGENTS.md` and this spec. Until then, "permission" is the accurate name.
- The v2 client's `cancel()` answers every pending permission request, but v2 exempts requests for work in the
  `background` list (`docs/protocol/v2/prompt-lifecycle.mdx`). The v2 runtime doesn't model that list yet.
- **v1 `Agent.kt` registers the `SessionResume` handler twice** (confirmed after the rebase; in `agent/Agent.kt`, once after the
  `SessionLoad` handler and once after the `SessionFork` handler). The second registration replaces the first, so only
  the one after `SessionFork`, which includes `configOptions` in the response, is used. Remove the first one.
  - **Resolved** in `fabaa08`: the dead first registration is gone, and the handler is registered once.
- **The Kotlin v2 state model lags behind the subagent schema** (for the v2 work, not now). Compared with Rust at
  `67cde2d5`:
  - `model.v2.StopReason` has no `error` variant. Rust v2 `StopReason` has `Error(ErrorStopReason)`, added on
    2026-10-01 according to the RFD changelog.
  - `model.v2.StateUpdate` has no real `unknown` state. Its `Unknown` variant already means "unrecognized state,
    raw JSON kept", so adding the real `unknown` state (`sub:413-420`) means renaming it (Rust uses `Other`), which is a breaking v2
    change.
- **v1 root session state after `session/load` is applied in the wrong order.** The agent replays the history, then
  answers. So the response's `configOptions`/`modes` are newer than every replayed `config_option_update` or
  `current_mode_update` (v2 says this explicitly: `docs/protocol/v2/session-setup.mdx:138`). `ClientSessionImpl`
  starts from the response and then applies the replayed updates on top: the factory path through
  `drainHistory` → `deliverUpdate` → `handleNotification` → `trackState`, and the early path (#146) through
  `earlyMode`/`earlyConfigOptions` in `RootSessionHolder`, which `applyEarlyState` applies. So older history
  overwrites the response.
  `ClientEarlySessionUpdatesTest` ("mode and config options after an early load equal those after a buffered load")
  pins this.
  - **Done in this branch:** `ClientSession.configOptions` and `ClientSession.currentMode` are deprecated for removal
    with this explanation. The related internals (`_configOptions`, `_currentMode`, `trackState`,
    `earlyConfigOptions`, `earlyMode`, the update in `setConfigOption`) and the tests that assert them carry
    `TODO remove` comments. `configOptionsSupported`, `modesSupported` and `availableModes` are left alone: they
    are read only from the response, so they have no ordering problem.
  - If the tracking ever comes back, it must also keep live updates that arrive after the response but before the
    drain, so it needs to know where the response fell in the queue. `SessionEvent.Opened` (question 18) gives the
    app that position, so the properties stay deprecated: the app folds the stream itself.
  - **Separate bug:** `_currentMode` is a `lazy` that throws when the response has no `modes`
    (`_currentMode` in `ClientSessionImpl.kt`), and `trackState` writes to it on every `current_mode_update` without a guard. Config
    options are guarded by `configOptionsSupported`.

- **`ClientOperationsFactory` should be deprecated** (a follow-up PR, not this change; the plan is in a `TODO`
  comment in `client/ClientOperationsFactory.kt`). Roots don't need a factory. `session/new` and `session/fork` only
  need the client to buffer updates until the answer names the session id, and the holder does that either way. The
  factory's arguments aren't needed either:
  - `sessionId`: every operations call runs with the session in its context (the handlers in `client/Client.kt`,
    through `handleSessionRequest`, wrap it in `executeWithSession`), and the early load/resume overloads rely on the caller knowing the id.
  - `sessionResponse`: it's harmful. The factory gets it before the buffered history, which is older, so state built
    from the response and then from `notify` ends up stale, as in the finding above.

  The only v1 sample ignores both (the `newSession` call in `samples/.../TerminalClientSupport.kt`), and v2 takes `operations` directly in
  every opening call. The fix: add `newSession` and `forkSession` overloads that take `ClientSessionOperations`, like
  the load/resume ones from #146, then deprecate the interface and the four factory overloads. This doesn't solve
  history versus live updates on its own: that's `SessionEvent.Opened` (question 18), which also keeps the factory
  path in the right order. Children keep a genuine factory, `createSubagentOperations`, because the agent creates
  them.

- **Both root runtimes treat a `CancellationException` thrown by the app's own flow as a cancellation** (a
  follow-up PR, not this change, tracked as kotlin-sdk#166; the fix ideas are in `FIXME` comments in
  `RootSessionWrapper.prompt` in `agent/internal/RootSessionWrapper.kt` and in `runTurn` in `agent/v2/Agent.kt`). The v1 `RootSessionWrapper.prompt` rethrows it, so the turn's job counts as cancelled and
  `session/prompt` answers `stopReason: cancelled` (`RootSessionWrapper.prompt` in `agent/internal/RootSessionWrapper.kt`, where `isCancelled` picks `StopReason.CANCELLED`). The v2 `runTurn` reports
  `idle(cancelled)` for any `CancellationException` and rethrows it (`agent/v2/Agent.kt`, the
  `is CancellationException` branch). So an uncaught `withTimeout` inside a root's flow tells the client the user
  cancelled the turn. #131 fixed only the SDK-made case: a peer's `-32800` response is now
  `AcpRequestCancelledException`, not a `CancellationException`. The fix differs per runtime:
  - v1: a CE while the turn's job is still active becomes the turn's failure, wrapped in a non-cancellation
    exception, because `Protocol` maps a thrown CE to `-32800`. The existing `isCancelRequested` logic then still
    answers `cancelled` after a client cancel.
  - v2: the job check alone would regress the client-cancel case, because v2's `cancel()` only calls the app's
    `cancel()` and never cancels the turn's job. It needs a per-turn cancel-requested flag, like v1's, and must
    keep its own "cancelled before insertion" CE apart.

## Open questions (from the implementer review)

A review of this spec as a fresh implementer found gaps in it, numbered 12 to 26. All of them are decided: the
sections above reflect the answers, the decision log records them, and "Tests" covers them. Nothing is open. The
later decisions (27 to 33) came from the shared-state review and its fixes, and left nothing open either.

## Decision log

Every question below is decided. The sections above already reflect the decisions; this log records what was chosen
and why, so that a new session doesn't reopen them without a new reason.

### Rejected shapes

The design moved through several shapes before landing on the factory-based `announce` above:

- **No SDK-run turns.** The SDK doesn't start or run a child's work (no `send`, `runTurn` or `PromptResponse` for
  children). A child's work may run inside a native agent process the SDK only wraps. In v1, a child has no prompt and
  no prompt response (`sub:332`, `sub:380`). The SDK's guarantees come from routing, from owning the collection of
  `events`, and from reporting `unknown` when that feed ends while the child is active.
- **A child may start work on its own.** Work may start and stop many times (`sub:352`), and the subagents page ties
  state reports to observed work, not to assignments from the parent (`sub:372-373`). v1 children use the v2 state
  model (`rfd:838`).
- **One app type, no SDK handle.** The app implements `AgentSubagentSession`. Patches, state and messages are ordinary
  events, so there's no `update(...)` method and no `AgentSubagent` handle. Metadata properties such as `title` on the
  session were dropped, so the announcement is the only source of that data.
- **The announcement is the first send for the child,** enforced by the SDK. `announce` returns only after it's been
  sent, so the parent's `session_message` naming the child can't overtake it.
- **The SDK doesn't rewrite stop reasons.** The subagents page says a cancellation racing with already-ended work
  doesn't change that work's outcome, and the agent reports `cancelled` when it observes that the work stopped
  (`sub:455-456`). So unlike the v1 root, the SDK never
  forces `cancelled`.
- **No duplication in v1.** A child's state exists only as `subagent_update.state` on the parent's stream. In v2 the
  child reports `state_update` on its own stream, and the SDK would mirror it onto the parent (`rfd:788-797`).
- **Replay inside the factory, not a hook.** The v1 root `AgentSession.replayHistory()` exists only because v1's
  `AgentSupport.loadSession` gets no client operations (#150, `e5f8c31`). v2 has no `postInitialize` or
  `replayHistory`: it passes `client: ClientOperations` into `createSession`/`resumeSession`/`forkSession`, and
  `resumeSession` replays before returning. The user wants one subagent API shape for v1 and v2, so the factory
  mirrors v2. A separate `history` flow and a per-child `replayHistory()` hook were both considered and rejected.
- **No `isReplay` flag.** The app calls `announce` from either its replay code or its live code, so it knows the mode,
  as the v2 SDK knows it by calling `resumeSession` or `createSession`.
- **A `fun interface` factory, not a bare lambda type,** following `ClientOperationsFactory`, so the app can implement
  it as a named class with a real method. A factory registered with the SDK (like `AgentSupport`) and a two-step
  `register`/`start` were rejected: the first is a round trip the SDK never triggers, and the second leaves
  half-registered children after failures.

### Decided questions

#### Agent API

1. **How the parent gets `AgentSubagents` in both v1 and v2.**
   - **Decided for v1:** a coroutine-context accessor, `currentCoroutineContext().subagents`, next to `.client` and `.agent`. In a child's context it returns the child's own `AgentSubagents`. v1's `ClientSessionOperations` can't carry it, because it lives in `common` and the client side implements it too.
   - **Decided:** the v1 and v2 types share a shape, not declarations (see "Public API").
   - **Provisional, for v2 (decide during the v2 work):** see "Looking ahead to v2". Nothing in v1 depends on it.
2. **Two ways to send for a live child. Decided:**
   - Both paths are allowed: `events` and `ctx.client.notify` (or the context's `client`).
   - Routing, the announcement-first gate and grant tracking apply to every path, because they decide what is valid on the wire.
   - Only `events` feeds the `state` used by the automatic `unknown`, as in the existing v1/v2 runtimes (see "What the SDK tracks per child"). Document it: report state through `events` to get the automatic `unknown`.
3. **A live announcement that never comes. Decided (revised 2026-11-24):** the factory always sends the announcement
   before it returns, live and during a replay, and `announce` drops the child and throws otherwise. The earlier
   design, where `announce` waited for the first item of `events`, was removed: `events` are live work only (see
   "`announce` semantics", steps 5 and 7).
4. **Names. Decided:** keep `AgentSubagentSession`, `AgentSubagentFactory.createSubagent`, `AgentSubagentContext`, `AgentSubagents.announce` and `CoroutineContext.subagents`. Replace `isSupported` with a nullable `CoroutineContext.subagents` (see "Public API").

#### Formerly marked [confirm]

5. **A failed flow. Decided:** if `events` throws while the child is `running` or `requires_action`, the SDK reports `unknown`, not `idle(error)`, and logs the exception at `warn` (see "Feed end and failure").
6. **Closing a parent. Decided:** subtree cleanup cancels collections, frees ids and disables operations. It calls no app code for the children. Order: the app's `close()`, then cleanup, then the response. No cleanup if `close()` throws. On connection end, cleanup runs without `close()` (see "Lifetimes").
   - A `session/load` or `session/resume` that re-opens a root that is still open is still accepted. Once the app's factory returns, the old root's subtree is cleaned up the same way, and the old root's turn is left alone. The alternatives were refusing the re-open (the protocol defines no error that fits, and v2, the Rust SDK and the agent before subagents accept it) and leaving the old children registered (their ids would block the replay).
   - A child's late requests and its `$/cancel_request` after the close response are accepted and documented. Only updates are guaranteed not to follow it.
7. **The client side. Decided:** synchronous registration of a new child in the client's `session/update` handler, with the three guards; a child's opening waiting for its parent's holder before it completes its own (see "Holders"); a throwing `createSubagentOperations` failing only that child (and its descendants); the name `BaseClientSession` (see "Client side").

#### Client state and usage

8. **Read-only config for children on the client. Decided:** no config state at all, only notifications, as in v2. A child's `config_option_update` and `current_mode_update` reach its `notify` like any other update (see "Client side", "Types").
9. **Usage and cost. Decided:** no tracking. A child reports `usage` in its `idle` snapshot. A session's cost includes the
   costs of its descendants, so the client must not add a child's cost to an ancestor's, and context window usage is
   not summed (`sub:539-543`). The only work is the model field `StateUpdate.Idle.usage` (see "Model
   layer"). The `idle` snapshot with its `usage` is already visible through `ClientSubagentSession.state`, a child's
   `usage_update` reaches its `notify` like any other update, and the SDK never adds up usage across the tree.

#### Process

10. **Rebase. Done:** this branch is rebased onto the current #156 head (`9941000`), which includes #155 (see
    "Prerequisites").

#### Model names

11. **State types. Decided:** `StateUpdate` and `IdleStopReason`, as in Rust v1, with `Other` for unrecognized values
    (see "Model layer").

#### Implementer review

12. **A factory that throws after the announcement. Decided:** the child stays registered, `announce` rethrows the
    exception unchanged, no collection starts, the child's context stays valid, and `session/cancel` for it is
    ignored. For a live child, the SDK sends one update that revokes a grant in effect and sets `unknown` if the
    factory left the child active (see "`announce` semantics", step 5).
    - Unregistering was rejected: the client already knows the id.
    - Failing the cancel was rejected: `session/cancel` is a JSON-RPC notification (`CancelNotification` in
      `schema/v1/schema.json`), so it has no response to carry an error. The subagents page says the agent ignores a
      `session/cancel` for a child that doesn't advertise `cancel` (`sub:433`), which is what the SDK does. The client learns whether it can cancel only
      from the grant, so the SDK withdraws the grant.
    - Leaving recovery to the app was rejected: after the throw, the caller has no handle that can still send a
      `SubagentUpdate` for the child.
    - A `CancellationException` that the app's factory throws after the announcement, while the caller is active,
      becomes an `IllegalStateException` with the original as its cause, the same rule as for a factory that throws
      before the announcement and for `events` (question 14). It would otherwise tear down the caller's scope.
    - A `session/cancel` that arrives while the factory still runs with a grant in effect is latched, and delivered
      to `cancel()` once, after the factory returns, if the grant still holds then. Dropping it was rejected: the
      factory may have sent the grant itself, so the client could legitimately cancel before the session exists.
      Without a grant in effect, and for a factory that throws, it is ignored.
      - *Superseded in part* by question 29: every held cancel is delivered, not exactly one.
13. **How the agent learns that the connection ended. Decided:** each root's subtree supervisor comes from an
    internal `Protocol.newConnectionScope(name)`, parented on `protocolJob` and running on the dispatcher of the
    scope the app passed to `Protocol` (see "Lifetimes").
    - Calling the app's `close()` on disconnect was rejected. It doesn't stop the SDK's own collections, and a hot
      `events` never completes. `AgentSupport` has no `close`, and `AgentSession.close` is the
      `session/close` handler, which throws by default. v1 calls no app code on disconnect today, so a hook would
      be a separate change for roots too.
    - A callback on `protocolJob` was rejected: the job's cancellation already stops the scope.
    - The handler dispatcher was rejected: a busy in-process child would delay every handler on the connection, and
      no guarantee depends on that thread.
14. **A `CancellationException` from the app's `events`. Decided:** it counts as cancelled only when the
    collector's own job is no longer active. Otherwise it's a feed failure: `unknown` if the child is active, then
    the collector completes normally (see "Feed end and failure").
    - Treating every CE as an SDK cancel was rejected. An SDK cancel of the collection is silent because the child
      is being torn down, so the same silence on a live parent would leave a `running` child on the client for
      good. Passing the CE through `announce` would also cancel the caller's active scope.
    - Sending `idle(cancelled)`, including after a routed `session/cancel`, was rejected: it has client-side
      effects (tool calls and pending requests), and for a relay it invents an outcome (`sub:455`). The app
      emits `idle(cancelled)` itself when it knows.
    - The root runtimes have the same problem. It's recorded in "Side findings" and as `FIXME` comments, for a
      follow-up PR. #131 fixed only the peer's `-32800`, through `AcpRequestCancelledException`.
15. **`session_message`/`session_message_chunk` without the capability. Decided:** a root's
    `RemoteClientSessionOperations.notify` throws `IllegalStateException` for them when the client didn't
    advertise `subagents`, as the fs, terminal and elicitation operations do for their capabilities (see
    "Routing"). Dropping them with a log was rejected: it hides an app bug that breaks a MUST NOT (`sub:59`) and
    loses content silently.
16. **The order of `afterResponse` work after `session/load`. Decided:** launch the replayed children's
    collections first, then call `postInitialize()` (see "Replay"). The reverse order was rejected: the launch
    doesn't block, but a slow `postInitialize()` would delay every child's first fresh snapshot.
    - The launch and the end of the replay window happen when the transport accepts the response
      (`RequestOutcome.onResponseQueued`), not when `afterResponse` starts, so the agent's idea of history matches the
      client's, which treats everything after the response on the wire as live.
    - A failed load, including a response that never reached the transport, drops the root with every registration
      made during it.
    - *Extended* by question 31: the window also counts the history sends in flight, and the load handler waits
      for them before it answers.
17. **Forking a parent that has children. Decided:** no SDK work, a KDoc note on `AgentSupport.forkSession`, and
    a test (see "Replay"). The RFD puts the remap of copied ids on the agent (`rfd:1099-1106`), and those ids live in
    update contents, which the SDK doesn't rewrite.
18. **History versus live updates on the client. Decided:** a breaking change puts the opening response into the
    stream as `SessionEvent.Opened`, with `ClientSessionOperations.notify(SessionEvent)`, and the SDK uses the same
    boundary for child state (see "History and live updates").
    - Why breaking: v1 hands the app the response and the updates through separate channels, so no non-breaking
      shape can place the response. The workarounds were rejected:
      - per-update history/live tags repeat the position, and are wrong for new and resume;
      - an extra "opened" callback makes every app keep the same flag, is unclear for late children, and leaves
        two copies of the response;
      - SDK-owned state for a few values is a mixed model, because `notify` still delivers their raw, possibly
        stale updates.
    - The shared interface: an `internal` constructor on `Opened` and a non-overridable `notify(update, _meta)`
      extension keep agent code unchanged. A client-only `onEvent` mixin was rejected: two update methods, one of
      them abstract but unused.
    - A child's `Opened` has a `null` response, and every stream gets exactly one, unless its stream fails first. The
      root's response for children and a separate child variant were rejected.
    - The marker is delivered after the request has returned, and the rest of the queue with it, in the opening
      call's own coroutine, cancellably. A cancellation or a `notify` failure there fails the opening, so the rule
      is "an opening that fails before its answer gets no `Opened`", and not "a failed opening gets none". Making
      the delivery uncancellable, so that an opening could not fail once the marker was out, was rejected: it runs
      app code in `NonCancellable`, and a cancelled caller would lose its session while the id stayed taken.
    - A `CancellationException` that app code throws during the opening, while the caller is active, becomes an
      `IllegalStateException`, on every path.
    - Whether history was replayed stays internal, on the root's holder, set by the opening call. A public
      `Opened.historyReplayed` was rejected for now: it arrives after the events it describes, the app knows it
      already, and the protocol may refine replay (`replay_complete`, agent-client-protocol#2407; v2 replay modes).
      Recording the opening method was rejected too: the page distinguishes only replay versus no replay (`sub:505-508`).
    - The response is observed through an internal, synchronous, success-only hook in `Protocol`, not `await()`,
      `invokeOnCompletion` or `RequestOutcome`, and not a public or suspending hook.
      - *Changed later* (`9e17613`): a cancelled call no longer strips its hook before the graceful wait, so the
        hook may run for a response that arrives during that wait. The opening call's failure path already undoes
        it.
    - Child state is applied by the parent's consumer in queue order, before delivery, not in the handler at
      arrival: it matches the stream the app sees, and has one writer.
    - `ClientSubagentSession` is a final class with an `internal` constructor, and its `state` and `canCancel` stay
      public.
    - v2 gets the same shape as a separate type, in the v2 work.
19. **Holder lifecycle for children. Decided:** the holder holds a `BaseClientSession`; one opening per holder for
    every overload; child holders get their own creation path, live in a tree of holders, are exempt from reaping
    and end through a cascade; and each child has one opening until it has delivered `Opened` (see "Holders"). The
    opening first ran in the child's registration handler; question 20 moved it to a connection scope.
    - Keeping the factory re-claim from #146 was rejected: the response hook can't mark a completed holder, and the
      reopened session is never registered.
    - Letting a reopen join the open session, as the unmerged #148 proposed for JetBrains Air (which reopens a
      session when a tab is closed and opened again), was rejected: the replay would reach the open stream after its
      `Opened` and look live, and the page requires invalidating child state and grants on every load or resume
      (`sub:499-503`).
    - Letting a reload replace the open session (detach the old one without `session/close`, then open a fresh
      holder) was considered and not chosen: the strict rule is simpler, and a reload can be added later as an
      explicit API.
    - Internal members on `BaseClientSession` were rejected because Kotlin forbids them in interfaces, and
      `BaseClientSession` must be an interface: the existing public interface `ClientSession` extends it, and turning
      `ClientSession` into a class would break compiled callers and implementers.
    - A child's opening waits for its parent's holder to complete before it closes its queue and completes its own
      holder. Completing at once after `Opened` was rejected: the root's opening can still fail after its answer,
      and a child that had completed could not be failed with it. The cost is that a child's live updates and
      requests wait for the root's opening call (see "Holders").
    - A failed child's object is marked closed and stays in `subagents`, so the list only grows. Removing it from the
      list was rejected: it breaks that rule. Leaving it live was rejected too: its patches would still apply, and
      `cancel()` would send `session/cancel` for a session whose updates now go to the global handler.
20. **How the client gets a child's operations. Decided:** a client-only `SubagentOperations` with
    `suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations`, which the parent's
    consumer calls when it reaches the announcement; the SDK builds the `ClientSubagentSession` from the result, so
    `operations` stays on `BaseClientSession` and is always valid (see "Operations", "Types" and "Routing and
    delivery"). This also answers the former question 23: the operations are created in the parent's consumer,
    before the parent's `notify` sees the announcement. Objects are never reused across loads, because a load needs
    a closed session (question 19).
    - Inheriting it in `common.ClientSessionOperations`, as the earlier notes decided (commit `9d1dafb`), was
      rejected: `common` would import from `client`, and agent code could call it on
      `RemoteClientSessionOperations` and get `NotImplementedError`.
    - The child as the factory's argument was rejected: the child would exist before its operations, so either its
      `operations` getter would be filled in late and throw inside the factory, or it would have no getter and the
      app would keep a map. With the id, the operations get their session from the context, as roots do.
    - Running the factory in the child's own opening was rejected: the child would appear after the parent's
      `notify` saw its announcement. The cost of the chosen order is that the parent's stream waits for the
      factory, as a root's waits for `ClientOperationsFactory`.
    - An attach model (`child.attach(operations)`) was rejected: a child the app never attaches queues without
      bound and stalls the agent. Delivering the whole tree to the root's operations was rejected: every call would
      dispatch on an implicit context value.
    - The child's opening moved from its registration handler's coroutine to a scope from
      `Protocol.newConnectionScope`: for an open parent, that handler is busy in the parent's `notify`.
    - The call runs with the parent session in the context, except on the early path of `loadSession` and
      `resumeSession` with ready operations, where no session exists yet. The KDoc says so.
21. **Types of the client members. Decided:** plain getters: `subagents: List<ClientSubagentSession>` in
    announcement order, only growing; `title`/`description: String?`; `state: StateUpdate?`, with `null` for no
    confirmed current state and no last-known value; `canCancel: Boolean`; `cwd: String` and
    `additionalDirectories: List<String>` computed on read from the tree; and `parentSessionId` instead of `parent`
    (see "Types").
    - `StateFlow`s, the earlier recommendation, were rejected: every change already arrives as an event in the
      parent's stream, applied before delivery, and a flow would be a second channel that can run ahead of the
      stream and conflate. This changes `canCancel` from the `StateFlow<Boolean>` carried over from the earlier
      notes.
    - A plain getter for the directories and flows for the rest, which was the first version of this answer, was
      rejected as inconsistent: the argument for one holds for all.
    - An explicit confirmed/unconfirmed wrapper for `state` was rejected: there's no last-known value to wrap, so
      `null` says it.
    - `parent: BaseClientSession` was rejected: on the early path the root's object doesn't exist yet when its
      children are built.
22. **Malformed or abusive announcements. Decided:** each `subagent_update` is sorted at arrival into a patch, an
    announcement or a plain update, and the consumer acts on the tag; one with a blocking holder that isn't a child
    of its parent is rejected, delivered to the parent as a plain update and logged; a failed child holder keeps its
    id taken while its parent is live (see "Routing and delivery" and "Holders"). The map and the delivery move to a
    new internal `ClientSessionRegistry`, which takes the `GlobalSessionUpdateHandler` (see "Session registry").
    - Sorting in the consumer was rejected: it runs after the map has changed, and it would register off the
      handler thread.
    - Failing the connection, and dropping the update, were rejected (see "Malformed announcements").
    - "A failed child holder is dropped and can be replaced", from question 19, was replaced: the next patch for
      that id would have announced the child again and called the factory again.
    - *Changed later* (`12682c5`, question 33): a failed subagent keeps its id until its root's tree leaves the
      map, not only while its parent is live, and the "blocking holder" rule became "the id has an entry in the
      map".
    - Private functions in `Client` were rejected in favour of the registry: they'd spread the map rules through a
      large class, and testing them would need a full `Client`.
    - Returning the holder and the item to the handler was rejected: the registry already needs the global handler
      for the cascade, so it can deliver too. `Client.globalSessionUpdateHandler` stays as public API; `Client`
      only passes it on.
24. **Pending permissions for children. Decided:** every live `idle(cancelled)` answers the child's pending
    requests; after the client's `cancel()`, later requests are blocked only while the child has confirmed
    foreground work, until its next live state; `startTurn()` becomes `clearCancellation()`, which replaces only a
    completed signal; and a child's permissions follow wire order through `SubagentPendingPermissions`, owned by its
    holder and driven by the sorting (see "Pending permission requests").
    - *Superseded in part* by question 30: a client cancel answers only the requests pending then, and later ones
      reach the app, whatever the state. `clearCancellation()` stays root-only, in `RootPendingPermissions`. The
      `activeWork` rules below no longer apply.
    - Answering only an `idle(cancelled)` that follows an ancestor's cancel was rejected: the client can't tell, and
      the requests of cancelled work no longer apply either way.
    - Blocking until the next `running`, the earlier recommendation, was rejected: after a cancel that raced with
      ended work no new state comes, so it would deny every background request.
    - Keeping `startTurn()` was rejected: it cuts a waiting request off from every later cancel. The name
      `rearm()` was rejected as not descriptive.
    - Driving permissions from the consumer was rejected: it lags behind the wire by the app's `notify`.
    - A child's permission request joins the cancel race when it arrives, and the wait for the child's holder moves
      inside the race. Taking the signal only after the holder completed was rejected: a request that waited
      for the holder would miss a later `idle(cancelled)`, a `cancel()` and the root's close, and get an error instead of
      `cancelled` on close. The app still sees the request only after the holder completes.
    - `onState` sets `activeWork` before it calls `clearCancellation()`, so a cancel that overlaps a state gets the
      outcome of one of the two orders: a state followed by a cancel blocks until a further state, and a cancel
      followed by a state blocks only between the two.
    - An `idle(cancelled)` that arrives before the root's answer is held back like the other states, and its
      effect with it: it sets aside the requests pending at its arrival, and `onOpened(promote = true)` (now
      `onOpened(applyHeld = true)`) answers them
      `cancelled`, so the outcome is that of the live `idle`. After a load it is dropped like the rest of history,
      and those requests stay pending like the others. Dropping it after a resume too, the earlier behaviour, let a
      request of cancelled work reach the app.
    - Keeping the child's signal only in the child object was rejected: patches can arrive before it exists. The
      child object gets its holder only as a private constructor argument, to reach the signal for `cancel()`, and
      the holder stays internal.
25. **Close order on the client. Decided:** before the request, every descendant's permissions are closed; after a
    successful response, the registry closes the children maps, stops the openings, removes the subtree in one
    compare-and-set, marks the child objects closed and fails the incomplete holders, and `Client` removes their
    elicitation entries; a failed close removes nothing; on connection end nothing more happens (see "Close and
    connection end"). `ClientSessionImpl` gets two callbacks instead of calling `Client`, and
    `ClientSession.client` is deprecated.
    - *Changed later*: the closing mark moved from the root holder's `CLOSING` stage into the registry's snapshot
      (`ClientSessionRegistry.markClosing`, `02750a6`), the removal takes the tree out of the snapshot first, seals
      the `subagents` lists (there are no children maps any more) and no longer closes the permissions again
      (`72cdd34`), the session gets three callbacks (`closeTarget`,
      `markClosing`, `onClosed`), and the close decides from `closeTarget` instead of `isOpen` (question 32).
    - The root's holder has a `CLOSING` stage. `startClosing` reaches it first, and `registerChild` reads
      it after `addChild` and closes the new child's permissions, so a child announced during the walk, or after it and
      before the response, gets closed permissions. It stays after a failed close, as the closed permissions do,
      and it needs no lock. The registration checks inside its own update of the map that the root's entry is still
      there, which the removal takes out.
      The removal also closes every subagent's permissions. Narrowing the KDoc to the subagents that existed when the
      close started was rejected: the page says the client handles the pending requests of the closed session's descendants together with the parent's own (`sub:482`).
    - The close cancels the openings of unfinished children and doesn't join them, so a child's `notify` may still
      run after `close()` returns. The opening state's `Finished` claim (now `Completing`) keeps a stopped opening
      from completing its holder (see "Close and connection end").
    - Joining the openings, so that `close()` returned only after each such `notify` had reacted to the
      cancellation, was the earlier decision and was rejected. It needed the close to detect the opening it runs in,
      by job ancestry or a context element of the opening, or it would join itself. That detection had false
      matches, hung for a close in another scope that `notify` waited for under `NonCancellable`, and couldn't cover
      two roots that close each other from their children's `notify` under `NonCancellable`, which deadlocked. The
      guarantee was partial anyway: a child that had finished opening could already run its `notify` after
      `close()` returned, and the failure cascade never joined.
    - Closing descendants bottom-up, the earlier recommendation, was rejected: the order mattered only for removing
      holders one at a time, and one update removes them all.
    - Closing every session on connection end, also in the earlier recommendation, was rejected: v1 does nothing
      for roots on disconnect, and the agent side doesn't either. It would be one change for both.
    - Passing the registry or the holder to the session, and a single `onClose(_meta)`, were rejected (see "Close
      and connection end").
    - An `ElicitationRegistry` was rejected in favour of a helper for session-scoped request handlers (see "Session
      registry").
26. **RFD changes after `67cde2d5`. Decided:** the design follows the RFD through four commits (`7ec5185c`,
    `14560463`, `b3f6123f`, `c392d7e9`), and the spec was pinned to `13b76582`, the latest revision then. The RFD became Completed on 2026-11-20 (`9d44c77a`),
    with its rules on the stable page, and the file now cites that page at `01a54c84` (see "Sources"). The last step,
    from `c392d7e9` to `13b76582`, changes no subagent model, test or schema entry. It moves the RFD to Preview and
    shifts line numbers. The only model change is the `@UnstableApi` `ToolCallContent.Session` variant in the stable
    v1 sealed class, a source-breaking addition noted in the release note; the agent's capability check covers it as
    it covers `session_message`. The delegated-task rule changes the examples. Per-item cancels and v2's `session`
    content go into "Looking ahead": those methods exist only in v2. One-shot children, view linking and lost
    tracking need no change.
    - Leaving the variant out was rejected: a client that advertises `subagents` would lose every tool-call update
      carrying a reference.
    - Adding `ToolCallContent.Unknown` in the same change was rejected: it changes stable v1 decoding (see "Side
      findings").
    - Not checking the capability for `session` content, the first version of this answer, was rejected: the pages
      say an agent sends `session` content only to a client that advertised the capability (`tc:357`, `sub:59`), with no
      MUST keyword, and the root's `notify` already checks `session_message` the same way.

#### Shared state and the fixes after the implementation

These came after the first implementation, from a review of the runtimes' shared state and the fixes it led to.
The sections above describe the result.

27. **One atomic per rule. Decided:** state that several coroutines share is an immutable value behind one atomic
    for everything one rule connects, written with a pure CAS whose results are read from the snapshot that
    `getAndUpdate` returns. A lock is taken only where an effect, such as a send whose place on the wire matters,
    must not lag the update, and a `Mutex` only for a section that must suspend. `AGENTS.md` ("Shared state") states
    the rules. Applied as:
    - the agent's `SessionTable(roots, subagents)`; `SubagentSessionWrapper.State(phase, cancelGranted,
      factoryRunning, factoryState)` under the child's lock (`b708f9d`); `PromptSession.Cancels(running, requested,
      answering)` for a turn's cancels (`c5afd13`); the `ReplayWindow` state;
    - the client's `SessionsStorage` (questions 33 and 32); `ClientSubagentSession.Values`; the subagent holder's
      `OpeningState`, which carries the set-up session, so a second setup throws instead of replacing it
      (`d8929f8`);
    - `ElicitationSessionStore` in one insertion-ordered map, and the remaining CAS lambdas made pure (`a88997a`).
    - Rejected: keeping a rule's state in several atomics and keeping the rule true by the order of the writes and
      reads, which was the earlier shape in each of these places.
28. **Live delivery under a fair `Mutex`. Decided** (`d33808b`): once a holder's queue is closed, its updates are
    delivered one at a time, in arrival order, under the holder's fair `liveDelivery` mutex, and a prompt turn waits
    for it before its response event. `notify` must not wait for a later event of its own session, and its KDoc says
    so.
    - It replaced the late-delivery chain and the fast path for an open session, under which a session's live
      `notify` calls only *started* in arrival order: a `notify` that suspended was overtaken by the next update, so
      a subagent's message chunks could reorder.
29. **Held cancels, each. Decided** (`440f8f2`): a `session/cancel` that arrives with a grant in effect while the
    child's factory runs awaits one deferred of the factory's session, and every such cancel is delivered once the
    factory returns, as any later cancel is, if the grant still holds and the child is still registered. Removing
    the root completes the deferred, so held cancels end even if the factory never returns.
    - It replaced a latch under the child's lock that delivered exactly one held cancel from a launched job.
30. **A client cancel answers only the pending requests. Decided** (`2beda46`): after
    `ClientSubagentSession.cancel()`, later permission requests reach the app, whatever the child's state. A live
    `idle(cancelled)` still answers the pending requests, and the hold-back before the root's answer is unchanged.
    - The window that also answered later requests while the child's last live state was `running` or
      `requires_action` (question 24) was dropped: ACP asks the client to answer the requests pending at the cancel
      and lets the user answer a descendant's later ones, and the window silently denied every request of a child
      that kept working without a new state.
31. **The replay's history sends are counted, on the agent. Decided** (`cee1b06`, `deed1e4`, `2b19108`): the
    window counts the root's subtree's sends in flight, a child's `SubagentUpdate`s and its own-stream updates
    alike, and the load handler marks it closing and waits for them before it answers. A send that starts while the
    load is being answered waits for the window to close and is live. The window lives in its own internal
    `ReplayWindow`, owned by the root.
    - The bug: a child's update read the window as open, counted itself as history, and only then reached the
      transport, while another coroutine sent the response, so the update could follow the response on the wire.
      The client then took its grant as in effect, while the agent had recorded none and ignored the next
      `session/cancel` for the child.
    - The root's own updates aren't counted, so only those that the replay sends before it returns are surely
      history.
    - Known limitation, accepted: a request batched with the load that sends such an update for the loaded subtree
      after the replay hangs, with the load, because the batch's one response frame waits for both.
32. **The close decides from one snapshot load. Decided** (`799b2b6`): `ClientSessionRegistry.closeTarget` returns
    `OPEN`, `FAILED` or `CLOSED` from one load of the snapshot, so a root that the snapshot marks failed throws
    "failed to open" and sends nothing, even while its cascade drains.
    - It replaced `isOpen`, which read the snapshot and then the holder's failed flag. That flag is set only after
      a failed root's drain, so a close during the drain sent `session/close`, removed the tree early and returned
      success.
33. **The client registry keeps one entry per id. Decided** (`4ad36e4`, `02750a6`, `2f43935`, `12682c5`,
    `162c785`): the registry's snapshot holds the running opening calls, as tokens, and one entry per session id: a
    root with its state (speculative, claimed, answered, open or failed, and the close mark), or a subagent with
    whether it failed. The tree, the claims and the close mark live there, not on the holders.
    - A claim needs its call running, so a response hook that runs after its call ended claims nothing. The end of
      a call is one update.
    - A failed root's tree leaves the map when its cascade ends, not before its drains, so "in the map" means
      "owns the id". Meanwhile the failed root takes no subagents, at any depth, and an agent request for it fails
      at once with `-32002`. A failed subagent keeps its id until its root's tree goes.
    - `markClosing` in the registry replaced the root holder's `CLOSING` stage, and `registerChild` reads the mark
      in the snapshot its own update replaced.
    - Every holder owns its session's permissions, a root's too, and one permission handler takes the holder at
      arrival through `holderForRequest`, so a root's request also joins the cancel race before its session exists.
    - It replaced the claim, phase and side-set fields (`RootPhase`, `Stage`, `ClaimedHolder`, per-holder children
      maps with a rollback, a holder's `blocksId`), whose rules spanned several atomics.
