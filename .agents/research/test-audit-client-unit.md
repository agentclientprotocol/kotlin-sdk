# Test audit: v1 client unit tests (commonTest `client/`)

Branch `eugenethedev/subagents` at `31de2ec`, compared with `master` (merge base `ed806e0`). Read-only audit, Gradle not run.
The line numbers are those at `31de2ec`. The savings are estimates and count the blank lines and the helpers that a
removal leaves unused.

Files audited:

- `acp/src/commonTest/kotlin/com/agentclientprotocol/client/ClientSubagentSessionTest.kt` (730), called **CSST** below
- `acp/src/commonTest/kotlin/com/agentclientprotocol/client/internal/ClientSessionHolderTest.kt` (223), called **CSHT**
- `acp/src/commonTest/kotlin/com/agentclientprotocol/client/internal/ClientSessionRegistryTest.kt` (855), called **CSRT**
- `acp/src/commonTest/kotlin/com/agentclientprotocol/client/internal/SubagentPendingPermissionsTest.kt` (338), called **SPPT**

The end-to-end files these are compared with are all under `acp/src/jvmTest/.../client/` unless a path is given:
`ClientSubagentSessionsTest` (**CSS-jvm**), `ClientSubagentCloseTest` (**Close-jvm**), `ClientSessionOpenedTest`
(**Opened-jvm**), `ClientEarlySessionUpdatesTest` (**EarlyUpd-jvm**), `ClientEarlySessionRequestsTest` (**EarlyReq-jvm**),
and `acp-integration-test/.../SubagentsTest.kt` (**Subagents-it**).

## Summary

| File | Tests | KEEP | MERGE (tests absorbed into another) | REMOVE | SIMPLIFY | Lines saved |
|------|------:|-----:|-----------------------:|-------:|---------:|------------:|
| CSRT | 22 | 11 | 3 | 8 | 3 (2 helpers, 1 test) | ~275 |
| CSST | 34 | 15 (8 as is, 7 merged survivors) | 10 | 9 | - | ~250 |
| SPPT | 14 | 8 (4 as is, 4 merged survivors) | 5 | 1 | - | ~78 |
| CSHT (branch changes only) | 8 (3 new) | 5 | 1 | 2 | - | ~39 |
| Shared helpers across the 4 files | - | - | - | - | 3 | ~45 |
| **Total** | **78** | **39** | **19** | **20** | **6** | **~685 (≈32% of 2146)** |

Top savings:

1. CSST: remove 9 tests that end-to-end tests already cover: the subagent lists, routing, sending the cancel, the cancel's permission handling, and `canCancel` after a close (~150 lines).
2. CSRT: remove 8 tests whose scenarios CSS-jvm and Close-jvm drive deterministically over the wire (~220 lines, helpers included).
3. CSRT: extract a gated-drain registry helper used by 5 race tests (~25 lines).
4. SPPT: merge 3 client-cancel tests into one test over a matrix of states (~32 lines).
5. CSST: merge the 5 coroutine-context accessor tests into 2 (~22 lines), and merge the 4 `canCancel`/cancel-throws tests into the existing permission test (~40 lines).

None of the proposals drops the only test of a "Runtime and Lifecycle Rules" rule. They keep every regression test from the `fix:` commits
(`0fde14d`, `a136aed`, `2beda46`, `9395c5d`) either as it is or inside a merged test that fails for the same reason. For
two of the `2beda46` tests, the end-to-end regression test added in the same commit is the cover (details below).

---

## REMOVE

### CSRT (about 210 lines, helpers included)

