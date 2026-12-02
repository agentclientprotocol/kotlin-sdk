# How can `eugenethedev/subagents` be split into a stack of PRs on `master` with no synthesized intermediate code, and how big is each layer?

## Final plan at `8dc52e6` (2026-12-01, Option H)

**Sources checked:** this repository only. Tip `8dc52e6`; `HEAD` `71d4c59` differs from it only under `.agents/`.
Merge base `ed806e0`. Read-only: `git diff -M --numstat ed806e0 8dc52e6`, `git show`, `grep`. Gradle was not run.
**Confidence:** high for file placement and compile dependencies. Medium for "every layer passes `check`" (see the
risks below).

### Decisions applied

- **Option H, chosen by the user.** The agent layer comes before the client layer. In the agent layer, two of
  master's files get one added line each, `import com.agentclientprotocol.common.notify`:
  - `client/ClientSessionHolder.kt`, needed for its call at master line 133;
  - `client/ClientSessionImpl.kt`, needed for its call at master line 182.
- **`c82ca99`.**
  - `common/ClientSessionOperations.kt` no longer imports `client.clientSubagentSession`, `currentCoroutineContext` or
    `ensureActive`. Its final form compiles without client API, so it lands final in L7.
  - The unknown-session test (`9f0220d`) moved from `SimpleAgentTest` to `ClientUnknownSessionRequestTest` and its
    STDIO/WebSocket subclasses.
- **I checked the claim about `ClientPermissionCancellationTest`; it holds.**
  - `e1af69a` replaced `startTurn()` with `clearCancellation()`.
  - Master's `startTurn()` is `if (current === CLOSED || !current.isCompleted) current else CompletableDeferred()`
    (`ed806e0:acp/.../client/PendingPermissionCancellation.kt`). The new `clearCancellation()` is
    `if (current.isCompleted && current !== CLOSED) CompletableDeferred() else current`. Both replace the signal
    exactly when it is completed and is not `CLOSED`.
  - The parent of `e1af69a` had the same predicate as master (the `-` line in `git show e1af69a`). So the commit
    changed no behavior, and its message, "always replaced", is inaccurate.
  - Master's v1 `cancel()` calls `pendingPermissions.cancelPending()` in a `finally`
    (`ed806e0:.../ClientSessionImpl.kt:93-98`).
  - The new test, "a request still waiting when the next turn starts is answered by a later cancel", uses only
    existing helpers (`withV1Client`, `UserOperations`). So the final file goes in the agent layer (L7). I did not run
    the test.

### Layers

Sizes come from `numstat` at `8dc52e6`, regrouped by layer; "~" marks estimates for split files. Weighted = production
+ tests/2. API dumps, Gradle files and Markdown count as production.

| # | Layer | Production | Tests | Weighted |
|---|-------|-----------:|------:|---------:|
| L0 | Orchestration tooling | ~475 | 0 | **~475** |
| L1 | Build infra | ~150 | 137 | **~220** |
| L2 | Samples restructure | ~340 | 0 | **~340** |
| L3 | `MaybeUndefined` move + pure moves into `internal` | ~117 | ~18 | **~125** |
| L4 | `Protocol` hooks and read-loop ordering, plus `ClientNegotiator` and pagination-adapter fixes | ~393 | 574 | **~680** |
| L5 | v1 subagent models, plus `session/close` model promotion | ~1,490 (incl. ~490 `acp-model.api`) | 864 | **~1,925** |
| L6 | v2 close/delete identity + `PendingPermissions` | 240 | 430 | **~455** |
| L7 | **v1 agent runtime + `SessionEvent`** (agent layer) | ~1,790 | ~3,750 | **~3,665** |
| L8 | **v1 client runtime** + client unit tests | ~3,200 | ~1,367 | **~3,885** |
| L9 | v1 client wire tests (test-only) | 0 | 3,052 | **~1,525** |
| L10 | Cross-transport `SubagentsTest` (test-only) | 0 | 750 | **~375** |
| L11 | Subagents sample | ~2,040 | 539 | **~2,310** |

L7 and L8 are above ~3k because neither runtime can be split without synthesized code.

- **L7** is over mostly because of `AgentSubagentsTest` (2,607 lines, ~1,300 weighted). Moving it to a test-only PR
  right after L7 gives L7 ~2,360 and that PR ~1,300.
- **L8**'s production alone is ~3,200 and can't be reduced. See "Client layer split" below.
- **L10** fits into L9: together ~1,900.

### Files per layer

**L0.** `.agents/agents/*`, `.agents/skills/*`, the `.claude/agents` symlink, and the "Working Files" hunk of
`AGENTS.md` (`@@ -355,6 +482,18`). Excluded: `.agents/research`, `.agents/state.md`, `.agents/prompt.md`, `docs/`.

**L1.**
- `buildSrc/` → `build-logic/`, with the root `build.gradle.kts`, `settings.gradle.kts` and `gradle.properties`
  (KT-79514).
- `CheckInternalPackagesNotPublic.kt` and its test. Master's dumps already pass the check.
- Deleted `.schema-checksums` and `.schema-revision`; `PUBLISHING.md`; `.gitignore`.
- `README.md`: the scratch line.
- `AGENTS.md`: the `build-logic` lines of `@@ -57`, and the `checkInternalPackagesNotPublic` bullet (`@@ -158`).

**L2.**
- The moved sample files, with these exceptions:
  - `support/util.kt` comes in master form (final in L5);
  - `support/TerminalClientSupport.kt` comes in master form (final in L7);
  - `v2/V2SampleSupport.kt` comes in master form (import changes in L3).
- `samples/{auth,gemini,simple,v2}/README.md`, plus subsets of `samples/README.md` and `build.gradle.kts` (see
  "Hunk-level subsets").
- `README.md`: the table link, the "Samples" section, and the removed `AuthStatusApp.kt` sentence.

**L3.**
- `MaybeUndefined.kt` moves to `model` in master form.
- Its importers, in final form: the v2 model files, the import hunks of the two conversion files, the v2 model tests,
  `PromptReceiptTest`, the integration tests `V2ClientTest`/`V2ConversationAgent`/`V2TerminalTest`, the e2e
  `PromptTest`, TCK v2, and `V2SampleSupport`.
- `client/internal/ClientNesSessionImpl.kt` (final).
- Optional master-form moves of `ElicitationSessionStore` and its `ElicitationSessionMapTest`, and of
  `agent/RemoteClientSessionOperations`. Each adds one import line in `Client.kt`/`Agent.kt`.
