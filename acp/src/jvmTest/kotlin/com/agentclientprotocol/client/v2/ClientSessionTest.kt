@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.SessionAdditionalDirectoriesCapabilities
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigValueId
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionOptionsCapabilities
import com.agentclientprotocol.model.CancelRequestNotification
import com.agentclientprotocol.model.v2.AgentCapabilities
import com.agentclientprotocol.model.v2.CloseSessionResponse
import com.agentclientprotocol.model.v2.ContentBlock
import com.agentclientprotocol.model.v2.ContentChunk
import com.agentclientprotocol.model.v2.DeleteSessionResponse
import com.agentclientprotocol.model.v2.ForkSessionResponse
import com.agentclientprotocol.model.v2.InitialSessionConfigOption
import com.agentclientprotocol.model.v2.InitializeResponse
import com.agentclientprotocol.model.v2.NewSessionResponse
import com.agentclientprotocol.model.v2.PromptResponse
import com.agentclientprotocol.model.v2.ReplayFrom
import com.agentclientprotocol.model.v2.RequestPermissionOutcome
import com.agentclientprotocol.model.v2.RequestPermissionRequest
import com.agentclientprotocol.model.v2.RequestPermissionResponse
import com.agentclientprotocol.model.v2.ResumeSessionResponse
import com.agentclientprotocol.model.v2.SessionCapabilities
import com.agentclientprotocol.model.v2.SessionConfigOptionValue
import com.agentclientprotocol.model.v2.SessionUpdate
import com.agentclientprotocol.model.v2.UpdateSessionNotification
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.rpc.JsonRpcError
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcMessage
import com.agentclientprotocol.rpc.JsonRpcNotification
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.JsonRpcResponse
import com.agentclientprotocol.rpc.RequestId
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ClientSessionTest {

    @Test
    fun `cancel releases pending permission when notification send fails`() = withV2Client { client, agent, _ ->
        val user = WaitingUser()
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        val session = client.newSession(cwd = ".", operations = user)
        val permission = agent.requestPermission(sessionId)
        user.started.await()
        agent.cancelFailure = ClosedSendChannelException("Writer queue closed")

        assertFailsWith<ClosedSendChannelException> { session.cancel() }

        assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))
        assertTrue(user.cleanedUp.isCompleted)
    }

    @Test
    fun `without cancel or close the app's answer is the response`() = withV2Client { client, agent, _ ->
        val user = WaitingUser()
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        client.newSession(cwd = ".", operations = user)
        val permission = agent.requestPermission(sessionId)
        user.started.await()

        user.answer.complete(ALLOWED)

        assertEquals(ALLOWED.outcome, agent.permissionOutcome(permission))
    }

    @Test
    fun `close answers a pending permission request when the agent does not cancel it`() =
        withV2Client { client, agent, scope ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            val session = client.newSession(cwd = ".", operations = user)
            val permission = agent.requestPermission(sessionId)
            user.started.await()

            val closing = scope.async { session.close() }
            val closeRequest = agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose)

            // This agent never sends `$/cancel_request`, and answers the close only after the permission answer.
            assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))
            assertTrue(user.cleanedUp.isCompleted)
            agent.respond(closeRequest, AcpMethod.AgentMethods.V2.SessionClose.responseSerializer, CloseSessionResponse())
            closing.await()
        }

    @Test
    fun `close sends one response when the agent cancels a permission request the client already answered`() =
        withV2Client { client, agent, scope ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            val session = client.newSession(cwd = ".", operations = user)
            val permission = agent.requestPermission(sessionId)
            user.started.await()

            val closing = scope.async { session.close() }
            val closeRequest = agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose)
            assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))

            // A compliant agent cancels its pending requests before answering the close; this one is redundant.
            agent.cancelRequest(permission)
            agent.respond(closeRequest, AcpMethod.AgentMethods.V2.SessionClose.responseSerializer, CloseSessionResponse())
            closing.await()

            // A later round trip gives a stray second response the chance to show up.
            agent.responsesTo(agent.requestPermission(sessionId)).receive()
            assertTrue(agent.responsesTo(permission).isEmpty, "a second response to $permission")
        }

    @Test
    fun `close sends one response when the agent cancels a permission request first`() =
        withV2Client { client, agent, scope ->
            val cleanupGate = CompletableDeferred<Unit>()
            val user = WaitingUser(cleanupGate)
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            val session = client.newSession(cwd = ".", operations = user)
            val permission = agent.requestPermission(sessionId)
            user.started.await()

            /*
             * The agent's `$/cancel_request` reaches the handler first. Its cleanup is held open, so the close below
             * completes the session's signal while the request is still unanswered.
             */
            agent.cancelRequest(permission)
            user.cleanupStarted.await()
            val closing = scope.async { session.close() }
            val closeRequest = agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose)
            cleanupGate.complete(Unit)

            val first = assertIs<JsonRpcErrorResponse>(agent.responsesTo(permission).receive())
            assertEquals(JsonRpcErrorCode.CANCELLED.code, first.error.code)
            agent.respond(closeRequest, AcpMethod.AgentMethods.V2.SessionClose.responseSerializer, CloseSessionResponse())
            closing.await()

            // A later round trip gives a stray second response the chance to show up.
            agent.responsesTo(agent.requestPermission(sessionId)).receive()
            assertTrue(agent.responsesTo(permission).isEmpty, "a second response to $permission")
        }

    @Test
    fun `close answers a pending permission request even if the close fails`() = withV2Client { client, agent, scope ->
        val user = WaitingUser()
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        val session = client.newSession(cwd = ".", operations = user)
        val permission = agent.requestPermission(sessionId)
        user.started.await()

        val closing = scope.async { assertFailsWith<JsonRpcException> { session.close() } }
        agent.fail(agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose))

        assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))
        assertTrue(user.cleanedUp.isCompleted)
        val failure = closing.await()
        assertEquals(JsonRpcErrorCode.INTERNAL_ERROR.code, failure.code)
        assertEquals(ScriptedAgent.FAILURE_MESSAGE, failure.message)
    }

    @Test
    fun `a second close sends nothing, also after the id was resumed again, and leaves the new session open`() =
        withV2Client { client, agent, scope ->
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onResumeSession { }
            agent.onCloseSession()
            val first = client.newSession(cwd = ".")
            first.close()
            assertEquals(CloseSessionResponse(), first.close(), "a second close while the id is free")
            assertEquals(1, agent.closeRequestCount())
            val second = client.resumeSession(sessionId = sessionId, cwd = ".")
            val secondUpdates = scope.read(second)

            val again = first.close()

            assertEquals(CloseSessionResponse(), again)
            assertEquals(1, agent.closeRequestCount())
            assertEquals(second, client.getSession(sessionId))
            agent.sendUpdate(sessionId, "still routed")
            assertEquals(listOf("still routed"), secondUpdates.takeTexts(1))
        }

    @Test
    fun `close treats a resource not found answer as a successful close`() = withV2Client { client, agent, scope ->
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        agent.onCloseSessionFailing(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code)
        val session = client.newSession(cwd = ".")
        val updates = scope.read(session)

        val response = session.close()

        assertEquals(CloseSessionResponse(), response)
        assertEquals(null, client.getSession(sessionId))
        assertEquals(emptyList(), updates.rest())
        session.close()
        assertEquals(1, agent.closeRequestCount())
    }

    @Test
    fun `close fails on any other error and keeps the session`() = withV2Client { client, agent, _ ->
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        agent.onCloseSessionFailing(JsonRpcErrorCode.INTERNAL_ERROR.code)
        val session = client.newSession(cwd = ".")

        val failure = assertFailsWith<JsonRpcException> { session.close() }

        assertEquals(JsonRpcErrorCode.INTERNAL_ERROR.code, failure.code)
        assertEquals(session, client.getSession(sessionId))
        agent.onCloseSession()
        session.close()
        assertEquals(2, agent.closeRequestCount())
        assertEquals(null, client.getSession(sessionId))
    }

    @Test
    fun `a session replaced by a resume of its id closes the id once, and no close reaches a later resume`() =
        withV2Client { client, agent, scope ->
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onResumeSession { }
            agent.onCloseSession()
            val replaced = client.newSession(cwd = ".")
            val replacing = client.resumeSession(sessionId = sessionId, cwd = ".")
            val replacingUpdates = scope.read(replacing)

            // The replaced session can still close the id, which ends the replacement.
            replaced.close()
            assertEquals(null, client.getSession(sessionId))
            assertEquals(emptyList(), replacingUpdates.rest())
            assertEquals(1, agent.closeRequestCount())

            // The session that another object's close removed sends nothing when it closes.
            assertEquals(CloseSessionResponse(), replacing.close())
            assertEquals(1, agent.closeRequestCount())

            val later = client.resumeSession(sessionId = sessionId, cwd = ".")
            replaced.close()
            replacing.close()
            assertEquals(1, agent.closeRequestCount(), "neither closes a later resume of the id")
            assertEquals(later, client.getSession(sessionId))
        }

    @Test
    fun `close after the session was deleted sends nothing`() = withV2Client { client, agent, scope ->
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        agent.onDeleteSession()
        val session = client.newSession(cwd = ".")
        val updates = scope.read(session)

        client.deleteSession(sessionId)

        assertEquals(emptyList(), updates.rest())
        assertEquals(CloseSessionResponse(), session.close())
        assertEquals(0, agent.closeRequestCount())
    }

    @Test
    fun `deleteSession treats a resource not found answer as a successful delete`() =
        withV2Client { client, agent, scope ->
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onDeleteSessionFailing(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code)
            val session = client.newSession(cwd = ".")
            val updates = scope.read(session)

            val response = client.deleteSession(sessionId)

            assertEquals(DeleteSessionResponse(), response)
            assertEquals(null, client.getSession(sessionId))
            assertEquals(emptyList(), updates.rest())
        }

    @Test
    fun `deleteSession fails on any other error and keeps the session`() = withV2Client { client, agent, _ ->
        val sessionId = SessionId("session")
        agent.onNewSession(sessionId) { }
        agent.onDeleteSessionFailing(JsonRpcErrorCode.INTERNAL_ERROR.code)
        val session = client.newSession(cwd = ".")

        val failure = assertFailsWith<JsonRpcException> { client.deleteSession(sessionId) }

        assertEquals(JsonRpcErrorCode.INTERNAL_ERROR.code, failure.code)
        assertEquals(session, client.getSession(sessionId))
    }

    @Test
    fun `a closed session stays cancelled when a prompt starts after the close`() =
        withV2Client { client, agent, scope ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onPrompt(MessageId("user-1")) { }
            val session = client.newSession(cwd = ".", operations = user)

            // A failed close keeps the session known, so its later requests reach it rather than failing as unknown.
            val closing = scope.async { runCatching { session.close() } }
            agent.fail(agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose))
            closing.await()
            session.prompt(listOf(ContentBlock.Text("after close")))

            assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(agent.requestPermission(sessionId)))
            assertEquals(0, user.calls.get())
        }

    @Test
    fun `close answers a permission request that was pending when another prompt started`() =
        withV2Client { client, agent, scope ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onPrompt(MessageId("user-1")) { }
            val session = client.newSession(cwd = ".", operations = user)
            session.prompt(listOf(ContentBlock.Text("first")))
            val permission = agent.requestPermission(sessionId)
            user.started.await()

            // v2 allows prompting while the agent awaits a permission answer.
            session.prompt(listOf(ContentBlock.Text("second")))
            val closing = scope.async { session.close() }
            val closeRequest = agent.nextRequest(AcpMethod.AgentMethods.V2.SessionClose)

            // This agent never sends `$/cancel_request`.
            assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))
            assertTrue(user.cleanedUp.isCompleted)
            agent.respond(closeRequest, AcpMethod.AgentMethods.V2.SessionClose.responseSerializer, CloseSessionResponse())
            closing.await()
        }

    @Test
    fun `cancel answers a permission request that was pending when another prompt started`() =
        withV2Client { client, agent, _ ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onPrompt(MessageId("user-1")) { }
            val session = client.newSession(cwd = ".", operations = user)
            session.prompt(listOf(ContentBlock.Text("first")))
            val permission = agent.requestPermission(sessionId)
            user.started.await()

            session.prompt(listOf(ContentBlock.Text("second")))
            session.cancel()

            assertEquals(RequestPermissionOutcome.Cancelled, agent.permissionOutcome(permission))
            assertTrue(user.cleanedUp.isCompleted)
        }

    @Test
    fun `a prompt after a cancel lets the app answer new permission requests`() =
        withV2Client { client, agent, _ ->
            val user = WaitingUser()
            val sessionId = SessionId("session")
            agent.onNewSession(sessionId) { }
            agent.onPrompt(MessageId("user-1")) { }
            val session = client.newSession(cwd = ".", operations = user)
            session.cancel()

            session.prompt(listOf(ContentBlock.Text("after cancel")))
            val permission = agent.requestPermission(sessionId)
            user.started.await()
            user.answer.complete(ALLOWED)

            assertEquals(ALLOWED.outcome, agent.permissionOutcome(permission))
        }

    /**
     * The user message arrives before the receipt that names it, so the session must still deliver it.
     */
    @Test
    fun `prompt returns the id of the inserted user message`() = withV2Client { client, agent, scope ->
        val sessionId = SessionId("session-1")
        agent.onNewSession(sessionId) { }
        agent.onPrompt(MessageId("user-7")) {
            val userMessage = ACPJson.parseToJsonElement("""{"sessionUpdate":"user_message","messageId":"user-7"}""")
            sendRawUpdate(sessionId, userMessage, JsonNull)
        }
        val session = client.newSession(cwd = ".")

        val receipt = session.prompt(listOf(ContentBlock.Text("hi")))

        assertEquals(MessageId("user-7"), receipt)
        val inserted = assertIs<SessionUpdate.UserMessage>(scope.read(session).take(1).single().update)
        assertEquals(receipt, inserted.message.messageId)
    }

    /** Delivers updates sent before `session/new` responds to the returned session in order. */
    @Test
    fun `updates sent before the session new response reach the session`() = withV2Client { client, agent, scope ->
        agent.onNewSession(SessionId("session-1")) {
            sendUpdate(SessionId("session-1"), "first")
            sendUpdate(SessionId("session-1"), "second")
        }

        val session = client.newSession(cwd = ".")

        assertEquals(listOf("first", "second"), scope.read(session).takeTexts(2))
    }

    /** Delivers replay updates sent before `session/resume` responds to the resumed session. */
    @Test
    fun `history replayed during session resume reaches the session`() = withV2Client { client, agent, scope ->
        agent.onResumeSession {
            sendUpdate(SessionId("old-session"), "replay-1")
            sendUpdate(SessionId("old-session"), "replay-2")
        }

        val session = client.resumeSession(sessionId = SessionId("old-session"), cwd = ".")

        assertEquals(listOf("replay-1", "replay-2"), scope.read(session).takeTexts(2))
    }

    @Test
    fun `delivers tool call updates in order with payloads and metadata intact`() = withV2Client { client, agent, scope ->
        val sessionId = SessionId("session-1")
        val notificationMeta = buildJsonObject { put("scope", "notification") }
        val updates = listOf(
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1"}""",
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","title":"Read config","_meta":{"scope":"tool"}}""",
            """{"sessionUpdate":"tool_call_content_chunk","toolCallId":"tc_1","content":{"type":"content","content":{"type":"text","text":"first"}},"_meta":{"chunk":1}}""",
            """{"sessionUpdate":"tool_call_content_chunk","toolCallId":"tc_1","content":{"type":"content","content":{"type":"text","text":"second"}},"_meta":{"chunk":2}}""",
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","content":[{"type":"content","content":{"type":"text","text":"replacement"}}]}""",
            """{"sessionUpdate":"tool_call_content_chunk","toolCallId":"tc_1","content":{"type":"content","content":{"type":"text","text":"after replacement"}}}""",
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","content":null,"_meta":null}""",
            """{"sessionUpdate":"tool_call_content_chunk","toolCallId":"tc_1","content":{"type":"content","content":{"type":"text","text":"after null"}}}""",
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","content":[]}""",
            """{"sessionUpdate":"tool_call_content_chunk","toolCallId":"tc_1","content":{"type":"content","content":{"type":"text","text":"after empty array"}}}""",
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc_1","status":"cancelled"}""",
        ).map(ACPJson::parseToJsonElement)
        agent.onNewSession(sessionId) {
            updates.take(3).forEach { sendRawUpdate(sessionId, it, notificationMeta) }
        }

        val session = client.newSession(cwd = ".")
        val reader = scope.read(session)
        updates.drop(3).forEach { agent.sendRawUpdate(sessionId, it, notificationMeta) }

        reader.take(updates.size).forEachIndexed { index, actual ->
            assertEquals(updates[index], ACPJson.encodeToJsonElement(SessionUpdate.serializer(), actual.update), "update $index")
            assertEquals(notificationMeta, actual._meta, "notification metadata for update $index")
        }
    }

    /** Discards early updates whose session id is not claimed by the opening call. */
    @Test
    fun `buffered updates that no session claims do not reach a later session with that id`() =
        withV2Client { client, agent, scope ->
            agent.onNewSession(SessionId("session-1")) { sendUpdate(SessionId("ghost-session"), "ghost") }
            client.newSession(cwd = ".")

            agent.onResumeSession { }
            val ghost = client.resumeSession(sessionId = SessionId("ghost-session"), cwd = ".")
            agent.sendUpdate(SessionId("ghost-session"), "after resume")

            assertEquals(listOf("after resume"), scope.read(ghost).takeTexts(1))
        }

    /** Routes updates only to the latest session object after the same session is resumed again. */
    @Test
    fun `resuming a session again hands the updates to the session that came back last`() =
        withV2Client { client, agent, scope ->
            agent.onResumeSession { }
            val first = client.resumeSession(sessionId = SessionId("session-1"), cwd = ".")
            val firstUpdates = scope.read(first)
            val second = client.resumeSession(sessionId = SessionId("session-1"), cwd = ".")

            agent.sendUpdate(SessionId("session-1"), "after the second resume")

            assertEquals(listOf("after the second resume"), scope.read(second).takeTexts(1))
            assertEquals(emptyList(), firstUpdates.rest())
        }

    /**
     * Hands the replay of a session resumed while it is still open to the session that comes back.
     */
    @Test
    fun `resuming an open session delivers the replay to the resumed session`() =
        withV2Client { client, agent, scope ->
            agent.onResumeSession { }
            val open = client.resumeSession(sessionId = SessionId("session-1"), cwd = "/work")
            val openUpdates = scope.read(open)
            agent.onResumeSession {
                sendUpdate(SessionId("session-1"), "replay-1")
                sendUpdate(SessionId("session-1"), "replay-2")
            }

            val resumed = client.resumeSession(
                sessionId = SessionId("session-1"),
                cwd = "/work",
                replayFrom = ReplayFrom.Start(),
            )

            assertEquals(listOf("replay-1", "replay-2"), scope.read(resumed).takeTexts(2))
            assertEquals(emptyList(), openUpdates.rest())
        }

    /**
     * Keeps updates that arrived during a failed resume for the session that stays open.
     */
    @Test
    fun `a failed resume leaves the open session its updates`() = withV2Client { client, agent, scope ->
        agent.onResumeSession { }
        val open = client.resumeSession(sessionId = SessionId("session-1"), cwd = "/work")
        val openUpdates = scope.read(open)
        agent.onResumeSessionFailing { sendUpdate(SessionId("session-1"), "while resuming") }

        assertFails { client.resumeSession(sessionId = SessionId("session-1"), cwd = "/work") }
        agent.sendUpdate(SessionId("session-1"), "after the failure")

        assertEquals(listOf("while resuming", "after the failure"), openUpdates.takeTexts(2))
        assertEquals(open, client.getSession(SessionId("session-1")))
    }

    @Test
    fun `session options requires initialization and advertised support`() {
        withV2Client(initialize = false) { client, agent, _ ->
            val error = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }

            assertEquals("Cannot call session/options before initialization completes", error.message)
            assertTrue(agent.requests.tryReceive().isFailure)
        }

        withV2Client { client, agent, _ ->
            val error = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }

            assertEquals("Cannot call session/options: the agent did not advertise session.options", error.message)
            assertTrue(agent.requests.tryReceive().isFailure)
        }
    }

    @Test
    fun `config options require initialization agent support and unique ids`() {
        val option = InitialSessionConfigOption(
            SessionConfigId("mode"),
            SessionConfigOptionValue.Id(SessionConfigValueId("code")),
        )
        val duplicateOptions = listOf(option, option.copy(value = SessionConfigOptionValue.Id(SessionConfigValueId("ask"))))
        val validOptionCalls = configOptionSetupCalls(listOf(option))
        val duplicateOptionCalls = configOptionSetupCalls(duplicateOptions)

        withV2Client(initialize = false) { client, agent, _ ->
            for (call in validOptionCalls) {
                val error = assertFailsWith<AcpExpectedError> { call(client) }
                assertEquals("Cannot send configOptions before initialization completes", error.message)
            }
            assertTrue(agent.requests.tryReceive().isFailure)
        }

        withV2Client { client, agent, _ ->
            for (call in validOptionCalls) {
                val error = assertFailsWith<AcpExpectedError> { call(client) }
                assertEquals("Cannot send configOptions: the agent did not advertise session.options", error.message)
            }
            assertTrue(agent.requests.tryReceive().isFailure)
        }

        withV2Client(capabilities = sessionOptionsCapabilities) { client, agent, _ ->
            for (call in duplicateOptionCalls) {
                val error = assertFailsWith<AcpExpectedError> { call(client) }
                assertEquals("Duplicate configId 'mode' in configOptions", error.message)
            }
            assertTrue(agent.requests.tryReceive().isFailure)
        }
    }

    /**
     * Refuses additional directories locally when the agent did not advertise support for them.
     */
    @Test
    fun `additional directories require the capability without sending a request`() =
        withV2Client { client, agent, _ ->
            val calls: List<suspend () -> ClientSession> = listOf(
                { client.newSession(cwd = "/work", additionalDirectories = listOf("/lib")) },
                { client.resumeSession(SessionId("saved"), cwd = "/work", additionalDirectories = listOf("/lib")) },
                { client.forkSession(SessionId("saved"), cwd = "/work", additionalDirectories = listOf("/lib")) },
            )

            for (call in calls) {
                val error = assertFailsWith<AcpExpectedError> { call() }
                assertEquals(
                    "Cannot send additionalDirectories: the agent did not advertise session.additionalDirectories",
                    error.message,
                )
            }

            assertTrue(agent.requests.tryReceive().isFailure)
        }

    /**
     * Fails instead of waiting on an initialization that may never happen.
     */
    @Test
    fun `additional directories fail before initialization instead of waiting`() =
        withV2Client(initialize = false) { client, agent, _ ->
            val error = assertFailsWith<AcpExpectedError> {
                client.newSession(cwd = "/work", additionalDirectories = listOf("/lib"))
            }

            assertEquals("Cannot send additionalDirectories before initialization completes", error.message)
            assertTrue(agent.requests.tryReceive().isFailure)
        }

    /**
     * The control for the capability check: an empty list needs no capability and is left off the wire.
     */
    @Test
    fun `setup omits empty additional directories without the capability`() = withV2Client { client, agent, _ ->
        agent.onNewSession(SessionId("opened")) { }
        agent.onResumeSession { }
        agent.onForkSession(SessionId("forked")) { }

        client.setUpSessions(roots = emptyList())

        repeat(3) { assertEquals(null, agent.requests.receive().params!!.jsonObject["additionalDirectories"]) }
    }

    @Test
    fun `setup omits empty config options without the capability`() = withV2Client { client, agent, _ ->
        agent.onNewSession(SessionId("opened")) { }
        agent.onResumeSession { }
        agent.onForkSession(SessionId("forked")) { }

        client.setUpSessions(configOptions = emptyList())

        repeat(3) { assertEquals(null, agent.requests.receive().params!!.jsonObject["configOptions"]) }
    }

    /**
     * Forwards additional directories as given once the agent has advertised support for them.
     */
    @Test
    fun `setup forwards additional directories to an agent that supports them`() =
        withV2Client(capabilities = additionalDirectoriesCapabilities) { client, agent, _ ->
            agent.onNewSession(SessionId("opened")) { }
            agent.onResumeSession { }
            agent.onForkSession(SessionId("forked")) { }

            client.setUpSessions(roots = listOf("/lib", "/shared"))
            client.setUpSessions(roots = emptyList())

            val expected = JsonArray(listOf(JsonPrimitive("/lib"), JsonPrimitive("/shared")))
            repeat(3) { assertEquals(expected, agent.requests.receive().params!!.jsonObject["additionalDirectories"]) }
            repeat(3) { assertEquals(null, agent.requests.receive().params!!.jsonObject["additionalDirectories"]) }
        }
}

