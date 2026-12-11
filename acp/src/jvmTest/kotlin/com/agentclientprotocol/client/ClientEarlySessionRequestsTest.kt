@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CloseSessionResponse
import com.agentclientprotocol.model.ReadTextFileRequest
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A session request of the agent waits only for a session that an opening call has claimed: a `session/load` or
 * `session/resume` claims its id before the request goes out, a `session/new` or `session/fork` only in its answer.
 * Any other request fails at once with `-32002`. The tests play the agent on a scripted transport, so they control
 * the exact wire order of the requests and the answer.
 */
class ClientEarlySessionRequestsTest {
    private val parameters = SessionCreationParameters(cwd = ".", mcpServers = emptyList())

    @Test
    fun `a request for an unknown session fails at once, even before the answer of a new or forked session, which still opens`() =
        withScriptedClient { (client, agent) ->
            // With no opening in flight.
            val unknown = SessionId("unknown")
            assertNotFound(unknown, agent.awaitResponse(agent.sendRequest(PERMISSION, permissionRequest(unknown, "tool"))))
            assertNotFound(unknown, agent.awaitResponse(agent.sendRequest(READ, ReadTextFileRequest(unknown, "/file"))))

            for (opening in listOf(newWithFactory, forkWithFactory)) {
                val world = SubagentWorld()
                val id = SessionId("early-$opening")
                val open = async { opening.open(client, id, parameters, world) }
                val request = agent.receiveRequest(opening.method)

                // Nothing is registered for the id yet.
                assertNotFound(id, agent.awaitResponse(agent.sendRequest(PERMISSION, permissionRequest(id, "before-update"))))

                // An early update gives the id a holder that no opening has claimed yet.
                agent.sendUpdate(id, text("early"))
                assertNotFound(id, agent.awaitResponse(agent.sendRequest(PERMISSION, permissionRequest(id, "after-update"))))
                assertNotFound(id, agent.awaitResponse(agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))))
                assertFalse(open.isCompleted, "$opening: the requests are answered before the opening call")

                opening.answer(agent, request, id)
                open.await()
                val operations = world.awaitOperations(id)
                assertEquals(listOf(text("early"), TreeOperations.SETUP), operations.awaitEvents(2), "$opening: the early update is kept")

