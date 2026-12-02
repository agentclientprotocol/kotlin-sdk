# Test audit: model, protocol, integration and sample tests

Branch `eugenethedev/subagents` at `31de2ec`, against merge base `ed806e0`. I read the code and ran no Gradle.
Line numbers refer to `HEAD`. "Saved" is net lines removed from the PR, an estimate.

## Summary

| Area | KEEP | MERGE | REMOVE | SIMPLIFY | Lines saved |
|---|---|---|---|---|---|
| Model serialization and conversion (`acp-model`) | 4 groups | 11 | 5 | 1 | ~169 |
| Protocol (`ReadLoopOrderingTest`, `BatchProtocolTest`) | 2 groups | 2 | 0 | 1 | ~56 |
| Integration (`SubagentsTest` and support, other changed files) | 6 tests + 4 files | 1 | 9 | 3 | ~419 |
| Samples (`SubagentsSampleTest`, `DelegatedWorkTest`, `AwaitSettledTest`) | 10 tests + 1 file | 2 | 1 | 2 | ~45 (plus 30 sample runs cut to 4) |
| **Total** | | **16** | **15** | **7** | **~689** |

Top savings:
1. Integration: remove 9 `SubagentsTest` cases that repeat one runtime's rule (~327 lines, 18 test runs over STDIO and WebSocket).
2. Model: merge or drop near-duplicate round trips across the three serialization files (~169 lines).
3. Integration: merge the nesting test into the live-child test (~40).
4. Protocol: share `FrameTransport` and `test()` between `ReadLoopOrderingTest` and `BatchProtocolTest` (~35).
5. Model: drop the two "patch field round trips alone" tables, which the all-null and all-value cases cover (~33).

### Regression tests found (keep them all)

| Test | Fix commit |
|---|---|
| `CapabilitiesConversionTest.the v1 client subagents capability does not convert to v2` | `8763c7f` |
| `ReadLoopOrderingTest.aCancelledCallWhoseGracefulWaitEndsWhileTheReadLoopRunsItsHookEndsOnlyAfterTheHook` | `7e3b69d` |
| `ReadLoopOrderingTest.requestHandlerRunsUntilItSuspendsBeforeAFollowingNotificationIsHandled` | `9395c5d` |
| `ClientNegotiatorTest.a cancelled negotiation does not cancel later calls` | `a136aed` |
| `SimpleAgentTest` unknown-session request test (rewritten: no sleep, exact `-32002`) | `9f0220d` |
| `AwaitSettledTest` (both cases) | `7dafeb3`, `f136cb1` (sample race) |

None of the integration tests proposed for removal is a regression test. `SubagentsTest` has 3 commits on the
branch: the initial add, a flake fix (`3ce2609`) and an API change (`3e8548b`).

---

## REMOVE

### Integration: `acp-integration-test/src/commonTest/kotlin/com/agentclientprotocol/SubagentsTest.kt`

Every case runs twice, through `StdioSubagentsTest` and `WebSocketSubagentsTest`. The cases below repeat a rule that
only one runtime decides. Nothing in them depends on the transport. The runtime test named under each one already
proves the rule with exact wire control, so the runtime side should keep the case.

