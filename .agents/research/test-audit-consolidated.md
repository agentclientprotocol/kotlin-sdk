# Test audit: consolidated change list

Branch `eugenethedev/subagents` at `31de2ec`, merge base `ed806e0`. This pass reconciles five audit reports in
`.agents/research/`. They are called by short names below:

- **agent**: `test-audit-agent.md`
- **client-unit**: `test-audit-client-unit.md`
- **client-subagents**: `test-audit-client-subagents.md`
- **client-foundations**: `test-audit-client-foundations.md`
- **mpi**: `test-audit-model-protocol-integration.md`

I reasoned from the code and git history only. No Gradle task ran. Line numbers are at `31de2ec`. Test ids follow the
reports:

- `S<line>` is a test in `ClientSubagentSessionsTest`, `C<line>` a test in `ClientSubagentCloseTest`.
- CSST is `ClientSubagentSessionTest`, CSRT `ClientSessionRegistryTest`, SPPT `SubagentPendingPermissionsTest` and
  CSHT `ClientSessionHolderTest`.
- `IT` is `acp-integration-test/.../SubagentsTest.kt`, and `Opened` is `ClientSessionOpenedTest`.

## 1. Conflicts found and their resolution

There are six conflicts that would have dropped coverage: four circular covers, one circular cover inside a single
report, and one latent conflict with an optional item. Each entry says which verdict changes.

### K1. `S451` and CSST 510-528 cite each other (the known one)

- client-unit removes CSST `cancel answers the pending permission requests and later ones reach the app while the
  subagent runs` (510-528) and names `S451` as cover.
- client-subagents removes `S451` `a permission request that arrives after the client cancels a running subagent
  reaches the app` (450-465) and names that CSST test as cover.

They are not the same test. Both come from `2beda46` (`git show 2beda46`):

- The CSST test is an older test that this commit rewrote. It goes through `holder.answerPermissionRequest`.
- `S451` was added new as the end-to-end regression test. It goes through the real `Client` request handler.

Both fail for the same reason: a request that arrives after `cancel()` is answered `cancelled` while the subagent
runs. `S451` is cheaper (16 lines against 20) and covers the wiring as well. The CSST test's other point, the pending
request answered `cancelled`, stays covered elsewhere:

- IT `cancel with a grant reaches the child and answers its pending permission request cancelled`;
- the merged SPPT client-cancel matrix;
- CSST `cancel answers the pending permission requests even if sending session cancel fails` (530-543).

**Resolution.** Keep `S451`: client-subagents R4 changes from REMOVE to KEEP. client-unit's removal of CSST 510-528
stands.

### K2. CSST 604-619, `S320` and IT 136-173 form a three-way circle

- client-unit removes CSST `the root's subagents are the holder's list in announcement order and an earlier read stays
  unchanged` and names `S320`.
- client-subagents removes `S320` `subagents grow in announcement order and an earlier read stays unchanged` and names
  that CSST test, `S184`, `S132` and IT `an announced child is in the parent's subagents inside the notify ...`.
- mpi removes that IT test (R3) and names `S184` and `S320`.

All three would go. Read against the code:

- `S320` asserts the per-notify snapshots growing (`[a]`, `[a, b]`, `[a, b, c]`), the final order and that an earlier
  read stays unchanged. It does this through the public `ClientSession.subagents` over the wire.
- The CSST test asserts only the last two, on the holder.
- The IT test asserts neither that an earlier read is unchanged nor more than two announcements.

**Resolution.** Keep `S320`: client-subagents R3 changes from REMOVE to KEEP. client-unit's CSST removal and mpi R3
stand.

### K3. `C240` and CSRT 303-336 cite each other

- client-unit removes CSRT `removing a tree frees its ids and fails its unopened subagents and starts no opening
  afterwards` and names `C240` among others. It cites `C240` for "a setup that returns after the removal starts no
  opening, and the list stays sealed".
- client-subagents removes `C240` `a grandchild whose setup runs while close runs gets no opening and leaves its id
  free` and names `C153` `inFactory` and that registry test. It cites the registry test for "every holder's list is
  sealed, child level included".

`C153` `inFactory` covers the seal and the dropped late setup only at the root level. The seal below the root, on a
child's own list, is asserted only by these two tests. The registry test also covers:

- the "Session X closed" failure at two levels;
- an idempotent removal;
- no opening once the removal is done;
- nothing registering under the removed root;
- the seal at every level, in one deterministic `runTest`.

`C240` takes the same path as `C153` `inFactory`, one level down.

**Resolution.** Keep the CSRT test: client-unit's REMOVE of CSRT 303-336 changes to KEEP. client-subagents R1, the
removal of `C240`, stands.

### K4. CSST `canCancel` null cases and IT 459-499 cite each other

- client-unit merges CSST `canCancel follows the cancel control of the latest capabilities` (403-424) with
  `capabilities are replaced as a whole ...` (426-439). The merge drops the `{"cancel":null}` and
  `MaybeUndefined.Null` cases and names IT `revoking the grant disables cancel for null capabilities and for a null
  cancel control` as their cover.
- mpi removes that IT test (R2) and names those CSST cases.