                val later = agent.sendRequest(PERMISSION, permissionRequest(id, "after-answer"))
                assertEquals(TreeOperations.ALLOWED, decode(agent.awaitResponse(later), PERMISSION.responseSerializer), "$opening")
                val read = agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))
                assertEquals("$id in $id", decode(agent.awaitResponse(read), READ.responseSerializer).content, "$opening")
                assertEquals(listOf(ToolCallId("after-answer")), operations.permissionRequests.value.map { it.toolCallId }, "$opening")
            }
        }

    @Test
    fun `a request during a load or resume of its session waits and reaches the app after the opening`() =
        withScriptedClient { (client, agent) ->
            for (opening in listOf(loadWithFactory, loadWithOperations, resumeWithFactory, resumeWithOperations)) {
                val world = SubagentWorld()
                val id = SessionId("restored-$opening")
                val setupBeforeRequest = MutableStateFlow<List<Boolean>>(emptyList())
                world.configure = { operations ->
                    operations.answerPermission = {
                        setupBeforeRequest.update { it + (TreeOperations.SETUP in operations.events.value) }
                        TreeOperations.ALLOWED
                    }
                }
                val open = async { opening.open(client, id, parameters, world) }
                val request = agent.receiveRequest(opening.method)

                val permission = agent.sendRequest(PERMISSION, permissionRequest(id, "early"))
                val read = agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))
                agent.awaitHandled()
                assertNull(agent.responseOrNull(permission), "$opening: a request waits for the claimed session")
                assertNull(agent.responseOrNull(read), "$opening: a request waits for the claimed session")

                opening.answer(agent, request, id)
                open.await()
                assertEquals(TreeOperations.ALLOWED, decode(agent.awaitResponse(permission), PERMISSION.responseSerializer), "$opening")
                assertEquals("$id in $id", decode(agent.awaitResponse(read), READ.responseSerializer).content, "$opening")
                assertEquals(listOf(true), setupBeforeRequest.value, "$opening: the app sees the request after its Setup")
            }
        }

    @Test
    fun `a request waiting for a load or resume is answered cancelled by a cancel or close during the opening`() =
        withScriptedClient { (client, agent) ->
            for (opening in listOf(loadWithFactory, resumeWithFactory)) {
                for (close in listOf(false, true)) {
                    val world = SubagentWorld()
                    val id = SessionId("ended-$opening-$close")
                    val release = CompletableDeferred<Unit>()
                    world.configure = { operations ->
                        operations.onNotify = { event, session ->
                            if (event is SessionEvent.Setup) {
                                val root = session as ClientSession
                                if (close) root.close() else root.cancel()
                                release.await()
                            }
                        }
                    }
                    val open = async { opening.open(client, id, parameters, world) }
                    val request = agent.receiveRequest(opening.method)
                    val permission = agent.sendRequest(PERMISSION, permissionRequest(id, "early"))
                    agent.awaitHandled()
                    assertNull(agent.responseOrNull(permission), "$opening, close = $close: the request waits for the session")

                    opening.answer(agent, request, id)
                    val closeRequest = if (close) {
                        agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionClose.methodName)
                    } else {
                        agent.receiveNotification(AcpMethod.AgentMethods.V1.SessionCancel.methodName)
                        null
                    }

                    // The opening is still held in `notify`, so the request was in the race before the session existed.
                    assertEquals(CANCELLED, decode(agent.awaitResponse(permission), PERMISSION.responseSerializer), "$opening, close = $close")
                    assertFalse(open.isCompleted, "$opening, close = $close: answered during the opening")

                    closeRequest?.let { agent.answer(it, AcpMethod.AgentMethods.V1.SessionClose.responseSerializer, CloseSessionResponse()) }
                    release.complete(Unit)
                    open.await()
                    assertEquals(emptyList(), world.awaitOperations(id).permissionRequests.value, "$opening, close = $close: the app never saw it")
                }
            }
        }

    @Test
    fun `a request waiting for a load gets the error of the failed opening and not cancelled`() =
        withScriptedClient { (client, agent) ->
            for (notifyFails in listOf(false, true)) {
                val world = SubagentWorld()
                val id = SessionId("failed-$notifyFails")
                world.configure = { operations ->
                    operations.onNotify = { event, _ ->
                        if (notifyFails && event is SessionEvent.Setup) throw IllegalStateException("notify failed")
                    }
                }
                val open = async { runCatching { loadWithFactory.open(client, id, parameters, world) } }
                val request = agent.receiveRequest(loadWithFactory.method)
                val permission = agent.sendRequest(PERMISSION, permissionRequest(id, "early"))
                agent.awaitHandled()

                if (notifyFails) loadWithFactory.answer(agent, request, id) else agent.fail(request)

                assertTrue(open.await().isFailure, "notifyFails = $notifyFails: the opening fails")
                val error = assertIs<JsonRpcErrorResponse>(agent.awaitResponse(permission), "notifyFails = $notifyFails").error
                assertEquals("Failed to create session $id", error.message, "notifyFails = $notifyFails")
            }
        }

    @Test
    fun `an opening that fails after a close from its notify hands its queue on and counts as closed`() =
        withScriptedClient { (client, agent, unconnected) ->
            for (cancelled in listOf(false, true)) {
                val world = SubagentWorld()
                val id = SessionId("closed-then-failed-$cancelled")
                val closed = CompletableDeferred<ClientSession>()
                world.configure = { operations ->
                    operations.onNotify = { event, session ->
                        if (event is SessionEvent.Setup) {
                            val root = session as ClientSession
                            root.close()
                            closed.complete(root)
                            if (cancelled) awaitCancellation() else throw IllegalStateException("notify failed")
                        }
                    }
                }
                val open = async { runCatching { loadWithFactory.open(client, id, parameters, world) } }
                val request = agent.receiveRequest(loadWithFactory.method)
                val read = agent.sendRequest(READ, ReadTextFileRequest(id, "/file"))
                agent.awaitHandled()

                loadWithFactory.answer(agent, request, id)
                // Queued after the marker, before the close detaches the root.
                agent.sendUpdate(id, text("after-answer"))
                val closeRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionClose.methodName)
                agent.answer(closeRequest, AcpMethod.AgentMethods.V1.SessionClose.responseSerializer, CloseSessionResponse())
                val root = closed.await()
                if (cancelled) open.cancel()

                if (!cancelled) assertTrue(open.await().isFailure, "cancelled = $cancelled: the opening fails")
                // The close's start ended the request that waited for the session.
                val error = assertIs<JsonRpcErrorResponse>(agent.awaitResponse(read), "cancelled = $cancelled").error
                assertEquals(JsonRpcErrorCode.CANCELLED.code, error.code, "cancelled = $cancelled")
                unconnected.await(id, text("after-answer"))

                // The agent has closed the session, so a later close sends nothing.
                assertEquals(CloseSessionResponse(), root.close(), "cancelled = $cancelled")
                agent.assertNoRequest()
            }
        }

    @Test
    fun `a close that the agent confirms while a failed opening drains its queue leaves the root to the drain`() {
        for (notFound in listOf(false, true)) {
            val drainHeld = CompletableDeferred<Unit>()
            withScriptedClient(onUnconnected = { _, update -> if (update == text("queued-1")) drainHeld.await() }) { (client, agent, unconnected) ->
                val world = SubagentWorld()
                val id = SessionId("failed-while-closing-$notFound")
                val root = CompletableDeferred<ClientSession>()
                val closing = CompletableDeferred<Deferred<CloseSessionResponse>>()
                val fail = CompletableDeferred<Unit>()
                val scope = this
                world.configure = { operations ->
                    operations.onNotify = { event, session ->
                        if (event is SessionEvent.Setup) {
                            root.complete(session as ClientSession)
                            closing.complete(scope.async { session.close() })
                            fail.await()
                            throw IllegalStateException("notify failed")
                        }
                    }
                }
                val open = async { runCatching { loadWithFactory.open(client, id, parameters, world) } }
                loadWithFactory.answer(agent, agent.receiveRequest(loadWithFactory.method), id)
                // Queued after the marker, so the failed opening drains them.
                agent.sendUpdate(id, text("queued-1"))
                agent.sendUpdate(id, text("queued-2"))
                val closeRequest = agent.receiveRequest(CLOSE.methodName)

                fail.complete(Unit)
                unconnected.await(id, text("queued-1"))
                val response = CloseSessionResponse(_meta = JsonPrimitive("closed"))
                if (notFound) agent.fail(closeRequest, JsonRpcErrorCode.RESOURCE_NOT_FOUND) else agent.answer(closeRequest, CLOSE.responseSerializer, response)
                val expected = if (notFound) CloseSessionResponse() else response
                assertEquals(expected, withTimeout(5.seconds) { closing.await().await() }, "notFound = $notFound: the close keeps its answer")

                // The root still owns its id, so this update follows the queued ones.
                agent.sendUpdate(id, text("late"))
                agent.awaitHandled()
                drainHeld.complete(Unit)
                assertTrue(open.await().isFailure, "notFound = $notFound: the opening fails")
                unconnected.awaitCount(3)
                assertEquals(listOf(text("queued-1"), text("queued-2"), text("late")), unconnected.updates, "notFound = $notFound")

                val error = assertFailsWith<IllegalStateException>("notFound = $notFound") { root.await().close() }
                assertEquals("Session $id failed to open and can't be closed", error.message, "notFound = $notFound")
                agent.assertNoRequest()
            }
        }
    }

    private fun assertNotFound(id: SessionId, response: JsonRpcResponse) {
        val error = assertIs<JsonRpcErrorResponse>(response, "an error, got $response").error
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code)
        assertEquals("Session $id not found", error.message)
    }

    private companion object {
        val PERMISSION = AcpMethod.ClientMethods.V1.SessionRequestPermission
        val READ = AcpMethod.ClientMethods.V1.FsReadTextFile
        val CLOSE = AcpMethod.AgentMethods.V1.SessionClose

        val CANCELLED = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
    }
}