| # | Test (lines) | Covered by (runtime side keeps it) | Saved |
|---|---|---|---|
| R1 | `a feed that ends while running reports unknown and one that ends after idle reports nothing` (538-597) | `AgentSubagentsTest.a feed that ends while the child is active reports unknown` (1439), `...a feed that ends while the child is not active sends nothing` (1460). The client applies `unknown` like any other state: `ClientSubagentSessionTest.a live state keeps omitted clears on null and replaces on a value` (387). | 62 |
| R2 | `revoking the grant disables cancel for null capabilities and for a null cancel control` (458-499) | Client: `ClientSubagentSessionTest.canCancel follows the cancel control of the latest capabilities` (404; the `{}`, `{"cancel":null}` and `null` cases) and `...capabilities are replaced as a whole...` (427). Agent: `AgentSubagentsTest.session cancel after the grant is revoked is ignored` (1030; both revocations). | 42 |
| R3 | `an announced child is in the parent's subagents inside the notify for its announcement` (135-173) | `ClientSubagentSessionsTest.a subagent exists with its operations and announced values inside the parent's notify for its announcement` (184; title, cwd and inherited directories for every opening), `...subagents grow in announcement order...` (320), `ClientSubagentSessionTest.a new subagent has no reported values and inherits the directories` (216). | 39 |
| R4 | `session resume makes children announced after the response live and their grants apply` (724-762) | `AgentSubagentsTest.subagents announced from postInitialize are live, however the session was opened` (2230). Client: `ClientSubagentSessionsTest.capabilities and state before the answer are dropped after a load and promoted otherwise` (344; covers resume) and `each stream gets its history then exactly one Opened...` (132; the "late" child after the answer, for resume too). | 39 |
| R5 | `a child whose setup fails on the client leaves the parent's stream working and its requests fail` (839-875) | `ClientSubagentSessionsTest.a failed setup fails only that subagent and the parent keeps getting its updates` (693). It has the same "missing interface" case, the handoff to the unconnected handler, and the error response to the child's permission request. | 39 |
| R6 | `a cancel that arrives while the child's factory runs is delivered once the factory returned` (501-534) | `AgentSubagentsTest.each session cancel held while a granted factory runs is delivered after it returns` (1125). The rule is agent-only; the client just sends `session/cancel`. | 34 |
| R7 | `cancel without a grant throws locally and the agent's child is not cancelled` (426-456) | `ClientSubagentSessionTest.cancel without a grant throws and sends nothing` (464), `AgentSubagentsTest.session cancel on a child without a grant is ignored` (1017). | 31 |
| R8 | `without the subagents capability the agent has no subagents and sends nothing about them` (105-133) | `AgentSubagentsTest.subagents accessor is null without the capability` (347), `...a root without the capability rejects subagents updates` (907; includes `session_message` and `ToolCallContent.Session`). The positive capability path is still end-to-end in every kept test. | 28 |
| R9 | `session load with an operations factory delivers the same sequence` (710-722) | The two `loadSession` overloads differ only in the client. `ClientSubagentSessionsTest` runs its stream-order and held-back tests (132, 184, 344, 382) over `allOpenings`, which includes `loadWithFactory`. The agent side is identical to the kept early-delivery load test. | 13 |

R1 to R9 save ~327 lines, plus the helpers they alone use (see SIMPLIFY I-S3). Confidence: confirmed by reading
both sides.

### Model

| # | Test (lines) | Covered by | Saved |
|---|---|---|---|
| M-R1 | `SubagentSessionUpdatesSerializationTest.each subagent update patch field round trips alone` (90-105) and `each session message patch field round trips alone` (300-316) | The serializer decodes and encodes each field with its own independent call (`SubagentSessionUpdateSerializers.kt:26-51, 57-76`). `...with only a session id leaves every patch field undefined` / `...with only a message id...` prove all-absent. `every ... patch field distinguishes absent null and value` proves each field's `null` and value with exact JSON. A field-alone case adds nothing. Plausible rather than confirmed: if you want to guard against future cross-field coupling, keep one of the two tables. | 33 |
| M-R2 | `SubagentStateSerializationTest.stop reason fields are not shared with the unrecognized state fields` (253-261) | `unrecognized stop reason keeps its fields but not the snapshot fields` (206-222) asserts the exact key set of `IdleStopReason.Other.fields`. | 9 |
| M-R3 | `SubagentStateSerializationTest.real unknown state differs from an unrecognized state` (59-66) | `known states round trip` (39-40, `unknown` → `StateUpdate.Unknown`) and `unrecognized state round trips unchanged and keeps meta` (69-78, `paused` → `Other`). | 8 |
| M-R4 | `SubagentSessionUpdatesSerializationTest.subagent update encodes only the defined patch fields` (521-528) | Every `assertRoundTrips` compares the exact encoded JSON, so undefined fields are already shown to be omitted: `subagent()` alone, the `null`/value matrix, and `empty additional directories list differs from null`. | 8 |
| M-R5 | `CapabilitiesConversionTest.v2 client capabilities convert to v1 without subagents` (310-313) | The existing test at 255-263 asserts `V1ClientCapabilities(fs = null, terminal = false, elicitation = ...) == v2.toV1()`. Data-class equality already fixes `subagents = null`. | 5 |

### Samples

| # | Test (lines) | Covered by | Saved |
|---|---|---|---|
| X-R1 | `SubagentsSampleTest.a live child's stream starts with Opened` (115-121) | A client runtime rule: `ClientSubagentSessionsTest.each stream gets its history then exactly one Opened then its live updates` (132; the "late" child gets `Opened` first). It also says nothing about the sample's own code: the sample labels any update before `Opened` as history (`TreeClientSessionOperations.kt:93`). | 7 |