**Resolution.** The client-unit MERGE stays, but its merged sequence keeps both null cases as two more steps (about
4 lines). mpi R2 stands, since the agent side stays covered by agent M7's revocation cases.

### K5. Circular covers inside client-subagents, between M1 and M2

- M1 folds `C278` into `C87`. It drops `C278`'s held, cancelled and rethrown `Opened` notify and names `C153`
  `inNotify` as cover.
- M2 changes `C153` `inNotify` to swallow its cancellation. It says the rethrow path "stays covered by C432, C499 and
  C278/M1's held notify". M1 removes that held notify.

`C432` (431-464) has exactly that shape: an `Opened` notify that is cancelled, held in `NonCancellable` until it is
released, then rethrown (lines 447-451).

**Resolution.** M1 and M2 both stand. The rethrow cover is the M3 merged test (`C432` and `C499`), which must keep
`C432`'s catch-hold-rethrow block. M2 still needs the run that client-subagents asked for (see section 5).

### K6. A latent conflict with an optional client-foundations removal

client-unit removes CSRT `a failed opening call fails its root and the end of the last call fails the unclaimed
ones` (257-280). One of its named covers is the master test `ClientEarlySessionUpdatesTest` `failed load releases the
session id` (193-225). client-foundations lists that master test as an optional, uncounted removal.

**Resolution.** The optional removal is not in the change list. If the user takes it anyway, Opened's error test must
first assert that the queued updates go to the unconnected handler and that a retry claims the id (see section 5).

### Overlaps merged into one proposal (no coverage at risk)

- **`C756` takes two merges.** client-unit folds CSRT `only an answered root is marked closing and a second close
  keeps the mark` (146-165) into `C756`: after the failed close, a newly announced child's permission request is
  answered `cancelled`. client-subagents M9 folds `C783`, the retry after the failed close, into the same test. Both
  additions go into `C756`, in this order: the late announcement, then the retry. See S5-M9.
- **One scripted-client harness.** client-subagents H1 and client-foundations S1 are the same proposal. They become one
  `withScriptedClient(globalSessionUpdateHandler/onUnconnected, options = ProtocolOptions(), onDefault = true, block)`
  with an `unconnected` recorder, in `ScriptedAgentTransport.kt`. It is used by S, C, Opened, `ClientEarlySessionRequestsTest`
  and `ClientEarlySessionUpdatesTest`, and optionally by `ClientPromptTurnTest` with `onDefault = false`. Each report
  counted a helper of its own, so the combined saving is about 95 lines, not 36 + 37.
- **One `Opening` table.** client-subagents H3 and client-foundations S2 are the same proposal. They become one
  `RootOpening` with `open(client, id, parameters, operationsFor)`, `answer(...)`, the flags `replayRequested`,
  `answeredId` and `factory`, and the lists `allOpenings`, `knownIdOpenings` and `factoryOpenings`. Add
  client-foundations' `openWithFactory`. client-subagents made H3 conditional on the other owners agreeing, and
  client-foundations proposes the same change, so that condition is met. The saving is about 100 lines.
- **Where the wire helpers go.** client-subagents H2 would put `text`, `permissionRequest`, `decode` and
  `loadResponse` into a subagent support file and have `ClientEarlySessionRequestsTest` use them. That file has no
  subagents. Put these four root-only helpers in `ScriptedAgentTransport.kt`, and put only `announce`, `cancelGrant`,
  `openLive`, `awaitUnconnected`, `cancelledSessionId` and `assertReloadRegisters` in `SubagentTreeOperations.kt`. The
  saving doesn't change, and nothing new depends on the subagent API.
- **Shared helpers in different source sets.** client-unit's shared `commonTest` helpers and client-subagents'
  `PlainOperations` to `RecordingOperations` change (H4) are in different source sets and don't overlap.

### Verdicts that differ on one test, with coverage intact

| Test | Report A | Report B | Outcome |
|---|---|---|---|
| CSRT `a subagent registered after the close started ...` (124-143) | client-unit: REMOVE (cover `C334`/`C87`, M1) | client-subagents: "keep both sides" | REMOVE. client-subagents' reason is that only the wire test proves the call order, and M1 keeps the wire test. |
| CSRT `a subagent whose opening finished counts as opened and closed after the removal` (515-527) | client-unit: REMOVE (cover `C113`) | client-subagents: "keep both sides" | REMOVE. `C113` stays. |
| CSRT `removing a tree ...` (303-336) | client-unit: REMOVE | client-subagents: keep both, and R1 relies on it | KEEP (K3). |
| CSST 510-528 | client-unit: REMOVE | client-subagents: "its owner must keep it" | REMOVE (K1). `S451` stays. |
| IT `an announced child is in the parent's subagents ...` (136) | mpi: REMOVE | client-subagents: keep only as a smoke test | REMOVE. `S184` and `S320` stay. |
| IT `a child whose setup fails on the client ...` (840) | mpi: REMOVE | client-subagents: "could stay as the cross-module smoke test" | REMOVE. `S693` keeps the missing-interface case. |
| IT `a cancel that arrives while the child's factory runs ...` (502) and `a feed that ends while running ...` (539) | mpi: REMOVE | agent: "they still add a check of the client-side state" | REMOVE. I read the client-side checks. 502 checks `canCancel` true right after the announcement, which CSST `canCancel` and `S184` cover. 539 checks `state == Unknown` on the client, which CSST `an unknown state does not revoke the grant` and `a live state keeps omitted ...` cover. |
| CSHT `the marker goes only into an open queue` (190-197) | client-unit: MERGE | client-foundations: "keep both" | MERGE. The merged test still asserts `queueOpened` returns false. |
| `ClientEarlySessionUpdatesTest` `failed load releases the session id` | client-foundations: optional REMOVE | client-unit: names it as cover | Not removed (K6). |

