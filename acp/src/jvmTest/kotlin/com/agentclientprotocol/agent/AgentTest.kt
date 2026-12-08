package com.agentclientprotocol.agent

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.setNotificationHandler
import com.agentclientprotocol.rpc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.agentclientprotocol.agent.v2.Agent as V2Agent
import com.agentclientprotocol.agent.v2.AgentInfo as V2AgentInfo
import com.agentclientprotocol.agent.v2.AgentSession as V2AgentSession
import com.agentclientprotocol.agent.v2.AgentSession.UpdateWithMeta
import com.agentclientprotocol.agent.v2.AgentSupport as V2AgentSupport
import com.agentclientprotocol.agent.v2.ClientOperations as V2ClientOperations
import com.agentclientprotocol.agent.v2.SessionCreationParameters as V2SessionCreationParameters
import com.agentclientprotocol.agent.v2.emit
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo
import com.agentclientprotocol.model.v2.AvailableCommand as V2AvailableCommand
import com.agentclientprotocol.model.v2.ContentBlock as V2ContentBlock
import com.agentclientprotocol.model.v2.NewSessionRequest as V2NewSessionRequest
import com.agentclientprotocol.model.v2.SessionOptionsRequest as V2SessionOptionsRequest
import com.agentclientprotocol.model.v2.SessionOptionsResponse as V2SessionOptionsResponse
import com.agentclientprotocol.model.v2.SessionUpdate as V2SessionUpdate
import com.agentclientprotocol.model.v2.StatusAuthRequest as V2StatusAuthRequest
import com.agentclientprotocol.model.v2.StatusAuthResponse as V2StatusAuthResponse
import com.agentclientprotocol.model.v2.UserMessage as V2UserMessage

@OptIn(UnstableApi::class)
class AgentTest {

    @Test
    fun `initialize agent`() {
        withTestAgent { testAgent ->
            val (response) = testAgent.testInitialize(InitializeRequest(LATEST_PROTOCOL_VERSION))
            assertNotNull(response)
            assertTrue(testAgent.agentSupport.isInitialized)
        }
    }

    /** A v2 implementation: v2 types only, nothing shared with the v1 one. */
    private open class TestV2Support(private val status: Boolean? = null) : V2AgentSupport {
        var initializedWith: V2ClientInfo? = null

        override suspend fun createSession(
            parameters: V2SessionCreationParameters,
            client: V2ClientOperations,
        ): V2AgentSession =
            TestV2Session(SessionId("v2-session"))

        override suspend fun initialize(clientInfo: V2ClientInfo): V2AgentInfo {
            initializedWith = clientInfo
            return V2AgentInfo(
                implementation = Implementation(name = "test-agent-v2", version = "1.0.0"),
                capabilities = com.agentclientprotocol.model.v2.AgentCapabilities(
                    session = com.agentclientprotocol.model.v2.SessionCapabilities(
                        prompt = com.agentclientprotocol.model.v2.PromptCapabilities(
                            image = com.agentclientprotocol.model.v2.PromptImageCapabilities()
                        )
                    ),
                    auth = status?.let { com.agentclientprotocol.model.v2.AgentAuthCapabilities(status = it) },
                ),
            )
        }
    }

    private fun v2InitializeRequest() = com.agentclientprotocol.model.v2.InitializeRequest(
        protocolVersion = PROTOCOL_VERSION_V2,
        info = Implementation(name = "test-client", version = "1.0.0"),
    )

    private open class StatusV1Support : AgentSupport {
        override suspend fun initialize(clientInfo: com.agentclientprotocol.client.ClientInfo): AgentInfo = AgentInfo(
            capabilities = AgentCapabilities(auth = AgentAuthCapabilities(status = true)),
        )

        override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession =
            error("auth/status does not need a session")
    }

    @Test
    fun `v1 agent answers repeated status queries with request and response metadata`() = runBlocking {
        val requestMeta = buildJsonObject { put("request", "v1") }
        val responseMeta = buildJsonObject { put("response", "v1") }
        val seen = mutableListOf<JsonElement?>()
        val support = object : StatusV1Support() {
            override suspend fun authStatus(_meta: JsonElement?): AuthStatusResponse {
                seen += _meta
                return AuthStatusResponse(authenticated = seen.size > 1, message = "Configured", _meta = responseMeta)
            }
        }
        val transport = TestTransport(5.seconds)
        val protocol = Protocol(this, transport)
        Agent(protocol, support)
        protocol.start()
        try {
            val initialized = transport.testRequest(AcpMethod.AgentMethods.V1.Initialize, InitializeRequest(LATEST_PROTOCOL_VERSION))
            assertEquals(true, assertNotNull(initialized.first).agentCapabilities.auth.status)

            assertEquals(
                AuthStatusResponse(false, "Configured", responseMeta),
                transport.testRequest(AcpMethod.AgentMethods.V1.AuthStatus, AuthStatusRequest(_meta = requestMeta)).first,
            )
            assertEquals(
                AuthStatusResponse(true, "Configured", responseMeta),
                transport.testRequest(AcpMethod.AgentMethods.V1.AuthStatus, AuthStatusRequest()).first,
            )
            assertEquals(listOf<JsonElement?>(requestMeta, null), seen)
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `v1 agent without status hook returns method not found`() = runBlocking {
        val transport = TestTransport(5.seconds)
        val protocol = Protocol(this, transport)
        Agent(protocol, StatusV1Support())
        protocol.start()
        try {
            transport.testRequest(AcpMethod.AgentMethods.V1.Initialize, InitializeRequest(LATEST_PROTOCOL_VERSION))
            val received = transport.fireTestRequest(AcpMethod.AgentMethods.V1.AuthStatus.methodName, buildJsonObject { })
            val error = assertNotNull(assertIs<JsonRpcErrorResponse>(received.last()).error)
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, error.code)
            assertTrue(error.message.contains("auth/status"))
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `v2 agent answers repeated status queries with request and response metadata`() {
        val requestMeta = buildJsonObject { put("request", "v2") }
        val responseMeta = buildJsonObject { put("response", "v2") }
        val seen = mutableListOf<JsonElement?>()
        val support = object : TestV2Support(status = true) {
            override suspend fun authStatus(_meta: JsonElement?): V2StatusAuthResponse {
                seen += _meta
                return V2StatusAuthResponse(authenticated = seen.size > 1, message = "Configured", _meta = responseMeta)
            }
        }
        withTestV2Agent(support) { testAgent ->
            val (initialized) = testAgent.testInitialize(v2InitializeRequest())
            assertEquals(true, assertNotNull(initialized).capabilities.auth?.status)

            assertEquals(
                V2StatusAuthResponse(false, "Configured", responseMeta),
                testAgent.testRequest(AcpMethod.AgentMethods.V2.AuthStatus, V2StatusAuthRequest(_meta = requestMeta)).first,
            )
            assertEquals(
                V2StatusAuthResponse(true, "Configured", responseMeta),
                testAgent.testRequest(AcpMethod.AgentMethods.V2.AuthStatus, V2StatusAuthRequest()).first,
            )
            assertEquals(listOf<JsonElement?>(requestMeta, null), seen)
        }
    }

    @Test
    fun `v2 agent without status hook returns method not found`() {
        withTestV2Agent(TestV2Support(status = true)) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val received = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.AuthStatus.methodName,
                buildJsonObject { },
            )
            val error = assertNotNull(assertIs<JsonRpcErrorResponse>(received.last()).error)
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, error.code)
            assertTrue(error.message.contains("auth/status"))
        }
    }

    /**
     * An inert notification used to order a test against a handler that has no observable effect.
     *
     * Handlers are queued in wire order and run one at a time, because [Protocol]'s handler dispatcher
     * has `parallelism = 1`, so a barrier fired after the message under test cannot be handled before
     * it. Awaiting the barrier therefore proves the earlier handler has already run — the only way to
     * order against something like a `$/cancel_request` that is correctly ignored and so changes
     * nothing a test can observe.
     *
     * That parallelism is load-bearing here: raising it would not fail these tests, it would silently
     * turn them into races.
     */
    @Serializable
    private data class BarrierNotification(override val _meta: JsonElement? = null) :
        AcpNotification

