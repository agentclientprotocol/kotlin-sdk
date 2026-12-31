@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CloseSessionResponse
import com.agentclientprotocol.model.CompleteElicitationNotification
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.CreateElicitationRequest
import com.agentclientprotocol.model.CreateTerminalRequest
import com.agentclientprotocol.model.ElicitationAction
import com.agentclientprotocol.model.ElicitationId
import com.agentclientprotocol.model.ElicitationMode
import com.agentclientprotocol.model.ElicitationScope
import com.agentclientprotocol.model.ModelId
import com.agentclientprotocol.model.PromptResponse
import com.agentclientprotocol.model.ReadTextFileRequest
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigOptionValue
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.StopReason
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcResponse
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.rpc.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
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
 * `ClientSession.forget()` drops a v1 root session's tree in the client without a request, as a successful close
 * does, so its id can be opened again. The forgotten object then sends nothing for the id. The tests play the agent
 * on a scripted transport, so they see every message the client sends.
 */
class ClientSessionForgetTest {
    private val parameters = SessionCreationParameters(cwd = "/root", mcpServers = emptyList())

    private val root = SessionId("root")
    private val child = SessionId("child")
    private val grandchild = SessionId("grandchild")

    @Test
    fun `forget frees the id for a second load or resume and sends nothing`() = withScriptedClient { c ->
        for (opening in knownIdOpenings) {
            val id = SessionId("reopened-$opening")
            val first = open(c, opening, id, SubagentWorld())
            assertFailsWith<IllegalStateException>("$opening: an open id can't be opened again") {
                opening.open(c.client, id, parameters, SubagentWorld())
            }
            c.agent.assertNoRequest()

            first.forget()

            c.agent.assertNoRequest()
            c.agent.assertNoNotification()
            assertFailsWith<IllegalStateException>("$opening") { c.client.getSession(id) }

            val world = SubagentWorld()
            val second = open(c, opening, id, world)
            assertSame(second, c.client.getSession(id), "$opening")
            c.agent.sendUpdate(id, text("after"))
            world.awaitOperations(id).awaitEvent(text("after"))
            val read = decode(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))), READ.responseSerializer)
            assertEquals("$id in $id", read.content, "$opening")
        }
    }

    @Test
    fun `forget answers the tree's permission requests cancelled, and its later requests and updates are unconnected`() =
        withScriptedClient { c ->
            val world = SubagentWorld()
            world.configure = { operations -> operations.answerPermission = { awaitCancellation() } }
            val session = openLive(c.client, c.agent, root, world)
            c.agent.sendUpdate(root, announce(child, capabilities = CANCEL_GRANT))
            c.agent.sendUpdate(child, announce(grandchild))
            val tree = listOf(root, child, grandchild)
            val pending = tree.map { id -> c.agent.sendRequest(PERMISSION, permissionRequest(id, "pending-$id")) }
            for (id in tree) world.awaitOperations(id).awaitPermissionRequests(1)
            val subagents = session.subagents
            val childSession = subagents.single()
            assertTrue(childSession.canCancel)

            session.forget()

            for (permission in pending) assertEquals(CANCELLED, decodePermission(c.agent.awaitResponse(permission)))
            c.agent.assertNoRequest()
            c.agent.assertNoNotification()
            for (id in tree) {
                assertNotFound(id, c.agent.awaitResponse(c.agent.sendRequest(PERMISSION, permissionRequest(id, "later-$id"))))
                assertNotFound(id, c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))))
                c.agent.sendUpdate(id, text("after-$id"))
                c.unconnected.await(id, text("after-$id"))
                assertEquals(1, world.awaitOperations(id).permissionRequests.value.size, "$id")
            }
            assertFalse(childSession.canCancel)
            assertFailsWith<IllegalStateException> { childSession.cancel() }
            assertEquals(subagents, session.subagents)

            assertReloadRegisters(c.client, c.agent, root, root to child, child to grandchild)
        }

    @Test
    fun `close and forget end the running file system, terminal and elicitation handlers of the tree`() {
        for (forget in listOf(false, true)) withScriptedClient { c ->
            val world = SubagentWorld()
            val handlers = BlockedHandlers()
            world.configure = handlers::install
            val session = openLive(c.client, c.agent, root, world)
            c.agent.sendUpdate(root, announce(child))
            world.awaitOperations(child).awaitEvent(TreeOperations.SETUP)
            val requests = listOf(root, child).flatMap { id -> sendSessionRequests(c, id) }
            handlers.awaitEntered(requests.size)

            val closing = if (forget) null else async { session.close() }
            if (forget) session.forget()
            val closeRequest = closing?.let { c.agent.receiveRequest(CLOSE.methodName) }

            // A close answers them before its response arrives.
            for (request in requests) request.assertEnded(c.agent.awaitResponse(request.id), "forget = $forget")
            assertEquals(handlers.entered.value.toSet(), handlers.cancelled.value.toSet(), "forget = $forget: every handler is cancelled")

            closeRequest?.let { c.agent.answer(it, CLOSE.responseSerializer, CloseSessionResponse()) }
            closing?.let { withTimeout(5.seconds) { it.await() } }
        }
    }

    @Test
    fun `a close ends the handlers even if it fails, and answers later requests of the closing tree at once`() =
        withScriptedClient { c ->
            val world = SubagentWorld()
            val handlers = BlockedHandlers()
            world.configure = handlers::install
            val other = SessionId("other")
            val otherWorld = SubagentWorld()
            openLive(c.client, c.agent, other, otherWorld)
            val session = openLive(c.client, c.agent, root, world)
            c.agent.sendUpdate(root, announce(child))
            world.awaitOperations(child).awaitEvent(TreeOperations.SETUP)
            val running = sendSessionRequests(c, root)
            handlers.awaitEntered(running.size)

            val closing = async { runCatching { session.close() } }
            val closeRequest = c.agent.receiveRequest(CLOSE.methodName)
            for (request in running) request.assertEnded(c.agent.awaitResponse(request.id), "running")
            c.agent.fail(closeRequest)
            assertTrue(closing.await().isFailure, "the close fails")

            for (id in listOf(root, child)) {
                for (request in sendSessionRequests(c, id)) request.assertEnded(c.agent.awaitResponse(request.id), "later for $id")
            }
            assertEquals(running.size, handlers.entered.value.size, "the later requests don't reach the app")

            // Another session's requests still reach the app.
            val read = decode(c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(other, "/file"))), READ.responseSerializer)
            assertEquals("$other in $other", read.content)

            // The id stays taken until a forget frees it.
            assertFailsWith<IllegalStateException> { loadWithOperations.open(c.client, root, parameters, SubagentWorld()) }
            session.forget()
            assertNotFound(root, c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(root, "/file"))))
            assertReloadRegisters(c.client, c.agent, root, root to child)
        }

    @Test
    fun `after forget the session's sending methods throw and send nothing, also once the id was opened again`() =
        withScriptedClient { c ->
            val first = openLive(c.client, c.agent, root, SubagentWorld())
            val staleTurn = first.prompt(listOf(ContentBlock.Text("stale")))
            first.forget()

            suspend fun assertAllThrow(stage: String) {
                assertFailsWith<IllegalStateException>("$stage: a flow from before the forget") { staleTurn.toList() }
                assertFailsWith<IllegalStateException>(stage) { first.prompt(listOf(ContentBlock.Text("prompt"))).toList() }
                assertFailsWith<IllegalStateException>(stage) { first.cancel() }
                assertFailsWith<IllegalStateException>(stage) { first.setMode(SessionModeId("mode")) }
                assertFailsWith<IllegalStateException>(stage) { first.setModel(ModelId("model")) }
                assertFailsWith<IllegalStateException>(stage) {
                    first.setConfigOption(SessionConfigId("option"), SessionConfigOptionValue.StringValue("value"))
                }
                val close = assertFailsWith<IllegalStateException>(stage) { first.close() }
                assertEquals("Session $root was forgotten and can't be closed", close.message, stage)
                c.agent.assertNoRequest()
                c.agent.assertNoNotification()
            }

            assertAllThrow("while the id is free")
            val world = SubagentWorld()
            val second = openLive(c.client, c.agent, root, world)
            assertAllThrow("after the id was opened again")

            // A stale forget leaves the new session working.
            first.forget()
            assertSame(second, c.client.getSession(root))
            c.agent.sendUpdate(root, text("after"))
            world.awaitOperations(root).awaitEvent(text("after"))
            assertTrue(c.unconnected.value.isEmpty(), "nothing is unconnected, got ${c.unconnected.value}")
        }

    @Test
    fun `forget from the operations during the opening removes the tree, and the opening returns the forgotten session`() =
        withScriptedClient { c ->
            for (opening in allOpenings) {
                val id = SessionId("forget-in-setup-$opening")
                val world = SubagentWorld()
                val forgetResult = CompletableDeferred<Result<Unit>>()
                world.configure = { operations ->
                    operations.onNotify = { event, session ->
                        if (event is SessionEvent.Setup) forgetResult.complete(runCatching { (session as ClientSession).forget() })
                    }
                }
                val session = open(c, opening, id, world)

                assertTrue(forgetResult.await().isSuccess, "$opening")
                assertFailsWith<IllegalStateException>("$opening") { c.client.getSession(id) }
                c.agent.sendUpdate(id, text("after"))
                c.unconnected.await(id, text("after"))
                assertNotFound(id, c.agent.awaitResponse(c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))))
                val close = assertFailsWith<IllegalStateException>("$opening") { session.close() }
                assertEquals("Session $id was forgotten and can't be closed", close.message, "$opening")
                c.agent.assertNoRequest()
                c.agent.assertNoNotification()
            }
        }

    @Test
    fun `an opening that fails after a forget from its notify hands its queue on, and the session stays forgotten`() =
        withScriptedClient { c ->
            for (cancelled in listOf(false, true)) {
                val id = SessionId("forgotten-then-failed-$cancelled")
                val world = SubagentWorld()
                val forgetNow = CompletableDeferred<Unit>()
                val forgotten = CompletableDeferred<ClientSession>()
                world.configure = { operations ->
                    operations.onNotify = { event, session ->
                        if (event is SessionEvent.Setup) {
                            forgetNow.await()
                            val root = session as ClientSession
                            root.forget()
                            forgotten.complete(root)
                            if (cancelled) awaitCancellation() else throw IllegalStateException("notify failed")
                        }
                    }
                }
                val failing = async { runCatching { loadWithFactory.open(c.client, id, parameters, world) } }
                val request = c.agent.receiveRequest(loadWithFactory.method)
                val read = c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))
                c.agent.awaitHandled()

                loadWithFactory.answer(c.agent, request, id)
                // Queued after the marker, before the forget detaches the root.
                c.agent.sendUpdate(id, text("after-answer"))
                c.agent.awaitHandled()
                forgetNow.complete(Unit)
                val root = forgotten.await()
                if (cancelled) failing.cancel()

                if (!cancelled) assertTrue(failing.await().isFailure, "cancelled = $cancelled: the opening fails")
                // The forget ended the request that waited for the session.
                val error = assertIs<JsonRpcErrorResponse>(c.agent.awaitResponse(read), "cancelled = $cancelled").error
                assertEquals(JsonRpcErrorCode.CANCELLED.code, error.code, "cancelled = $cancelled")
                c.unconnected.await(id, text("after-answer"))

                val close = assertFailsWith<IllegalStateException>("cancelled = $cancelled") { root.close() }
                assertEquals("Session $id was forgotten and can't be closed", close.message, "cancelled = $cancelled")
                c.agent.assertNoRequest()
                c.agent.assertNoNotification()

                // The id is free again.
                val reopened = open(c, loadWithFactory, id, SubagentWorld())
                assertSame(reopened, c.client.getSession(id), "cancelled = $cancelled")
            }
        }

    @Test
    fun `a close in flight keeps its response after a forget, and its removal leaves the reopened session`() =
        withScriptedClient { c ->
            val session = openLive(c.client, c.agent, root, SubagentWorld())
            val closing = async { session.close() }
            val closeRequest = c.agent.receiveRequest(CLOSE.methodName)

            session.forget()
            c.agent.sendUpdate(root, text("forgotten"))
            c.unconnected.await(root, text("forgotten"))
            val world = SubagentWorld()
            val reopened = openLive(c.client, c.agent, root, world)

            val response = CloseSessionResponse(_meta = JsonPrimitive("closed"))
            c.agent.answer(closeRequest, CLOSE.responseSerializer, response)
            assertEquals(response, withTimeout(5.seconds) { closing.await() })

            assertSame(reopened, c.client.getSession(root))
            c.agent.sendUpdate(root, text("after"))
            world.awaitOperations(root).awaitEvent(text("after"))
            assertFailsWith<IllegalStateException> { session.close() }
            c.agent.assertNoRequest()
        }

    @Test
    fun `forget does nothing for a session that is forgotten, closed or failed to open`() = withScriptedClient { c ->
        val forgotten = openLive(c.client, c.agent, root, SubagentWorld())
        forgotten.forget()
        forgotten.forget()
        c.agent.assertNoRequest()

        // A closed session stays closed: its close still returns an empty response at once.
        val closed = openLive(c.client, c.agent, root, SubagentWorld())
        val closing = async { closed.close() }
        c.agent.answer(c.agent.receiveRequest(CLOSE.methodName), CLOSE.responseSerializer, CloseSessionResponse())
        withTimeout(5.seconds) { closing.await() }
        closed.forget()
        assertEquals(CloseSessionResponse(), closed.close())
        c.agent.assertNoRequest()

        // A session whose opening failed stays failed.
        val world = SubagentWorld()
        val captured = CompletableDeferred<ClientSession>()
        world.configure = { operations ->
            operations.onNotify = { event, session ->
                if (event is SessionEvent.Setup) {
                    captured.complete(session as ClientSession)
                    error("the opening fails")
                }
            }
        }
        val opening = async { runCatching { loadWithFactory.open(c.client, root, parameters, world) } }
        loadWithFactory.answer(c.agent, c.agent.receiveRequest(loadWithFactory.method), root)
        assertTrue(opening.await().isFailure)
        val failed = captured.await()
        failed.forget()
        val close = assertFailsWith<IllegalStateException> { failed.close() }
        assertEquals("Session $root failed to open and can't be closed", close.message)
        c.agent.assertNoRequest()
        c.agent.assertNoNotification()
    }

    @Test
    fun `a turn in flight gets no updates after forget and ends with the agent's response`() = withScriptedClient { c ->
        val session = openLive(c.client, c.agent, root, SubagentWorld())
        val events = Channel<Event>(Channel.UNLIMITED)
        val turn = async { session.prompt(listOf(ContentBlock.Text("go"))).collect { events.send(it) } }
        val promptRequest = c.agent.receiveRequest(PROMPT.methodName)
        c.agent.sendUpdate(root, text("before"))
        assertEquals(text("before"), assertIs<Event.SessionUpdateEvent>(withTimeout(5.seconds) { events.receive() }).update)

        session.forget()
        c.agent.assertNoNotification()
        c.agent.sendUpdate(root, text("after"))
        c.unconnected.await(root, text("after"))

        val response = PromptResponse(StopReason.END_TURN)
        c.agent.answer(promptRequest, PROMPT.responseSerializer, response)
        withTimeout(5.seconds) { turn.await() }
        assertEquals(response, assertIs<Event.PromptResponseEvent>(events.receive()).response)
        assertNull(events.tryReceive().getOrNull(), "the turn got no update after the forget")
    }

    @Test
    fun `forget removes the elicitation entries of the tree's ids`() = withScriptedClient { c ->
        val world = SubagentWorld()
        world.configure = { operations -> operations.elicitationAction = ElicitationAction.Accept() }
        val session = openLive(c.client, c.agent, root, world)
        c.agent.sendUpdate(root, announce(child))
        val before = ElicitationId("before-forget")
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(ELICITATION, urlElicitation(child, before))))

        session.forget()

        val reloaded = SubagentWorld()
        reloaded.configure = { operations -> operations.elicitationAction = ElicitationAction.Accept() }
        val retry = async { loadWithOperations.open(c.client, root, parameters, reloaded) }
        val load = c.agent.receiveRequest(loadWithOperations.method)
        c.agent.sendUpdate(root, announce(child))
        loadWithOperations.answer(c.agent, load, root)
        retry.await()
        val after = ElicitationId("after-reload")
        assertIs<JsonRpcSuccessResponse>(c.agent.awaitResponse(c.agent.sendRequest(ELICITATION, urlElicitation(child, after))))

        for (id in listOf(before, after)) c.agent.sendNotification(AcpMethod.ClientMethods.V1.ElicitationComplete, CompleteElicitationNotification(id))
        val completed = reloaded.awaitOperations(child).completedElicitations
        withTimeout(5.seconds) { completed.first { after in it } }
        assertEquals(listOf(after), completed.value, "the completion of an elicitation before the forget reaches nobody")
    }

    private suspend fun CoroutineScope.open(c: ScriptedConnection, opening: RootOpening, id: SessionId, world: SubagentWorld): ClientSession {
        val open = async { opening.open(c.client, id, parameters, world) }
        opening.answer(c.agent, c.agent.receiveRequest(opening.method), id)
        return open.await()
    }

    /**
     * Sends a file system, a terminal and an elicitation request for [id].
     */
    private fun sendSessionRequests(c: ScriptedConnection, id: SessionId): List<SentRequest> = listOf(
        SentRequest(READ.methodName.name, c.agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))),
        SentRequest(TERMINAL.methodName.name, c.agent.sendRequest(TERMINAL, CreateTerminalRequest(id, "ls"))),
        SentRequest(ELICITATION.methodName.name, c.agent.sendRequest(ELICITATION, urlElicitation(id, ElicitationId("elicitation-$id")))),
    )

    private class SentRequest(val method: String, val id: RequestId) {
        /**
         * Asserts the answer of a request whose session the client ended: a dismissed elicitation, or `-32800`.
         */
        fun assertEnded(response: JsonRpcResponse, message: String) {
            if (method == ELICITATION.methodName.name) {
                assertEquals(ElicitationAction.Cancel, decode(response, ELICITATION.responseSerializer).action, "$message: $method")
            } else {
                val error = assertIs<JsonRpcErrorResponse>(response, "$message: $method, got $response").error
                assertEquals(JsonRpcErrorCode.CANCELLED.code, error.code, "$message: $method")
            }
        }
    }

    /**
     * Holds every file system, terminal and elicitation handler of the operations it is installed in until it is
     * cancelled, and records which ones entered and which ones were cancelled.
     */
    private class BlockedHandlers {
        val entered = MutableStateFlow<List<String>>(emptyList())
        val cancelled = MutableStateFlow<List<String>>(emptyList())

        fun install(operations: TreeOperations) {
            operations.beforeAnswer = { method ->
                val call = "${operations.id} $method"
                entered.update { it + call }
                try {
                    awaitCancellation()
                } finally {
                    cancelled.update { it + call }
                }
            }
        }

        suspend fun awaitEntered(count: Int) {
            withTimeout(5.seconds) { entered.first { it.size >= count } }
        }
    }

    private fun assertNotFound(id: SessionId, response: JsonRpcResponse) {
        val error = assertIs<JsonRpcErrorResponse>(response, "an error, got $response").error
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code, "$id")
    }

    private companion object {
        private val CLOSE = AcpMethod.AgentMethods.V1.SessionClose
        private val PROMPT = AcpMethod.AgentMethods.V1.SessionPrompt
        private val READ = AcpMethod.ClientMethods.V1.FsReadTextFile
        private val TERMINAL = AcpMethod.ClientMethods.V1.TerminalCreate
        private val PERMISSION = AcpMethod.ClientMethods.V1.SessionRequestPermission
        private val ELICITATION = AcpMethod.ClientMethods.V1.ElicitationCreate
        private val CANCELLED = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

        private fun urlElicitation(id: SessionId, elicitationId: ElicitationId) =
            CreateElicitationRequest(ElicitationScope.Session(id), ElicitationMode.Url(elicitationId, "https://example.com"), "message")

        private fun decodePermission(response: JsonRpcResponse): RequestPermissionResponse = decode(response, PERMISSION.responseSerializer)
    }
}