- `AGENTS.md`: `@@ -41`, `@@ -203` ("File layout") and `@@ -246` ("Public versus internal documentation").

**L4.**
- `protocol/Protocol.kt`, `Protocol.extensions.kt`, `RpcMethodsOperations.kt`, `RpcMethodsOperations.extensions.kt`,
  `transport/Transport.kt`, `util/SequenceToPaginatedResponseAdapter.kt` and `client/ClientNegotiator.kt`.
- Tests: `protocol/ProtocolTestSupport.kt` (new, 76: `FrameTransport` and `test()`, which import only `transport.*`),
  `BatchProtocolTest`, `ReadLoopOrderingTest`, `StdioTransportFlowTest`, and the integration `ClientNegotiatorTest`.

**L5.**
- The `acp-model` subagent files, plus `MaybeUndefined.kt` (master-moved → final) and `JsonObjectSerializer.kt`.
- The subagent hunks of the conversions.
- Tests: `SubagentCapabilitiesSerializationTest`, `SubagentSessionUpdatesSerializationTest`,
  `SubagentStateSerializationTest`, `CapabilitiesConversionTest`, and the subagent part of
  `SessionUpdateConversionTest`.
- `samples/support/util.kt` (final), and the `AGENTS.md` serializer bullets (`@@ -186`).

**L6.** `client/internal/PendingPermissions.kt`, `client/v2/Client.kt` and `client/v2/ClientSession.kt`. Tests:
`client/v2/ClientSessionTest.kt` and `client/internal/SubagentPendingPermissionsTest.kt` (which imports only models).

**L7 (agent).**
- Production, all final:
  - `agent/Agent.kt`, `AgentSession.kt`, `AgentSubagents.kt`, `AgentSupport.kt`, `agent/internal/*`, and the FIXME
    comment in `agent/v2/Agent.kt`;
  - `common/SessionEvent.kt` and `common/ClientSessionOperations.kt`.
  - No agent or common file imports client API: the only `client` imports are `client.ClientInfo` and
    `client.v2.ClientInfo`, both on master.
- **Master** `client/ClientSessionHolder.kt` and `client/ClientSessionImpl.kt`, each with the added `common.notify`
  import. The rest of master's v1 client stays: `Client.kt` (with its L3 imports, and `import common.*`, which covers
  the extension), `ClientSession.kt`, `PendingPermissionCancellation.kt`, `ElicitationSessionStore` (master-moved).
- Callers: e2e `RecordingClientOperations`, TCK v1 `TckAgentSupport`, `samples/support/TerminalClientSupport.kt`
  (final), and the `notify` example in `README.md` (`@@ -181`, `@@ -215`).
- `acp.api`: the agent and common blocks. `AGENTS.md`: the "Shared state" and "v1 agent" paragraphs of `@@ -139`, and
  "Structuring long comments" (`@@ -274`, which cites the `AgentSubagents` KDoc).
- Tests, final form unless noted:
  - `agent/AgentTest.kt`, `agent/AgentSubagentsTest.kt`, `agent/TestTransport.kt` (its `onSend` is used only by
    `AgentSubagentsTest`), `agent/internal/ReplayWindowTest.kt`;
  - `client/ClientEarlySessionUpdatesTest.kt`, with helper `client/ScriptedAgentTransport.kt` (303 lines). The helper
    uses only `SessionEvent`, master's `Client(protocol, globalSessionUpdateHandler = …)` and master's
    `GlobalSessionUpdateHandler`. The test file has the same 17 tests as master; its bodies change only in helper
    calls and `@Suppress("DEPRECATION")`;
  - `ClientHangingSessionUpdateDeliveryTest`, `ClientSessionUpdateDeliveryTest`,
    `ClientSessionUpdateForUnconnectedSessionTest`, `ClientPermissionCancellationTest`;
  - the integration tests `SimpleAgentTest` (overrides, plus the moved test removed) and `FeaturesTest`;
  - **deleted**: master `acp/src/commonTest/.../client/ClientSessionHolderTest.kt` (155 lines). It overrides the old
    `notify`, and its final form is "absent".

**L8 (client).**
- Production, all final:
  - `client/Client.kt`, `BaseClientSession.kt`, `ClientSession.kt`, `ClientSubagentSession.kt`, `SubagentOperations.kt`,
    `ClientOperationsFactory.kt`, `GlobalSessionUpdateHandler.kt`;
  - `client/internal/{ClientSessionImpl,ClientSessionHolder,RootSessionHolder,SubagentSessionHolder,ClientSessionRegistry,BaseClientSessionRuntime,CallApp,ElicitationSessionStore}.kt`;
  - deleted: master `client/ClientSessionHolder.kt` (with the hybrid import) and `client/PendingPermissionCancellation.kt`;
    master `client/ClientSessionImpl.kt` is replaced by the final `client/internal/ClientSessionImpl.kt`.
- `acp.api`: the client blocks. `AGENTS.md`: `@@ -93` (it names `ClientSessionRegistry`), and the
  `PendingPermissions` and "v1 client" paragraphs of `@@ -139`.
