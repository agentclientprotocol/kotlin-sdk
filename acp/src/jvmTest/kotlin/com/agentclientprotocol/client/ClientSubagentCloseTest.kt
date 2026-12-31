@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CloseSessionResponse
import com.agentclientprotocol.model.CompleteElicitationNotification
import com.agentclientprotocol.model.CreateElicitationRequest
import com.agentclientprotocol.model.ElicitationAction
import com.agentclientprotocol.model.ElicitationId
import com.agentclientprotocol.model.ElicitationMode
import com.agentclientprotocol.model.ElicitationScope
import com.agentclientprotocol.model.ReadTextFileRequest
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.ProtocolOptions
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcResponse
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Closing a v1 root session closes its subagents with it: their permission requests are answered `cancelled` when
 * the close starts, and the whole tree is removed after a successful response. A close acts only on its own session:
 * once that is closed, or failed to open, nothing is sent for its id again. The tests play the agent on a scripted
 * transport, so they control the exact wire order, and they hold the app's calls on deferreds to pin each race.
 */
class ClientSubagentCloseTest {
    private val parameters = SessionCreationParameters(cwd = "/root", mcpServers = emptyList())

    private val root = SessionId("root")
    private val child = SessionId("child")
    private val grandchild = SessionId("grandchild")

    @Test
    fun `close answers the permission requests of every subagent, also of those announced while it runs, and removes them all`() =
        withScriptedClient { c ->
            val world = SubagentWorld()
            val late = SessionId("late")
            val lateGrandchild = SessionId("late-grandchild")
            world.configure = { operations -> if (operations.id != root) operations.answerPermission = { awaitCancellation() } }
            val session = openLive(c, root, world)
            c.agent.sendUpdate(root, announce(child))
            c.agent.sendUpdate(child, announce(grandchild))
            val subagents = listOf(child, grandchild)
            val pending = subagents.map { id -> c.agent.sendRequest(PERMISSION, permissionRequest(id, "pending-$id")) }
            for (id in subagents) world.awaitOperations(id).awaitPermissionRequests(1)

            val closing = async { session.close() }
            val request = c.agent.receiveRequest(CLOSE.methodName)
            for (permission in pending) assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(permission)))

            // A request between the close request and its response is answered without reaching the app.
            for (id in subagents) {
                val later = c.agent.sendRequest(PERMISSION, permissionRequest(id, "later-$id"))
                assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(later)), "$id")
                assertEquals(1, world.awaitOperations(id).permissionRequests.value.size, "$id")
            }
            // So is one of a subagent announced after the start of the close had answered the requests it knew.
            c.agent.sendUpdate(root, announce(late))
            c.agent.sendUpdate(child, announce(lateGrandchild))
            for (id in listOf(late, lateGrandchild)) {
                world.awaitOperations(id).awaitEvent(TreeOperations.SETUP)
                val permission = c.agent.sendRequest(PERMISSION, permissionRequest(id, "late-$id"))
                assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(permission)), "$id")
                assertTrue(world.awaitOperations(id).permissionRequests.value.isEmpty(), "$id: the request doesn't reach the app")
            }

            c.agent.answer(request, CLOSE.responseSerializer, CloseSessionResponse())
            closing.await()

            // The removal includes the subagents registered while the close ran.
            for (id in listOf(late, lateGrandchild)) {
                c.agent.sendUpdate(id, text("after-$id"))
                c.unconnected.await(id, text("after-$id"))
            }
            assertEquals(listOf(child, late), session.subagents.map { it.sessionId })
            assertReloadRegisters(c, root to child, child to grandchild, root to late, child to lateGrandchild)
        }

    @Test
    fun `after a successful close the tree is unconnected and the closed subagents keep their values`() = withScriptedClient { c ->
        val world = SubagentWorld()
        val other = SessionId("other")
        val otherSession = openLive(c, other, world)
        val session = openLive(c, root, world)
        c.agent.sendUpdate(root, announce(child, title = "child", capabilities = CANCEL_GRANT, state = StateUpdate.Running()))
        c.agent.sendUpdate(child, announce(grandchild, title = "grandchild"))
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(grandchild, "/file"))))
        world.awaitOperations(root).awaitEvents(2)
        world.awaitOperations(child).awaitEvents(2)
        val tree = listOf(root, child, grandchild)
        val eventsBefore = tree.associateWith { world.awaitOperations(it).events.value }
        val subagents = session.subagents
        val childSession = subagents.single()
        assertTrue(childSession.canCancel)

        closeSession(c, session)

        for (id in tree) {
            c.agent.sendUpdate(id, text("after-$id"))
            c.unconnected.await(id, text("after-$id"))
            assertIs<JsonRpcErrorResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))), "$id")
        }
        for ((id, events) in eventsBefore) assertEquals(events, world.awaitOperations(id).events.value, "$id gets no more calls")

        assertEquals(subagents, session.subagents)
        assertEquals(listOf(grandchild), childSession.subagents.map { it.sessionId })
        assertEquals("child", childSession.title)
        assertEquals(StateUpdate.Running(), childSession.state)
        assertEquals("grandchild", childSession.subagents.single().title)
        assertFalse(childSession.canCancel)
        assertFailsWith<IllegalStateException> { childSession.cancel() }
        // Notifications go out in call order, so the first session/cancel after the failed call is the other session's.
        otherSession.cancel()
        assertEquals(other, cancelledSessionId(c.agent), "the closed subagent sent no session/cancel")

        assertReloadRegisters(c, root to child, child to grandchild)
    }

    @Test
    fun `close fails the subagents that have not finished opening and hands their queues to the global handler`() = withScriptedClient { c ->
        val world = SubagentWorld()
        val inNotify = SessionId("in-notify")         // still in its notify, before its marker
        val beforeSwitch = SessionId("before-switch") // has its marker and waits for its parent to complete
        val notSetUp = SessionId("not-set-up")        // announced behind the blocked notify
        val inFactory = SessionId("in-factory")       // its createSubagentOperations runs while close() runs
        val blocking = text("blocking")
        val notifyEntered = CompletableDeferred<Unit>()
        val notifyCancelled = CompletableDeferred<Throwable>()
        val releaseNotify = CompletableDeferred<Unit>()
        val factoryEntered = CompletableDeferred<Unit>()
        val releaseFactory = CompletableDeferred<Unit>()
        world.configure = { operations ->
            when (operations.id) {
                inNotify -> operations.onNotify = { event, _ ->
                    if (event is SessionEvent.Update && event.update == blocking) {
                        notifyEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (ce: CancellationException) {
                            notifyCancelled.complete(ce)
                            /*
                             * Returns only when the test lets it, after the close has returned, and returns normally, as
                             * an app that swallows the cancellation does. The opening must still take no further item.
                             */
                            withContext(NonCancellable) { releaseNotify.await() }
                        }
                    }
                }
                root -> operations.createChild = { id ->
                    if (id == inFactory) {
                        factoryEntered.complete(Unit)
                        releaseFactory.await()
                    }
                    world.create(id)
                }
            }
        }

        val open = async { c.client.loadSession(root, parameters, world.root(root)) }
        val load = c.agent.receiveRequest(LOAD.methodName)
        c.agent.sendUpdate(root, announce(inNotify))
        c.agent.sendUpdate(inNotify, announce(beforeSwitch))
        c.agent.sendUpdate(inNotify, blocking)
        loadResponse(c.agent, load)
        val session = open.await()
        notifyEntered.await()
        world.awaitOperations(beforeSwitch).awaitEvent(TreeOperations.SETUP)

        c.agent.sendUpdate(inNotify, announce(notSetUp))
        c.agent.sendUpdate(notSetUp, text("not-set-up-queued"))
        c.agent.sendUpdate(beforeSwitch, text("before-switch-queued"))
        c.agent.sendUpdate(root, announce(inFactory))
        factoryEntered.await()
        c.agent.sendUpdate(inFactory, text("in-factory-queued"))
        val unfinished = listOf(inNotify, beforeSwitch, notSetUp, inFactory)
        val reads = unfinished.associateWith { c.agent.sendRequest(READ, ReadTextFileRequest(it, "/file")) }
        c.agent.awaitHandled()
        for (read in reads.values) assertNull(c.agent.responseOrNull(read), "a request waits until its subagent has opened")

        /*
         * The removal cancels the openings of the first two, which wait in the app's notify and for the parent, and
         * returns without waiting for them: the cancelled notify is held until the close has returned.
         */
        closeSession(c, session)

        assertIs<CancellationException>(notifyCancelled.await())
        // The close's start ended the requests waiting for the subagents.
        for ((id, read) in reads) {
            val failure = assertIs<JsonRpcErrorResponse>(c.agent.awaitResponse(read), "$id")
            assertEquals(JsonRpcErrorCode.CANCELLED.code, failure.error.code, "$id")
        }
        c.unconnected.await(inNotify, announce(notSetUp))
        c.unconnected.await(notSetUp, text("not-set-up-queued"))
        c.unconnected.await(beforeSwitch, text("before-switch-queued"))
        c.unconnected.await(inFactory, text("in-factory-queued"))
        releaseNotify.complete(Unit)
        val inNotifyOperations = world.awaitOperations(inNotify)
        inNotifyOperations.awaitEvent(blocking)
        assertFalse(TreeOperations.SETUP in inNotifyOperations.events.value, "the stopped opening takes no item after its notify returns")

        // The factory returns after the close: the subagent is dropped and its id stays free.
        releaseFactory.complete(Unit)
        world.awaitOperations(root).awaitEvent(announce(inFactory))
        assertEquals(listOf(inNotify), session.subagents.map { it.sessionId })
        c.agent.sendUpdate(inFactory, text("in-factory-after"))
        c.unconnected.await(inFactory, text("in-factory-after"))

        assertReloadRegisters(c, root to inNotify, inNotify to beforeSwitch, inNotify to notSetUp, root to inFactory)
    }

    @Test
    fun `a close started in another coroutine from a subagent's notify cancels that notify without waiting for it`() {
        /*
         * Two ways an app hands the close to a scope of its own: keeping the elements of the call's context without
         * waiting for the close, or in a fresh context, neither the job nor the elements of the opening, and awaiting it.
         */
        for (copiesContext in listOf(true, false)) withScriptedClient { c ->
            val world = SubagentWorld()
            val rootSession = CompletableDeferred<ClientSession>()
            val closing = CompletableDeferred<Deferred<CloseSessionResponse>>()
            val notifyCancelled = CompletableDeferred<Unit>()
            val releaseNotify = CompletableDeferred<Unit>()
            val appScope: CoroutineScope = this
            world.configure = { operations ->
                if (operations.id == child) operations.onNotify = { event, _ ->
                    if (event is SessionEvent.Setup) {
                        val context = if (copiesContext) currentCoroutineContext().minusKey(Job) else EmptyCoroutineContext
                        val close = appScope.async(context) { rootSession.await().close() }
                        closing.complete(close)
                        try {
                            if (copiesContext) awaitCancellation() else close.await()
                        } catch (ce: CancellationException) {
                            notifyCancelled.complete(Unit)
                            // Holds the cancelled opening in its notify; the close doesn't wait for it.
                            withContext(NonCancellable) { releaseNotify.await() }
                            throw ce
                        }
                    }
                }
            }
            rootSession.complete(openLive(c, root, world))
            c.agent.sendUpdate(root, announce(child))
            c.agent.answer(c.agent.receiveRequest(CLOSE.methodName), CLOSE.responseSerializer, CloseSessionResponse())

            val variant = "copies context: $copiesContext"
            assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { closing.await().await() }, variant)
            notifyCancelled.await()
            assertFailsWith<IllegalStateException>(variant) { c.client.getSession(root) }
            c.agent.sendUpdate(child, text("after"))
            c.unconnected.await(child, text("after"))
            releaseNotify.complete(Unit)
        }
    }

    @Test
    fun `a close that a subagent's own notify starts finishes, also under a replaced job`() {
        val variants = listOf<Pair<String, suspend (CoroutineScope, suspend () -> CloseSessionResponse) -> CloseSessionResponse>>(
            "directly" to { _, close -> close() },
            "NonCancellable" to { _, close -> withContext(NonCancellable) { close() } },
            "the context of another scope" to { appScope, close -> withContext(appScope.coroutineContext) { close() } },
            "a new job" to { _, close -> withContext(Job()) { close() } },
        )
        for ((variant, closeIn) in variants) withScriptedClient { c ->
            val world = SubagentWorld()
            val rootSession = CompletableDeferred<ClientSession>()
            val closed = CompletableDeferred<Result<CloseSessionResponse>>()
            val appScope: CoroutineScope = this
            world.configure = { operations ->
                if (operations.id == child) operations.onNotify = { event, _ ->
                    /*
                     * A subagent's marker is delivered by its opening, before the subagent has finished opening. Under
                     * a replaced job, the opening waits for the close without reacting to the cancellation of its own.
                     */
                    if (event is SessionEvent.Setup) {
                        closed.complete(runCatching { closeIn(appScope) { rootSession.await().close() } })
                    }
                }
            }
            rootSession.complete(openLive(c, root, world))
            c.agent.sendUpdate(root, announce(child))
            c.agent.answer(c.agent.receiveRequest(CLOSE.methodName), CLOSE.responseSerializer, CloseSessionResponse())

            assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { closed.await() }.getOrThrow(), variant)
            for (id in listOf(root, child)) {
                c.agent.sendUpdate(id, text("after-$id"))
                c.unconnected.await(id, text("after-$id"))
            }
        }
    }

    @Test
    fun `two roots that close each other from their subagents' notify under NonCancellable both finish`() = withScriptedClient { c ->
        val world = SubagentWorld()
        val otherRoot = SessionId("other-root")
        val otherChild = SessionId("other-child")
        val sessions = mapOf(root to CompletableDeferred<ClientSession>(), otherRoot to CompletableDeferred())
        val closes = mapOf(child to CompletableDeferred<Result<CloseSessionResponse>>(), otherChild to CompletableDeferred())
        // Each subagent's notify closes the other root, and waits for that close without reacting to cancellation.
        val closedBy = mapOf(child to otherRoot, otherChild to root)
        world.configure = { operations ->
            val target = closedBy[operations.id]
            if (target != null) operations.onNotify = { event, _ ->
                if (event is SessionEvent.Setup) {
                    closes.getValue(operations.id).complete(
                        runCatching { withContext(NonCancellable) { sessions.getValue(target).await().close() } },
                    )
                }
            }
        }
        sessions.getValue(root).complete(openLive(c, root, world))
        sessions.getValue(otherRoot).complete(openLive(c, otherRoot, world))
        c.agent.sendUpdate(root, announce(child))
        c.agent.sendUpdate(otherRoot, announce(otherChild))
        // Both closes are sent before either is answered, so neither removal stops the other subagent before its close.
        val requests = List(2) { c.agent.receiveRequest(CLOSE.methodName) }
        for (request in requests) c.agent.answer(request, CLOSE.responseSerializer, CloseSessionResponse())

        for ((id, closed) in closes) assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { closed.await() }.getOrThrow(), "$id")
        for (id in listOf(root, child, otherRoot, otherChild)) {
            c.agent.sendUpdate(id, text("after-$id"))
            c.unconnected.await(id, text("after-$id"))
        }
    }

    @Test
    fun `an update that arrives after the close response reaches no session of the tree, even before close returns`() {
        val caller = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            withScriptedClient { c ->
                val world = SubagentWorld()
                val session = openLive(c, root, world)
                c.agent.sendUpdate(root, announce(child))
                assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(child, "/file"))))

                val closing = async(caller) { session.close() }
                val request = c.agent.receiveRequest(CLOSE.methodName)
                // Blocks the caller's only thread, so close() can't resume after its response until the test lets it.
                val releaseCaller = CountDownLatch(1)
                val callerBlocked = CompletableDeferred<Unit>()
                launch(caller) {
                    callerBlocked.complete(Unit)
                    releaseCaller.await()
                }
                // Released on failure too: the connection's scope waits for the close.
                try {
                    callerBlocked.await()
                    c.agent.answer(request, CLOSE.responseSerializer, CloseSessionResponse())
                    for (id in listOf(root, child)) c.agent.sendUpdate(id, text("late-$id"))

                    for (id in listOf(root, child)) {
                        c.unconnected.await(id, text("late-$id"))
                        assertFalse(text("late-$id") in world.awaitOperations(id).events.value, "$id")
                    }
                    assertFalse(closing.isCompleted, "the updates were handled before close() resumed")
                } finally {
                    releaseCaller.countDown()
                }
                assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { closing.await() })
            }
        } finally {
            caller.close()
        }
    }

    @Test
    fun `a cancelled close that the agent answers while the client waits for the cancel's answer removes the tree`() =
        withScriptedClient(options = ProtocolOptions(gracefulRequestCancellationTimeout = 60.seconds)) { c ->
            val world = SubagentWorld()
            val session = openLive(c, root, world)
            c.agent.sendUpdate(root, announce(child, capabilities = CANCEL_GRANT))
            assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(child, "/file"))))
            val childSession = session.subagents.single()
            assertTrue(childSession.canCancel)

            val closing = async { session.close() }
            val request = c.agent.receiveRequest(CLOSE.methodName)
            closing.cancel()
            // Sent before the cancelled call starts to wait for the agent's answer.
            c.agent.receiveNotification(AcpMethod.MetaMethods.CancelRequest.methodName)
            c.agent.answer(request, CLOSE.responseSerializer, CloseSessionResponse())
            withTimeout(5.seconds) { closing.join() }
            assertTrue(closing.isCancelled)

            // The cancelled call still detached the tree and closed the subagents.
            for (id in listOf(root, child)) {
                c.agent.sendUpdate(id, text("after-$id"))
                c.unconnected.await(id, text("after-$id"))
            }
            assertFailsWith<IllegalStateException> { c.client.getSession(root) }
            assertFalse(childSession.canCancel)
            assertFailsWith<IllegalStateException> { childSession.cancel() }

            assertReloadRegisters(c, root to child)
        }

    @Test
    fun `a cancelled close that the agent answers with an error leaves the tree, and a later close removes it`() =
        withScriptedClient(options = ProtocolOptions(gracefulRequestCancellationTimeout = 60.seconds)) { c ->
            val world = SubagentWorld()
            val session = openLive(c, root, world)
            c.agent.sendUpdate(root, announce(child, capabilities = CANCEL_GRANT))
            assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(child, "/file"))))
            val childSession = session.subagents.single()

            val closing = async { session.close() }
            val request = c.agent.receiveRequest(CLOSE.methodName)
            closing.cancel()
            c.agent.receiveNotification(AcpMethod.MetaMethods.CancelRequest.methodName)
            c.agent.fail(request, JsonRpcErrorCode.CANCELLED)
            withTimeout(5.seconds) { closing.join() }
            assertTrue(closing.isCancelled)

            for (id in listOf(root, child)) {
                c.agent.sendUpdate(id, text("after-$id"))
                world.awaitOperations(id).awaitEvent(text("after-$id"))
            }
            assertTrue(childSession.canCancel)
            assertSame(session, c.client.getSession(root))
            assertTrue(c.unconnected.value.isEmpty(), "nothing is unconnected, got ${c.unconnected.value}")

            closeSession(c, session)
            for (id in listOf(root, child)) {
                c.agent.sendUpdate(id, text("closed-$id"))
                c.unconnected.await(id, text("closed-$id"))
            }
            assertFalse(childSession.canCancel)
        }

    @Test
    fun `a close that a subagent's own notify starts keeps its response while the close's drain suspends`() {
        val queued = text("queued")
        val drainEntered = CompletableDeferred<Unit>()
        val releaseDrain = CompletableDeferred<Unit>()
        withScriptedClient(onUnconnected = { _, update ->
            if (update == queued) {
                drainEntered.complete(Unit)
                releaseDrain.await()
            }
        }) { c ->
            val world = SubagentWorld()
            val rootSession = CompletableDeferred<ClientSession>()
            val startClose = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Result<CloseSessionResponse>>()
            world.configure = { operations ->
                if (operations.id == child) operations.onNotify = { event, _ ->
                    if (event is SessionEvent.Setup) {
                        startClose.await()
                        closed.complete(runCatching { rootSession.await().close() })
                    }
                }
            }
            rootSession.complete(openLive(c, root, world))
            c.agent.sendUpdate(root, announce(child))
            // Registered behind the child's marker, so the close fails it and drains its queue after cancelling the child.
            c.agent.sendUpdate(child, announce(grandchild))
            c.agent.sendUpdate(grandchild, queued)
            c.agent.awaitHandled()
            startClose.complete(Unit)

            c.agent.answer(c.agent.receiveRequest(CLOSE.methodName), CLOSE.responseSerializer, CloseSessionResponse())
            try {
                withTimeout(5.seconds) { drainEntered.await() }
            } finally {
                releaseDrain.complete(Unit)
            }
            assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { closed.await() }.getOrThrow())
        }
    }

    @Test
    fun `after a failed close the tree stays and keeps delivering, and its requests stay ended`() = withScriptedClient { c ->
        val world = SubagentWorld()
        val session = openLive(c, root, world)
        c.agent.sendUpdate(root, announce(child))
        c.agent.sendUpdate(child, announce(grandchild))
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(grandchild, "/file"))))

        val closing = async { runCatching { session.close() } }
        c.agent.fail(c.agent.receiveRequest(CLOSE.methodName))
        assertTrue(closing.await().isFailure)

        for (id in listOf(root, child, grandchild)) {
            c.agent.sendUpdate(id, text("after-$id"))
            world.awaitOperations(id).awaitEvent(text("after-$id"))
            // Not `-32002`: the client still knows the session, but its close ended its requests.
            val read = assertIs<JsonRpcErrorResponse>(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))))
            assertEquals(JsonRpcErrorCode.CANCELLED.code, read.error.code, "$id")
        }
        for (id in listOf(child, grandchild)) {
            val permission = c.agent.sendRequest(PERMISSION, permissionRequest(id, "after-$id"))
            assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(permission)), "$id")
            assertTrue(world.awaitOperations(id).permissionRequests.value.isEmpty(), "$id")
        }
        assertEquals(listOf(child), session.subagents.map { it.sessionId })
        assertTrue(c.unconnected.value.isEmpty(), "nothing is unconnected, got ${c.unconnected.value}")

        // The root stays closing, so a subagent announced after the failed close is cancelled too.
        val late = SessionId("late")
        c.agent.sendUpdate(root, announce(late))
        world.awaitOperations(late).awaitEvent(TreeOperations.SETUP)
        assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(c.agent.sendRequest(PERMISSION, permissionRequest(late, "late")))))
        assertTrue(world.awaitOperations(late).permissionRequests.value.isEmpty())

        // A retry sends the close again and removes the tree.
        closeSession(c, session)
        for (id in listOf(root, child, grandchild, late)) {
            c.agent.sendUpdate(id, text("closed-$id"))
            c.unconnected.await(id, text("closed-$id"))
        }
    }

    @Test
    fun `a close answered with resource not found counts as a successful close, and one answered with another error fails`() {
        for (code in listOf(JsonRpcErrorCode.RESOURCE_NOT_FOUND, JsonRpcErrorCode.INVALID_PARAMS)) withScriptedClient { c ->
            val world = SubagentWorld()
            val session = openLive(c, root, world)
            c.agent.sendUpdate(root, announce(child))
            world.awaitOperations(child).awaitEvent(TreeOperations.SETUP)

            val closing = async { runCatching { session.close() } }
            c.agent.fail(c.agent.receiveRequest(CLOSE.methodName), code)
            val result = withTimeout(5.seconds) { closing.await() }

            if (code == JsonRpcErrorCode.RESOURCE_NOT_FOUND) {
                assertEquals(CloseSessionResponse(), result.getOrThrow())
                for (id in listOf(root, child)) {
                    c.agent.sendUpdate(id, text("after-$id"))
                    c.unconnected.await(id, text("after-$id"))
                }
                assertReloadRegisters(c, root to child)
            } else {
                assertIs<AcpExpectedError>(result.exceptionOrNull())
                assertSame(session, c.client.getSession(root))
                for (id in listOf(root, child)) {
                    c.agent.sendUpdate(id, text("after-$id"))
                    world.awaitOperations(id).awaitEvent(text("after-$id"))
                }
                assertTrue(c.unconnected.value.isEmpty(), "nothing is unconnected, got ${c.unconnected.value}")
            }
        }
    }

    @Test
    fun `a second close sends nothing, also after the id was opened again, and leaves the new session working`() = withScriptedClient { c ->
        val first = openLive(c, root, SubagentWorld())
        closeSession(c, first)
        assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { first.close() }, "a second close while the id is free")
        c.agent.assertNoRequest()

        val world = SubagentWorld()
        val second = openLive(c, root, world)
        c.agent.sendUpdate(root, announce(child))
        world.awaitOperations(child).awaitEvent(TreeOperations.SETUP)

        assertEquals(CloseSessionResponse(), withTimeout(5.seconds) { first.close() })
        c.agent.assertNoRequest()

        // The new session and its subagent still get their permission requests, requests and updates.
        for (id in listOf(root, child)) {
            val permission = c.agent.sendRequest(PERMISSION, permissionRequest(id, "after-$id"))
            assertEquals(TreeOperations.ALLOWED, decodePermission(c.agent.awaitResponse(permission)), "$id")
            assertEquals(1, world.awaitOperations(id).permissionRequests.value.size, "$id")
            val read = decode(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))), READ.responseSerializer)
            assertEquals("$id in $id", read.content)
            c.agent.sendUpdate(id, text("after-$id"))
            world.awaitOperations(id).awaitEvent(text("after-$id"))
        }
        assertSame(second, c.client.getSession(root))
        assertTrue(c.unconnected.value.isEmpty(), "nothing is unconnected, got ${c.unconnected.value}")

        // The new session's own close still goes out.
        closeSession(c, second)
    }

    @Test
    fun `two closes in flight both send and the second removal leaves the id free`() = withScriptedClient { c ->
        val session = openLive(c, root, SubagentWorld())

        val firstClose = async { session.close() }
        val firstRequest = c.agent.receiveRequest(CLOSE.methodName)
        val secondClose = async { session.close() }
        val secondRequest = c.agent.receiveRequest(CLOSE.methodName)
        c.agent.answer(firstRequest, CLOSE.responseSerializer, CloseSessionResponse())
        withTimeout(5.seconds) { firstClose.await() }
        c.agent.answer(secondRequest, CLOSE.responseSerializer, CloseSessionResponse())
        withTimeout(5.seconds) { secondClose.await() }

        c.agent.sendUpdate(root, text("after"))
        c.unconnected.await(root, text("after"))
        assertReloadRegisters(c, root to child)
    }

    @Test
    fun `a close while the failed opening's queue drains throws and sends nothing`() {
        val queued = text("queued")
        val drainEntered = CompletableDeferred<Unit>()
        val releaseDrain = CompletableDeferred<Unit>()
        withScriptedClient(onUnconnected = { _, update ->
            if (update == queued) {
                drainEntered.complete(Unit)
                releaseDrain.await()
            }
        }) { c ->
            val world = SubagentWorld()
            val captured = CompletableDeferred<ClientSession>()
            val queuedBehindMarker = CompletableDeferred<Unit>()
            world.configure = { operations ->
                operations.onNotify = { event, _ ->
                    if (event is SessionEvent.Setup) {
                        captured.complete(currentCoroutineContext().clientSession)
                        queuedBehindMarker.await()
                        error("the opening fails")
                    }
                }
            }
            val opening = async { runCatching { c.client.loadSession(root, parameters, world.root(root)) } }
            loadResponse(c.agent, c.agent.receiveRequest(LOAD.methodName))
            val session = withTimeout(5.seconds) { captured.await() }
            c.agent.sendUpdate(root, queued)
            c.agent.awaitHandled()
            queuedBehindMarker.complete(Unit)

            // The failed root's cascade holds the drain of its queue in the global handler.
            try {
                withTimeout(5.seconds) { drainEntered.await() }
                val failure = assertFailsWith<IllegalStateException> { withTimeout(5.seconds) { session.close() } }
                assertEquals("Session $root failed to open and can't be closed", failure.message)
                c.agent.assertNoRequest()
            } finally {
                releaseDrain.complete(Unit)
            }
            assertTrue(opening.await().isFailure)
            val afterCascade = assertFailsWith<IllegalStateException> { withTimeout(5.seconds) { session.close() } }
            assertEquals("Session $root failed to open and can't be closed", afterCascade.message, "once its tree is gone")
            c.agent.assertNoRequest()
        }
    }

    @Test
    fun `close removes the elicitation entries of the subagents' ids`() = withScriptedClient { c ->
        val world = SubagentWorld()
        world.configure = { operations -> operations.elicitationAction = ElicitationAction.Accept() }
        val session = openLive(c, root, world)
        c.agent.sendUpdate(root, announce(child))
        val before = ElicitationId("before-close")
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(ELICITATION, urlElicitation(child, before))))

        closeSession(c, session)

        val reloaded = SubagentWorld()
        reloaded.configure = { operations -> operations.elicitationAction = ElicitationAction.Accept() }
        val retry = async { c.client.loadSession(root, parameters, reloaded.root(root)) }
        val load = c.agent.receiveRequest(LOAD.methodName)
        c.agent.sendUpdate(root, announce(child))
        loadResponse(c.agent, load)
        retry.await()
        val after = ElicitationId("after-reload")
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(ELICITATION, urlElicitation(child, after))))

        for (id in listOf(before, after)) c.agent.sendNotification(AcpMethod.ClientMethods.V1.ElicitationComplete, CompleteElicitationNotification(id))
        val completed = reloaded.awaitOperations(child).completedElicitations
        withTimeout(5.seconds) { completed.first { after in it } }
        assertEquals(listOf(after), completed.value, "the completion of an elicitation before the close reaches nobody")
    }

    @Test
    fun `the connection ending while a subagent's operations are created cancels the setup without failing it`() {
        for (inOpening in listOf(false, true)) withScriptedClient { c ->
            val world = SubagentWorld()
            val target = if (inOpening) grandchild else child
            val factoryJob = CompletableDeferred<Job>()
            val factoryFailure = CompletableDeferred<Throwable>()
            val releaseChild = CompletableDeferred<Unit>()
            world.configure = { operations ->
                if (inOpening && operations.id == child) {
                    // Holds the child's opening at its marker, so the grandchild's announcement is set up by that opening.
                    operations.onNotify = { event, _ -> if (event is SessionEvent.Setup) releaseChild.await() }
                }
                operations.createChild = { id ->
                    if (id == target) {
                        factoryJob.complete(currentCoroutineContext()[Job]!!)
                        try {
                            awaitCancellation()
                        } catch (t: Throwable) {
                            factoryFailure.complete(t)
                            throw t
                        }
                    }
                    world.create(id)
                }
            }
            openLive(c, root, world)
            c.agent.sendUpdate(root, announce(child))
            if (inOpening) {
                c.agent.sendUpdate(child, announce(grandchild))
                c.agent.awaitHandled()
                releaseChild.complete(Unit)
            }
            val setup = factoryJob.await()
            c.agent.sendUpdate(target, text("queued"))
            c.agent.awaitHandled()

            c.protocol.close()

            withTimeout(5.seconds) { setup.join() }
            assertIs<CancellationException>(factoryFailure.await(), "in opening: $inOpening")
            assertTrue(c.unconnected.value.none { it.first == target }, "in opening: $inOpening: a failed setup would hand on its queue")
        }
    }

    private suspend fun CoroutineScope.openLive(c: ScriptedConnection, root: SessionId, world: SubagentWorld): ClientSession =
        openLive(c.client, c.agent, root, world)

    private suspend fun CoroutineScope.closeSession(c: ScriptedConnection, session: ClientSession) {
        val closing = async { session.close() }
        c.agent.answer(c.agent.receiveRequest(CLOSE.methodName), CLOSE.responseSerializer, CloseSessionResponse())
        withTimeout(5.seconds) { closing.await() }
    }

    private suspend fun CoroutineScope.assertReloadRegisters(c: ScriptedConnection, vararg edges: Pair<SessionId, SessionId>) {
        assertReloadRegisters(c.client, c.agent, root, *edges)
    }

    private companion object {
        private val LOAD = AcpMethod.AgentMethods.V1.SessionLoad
        private val CLOSE = AcpMethod.AgentMethods.V1.SessionClose
        private val READ = AcpMethod.ClientMethods.V1.FsReadTextFile
        private val PERMISSION = AcpMethod.ClientMethods.V1.SessionRequestPermission
        private val ELICITATION = AcpMethod.ClientMethods.V1.ElicitationCreate
        private val CANCELLED = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

        private fun urlElicitation(id: SessionId, elicitationId: ElicitationId) =
            CreateElicitationRequest(ElicitationScope.Session(id), ElicitationMode.Url(elicitationId, "https://example.com"), "message")

        private fun decodePermission(response: JsonRpcResponse): RequestPermissionResponse = decode(response, PERMISSION.responseSerializer)
    }
}