## 2. Regression tests from `fix:` commits

I listed every test that each `fix:` commit added, rewrote or renamed (`git show <c>`), and followed renames to
`HEAD`. These commits changed no tests: `b45798c`, `d9b84c9` and the `chore:` commits that the grep matches. `df5319e`
is a `test:` commit that the grep catches through "fix model comment nits". It is not a fix, and mpi keeps its
conversion tests.

The other commits' changes to existing tests were mechanical: renames, `removeSessionTree` to `removeTree`, and
`isOpen` to `closeTarget`. This holds for `7e3b69d`, `799b2b6`, `0fde14d` and `ca58895` in CSST and CSRT.

| Fix | Tests (name at `HEAD`) | Outcome after reconciliation |
|---|---|---|
| `8763c7f` | `the v1 client subagents capability does not convert to v2`, `absent ... converts to v2`, `v2 ... convert to v1 without subagents` | The first is kept and absorbs the second as its control case (M-M12). The third goes: the equality at 255-263 (`V1ClientCapabilities(...) == v2.toV1()`) already fixes `subagents = null` (M-R5). Confirmed by reading. |
| `7e3b69d` | `C588`, `C628`, `C682`, `C715`; `ReadLoopOrderingTest.aCancelledCallWhoseGracefulWaitEnds...`; `ElicitationSessionMapTest.removeBySessions ...` | All kept. `C628` loses its optional `inFactory` part (H8); its detach and settle checks stay. |
| `799b2b6` | `C914` | Kept, and it covers `C892` (R2). |
| `deed1e4` | agent 2104, 2119, and the two `sends waiting for the load to be answered fail ...` | 2104 becomes a case of agent M13. The others are kept. |
| `cee1b06` | agent 2085 | A case of agent M13, which fails for its own reason. |
| `2beda46` | CSST 510; SPPT `after cancel by the client later requests reach the app whatever the state`, `a request that arrives after a cancel by the client is answered by the next one`, `a state that is not live does not answer the pending requests`; `S451` | `S451` is kept (K1) and covers CSST 510. The two SPPT cancel tests go into client-unit's SPPT client-cancel loop, which fails for both reasons. The SPPT "not live" test is covered by SPPT 176-195, merged with 197-210, whose "before the answer" checks (186-187) must stay in the merged test. |
| `d33808b` | `ClientPromptTurnTest` test 3, `S1012` | Both kept. Moving test 3 is a split-only question (section 4). |
| `a136aed` | `ClientNegotiatorTest.a cancelled negotiation ...`; CSRT `only a session whose opening succeeded counts as completed` (553-566); `ClientPromptTurnTest` tests 1 and 2 | The CSRT test goes into CSRT 167-206 and fails for the same reason. The rest are kept. |
| `0fde14d` | CSRT 354-390, 392-453, 455-513 | All kept. |
| `9f0220d` | `ClientEarlySessionRequestsTest` tests 1, 2 and 5; `SimpleAgentTest` unknown-session test; `S847` | Test 5 goes into test 1 (client-foundations M9) and keeps the no-opening case. The rest are kept. |
| `4ae65f2` | the ten v2 `ClientSessionTest` close and delete tests | client-foundations M3 (three into one) and M8 (two into one) keep every assertion. The rest are kept. |
| `0da96b6` | agent `a close of a child id is rejected with invalid params` (1400-1409), `a close of an unknown or closed id answers an empty result` | The first goes into agent M9. agent marked M9 plausible; it is now confirmed by reading, because `acpFail` throws `AcpExpectedError`, which maps to `INVALID_PARAMS` (`Exceptions.kt:77`). The second is kept. |
| `a015588` | `C802`, `C820` | One parameterised test (M10). |
| `ca58895` | `C783`, `C835`, `C844`, `C874`, `C892`; CSHT `only an answered holder can be marked closing ...`, now CSRT 146 | `C783` goes into `C756` (M9) and `C835` into `C844` (M11). `C874` is kept. `C892` is covered by `C914`. CSRT 146 goes into `C756` too (section 1). It drops the unanswered-root guard, which the public API can't reach (see section 5). |
| `29e3516` | agent `a session opened with a subagent's id fails ...`, `a re-open while the old root's close runs ...` | Kept. |
| `9395c5d` | four SPPT held-idle tests; `C432`, `C467`, `C499`; `S382`; `ReadLoopOrderingTest.requestHandlerRunsUntilItSuspends...` | Two SPPT tests are merged and fail for both reasons; the other two are kept. `C432` and `C499` become variants (M3), and `C467` is kept as M4's target. `S382` goes into `S344` (M6). The read-loop test is kept. |
| `537da3e` | Opened `a factory that throws a cancellation fails the opening`; `C334`, `C360`, `C390`; `S468`, `S502`, `S980` | `C334` goes into M1, `C360` into `S468` (M7) and `C390` into `C153` (M2, which needs a run). `S980` goes into `S946` (M8). The rest are kept. |
| `b8c0171` | CSRT `the subagents of a failed root leave the session map when the root is reaped` and `... when a new opening replaces the root`, now CSRT 568-592 and 594-615 (renamed in `12682c5`); CSRT 694-749; agent `an id whose subagent's root is being cleaned up ...`; Opened `a notify that throws a cancellation for a history update ...`; `C334` and `C432` | client-unit removes CSRT 568-592 without noting that it descends from a regression test. Its covers survive: CSRT 594-615 (the sibling regression test, kept) and `S624`. The Opened test becomes the history × cancellation case of client-foundations M1. The rest are kept or merged as above. |
| `4251026` | the six agent re-open tests | `an announce on a replaced root fails ...` becomes a case of agent M5. The others are kept. |
| `69c74ee` | the six Opened tests | M5 merges two and M1 merges two; each case fails for the same reason. `times out` and `caller cancelled while an update queued after the marker ...` are kept. |
| `66f5cd9` | the agent tests listed in the agent report; the two `BatchProtocolTest` `responseQueued` tests | Agent: kept, or cases of M1, M2a, M4 and M7. Batch: kept. |
| `e1af69a` | `ClientPermissionCancellationTest` 153-179 and 181-210; v2 `ClientSessionTest` 108-133 | Not regression tests. Confirmed: master's `startTurn` already had the predicate `current === CLOSED \|\| !current.isCompleted` (`git show ed806e0:.../PendingPermissionCancellation.kt`), and `e1af69a` only renamed it. client-foundations' M4 and R1 stand. |