- Tests:
  - `client/internal/ClientTestSupport.kt` (new helper; it uses `RootSessionHolder` and the final `ClientSessionImpl`
    constructor, so it can't go earlier);
  - `client/internal/ClientSessionHolderTest.kt` (new), `ClientSessionRegistryTest.kt`, `ClientSubagentSessionTest.kt`;
  - the integration `ClientUnknownSessionRequestTest` and its STDIO/WebSocket subclasses. This needs `9f0220d`: the
    test comments that waiting for an opening "would never return";
  - `client/internal/ElicitationSessionMapTest.kt` (final, `removeBySessions`).

**L9 (client wire tests, test-only).**
- `client/RootOpening.kt` (new helper; it uses only `ScriptedAgentTransport` and the master-shaped `Client` openings,
  so it could go earlier, but only these tests use it).
- `client/SubagentTreeOperations.kt` (it uses `ClientSessionContextElement` from `client.internal` and
  `SubagentOperations`, so it needs L8).
- `ClientSessionOpenedTest`, `ClientEarlySessionRequestsTest` and `ClientPromptTurnTest`, which use `TreeOperations` or
  `SubagentWorld`.
- `ClientSubagentCloseTest` and `ClientSubagentSessionsTest`.

**L10.** The integration `SubagentTestSupport.kt` (it uses `ClientSubagentSession`, `SubagentOperations` and
`baseClientSession`), `SubagentsTest.kt`, `StdioSubagentsTest.kt` and `WebSocketSubagentsTest.kt`.

**L11.**
- `samples/.../subagents/**` (main code, README, tests) and `logback-subagents.xml`.
- The rest of `samples/build.gradle.kts` and `samples/README.md`.
- `AGENTS.md`: the "Runnable examples … subagents …" line of `@@ -57`.

### Client layer split (point 3)

Without a split, L8 is ~3,200 production + 4,419 test lines, about 5,410 weighted. The proposal is to split by test
kind:

- **L8 keeps the unit tests of the new state machine:** registry, holders and `ClientSubagentSession`, all
  `commonTest`, plus the small integration test for `9f0220d`. That is 1,367 test lines, and L8 comes to ~3,885.
  These are the tests a reviewer reads alongside `ClientSessionRegistry` and the holders.
- **L9 (test-only) takes the wire-level tests that run on `ScriptedAgentTransport`.** That is 3,052 lines, ~1,525
  weighted, or ~1,900 if L10 joins it.
- No code is synthesized. Each L9 file is final, and its helpers either arrive in L9 (`RootOpening`,
  `SubagentTreeOperations`) or are already there (`ScriptedAgentTransport` in L7).
- **Alternative:** swap `ClientSubagentSessionTest` (454) for `ClientSessionOpenedTest` (581, which needs
  `RootOpening`, 127). That keeps the `Opened` behavior in the production PR, and L8 becomes ~4,010.

### Hunk-level subsets (point 4)

- **`AGENTS.md`:**
  - L0: `@@ -355`.
  - L1: the `build-logic` lines of `@@ -57`, and `@@ -158`.
  - L2: the "Each sample has its own package…" paragraph of `@@ -57`.
  - L3: `@@ -41`, `@@ -203`, `@@ -246`.
  - L4: the `RequestOutcome` bullet and "Read-loop ordering and hooks" of `@@ -139`.
  - L5: `@@ -186`.
  - L7: "Shared state" and "v1 agent" of `@@ -139`, and `@@ -274`.
  - L8: `@@ -93`, and the `PendingPermissions` bullet and "v1 client" of `@@ -139`.
  - L11: the "Runnable examples…" line of `@@ -57`.
  - Hunks `@@ -57` and `@@ -139` need line-level splits; the parts are separate paragraphs.
- **`README.md`:**
  - L1: the scratch hunk (`@@ -397`).
  - L2: the table (`@@ -33`), "Samples" (`@@ -286`) and the auth sentence (`@@ -343`).
  - L7: the `notify` example (`@@ -181`, `@@ -215`).
- **`acp.api`** (per class block, all separate hunks):
  - L4: `RequestOutcome` (`@@ -777`).
  - L7: `AgentSubagent*` (`@@ -86`), the `ClientSessionOperations` member and `DefaultImpls` (`@@ -576`, `@@ -587`),
    `ClientSessionOperationsKt` (`@@ -596`), `SessionEvent*` (`@@ -646`).
  - L8: `BaseClientSession` (`@@ -296`), the `ClientSession` supertype (`@@ -405`), the `ClientSessionImplKt`
    accessors (`@@ -440`), `ClientSubagentSession` (`@@ -448`), `SubagentOperations` (`@@ -474`).
  - In L7, `ClientSessionImplKt` stays as on master: the master file still holds `clientSession`.
- **`acp-model.api`:**
  - L3: the new `model/MaybeUndefined*` blocks (their own hunk, `@@ -3377,6 +3444,41`), and the removed
    `model/v2/MaybeUndefined*` blocks. The public signatures are the same in master and final form.
  - L5: everything else, including `ClientCapabilities` (`@@ -1079`, `@@ -1088`) and `IdleStopReason` (`@@ -2855`).
- **`samples/kotlin-acp-client-sample/build.gradle.kts`:** one hunk (`@@ -9,16 +9,85`), split by lines.
  - L2: `libs.logback.classic`, the `application`/`mainClass` change, `registerSampleTask`, and the five
    non-subagent registrations.
  - L11: the `testing { suites … }` block (only the subagents sample has tests) and the `runSubagents` registration with
    its `configure { systemProperty(…) }`.
- **`samples/README.md`** (new file), split by lines.
  - L2: everything except the subagents table row, the `[subagents]` link definition, the "v2, `auth/status` and
    subagent APIs are unstable" sentence, and step 5 of "Adding a sample" (which cites `SubagentsSampleTest`).
  - L11: those lines.
- **Code files split by hunk:**
  - L3/L5: `SessionUpdateConversions.kt` (`@@ -14` / rest), `ToolCallConversions.kt` (`@@ -8` / rest),
    `SessionUpdateConversionTest.kt` (import hunk / tests).
  - L2/L5: `samples/support/util.kt` (move / branches).
  - L2/L7: `samples/support/TerminalClientSupport.kt` (move / `SessionEvent`).

### Updated risks (point 5)

- **Final agent with master's v1 client in L7 is unverified.**
  - The integration tests `SimpleAgentTest`, `FeaturesTest` and the other unchanged v1 integration tests run the final
    `Agent` against master's `Client`.
  - Their test bodies are master's, but the agent's lifecycle changed: the load replay window closed from
    `onResponseQueued`, an idempotent `session/close`, `checkNotSubagent`, and the root-`notify` gating.
  - Run the full `check` on L7 first.
- **Coverage gaps for one layer.**
  - L7 deletes master's `ClientSessionHolderTest`; the new holder test arrives in L8.
  - L7 drops master's unknown-session test from `SimpleAgentTest`; `ClientUnknownSessionRequestTest` brings it back
    in L8. It can't go earlier: it needs `9f0220d` and would hang against master's client.
- **Behavior in L7.** Master's client never delivers `SessionEvent.Opened`. The KDoc of `ClientSessionOperations` and
  `SessionEvent`, the `README` example and `TerminalClientSupport` describe `Opened`. KDoc links to
  `client.BaseClientSession.subagents` and `client.ClientSubagentSession` stay unresolved until L8. No Dokka task
  exists, so this can't fail `check`.
- **`@Suppress("DEPRECATION")`** in `ClientEarlySessionUpdatesTest` and `FeaturesTest` comes before the deprecations,
  which land in L8. This is harmless.
- **`ClientPermissionCancellationTest` in L7** is backed by the predicate check above, not by a run.
- **Earlier layers run master's runtimes against new code:** the final `Protocol` (L4) and the final models (L5).
  Unverified, as before.
- **API dumps.** Each layer's dump subset should equal what `apiDump` produces. Run `apiDump`, then `apiCheck`/`check`
  in separate invocations per layer, and diff against the planned blocks. `checkInternalPackagesNotPublic` holds at
  every layer: L3 and L6 add only `internal` classes to `internal` packages, and L7 adds only `agent.internal`
  classes, all `internal`.
- **The two hybrid import lines** must disappear in L8, where the files are deleted or replaced by their final forms.
  Check that `git diff 8dc52e6 <L8 tip>` is empty under `acp/src/commonMain` once L8 is done.
- **Unused code for one layer:** `Protocol.sendRequest`, `newConnectionScope` and `onResponseQueued` (L4), and
  `SubagentPendingPermissions` (L6). `ReplayWindow` is used from L7, so it isn't affected.

---

*The rest of this report is the first analysis, at `31de2ec`. It is kept for history; the plan above supersedes it.*

**Sources checked:** this repository only. Branch `eugenethedev/subagents` @ `31de2ec`, merge base `ed806e0` (`master`).
The question is about this repository's file graph, so the upstream spec and Rust SDK (`check-specification`,
`check-rust-sdk`) were not needed. Read-only: `git diff -M --numstat`, `git show ed806e0:<path>`, `grep`, reading
the code. Gradle was not run.
**Confidence:** high for the couplings and the layer order, which come from imports and call sites I read. Medium for
"every layer passes `check`": compiling follows from the construction, but I could not run the tests (see Risks).