    private object BarrierMethod :
        AcpMethod.AcpNotificationMethod<BarrierNotification>("test/barrier", BarrierNotification.serializer())

    /** Reads the next message from the agent as a `session/update`. */
    private suspend fun TestV2Agent.receiveSessionUpdate(): com.agentclientprotocol.model.v2.UpdateSessionNotification =
        transport.receiveTestMessages(1).single().sessionUpdate()

    /**
     * Reads [count] updates of a v2 turn, starting with those that arrived ahead of its receipt.
     *
     * A v2 turn sends each update as it is made, so the receipt can land anywhere among them.
     */
    private suspend fun TestV2Agent.receiveTurnUpdates(
        beforeReceipt: List<JsonRpcMessage>,
        count: Int,
    ): List<V2SessionUpdate> =
        (beforeReceipt + transport.receiveTestMessages(count - beforeReceipt.size)).map { it.sessionUpdate().update }

    /**
     * Decodes this message from the agent as a `session/update`.
     */
    private fun JsonRpcMessage.sessionUpdate(): com.agentclientprotocol.model.v2.UpdateSessionNotification =
        ACPJson.decodeFromJsonElement(
            AcpMethod.ClientMethods.V2.SessionUpdate.serializer,
            assertNotNull(assertIs<JsonRpcNotification>(this).params),
        )

    /** Completes once every notification fired before this call has been handled. */
    private fun TestV2Agent.barrier(): CompletableDeferred<Unit> {
        val reached = CompletableDeferred<Unit>()
        agent.protocol.setNotificationHandler(BarrierMethod) { reached.complete(Unit) }
        transport.fireTestNotification(
            BarrierMethod.methodName,
            ACPJson.encodeToJsonElement(BarrierMethod.serializer, BarrierNotification()),
        )
        return reached
    }

    @Test
    fun `a v2 agent speaks v2`() {
        withTestV2Agent(TestV2Support()) { testAgent ->
            val (response) = testAgent.testInitialize(v2InitializeRequest())
            assertEquals(PROTOCOL_VERSION_V2, assertNotNull(response).protocolVersion)
        }
    }