After the K1 and K3 changes, every regression test survives as it is, inside a merge that fails for the same reason,
or covered by a named surviving test.

## 3. Consolidated change list by slice

The savings are the reports' estimates, adjusted for the conflicts above. Line ranges are at `31de2ec`.

### S1. `acp-model` and protocol tests (about 225 lines)

Files:

- `acp-model/src/commonTest/.../model/SubagentSessionUpdatesSerializationTest.kt`, `SubagentStateSerializationTest.kt`
  and `SubagentCapabilitiesSerializationTest.kt`;
- `acp-model/src/commonTest/.../model/v2/CapabilitiesConversionTest.kt`;
- `acp/src/jvmTest/.../protocol/ReadLoopOrderingTest.kt` and `BatchProtocolTest.kt`.

| Id | Tests (lines) | Verdict | Saved |
|---|---|---|---|
| M-R1 | `each subagent update patch field round trips alone` (90-105), `each session message patch field round trips alone` (300-316) | REMOVE (plausible, section 5) | 33 |
| M-R2 | `stop reason fields are not shared with the unrecognized state fields` (253-261) | REMOVE | 9 |
| M-R3 | `real unknown state differs from an unrecognized state` (59-66) | REMOVE | 8 |
| M-R4 | `subagent update encodes only the defined patch fields` (521-528) | REMOVE | 8 |
| M-R5 | `v2 client capabilities convert to v1 without subagents` (310-313) | REMOVE | 5 |
| M-M1 | 212-224, 226-240 and 251-257 into 201-210 (nested `state` table) | MERGE | 29 |
| M-M2 | 115-127 and 129-138 (`capabilities` `{}` and `{"cancel":null}`) | MERGE | 14 |
| M-M3 | capabilities 128-139 into 74-79 | MERGE | 10 |
| M-M4 | 242-249 into 140-162 | MERGE | 8 |
| M-M5 | `SessionMessage` 341-350 into 330-339, and the `content:null` half of 318-328 dropped | MERGE | 10 |
| M-M6 | state 132-138 into 140-147 | MERGE | 6 |
| M-M7 | state 186-192 into 194-204 | MERGE | 6 |
| M-M8 | state 106-111 and 113-118 | MERGE | 5 |
| M-M9 | updates 172-177 and 179-192 | MERGE | 5 |
| M-M10 | capabilities 26-31 and 50-55 | MERGE | 5 |
| M-M11 | capabilities 67-72 and 109-114 | MERGE | 4 |
| M-M12 | conversion 305-308 into the `8763c7f` regression test 288-303, as its control case | MERGE | 4 |
| P-M1 | `ReadLoopOrderingTest` 238-254, 256-269 and 271-288 (typed overloads) | MERGE | 15 |
| P-M2 | `ReadLoopOrderingTest` 140-151 and 211-222 | MERGE | 6 |
| P-S1 | `FrameTransport` and `test()` (`ReadLoopOrderingTest` 33-54 and 84-99) shared with `BatchProtocolTest` 38-87 in a new `ProtocolTestSupport.kt` | SIMPLIFY | 35 |

Everything else in these files is kept, including all the regression tests (mpi KEEP).