## Answer

Under the strict rules (final form, master form/pure move, or subset of final hunks), the stack has **12 layers**.
The draft's two middle splits are not possible:

- **No separate "v1 client foundations" layer.** The `Opened` marker, the registry and holder refactor, and the
  close-identity work exist only in the final, subagent-aware classes.
- **No separate "v1 agent subagents" layer ahead of "v1 client subagents".** The change from
  `ClientSessionOperations.notify(SessionUpdate, JsonElement?)` to `notify(SessionEvent)` is used both by the agent
  runtime and by every client-side caller. Each side's final code depends on the other's.

So the v1 agent runtime, the v1 client runtime and `SessionEvent` form **one production layer of about 5.0k lines**.
That size can't be reduced without writing code that never existed. Its tests can follow in test-only layers.

Everything else splits cleanly:

- build infra;
- samples restructure;
- moves;
- `Protocol` hooks;
- subagent models;
- a small v2 close/`PendingPermissions` layer;
- the tests;
- the integration test;
- the sample.

A relaxed variant (Option H) splits the runtime into an agent layer and a client layer. It needs three things the
strict rules don't allow:

- one added import line in each of two master files;
- removing three unused imports from the branch before slicing;
- temporarily dropping three tests.

## Layers (strict rules), in order

Sizes are from `git diff -M --numstat ed806e0 31de2ec`, regrouped by layer. Moved hunks are estimated, marked "~".
Weighted size = production + tests/2. Markdown, Gradle files and API dumps count as production.

| # | Layer | Production | Tests | Weighted | Test-heavy? |
|---|-------|-----------:|------:|---------:|-------------|
| L0 | Orchestration tooling | ~475 (markdown) | 0 | ~475 | no |
| L1 | Build infra | ~150 | 137 | ~220 | no |
| L2 | Samples restructure | ~355 | 0 | ~355 | no |
| L3 | `MaybeUndefined` move + pure moves into `internal` | ~100 | ~25 | ~115 | no |
| L4 | `Protocol` hooks and read-loop ordering, plus two small fixes | ~400 | 509 | ~650 | half |
| L5 | v1 subagent models, plus `session/close` model promotion | ~1,460 (incl. ~470 lines of `acp-model.api`) | 996 | ~1,960 | yes |
| L6 | v2 close/delete identity and `PendingPermissions` | ~240 | 580 | ~530 | yes |
| L7 | **v1 runtime: agent + client + `SessionEvent`** | **~5,020** | 857 (only the tests that must change) | **~5,450** | no |
| L8 | Agent subagent tests (test-only) | 0 | 3,052 | ~1,530 | entirely |
| L9 | Client tests (test-only) | 0 | 5,606 | ~2,800 | entirely |
| L10 | Cross-transport `SubagentsTest` (test-only) | 0 | 1,211 | ~605 | entirely |
| L11 | Subagents sample | ~2,035 | 574 | ~2,320 | partly |

After the planned ~20% test cleanup, the test-only layers shrink to about L8 ~1.2k, L9 ~2.25k and L10 ~0.5k. L5, L6
and L4 lose 100–200 weighted lines each.

Optional merges that stay under the target: L3 into L2 (~470), L6 into L5 (~2.5k), L10 into L8 (~2.1k).

### L0: orchestration tooling

- `.agents/agents/{programmer,researcher,reviewer}.md`
- `.agents/skills/{granular-work,orchestrator}/SKILL.md`
- `.claude/agents`, a symlink to `../.agents/agents`
- `AGENTS.md`: the "Working Files" section (`@@ -355,6 +482,18`)

`.agents/research/`, `.agents/state.md`, `.agents/prompt.md` and `docs/` are excluded, as decided. L0 is independent
and can go anywhere in the stack.

### L1: build infra

- `buildSrc/` → `build-logic/`, with these hunks:
  - `build.gradle.kts`: test dependencies;
  - `settings.gradle.kts`: `rootProject.name`;
  - `acp.multiplatform.gradle.kts`: the `checkInternalPackagesNotPublic` registration;
  - `acp.rust-agent-e2e.gradle.kts`: `tasks.check`.
- `build-logic/src/main/kotlin/CheckInternalPackagesNotPublic.kt` and its test, 137 lines. It can go in L1 instead of
  L3 because master's dumps already pass it:
  - Master has no class entry in an `internal` package. Its only `/internal/` mentions are supertypes,
    `kotlinx/serialization/internal/GeneratedSerializer` (`acp.api` lines 22 and 349 on master, and `acp-model.api`).
  - The task ignores supertypes: it reads only the entry name, in `isClassEntryInInternalPackage`.
- Root files:
  - `build.gradle.kts`: `base`, and `check` depending on `build-logic:check`;
  - `settings.gradle.kts`: `includeBuild("build-logic")`;
  - `gradle.properties`: the KT-79514 workaround.
- `acp-model/.schema-checksums` and `.schema-revision` deleted. Nothing in the repo or `.github` reads them.
- `PUBLISHING.md`, `.gitignore` (`/scratch/`), and the `README.md` scratch line (`@@ -397,6 +359,8`).
- `AGENTS.md`: the `build-logic` lines of hunk `@@ -57,15 +59,19`. That hunk also holds the samples paragraph, so it
  needs a line-level split.