private val additionalDirectoriesCapabilities = AgentCapabilities(
    session = SessionCapabilities(additionalDirectories = SessionAdditionalDirectoriesCapabilities()),
)

private val sessionOptionsCapabilities = AgentCapabilities(
    session = SessionCapabilities(options = SessionOptionsCapabilities()),
)

private fun configOptionSetupCalls(
    options: List<InitialSessionConfigOption>,
): List<suspend (Client) -> ClientSession> = listOf(
    { client -> client.newSession(cwd = "/work", configOptions = options) },
    { client -> client.resumeSession(SessionId("saved"), cwd = "/work", configOptions = options) },
    { client -> client.forkSession(SessionId("saved"), cwd = "/work", configOptions = options) },
)

/**
 * Opens a session with each of the three setup calls in turn, passing [roots] as the additional directories.
 */
private suspend fun Client.setUpSessions(
    roots: List<String> = emptyList(),
    configOptions: List<InitialSessionConfigOption> = emptyList(),
) {
    newSession(cwd = "/work", additionalDirectories = roots, configOptions = configOptions)
    resumeSession(SessionId("saved"), cwd = "/work", additionalDirectories = roots, configOptions = configOptions)
    forkSession(SessionId("saved"), cwd = "/work", additionalDirectories = roots, configOptions = configOptions)
}