| Test (lines) | Covered by | Saved |
|---|---|---:|
| `removing a tree frees its ids and fails its unopened subagents and starts no opening afterwards` (302-336) | Close-jvm `close fails the subagents that have not finished opening and hands their queues to the global handler` (the unopened subagents fail with "Session X closed", their queues go to the global handler, and the ids register again), `a grandchild whose setup runs while close runs gets no opening and leaves its id free` (a setup that returns after the removal starts no opening, and the list stays sealed), `an announcement racing the close registers nothing that survives it` (nothing registers under the removed root), and `two closes in flight both send and the second removal leaves the id free` (removal is idempotent). The only uncovered assertion is the bottom-up drain order, which is implementation order and not a stated rule. | 36 |
| `a subagent registered before the answer gets its marker at the answer and one registered after gets it first` (96-122) | CSS-jvm `each stream gets its history then exactly one Opened then its live updates`: for all six openings, it checks history, exactly one Opened, then live updates, for a child and grandchild registered before the answer and a late child and late grandchild registered after it. The unit test runs sequentially, so it doesn't pin the race between `markOpened` and a registration either. Also drops `consumeUntilOpened` (817-825), which only this test uses. | 28 + 13 |
| `a failed root's tree leaves the session map with it and a later load registers the same ids again` (568-592) | CSS-jvm `a failed opening delivers no Opened to its subagents and their ids register again on a retry` (six openings, child and grandchild), plus the CSRT test that stays, `a failed root's tree is out of the session map when its failure returns even while another opening runs` (595). That test covers the only case where the end of the last call would hide a leak, so it also fails for any leak that the 3-attempt loop could catch. | 26 |
| `a failed opening call fails its root and the end of the last call fails the unclaimed ones` (257-280) | EarlyReq-jvm `a request waiting for a load gets the error of the failed opening and not cancelled` (the "Failed to create session" message), EarlyUpd-jvm `failed load releases the session id` (the queued updates go to the unconnected handler and a retry claims the id), and CSS-jvm `a malformed announcement reaches the parent as a plain update and registers nothing` plus `an announcement rejected for a speculative holder stays rejected when that holder is reaped before delivery` (a speculative root is reaped when the last opening ends). | 25 |
| `an announcement whose id another holder owns is a plain update and registers nothing` (529-551) | CSS-jvm `a malformed announcement reaches the parent as a plain update and registers nothing`, whose cases include the parent's own id, an open root, a root being opened and a speculative id, and which checks the speculative reap afterwards, and CSS-jvm `an announcement rejected for a speculative holder stays rejected when that holder is reaped before delivery`. | 24 |
| `a subagent registered after the close started has its permission requests answered cancelled` (124-143) | Close-jvm `a subagent announced after the close started has its permission requests answered before the response` (the same late child and late grandchild under an existing child), plus Close-jvm `close answers the pending permission requests of every subagent level before its response` (the walk over existing subagents). Also drops `answerOf` (810-811) once the CSRT test at 145 is merged away (see MERGE). | 21 + 5 |
| `an opening starts once and stopping it returns the running one` (338-352) | Checks the private `OpeningState` transition order. `Running` is also asserted in the kept race test at 354, and the observable effect (an opened subagent counts as closed after a removal) is in Close-jvm `after a successful close the tree is unconnected and the closed subagents keep their values`. The name is also misleading: nothing calls `startOpening` twice. | 16 |
| `a subagent whose opening finished counts as opened and closed after the removal` (515-527) | Close-jvm `after a successful close the tree is unconnected and the closed subagents keep their values` (an opened child keeps its values, `canCancel` becomes false, `cancel()` throws, and no `session/cancel` is sent). "The removal doesn't fail an opened subagent" has no observable effect beyond that. | 14 |

### CSST (about 150 lines)