### L2: samples restructure

- Every moved sample file lands in its **final** form, except four:
  - `auth/AuthStatusApp.kt`, `gemini/GeminiClientApp.kt`, `simple/*`, `v2/V2ClientExamples.kt`,
    `v2/V2NegotiationApp.kt`, `v2/V2SimpleAgentApp.kt`, `support/InMemoryTransportPair.kt` and
    `support/ProcessTransportUtils.kt`: their final diffs are only the package line, imports and one KDoc line.
  - `support/TerminalClientSupport.kt`: **master form, moved**. The final form needs `SessionEvent` (L7).
  - `support/util.kt`: **master form, moved**. The final form adds `when` branches for the new `SessionUpdate`
    subclasses (L5). The `when` is exhaustive with no `else`, so it has to change in L5.
  - `v2/V2SampleSupport.kt`: **master form, moved**. The `MaybeUndefined` import changes in L3. Swap L2 and L3 to land
    it final here.
- `samples/kotlin-acp-client-sample/build.gradle.kts`: everything except the `runSubagents` registration. This is a
  line-level subset of hunk `@@ -9,16 +9,85`. `libs.logback.classic` and `libs.versions.junit` already exist in
  master's `gradle/libs.versions.toml` (lines 37 and 12).
- `samples/{auth,gemini,simple,v2}/README.md` (final). `samples/README.md` as a line subset: no subagents row or link,
  no `SubagentsSampleTest` sentence, and no "subagent APIs" wording.
- `README.md`: the module-table link, the new "Samples" section, and the removed `AuthStatusApp.kt` sentence.
- `AGENTS.md`: the "Each sample has its own package…" paragraph. The rewritten first sentence lists "subagents", so it
  goes to L11.

### L3: `MaybeUndefined` move and pure moves into `internal`

- `model/v2/MaybeUndefined.kt` → `model/MaybeUndefined.kt` in **master form**: package line only, keeping
  `@UnstableApi`. Then the importers, all in final form:
  - `model/v2/{SessionUpdate,Terminal,ToolCall}.kt`;
  - the import hunks only of `v2/conversion/SessionUpdateConversions.kt` (`@@ -14`) and `ToolCallConversions.kt`
    (`@@ -8`);
  - the v2 model tests: `MessageUpsertTest`, `RequestPermissionRequestTest`, `SessionInfoUpdateTest`,
    `SessionNoticeAndCompactionTest`, `SessionUpdateTest`, `TerminalTest`, `ToolCallUpdateTest`, and the import hunk of
    `SessionUpdateConversionTest`, whose extra `SessionId` import is harmless;
  - `agent/v2/PromptReceiptTest.kt`, the integration tests `V2ClientTest`, `V2ConversationAgent` and `V2TerminalTest`;
  - `e2e/rust-agent/client-v2/.../PromptTest.kt`, `e2e/tck/agent-v2/.../TckAgentSupport.kt`, and the samples'
    `V2SampleSupport.kt`.
  - The `MaybeUndefined` class blocks in `acp-model.api`, about 30 lines out and 30 in. The public signatures match
    the final ones.
- `client/ClientNesSessionImpl.kt` → `client/internal/` (final form).
- Optional master-form moves: `client/ElicitationSessionStore.kt` and its `ElicitationSessionMapTest`, and
  `agent/RemoteClientSessionOperations.kt`. Each is `internal`.
- The importers need one import line each, all lines of the final import hunks: `Client.kt` for
  `ClientNesSessionImpl` and `ElicitationSessionStore`, and `Agent.kt` for `RemoteClientSessionOperations`. This is
  the "imports adjusted" case of rule (b).
- `AGENTS.md`: the `agent.internal`/`client.internal` paragraph (`@@ -41`), and the `checkInternalPackagesNotPublic`
  bullet (`@@ -158`) if the task isn't in L1.

What **can't** move here:

- **`client/ClientSessionImpl.kt`.** Master's file holds the public `CoroutineContext.clientSession`
  (`ed806e0:acp/.../client/ClientSessionImpl.kt:220`, facade `com/agentclientprotocol/client/ClientSessionImplKt` at
  master `acp.api:442`). A pure move would put a public facade into `client/internal`: that fails
  `checkInternalPackagesNotPublic` and breaks binary compatibility. The final code keeps the facade name with
  `@file:JvmName("ClientSessionImplKt")` in `client/BaseClientSession.kt:1`, a file that only exists in L7.
- **`client/ClientSessionHolder.kt` and `PendingPermissionCancellation.kt`.** They could move in master form, but it
  achieves nothing: the final `client/internal/ClientSessionHolder.kt` is a rewrite (git sees delete + add).
- **Agent's nested wrappers.** A pure move is possible in theory but not worth it:
  - `NesSessionWrapper.kt` final equals master's nested class.
  - `BaseSessionWrapper.kt` final is master's nested class plus `sessionWrapper(feature)`, which references the
    subagent-aware `SessionWrapper`. So L3 could take a master-form `BaseSessionWrapper.kt` (a declaration subset)
    together with an `Agent.kt` from which only those classes moved out.
  - That saves about 60 lines in L7, so I don't recommend it.

### L4: `Protocol` hooks and read-loop ordering

- `protocol/Protocol.kt`, `protocol/Protocol.extensions.kt` (new, internal `sendRequest`, unused until L7),
  `protocol/RpcMethodsOperations.kt` (`RequestOutcome` is no longer a data class, is `@UnstableApi` and gains
  `onResponseQueued`), `protocol/RpcMethodsOperations.extensions.kt` and the `transport/Transport.kt` KDoc. All final.
- `util/SequenceToPaginatedResponseAdapter.kt` (a `fetchAndUpdate` cleanup) and `client/ClientNegotiator.kt`, with its
  integration test `ClientNegotiatorTest` (+24). Both are independent fixes that could go anywhere after L1.
- Tests: `agent/TestTransport.kt` (`onSend`, final), `protocol/BatchProtocolTest.kt`,
  `protocol/ReadLoopOrderingTest.kt` and `transport/StdioTransportFlowTest.kt`. None of them imports runtime or
  subagent API.