/**
 * Runs [block] against a v2 client whose agent is the raw-JSON [ScriptedAgent], handing it the scope the
 * connection lives in so it can read sessions with [read].
 *
 * The agent advertises [capabilities] in its `initialize` response. With [initialize] off the handshake is left
 * to the test.
 */
private fun withV2Client(
    capabilities: AgentCapabilities = AgentCapabilities(),
    initialize: Boolean = true,
    block: suspend (Client, ScriptedAgent, CoroutineScope) -> Unit,
) {
    val scope = CoroutineScope(SupervisorJob())
    try {
        val agent = ScriptedAgent(capabilities)
        val protocol = Protocol(scope, agent)
        protocol.start()
        agent.start()
        val client = Client(protocol)
        runBlocking {
            withTimeout(10.seconds) {
                if (initialize) {
                    client.initialize(
                        ClientInfo(protocolVersion = PROTOCOL_VERSION_V2, implementation = Implementation("test", "1.0.0"))
                    )
                }
                block(client, agent, scope)
            }
        }
    } finally {
        scope.cancel()
    }
}

private val ALLOWED = RequestPermissionResponse(RequestPermissionOutcome.Selected(PermissionOptionId("allow")))

/**
 * Stands in for a user who answers a permission question whenever the test completes [answer].
 *
 * @param cleanupGate when set, the handler's cleanup waits for it even when cancelled, holding back the reply
 */