### S2. `acp-integration-test` and samples tests (about 465 lines)

| Id | Tests (lines) | Verdict | Saved |
|---|---|---|---|
| R1 | IT `a feed that ends while running reports unknown ...` (538-597) | REMOVE | 62 |
| R2 | IT `revoking the grant disables cancel ...` (458-499) | REMOVE, which needs S4's null cases (K4) | 42 |
| R3 | IT `an announced child is in the parent's subagents ...` (135-173) | REMOVE (K2: `S320` stays) | 39 |
| R4 | IT `session resume makes children announced after the response live ...` (724-762) | REMOVE | 39 |
| R5 | IT `a child whose setup fails on the client ...` (839-875) | REMOVE | 39 |
| R6 | IT `a cancel that arrives while the child's factory runs ...` (501-534) | REMOVE | 34 |
| R7 | IT `cancel without a grant throws locally ...` (426-456) | REMOVE | 31 |
| R8 | IT `without the subagents capability ...` (105-133) | REMOVE, which needs S3 M6b to keep `assertNull(f.rootContext.subagents)` | 28 |
| R9 | IT `session load with an operations factory delivers the same sequence` (710-722) | REMOVE | 13 |
| I-M1 | IT 290-338 into 215-286 (a grandchild in the live-child test; the relayed case dropped) | MERGE | 40 |
| I-S1 | an IT `openRoot` fixture for the kept tests | SIMPLIFY | 15 |
| I-S2 | IT close test 766-835: drop the reload half (777-786, 822-834) and the assertions at 818-820 | SIMPLIFY | 25 |
| I-S3 | `SubagentTestSupport.kt` helpers that only the removed tests used | SIMPLIFY | 12 |
| N1 | the single-line KDoc at `ClientNegotiatorTest.kt:155` | SIMPLIFY (an `AGENTS.md` rule) | 1 |
| X-R1 | `SubagentsSampleTest` 115-121 | REMOVE | 7 |
| X-M1 | `SubagentsSampleTest` 205-217 into 219-232 | MERGE | 12 |
| X-M2 | `SubagentsSampleTest` 160-172 and 318-328 | MERGE | 8 |
| X-S1 | `SubagentsSampleTest` `eachRun` (83-93): compute 4 runs once | SIMPLIFY (time only, section 5) | 0 |
| X-S2 | `DelegatedWorkTest` 23-67: one table for the four synchronous mappings | SIMPLIFY | 18 |

### S3. Agent tests: `AgentSubagentsTest`, `AgentTest`, `TestTransport`, `ReplayWindowTest` (about 515 lines; 438 if `ReplayWindowTest` stays)

The line numbers are in `AgentSubagentsTest.kt`.

| Id | Tests (lines) | Verdict | Saved |
|---|---|---|---|
| R1 | `ReplayWindowTest.kt`, the whole file (1-77) | REMOVE (a user decision, section 5) | 77 |
| R2 | 975-982, 984-991, and the helper `announceEndlessChild` (2888-2900) | REMOVE | 32 |
| R3 | 954-973 | REMOVE | 21 |
| M1 | 1968-2016 and 2018-2051 (failed load; the `66f5cd9` case kept) | MERGE | 30 |
| M2a | 667-697 and 743-764 | MERGE | 18 |
| M2b | 644-653 and 655-665 | MERGE | 8 |
| M3 | 1168-1203 and 1205-1242 | MERGE | 22 |
| M4 | 1283-1309 and 1311-1339 | MERGE | 22 |
| M5 | 1647-1676 and 2464-2495 | MERGE | 22 |
| M6 | 888-950 and 346-349 (M6a, M6b and M6c). M6b must keep `assertNull(f.rootContext.subagents)` for S2 R8. | MERGE | 22 |
| M7 | 1016-1027, 1029-1051 and 1108-1122. Keep the never-granted case, `capabilities: null` and capabilities without `cancel` (S2 R2 and R7). | MERGE | 20 |
| M8 | 1761-1784 into 1878-1914 | MERGE | 20 |
| M9 | 1383-1398, 1400-1409 and 1425-1434 (`INVALID_PARAMS` confirmed) | MERGE | 19 |
| M10 | 1438-1457 and 1459-1485. Keep the `none`, `fails = true` case (R3 and S2 R1). | MERGE | 15 |
| M11 | 629-642 into 603-627 | MERGE | 12 |
| M12 | 388-400 into 436-457 | MERGE | 11 |
| M13 | 2085-2102 and 2104-2117 (one case per regression) | MERGE | 8 |
| M14 | 862-870 into 872-884. Assert the grandchild's notification on the child's stream (S2 I-M1). | MERGE | 8 |
| M15 | 536-544 into 546-558 | MERGE | 7 |
| S1 | one `announce(...)` helper, replacing `announceChild` (2877), `announceGranted` (2690), `announceReplayedChild` (2766) and the inline blocks | SIMPLIFY | 45 |
| S2 | a held-factory helper (1125, M3, 1246, M4, part of 1647 and 2464). Apply it after M3 and M4. | SIMPLIFY | 25 |
| S3 | fold `announceActive` and `announceActiveGranted` (2593-2628); reuse `endlessEvents` (2634-2642, 2677-2683) | SIMPLIFY | 22 |
| S4 | an `assertSentBeforeResponse` helper (11 sites) | SIMPLIFY | 15 |
| S5 | `Fixture.load` with a `RequestId`, and `Fixture.fireWithoutReply` (2192-2203, 2429-2433, 2552-2559) | SIMPLIFY | 12 |