- `acp.api`: the `RequestOutcome` block. `AGENTS.md`: the `RequestOutcome` bullet and "Read-loop ordering and hooks".
- Master code still compiles:
  - `UnstableApi` is `RequiresOptIn.Level.WARNING` (`acp-model/.../annotations/UnstableApi.kt:5`), so master's
    `RequestOutcome` users only get warnings.
  - No master code uses `RequestOutcome.copy` or destructures it. The `val (response) = testAgent.testInitialize(...)`
    calls in `AgentTest` destructure a `Pair` (`TestAgent.kt` `testRequest`).

### L5: v1 subagent models

- `acp-model` main, all final:
  - new: `SubagentState.kt`, `Subagents.kt`, `SubagentSessionUpdateSerializers.kt`, `JsonObjectSerializer.kt`;
  - changed: `SessionUpdate.kt`, `ToolCall.kt`, `Capabilities.kt`, `Requests.kt`, `Methods.kt`, `Types.kt`;
  - the subagent hunks of the three v2 conversion files.
- `MaybeUndefined.kt` goes from master-moved to final: the `@UnstableApi` removal, `T : Any`, and the use of
  `decodeLenientlyOrNull` from `JsonObjectSerializer.kt`.
- Model tests: `SubagentCapabilitiesSerializationTest`, `SubagentSessionUpdatesSerializationTest`,
  `SubagentStateSerializationTest`, `CapabilitiesConversionTest`, and the subagent tests of
  `SessionUpdateConversionTest`.
- The rest of `acp-model.api`, `samples/support/util.kt` in final form, and the `AGENTS.md` serializer-placement
  bullets (`@@ -186`).
- The `session/close` model promotion (`4a32688`: `Capabilities.kt`, `Methods.kt`, `Requests.kt`) fits here. The
  matching `acp` hunks (`Agent.kt` `@OptIn`, `AgentSession.close`, `ClientSession`, `ClientSessionImpl`) stay in L7:
  an `@UnstableApi` on a member that is still marked, or an unneeded opt-in, compiles.
- No master code outside `acp-model` has an exhaustive `when` over `SessionUpdate` or `ToolCallContent`, except
  `samples/.../util.kt` (handled above). Checked with `git grep` on `ed806e0`.

### L6: v2 close/delete identity and `PendingPermissions`

- `client/internal/PendingPermissions.kt` (final, new). It imports only `StateUpdate` and `IdleStopReason` from L5,
  so `SubagentPendingPermissions` lands as unused code for one layer.
- `client/v2/Client.kt` and `client/v2/ClientSession.kt` (final). `v2/ClientSession.kt:4` imports
  `client.internal.RootPendingPermissions`.
- Tests: `client/v2/ClientSessionTest.kt` (+238) and `client/internal/SubagentPendingPermissionsTest.kt` (338). The
  latter imports only models.
- The v1 client keeps master's `PendingPermissionCancellation` until L7. The names don't clash.

### L7: v1 runtime (agent + client + `SessionEvent`), one atomic production unit

- Every remaining file under `acp/src/commonMain` in final form:
  - the agent: `Agent.kt`, `AgentSession.kt`, `AgentSubagents.kt`, `AgentSupport.kt`, `agent/internal/*`, and the
    FIXME comment in `agent/v2/Agent.kt`;
  - the client: `Client.kt`, `BaseClientSession.kt`, `ClientSession.kt`, `ClientSubagentSession.kt`,
    `SubagentOperations.kt`, `ClientOperationsFactory.kt`, `GlobalSessionUpdateHandler.kt`, and `client/internal/*`
    except `PendingPermissions.kt` (already in L6);
  - `common/SessionEvent.kt` and `common/ClientSessionOperations.kt`;
  - deleted: master `client/ClientSessionHolder.kt` and `client/PendingPermissionCancellation.kt`.
- The rest of `acp.api`.
- Callers outside `acp`: `e2e/rust-agent/client-v1/.../RecordingClientOperations.kt`,
  `e2e/tck/agent-v1/.../TckAgentSupport.kt` (`import common.notify`), `samples/support/TerminalClientSupport.kt`
  (final), and the `notify` example in `README.md`.
- `AGENTS.md`: the dependency rules (`@@ -93`), the `PendingPermissions` bullet, "Shared state", "v1 agent",
  "v1 client", "File layout", and the KDoc rules sections. Some of these are generic but name runtime classes, and
  "Structuring long comments" cites the `AgentSubagents` KDoc.
- Tests that **must** be here because they implement or call the changed `notify` (857 lines), in final form:
  - `ClientEarlySessionUpdatesTest`, with its extracted helpers in `ScriptedAgentTransport.kt`;
  - `ClientHangingSessionUpdateDeliveryTest`, `ClientSessionUpdateDeliveryTest`,
    `ClientSessionUpdateForUnconnectedSessionTest` and `ClientPermissionCancellationTest`;
  - `AgentTest` (`import common.notify`), and the integration tests `SimpleAgentTest` and `FeaturesTest`;
  - deleted: master `acp/src/commonTest/.../client/ClientSessionHolderTest.kt`, which overrides the old `notify` and
    tests the deleted holder.
- New test files can wait. Since all production is final here, any later test-only layer compiles.

### L8 to L10: test-only layers

- **L8**:
  - `agent/AgentSubagentsTest.kt` (2,975). It imports no client runtime: `ClientInfo` is a data class, and the other
    imports are `agent.internal.*`, `common.*` and models.
  - `agent/internal/ReplayWindowTest.kt` (77).
- **L9**:
  - `client/ClientSessionOpenedTest.kt` (785), `client/internal/ClientSessionHolderTest.kt` (223, new);
  - `client/ClientEarlySessionRequestsTest.kt` (279), `client/ClientPromptTurnTest.kt` (193);
  - `client/internal/ClientSessionRegistryTest.kt` (855), `client/ClientSubagentSessionTest.kt` (730);
  - `client/ClientSubagentCloseTest.kt` (1,153), `client/ClientSubagentSessionsTest.kt` (1,192);
  - the helper `client/SubagentTreeOperations.kt` (196).
- **L10**: `SubagentsTest.kt` (876), `SubagentTestSupport.kt` (325), and the STDIO and WebSocket subclasses (5 + 5).

### L11: subagents sample

- `samples/.../subagents/**` (main, README and tests), and `logback-subagents.xml`.
- The `runSubagents` registration in `build.gradle.kts`.
- The subagents row, link and `SubagentsSampleTest` sentence of `samples/README.md`.
- The `AGENTS.md` line "Runnable examples for … subagents …".

## Couplings that force merging