private class WaitingUser(private val cleanupGate: CompletableDeferred<Unit>? = null) : ClientSessionOperations {
    val calls = AtomicInteger()
    val started = CompletableDeferred<Unit>()
    val answer = CompletableDeferred<RequestPermissionResponse>()
    val cleanupStarted = CompletableDeferred<Unit>()
    val cleanedUp = CompletableDeferred<Unit>()

    override suspend fun requestPermission(request: RequestPermissionRequest): RequestPermissionResponse {
        calls.incrementAndGet()
        started.complete(Unit)
        try {
            return answer.await()
        } finally {
            cleanupStarted.complete(Unit)
            cleanupGate?.let { withContext(NonCancellable) { it.await() } }
            cleanedUp.complete(Unit)
        }
    }
}

/** Starts reading [session], from the buffered updates onwards. */
private fun CoroutineScope.read(session: ClientSession) = SessionReader(this, session)

/**
 * Reads one session's updates in the background, retaining notification metadata.
 *
 * Collecting the whole flow rather than `take`-ing from it: `take` aborts the collection with an exception
 * that the channel behind [ClientSession.updates] does not always keep to itself, which showed up as a rare
 * `AbortFlowException` escaping a test.
 */
private class SessionReader(scope: CoroutineScope, session: ClientSession) {
    private val updates = Channel<ClientSession.UpdateWithMeta>(Channel.UNLIMITED)