`AgentTest` `a turn cancelled twice ...` and the `TestTransport` `onSend` hook are kept.

### S4. Client `commonTest` (about 645 lines)

Files: CSST, CSRT, SPPT and CSHT (the CSHT changes are only the tests that the branch added).

| Id | Tests (lines) | Verdict | Saved |
|---|---|---|---|
| CSRT | `a subagent registered before the answer gets its marker ...` (96-122) and `consumeUntilOpened` (817-825) | REMOVE | 41 |
| CSRT | `a failed root's tree leaves the session map with it ...` (568-592), descended from a `b8c0171` regression; covered by 594-615 and `S624` | REMOVE | 26 |
| CSRT | `a failed opening call fails its root and the end of the last call fails the unclaimed ones` (257-280) | REMOVE (K6) | 25 |
| CSRT | `an announcement whose id another holder owns ...` (529-551) | REMOVE | 24 |
| CSRT | `a subagent registered after the close started ...` (124-143), and `answerOf` (810-811) | REMOVE | 26 |
| CSRT | `an opening starts once and stopping it returns the running one` (338-352) | REMOVE | 16 |
| CSRT | `a subagent whose opening finished counts as opened and closed after the removal` (515-527) | REMOVE | 14 |
| CSRT | `removing a tree ...` (302-336) | **KEEP** (changed by K3) | 0 |
| CSRT | 145-165 into `C756`, which takes the late-registration check. The `C756` edit is made in S5-M9. | MERGE | 16 |
| CSRT | 553-566 into 167-206 (`completedSessionOrNull` checks) | MERGE | 9 |
| CSRT | 208-218 into 220-239 | MERGE | 6 |
| CSRT | a `gatedRegistry` helper for the five race tests; `parentOf(childOperations)`; trim 220-239 | SIMPLIFY | 35 |
| CSST | 635-651 and `RecordingChildOperations` (86-102) | REMOVE | 35 |
| CSST | 510-528 (`2beda46`; `S451` covers it) | REMOVE (K1) | 20 |
| CSST | 604-619 (`S320` covers it) | REMOVE (K2) | 17 |
| CSST | 621-633 (covered by CSRT 167-206, 282-300 and the kept 302-336, plus `C153` and `C113`) | REMOVE | 14 |
| CSST | 496-508 | REMOVE | 14 |
| CSST | 452-461 | REMOVE | 11 |
| CSST | 571-580 (covered by the merged IT I-M1 test and `S132`) | REMOVE | 11 |
| CSST | 333-342 and 344-360 (covered by `S344`, merged by S5-M6) | REMOVE | 28 |
| CSST | 403-424 and 426-439. The merged sequence keeps `{"cancel":null}` and `MaybeUndefined.Null` (K4). | MERGE | 17 |
| CSST | 463-473 and 485-494 into 545-569 | MERGE | 20 |
| CSST | the five context accessor tests (653-699) become two | MERGE | 22 |
| CSST | 252-260, 285-296 and 323-331 | MERGE | 18 |
| CSST | 362-372 and 374-384 | MERGE | 9 |
| CSST | 582-593 and 595-602 | MERGE | 8 |
| SPPT | 163-174 | REMOVE | 13 |
| SPPT | 88-109, 111-135 and 150-161 (both `2beda46` reasons kept) | MERGE | 32 |
| SPPT | 34-48 and 50-61 | MERGE | 12 |
| SPPT | 176-195 and 197-210. Keep the "before the answer" checks at 186-187. | MERGE | 11 |
| SPPT | 137-148 into 63-86 | MERGE | 10 |
| CSHT | 142-159 | REMOVE (plausible, section 5) | 19 |
| CSHT | 176-188 | REMOVE | 14 |
| CSHT | 190-197 into 71-77; update the class KDoc at 54-55 | MERGE | 6 |
| shared | one `commonTest` file in `client.internal`: a frame-recording transport, one `Recorder` and `rootSession(...)` | SIMPLIFY | 44 |

### S5. Client `jvmTest`, with the shared harness (about 830 lines)

Files: S, C, `ScriptedAgentTransport.kt`, `SubagentTreeOperations.kt`, Opened, `ClientEarlySessionRequestsTest`,
`ClientEarlySessionUpdatesTest`, `ClientPromptTurnTest`, `ClientPermissionCancellationTest` and v2 `ClientSessionTest`.
This slice is large. It can be cut into S5a (the harness, H1 + S1 and H3 + S2, done first) and S5b (the rest).