1. **`notify(SessionEvent)` joins the agent and client runtimes** (L7 can't be split).
   - The final interface is `common/ClientSessionOperations.kt:60`, `public suspend fun notify(event: SessionEvent)`.
     The two-argument form is now an extension in the same file, so callers need
     `import com.agentclientprotocol.common.notify`.
   - Master call sites without that import break as soon as the interface changes:
     - `ed806e0:acp/.../agent/Agent.kt:134`, `clientOperations.notify(event.update, _meta)`, which imports only
       `ClientSessionOperations`, `Event` and `SessionCreationParameters`;
     - `ed806e0:acp/.../client/ClientSessionHolder.kt:133`, `operations.notify(update, meta)`;
     - `ed806e0:acp/.../client/ClientSessionImpl.kt:182`, `operations.notify(notification, _meta)`;
     - `ed806e0:acp/.../agent/RemoteClientSessionOperations.kt:19`, which overrides the old member.
     Master `Client.kt` imports `common.*`, so it alone would still compile.
   - The final replacements are all subagent-aware, so no final or subset form exists for one side alone:
     - agent: `Agent.kt` final imports `RootSessionWrapper` and `SubagentSessionWrapper` (lines 3–8) and keeps them in
       `SessionTable` (`Agent.kt:56-68`); the turn loop moved to `RootSessionWrapper`.
     - client: `ClientSessionImpl` final imports `client.ClientSubagentSession`, and the holder is rewritten (below).
2. **The `Opened` marker and subagents share the client's classes** (no "client foundations" layer).
   - `client/internal/ClientSessionHolder.kt:38-75`: one `QueuedItem` queue carries `Update`, `Announcement` and
     `Patch` (subagent `SubagentUpdate`s) and `Opened`.
   - `ClientSessionHolder.kt:96-97`: the holder owns a `Subagents` list of `ClientSubagentSession`.
   - `client/BaseClientSession.kt:27,75`: `sealed interface BaseClientSession` with
     `val subagents: List<ClientSubagentSession>`, and `ClientSession : BaseClientSession` (`acp.api` diff).
   - `client/internal/ClientSessionRegistry.kt:10,99-103,149-161`: `Entry.Subagent`, `SubagentSessionHolder.OpeningState`,
     and the tree queries in the one snapshot that also holds the root states. `Client.kt:51` builds the registry with
     `protocol.newConnectionScope("Subagent sessions")`.
   - The registry extraction (`13131ef`) and `Opened` (`e877e66`) existed without subagents only in intermediate
     commits that were rewritten later. Reconstructing them would be synthesized code.
3. **`RemoteClientSessionOperations` needs the agent subagent wrapper.** Final
   `agent/internal/RemoteClientSessionOperations.kt:192-210`, `SubagentClientOperations(…, subagent:
   SubagentSessionWrapper)`, and `needsSubagentsCapability` needs the L5 models. A declaration subset without
   `SubagentClientOperations` would compile, but it doesn't help, because of coupling 1 (`Agent.kt`).
4. **`common/ClientSessionOperations.kt:4`** imports `com.agentclientprotocol.client.clientSubagentSession` (defined at
   `client/BaseClientSession.kt:137`), and lines 9–10 import `currentCoroutineContext` and `ensureActive`. All three are
   **unused**: `grep` finds them only on their import lines, added in `2cbbd0a`. Under the strict rules this ties the
   final interface to the client subagent API. That's harmless in L7, but it blocks Option H unless the imports are
   removed first.
5. **`PendingPermissions.kt` needs the models**, `StateUpdate` and `IdleStopReason` (`PendingPermissions.kt:6-7`), so
   L6 comes after L5.
6. **Final `ElicitationSessionStore`** removed `removeBySession` in favor of `removeBySessions(Set)`, which only final
   `Client.kt` calls. So the store can move early only in master form.
7. **Samples:**
   - `support/util.kt` has an exhaustive `when` over `SessionUpdate`, so it must be final in L5.
   - `support/TerminalClientSupport.kt` implements `ClientSessionOperations`, so it must be final in L7.
   - `V2SampleSupport.kt` imports `MaybeUndefined`, so it follows L3.
   - The e2e modules are in `settings.gradle.kts`, so `check` compiles them: `RecordingClientOperations` and TCK v1 go
     in L7, `PromptTest` and TCK v2 in L3.

## Mixed files: subset feasibility

| File | Split | How |
|------|-------|-----|
| `AGENTS.md` | L0, L1, L2, L3, L4, L5, L7, L11 | Hunk subsets. Hunk `@@ -57,15 +59,19` (samples paragraph + `build-logic`) needs a line-level split. |
| `README.md` | L1 (scratch line), L2 (table link, Samples section, auth sentence), L7 (`notify` example) | Separate hunks. |
| `samples/README.md` (new) | L2 without subagents lines, L11 the rest | Line subset of a new doc. |
| `samples/.../build.gradle.kts` | L2 all but `runSubagents`, L11 the rest | Line subset inside one hunk. |
| `acp.api` | L4 the `RequestOutcome` block, L7 the rest | Per-class blocks. The dump is sorted, so each subset equals what `apiDump` would produce. |
| `acp-model.api` | L3 the `MaybeUndefined` blocks (v2 out, model in), L5 the rest (including the `ClientCapabilities` constructor change) | Per-class blocks. The public `MaybeUndefined` signatures are the same in master and final form. |
| `Agent.kt` | L3 master + one import (if `RemoteClientSessionOperations` moves), L7 final | No subset without the subagent wrappers (coupling 1). |
| `Client.kt` | L3 master + two imports, L7 final | No subset: the registry construction, opening paths and `closeSession` are written against the subagent-aware registry. |
| `ClientSessionRegistry.kt`, `ClientSessionHolder.kt`, `RootSessionHolder.kt`, `ClientSessionImpl.kt`, `BaseClientSession.kt`, `ClientSession.kt` | L7 only | Subagent code is inside the functions themselves, not in separable declarations. One small exception: the `ClientSession.kt` deprecation hunks (`1508fa4`, `4ebf34c`) could land early as a subset, because overriding a deprecated member is only a warning. That saves about 35 lines; I haven't checked it in detail. |
| `RemoteClientSessionOperations.kt` | L3 master-moved (optional), L7 final | Declaration subset without `SubagentClientOperations` compiles but isn't useful. |
| `common/ClientSessionOperations.kt` | L7 only | Would split only after the unused imports are removed (coupling 4). |
| `MaybeUndefined.kt` | L3 master-moved, L5 final | — |
| `SessionUpdateConversions.kt`, `ToolCallConversions.kt` | L3 import hunk, L5 the rest | Separate hunks. |
| `SessionUpdateConversionTest.kt` | L3 import hunk, L5 the tests | Separate hunks. |
| `samples/support/util.kt` | L2 master-moved, L5 final | — |
| `samples/support/TerminalClientSupport.kt` | L2 master-moved, L7 final | — |
| `ElicitationSessionStore.kt` + `ElicitationSessionMapTest.kt` | L3 master-moved (optional), L7 final | — |
| `build-logic/*` | L1 (or the check task in L3) | — |
| `agent/v2/Agent.kt` | L7 | Comment only: the FIXME names `agent/internal/RootSessionWrapper.kt`. |

## Test files that mix layers, and what regrouping would buy

- **Under the strict plan, regrouping tests changes nothing about feasibility.** All production is final from L7 on,
  so after L7 any test file can go in any layer. Before L7, every changed test file belongs to one layer whole
  (L1, L3, L4, L5, L6), apart from the `SessionUpdateConversionTest` hunk split. Regrouping only changes which PR a
  reviewer sees a test in.
  - `ClientEarlySessionRequestsTest` and `ClientPromptTurnTest` aren't named after subagents, but they use
    `TreeOperations`/`SubagentWorld` from `SubagentTreeOperations.kt`. To land "client core" tests in L7 and subagent
    tests in L9, either move their subagent tests into the `ClientSubagent*` files, or bring `SubagentTreeOperations.kt`
    into L7.
  - `ScriptedAgentTransport.kt` (with `RecordingOperations`) has to be in L7 for `ClientEarlySessionUpdatesTest`. It
    uses only `SessionEvent`.
- **Under Option H, regrouping removes all test subsets.** Before slicing, move these out of their current files into a
  file that lands with the client layer:
  - the new `ClientPermissionCancellationTest` test, "a request still waiting when the next turn starts is answered by a
    later cancel" (needs the v1 client's `clearCancellation`, `e1af69a`);
  - the rewritten unknown-session test in `SimpleAgentTest` (expects `-32002` at once, `9f0220d`).
  Master `ClientSessionHolderTest` must still be deleted in the agent layer.
- **Sizing levers.**
  - L7's tests can be anywhere from the 857 required lines (weighted ~5.45k) up to all v1 unit tests (~9.7k).
  - Putting L8 into L7 gives ~7.0k.
  - L9 alone is ~2.8k. It is the largest test-only layer and stays under 3k even before the cleanup.

## Option H: agent before client (needs the user to relax the rules)

- **Prerequisite on the source branch:** remove the three unused imports from `common/ClientSessionOperations.kt`
  (lines 4, 9, 10). This is a one-line-each production cleanup with no behavior change, and the tip stays identical to
  the cleaned branch.
- **H-agent layer:**
  - all agent files final, plus `SessionEvent.kt` and the cleaned `ClientSessionOperations.kt`;
  - master `client/ClientSessionHolder.kt` and `client/ClientSessionImpl.kt`, **each with
    `import com.agentclientprotocol.common.notify` added**. This is the hybrid: master body plus one final import line.
    It is not one of (a)–(c);
  - the agent and common blocks of `acp.api`;
  - the callers: e2e `RecordingClientOperations`, TCK v1, `TerminalClientSupport`, the `README` example;
  - tests: `AgentTest`, `AgentSubagentsTest` (optional), `ReplayWindowTest`, and final forms of the master tests that
    override `notify`;
  - deleted: master `ClientSessionHolderTest`.
  - Size: production ~1.75k; ~2.1k weighted without `AgentSubagentsTest`, ~3.6k with it.
- **H-client layer:**
  - every client file final, replacing the two hybrids;
  - the remaining `acp.api`, the client sections of `AGENTS.md`, and the regrouped tests.
  - Size: production ~3.35k; plus whatever client tests go with it.
- **Behavior in between:** the master client never delivers `SessionEvent.Opened`. Code that implements the new
  interface only gets `Update`s, which is consistent but undocumented for one layer.

## Risks

- **Tests not run.** I didn't run Gradle, so no layer is verified to pass `check`. The weakest points:
  - L4: master runtimes run against the final `Protocol`, whose behavior changed. Graceful-cancel ownership,
    `IncomingRequest` cancellable until its reply completes, a debug log for unknown cancels, and outgoing requests
    cancelled before close.
  - L5: master runtimes run against the final models; the `SessionUpdate` serializer was refactored.
  - Option H: the master v1 client runs against the new interface.
- **`apiCheck` per layer.** The dump subsets above should equal what `apiDump` produces for each layer. A programmer
  should still run `apiDump` per layer and diff the result against the planned subset (separate Gradle invocations,
  as `AGENTS.md` asks). `checkInternalPackagesNotPublic` passes at every layer: L3 and L6 add only `internal`
  classes to `internal` packages.
- **KDoc links to later layers.** No Dokka task is configured (`grep -i dokka` over the build files finds nothing),
  so an unresolved `[link]` can't fail `check`. Prose that runs ahead of its layer:
  - L4: the `AGENTS.md` read-loop section mentions the client's `session/update` sorting and subagent collections.
  - L6: the `SubagentPendingPermissions` KDoc describes unused code.
  - Option H only: `SessionEvent.kt:33` links to `client.BaseClientSession.subagents` and
    `ClientSessionOperations.kt:49` to `client.ClientSubagentSession`.
  - Final `MaybeUndefined` prose names v1 subagent updates, which is why L3 uses the master form.
- **Unused code for one layer.** `Protocol.sendRequest`, `Protocol.newConnectionScope`, `onResponseQueued` (L4), and
  `SubagentPendingPermissions` (L6). This compiles, but reviewers may ask.
- **Line-level subsets.** Four files are split inside one hunk: `AGENTS.md`, `samples/build.gradle.kts`,
  `samples/README.md`, and Option H's `ClientSessionOperations.kt` without the cleanup. You explicitly allowed this
  for docs and build files.
- **L7 is over the size target.** About 5.0k lines of production can't be reduced without synthesized code, and
  reviewers will see subagent production code whose tests arrive in L8–L10.

## Open questions

- Is Option H's hybrid (two import lines in master files, plus removing three unused imports on the branch first)
  acceptable? If not, L7 stays one ~5k-line production PR.
- How many tests should go with L7: only the required 857 lines, or the agent subagent tests (L8) too?
- Should the optional L3 moves (`RemoteClientSessionOperations` and `ElicitationSessionStore`, master form) be done?
  They only make the rename show up separately from the edit.