    init {
        scope.launch {
            session.updates.collect { updates.send(it) }
            // The session's buffer was closed, so nothing more can arrive.
            updates.close()
        }
    }

    /** The next [count] updates, waiting for them if they have not arrived yet. */
    suspend fun take(count: Int): List<ClientSession.UpdateWithMeta> =
        withTimeout(10.seconds) { List(count) { updates.receive() } }

    /** The next [count] agent message chunks, as their texts. */
    suspend fun takeTexts(count: Int): List<String> = take(count).map {
        ((it.update as SessionUpdate.AgentMessageChunk).chunk.content as ContentBlock.Text).text
    }

    /** Everything up to the end of the session's updates, which is empty when it has already ended. */
    suspend fun rest(): List<ClientSession.UpdateWithMeta> =
        withTimeout(10.seconds) { buildList { for (update in updates) add(update) } }
}

/**
 * An agent scripted at the JSON-RPC level: it answers `initialize` on its own, and answers the call that
 * opens a session only after sending the updates the test asked for.
 */
private class ScriptedAgent(private val capabilities: AgentCapabilities) : BaseTransport() {
    /**
     * Thrown when the client sends `session/cancel`; other frames, such as permission replies, still go through.
     */
    var cancelFailure: Throwable? = null

    /**
     * Every request received after `initialize`, in arrival order.
     */
    val requests = Channel<JsonRpcRequest>(Channel.UNLIMITED)
    private val responses = ConcurrentHashMap<RequestId, Channel<JsonRpcResponse>>()
    private val agentRequestIds = AtomicInteger()
    private var newSession: (JsonRpcRequest) -> Unit = { error("no answer scripted for session/new") }
    private var resumeSession: (JsonRpcRequest) -> Unit = { error("no answer scripted for session/resume") }
    private var forkSession: (JsonRpcRequest) -> Unit = { error("no answer scripted for session/fork") }
    private var prompt: (JsonRpcRequest) -> Unit = { error("no answer scripted for session/prompt") }