---

## MERGE

### Integration

**I-M1. Merge `a grandchild and a relayed child with an explicit parent appear in the right place of the tree`
(290-338) into `a live child reports its work and updates on the right streams in order` (215-286). Saves ~40.**

In the merged test, the live child's factory announces one grandchild from `ctx.subagents`. The test then asserts:
- `session.subagents.single().subagents` is `[grandchild]` with `parentSessionId == childId`;
- the grandchild's announcement is on the child's stream, not on the root's;
- the grandchild gets exactly one `Opened`.

Drop the relayed case (`parent = childId`). On the wire, a relayed and a nested announcement are identical: a
`subagent_update` on the child's stream. So the client can't tell them apart, and the agent half is
`AgentSubagentsTest.an explicit parent naming a descendant puts the announcement on that parent's stream` (873).

### Model

| # | Merge | The merged test asserts | Saved |
|---|---|---|---|
| M-M1 | `SubagentSessionUpdatesSerializationTest`: `unrecognized stop reason round trips through a subagent update` (212-224), `idle state with an error stop reason decodes inside a subagent update` (226-240) and `known state with a malformed meta keeps the state without meta` (251-257) into `unrecognized state round trips through a subagent update` (201-210) | One table of nested `state` payloads with the expected `StateUpdate`, plus the exact re-encoded JSON where the payload is canonical: `Other` state, `Other` stop reason, `error` with an error object, known state with a malformed `_meta`. `StateUpdate` itself is covered in `SubagentStateSerializationTest`. What the nested cases add is that the lenient `state` field doesn't swallow valid non-trivial states, and one table shows that. | 29 |
| M-M2 | `capabilities are replaced as a whole` (115-127) and `capabilities with a null cancel decode as empty capabilities` (129-138) | `"capabilities":{}` and `"capabilities":{"cancel":null}` both decode to `Value(SubagentSessionCapabilities())` and encode as `{}`. `{"cancel":{}}` and `null` are already in the `null`/value matrix (55-88). "Replaced as a whole" is client behavior, proved in `ClientSubagentSessionTest` (427), not a serializer property. | 14 |
| M-M3 | `SubagentCapabilitiesSerializationTest.session cancel capabilities round trip with meta` (128-139) into `subagent session capabilities decode cancel with meta` (74-79) | Decoding `{"cancel":{"_meta":…},"_meta":…}` gives the expected value, and encoding it gives the same JSON. The trailing `assertNotNull(decoded._meta)` after `assertEquals` is redundant. | 10 |
| M-M4 | `SubagentSessionUpdatesSerializationTest.malformed known state decodes as an absent state and never as other` (242-249) into `malformed lenient subagent update fields decode as absent` (140-162) | Add `"state":42` and `"state":[]` to the lenient table. `"running"`, `{}` and `{"state":4}` are already there. The table's `assertEquals(SubagentUpdate(child), decoded)` already shows "not `Other`". | 8 |
| M-M5 | `SessionMessage`: `session message with all invalid content blocks decodes as an empty list` (341-350) into `skips unparseable content blocks` (330-339). Also drop the `content:null` half of `content null and empty list stay distinct` (318-328), since the matrix at 266-298 has it. | A two-case table: some blocks invalid → the valid ones remain, all invalid → `Value(emptyList())`. Each case re-encodes exactly. | 10 |
| M-M6 | `SubagentStateSerializationTest.error stop reason without error round trips` (132-138) into `omitted null and malformed error decode as no error` (140-147) | For each error variant (the `""` case is the same payload as 132-138), decoding gives `Idle(Error())` and encoding gives `{"state":"idle","stopReason":"error"}`. | 6 |
| M-M7 | `SubagentStateSerializationTest.idle without a stop reason omits it on encode` (186-192) into `absent null malformed and non string stop reasons decode as no stop reason` (194-204) | Add the encode assertion `{"state":"idle","_meta":{"k":"v"}}` to every case, which also shows that a dropped malformed `stopReason` is not re-emitted. | 6 |
| M-M8 | `SubagentStateSerializationTest.non object value is a decode failure` (106-111) and `missing or non string state is a decode failure not an unrecognized state` (113-118) | One `assertFailsWith<SerializationException>` table over both lists. | 5 |
| M-M9 | `SubagentSessionUpdatesSerializationTest.malformed cwd fails` (172-177) and `malformed additional directories fail` (179-192) | One "strict fields fail the update" table. | 5 |
| M-M10 | `SubagentCapabilitiesSerializationTest.client capabilities decode subagents marker` (26-31) and `client capabilities encode empty subagents marker as empty object` (50-55) | `{"subagents":{}}` decodes to `SubagentCapabilities()` and encodes back to `{}`. | 5 |
| M-M11 | `SubagentCapabilitiesSerializationTest.subagents marker meta that is not an object decodes as null` (67-72) and `malformed capability meta decodes as null` (109-114) | One table: a non-object `_meta` on each of the three capability types decodes as `null`. | 4 |
| M-M12 | `CapabilitiesConversionTest.absent v1 client subagents capability converts to v2` (305-308) into the regression test `the v1 client subagents capability does not convert to v2` (288-303) | The regression test ends with the control case `V1ClientCapabilities(subagents = null).toV2() == ClientCapabilities()`, which follows the AGENTS.md "control case" rule. | 4 |