| Test (lines) | Covered by | Saved |
|---|---|---:|
| `a subagent's updates go to its operations' notify and its permission requests to its operations` (635-651) + `RecordingChildOperations` (86-102, used only here) | CSS-jvm `requests on a subagent reach its operations once its holder completes` (permission, fs, terminal and elicitation requests), Subagents-it `a child's permission and file requests reach its operations and the answers return to it`, and Subagents-it `a live child reports its work and updates on the right streams in order`. | 35 |
| `cancel answers the pending permission requests and later ones reach the app while the subagent runs` (510-528), a `2beda46` regression test | Subagents-it `cancel with a grant reaches the child and answers its pending permission request cancelled` (the pending request) and CSS-jvm `a permission request that arrives after the client cancels a running subagent reaches the app`, the end-to-end regression test from the same commit, which fails for the same reason (a later request answered `cancelled` while the subagent runs). The rule matrix stays in SPPT. | 20 |
| `the root's subagents are the holder's list in announcement order and an earlier read stays unchanged` (604-619) | CSS-jvm `subagents grow in announcement order and an earlier read stays unchanged`, the same contract and the same snapshot check. | 17 |
| `a sealed list keeps its subagents and refuses later listings` (621-633) | CSRT `a failed subagent keeps its id ...` and `a failing root stops its subagents' openings ...`, which assert that the failed holder's list is sealed, Close-jvm `a grandchild whose setup runs while close runs ...` ("the closed parent's list stays as it was"), and Close-jvm `after a successful close ...` (`assertEquals(subagents, session.subagents)`). The second-seal idempotence has no failure scenario. | 14 |
| `cancel with a grant sends session cancel for the subagent's own id` (496-508) | Subagents-it `cancel with a grant reaches the child ...`: the real agent routes the `session/cancel` to the child's `onCancel`, which proves the method and the id. | 14 |
| `canCancel is false once the subagent is closed` (452-461) | Close-jvm `after a successful close ...` (`assertTrue(childSession.canCancel)` before the close, `assertFalse` after it). | 11 |
| `the subagents of a subagent are the ones listed under its holder` (571-580) | Subagents-it `a grandchild and a relayed child with an explicit parent appear in the right place of the tree`, and CSS-jvm `each stream gets ...` (`session.subagents[0].subagents`). | 11 |
| `held back capabilities and state are applied when the parent's answer follows a call without replay` (333-342) | CSS-jvm `capabilities and state before the answer are dropped after a load and promoted otherwise`: all six openings, promoted for the calls without replay. | 10 |
| `held back capabilities and state are dropped when the parent's answer follows a load` (344-360) | The same CSS-jvm test covers the load case and checks that a live patch applies afterwards. The second `onParentOpened(true)` call can't happen, because each subagent gets its Opened marker exactly once. | 18 |

### SPPT

| Test (lines) | Covered by | Saved |
|---|---|---:|
| `a state that is not live does not answer the pending requests` (163-174), a `2beda46` test | SPPT `a held back idle with cancelled answers the requests pending at its arrival when the parent's answer follows a resume`, whose "before the answer" checks (186-187) fail for the same reason, together with SPPT `requests set aside by a held back idle are still answered by an earlier cancel or close` (the cancel that follows). Its sequence, a live state followed by a state that isn't live, can't happen, because the root's answer never goes back. | 13 |

### CSHT (branch-added tests)

| Test (lines) | Covered by | Saved |
|---|---|---:|
| `early delivery stops at the marker without delivering it and leaves the later updates queued` (142-159) | Opened-jvm `the marker falls between the updates sent before and after the answer` (load with operations: exactly one marker, in place), Opened-jvm `a call cancelled after its response hook ran delivers no marker and fails the holder`, which would fail if `deliverEarly` delivered the marker it reached, and Opened-jvm `a caller cancelled while the marker is delivered fails the opening` (an update behind the marker goes to the unconnected handler). Confidence: plausible. | 19 |
| `a failed opening drops its marker` (176-188) | Opened-jvm `a call cancelled after its response hook ran delivers no marker and fails the holder` and `a call cancelled before the answer ...`. Both run over all six openings and use `assertNoMarkerAndHolderFailed`. | 14 |

After these removals, the class KDoc of CSHT (lines 54-55, "and where the marker of the opening call's answer goes") needs
updating.

---

## MERGE

### CSST