    /**
     * Left unanswered unless the test scripts an answer, because some tests answer the close by hand.
     */
    private var closeSession: (JsonRpcRequest) -> Unit = { }
    private var deleteSession: (JsonRpcRequest) -> Unit = { }
    private val closeRequests = AtomicInteger()

    fun onCloseSession() {
        closeSession = { request ->
            respond(request, AcpMethod.AgentMethods.V2.SessionClose.responseSerializer, CloseSessionResponse())
        }
    }

    fun onCloseSessionFailing(code: Int) {
        closeSession = { request -> failWith(request, code) }
    }

    fun onDeleteSession() {
        deleteSession = { request ->
            respond(request, AcpMethod.AgentMethods.V2.SessionDelete.responseSerializer, DeleteSessionResponse())
        }
    }

    fun onDeleteSessionFailing(code: Int) {
        deleteSession = { request -> failWith(request, code) }
    }

    /**
     * How many `session/close` requests the client has sent so far.
     */
    fun closeRequestCount(): Int = closeRequests.get()

    fun onNewSession(sessionId: SessionId, beforeResponse: ScriptedAgent.() -> Unit) {
        newSession = { request ->
            beforeResponse()
            respond(request, AcpMethod.AgentMethods.V2.SessionNew.responseSerializer, NewSessionResponse(sessionId))
        }
    }