Model MERGE total: ~106.

### Protocol: `acp/src/jvmTest/kotlin/com/agentclientprotocol/protocol/ReadLoopOrderingTest.kt`

| # | Merge | The merged test asserts | Saved |
|---|---|---|---|
| P-M1 | `typedOverloadPassesTheDecodedResponseAndReturnsTheSameValue` (238-254), `bothTypedOverloadsReadANullResultAsAnEmptyObject` (256-269) and `typedOverloadSkipsTheHookOnADecodeFailureAndFailsLikeThePlainOverload` (271-288) | One table over the result payload (`{"_meta":…}`, `null`, `"not an object"`) that sends the request through both typed overloads. It checks that they return the same value or throw the same exception class and message, that the hook sees the returned instance, or never runs on a failure. Keep the params and `getOutgoingRequestSessionId` checks once. | ~15 |
| P-M2 | `hookDoesNotRunForAnErrorResponse` (140-151) and `hookDoesNotRunAfterTheProtocolCloses` (211-222) | "The hook is skipped when there is no success to hand over": call 1 gets an error response (`JsonRpcException`), then call 2 is answered after `protocol.close()` (`CancellationException`), and the hook count stays 0. | ~6 |

### Samples: `samples/kotlin-acp-client-sample/src/test/.../subagents/SubagentsSampleTest.kt`

