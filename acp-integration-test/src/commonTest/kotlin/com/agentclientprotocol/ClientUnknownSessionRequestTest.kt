package com.agentclientprotocol

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.agent.AgentInfo
import com.agentclientprotocol.agent.AgentSession
import com.agentclientprotocol.agent.AgentSupport
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.framework.ProtocolDriver
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.LATEST_PROTOCOL_VERSION
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.ReadTextFileRequest
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * A v1 client answers an agent's request for a session id it doesn't know with resource not found at once, even
 * while an opening is in flight. Each test runs on every transport of the module.
 */
abstract class ClientUnknownSessionRequestTest(protocolDriver: ProtocolDriver) : ProtocolDriver by protocolDriver {
    @Test
    fun `unknown session request during init should fail fast with not found`() = testWithProtocols { clientProtocol, agentProtocol ->
        val unknownSessionId = SessionId("unknown-request-session-id")
        val requestFailure = CompletableDeferred<Throwable>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                /*
                 * The `session/new` stays unanswered until the request is: if the client waited for an opening to
                 * claim the unknown id, this would never return.
                 */
                try {
                    AcpMethod.ClientMethods.V1.FsReadTextFile(
                        agentProtocol,
                        ReadTextFileRequest(unknownSessionId, "/test/path", null, null, null)
                    )
                    requestFailure.complete(AssertionError("Unknown session request should fail"))
                } catch (t: Throwable) {
                    requestFailure.complete(t)
                }
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("known-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        withTimeout(2000.milliseconds) {
            client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {}
                }
            }
        }

        val failure = assertIs<JsonRpcException>(requestFailure.await())
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, failure.code)
        assertEquals("Session $unknownSessionId not found", failure.message)
    }
}