| Id | Tests (lines) | Verdict | Saved |
|---|---|---|---|
| H1 + S1 | one `withScriptedClient` in `ScriptedAgentTransport.kt`, replacing S 1126-1154, C 1031-1069, Opened 748-768, `ClientEarlySessionRequestsTest` 246-262 and `ClientEarlySessionUpdatesTest` 521-541. `ClientPromptTurnTest` 172-186 takes it only with `onDefault = false`. | SIMPLIFY (merged proposal) | ~95 |
| H3 + S2 | one `RootOpening` table, replacing S 80-129, Opened 63-123 and `ClientEarlySessionRequestsTest` 59-101; add `openWithFactory`, which also shortens Opened 631-640 | SIMPLIFY (merged proposal) | ~100 |
| H2 | the shared subagent wire helpers, placed as described in section 1 | SIMPLIFY | 55 |
| H4 | `PlainOperations` (`SubagentTreeOperations.kt` 174-196) becomes `RecordingOperations` in `S564` and `S693` | SIMPLIFY | 20 |
| H5 | `S693`: hoist the duplicated `expectedParentEvents` (737-744) | SIMPLIFY | 5 |
| H7 | `S868`: drop the failed-parent half (876-886) and rename | SIMPLIFY | 11 |
| H8 | `C628`: drop the `inFactory` part | SIMPLIFY (optional, section 5) | 18 |
| M1 | `C87`, `C334` and `C278` become one test (87-110, 333-357, 277-331) | MERGE | 65 |
| M2 | `C390` (389-429) into `C153`, whose `inNotify` swallows its cancellation | MERGE (needs a run, section 5) | 40 |
| M3 | `C432` (431-464) and `C499` (498-529) as variants. Keep `C432`'s catch-hold-rethrow block (K5). | MERGE | 24 |
| M4 | `C532` (531-551) into `C467` as a variant | MERGE | 20 |
| M5 | `S227` (226-253) into `S184` | MERGE | 22 |
| M6 | `S344` and `S382` (343-412) | MERGE | 22 |
| M7 | `C360` (359-387) into `S468`, over the cancel signal | MERGE | 21 |
| M8 | `S980` (979-1009) into `S946` | MERGE | 20 |
| M9 | `C783` (782-799) into `C756`. Also add CSRT 146's late-announcement check (about 4 lines, counted in S4). | MERGE | 14 |
| M10 | `C802` and `C820`, over the error code | MERGE | 10 |
| M11 | `C835` into `C844` | MERGE | 7 |
| R1 | `C240` (239-275) | REMOVE (K3: CSRT 302-336 stays) | 37 |
| R2 | `C892` (891-911) | REMOVE | 21 |
| `S320` | `subagents grow in announcement order ...` | **KEEP** (changed by K2) | 0 |
| `S451` | `a permission request that arrives after the client cancels ...` | **KEEP** (changed by K1) | 0 |
| CF-M1 | Opened 584-601, 603-624 and 652-689: one table over stage × kind × opening | MERGE | 30 |
| CF-M3 | v2 `ClientSessionTest` 298-349: the replaced-session chain becomes one test | MERGE | 30 |
| CF-M4 | `ClientPermissionCancellationTest` 153-179 and 181-210 | MERGE | 20 |
| CF-M5 | Opened 559-582 into 445-472 | MERGE | 20 |
| CF-M6 | Opened 152-167 into 125-150 | MERGE | 16 |
| CF-M7 | Opened 169-182 and 184-197 | MERGE | 14 |
| CF-M8 | v2 `ClientSessionTest` 250-263 into 229-249 | MERGE | 13 |
| CF-M9 | `ClientEarlySessionRequestsTest` 232-238 into 103-133 | MERGE | 5 |
| CF-R1 | v2 `ClientSessionTest` 108-133 and `Channel.toListNow` (765-767) | REMOVE | 30 |
| CF-S3 | Opened: an `occupyCaller` helper (222-256, 260-295) | SIMPLIFY | 10 |
| CF-S4 | Opened: a `HeldQueue` helper (409-421, 522-533, 668-672) | SIMPLIFY | 12 |
| CF-S6 | `ClientEarlySessionRequestsTest`: one of `TERMINAL` or `READ` (119, 237) | SIMPLIFY | 2 |

Every other test in these files is kept, as the two reports list.

### Cross-slice dependencies

One dependency orders two slices:

- **S5-M9 before S4's CSRT 146 merge.** S4 removes CSRT 145-165 only once `C756` asserts the late announcement's
  `cancelled` answer. Land S5-M9, at least its `C756` part, first or in the same change.

The rest are constraints: a slice must keep what the other slices rely on, but the slices can land in any order.

- S2 R2 relies on the null cases in S4's merged `canCancel` test and on S3 M7's revocation cases.
- S2 R7 relies on the no-capabilities case in S4's cancel-throws merge and on S3 M7's never-granted case.
- S2 R8 relies on S3 M6b keeping `assertNull(f.rootContext.subagents)`.
- S2 R1 relies on S3 M10. S2 I-M1 relies on S3 M14.
- S2 R3, R4, R5 and R9 rely on S5's `S184`, `S320`, M6, `S132` and `S693` (with its missing-interface case), and on S3
  `subagents announced from postInitialize ...` (2229).
