package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientSubagentSession
import com.agentclientprotocol.client.SubagentOperations
import com.agentclientprotocol.client.internal.SubagentSessionHolder.OpeningState
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The registration of subagents in [ClientSessionRegistry], driven directly without a wire: the tree of holders, the
 * markers of the root's answer, the ownership of ids and the failure cascade.
 */
@OptIn(UnstableApi::class, ExperimentalCoroutinesApi::class)
class ClientSessionRegistryTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val protocol = Protocol(scope, FrameRecordingTransport())

    /*
     * The subagents' openings of [registry] run only when a test runs [openingScheduler], so a test can tell whether
     * one was started.
     */
    private val openingScheduler = TestCoroutineScheduler()
    private val openingScope = CoroutineScope(StandardTestDispatcher(openingScheduler) + SupervisorJob())
    private val unconnected = mutableListOf<Pair<SessionId, SessionUpdate>>()
    private val registry = ClientSessionRegistry({ id, update, _ -> unconnected += id to update }, protocol, openingScope)
    private val parameters = SessionCreationParameters(cwd = "/root", mcpServers = emptyList())

    private val root = SessionId("root")
    private val child = SessionId("child")
    private val grandchild = SessionId("grandchild")

    @AfterTest
    fun tearDown() {
        openingScope.cancel()
        scope.cancel()
    }

    @Test
    fun `a second close keeps the closing mark and a holder that owns no id takes none`() = runTest {
        // A holder that owns no id, as after its tree was removed, takes no mark and passes.
        registry.markClosing(RootSessionHolder(SessionId("unowned"), registry))

        registry.withOpeningCall { call ->
            val rootHolder = registry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            assertTrue(registry.markOpened(rootHolder, LoadSessionResponse()))
            registry.deliverSessionUpdate(root, announce(child), null)
            assertEquals("answered", answerOf(assertNotNull(registry.childOrNull(rootHolder, child))), "before the close, a request reaches the app")

            // A failed close leaves the root closing, and the next close starts again.
            registry.markClosing(rootHolder)
            registry.markClosing(rootHolder)
            val late = SessionId("late")
            registry.deliverSessionUpdate(root, announce(late), null)
            assertEquals("cancelled", answerOf(assertNotNull(registry.childOrNull(rootHolder, late))), "the root is still closing")
            assertEquals(ClientSessionRegistry.CloseTarget.OPEN, registry.closeTarget(rootHolder), "a closing root still owns its id")
        }
    }

    @Test
    fun `a failed subagent keeps its id while its root lives and its subtree fails with it`() = runTest {
        registry.withOpeningCall { call ->
            val rootHolder = registry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            registry.deliverSessionUpdate(root, announce(child), null)
            val childHolder = assertNotNull(registry.childOrNull(rootHolder, child))
            registry.deliverSessionUpdate(child, announce(grandchild), null)
            val grandchildHolder = assertNotNull(registry.childOrNull(childHolder, grandchild))
            registry.deliverSessionUpdate(grandchild, text("grandchild-queued"), null)
            assertNull(registry.completedSessionOrNull(root), "an opening root is not completed")
            assertNull(registry.completedSessionOrNull(child), "an opening subagent is not completed")

            assertTrue(registry.failSubagentTree(childHolder, IllegalStateException("setup failed")))
            assertTrue(childHolder.isFailed)
            assertNull(registry.completedSessionOrNull(child), "a failed subagent is not completed")
            assertFalse(childHolder.listSubagent(ClientSubagentSession(grandchildHolder, Recorder(), protocol)), "the failed holder's list is sealed")
            assertTrue(grandchildHolder.isFailed, "the cascade fails the subtree")
            assertFalse(rootHolder.isFailed)
            assertEquals(listOf<Pair<SessionId, SessionUpdate>>(child to announce(grandchild), grandchild to text("grandchild-queued")), unconnected, "parent first")

            /*
             * The grandchild keeps its id under its failed parent too; before the failed root's tree left the map at
             * its failure, a failed subagent of a failed parent freed its id.
             */
            for (holder in listOf(childHolder, grandchildHolder)) {
                assertSame(holder, registry.holderForRequest(holder.sessionId), "${holder.sessionId} keeps its id")
                assertNull(registry.claimOnAnswer(call, holder.sessionId, parameters), "${holder.sessionId}: an opening of the id is refused")
            }

            // A later patch of the failed subagent stays a patch, and nothing registers under it.
            registry.deliverSessionUpdate(root, announce(child), null)
            assertSame(childHolder, registry.childOrNull(rootHolder, child))
            registry.deliverSessionUpdate(child, text("after"), null)
            registry.deliverSessionUpdate(child, announce(SessionId("under-failed")), null)
            assertEquals(listOf<Pair<SessionId, SessionUpdate>>(child to text("after"), child to announce(SessionId("under-failed"))), unconnected.takeLast(2))
            assertNull(registry.childOrNull(childHolder, SessionId("under-failed")))

            val delivered = Recorder()
            assertTrue(registry.markOpened(rootHolder, LoadSessionResponse()))
            assertNotNull(rootHolder.deliverEarly(delivered))
            assertEquals(listOf<SessionUpdate>(announce(child), announce(child)), delivered.updates)
        }
    }

    @Test
    fun `one opening call claims a root and its answer is marked once`() = runTest {
        registry.withOpeningCall { call ->
            val load = registry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            assertNull(registry.claimOnAnswer(call, root, parameters), "a second opening of the id")
            assertFailsWith<IllegalStateException> { registry.claimBeforeRequest(call, root, replayRequested = false, parameters) }

            registry.deliverSessionUpdate(root, announce(child), null)
            val refused = assertFailsWith<IllegalStateException> { registry.claimBeforeRequest(call, child, replayRequested = true, parameters) }
            assertEquals("Session $child is already open or being opened", refused.message)
            assertNull(registry.claimOnAnswer(call, child, parameters), "an opening of a subagent's id")

            assertTrue(registry.markOpened(load, LoadSessionResponse()))
            assertFalse(registry.markOpened(load, LoadSessionResponse()), "a second answer queues no marker")
            assertNotNull(registry.claimOnAnswer(call, SessionId("created"), parameters), "a free id")
        }
    }

    @Test
    fun `a call that has ended claims nothing while another opening runs`() = runTest {
        registry.withOpeningCall { running ->
            val ended = registry.withOpeningCall { it }
            registry.deliverSessionUpdate(root, text("early"), null)

            // As the response hook of a call that was cancelled and didn't wait for the answer.
            assertNull(registry.claimOnAnswer(ended, root, parameters))
            assertFailsWith<IllegalStateException> { registry.claimBeforeRequest(ended, root, replayRequested = true, parameters) }
            val refused = assertFailsWith<JsonRpcException> { registry.holderForRequest(root) }
            assertEquals(-32002, refused.code, "a request for the unclaimed holder fails at once")

            assertNotNull(registry.claimOnAnswer(running, root, parameters), "the running call can still claim it")
        }
    }

    @Test
    fun `a failing root stops its subagents' openings so that none starts afterwards`() = runTest {
        registry.withOpeningCall { call ->
            val rootHolder = registry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            registry.deliverSessionUpdate(root, announce(child), null)
            val childHolder = assertNotNull(registry.childOrNull(rootHolder, child))

            registry.failRootTree(rootHolder, IllegalStateException("load failed"))
            val session = ClientSubagentSession(childHolder, Recorder(), protocol)
            childHolder.startOpening(session)
            assertTrue(openingScope.coroutineContext.job.children.none(), "a setup that returns after the failure starts no opening")
            assertClosed(session)

            // The failed tree left the map, so nothing registers under the failed parent any more.
            registry.deliverSessionUpdate(child, announce(grandchild), null)
            assertNull(registry.childOrNull(childHolder, grandchild))
            assertFalse(childHolder.listSubagent(ClientSubagentSession(childHolder, Recorder(), protocol)), "its list is sealed")
        }
    }

    @Test
    fun `removing a tree frees its ids and fails its unopened subagents and starts no opening afterwards`() = runTest {
        registry.withOpeningCall { call ->
            val rootHolder = registry.claimBeforeRequest(call, root, replayRequested = false, parameters)
            registry.deliverSessionUpdate(root, announce(child), null)
            val childHolder = assertNotNull(registry.childOrNull(rootHolder, child))
            registry.deliverSessionUpdate(child, announce(grandchild), null)
            val grandchildHolder = assertNotNull(registry.childOrNull(childHolder, grandchild))
            registry.deliverSessionUpdate(grandchild, text("grandchild-queued"), null)

            assertEquals(setOf(root, child, grandchild), registry.removeTree(rootHolder))
            assertEquals(emptySet(), registry.removeTree(rootHolder), "a removed tree is removed once")

            for (holder in listOf(childHolder, grandchildHolder)) {
                assertEquals("Session ${holder.sessionId} closed", holder.session.getCompletionExceptionOrNull()?.message)
            }
            assertFalse(rootHolder.isFailed, "the root's opening is not the removal's to fail")
            assertEquals(
                listOf<Pair<SessionId, SessionUpdate>>(grandchild to text("grandchild-queued"), child to announce(grandchild)),
                unconnected,
                "each queue is handed on, bottom-up",
            )

            val session = ClientSubagentSession(grandchildHolder, Recorder(), protocol)
            grandchildHolder.startOpening(session)
            assertTrue(openingScope.coroutineContext.job.children.none(), "a setup that returns after the removal starts no opening")
            assertClosed(session)
            val late = SessionId("late")
            registry.deliverSessionUpdate(root, announce(late), null)
            assertNull(registry.childOrNull(rootHolder, late), "nothing registers under the removed root")
            for (holder in listOf(rootHolder, childHolder, grandchildHolder)) {
                assertFalse(holder.listSubagent(ClientSubagentSession(grandchildHolder, Recorder(), protocol)), "${holder.sessionId}: its list is sealed")
            }
        }
    }

    @Test
    fun `an opening stopped after its last cancellation check does not complete its holder`() = runTest {
        val liveEntered = CompletableDeferred<Unit>()
        val releaseLive = CompletableDeferred<Unit>()
        val childOperations = object : ClientSessionOperations by Recorder() {
            override suspend fun notify(event: SessionEvent) {
                if (event is SessionEvent.Update && event.update == text("live")) {
                    liveEntered.complete(Unit)
                    releaseLive.await()
                }
            }
        }

        registry.withOpeningCall { call ->
            val (rootHolder, childHolder) = openRootWithChild(call, childOperations, liveUpdate = text("live"))
            val request = async { runCatching { registry.awaitSession(child) } }
            runCurrent()
            openingScheduler.runCurrent()
            assertTrue(liveEntered.isCompleted, "the opening delivers the last live update")

            /*
             * The opening took the last update before the close stopped it, so it passed its last cancellation check:
             * stopping it without the cancellation lets it run on, as an opening on another thread can, into the
             * empty queue and up to the completion of its holder.
             */
            assertIs<OpeningState.Running>(childHolder.markOpeningStopped())
            releaseLive.complete(Unit)
            openingScheduler.runCurrent()
            assertFalse(childHolder.session.isCompleted, "a stopped opening doesn't complete its holder")

            // The stop's caller settles the holder, so neither a later removal nor a later failure takes it over.
            assertEquals(setOf(root, child), registry.removeTree(rootHolder))
            assertFalse(registry.failSubagentTree(childHolder, IllegalStateException("late failure")))
            assertFalse(childHolder.session.isCompleted)
            request.cancel()
        }
    }

    @Test
    fun `an opening whose notify fails after the close cancelled it leaves its holder to the close`() = runTest {
        val gated = GatedRegistry(gate = text("second"))
        val notifyEntered = CompletableDeferred<Unit>()
        val childOperations = object : ClientSessionOperations by Recorder() {
            override suspend fun notify(event: SessionEvent) {
                if (event is SessionEvent.Update && event.update == text("first")) {
                    notifyEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (ce: CancellationException) {
                        throw IllegalStateException("notify turned its cancellation into a failure", ce)
                    }
                }
            }
        }

        gated.withOpeningCall { call ->
            val (rootHolder, _) = openRootWithChild(call,
                childOperations,
                history = listOf(text("first"), text("second"), text("third")),
                registry = gated.registry,
            )
            val request = async { runCatching { gated.registry.awaitSession(child) } }
            runCurrent()
            openingScheduler.runCurrent()
            assertTrue(notifyEntered.isCompleted, "the opening is in notify before the opened marker")

            /*
             * The close cancels the opening and fails the holder, and its drain waits in the handler. The opening then
             * runs, on its own scheduler, into the failure of its notify, while the close's drain is not done.
             */
            val closing = launch { gated.registry.removeTree(rootHolder) }
            runCurrent()
            assertTrue(gated.entered.isCompleted)
            openingScheduler.runCurrent()
            gated.release()
            closing.join()

            assertEquals("Session $child closed", request.await().exceptionOrNull()?.message)
            assertEquals(
                listOf<Pair<SessionId, SessionUpdate>>(child to text("second"), child to text("third")),
                gated.handedOn,
                "one drain hands the queue on, in order",
            )
        }
    }

    @Test
    fun `a setup that fails after the failure cascade cancelled it leaves the subagent to the cascade`() = runTest {
        val gated = GatedRegistry(gate = text("child-queued"))
        val factoryEntered = CompletableDeferred<Unit>()
        val childOperations = object : ClientSessionOperations by Recorder(), SubagentOperations {
            override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations {
                factoryEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (ce: CancellationException) {
                    throw IllegalStateException("the factory turned its cancellation into a failure", ce)
                }
            }
        }

        gated.withOpeningCall { call ->
            val drainingRegistry = gated.registry
            val rootHolder = drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            drainingRegistry.deliverSessionUpdate(root, announce(child), null)
            val childHolder = assertNotNull(drainingRegistry.childOrNull(rootHolder, child))
            drainingRegistry.deliverSessionUpdate(child, announce(grandchild), null)
            val grandchildHolder = assertNotNull(drainingRegistry.childOrNull(childHolder, grandchild))
            drainingRegistry.deliverSessionUpdate(child, text("child-queued"), null)
            assertTrue(drainingRegistry.markOpened(rootHolder, LoadSessionResponse()))
            assertNotNull(rootHolder.deliverEarly(parentOf(childOperations)))
            openingScheduler.runCurrent()
            assertTrue(factoryEntered.isCompleted, "the child's opening sets the grandchild up")

            /*
             * The cascade cancels the child's opening and waits in the drain of the child's queue, before it reaches
             * the grandchild. The opening then runs into the failure of the grandchild's setup.
             */
            val failing = launch { drainingRegistry.failRootTree(rootHolder, IllegalStateException("load failed")) }
            runCurrent()
            assertTrue(gated.entered.isCompleted)
            openingScheduler.runCurrent()
            gated.release()
            failing.join()

            assertEquals(
                "Session $child, the parent of subagent session $grandchild, failed",
                grandchildHolder.session.getCompletionExceptionOrNull()?.message,
            )
        }
    }

    @Test
    fun `a failed root's tree is out of the session map when its failure returns even while another opening runs`() = runTest {
        // The outer opening keeps the end of the last opening from removing anything.
        registry.withOpeningCall { call ->
            val failed = registry.withOpeningCall { inner ->
                val rootHolder = registry.claimBeforeRequest(inner, root, replayRequested = true, parameters)
                registry.deliverSessionUpdate(root, announce(child), null)
                registry.deliverSessionUpdate(child, announce(grandchild), null)
                registry.failRootTree(rootHolder, IllegalStateException("load failed"))
                for (id in listOf(root, child, grandchild)) assertClaimable(id, "$id is still in the map")
                rootHolder
            }
            assertFailsWith<JsonRpcException> { registry.holderForRequest(child) }

            val retried = registry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            assertTrue(retried !== failed)

            registry.deliverSessionUpdate(root, announce(child), null)
            registry.deliverSessionUpdate(child, announce(grandchild), null)
            assertNotNull(registry.childOrNull(retried, child)?.let { registry.childOrNull(it, grandchild) }, "the retry registers the same ids again")
        }
    }

    @Test
    fun `a failing root keeps its id until its cascade ends and an opening of the id meanwhile is refused`() = runTest {
        val gated = GatedRegistry(gate = text("child-queued"))

        gated.withOpeningCall { call ->
            val drainingRegistry = gated.registry
            val rootHolder = drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters)
            drainingRegistry.deliverSessionUpdate(root, announce(child), null)
            drainingRegistry.deliverSessionUpdate(child, text("child-queued"), null)

            // The cascade has failed the root and waits in the drain of the child's queue.
            val failing = launch { drainingRegistry.failRootTree(rootHolder, IllegalStateException("load failed")) }
            gated.entered.await()
            assertTrue(rootHolder.isFailed)

            val refused = runCatching { drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters) }
            assertEquals("Session $root is already open or being opened", refused.exceptionOrNull()?.message)
            drainingRegistry.deliverSessionUpdate(root, text("during"), null)
            assertEquals<Pair<SessionId, SessionUpdate>>(root to text("during"), gated.handedOn.last(), "an update meanwhile is unconnected")

            gated.release()
            failing.join()
            assertTrue(drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters) !== rootHolder)
        }
    }

    @Test
    fun `a root failed with its call takes no subagents and serves no request while its cascade runs`() = runTest {
        val gated = GatedRegistry(gate = text("root-queued"))
        val drainingRegistry = gated.registry

        lateinit var childHolder: SubagentSessionHolder
        val failing = launch {
            runCatching {
                // Not the gate's own call wrapper, which releases the gate before the end of this call runs the cascade.
                drainingRegistry.withOpeningCall<Unit> { call ->
                    val rootHolder = drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters)
                    drainingRegistry.deliverSessionUpdate(root, announce(child), null)
                    childHolder = assertNotNull(drainingRegistry.childOrNull(rootHolder, child))
                    drainingRegistry.deliverSessionUpdate(root, text("root-queued"), null)
                    throw IllegalStateException("load failed")
                }
            }
        }

        // The cascade waits in the drain of the root's queue, before it reaches the child.
        gated.entered.await()
        try {
            assertFalse(childHolder.isFailed)
            val refused = assertFailsWith<JsonRpcException> { drainingRegistry.holderForRequest(root) }
            assertEquals(-32002, refused.code, "a request for the failed root fails at once")
            drainingRegistry.deliverSessionUpdate(child, announce(grandchild), null)
            assertNull(drainingRegistry.childOrNull(childHolder, grandchild), "nothing registers below the failed root")
        } finally {
            gated.release()
        }
        failing.join()
        assertTrue(childHolder.isFailed)
    }

    @Test
    fun `a subagent opening that the failure cascade stops takes no item once its notify returns`() = runTest {
        val gated = GatedRegistry(gate = text("second"), subagentOpeningScope = scope)
        val notifyEntered = CompletableDeferred<Job>()
        val releaseNotify = CompletableDeferred<Unit>()
        val childUpdates = MutableStateFlow<List<SessionUpdate>>(emptyList())
        val childOperations = object : ClientSessionOperations by Recorder() {
            override suspend fun notify(event: SessionEvent) {
                if (event !is SessionEvent.Update) return
                if (event.update == text("first")) {
                    notifyEntered.complete(currentCoroutineContext().job)
                    // Ignores the cancellation, like an app call that doesn't suspend.
                    withContext(NonCancellable) { releaseNotify.await() }
                }
                childUpdates.update { it + event.update }
            }
        }

        gated.withOpeningCall { call ->
            try {
                val drainingRegistry = gated.registry
                val rootHolder = drainingRegistry.claimBeforeRequest(call, root, replayRequested = true, parameters)
                drainingRegistry.deliverSessionUpdate(root, announce(child), null)
                for (name in listOf("first", "second", "third")) drainingRegistry.deliverSessionUpdate(child, text(name), null)
                assertTrue(drainingRegistry.markOpened(rootHolder, LoadSessionResponse()))
                assertNotNull(rootHolder.deliverEarly(parentOf(childOperations)))
                val opening = notifyEntered.await()

                val failing = launch { drainingRegistry.failRootTree(rootHolder, IllegalStateException("load failed")) }
                // The cascade has cancelled the opening, and hands the queue on while the opening is still in notify.
                gated.entered.await()
                releaseNotify.complete(Unit)
                opening.join()
                gated.release()
                failing.join()

                assertEquals(listOf<SessionUpdate>(text("first")), childUpdates.value)
                assertEquals(listOf<Pair<SessionId, SessionUpdate>>(child to text("second"), child to text("third")), gated.handedOn)
            } finally {
                releaseNotify.complete(Unit)
            }
        }
    }

    /**
     * Opens [root] in [registry] without a replay, with the subagent [child] announced before the answer and set up
     * with [childOperations], [history] queued for [child] before its opened marker and [liveUpdate], if any, after
     * it. Returns the holders of both; the root's has completed, the child's opening is started but hasn't run.
     */
    private suspend fun openRootWithChild(
        call: ClientSessionRegistry.OpeningCall,
        childOperations: ClientSessionOperations,
        liveUpdate: SessionUpdate? = null,
        history: List<SessionUpdate> = emptyList(),
        registry: ClientSessionRegistry = this.registry,
    ): Pair<RootSessionHolder, SubagentSessionHolder> {
        val rootHolder = registry.claimBeforeRequest(call, root, replayRequested = false, parameters)
        registry.deliverSessionUpdate(root, announce(child), null)
        val childHolder = assertNotNull(registry.childOrNull(rootHolder, child))
        for (update in history) registry.deliverSessionUpdate(child, update, null)
        assertTrue(registry.markOpened(rootHolder, LoadSessionResponse()))
        if (liveUpdate != null) registry.deliverSessionUpdate(child, liveUpdate, null)

        val rootSession = rootSession(protocol, rootHolder, parameters, parentOf(childOperations))
        rootHolder.completeOpening(rootSession, rootHolder.drainHistory(rootSession))
        return rootHolder to childHolder
    }

    /**
     * Removes [root]'s tree as a successful close does, and returns the ids that left the session map.
     */
    private suspend fun ClientSessionRegistry.removeTree(root: RootSessionHolder): Set<SessionId> =
        detachSessionTree(root).also { settleSessionTree(it) }.removedIds

    /**
     * Asserts that [id] left the session map, so an opening can claim it as a root: the probe's call then fails, which
     * fails its root and removes it again.
     */
    private suspend fun assertClaimable(id: SessionId, message: String) {
        val probe = IllegalStateException("probe")
        val thrown = runCatching {
            registry.withOpeningCall<Unit> { call ->
                registry.claimBeforeRequest(call, id, replayRequested = true, parameters)
                throw probe
            }
        }.exceptionOrNull()
        assertSame(probe, thrown, message)
    }

    /**
     * Returns `cancelled` if a permission request of [holder] would be answered `cancelled` without reaching the app.
     */
    private suspend fun answerOf(holder: SubagentSessionHolder): String =
        holder.permissions.answerUnlessCancelled({ "cancelled" }) { "answered" }

    /**
     * Root operations that set each subagent up with [childOperations].
     */
    private fun parentOf(childOperations: ClientSessionOperations) = object : ClientSessionOperations by Recorder(), SubagentOperations {
        override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations = childOperations
    }

    /**
     * A registry whose handler for unconnected updates holds a drain at [gate], completing [entered], until [release],
     * and records in [handedOn] each update it has handed on.
     */
    private inner class GatedRegistry(gate: SessionUpdate, subagentOpeningScope: CoroutineScope = openingScope) {
        val entered = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()
        val handedOn = mutableListOf<Pair<SessionId, SessionUpdate>>()
        val registry = ClientSessionRegistry({ id, update, _ ->
            if (update == gate) {
                entered.complete(Unit)
                released.await()
            }
            handedOn += id to update
        }, protocol, subagentOpeningScope)

        fun release() {
            released.complete(Unit)
        }

        /**
         * Runs [block] in an opening call of [registry], and releases the gate before the call ends, whose end may
         * drain queues too.
         */
        suspend fun <T> withOpeningCall(block: suspend (ClientSessionRegistry.OpeningCall) -> T): T =
            registry.withOpeningCall { call ->
                try {
                    block(call)
                } finally {
                    release()
                }
            }
    }

    private suspend fun assertClosed(session: ClientSubagentSession) {
        val failure = runCatching { session.cancel() }.exceptionOrNull()
        assertEquals("Subagent session ${session.sessionId} is closed", failure?.message)
    }

    private companion object {
        fun text(value: String) = SessionUpdate.AgentMessageChunk(ContentBlock.Text(value))

        fun announce(id: SessionId) = SessionUpdate.SubagentUpdate(id)
    }
}