    fun onResumeSession(beforeResponse: ScriptedAgent.() -> Unit) {
        resumeSession = { request ->
            beforeResponse()
            respond(request, AcpMethod.AgentMethods.V2.SessionResume.responseSerializer, ResumeSessionResponse())
        }
    }

    fun onResumeSessionFailing(beforeResponse: ScriptedAgent.() -> Unit) {
        resumeSession = { request ->
            beforeResponse()
            fireMessage(
                JsonRpcErrorResponse(request.id, JsonRpcError(JsonRpcErrorCode.INTERNAL_ERROR.code, "resume failed"))
            )
        }
    }

    fun onForkSession(sessionId: SessionId, beforeResponse: ScriptedAgent.() -> Unit) {
        forkSession = { request ->
            beforeResponse()
            respond(request, AcpMethod.AgentMethods.V2.SessionFork.responseSerializer, ForkSessionResponse(sessionId))
        }
    }

    fun onPrompt(messageId: MessageId, beforeResponse: ScriptedAgent.() -> Unit) {
        prompt = { request ->
            beforeResponse()
            respond(request, AcpMethod.AgentMethods.V2.SessionPrompt.responseSerializer, PromptResponse(messageId))
        }
    }

    fun sendUpdate(sessionId: SessionId, text: String) {
        fireMessage(
            JsonRpcNotification(
                method = AcpMethod.ClientMethods.V2.SessionUpdate.methodName,
                params = ACPJson.encodeToJsonElement(
                    AcpMethod.ClientMethods.V2.SessionUpdate.serializer,
                    UpdateSessionNotification(
                        sessionId,
                        SessionUpdate.AgentMessageChunk(ContentChunk(MessageId("m-$text"), ContentBlock.Text(text))),
                    ),
                ),
            )
        )
    }