| # | Merge | The merged test asserts | Saved |
|---|---|---|---|
| X-M1 | `each replayed stream gets its history, then Opened, then live updates` (205-217) into `each replayed stream tells what the stream showed live` (219-232) | Add `assertTrue(replayed.isNotEmpty())` per stream. The two prefix checks in 214-215 hold by construction, because the sample itself labels "history: " exactly the updates before `Opened` (`TreeClientSessionOperations.kt:93`, `showHistory`). The only real content left is `opened > 0`: each stream has a history. The ordering rule belongs to `ClientSubagentSessionsTest` (132). | 12 |
| X-M2 | `closing the root closes every subagent below it` (160-172) and `closing the loaded root closes every replayed subagent` (318-328) | One helper or table over (part, session, "before close" / "before the second close" label, the agent's close line). After each close, no descendant can be cancelled and `cancel()` throws. | 8 |

---

## SIMPLIFY

| # | Where | Change | Saved |
|---|---|---|---|
| P-S1 | `ReadLoopOrderingTest.kt:33-54` (`FrameTransport`) and `84-99` (`test`) | These duplicate `BatchProtocolTest.kt:38-87`. Move the `BatchProtocolTest` versions into one shared jvmTest file in `protocol`, for example `ProtocolTestSupport.kt` (it is a superset, with `failSend`, `beforeSend` and so on), and give `test` an `options: ProtocolOptions = ProtocolOptions()` parameter. `HeldDispatcher` stays in `ReadLoopOrderingTest`. | ~35 |
| I-S1 | `SubagentsTest.kt:105-875`, the kept tests | Each one repeats `ScriptedAgentSupport().apply { newRoot(rootId) }`, `connect`, `start`, `SubagentWorld()`, `openNew { world.create(it) }` and `rootContext()`. A private `openRoot(...)` that returns a small fixture (`support`, `world`, `session`, `context`) removes ~3-4 lines from each of the ~5 tests that open a new root. | ~15 |
| I-S2 | `SubagentsTest.kt:766-835` (`closing the root answers a pending child permission request cancelled and ends the child`) | Keep the cross-runtime part: the real agent's `close` waits for the child's permission outcome, the client answers it `cancelled` before the response, and the child's collection is cancelled and `canCancel` is false. Drop the reload half (the `loadRoot` script at 777-786 and 822-834), which `ClientSubagentCloseTest.after a successful close...` (113, `assertReloadRegisters`) and `AgentSubagentsTest.after a root is closed its subagents are gone at every depth` (1614, reuses the ids) cover. Also drop the "announce on the closed root" assertion at 818-820 (agent 1614) and the kept-list and title assertions (client 113). | ~25 |
| I-S3 | `SubagentTestSupport.kt` and `SubagentsTest.kt` helpers, after R1 to R9 | Delete what only removed tests used: `resumeRoot` and `onResume` (124-125, 148-153, 178-179), `postInitializeScript` (104, 109), the `globalHandler` parameter of `connect` (84, 87), `subagentUpdates` (101-102). After R9, `assertLoadedTree` has a single caller and can be inlined. | ~12 |
| X-S1 | `SubagentsSampleTest.kt:83-93` | Every one of the 15 tests calls `eachRun`, which runs the whole sample twice: 30 runs, each with up to a 30 s timeout. The sample is deterministic per script, and `AwaitSettledTest` now pins its one known race. Compute the 4 runs (2 contexts × `declareSubagents`) once, in `companion object` lazies, and let each test only check them. No lines saved, but about 26 fewer sample runs per `check`. The tradeoff: one broken run fails every test at once, which is acceptable for a sample test. | 0 (time) |
| X-S2 | `samples/.../subagents/agent/DelegatedWorkTest.kt:23-67` | The four synchronous mappings (returns → `EndTurn`, throws → `Error(message)`, `withTimeout` inside → `Error`, `PermissionCancelledException` → `Cancelled`) become one table. Keep the cancel-request, late-cancel and caller-cancellation tests as they are. Each `fun x() { runBlocking { … } }` can also be `fun x() = runBlocking { … }`. | ~18 |
| N1 | `ClientNegotiatorTest.kt:155` | A single-line KDoc (`/** Fails later calls … */`) on a test breaks the AGENTS.md rule "Never write a single-line KDoc". Delete it, since the test name says the same thing, or make it a block comment. | 1 |

---

## KEEP

### Model
- `SubagentCapabilitiesSerializationTest`:
  - `client capabilities keep subagents meta and round trip`
  - `...subagents is absent null and omitted on encode`, the required absent/null distinction
  - `malformed subagents decodes as absent without failing the enclosing capabilities`
  - `subagent session capabilities round trip and omit absent fields`
  - `treat omitted and null cancel the same`
  - `malformed cancel decodes as null...`
  - `capabilities that are not objects fail to decode`
- `SubagentStateSerializationTest`:
  - `known states round trip`
  - `every known stop reason round trips`
  - `unrecognized state round trips unchanged and keeps meta`
  - `...with a malformed meta is preserved as received`
  - `extra fields beside a known state are dropped`
  - `malformed state meta decodes as null`
  - `idle with error stop reason round trips`
  - `error beside a non error stop reason is dropped`
  - both usage tests
  - `unrecognized stop reason keeps its fields but not the snapshot fields`
  - `unrecognized stop reason without extra fields round trips`
  - `encoding an unrecognized stop reason never lets its fields override the snapshot`
- `SubagentSessionUpdatesSerializationTest`:
  - the id-only tests
  - the `null`/value matrices
  - `empty additional directories list differs from null`
  - the lenient tables and `do not disturb valid siblings`
  - the required-id failures
  - all `SessionMessageChunk` tests
  - all `ToolCallContent.Session` tests
  - `the three discriminators decode inside a full session notification`
  - `an invalid known subagent update fails the notification instead of becoming unknown`, the only test that a known but invalid variant doesn't fall back to an unknown update
- `SessionUpdateConversionTest`:
  - `v1 subagent updates have no v2 form`
  - `v1 session tool call content does not cross to v2`

  These are the only tests of those conversion rules.
- The `CapabilitiesConversionTest` regression test.
- The one-line `MaybeUndefined` import changes in the other v2 tests are just the package move.

### Protocol
- `BatchProtocolTest` additions: `responseQueuedHooksRunOnceTheWholeFrameIsAcceptedAndBeforeFollowUps` and
  `responseQueuedHookIsSkippedForErrorRepliesAndFailedSends`. They are the only Protocol-level tests of the AGENTS.md
  `onResponseQueued` rule: it runs after transport acceptance and before `afterResponse`, never for an error or a
  failed send.
- `ReadLoopOrderingTest`:
  - `hookRunsBeforeTheCallerResumesAndBeforeAFollowingNotification`
  - `hookRunsForACancelledCallWhoseResponseArrivesDuringTheGracefulWait` (the AGENTS.md "may have run for a call that then ends with `CancellationException`")
  - the `7e3b69d` regression test
  - `throwingHookIsIsolatedFromTheCallerAndTheReadLoop`
  - `batchCallsAreUnaffectedByAHookedSingleCall` (the only test of a hooked response that arrives inside a batch frame)
  - `notificationHandlersRunTheirSynchronousPartsInArrivalOrderWithoutWaitingForEachOther`
  - `notificationHandlerRunsUntilItSuspendsBeforeAFollowingResponseIsHandled`
  - the `9395c5d` regression test
  - `aDispatcherInTheAdditionalContextLetsAFollowingResponseOvertakeTheHandler` (the control case for the "no dispatcher in the additional context" rule)

### Integration: what stays in `SubagentsTest`, and why it is end-to-end
After the changes, each wire message that subagents add crosses a real transport in both directions at least once:
- `a child announced during a prompt is delivered to the prompt flow and listed after it` (175-211). It is the only
  test of announcing from a prompt turn's context: `AgentSubagentsTest` announces only from the root context. Only
  `ClientPromptTurnTest` (110) covers the client half.
- `a live child reports its work and updates on the right streams in order` (215-286, with I-M1 merged in). It covers
  `subagent_update`, `session_message` and session tool-call content, and stream routing in both runtimes.
- `a child's permission and file requests reach its operations and the answers return to it` (342-371). It is the
  only agent-to-client request round trip for a child id.
- `cancel with a grant reaches the child and answers its pending permission request cancelled` (375-424). It is the
  only `session/cancel` round trip for a child id together with the client's pending-permission answer.
- `session load with early delivery replays children before the response and the live child continues` (696-708,
  with the `replayingChild` and `assertLoadedTree` helpers). It is the only test where the agent's replay window,
  closed from `onResponseQueued`, and the client's history/`Opened`/live split meet.
- The close test, trimmed by I-S2. It is the only test where the real agent's `close` waits on the client's
  close-time permission answers.
- `StdioSubagentsTest` and `WebSocketSubagentsTest` stay as they are.

Other integration files:
- `ClientNegotiatorTest.a cancelled negotiation does not cancel later calls`, a regression test (see N1 for its KDoc).
- `SimpleAgentTest`: the `notify(SessionEvent)` changes are a mechanical API adaptation, and the unknown-session test
  is a regression test that now has no sleep.
- `FeaturesTest`: an API adaptation.

### Samples
- `SubagentsSampleTest`:
  - `the parent names a child only after the child's announcement` (the sample's ordering)
  - the cleaner cancel and tester failure tests (the sample's outcome mapping, shown end-to-end)
  - `the relay nests the native agent's workers under their parents`
  - `without the subagents capability the agent works inline...`
  - `each replayed child is announced under its latest title...`
  - `a replayed child ends with its live outcome...`
  - `the load rebuilds the recorded tree of subagents`
  - `nothing replayed counts as active work or grants cancel`
  - `a replayed subagent can be cancelled once the agent grants cancel again`

  These check the sample's `SessionRecord` replay and scripted behavior, not runtime rules. `nothing replayed...`
  partly repeats `ClientSubagentSessionsTest` (344) in its "at open" block. I keep it because the sample prints that
  line as its showcase.
- `AwaitSettledTest`, a regression test for the sample's own race. It is already parameterised.

## Open questions / follow-ups
- If the stack split puts the agent and client runtimes in separate PRs, `SubagentsTest` can only land in the PR
  that has both. The kept set is small enough to go into the last PR of the stack.
- M-R1 is the only removal I hold as plausible rather than confirmed. Keep one "alone" table if the serializer may
  later stop handling each field with its own call.