    @Test
    fun `a v1 agent answers a v2 request with v1`() {
        // Negotiation, not a refusal: the payload is read with v1 types — the only shape this Agent has
        // ever accepted — and the answer names the version it does speak, which the client then acts on.
        withTestAgent { testAgent ->
            val received = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.Initialize.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
                    v2InitializeRequest()
                )
            )
            val response = received.last() as JsonRpcSuccessResponse
            assertIs<JsonRpcSuccessResponse>(response, "a v1 agent negotiates instead of refusing")
            assertEquals(LATEST_PROTOCOL_VERSION, assertNotNull(response.result).jsonObject["protocolVersion"]?.jsonPrimitive?.int)
            assertEquals(LATEST_PROTOCOL_VERSION, testAgent.agent.protocol.negotiatedProtocolVersion)
            // The v2-only fields of the request are not something v1 types can carry.
            assertEquals(PROTOCOL_VERSION_V2, assertNotNull(testAgent.agentSupport.initializedWith).protocolVersion)
        }
    }

    @Test
    fun `a v2 agent answers a request for a later version with v2`() {
        for (requested in listOf(PROTOCOL_VERSION_V2 + 1, 65535)) {
            withTestV2Agent(TestV2Support()) { testAgent ->
                val (response) = testAgent.testInitialize(v2InitializeRequest().copy(protocolVersion = requested))
                assertEquals(PROTOCOL_VERSION_V2, assertNotNull(response).protocolVersion, "requested $requested")
                assertEquals(PROTOCOL_VERSION_V2, testAgent.agent.protocol.negotiatedProtocolVersion)
                assertEquals(requested, testAgent.agent.clientInfo.await().protocolVersion)
            }
        }
    }

    @Test
    fun `a v2 agent refuses a lower version as unsupported`() {
        val v1Shaped = ACPJson.encodeToJsonElement(
            AcpMethod.AgentMethods.V1.Initialize.requestSerializer,
            InitializeRequest(LATEST_PROTOCOL_VERSION),
        )
        val v2Shaped = ACPJson.encodeToJsonElement(
            AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
            v2InitializeRequest().copy(protocolVersion = 0),
        )
        for ((requested, params) in listOf(LATEST_PROTOCOL_VERSION to v1Shaped, 0 to v2Shaped)) {
            withTestV2Agent(TestV2Support()) { testAgent ->
                val received = testAgent.transport.fireTestRequest(AcpMethod.AgentMethods.V2.Initialize.methodName, params)

                val error = assertNotNull((received.last() as JsonRpcErrorResponse).error)
                assertEquals(-32022, error.code, "requested $requested")
                assertEquals(
                    buildJsonObject {
                        put("requested", requested)
                        putJsonArray("supported") { add(PROTOCOL_VERSION_V2) }
                    },
                    error.data,
                )
                assertFalse(testAgent.agent.clientInfo.isCompleted)
                assertNull(testAgent.agent.protocol.negotiatedProtocolVersion)
            }
        }
    }

    @Test
    fun `a v2 agent serves session methods only after a successful initialize`() {
        withTestV2Agent(TestV2Support()) { testAgent ->
            suspend fun newSession(): JsonRpcMessage = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.SessionNew.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V2.SessionNew.requestSerializer,
                    com.agentclientprotocol.model.v2.NewSessionRequest(cwd = "."),
                ),
            ).last()

            assertEquals(-32600, assertIs<JsonRpcErrorResponse>(newSession()).error.code, "before initialize")

            // A version mismatch does not initialize the connection.
            val (refused) = testAgent.testInitialize(v2InitializeRequest().copy(protocolVersion = 0))
            assertNull(refused)
            assertEquals(-32600, assertIs<JsonRpcErrorResponse>(newSession()).error.code, "after a -32022 refusal")

            testAgent.testInitialize(v2InitializeRequest())
            assertIs<JsonRpcSuccessResponse>(newSession(), "after initialize")
        }
    }

    @Test
    fun `a v2 agent refuses a malformed version as invalid params`() {
        val malformed = listOf(null, JsonPrimitive(-1), JsonPrimitive(65536), JsonPrimitive("2"), JsonPrimitive(2.5))
        for (protocolVersion in malformed) {
            withTestV2Agent(TestV2Support()) { testAgent ->
                val params = buildJsonObject {
                    ACPJson.encodeToJsonElement(
                        AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
                        v2InitializeRequest(),
                    ).jsonObject.forEach { (key, value) -> if (key != "protocolVersion") put(key, value) }
                    if (protocolVersion != null) put("protocolVersion", protocolVersion)
                }
                val received = testAgent.transport.fireTestRequest(AcpMethod.AgentMethods.V2.Initialize.methodName, params)

                val error = assertNotNull((received.last() as JsonRpcErrorResponse).error)
                assertEquals(-32602, error.code, "protocolVersion $protocolVersion")
                assertFalse(testAgent.agent.clientInfo.isCompleted)
            }
        }
    }

    @Test
    fun `an unknown requested version is answered as v1`() {
        withTestAgent { testAgent ->
            // A client from the future sends a shape nobody here knows; v1 is the most permissive one.
            val (response) = testAgent.testInitialize(InitializeRequest(protocolVersion = 10))
            assertEquals(LATEST_PROTOCOL_VERSION, assertNotNull(response).protocolVersion)
        }
    }

    @Test
    fun `a raw v2 client exchanges v2 shaped initialize payloads`() {
        val v2Support = TestV2Support()
        withTestV2Agent(v2Support) { testAgent ->
            val clientInfo = testAgent.agent.clientInfo
            assertFalse(clientInfo.isCompleted)

            // Hand-written v2 params, so the assertions cannot pass just because both sides of the SDK
            // agree on a wrong shape.
            val params = buildJsonObject {
                put("protocolVersion", PROTOCOL_VERSION_V2)
                putJsonObject("info") {
                    put("name", "raw-v2-client")
                    put("version", "1.0.0")
                }
                putJsonObject("capabilities") {
                    putJsonObject("elicitation") {}
                }
            }
            val received = testAgent.transport.fireTestRequest(AcpMethod.AgentMethods.V2.Initialize.methodName, params)
            val result = assertNotNull((received.last() as JsonRpcSuccessResponse).result).jsonObject

            assertEquals(PROTOCOL_VERSION_V2, result["protocolVersion"]?.jsonPrimitive?.int)
            // v2 names, and none of the v1 ones.
            assertNotNull(result["info"], "a v2 response must carry `info`")
            assertNull(result["agentInfo"], "`agentInfo` is the v1 name and must not appear")
            assertNull(result["agentCapabilities"], "`agentCapabilities` is the v1 name and must not appear")
            // Capabilities are presence objects in v2, never booleans.
            val capabilities = assertNotNull(result["capabilities"]).jsonObject
            val session = assertNotNull(capabilities["session"]).jsonObject
            assertNotNull(assertNotNull(session["prompt"]).jsonObject["image"], "`{}` means supported")
            assertNull(capabilities["loadSession"], "v2 has no `loadSession`")

            // The implementation got the v2 types, and the agent reports them back.
            val seen = assertNotNull(v2Support.initializedWith)
            assertEquals(PROTOCOL_VERSION_V2, seen.protocolVersion)
            assertNotNull(seen.capabilities.elicitation)
            assertEquals("raw-v2-client", seen.implementation.name)
            assertEquals(seen, clientInfo.await())
        }
    }

    @Test
    fun `a v2 agent does not serve the v1 session methods`() {
        withTestV2Agent(TestV2Support()) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())

            // `session/load` does not exist in v2 at all — v2 replaced it with `session/resume` — so it
            // must be refused rather than served with v1 types.
            val received = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionLoad.methodName,
                buildJsonObject {
                    put("sessionId", "some-session")
                    put("cwd", ".")
                    put("mcpServers", buildJsonArray { })
                }
            )
            val error = assertNotNull((received.last() as JsonRpcErrorResponse).error)
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, error.code, "unexpected error: $error")
        }
    }

    /** A v2 session whose turn holds at a gate before reporting itself idle. */
    private class GatedV2Session(override val sessionId: SessionId) : V2AgentSession {
        val turnStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override fun prompt(
            content: List<com.agentclientprotocol.model.v2.ContentBlock>,
            _meta: kotlinx.serialization.json.JsonElement?,
        ) = flow<UpdateWithMeta> {
            emit(v2UserMessage("v2-user-1"))
            emit(
                com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate(
                    com.agentclientprotocol.model.v2.StateUpdate.Running()
                )
            )
            turnStarted.complete(Unit)
            release.await()
            emit(
                com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate(
                    com.agentclientprotocol.model.v2.StateUpdate.Idle(
                        stopReason = com.agentclientprotocol.model.v2.StopReason.EndTurn
                    )
                )
            )
        }
    }

    private class GatedV2Support : V2AgentSupport {
        val sessions = mutableListOf<GatedV2Session>()

        override suspend fun initialize(clientInfo: V2ClientInfo) = V2AgentInfo(
            implementation = Implementation(name = "test-agent-v2", version = "1.0.0")
        )

        override suspend fun createSession(
            parameters: V2SessionCreationParameters,
            client: V2ClientOperations,
        ): V2AgentSession = GatedV2Session(SessionId("v2-gated-${sessions.size + 1}")).also { sessions += it }
    }

    /**
     * A v2 session that inserts the user message, streams one agent message, and reports the turn as idle.
     */
    private class TestV2Session(override val sessionId: SessionId) : V2AgentSession {
        val cancelled = CompletableDeferred<Unit>()
        var promptSeen: List<com.agentclientprotocol.model.v2.ContentBlock>? = null

        override fun prompt(
            content: List<com.agentclientprotocol.model.v2.ContentBlock>,
            _meta: kotlinx.serialization.json.JsonElement?,
        ) = flow<UpdateWithMeta> {
            promptSeen = content
            emit(v2UserMessage("v2-user-1"))
            emit(
                com.agentclientprotocol.model.v2.SessionUpdate.AgentMessageChunk(
                    com.agentclientprotocol.model.v2.ContentChunk(
                        messageId = com.agentclientprotocol.model.MessageId("v2-message-1"),
                        content = com.agentclientprotocol.model.v2.ContentBlock.Text("hello from v2"),
                    )
                )
            )
            // v2 has no stop reason in the prompt response: the turn's outcome is an update.
            emit(
                com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate(
                    com.agentclientprotocol.model.v2.StateUpdate.Idle(
                        stopReason = com.agentclientprotocol.model.v2.StopReason.EndTurn
                    )
                )
            )
        }

        override suspend fun cancel() {
            cancelled.complete(Unit)
        }
    }

    private class SessionV2Support : V2AgentSupport {
        val sessions = mutableListOf<TestV2Session>()

        override suspend fun initialize(clientInfo: V2ClientInfo) =
            V2AgentInfo(implementation = Implementation(name = "test-agent-v2", version = "1.0.0"))

        override suspend fun createSession(
            parameters: V2SessionCreationParameters,
            client: V2ClientOperations,
        ): V2AgentSession =
            TestV2Session(SessionId("v2-session-${sessions.size + 1}")).also { sessions += it }
    }

    @Test
    fun `a v2 connection runs a full prompt turn`() {
        val support = SessionV2Support()
        withTestV2Agent(support) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())

            val (newSession) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionNew,
                com.agentclientprotocol.model.v2.NewSessionRequest(cwd = ".")
            )
            val sessionId = assertNotNull(newSession).sessionId
            assertEquals(SessionId("v2-session-1"), sessionId)

            val (promptResponse, notificationsBeforeResponse) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionPrompt,
                com.agentclientprotocol.model.v2.PromptRequest(
                    sessionId = sessionId,
                    prompt = listOf(com.agentclientprotocol.model.v2.ContentBlock.Text("hi")),
                )
            )
            assertEquals(MessageId("v2-user-1"), assertNotNull(promptResponse).messageId)

            // The updates went out as v2 `session/update` notifications, in order.
            val updates = testAgent.receiveTurnUpdates(notificationsBeforeResponse, 3)
            assertEquals(3, updates.size, "expected the user message, a message chunk and the idle state, got $updates")
            assertIs<V2SessionUpdate.UserMessage>(updates[0])
            val chunk = assertIs<com.agentclientprotocol.model.v2.SessionUpdate.AgentMessageChunk>(updates[1])
            assertEquals(
                "hello from v2",
                (chunk.chunk.content as com.agentclientprotocol.model.v2.ContentBlock.Text).text,
            )
            val state = assertIs<com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate>(updates[2])
            val idle = assertIs<com.agentclientprotocol.model.v2.StateUpdate.Idle>(state.state)
            assertEquals(com.agentclientprotocol.model.v2.StopReason.EndTurn, idle.stopReason)

            assertEquals(1, assertNotNull(support.sessions.single().promptSeen).size)
        }
    }

    @Test
    fun `a cancelled turn is reported by the implementation, not cut short by the SDK`() {
        // v2 requires the agent to keep reporting after `session/cancel`: updates MAY follow, and an idle
        // update with the `cancelled` stop reason MUST be the last one. So the SDK must not kill the turn.
        // https://agentclientprotocol.com/protocol/v2/prompt-lifecycle#cancellation
        val cancelRequested = CompletableDeferred<Unit>()
        val turnStarted = CompletableDeferred<Unit>()
        val session = object : V2AgentSession {
            override val sessionId = SessionId("v2-session-1")

            override fun prompt(
                content: List<com.agentclientprotocol.model.v2.ContentBlock>,
                _meta: kotlinx.serialization.json.JsonElement?,
            ) = flow<UpdateWithMeta> {
                emit(v2UserMessage("v2-user-1"))
                emit(
                    com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate(
                        com.agentclientprotocol.model.v2.StateUpdate.Running()
                    )
                )
                turnStarted.complete(Unit)
                cancelRequested.await()
                // Allowed after the cancel, as long as it comes before the idle report.
                emit(
                    com.agentclientprotocol.model.v2.SessionUpdate.AgentMessageChunk(
                        com.agentclientprotocol.model.v2.ContentChunk(
                            messageId = com.agentclientprotocol.model.MessageId("v2-message-1"),
                            content = com.agentclientprotocol.model.v2.ContentBlock.Text("winding down"),
                        )
                    )
                )
                emit(
                    com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate(
                        com.agentclientprotocol.model.v2.StateUpdate.Idle(
                            stopReason = com.agentclientprotocol.model.v2.StopReason.Cancelled
                        )
                    )
                )
            }

            override suspend fun cancel() {
                cancelRequested.complete(Unit)
            }
        }
        val support = object : V2AgentSupport {
            override suspend fun initialize(clientInfo: V2ClientInfo) =
                V2AgentInfo(implementation = Implementation(name = "test-agent-v2", version = "1.0.0"))

            override suspend fun createSession(
            parameters: V2SessionCreationParameters,
            client: V2ClientOperations,
        ): V2AgentSession = session
        }

        withTestV2Agent(support) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val (newSession) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionNew,
                com.agentclientprotocol.model.v2.NewSessionRequest(cwd = ".")
            )
            val sessionId = assertNotNull(newSession).sessionId

            val (promptResponse, notificationsBeforeResponse) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionPrompt,
                com.agentclientprotocol.model.v2.PromptRequest(
                    sessionId = sessionId,
                    prompt = listOf(com.agentclientprotocol.model.v2.ContentBlock.Text("hi")),
                )
            )
            assertNotNull(promptResponse, "the agent must accept the prompt before the turn finishes")
            val opening = testAgent.receiveTurnUpdates(notificationsBeforeResponse, 2)
            assertIs<V2SessionUpdate.UserMessage>(opening[0])
            assertIs<com.agentclientprotocol.model.v2.StateUpdate.Running>(
                assertIs<com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate>(opening[1]).state
            )

            // Without waiting the cancel can arrive before the turn registers, and then the test would
            // pass whether or not the SDK cuts the turn short.
            withTimeout(5.seconds) { turnStarted.await() }
            testAgent.testNotification(
                AcpMethod.AgentMethods.V2.SessionCancel,
                com.agentclientprotocol.model.v2.CancelSessionNotification(sessionId)
            )

            val updates = testAgent.receiveTurnUpdates(emptyList(), 2)
            // The post-cancel chunk -> idle(cancelled), in that order.
            assertEquals(2, updates.size, "expected a chunk and the idle report, got $updates")
            assertIs<com.agentclientprotocol.model.v2.SessionUpdate.AgentMessageChunk>(updates[0])
            val last = assertIs<com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate>(updates[1])
            val idle = assertIs<com.agentclientprotocol.model.v2.StateUpdate.Idle>(last.state)
            assertEquals(com.agentclientprotocol.model.v2.StopReason.Cancelled, idle.stopReason)
        }
    }

    @Test
    fun `a v2 connection does not affect another connection speaking v1`() {
        // A `Protocol` is one connection: the ktor server builds it inside `webSocket { }`
        // (AcpKtorServerExtensions.kt:18-21), stdio builds one per pipe pair. Each connection gets the
        // agent for the version it speaks, while the support objects behind them are shared — that is the
        // realistic setup — and still one client's v2 must not touch another client's v1.
        val sharedV1Support = TestAgentSupport(echoPromptHandler)
        val sharedV2Support = SessionV2Support()

        runBlocking {
            val v2Transport = TestTransport(5.seconds)
            val v2Protocol = Protocol(this, v2Transport)
            V2Agent(v2Protocol, sharedV2Support)
            v2Protocol.start()

            val v1Transport = TestTransport(5.seconds)
            val v1Protocol = Protocol(this, v1Transport)
            val v1Agent = Agent(v1Protocol, sharedV1Support)
            v1Protocol.start()

            val v2Initialize = v2Transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.Initialize.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
                    v2InitializeRequest()
                )
            )
            assertNotNull((v2Initialize.last() as JsonRpcSuccessResponse).result)

            // The second connection is untouched: v1 initialize and a v1 session still work.
            val v1Initialize = v1Transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.Initialize.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V1.Initialize.requestSerializer,
                    InitializeRequest(LATEST_PROTOCOL_VERSION)
                )
            )
            val v1Response = ACPJson.decodeFromJsonElement(
                AcpMethod.AgentMethods.V1.Initialize.responseSerializer,
                assertNotNull((v1Initialize.last() as JsonRpcSuccessResponse).result)
            )
            assertEquals(LATEST_PROTOCOL_VERSION, v1Response.protocolVersion)
            assertEquals(LATEST_PROTOCOL_VERSION, v1Agent.protocol.negotiatedProtocolVersion)

            val v1Session = v1Transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionNew.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V1.SessionNew.requestSerializer,
                    NewSessionRequest(cwd = ".", mcpServers = emptyList())
                )
            )
            assertIs<JsonRpcSuccessResponse>(
                v1Session.last(),
                "a v1 session must still be servable while another connection speaks v2",
            )

            v2Protocol.close()
            v1Protocol.close()
        }
    }

    @Test
    fun `request cancellation works on a v2 connection`() {
        // `$/cancelRequest` belongs to the protocol, not to a version, so it is registered by
        // `Protocol.start()` and has to reach a request a v2 agent is still serving.
        val v2Support = object : V2AgentSupport {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()

            override suspend fun createSession(
            parameters: V2SessionCreationParameters,
            client: V2ClientOperations,
        ): V2AgentSession =
                TestV2Session(SessionId("v2-session"))

            override suspend fun initialize(clientInfo: V2ClientInfo): V2AgentInfo {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled.complete(Unit)
                    throw e
                }
            }
        }
        withTestV2Agent(v2Support) { testAgent ->
            val requestId = RequestId.create(1)
            val inFlight = async {
                testAgent.transport.fireTestRequest(
                    AcpMethod.AgentMethods.V2.Initialize.methodName,
                    ACPJson.encodeToJsonElement(
                        AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
                        v2InitializeRequest()
                    ),
                    requestId,
                )
            }
            v2Support.started.await()

            testAgent.transport.fireTestNotification(
                AcpMethod.MetaMethods.CancelRequest.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.MetaMethods.CancelRequest.serializer,
                    CancelRequestNotification(requestId)
                )
            )

            // Fails by timeout if the cancel notification was swallowed by the version switch.
            withTimeout(5.seconds) { v2Support.cancelled.await() }
            inFlight.cancel()
        }
    }

    @Test
    fun `a cancel for an already answered prompt leaves the turn running`() {
        /*
         * v2 answers session/prompt once the user message is inserted, so by the time the rest of the turn
         * flows the request is settled and a $/cancel_request for its id can only be redundant. Acting on it
         * would discard the rest of the turn, including the idle update that MUST end it.
         * https://agentclientprotocol.com/protocol/v2/draft/cancellation
         */
        val support = GatedV2Support()
        withTestV2Agent(support) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val (newSession) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionNew,
                com.agentclientprotocol.model.v2.NewSessionRequest(cwd = "."),
            )
            val sessionId = assertNotNull(newSession).sessionId
            val session = support.sessions.single()

            val promptId = RequestId.create(99)
            val prompt = AcpMethod.AgentMethods.V2.SessionPrompt
            val promptReplies = testAgent.transport.fireTestRequest(
                prompt.methodName,
                ACPJson.encodeToJsonElement(
                    prompt.requestSerializer,
                    com.agentclientprotocol.model.v2.PromptRequest(
                        sessionId,
                        listOf(com.agentclientprotocol.model.v2.ContentBlock.Text("hi")),
                    ),
                ),
                promptId,
            )
            assertIs<JsonRpcSuccessResponse>(promptReplies.last())
            withTimeout(5.seconds) { session.turnStarted.await() }
            // The turn's opening updates, consumed here so the tail read after the cancel is unambiguous.
            val opening = testAgent.receiveTurnUpdates(promptReplies.dropLast(1), 2)
            assertIs<V2SessionUpdate.UserMessage>(opening[0])
            assertIs<com.agentclientprotocol.model.v2.StateUpdate.Running>(
                assertIs<com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate>(opening[1]).state
            )

            testAgent.transport.fireTestNotification(
                AcpMethod.MetaMethods.CancelRequest.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.MetaMethods.CancelRequest.serializer,
                    CancelRequestNotification(promptId),
                ),
            )
            // Firing a notification says nothing about when its handler runs, and an ignored cancel has no
            // observable effect to wait on, waiting for the barrier explicitly.
            withTimeout(5.seconds) { testAgent.barrier().await() }

            session.release.complete(Unit)
            val update = testAgent.receiveSessionUpdate()
            assertEquals(sessionId, update.sessionId)
            val idle = assertIs<com.agentclientprotocol.model.v2.StateUpdate.Idle>(
                assertIs<com.agentclientprotocol.model.v2.SessionUpdate.StateUpdate>(update.update).state
            )
            assertEquals(com.agentclientprotocol.model.v2.StopReason.EndTurn, idle.stopReason)
        }
    }

    @Test
    fun `session new reports the commands the session starts with`() {
        val commands = listOf(V2AvailableCommand("plan", "Make a plan"))
        val support = object : V2AgentSupport {
            override suspend fun initialize(clientInfo: V2ClientInfo) =
                V2AgentInfo(implementation = Implementation(name = "test-agent-v2", version = "1.0.0"))

            override suspend fun createSession(
                parameters: V2SessionCreationParameters,
                client: V2ClientOperations,
            ): V2AgentSession = object : V2AgentSession {
                override val sessionId = SessionId("v2-commands")
                override val availableCommands = commands

                override fun prompt(content: List<V2ContentBlock>, _meta: JsonElement?) = emptyFlow<UpdateWithMeta>()
            }
        }
        withTestV2Agent(support) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val (newSession) = testAgent.testRequest(AcpMethod.AgentMethods.V2.SessionNew, V2NewSessionRequest(cwd = "."))
            assertEquals(commands, assertNotNull(newSession).availableCommands)
        }
    }

    @Test
    fun `negotiated version is retained for the connection`() {
        withTestAgent { testAgent ->
            assertNull(testAgent.agent.protocol.negotiatedProtocolVersion)

            testAgent.testInitialize(InitializeRequest(LATEST_PROTOCOL_VERSION))
            assertEquals(LATEST_PROTOCOL_VERSION, testAgent.agent.protocol.negotiatedProtocolVersion)
        }
    }

    @Test
    fun `a v2 agent refuses a v1 initialize and keeps serving v2`() {
        val v2Support = TestV2Support()
        withTestV2Agent(v2Support) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())

            val received = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.Initialize.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V1.Initialize.requestSerializer,
                    InitializeRequest(LATEST_PROTOCOL_VERSION),
                ),
            )

            assertEquals(-32022, assertNotNull((received.last() as JsonRpcErrorResponse).error).code)

            val (newSession) = testAgent.testRequest(
                AcpMethod.AgentMethods.V2.SessionNew,
                com.agentclientprotocol.model.v2.NewSessionRequest(cwd = "."),
            )
            assertNotNull(newSession, "the v2 handlers must remain installed")
        }
    }

    @Test
    fun `a repeated initialize keeps the negotiated version`() {
        withTestAgent { testAgent ->
            testAgent.testInitialize(InitializeRequest(LATEST_PROTOCOL_VERSION))

            // Another handshake, this time asking for v2: still answered as v1, and the connection does
            // not move.
            val received = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.Initialize.methodName,
                ACPJson.encodeToJsonElement(
                    AcpMethod.AgentMethods.V2.Initialize.requestSerializer,
                    v2InitializeRequest(),
                ),
            )
            val response = received.last() as JsonRpcSuccessResponse
            assertIs<JsonRpcSuccessResponse>(response)
            assertEquals(LATEST_PROTOCOL_VERSION, assertNotNull(response.result).jsonObject["protocolVersion"]?.jsonPrimitive?.int)
            assertEquals(LATEST_PROTOCOL_VERSION, testAgent.agent.protocol.negotiatedProtocolVersion)

            val (newSession) = testAgent.testNewSession(NewSessionRequest(cwd = ".", mcpServers = emptyList()))
            assertNotNull(newSession, "the v1 handlers must remain installed")
        }
    }

    @Test
    fun `create new session`() {
        withInitializedTestAgent { testAgent ->
            val (response) = testAgent.testNewSession(NewSessionRequest(cwd = ".", mcpServers = emptyList()))
            assertNotNull(response)
            assertTrue(response.sessionId in testAgent.agentSupport.createdSessions)
        }
    }

    @Test
    fun `simple prompt turn`() {
        withTestAgentSession(promptHandler = echoPromptHandler) { testAgent, _ ->
            testAgent.simplePrompt("hello").let { (response, updates) ->
                assertEquals(StopReason.END_TURN, response.stopReason)
                assertEquals(1, updates.size)

                val message = updates.filterIsInstance<SessionUpdate.AgentMessageChunk>()
                    .map { (it.content as? ContentBlock.Text)?.text }
                    .firstOrNull()
                assertEquals("hello", message)
            }

            testAgent.simplePrompt("world").let { (response, updates) ->
                assertEquals(StopReason.END_TURN, response.stopReason)
                assertEquals(1, updates.size)

                val message = updates.filterIsInstance<SessionUpdate.AgentMessageChunk>()
                    .map { (it.content as? ContentBlock.Text)?.text }
                    .firstOrNull()
                assertEquals("world", message)
            }
        }
    }

    @Test
    fun `prompt cancellation`() {
        withTestAgentSession(promptHandler = delayEchoPromptHandler(2.seconds)) { testAgent, session ->
            val deferredResponse = async { testAgent.simplePrompt("hello").first }
            delay(1.seconds)
            testAgent.testCancel(CancelNotification(session.sessionId))

            val response = deferredResponse.await()
            assertEquals(StopReason.CANCELLED, response.stopReason)
        }
    }

    /*
     * The SDK runs one turn at a time per session, and a cancelled turn still runs until it answers. A prompt sent
     * while the cancelled turn winds down is rejected, and the next prompt after the answer runs and can be
     * cancelled.
     */
    @Test
    fun `a prompt sent before the cancelled turn answers is rejected`() {
        val started = Channel<String>(Channel.UNLIMITED)
        val firstCancelled = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val promptHandler: PromptHandler = { content ->
            val text = assertIs<ContentBlock.Text>(content.single()).text
            started.send(text)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                if (text == "first") {
                    // Holds the cancelled turn open after the SDK's cancel() has returned.
                    firstCancelled.complete(Unit)
                    withContext(NonCancellable) { releaseFirst.await() }
                }
                throw e
            }
        }
        withTestAgentSession(promptHandler = promptHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(101))
            assertEquals("first", withTimeout(5.seconds) { started.receive() })
            testAgent.testCancel(CancelNotification(session.sessionId))
            withTimeout(5.seconds) { firstCancelled.await() }

            try {
                testAgent.firePrompt(session.sessionId, "early", RequestId.create(102))
                testAgent.receivePromptRejection(RequestId.create(102))
            } finally {
                releaseFirst.complete(Unit)
            }
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(101)).stopReason)

            testAgent.firePrompt(session.sessionId, "next", RequestId.create(103))
            assertEquals("next", withTimeout(5.seconds) { started.receive() })
            testAgent.testCancel(CancelNotification(session.sessionId))
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(103)).stopReason)
        }
    }

    @Test
    fun `a rejected overlapping prompt leaves the running turn cancellable`() {
        val started = CompletableDeferred<Unit>()
        val promptHandler: PromptHandler = {
            started.complete(Unit)
            awaitCancellation()
        }
        withTestAgentSession(promptHandler = promptHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(201))
            withTimeout(5.seconds) { started.await() }

            testAgent.firePrompt(session.sessionId, "overlapping", RequestId.create(202))
            testAgent.receivePromptRejection(RequestId.create(202))

            testAgent.testCancel(CancelNotification(session.sessionId))
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(201)).stopReason)
        }
    }

    /*
     * AgentSession.cancel() returns after the turn's activities are cancelled, and the turn's flow may end before
     * that. The agent MUST answer the cancelled prompt only after all ongoing operations are aborted and pending
     * updates are sent, so updates sent from the session's cancel() precede the response.
     * https://agentclientprotocol.com/protocol/prompt-turn#cancellation
     */
    @Test
    fun `a cancelled turn answers only after the session's cancel returns`() {
        val started = CompletableDeferred<Unit>()
        val stopTurn = CompletableDeferred<Unit>()
        val turnEnded = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()

        val promptHandler: PromptHandler = {
            started.complete(Unit)
            try {
                stopTurn.await()
                emit(Event.PromptResponseEvent(PromptResponse(StopReason.CANCELLED)))
            } finally {
                turnEnded.complete(Unit)
            }
        }

        val cancelHandler: CancelHandler = {
            stopTurn.complete(Unit)
            releaseCancel.await()
            currentCoroutineContext().client.notify(SessionUpdate.AgentMessageChunk(ContentBlock.Text("cleanup")))
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(301))
            withTimeout(5.seconds) { started.await() }
            testAgent.testCancel(CancelNotification(session.sessionId))
            withTimeout(5.seconds) { turnEnded.await() }

            /*
             * The absence of a reply can only be observed for a while: the turn has ended, so without the fix
             * the reply is sent right away.
             */
            val early = withTimeoutOrNull(300.milliseconds) { testAgent.transport.receiveTestMessages(1) }
            assertNull(early, "The cancelled turn answered before the session's cancel returned")

            releaseCancel.complete(Unit)
            val update = assertIs<JsonRpcNotification>(testAgent.transport.receiveTestMessages(1).singleOrNull())
            assertEquals(AcpMethod.ClientMethods.V1.SessionUpdate.methodName, update.method)
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(301)).stopReason)
        }
    }

    /*
     * Two session/cancel notifications for one turn run AgentSession.cancel() concurrently. The turn answers only
     * after both have returned, so the updates sent from either precede the response.
     */
    @Test
    fun `a turn cancelled twice answers only after both of the session's cancels return`() {
        val started = CompletableDeferred<Unit>()
        val turnEnded = CompletableDeferred<Unit>()
        val cancelCount = AtomicInteger()
        val cancelGates = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)

        val promptHandler: PromptHandler = {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                turnEnded.complete(Unit)
            }
        }

        val cancelHandler: CancelHandler = {
            val index = cancelCount.incrementAndGet()
            val release = CompletableDeferred<Unit>()
            cancelGates.send(release)
            release.await()
            currentCoroutineContext().client.notify(SessionUpdate.AgentMessageChunk(ContentBlock.Text("cleanup $index")))
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(361))
            withTimeout(5.seconds) { started.await() }
            testAgent.testCancel(CancelNotification(session.sessionId))
            testAgent.testCancel(CancelNotification(session.sessionId))
            val releaseFirst = withTimeout(5.seconds) { cancelGates.receive() }
            val releaseSecond = withTimeout(5.seconds) { cancelGates.receive() }

            releaseFirst.complete(Unit)
            assertEquals("cleanup 1", testAgent.receiveAgentMessageText())
            withTimeout(5.seconds) { turnEnded.await() }

            /*
             * The absence of a reply can only be observed for a while: the first cancel has returned and the turn
             * has ended, so a turn that waited for one cancel only would answer right away.
             */
            val early = withTimeoutOrNull(300.milliseconds) { testAgent.transport.receiveTestMessages(1) }
            assertNull(early, "The cancelled turn answered before the second cancel returned")

            releaseSecond.complete(Unit)
            assertEquals("cleanup 2", testAgent.receiveAgentMessageText())
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(361)).stopReason)
        }
    }

    /*
     * The session's cancel() may stop the turn cooperatively, so its flow ends normally before the SDK cancels the
     * job. The client cancelled the turn, so the agent MUST answer with the `cancelled` stop reason.
     * https://agentclientprotocol.com/protocol/prompt-turn#cancellation
     */
    @Test
    fun `a turn stopped cooperatively by the session's cancel answers cancelled`() {
        val started = CompletableDeferred<Unit>()
        val stopTurn = CompletableDeferred<Unit>()
        val turnEnded = CompletableDeferred<Unit>()

        val promptHandler: PromptHandler = {
            started.complete(Unit)
            stopTurn.await()
            turnEnded.complete(Unit)
        }

        val cancelHandler: CancelHandler = {
            stopTurn.complete(Unit)
            turnEnded.await()
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(321))
            withTimeout(5.seconds) { started.await() }
            testAgent.testCancel(CancelNotification(session.sessionId))
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(321)).stopReason)
        }
    }

    /*
     * Control for the cooperative stop: a response the turn emits itself is kept, even after a cancel.
     */
    @Test
    fun `a turn stopped cooperatively keeps the response it emitted`() {
        val started = CompletableDeferred<Unit>()
        val stopTurn = CompletableDeferred<Unit>()
        val turnEnded = CompletableDeferred<Unit>()

        val promptHandler: PromptHandler = {
            started.complete(Unit)
            stopTurn.await()
            emit(Event.PromptResponseEvent(PromptResponse(StopReason.MAX_TOKENS)))
            turnEnded.complete(Unit)
        }

        val cancelHandler: CancelHandler = {
            stopTurn.complete(Unit)
            turnEnded.await()
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(331))
            withTimeout(5.seconds) { started.await() }
            testAgent.testCancel(CancelNotification(session.sessionId))
            assertEquals(StopReason.MAX_TOKENS, testAgent.receivePromptResponse(RequestId.create(331)).stopReason)
        }
    }

    /*
     * Aborting an operation from the session's cancel() often makes it throw, for example an HTTP client's
     * IOException("Canceled"). The agent MUST catch such errors and answer with the `cancelled` stop reason, and
     * still only after the session's cancel() returns.
     * https://agentclientprotocol.com/protocol/prompt-turn#cancellation
     */
    @Test
    fun `a turn that fails after the session's cancel answers cancelled after the cancel returns`() {
        val started = CompletableDeferred<Unit>()
        val stopTurn = CompletableDeferred<Unit>()
        val turnEnded = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()

        val promptHandler: PromptHandler = {
            started.complete(Unit)
            try {
                stopTurn.await()
                throw IllegalStateException("Canceled")
            } finally {
                turnEnded.complete(Unit)
            }
        }

        val cancelHandler: CancelHandler = {
            stopTurn.complete(Unit)
            releaseCancel.await()
            currentCoroutineContext().client.notify(SessionUpdate.AgentMessageChunk(ContentBlock.Text("cleanup")))
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(341))
            withTimeout(5.seconds) { started.await() }
            testAgent.testCancel(CancelNotification(session.sessionId))
            withTimeout(5.seconds) { turnEnded.await() }

            /*
             * The absence of a reply can only be observed for a while: the turn has failed, so without the fix
             * the error reply is sent right away.
             */
            val early = withTimeoutOrNull(300.milliseconds) { testAgent.transport.receiveTestMessages(1) }
            assertNull(early, "The failed cancelled turn answered before the session's cancel returned")

            releaseCancel.complete(Unit)
            val update = assertIs<JsonRpcNotification>(testAgent.transport.receiveTestMessages(1).singleOrNull())
            assertEquals(AcpMethod.ClientMethods.V1.SessionUpdate.methodName, update.method)
            assertEquals(StopReason.CANCELLED, testAgent.receivePromptResponse(RequestId.create(341)).stopReason)
        }
    }

    /*
     * Control for the failed cancelled turn: a turn that fails without a cancel still answers with the error.
     */
    @Test
    fun `a turn that fails without a cancel answers with the error`() {
        val promptHandler: PromptHandler = {
            throw IllegalStateException("Turn failed")
        }

        withTestAgentSession(promptHandler = promptHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(351))
            val message = assertNotNull(testAgent.transport.receiveTestMessages(1).singleOrNull(), "No reply to the prompt")
            val error = assertIs<JsonRpcErrorResponse>(message)
            assertEquals(RequestId.create(351), error.id)
            assertEquals(JsonRpcErrorCode.INTERNAL_ERROR.code, error.error.code)
            assertEquals("Turn failed", error.error.message)
        }
    }

    /*
     * A session/cancel can arrive just after the turn has answered, and AgentSession.cancel() may still suspend.
     * The client may start the next turn meanwhile, and that turn was never asked to stop: it must not be
     * cancelled.
     */
    @Test
    fun `a cancel that arrives after the turn answered leaves the next prompt running`() {
        val started = Channel<String>(Channel.UNLIMITED)
        val cancelStarted = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        val cancelReturned = CompletableDeferred<Unit>()

        val promptHandler: PromptHandler = { content ->
            val text = assertIs<ContentBlock.Text>(content.single()).text
            started.send(text)
            if (text == "second") {
                /*
                 * Completed by the session's cancel() on the single handler thread, so this turn resumes only
                 * after the SDK's cancel() has finished with the active-prompt slot.
                 */
                cancelReturned.await()
            }
            emit(Event.PromptResponseEvent(PromptResponse(StopReason.END_TURN)))
        }

        val cancelHandler: CancelHandler = {
            cancelStarted.complete(Unit)
            releaseCancel.await()
            cancelReturned.complete(Unit)
        }

        withTestAgentSession(promptHandler = promptHandler, cancelHandler = cancelHandler) { testAgent, session ->
            testAgent.firePrompt(session.sessionId, "first", RequestId.create(311))
            assertEquals(StopReason.END_TURN, testAgent.receivePromptResponse(RequestId.create(311)).stopReason)
            testAgent.testCancel(CancelNotification(session.sessionId))
            withTimeout(5.seconds) { cancelStarted.await() }

            testAgent.firePrompt(session.sessionId, "second", RequestId.create(312))
            assertEquals("first", withTimeout(5.seconds) { started.receive() })
            assertEquals("second", withTimeout(5.seconds) { started.receive() })
            releaseCancel.complete(Unit)
            assertEquals(StopReason.END_TURN, testAgent.receivePromptResponse(RequestId.create(312)).stopReason)
        }
    }

    @Test
    fun `v1 session options returns method not found when unimplemented`() = runBlocking {
        val transport = TestTransport(5.seconds)
        val protocol = Protocol(this, transport)
        Agent(protocol, StatusV1Support())
        protocol.start()
        try {
            transport.testRequest(AcpMethod.AgentMethods.V1.Initialize, InitializeRequest(LATEST_PROTOCOL_VERSION))
            val response = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionOptions.methodName,
                buildJsonObject { put("cwd", "/work") },
            )
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, assertIs<JsonRpcErrorResponse>(response.last()).error.code)
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `v1 setup configOptions reach support for all methods`() = runBlocking {
        val seenSetupParams = mutableListOf<Pair<String, List<InitialSessionConfigOption>>>()
        val support = object : AgentSupport {
            override suspend fun initialize(clientInfo: com.agentclientprotocol.client.ClientInfo) = AgentInfo(
                capabilities = AgentCapabilities(
                    loadSession = true,
                    sessionCapabilities = SessionCapabilities(
                        fork = SessionForkCapabilities(),
                        resume = SessionResumeCapabilities(),
                        options = SessionOptionsCapabilities(),
                    ),
                ),
            )

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                seenSetupParams += "new" to sessionParameters.configOptions
                return TestAgentSession(SessionId("s-new"), echoPromptHandler)
            }

            override suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetupParams += "load" to sessionParameters.configOptions
                return TestAgentSession(sessionId, echoPromptHandler)
            }

            override suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetupParams += "fork" to sessionParameters.configOptions
                return TestAgentSession(SessionId("s-fork"), echoPromptHandler)
            }

            override suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetupParams += "resume" to sessionParameters.configOptions
                return TestAgentSession(sessionId, echoPromptHandler)
            }
        }
        val transport = TestTransport(5.seconds)
        val protocol = Protocol(this, transport)
        Agent(protocol, support)
        protocol.start()
        try {
            transport.testRequest(
                AcpMethod.AgentMethods.V1.Initialize,
                InitializeRequest(
                    LATEST_PROTOCOL_VERSION,
                    clientCapabilities = ClientCapabilities(
                        session = ClientSessionCapabilities(
                            configOptions = SessionConfigOptionsCapabilities(boolean = BooleanConfigOptionCapabilities()),
                        ),
                    ),
                ),
            )
            val explicitWireConfig = ACPJson.parseToJsonElement(
                """[{"configId":"model","type":"id","value":"model-2"},{"configId":"verbose","type":"boolean","value":false}]""",
            )
            val expectedFromWire = listOf(
                InitialSessionConfigOption(SessionConfigId("model"), SessionConfigOptionValue.StringValue("model-2")),
                InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(false)),
            )
            val wireNewResp = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionNew.methodName,
                buildJsonObject {
                    put("cwd", "/work")
                    put("mcpServers", JsonArray(emptyList()))
                    put("configOptions", explicitWireConfig)
                },
            )
            assertIs<JsonRpcSuccessResponse>(wireNewResp.last())
            val wireLoadResp = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionLoad.methodName,
                buildJsonObject {
                    put("sessionId", "s-wire")
                    put("cwd", "/work")
                    put("mcpServers", JsonArray(emptyList()))
                    put("configOptions", explicitWireConfig)
                },
            )
            assertIs<JsonRpcSuccessResponse>(wireLoadResp.last())
            val wireForkResp = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionFork.methodName,
                buildJsonObject {
                    put("sessionId", "s-wire")
                    put("cwd", "/work")
                    put("mcpServers", JsonArray(emptyList()))
                    put("configOptions", explicitWireConfig)
                },
            )
            assertIs<JsonRpcSuccessResponse>(wireForkResp.last())
            val wireResumeResp = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionResume.methodName,
                buildJsonObject {
                    put("sessionId", "s-wire")
                    put("cwd", "/work")
                    put("mcpServers", JsonArray(emptyList()))
                    put("configOptions", explicitWireConfig)
                },
            )
            assertIs<JsonRpcSuccessResponse>(wireResumeResp.last())

            assertEquals(
                listOf(
                    "new" to expectedFromWire,
                    "load" to expectedFromWire,
                    "fork" to expectedFromWire,
                    "resume" to expectedFromWire,
                ),
                seenSetupParams,
            )
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `v1 setup decoding rejects duplicate configIds`() = runBlocking {
        val transport = TestTransport(5.seconds)
        val protocol = Protocol(this, transport)
        Agent(protocol, StatusV1Support())
        protocol.start()
        try {
            transport.testRequest(AcpMethod.AgentMethods.V1.Initialize, InitializeRequest(LATEST_PROTOCOL_VERSION))
            val response = transport.fireTestRequest(
                AcpMethod.AgentMethods.V1.SessionNew.methodName,
                ACPJson.parseToJsonElement(
                    """{"cwd":"/work","mcpServers":[],"configOptions":[{"configId":"mode","value":"a"},{"configId":"mode","value":"b"}]}""",
                ),
            )
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, assertIs<JsonRpcErrorResponse>(response.last()).error.code)
        } finally {
            protocol.close()
        }
    }

    @Test
    fun `v1 runtime forwards agent config options unchanged`() = runBlocking {
        val select = SessionConfigOption.select(
            id = "model",
            name = "Model",
            currentValue = "model-1",
            options = SessionConfigSelectOptions.Flat(
                listOf(SessionConfigSelectOption(SessionConfigValueId("model-1"), "Model 1")),
            ),
        )
        val boolean = SessionConfigOption.boolean("verbose", "Verbose", true)
        val options = listOf(select, boolean)
        val sessionId = SessionId("s-1")
        val support = object : AgentSupport {
            override suspend fun initialize(clientInfo: com.agentclientprotocol.client.ClientInfo) = AgentInfo(
                capabilities = AgentCapabilities(
                    loadSession = true,
                    sessionCapabilities = SessionCapabilities(
                        fork = SessionForkCapabilities(),
                        resume = SessionResumeCapabilities(),
                        options = SessionOptionsCapabilities(),
                    ),
                ),
            )

            override suspend fun sessionOptions(request: SessionOptionsRequest) = SessionOptionsResponse(configOptions = options)

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession =
                object : AgentSession by TestAgentSession(sessionId, echoPromptHandler) {
                    override val configOptions = if (sessionParameters.cwd == "/boolean-only") listOf(boolean) else options

                    override suspend fun setConfigOption(
                        configId: SessionConfigId, value: SessionConfigOptionValue, _meta: JsonElement?,
                    ): SetSessionConfigOptionResponse {
                        currentCoroutineContext().client.notify(SessionUpdate.ConfigOptionUpdate(configOptions))
                        return SetSessionConfigOptionResponse(configOptions)
                    }
                }

            override suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters) = createSession(sessionParameters)
            override suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters) = createSession(sessionParameters)
            override suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters) = createSession(sessionParameters)
        }

        for (optedIn in listOf(false, true)) {
            val transport = TestTransport(5.seconds)
            val protocol = Protocol(this, transport)
            Agent(protocol, support)
            protocol.start()
            try {
                val (preinitialized) = transport.testRequest(
                    AcpMethod.AgentMethods.V1.SessionOptions,
                    SessionOptionsRequest("/work"),
                )
                assertEquals(options, assertNotNull(preinitialized).configOptions)

                val capabilities = ClientCapabilities(
                    session = if (optedIn) ClientSessionCapabilities(
                        configOptions = SessionConfigOptionsCapabilities(boolean = BooleanConfigOptionCapabilities()),
                    ) else null,
                )
                val (initialize) = transport.testRequest(
                    AcpMethod.AgentMethods.V1.Initialize,
                    InitializeRequest(LATEST_PROTOCOL_VERSION, capabilities),
                )
                assertNotNull(initialize)

                val (preflight) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionOptions, SessionOptionsRequest("/work"))
                assertEquals(options, assertNotNull(preflight).configOptions)
                val (created) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionNew, NewSessionRequest("/work", emptyList()))
                assertEquals(options, assertNotNull(created).configOptions, "session/new")
                val (loaded) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionLoad, LoadSessionRequest(sessionId, "/work", emptyList()))
                assertEquals(options, assertNotNull(loaded).configOptions, "session/load")
                val (forked) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionFork, ForkSessionRequest(sessionId, "/work", emptyList()))
                assertEquals(options, assertNotNull(forked).configOptions, "session/fork")
                val (resumed) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionResume, ResumeSessionRequest(sessionId, "/work"))
                assertEquals(options, assertNotNull(resumed).configOptions, "session/resume")

                val (set, notifications) = transport.testRequest(
                    AcpMethod.AgentMethods.V1.SessionSetConfigOption,
                    SetSessionConfigOptionRequest(sessionId, select.id, SessionConfigOptionValue.StringValue("model-1")),
                )
                assertEquals(options, assertNotNull(set).configOptions, "session/set_config_option")
                val updateMethod = AcpMethod.ClientMethods.V1.SessionUpdate
                val notification = notifications.single()
                assertEquals(updateMethod.methodName, notification.method)
                val update = ACPJson.decodeFromJsonElement(updateMethod.serializer, assertNotNull(notification.params)).update
                assertEquals(options, assertIs<SessionUpdate.ConfigOptionUpdate>(update).configOptions)

                val (booleanOnly) = transport.testRequest(AcpMethod.AgentMethods.V1.SessionNew, NewSessionRequest("/boolean-only", emptyList()))
                assertEquals(listOf(boolean), assertNotNull(booleanOnly).configOptions)
            } finally {
                protocol.close()
            }
        }
    }

    @Test
    fun `v2 session options requires initialization and returns implemented options`() {
        val support = object : TestV2Support() {
            override suspend fun sessionOptions(request: V2SessionOptionsRequest): V2SessionOptionsResponse {
                return V2SessionOptionsResponse(
                    configOptions = listOf(
                        com.agentclientprotocol.model.v2.SessionConfigOption(
                            configId = SessionConfigId("verbose"),
                            name = "Verbose",
                            kind = com.agentclientprotocol.model.v2.SessionConfigKind.Boolean(true),
                        ),
                    ),
                    availableCommands = listOf(V2AvailableCommand("review", "Review")),
                )
            }
        }
        withTestV2Agent(support) { testAgent ->
            val beforeInit = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.SessionOptions.methodName,
                buildJsonObject { put("cwd", "/work") },
            )
            assertEquals(JsonRpcErrorCode.INVALID_REQUEST.code, assertIs<JsonRpcErrorResponse>(beforeInit.last()).error.code)

            testAgent.testInitialize(v2InitializeRequest())
            val (ok) = testAgent.testRequest(AcpMethod.AgentMethods.V2.SessionOptions, V2SessionOptionsRequest("/work"))
            assertEquals(1, assertNotNull(ok).configOptions.size)
            assertEquals(listOf(V2AvailableCommand("review", "Review")), ok.availableCommands)
        }
    }

    @Test
    fun `v2 setup rejects duplicate configIds`() {
        withTestV2Agent(TestV2Support()) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val duplicateConfig = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.SessionNew.methodName,
                ACPJson.parseToJsonElement(
                    """{"cwd":"/work","configOptions":[{"configId":"mode","type":"id","value":"a"},{"configId":"mode","type":"id","value":"b"}]}""",
                ),
            )
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, assertIs<JsonRpcErrorResponse>(duplicateConfig.last()).error.code)
        }
    }

    @Test
    fun `v2 session options uses invalid params when unimplemented`() {
        withTestV2Agent(TestV2Support()) { testAgent ->
            testAgent.testInitialize(v2InitializeRequest())
            val unimpl = testAgent.transport.fireTestRequest(
                AcpMethod.AgentMethods.V2.SessionOptions.methodName,
                buildJsonObject { put("cwd", "/work") },
            )
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, assertIs<JsonRpcErrorResponse>(unimpl.last()).error.code)
        }
    }

    /**
     * Sends a `session/prompt` without waiting for its reply, so that several turns can be in flight.
     */
    private fun TestAgent.firePrompt(sessionId: SessionId, text: String, id: RequestId) {
        val prompt = AcpMethod.AgentMethods.V1.SessionPrompt
        transport.fireTestRequestWithoutReply(
            prompt.methodName,
            ACPJson.encodeToJsonElement(prompt.requestSerializer, PromptRequest(sessionId, listOf(ContentBlock.Text(text)))),
            id,
        )
    }

    /**
     * Reads the next message from the agent as the rejection of the prompt [id] that overlapped a running turn.
     */
    private suspend fun TestAgent.receivePromptRejection(id: RequestId) {
        val message = assertNotNull(transport.receiveTestMessages(1).singleOrNull(), "No reply to prompt $id")
        val rejection = assertIs<JsonRpcErrorResponse>(message)
        assertEquals(id, rejection.id)
        assertEquals(JsonRpcErrorCode.INTERNAL_ERROR.code, rejection.error.code)
        assertEquals("There is already active prompt execution", rejection.error.message)
    }

    /**
     * Reads the next message from the agent as the successful reply to the prompt [id].
     */
    private suspend fun TestAgent.receivePromptResponse(id: RequestId): PromptResponse {
        val message = assertNotNull(transport.receiveTestMessages(1).singleOrNull(), "No reply to prompt $id")
        val reply = assertIs<JsonRpcSuccessResponse>(message)
        assertEquals(id, reply.id)
        return ACPJson.decodeFromJsonElement(AcpMethod.AgentMethods.V1.SessionPrompt.responseSerializer, reply.result)
    }

    /**
     * Reads the next message from the agent as a `session/update` with an agent message chunk, and returns its text.
     */
    private suspend fun TestAgent.receiveAgentMessageText(): String {
        val message = assertNotNull(transport.receiveTestMessages(1).singleOrNull(), "No session/update")
        val notification = assertIs<JsonRpcNotification>(message)
        val method = AcpMethod.ClientMethods.V1.SessionUpdate
        assertEquals(method.methodName, notification.method)
        val update = ACPJson.decodeFromJsonElement(method.serializer, assertNotNull(notification.params)).update
        return assertIs<ContentBlock.Text>(assertIs<SessionUpdate.AgentMessageChunk>(update).content).text
    }
}

@OptIn(UnstableApi::class)
private fun v2UserMessage(id: String) = V2SessionUpdate.UserMessage(V2UserMessage(MessageId(id)))