| Tests | Merged test asserts | Saved |
|---|---|---:|
| `canCancel follows the cancel control of the latest capabilities` (403-424) + `capabilities are replaced as a whole and an omitted patch keeps the grant` (426-439) | One sequence on one child: a grant, then an omitted field (still true), then `{}` (false, replaced as a whole), then `{"cancel":{}}` (true). Drop the `{"cancel":null}` and `MaybeUndefined.Null` cases, which Subagents-it `revoking the grant disables cancel for null capabilities and for a null cancel control` covers, and the "never sent" case, which `a new subagent has no reported values ...` covers. | 21 |
| `cancel without a grant throws and sends nothing` (463-473) + `cancel after the subagent is closed throws and sends nothing even with a grant` (485-494), into `cancel that throws for a missing grant or a closed session leaves the permission requests alone` (545-569) | Loop over {no capabilities, `{}`, grant then close}. Each case: `cancel()` throws `IllegalStateException`, the pending request still waits, a later request reaches the app, and nothing is sent. The kept test already loops over two of the three cases. | 20 |
| `a subagent's calls run with the subagent in the context ...` (653-661), `a root's calls run with the root in the context ...` (663-674), `clientSubagentSession returns the subagent ...` (676-683), `clientSubagentSession refuses a root's calls` (685-694), `clientSubagentSession refuses a context without a session` (696-699) | Two tests. Inside a subagent's call, `baseClientSession` and `clientSubagentSession` are the subagent and `clientSession` throws. Inside a root's call, `baseClientSession` and `clientSession` are the root and `clientSubagentSession` throws, and outside any call, `baseClientSession` and `clientSubagentSession` both throw. Only the refusals are unit-only, because end-to-end tests check the subagent's `baseClientSession` (Subagents-it `sessionInContext`). | 22 |
| `title and description are applied before the parent's answer` (252-260) + `directories are applied before the parent's answer` (285-296) + `capabilities and state are held back before the parent's answer` (323-331) | One patch with every field, sent before the answer: the title, description, cwd and directories apply, while `canCancel` stays false and the state stays null. It is the only test of "held back before the answer" as seen before the answer: CSS-jvm checks only at Opened. | 18 |
| `the latest held back patch of each field wins ...` (362-372) + `a held back null state is applied as unconfirmed` (374-384) | A live Running, then held patches: grant plus Running, then RequiresAction, then a null state. Before the answer, the state is still the live Running. After `onParentOpened(true)`, `canCancel` is true (an omitted field doesn't hide the earlier grant) and the state is null (a held null wins). | 9 |
| `a root session has no subagents and its directories come from its parameters` (582-593) + `a root session opened without additional directories reports an empty list` (595-602) | One test over {with `/lib`, without}: the root's `cwd`, its `additionalDirectories` (`["/lib"]` or `[]`), and `sessionCwd()` before the session exists. | 8 |

### SPPT

| Tests | Merged test asserts | Saved |
|---|---|---:|
| `cancel by the client answers the pending requests whatever the state` (88-109) + `after cancel by the client later requests reach the app whatever the state` (111-135, a `2beda46` test) + `a request that arrives after a cancel by the client is answered by the next one` (150-161, a `2beda46` test) | One loop over the union of the states (never reported, running, requires_action, idle, idle(cancelled), unknown, unconfirmed, unrecognized). Two pending requests are answered `cancelled`, a later request reaches the app and waits, and a second `onClientCancel()` answers that later request. The merged test still fails for both `2beda46` reasons. | 32 |
| `a live idle with cancelled answers the pending requests and later requests reach the app` (34-48) + `... without any cancel by the client` (50-61) | Loop over the previous states {none, Running, RequiresAction, Unknown}. A live `idle(cancelled)` answers two pending requests, and a later request reaches the app and gets the user's answer. | 12 |
| `a held back idle with cancelled answers the requests pending at its arrival when the parent's answer follows a resume` (176-195) + `a held back idle with cancelled still answers its requests after a later held back state` (197-210), both `9395c5d` regression tests | The resume test with a held `Running` inserted after the second idle and before `later`. `first` and `second` are still answered `cancelled`, and `later` reaches the app. Both regressions stay covered. | 11 |
| `a request pending when requires_action arrives is answered by a later cancel by the client` (137-148), into `any other live state leaves the pending requests alone` (63-86) | Each state case ends with `onClientCancel()` and `assertCancelledInApp`, not with the user's answer, so every non-cancelling state, requires_action included, is shown to leave the request on the signal. `without a cancel or a close the app's answer is the response` stays as the control. | 10 |

### CSRT

| Tests | Merged test asserts | Saved |
|---|---|---:|
| `only an answered root is marked closing and a second close keeps the mark` (145-165), into Close-jvm `after a failed close the tree stays and keeps delivering, and its permission requests stay cancelled` | Add about 4 lines to the Close-jvm test: after the failed close, announce a new child, and its permission request is answered `cancelled` without reaching the app. That is the only unit-only behavior, and it is the AGENTS.md rule "A failed close leaves the root closing until its tree leaves the map". Its other assertions are a guard that the public API can't reach (`markClosing` on an unanswered root, since no `ClientSession` exists before the answer) and a holder that owns no id, which Close-jvm `a second close of a closed session returns an empty response without sending anything` covers. The other auditor owns Close-jvm, so coordinate. | ~16 net |
| `only a session whose opening succeeded counts as completed` (553-566, an `a136aed` regression test), into `a failed subagent keeps its id while its root lives ...` (167-206) | Add `completedSessionOrNull` checks to the kept test: null for the opening root and the opening child before the failure, and null for the failed child after it. The setup is the same, and the merged test still fails for the `a136aed` reason. | 9 |
| `an opening of a subagent's id is refused` (208-218), into `one opening call claims a root and its answer is marked once` (220-239) | Announce a child in the kept test, then `claimBeforeRequest` and `claimOnAnswer` for the child's id are both refused with "already open or being opened". | 6 |

### CSHT

| Tests | Merged test asserts | Saved |
|---|---|---:|
| `the marker goes only into an open queue` (190-197), into `update for a reaped holder is reported as undelivered instead of failing` (71-77) | A failed holder refuses both a late update (`handleOrQueue` returns false) and the marker (`queueOpened` returns false). | 6 |

---

## SIMPLIFY

| Where | Change | Saved |
|---|---|---:|
| CSRT: 5 race tests build a gated registry by hand (395-404, 457-464, 619-628, 657-664, 696-705, each with `drainEntered`/`releaseDrain` and a `try/finally`) | A helper `gatedRegistry(gate: SessionUpdate, scope = openingScope)` that returns the registry, the record of updates handed on, `entered` and `release`, plus a `withGate { }` that releases in `finally`. | ~25 |
| Across the four files: three no-op transports (`FrameRecordingTransport` in CSST 58-74, `NoTransport` in CSHT 36-46, `SilentTransport` in CSRT 55-65) and two near-identical recording operations (`RecordingOperations` in CSHT 201-222, `Recorder` in CSRT 832-848) | One `commonTest` file in `client.internal` with a frame-recording transport (it can serve as the silent one) and one `Recorder` with an optional `beforeEach`. The tests in package `client` can reach it, since they are in the same test source set. | ~35 |
| CSST `rootSession` (721-729) and the `ClientSessionImpl(...)` call in CSRT `openRootWithChild` (773-781) | The shared file above gets one `rootSession(holder, parameters, operations)` builder. | ~9 |
| CSRT: the parent-operations object `object : ClientSessionOperations by Recorder(), SubagentOperations { ... = childOperations }` (477-479, 721-723, 763-765) | A helper `parentOf(childOperations)`. | ~5 |
| CSRT `one opening call claims a root ...` (220-239) | Drop the `appliesHeldState` checks (CSS-jvm `capabilities and state before the answer ...` covers them across the openings), the `markClosing` before and after the answer (an internal guard, see MERGE above) and `sessionCwd` (CSST's root-directories test covers it). Keep the claim exclusivity and the single marker. | ~5 (counted in the CSRT total) |

---

## KEEP

### CSRT: race pins that the end-to-end tests can't drive deterministically

These put a holder or an opening into an interleaving that a real connection reaches only through thread timing, using
`openingScheduler` or gated drains. Keep them all.

- `a call that has ended claims nothing while another opening runs` (241-255): a response hook that runs after its call
  has ended. This is the rule "a claim needs its call running".
- `an opening stopped after its last cancellation check does not complete its holder` (354-390).
- `an opening whose notify fails after the close cancelled it leaves its holder to the close` (392-453), a `0fde14d`
  regression test.
- `a setup that fails after the failure cascade cancelled it leaves the subagent to the cascade` (455-513), a `0fde14d`
  regression test.
- `a failing root keeps its id until its cascade ends and an opening of the id meanwhile is refused` (617-653).
- `a root failed with its call takes no subagents and serves no request while its cascade runs` (655-692): the only test
  of "a failed root takes no subagents" during the cascade.
- `a subagent opening that the failure cascade stops takes no item once its notify returns` (694-749).
- `a failed root's tree is out of the session map when its failure returns even while another opening runs` (594-615).

### CSRT: the only tests of a rule

- `a failed subagent keeps its id while its root lives and its subtree fails with it` (167-206): the only test of the
  cascade into a subtree that registered before the failure, of the parent-first drain, and of a failed grandchild
  keeping its id. CSS-jvm `a failed setup fails only that subagent ...` announces the grandchild only after the failure.
  The comment at 184-187 records a past bug.
- `a failing root stops its subagents' openings so that none starts afterwards` (282-300): the failure-side counterpart
  of Close-jvm `a grandchild whose setup runs while close runs ...`. Nothing end-to-end gates a setup across a root
  failure.

### CSST

The patch semantics of `MaybeUndefined` have no end-to-end equivalent for these fields:

- `a new subagent has no reported values and inherits the directories` (215-229)
- `title and description keep omitted clear on null and replace on a value` (231-250)
- `own directories replace the inherited ones and clear back to them each on its own` (262-283)
- `effective directories follow the parent over two levels` (298-321)
- `a live state keeps omitted clears on null and replaces on a value` (386-401)
- `an unknown state does not revoke the grant` (441-450)

The cancel tests:

- `cancel with a held back grant throws before the parent's answer` (475-483): reachable from the parent's `notify` for
  the announcement before the answer, and no other test covers it.
- `cancel answers the pending permission requests even if sending session cancel fails` (530-543): the subagent
  counterpart of `ClientPermissionCancellationTest` `cancel answers a pending permission request even if sending session
  cancel fails`, and the only test on the subagent side.
- `cancel that throws ... leaves the permission requests alone` (545-569), which absorbs two tests (see MERGE).

The merged survivors listed under MERGE are also kept.

### SPPT

- `without a cancel or a close the app's answer is the response` (25-32): the control.
- `any other live state leaves the pending requests alone` (63-86), which absorbs one test.
- `a held back idle with cancelled is dropped after a load and its requests stay answerable` (212-232), a `9395c5d`
  regression test.
- `requests set aside by a held back idle are still answered by an earlier cancel or close` (234-247), a `9395c5d`
  regression test.
- `close answers the pending and every later request even after a live state` (249-269).

The jvm tests overlap the SPPT matrix only at single points. CSS-jvm `an idle cancelled before the answer answers the requests
pending at its arrival after a resume and not after a load`, `a permission request that arrives after the client cancels
a running subagent reaches the app` and `a subagent's permission requests follow the wire order of its state` prove the
wiring: the order of arrival on the wire and the holder taken at arrival. SPPT proves the matrix. Keep both sides.

### CSHT (master tests, adapted)

The four master tests (71-140 and 161-174) were changed only mechanically, to `QueuedItem.Update`, `recordOpening` and
`queueOpened`, plus the extra setup that `RootSessionHolder` needs: a `Protocol` and a `ClientSessionRegistry`. Keep
them. The master test `one kind of opener owns a holder` is gone, and the CSRT claim tests and Opened-jvm
`an opening of a session being opened fails before its request` cover what it did.

---

## Notes for the other auditor (overlap, which side keeps it)

- For each REMOVE above, the jvm or integration test named in the table keeps the coverage. Don't remove those tests in
  the jvm audit without restoring the unit test.
- The SPPT tests and the end-to-end permission tests in CSS-jvm complement each other. Keep both.
- Close-jvm `after a failed close ...` should absorb the late-registration check from the CSRT test at 145 (MERGE
  above).

## Open questions

- Two of the assertions dropped above check guards that the public API can't reach: CSRT 152 (`markClosing` on an
  unanswered root throws) and 238 (`markOpened` without a claim). If the team wants such internal guards pinned, keep a
  3-line assertion for each inside `one opening call claims a root ...`, which reduces the CSRT savings by about 6 lines.