- S4's CSST and CSRT removals rely on S5 keeping `S132`, `S320`, `S451`, `S532`, `S624`, `S760`, `S810`, `C113`, `C153`
  and `C874`, plus M1 and M6. They also rely on S2 keeping IT `a child's permission and file requests ...`, the merged
  live-child test (I-M1) and `cancel with a grant reaches the child ...`.
- S5-R1 (`C240`) relies on S4 keeping CSRT 302-336.
- Inside S5: apply H1 + S1 and H3 + S2 before H2, which builds on the harness.

## 4. Split-only moves, not decided here

These are listed as the reports give them, for the separate split analysis.

- client-foundations S5: `ClientEarlySessionRequestsTest` should stop depending on `SubagentWorld` and `TreeOperations`,
  either by giving `RecordingOperations` a permission answer, an `onNotify` hook and `fsReadTextFile`, or by splitting
  `TreeOperations` into a root-only base. It costs about 30 lines.
- client-foundations: move `ClientPromptTurnTest` test 3, `the turn's updates that wait behind a slow subagent setup
  precede its response event` (109-148), into `ClientSubagentSessionsTest`, and drop the second `openSession` overload
  (153-163).
- client-foundations overlap table:
  - `C835` and `C820` use no subagents;
  - `C802` and `C844` only add a child, so they could land before the subagent PR without it;
  - `S1012`'s root half is the only `d33808b` test for roots.
- client-foundations: the PR placement of S1 and S2 (the `Opened` PR, `e877e66`) and of the "Small edits".
- mpi: `SubagentsTest` can land only in the PR that has both runtimes.

Interactions that the split analysis should know about:

- S5's M10 (`C802` + `C820`) and M11 (`C835` into `C844`) join root-only tests with subagent tests. Moving the
  root-only halves out first would change these merges.
- The section 1 helper placement keeps H2 from adding a subagent dependency to `ClientEarlySessionRequestsTest`.
- `ClientPromptTurnTest` test 3 runs on the `runBlocking` thread today. `S`'s harness runs on `Dispatchers.Default`, so
  the move changes its threading.

## 5. Uncertain items and decisions for the user (not decided)

- **agent R1.** Whether to keep `ReplayWindowTest` (77 lines) because it is fast and deterministic, which helps when
  diagnosing a failure. Nothing else depends on removing it.
- **agent.** Its estimates are ±20%. Its follow-up: no test makes a grant's `SubagentUpdate` send fail, so the restore
  in `SubagentSessionWrapper.kt:343-352` is untested. This is a coverage gap, not a verdict.
- **client-unit.** CSHT 142-159 (`early delivery stops at the marker ...`) is marked plausible.
- **client-unit, open question.** Whether to pin two internal guards that the public API can't reach: CSRT 152
  (`markClosing` on an unanswered root) and 238 (`markOpened` without a claim). Keeping them costs about 6 lines.
- **client-subagents M2.** It changes `C153`'s behavior: `inNotify` now swallows its cancellation. A run must confirm
  that the opening takes no further item on that path.
- **client-subagents H8.** Trimming `C628` is optional.
- **client-foundations, optional removals** (about 40 lines, not counted), all in `ClientEarlySessionUpdatesTest`:
  - 424-443 and 445-463;
  - 193-225, which stays unless Opened's error test first asserts the early replay, the unconnected handoff and the
    retry claim (K6);
  - 93-117, to be removed together with `ClientSession.currentMode`.
- **client-foundations, runtime only:**
  - `ClientPromptTurnTest` `ROUNDS = 20_000` could drop to a few thousand;
  - Opened `a session can be loaded again after it is closed` could run 1 × 4 instead of 4 × 4.
- **client-foundations, optional.** A `{close, delete}` table for the v2 `-32002` and other-error pairs (about 12
  lines).
- **client-foundations, follow-ups:**
  - `e1af69a` should not be listed as a bug fix in release notes;
  - the `toListNow()` "exactly one response" checks (`ClientPermissionCancellationTest` 175, v2 124) are weak, and an
    `awaitHandled` barrier would make them meaningful.
- **mpi M-R1.** It is plausible rather than confirmed. Keep one of the two "alone" tables if the serializer may stop
  handling each field with its own call. That saves about 16 lines fewer.
- **mpi X-S1.** The tradeoff of computing the sample runs once: one broken run fails all 15 tests at once.

## Totals

| Slice | Lines saved | If every uncertain item is kept |
|---|---:|---:|
| S1 model and protocol | ~225 | ~209 (M-R1 keeps one table) |
| S2 integration and samples | ~465 | ~465 |
| S3 agent | ~515 | ~438 (`ReplayWindowTest` kept) |
| S4 client `commonTest` | ~645 | ~620 (CSHT 142-159 and the two guards kept) |
| S5 client `jvmTest` | ~830 | ~772 (H8 and M2 not done) |
| **Total** | **~2,680** | **~2,500** |

Before reconciliation, the reports added up to about 2,850. Most of the difference comes from:

- K1, K2 and K3, which restore `S451`, `S320` and CSRT 302-336 (-75);
- K4's null cases (-4);
- removing the double-counted harness and `Opening` table savings in S5, including the sibling-file savings that
  client-subagents counted on top of client-foundations' own count.