    fun sendRawUpdate(sessionId: SessionId, update: JsonElement, meta: JsonElement) {
        fireMessage(
            JsonRpcNotification(
                method = AcpMethod.ClientMethods.V2.SessionUpdate.methodName,
                params = buildJsonObject {
                    put("sessionId", ACPJson.encodeToJsonElement(SessionId.serializer(), sessionId))
                    put("update", update)
                    put("_meta", meta)
                },
            )
        )
    }

    /**
     * Sends `session/request_permission` for [sessionId] and returns its id.
     */
    fun requestPermission(sessionId: SessionId): RequestId {
        val id = RequestId.create("agent-${agentRequestIds.incrementAndGet()}")
        val method = AcpMethod.ClientMethods.V2.SessionRequestPermission
        val request = RequestPermissionRequest(sessionId, "Allow?", emptyList())
        fireMessage(JsonRpcRequest(id, method.methodName, ACPJson.encodeToJsonElement(method.requestSerializer, request)))
        return id
    }

    /**
     * The next request for [method], skipping the requests for other methods.
     */
    suspend fun nextRequest(method: AcpMethod): JsonRpcRequest {
        while (true) {
            val request = requests.receive()
            if (request.method == method.methodName) return request
        }
    }

    fun fail(request: JsonRpcRequest) = failWith(request, JsonRpcErrorCode.INTERNAL_ERROR.code)

    fun failWith(request: JsonRpcRequest, code: Int) {
        fireMessage(JsonRpcErrorResponse(request.id, JsonRpcError(code, FAILURE_MESSAGE)))
    }

    fun cancelRequest(id: RequestId) {
        val method = AcpMethod.MetaMethods.CancelRequest
        fireMessage(
            JsonRpcNotification(method.methodName, ACPJson.encodeToJsonElement(method.serializer, CancelRequestNotification(id)))
        )
    }

    /**
     * Every response the client sent to the agent's request [id], in send order.
     */
    fun responsesTo(id: RequestId): Channel<JsonRpcResponse> =
        responses.computeIfAbsent(id) { Channel(Channel.UNLIMITED) }

    suspend fun permissionOutcome(id: RequestId): RequestPermissionOutcome {
        val response = assertIs<JsonRpcSuccessResponse>(responsesTo(id).receive())
        return ACPJson.decodeFromJsonElement(
            AcpMethod.ClientMethods.V2.SessionRequestPermission.responseSerializer,
            response.result,
        ).outcome
    }

    companion object {
        const val FAILURE_MESSAGE = "failed"
    }

    override fun start() {
        _state.value = Transport.State.STARTED
    }

    override fun close() {
        _state.value = Transport.State.CLOSING
        fireClose()
        _state.value = Transport.State.CLOSED
    }

    private fun fireMessage(message: JsonRpcMessage) = fireFrame(TransportFrame.Single(message))

    override fun send(frame: TransportFrame) {
        val message = (frame as TransportFrame.Single).message
        if (message is JsonRpcNotification && message.method == AcpMethod.AgentMethods.V2.SessionCancel.methodName) {
            cancelFailure?.let { throw it }
        }
        if (state.value == Transport.State.CLOSING || state.value == Transport.State.CLOSED) {
            throw ClosedSendChannelException("Transport is closed")
        }
        if (message is JsonRpcResponse) responsesTo(message.id).trySend(message)
        if (message !is JsonRpcRequest) return
        if (message.method != AcpMethod.AgentMethods.V2.Initialize.methodName) requests.trySend(message)
        when (message.method) {
            AcpMethod.AgentMethods.V2.Initialize.methodName -> respond(
                message,
                AcpMethod.AgentMethods.V2.Initialize.responseSerializer,
                InitializeResponse(PROTOCOL_VERSION_V2, Implementation("scripted-agent", "1.0.0"), capabilities),
            )
            AcpMethod.AgentMethods.V2.SessionNew.methodName -> newSession(message)
            AcpMethod.AgentMethods.V2.SessionResume.methodName -> resumeSession(message)
            AcpMethod.AgentMethods.V2.SessionFork.methodName -> forkSession(message)
            AcpMethod.AgentMethods.V2.SessionPrompt.methodName -> prompt(message)
            AcpMethod.AgentMethods.V2.SessionClose.methodName -> {
                closeRequests.incrementAndGet()
                closeSession(message)
            }
            AcpMethod.AgentMethods.V2.SessionDelete.methodName -> deleteSession(message)
            else -> {}
        }
    }

    fun <T> respond(request: JsonRpcRequest, serializer: kotlinx.serialization.KSerializer<T>, response: T) {
        fireMessage(JsonRpcSuccessResponse(id = request.id, result = ACPJson.encodeToJsonElement(serializer, response)))
    }
}
