@file:OptIn(UnstableApi::class)

package com.agentclientprotocol

import com.agentclientprotocol.agent.*
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.client.UnsupportedProtocolVersionException
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.framework.ProtocolDriver
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.protocol.jsonRpcInvalidParams
import com.agentclientprotocol.protocol.setNotificationHandler
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

abstract class SimpleAgentTest(protocolDriver: ProtocolDriver) : ProtocolDriver by protocolDriver {
    @Test
    fun initialization() = testWithProtocols { clientProtocol, agentProtocol ->
        val agentInitialized = CompletableDeferred<ClientInfo>()
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                agentInitialized.complete(clientInfo)
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })
        val testVersion = 10
        val clientInfo = ClientInfo(protocolVersion = testVersion)
        val agentInfo = client.initialize(clientInfo)
        // The agent sees the version the client asked for, but it declares no support for it, so
        // it answers with the latest version it does support instead of echoing the request.
        // https://agentclientprotocol.com/protocol/v2/initialization#version-negotiation
        assertEquals(testVersion, agentInitialized.await().protocolVersion)
        assertEquals(LATEST_PROTOCOL_VERSION, agentInfo.protocolVersion)
    }

    @Test
    fun `client rejects a version it does not support and closes the connection`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)
        // An agent from the future: it answers with a version this client has never heard of. Wired as a
        // raw handler because no real implementation can produce this.
        agentProtocol.setRequestHandlerRaw(AcpMethod.AgentMethods.V1.Initialize) {
            buildJsonObject { put("protocolVersion", 99) }
        }

        val clientInfo = ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION)
        val failure = assertFailsWith<UnsupportedProtocolVersionException> { client.initialize(clientInfo) }
        assertEquals(LATEST_PROTOCOL_VERSION, failure.requestedVersion)
        assertEquals(99, failure.offeredVersion)
        assertEquals(clientInfo.supportedProtocolVersions, failure.supportedVersions)
        // And it is gone: a follow-up request must not go through. Bounded, because a request on a
        // closed protocol is not guaranteed to fail fast.
        val followUp = withTimeoutOrNull(500.milliseconds) { runCatching { client.initialize(clientInfo) } }
        assertTrue(followUp?.isSuccess != true, "a request after close must not succeed")
    }

    @Test
    fun `updates during a prompt retain their own notification metadata`() = testWithProtocols { clientProtocol, agentProtocol ->
        val peerMeta = Json.encodeToJsonElement(mapOf("sender" to "peer"))
        val replyMeta = Json.encodeToJsonElement(mapOf("sender" to "agent"))
        val promptMeta = Json.encodeToJsonElement(mapOf("sender" to "caller"))
        val peerMessage = SessionUpdate.UserMessageChunk(textBlock("A message during the prompt"))
        val reply = agentTextChunk("A tagged reply")
        val untagged = agentTextChunk("An untagged reply")
        val client = Client(clientProtocol)
        Agent(agentProtocol, TestAgentSupport {
            object : TestAgentSession() {
                override suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement?): Flow<Event> = flow {
                    currentCoroutineContext().client.notify(peerMessage, peerMeta)
                    emit(Event.SessionUpdateEvent(reply, replyMeta))
                    emit(Event.SessionUpdateEvent(untagged))
                }
            }
        })
        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
        val session = client.newSession(SessionCreationParameters("/test", emptyList())) { _, _ -> TestClientSessionOperations() }

        val events = session.prompt(textBlocks("Start"), promptMeta).filterIsInstance<Event.SessionUpdateEvent>().toList()
        assertEquals(listOf(peerMessage, reply, untagged), events.map { it.update })
        assertEquals(listOf(peerMeta, replyMeta, null), events.map { it._meta })
    }

    @Test
    fun `simple prompt`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text(sessionParameters.cwd))))
                        delay(100)
                        for (block in content.filterIsInstance<ContentBlock.Text>()) {
                            emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(block)))
                            delay(100)
                        }
                    }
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

        val cwd = "/test/path"
        val newSession = client.newSession(SessionCreationParameters(cwd, emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    TODO("Not yet implemented")
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }
        val responses = mutableListOf<String>()
        var result: PromptResponse? = null
        withTimeout(1000) {
            newSession.prompt(listOf(ContentBlock.Text("Message 1"), ContentBlock.Text("Message 2"))).collect { event ->
                when (event) {
                    is Event.PromptResponseEvent -> result = event.response
                    is Event.SessionUpdateEvent -> responses.add(((event.update as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text)
                }
            }
        }
        assertContentEquals(listOf("/test/path", "Message 1", "Message 2"), responses)
        assertEquals(result!!.stopReason, StopReason.END_TURN)
    }

    @Test
    fun `prompt response and update have proper order`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text(sessionParameters.cwd))))
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("text 1"))))
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("text 2"))))
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("text 3"))))
                    }
                }
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })
        val testVersion = 10
        val clientInfo = ClientInfo(protocolVersion = testVersion)
        val agentInfo = client.initialize(clientInfo)
        val cwd = "/test/path"
        val newSession = client.newSession(SessionCreationParameters(cwd, emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    TODO("Not yet implemented")
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }
        val responses = mutableListOf<String>()
        var result: PromptResponse? = null
        withTimeout(1000) {
            newSession.prompt(listOf()).collect { event ->
                when (event) {
                    is Event.PromptResponseEvent -> {
                        println( "Received prompt response: ${event.response}" )
                        result = event.response
                        responses.add(event.response.stopReason.toString())
                    }
                    is Event.SessionUpdateEvent -> {
                        println( "Received session update: ${(event.update as SessionUpdate.AgentMessageChunk).content}" )
                        responses.add(((event.update as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text)
                    }
                }
            }
        }
        assertContentEquals(listOf("/test/path", "text 1", "text 2", "text 3", "END_TURN"), responses)
        assertEquals(result!!.stopReason, StopReason.END_TURN)
    }

    @Test
    fun `cancel simple prompt from client`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)

        val agentSideCeDeferred = CompletableDeferred<CancellationException>()
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> {
                        // forever wait
                        try {
                            awaitCancellation()
                        }
                        catch (ce: CancellationException) {
                            agentSideCeDeferred.complete(ce)
                            throw ce
                        }
                        catch (e: Exception) {
                            agentSideCeDeferred.completeExceptionally(e)
                            throw e
                        }
                    }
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
        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    TODO("Not yet implemented")
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }
        val promptJob = launch {
            session.prompt(listOf(ContentBlock.Text("Test message"))).collect()
        }
        delay(500)
        val cancellationMessage = "Test cancellation"
        promptJob.cancel(CancellationException(cancellationMessage))
        val agentSideCe = withTimeout(1000) { agentSideCeDeferred.await() }
        // $/cancel_request carries only a request id, so the reason stays on the cancelling side.
        assertEquals(
            "Cancelled by the counterpart",
            agentSideCe.message,
            "Cancellation should be propagated to agent",
        )
    }

    @Test
    fun `cancel simple prompt from client in flow`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)

        val agentSideCeDeferred = CompletableDeferred<CancellationException>()
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        // forever wait
                        try {
                            awaitCancellation()
                        }
                        catch (ce: CancellationException) {
                            agentSideCeDeferred.complete(ce)
                            throw ce
                        }
                        catch (e: Exception) {
                            agentSideCeDeferred.completeExceptionally(e)
                            throw e
                        }
                    }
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
        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ -> object : ClientSessionOperations {
            override suspend fun requestPermissions(
                toolCall: SessionUpdate.ToolCallUpdate,
                permissions: List<PermissionOption>,
                _meta: JsonElement?,
            ): RequestPermissionResponse {
                TODO("Not yet implemented")
            }

            override suspend fun notify(event: SessionEvent) {
                if (event !is SessionEvent.Update) return
                TODO("Not yet implemented")
            }
        }
        }
        val promptJob = launch {
            session.prompt(listOf(ContentBlock.Text("Test message"))).collect()
        }
        delay(500)
        val cancellationMessage = "Test cancellation"
        promptJob.cancel(CancellationException(cancellationMessage))
        val agentSideCe = withTimeout(1000) { agentSideCeDeferred.await() }
        // $/cancel_request carries only a request id, so the reason stays on the cancelling side.
        assertEquals(
            "Cancelled by the counterpart",
            agentSideCe.message,
            "Cancellation should be propagated to agent",
        )
    }

    @Test
    fun `permission request in prompt`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)

        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        val permissionResponse = currentCoroutineContext().client.requestPermissions(
                            SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-id")), listOf(
                                PermissionOption(
                                    optionId = PermissionOptionId("approve"),
                                    name = "Approve",
                                    kind = PermissionOptionKind.ALLOW_ONCE
                                ),
                                PermissionOption(
                                    optionId = PermissionOptionId("reject"),
                                    name = "Reject",
                                    kind = PermissionOptionKind.REJECT_ONCE
                                )
                            )
                        )
                        emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("Permission response: ${permissionResponse.outcome}"))))
                    }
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
        val responses = mutableListOf<String>()
        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    return RequestPermissionResponse(
                        RequestPermissionOutcome.Selected(permissions.first().optionId),
                        _meta
                    )
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }
        session.prompt(listOf(ContentBlock.Text("Test message"))).collect { event ->
            when (event) {
                is Event.PromptResponseEvent -> {
                }
                is Event.SessionUpdateEvent -> responses.add(((event.update as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text)
            }

        }

        assertContentEquals(listOf("Permission response: Selected(optionId=approve)"), responses)
    }

    @Test
    fun `permission request should be cancelled by prompt cancellation on client`() = testWithProtocols { clientProtocol, agentProtocol ->
        val permissionResponseCeDeferred = CompletableDeferred<CancellationException>()
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        try {
                            val permissionResponse = currentCoroutineContext().client.requestPermissions(
                                SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-id")), listOf(
                                    PermissionOption(
                                        optionId = PermissionOptionId("approve"),
                                        name = "Approve",
                                        kind = PermissionOptionKind.ALLOW_ONCE
                                    ),
                                    PermissionOption(
                                        optionId = PermissionOptionId("reject"),
                                        name = "Reject",
                                        kind = PermissionOptionKind.REJECT_ONCE
                                    )
                                )
                            )
                            emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("Permission response: ${permissionResponse.outcome}"))))
                        }
                        catch (ce: CancellationException) {
                            println("Client cancellation exception caught")
                            throw ce
                        }
                    }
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

        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    try {
                        // wait forever
                        awaitCancellation()
                    } catch (ce: CancellationException) {
                        permissionResponseCeDeferred.complete(ce)
                        throw ce
                    } catch (e: Exception) {
                        permissionResponseCeDeferred.completeExceptionally(e)
                        throw e
                    }
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }

        val promptJob = launch {
            session.prompt(listOf(ContentBlock.Text("Test message"))).collect()
        }

        delay(500)
        promptJob.cancel(CancellationException("Test cancellation"))
        val permissionResponseCe = permissionResponseCeDeferred.await()
        // $/cancel_request carries only a request id, so the reason stays on the cancelling side.
        assertEquals(
            "Cancelled by the counterpart",
            permissionResponseCe.message,
            "Cancellation should be propagated to agent",
        )
    }


    @Test
    fun `permission request should be cancelled by prompt cancellation on client and wait for graceful cancellation`() = testWithProtocols { clientProtocol, agentProtocol ->
        val permissionResponseCeDeferred = CompletableDeferred<CancellationException>()
        val client = Client(protocol = clientProtocol)

        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        try {
                            val permissionResponse = currentCoroutineContext().client.requestPermissions(
                                SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-id")), listOf(
                                    PermissionOption(
                                        optionId = PermissionOptionId("approve"),
                                        name = "Approve",
                                        kind = PermissionOptionKind.ALLOW_ONCE
                                    ),
                                    PermissionOption(
                                        optionId = PermissionOptionId("reject"),
                                        name = "Reject",
                                        kind = PermissionOptionKind.REJECT_ONCE
                                    )
                                )
                            )
                            emit(Event.SessionUpdateEvent(SessionUpdate.AgentMessageChunk(ContentBlock.Text("Permission response: ${permissionResponse.outcome}"))))
                        }
                        catch (ce: CancellationException) {
                            println("Client cancellation exception caught")
                            throw ce
                        }
                    }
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
        val responses = mutableListOf<String>()
        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    try {
                        // wait forever
                        awaitCancellation()
                    } catch (ce: CancellationException) {
                        permissionResponseCeDeferred.complete(ce)
                        throw ce
                    } catch (e: Exception) {
                        permissionResponseCeDeferred.completeExceptionally(e)
                        throw e
                    }
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    TODO("Not yet implemented")
                }
            }
        }

        val promptJob = launch {
            session.prompt(listOf(ContentBlock.Text("Test message"))).collect()
        }

        delay(500)
        promptJob.cancel(CancellationException("Test cancellation"))

        val permissionResponseCe = permissionResponseCeDeferred.await()
        // $/cancel_request carries only a request id, so the reason stays on the cancelling side.
        assertEquals(
            "Cancelled by the counterpart",
            permissionResponseCe.message,
            "Cancellation should be propagated to agent",
        )
    }

    @Test
    fun `client cancel answers a pending permission request with the cancelled outcome`() = testWithProtocols { clientProtocol, agentProtocol ->
        val permissionAnswer = CompletableDeferred<Result<RequestPermissionResponse>>()
        val clientHandlerStarted = CompletableDeferred<Unit>()
        val clientHandlerCleanedUp = CompletableDeferred<Unit>()
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("test-session-id")

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        val answer = runCatching {
                            currentCoroutineContext().client.requestPermissions(
                                SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-id")),
                                listOf(PermissionOption(PermissionOptionId("approve"), "Approve", PermissionOptionKind.ALLOW_ONCE)),
                            )
                        }
                        permissionAnswer.complete(answer)
                        answer.getOrThrow()
                    }

                    /*
                     * A cooperative cancel that waits for the turn: the SDK cancels the turn's job, and with it the
                     * outgoing permission request, only after this returns. So the turn gets the client's own
                     * answer, never a `$/cancel_request` from this side.
                     */
                    override suspend fun cancel() {
                        permissionAnswer.await()
                    }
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
        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    clientHandlerStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        clientHandlerCleanedUp.complete(Unit)
                    }
                }

                override suspend fun notify(event: SessionEvent) {}
            }
        }

        val turn = async { session.prompt(listOf(ContentBlock.Text("Test message"))).toList() }
        clientHandlerStarted.await()

        session.cancel()

        val answer = withTimeout(5000) { permissionAnswer.await() }
        assertEquals(RequestPermissionOutcome.Cancelled, answer.getOrThrow().outcome)
        assertTrue(clientHandlerCleanedUp.isCompleted)
        // The stop reason depends on how the agent runtime ends a cooperatively stopped turn, so it is not asserted.
        assertIs<Event.PromptResponseEvent>(withTimeout(5000) { turn.await() }.last())
    }

    @Test
    fun `long session init on client and consequent session update should be properly handler`() = testWithProtocols { clientProtocol, agentProtocol ->
        val notificationDeferred = CompletableDeferred<SessionUpdate>()

        val client = Client(protocol = clientProtocol)

        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                val id = SessionId("test-session-id")
                this@testWithProtocols.launch {
                    delay(200.milliseconds)
                    AcpMethod.ClientMethods.V1.SessionUpdate(agentProtocol, SessionNotification(id, SessionUpdate.AvailableCommandsUpdate(listOf())))
                }

                return object : AgentSession {
                    override val sessionId: SessionId = id

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = flow {
                        TODO()
                    }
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

        val session = client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            // long session init
            delay(1000.milliseconds)
            return@newSession object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    TODO()
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    val notification = event.update
                    notificationDeferred.complete(notification)
                }
            }
        }

        val notification = withTimeout(5000.milliseconds) {
            notificationDeferred.await()
        }
        assertTrue(notification is SessionUpdate.AvailableCommandsUpdate)
    }

    @Test
    fun `load session should process updates that arrive before load response`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("loaded-session-id")
        val replayText = "replay-before-load-response"
        val notificationDeferred = CompletableDeferred<SessionUpdate>()

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = sessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(replayText))
                    )
                )

                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val loadedSession = withTimeout(2000.milliseconds) {
            client.loadSession(sessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        notificationDeferred.complete(notification)
                    }
                }
            }
        }

        assertEquals(sessionId, loadedSession.sessionId)

        val notification = withTimeout(2000.milliseconds) { notificationDeferred.await() }
        assertTrue(notification is SessionUpdate.AgentMessageChunk)
        val text = ((notification as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text
        assertEquals(replayText, text)
    }

    @Test
    fun `unknown session replay should not leak into later load after init cleanup`() = testWithProtocols { clientProtocol, agentProtocol ->
        val createdSessionId = SessionId("created-session-id")
        val unknownSessionId = SessionId("unknown-session-id")
        val staleReplay = "stale-replay-from-unknown-session"
        val freshReplay = "fresh-replay-from-load-session"
        val received = mutableListOf<String>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = unknownSessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(staleReplay))
                    )
                )

                return object : AgentSession {
                    override val sessionId: SessionId = createdSessionId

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
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = sessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(freshReplay))
                    )
                )

                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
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

        val loadedSession = withTimeout(2000.milliseconds) {
            client.loadSession(unknownSessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                        received.add(text.text)
                    }
                }
            }
        }

        assertEquals(unknownSessionId, loadedSession.sessionId)
        assertContentEquals(listOf(freshReplay), received)
    }

    @Test
    fun `unknown session replay should survive while another session still initializing`() = testWithProtocols { clientProtocol, agentProtocol ->
        val newSessionId = SessionId("parallel-new-session-id")
        val delayedLoadSessionId = SessionId("parallel-load-session-id")
        val replayText = "replay-during-parallel-init"
        val loadStarted = CompletableDeferred<Unit>()
        val allowLoadToComplete = CompletableDeferred<Unit>()
        val replayReceived = CompletableDeferred<String>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                loadStarted.await()
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = delayedLoadSessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(replayText))
                    )
                )
                return object : AgentSession {
                    override val sessionId: SessionId = newSessionId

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
                loadStarted.complete(Unit)
                allowLoadToComplete.await()
                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val loadedSessionDeferred = async {
            client.loadSession(delayedLoadSessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                        if (!replayReceived.isCompleted) {
                            replayReceived.complete(text.text)
                        }
                    }
                }
            }
        }

        withTimeout(2000.milliseconds) { loadStarted.await() }

        val createdSession = withTimeout(2000.milliseconds) {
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
        assertEquals(newSessionId, createdSession.sessionId)

        allowLoadToComplete.complete(Unit)
        val loadedSession = withTimeout(2000.milliseconds) { loadedSessionDeferred.await() }

        assertEquals(delayedLoadSessionId, loadedSession.sessionId)
        assertEquals(replayText, withTimeout(2000.milliseconds) { replayReceived.await() })
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `fork session should process updates that arrive before fork response`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sourceSessionId = SessionId("source-session-id")
        val forkedSessionId = SessionId("forked-session-id")
        val replayText = "replay-before-fork-response"
        val notificationDeferred = CompletableDeferred<SessionUpdate>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(fork = SessionForkCapabilities())
                    )
                )
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun forkSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                assertEquals(sourceSessionId, sessionId)
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = forkedSessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(replayText))
                    )
                )
                return object : AgentSession {
                    override val sessionId: SessionId = forkedSessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val forkedSession = withTimeout(2000.milliseconds) {
            client.forkSession(sourceSessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        notificationDeferred.complete(notification)
                    }
                }
            }
        }

        assertEquals(forkedSessionId, forkedSession.sessionId)
        val notification = withTimeout(2000.milliseconds) { notificationDeferred.await() }
        assertTrue(notification is SessionUpdate.AgentMessageChunk)
        val text = ((notification as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text
        assertEquals(replayText, text)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `resume session should process updates that arrive before resume response`() = testWithProtocols { clientProtocol, agentProtocol ->
        val resumedSessionId = SessionId("resumed-session-id")
        val replayText = "replay-before-resume-response"
        val notificationDeferred = CompletableDeferred<SessionUpdate>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(resume = SessionResumeCapabilities())
                    )
                )
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun resumeSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                assertEquals(resumedSessionId, sessionId)
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = sessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(replayText))
                    )
                )
                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val resumedSession = withTimeout(2000.milliseconds) {
            client.resumeSession(resumedSessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        notificationDeferred.complete(notification)
                    }
                }
            }
        }

        assertEquals(resumedSessionId, resumedSession.sessionId)
        val notification = withTimeout(2000.milliseconds) { notificationDeferred.await() }
        assertTrue(notification is SessionUpdate.AgentMessageChunk)
        val text = ((notification as SessionUpdate.AgentMessageChunk).content as ContentBlock.Text).text
        assertEquals(replayText, text)
    }

    @Test
    fun `load session with operations delivers the replay before the agent answers`() = testWithProtocols { clientProtocol, agentProtocol ->
        val loadedSessionId = SessionId("early-replay-session-id")
        val replay = listOf("replay-1", "replay-2", "replay-3")
        val answerGate = CompletableDeferred<Unit>()
        val received = MutableStateFlow<List<String>>(emptyList())

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                for (text in replay) {
                    AcpMethod.ClientMethods.V1.SessionUpdate(
                        agentProtocol,
                        SessionNotification(sessionId = sessionId, update = agentTextChunk(text))
                    )
                }
                // An agent does expensive work after the replay, before it answers.
                answerGate.await()
                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val operations = object : ClientSessionOperations {
            override suspend fun requestPermissions(
                toolCall: SessionUpdate.ToolCallUpdate,
                permissions: List<PermissionOption>,
                _meta: JsonElement?,
            ): RequestPermissionResponse {
                return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
            }

            override suspend fun notify(event: SessionEvent) {
                if (event !is SessionEvent.Update) return
                val notification = event.update
                val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                received.update { it + text.text }
            }
        }
        val load = async {
            client.loadSession(loadedSessionId, SessionCreationParameters("/test/path", emptyList()), operations)
        }

        withTimeout(2000.milliseconds) { received.first { it.size == replay.size } }
        assertFalse(load.isCompleted, "the replay must reach the operations while the agent holds its answer")

        answerGate.complete(Unit)
        val session = withTimeout(2000.milliseconds) { load.await() }
        assertEquals(loadedSessionId, session.sessionId)
        assertEquals(replay, received.value)
    }

    @Test
    fun `load session sends the replayHistory updates before the agent answers`() = testWithProtocols { clientProtocol, agentProtocol ->
        val loadedSessionId = SessionId("replay-history-session-id")
        val replay = listOf("replay-1", "replay-2", "replay-3")
        val answerGate = CompletableDeferred<Unit>()
        val received = MutableStateFlow<List<String>>(emptyList())

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession = object : AgentSession {
                override val sessionId: SessionId = sessionId

                override suspend fun replayHistory() {
                    val client = currentCoroutineContext().client
                    for (text in replay) {
                        client.notify(agentTextChunk(text))
                    }
                    answerGate.await()
                }

                override suspend fun prompt(
                    content: List<ContentBlock>,
                    _meta: JsonElement?,
                ): Flow<Event> = emptyFlow()
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val operations = object : ClientSessionOperations {
            override suspend fun requestPermissions(
                toolCall: SessionUpdate.ToolCallUpdate,
                permissions: List<PermissionOption>,
                _meta: JsonElement?,
            ): RequestPermissionResponse {
                return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
            }

            override suspend fun notify(event: SessionEvent) {
                if (event !is SessionEvent.Update) return
                val notification = event.update
                val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                received.update { it + text.text }
            }
        }
        val load = async {
            client.loadSession(loadedSessionId, SessionCreationParameters("/test/path", emptyList()), operations)
        }

        withTimeout(2000.milliseconds) { received.first { it.size == replay.size } }
        assertFalse(load.isCompleted, "the agent must not answer session/load before replayHistory returns")

        answerGate.complete(Unit)
        val session = withTimeout(2000.milliseconds) { load.await() }
        assertEquals(loadedSessionId, session.sessionId)
        assertEquals(replay, received.value)
    }

    @Test
    fun `load session fails and leaves no session when replayHistory throws`() = testWithProtocols { clientProtocol, agentProtocol ->
        val loadedSessionId = SessionId("failed-replay-session-id")

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession = object : AgentSession {
                override val sessionId: SessionId = sessionId

                override suspend fun replayHistory() {
                    jsonRpcInvalidParams("History is unavailable")
                }

                override suspend fun prompt(
                    content: List<ContentBlock>,
                    _meta: JsonElement?,
                ): Flow<Event> = emptyFlow()
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val loadFailure = assertFailsWith<AcpExpectedError> {
            AcpMethod.AgentMethods.V1.SessionLoad(
                clientProtocol,
                LoadSessionRequest(loadedSessionId, "/test/path", emptyList()),
            )
        }
        assertEquals("History is unavailable", loadFailure.message)

        val promptFailure = assertFailsWith<AcpExpectedError> {
            AcpMethod.AgentMethods.V1.SessionPrompt(clientProtocol, PromptRequest(loadedSessionId, emptyList()))
        }
        assertEquals("Session $loadedSessionId not found", promptFailure.message)
    }

    @Test
    fun `failed session creation should cleanup holder and allow retry`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("retry-session-id")
        var loadAttempt = 0
        val firstNotification = CompletableDeferred<String>()
        val secondNotification = CompletableDeferred<String>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                loadAttempt += 1
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = sessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text("replay-attempt-$loadAttempt"))
                    )
                )
                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val firstFailure = runCatching {
            withTimeout(2000.milliseconds) {
                client.loadSession(sessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                    throw IllegalStateException("operations factory failed")
                }
            }
        }.exceptionOrNull()

        assertNotNull(firstFailure, "First attempt should fail")
        assertTrue(
            (firstFailure.message ?: "").contains("operations factory failed"),
            "Unexpected first failure: $firstFailure"
        )

        val loadedSession = withTimeout(2000.milliseconds) {
            client.loadSession(sessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                        if (!firstNotification.isCompleted) {
                            firstNotification.complete(text.text)
                        } else if (!secondNotification.isCompleted) {
                            secondNotification.complete(text.text)
                        }
                    }
                }
            }
        }

        assertEquals(sessionId, loadedSession.sessionId)
        assertEquals("replay-attempt-2", withTimeout(2000.milliseconds) { firstNotification.await() })
        assertNull(withTimeoutOrNull(300) { secondNotification.await() }, "Retry should not receive stale replay from failed attempt")
    }

    @Test
    fun `new session should cleanup holder when createClientOperations fails`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("new-session-retry-id")
        var createAttempt = 0
        val received = mutableListOf<String>()

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                createAttempt += 1
                AcpMethod.ClientMethods.V1.SessionUpdate(
                    agentProtocol,
                    SessionNotification(
                        sessionId = sessionId,
                        update = SessionUpdate.AgentMessageChunk(ContentBlock.Text("replay-attempt-$createAttempt"))
                    )
                )
                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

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

        val firstFailure = runCatching {
            withTimeout(2000.milliseconds) {
                client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                    throw IllegalStateException("operations factory failed")
                }
            }
        }.exceptionOrNull()

        assertNotNull(firstFailure, "First attempt should fail")
        assertTrue(
            (firstFailure.message ?: "").contains("operations factory failed"),
            "Unexpected first failure: $firstFailure"
        )

        val getSessionFailure = runCatching {
            client.getSession(sessionId)
        }.exceptionOrNull()
        assertNotNull(getSessionFailure, "Session holder should be removed after factory failure")
        assertTrue(
            (getSessionFailure.message ?: "").contains("Session $sessionId not found"),
            "Unexpected getSession failure: $getSessionFailure"
        )

        val createdSession = withTimeout(2000.milliseconds) {
            client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                        received.add(text.text)
                    }
                }
            }
        }

        assertEquals(sessionId, createdSession.sessionId)
        assertContentEquals(listOf("replay-attempt-2"), received)
    }

    @Test
    fun `new session should process updates that arrive before new response`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("new-session-id")
        val replayTexts = listOf("replay-before-new-response-1", "replay-before-new-response-2")
        val notificationsDeferred = CompletableDeferred<List<String>>()
        val received = mutableListOf<String>()

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                for (text in replayTexts) {
                    AcpMethod.ClientMethods.V1.SessionUpdate(
                        agentProtocol,
                        SessionNotification(
                            sessionId = sessionId,
                            update = SessionUpdate.AgentMessageChunk(ContentBlock.Text(text))
                        )
                    )
                }

                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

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

        val createdSession = withTimeout(2000.milliseconds) {
            client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        if (notification !is SessionUpdate.AgentMessageChunk) return
                        val text = (notification.content as ContentBlock.Text).text
                        received.add(text)
                        if (received.size == replayTexts.size) {
                            notificationsDeferred.complete(received.toList())
                        }
                    }
                }
            }
        }

        assertEquals(sessionId, createdSession.sessionId)
        assertContentEquals(replayTexts, withTimeout(2000.milliseconds) { notificationsDeferred.await() })
    }

    @Test
    fun `create session should not lose events client slower agent new session`() = `create session should not lose events`(agentEmitDelay = 100.milliseconds, clientNotifyDelay = 200.milliseconds, isLoad = false)
    @Test
    fun `create session should not lose events agent slower client new session`() = `create session should not lose events`(agentEmitDelay = 200.milliseconds, clientNotifyDelay = 100.milliseconds, isLoad = false)
    @Test
    fun `create session should not lose events client slower agent load session`() = `create session should not lose events`(agentEmitDelay = 100.milliseconds, clientNotifyDelay = 200.milliseconds, isLoad = true)
    @Test
    fun `create session should not lose events agent slower client load session`() = `create session should not lose events`(agentEmitDelay = 200.milliseconds, clientNotifyDelay = 100.milliseconds, isLoad = true)
    @Test
    fun `load session should handle huge replay updates when client notify is slow`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("load-session-capacity-stress-id")
        val updatesCount = 1025
        val updates = (1..updatesCount).map { index ->
            "msg-$index"
        }
        val receivedMessages = mutableListOf<String>()
        val allReceived = CompletableDeferred<List<String>>()

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                for (message in updates) {
                    AcpMethod.ClientMethods.V1.SessionUpdate(
                        agentProtocol,
                        SessionNotification(
                            sessionId,
                            SessionUpdate.AgentMessageChunk(ContentBlock.Text(message))
                        )
                    )
                }

                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val loadedSession = withTimeout(30000.milliseconds) {
            client.loadSession(sessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                object : ClientSessionOperations {
                    override suspend fun requestPermissions(
                        toolCall: SessionUpdate.ToolCallUpdate,
                        permissions: List<PermissionOption>,
                        _meta: JsonElement?,
                    ): RequestPermissionResponse {
                        return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                    }

                    override suspend fun notify(event: SessionEvent) {
                        if (event !is SessionEvent.Update) return
                        val notification = event.update
                        delay(2.milliseconds)
                        val text = (notification as? SessionUpdate.AgentMessageChunk)?.content as? ContentBlock.Text ?: return
                        receivedMessages.add(text.text)
                        if (receivedMessages.size == updatesCount && !allReceived.isCompleted) {
                            allReceived.complete(receivedMessages.toList())
                        }
                    }
                }
            }
        }

        assertEquals(sessionId, loadedSession.sessionId)
        assertContentEquals(updates, withTimeout(30000.milliseconds) { allReceived.await() })
    }

    private fun `create session should not lose events`(agentEmitDelay: Duration, clientNotifyDelay: Duration, isLoad: Boolean = false) = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("slow-notify-load-session-id")
        val replayUpdates = (1..10).map { index ->
            if (index % 2 == 0) {
                SessionUpdate.AgentMessageChunk(ContentBlock.Text("agent-$index"))
            } else {
                SessionUpdate.UserMessageChunk(ContentBlock.Text("user-$index"))
            }
        }
        val postInitializeText = "post-initialize-agent"
        val expectedMessages = replayUpdates.mapNotNull { update ->
            when (update) {
                is SessionUpdate.AgentMessageChunk -> "agent:${(update.content as ContentBlock.Text).text}"
                is SessionUpdate.UserMessageChunk -> "user:${(update.content as ContentBlock.Text).text}"
                else -> null
            }
        }

        val receivedMessages = mutableListOf<String>()

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return newSession(sessionId)
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                return newSession(sessionId)
            }

            private suspend fun newSession(sessionId: SessionId): AgentSession {
                for (update in replayUpdates) {
                    AcpMethod.ClientMethods.V1.SessionUpdate(
                        agentProtocol,
                        SessionNotification(sessionId, update)
                    )
                    delay(agentEmitDelay)
                }

                return object : AgentSession {
                    override val sessionId: SessionId = sessionId

                    override suspend fun postInitialize() {
                        delay(agentEmitDelay)
                        currentCoroutineContext().client.notify(
                            SessionUpdate.AgentMessageChunk(ContentBlock.Text(postInitializeText))
                        )
                    }

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val postInitializeDeferred = CompletableDeferred<String>()
        withTimeout(8000.milliseconds) {
            fun createOperations(
                clientNotifyDelay: Duration,
                postInitializeText: String,
                postInitializeDeferred: CompletableDeferred<String>,
                receivedMessages: MutableList<String>,
            ): ClientSessionOperations = object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    val notification = event.update
                    delay(clientNotifyDelay)
                    val message = when (notification) {
                        is SessionUpdate.AgentMessageChunk -> "agent:${(notification.content as ContentBlock.Text).text}"
                        is SessionUpdate.UserMessageChunk -> "user:${(notification.content as ContentBlock.Text).text}"
                        else -> return
                    }
                    if (message.contains(postInitializeText)) {
                        postInitializeDeferred.complete(message)
                    } else {
                        receivedMessages.add(message)
                    }
                }
            }

            if (isLoad) {
                client.loadSession(sessionId, SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                    createOperations(clientNotifyDelay, postInitializeText, postInitializeDeferred, receivedMessages)
                }
            } else {
                client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
                    createOperations(clientNotifyDelay, postInitializeText, postInitializeDeferred, receivedMessages)
                }
            }
        }

        withTimeout(5000.milliseconds) {
            postInitializeDeferred.await()
        }
        assertContentEquals(expectedMessages, receivedMessages)
    }

    @Test
    fun `session delete capability and method are wired through client api`() = testWithProtocols { clientProtocol, agentProtocol ->
        val sessionId = SessionId("session-to-delete")
        val requestMeta = buildJsonObject { put("request", JsonPrimitive("history")) }
        val responseMeta = buildJsonObject { put("deleted", JsonPrimitive(true)) }
        var deletedSessionId: SessionId? = null
        var receivedMeta: JsonElement? = null

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(delete = SessionDeleteCapabilities())
                    )
                )
            }

            override suspend fun deleteSession(sessionId: SessionId, _meta: JsonElement?): DeleteSessionResponse {
                deletedSessionId = sessionId
                receivedMeta = _meta
                return DeleteSessionResponse(_meta = responseMeta)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not needed for session delete test")
            }
        })

        val agentInfo = client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
        assertNotNull(agentInfo.capabilities.sessionCapabilities.delete)

        val response = client.deleteSession(sessionId, requestMeta)

        assertEquals(sessionId, deletedSessionId)
        assertEquals(requestMeta, receivedMeta)
        assertEquals(responseMeta, response._meta)
    }

    @Test
    fun `session delete defaults to method not found when unsupported`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo = AgentInfo(clientInfo.protocolVersion)

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not needed for session delete test")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val exception = assertFailsWith<JsonRpcException> {
            client.deleteSession(SessionId("unknown-session"))
        }
        assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, exception.code)
    }


    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions returns paginated results`() = testWithProtocols { clientProtocol, agentProtocol ->
        val testSessions = (1..25).map { i ->
            SessionInfo(
                sessionId = SessionId("session-$i"),
                cwd = "/test/path/$i",
                title = "Session $i"
            )
        }

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: kotlinx.serialization.json.JsonElement?): Sequence<SessionInfo> {
                return if (cwd != null) {
                    testSessions.filter { it.cwd.contains(cwd) }.asSequence()
                } else {
                    testSessions.asSequence()
                }
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val flow = client.listSessions()
        val allSessions = flow.toList()

        assertEquals(25, allSessions.size)
        assertEquals("session-1", allSessions.first().sessionId.value)
        assertEquals("session-25", allSessions.last().sessionId.value)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions with cwd filter`() = testWithProtocols { clientProtocol, agentProtocol ->
        val testSessions = listOf(
            SessionInfo(sessionId = SessionId("session-1"), cwd = "/project/a"),
            SessionInfo(sessionId = SessionId("session-2"), cwd = "/project/b"),
            SessionInfo(sessionId = SessionId("session-3"), cwd = "/project/a/subdir"),
            SessionInfo(sessionId = SessionId("session-4"), cwd = "/other/path"),
        )

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: kotlinx.serialization.json.JsonElement?): Sequence<SessionInfo> {
                return if (cwd != null) {
                    testSessions.filter { it.cwd.contains(cwd) }.asSequence()
                } else {
                    testSessions.asSequence()
                }
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val flow = client.listSessions(cwd = "/project/a")
        val filteredSessions = flow.toList()

        assertEquals(2, filteredSessions.size)
        assertTrue(filteredSessions.all { it.cwd.contains("/project/a") })
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions filters by additionalDirectories`() = testWithProtocols { clientProtocol, agentProtocol ->
        val testSessions = listOf(
            SessionInfo(sessionId = SessionId("session-1"), cwd = "/project", additionalDirectories = listOf("/extra/a", "/extra/b")),
            SessionInfo(sessionId = SessionId("session-2"), cwd = "/project", additionalDirectories = listOf("/extra/c")),
            SessionInfo(sessionId = SessionId("session-3"), cwd = "/project", additionalDirectories = null),
        )

        var receivedAdditionalDirectories: List<String>? = null

        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: kotlinx.serialization.json.JsonElement?): Sequence<SessionInfo> {
                receivedAdditionalDirectories = additionalDirectories
                return if (additionalDirectories != null) {
                    testSessions.filter { session ->
                        session.additionalDirectories != null &&
                            additionalDirectories.all { it in session.additionalDirectories!! }
                    }.asSequence()
                } else {
                    testSessions.asSequence()
                }
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val filterDirs = listOf("/extra/a")
        val flow = client.listSessions(additionalDirectories = filterDirs)
        val filteredSessions = flow.toList()

        assertEquals(filterDirs, receivedAdditionalDirectories)
        assertEquals(1, filteredSessions.size)
        assertEquals("session-1", filteredSessions.first().sessionId.value)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions with partial iteration works correctly`() = testWithProtocols { clientProtocol, agentProtocol ->
        // Create 30 test sessions
        val allSessions = (1..30).map { i ->
            SessionInfo(sessionId = SessionId("session-$i"), cwd = "/project")
        }
        
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
                // Return all sessions - the adapter will handle pagination
                return allSessions.asSequence()
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        // Take only 12 items from 30 available
        val flow = client.listSessions()
        val partialSessions = flow.take(12).toList()

        // Verify we got exactly 12 items even though 30 were available
        assertEquals(12, partialSessions.size)
        assertEquals("session-1", partialSessions.first().sessionId.value)
        assertEquals("session-12", partialSessions[11].sessionId.value)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions stops cleanly on early termination`() = testWithProtocols { clientProtocol, agentProtocol ->
        var resourcesAcquired = 0
        var resourcesReleased = 0
        
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
                resourcesAcquired++
                
                return sequence {
                    try {
                        // Simulate paginated data
                        repeat(10) { i ->
                            yield(SessionInfo(sessionId = SessionId("session-$i"), cwd = "/project"))
                        }
                    } finally {
                        // Cleanup should happen even on early termination
                        resourcesReleased++
                    }
                }
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        // Take only 3 items and stop
        val flow = client.listSessions()
        val limitedSessions = flow.take(3).toList()

        assertEquals(3, limitedSessions.size)
        assertEquals("session-0", limitedSessions.first().sessionId.value)
        assertEquals("session-2", limitedSessions.last().sessionId.value)
        
        // Resources should be properly cleaned up
        assertEquals(resourcesAcquired, resourcesReleased)
        assertTrue(resourcesReleased > 0)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions does not fetch second page when only first is consumed`() = testWithProtocols { clientProtocol, agentProtocol ->
        var itemsGenerated = 0
        
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
                // The Agent's setPaginatedRequestHandler with batchSize=10 will consume
                // items from this sequence in batches of 10
                return sequence {
                    for (i in 1..20) {
                        itemsGenerated++
                        yield(SessionInfo(sessionId = SessionId("session-$i"), cwd = "/project"))
                    }
                }
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        // Take only 5 items - the flow should lazily fetch data
        val flow = client.listSessions()
        val limitedSessions = flow.take(5).toList()

        assertEquals(5, limitedSessions.size)
        assertEquals("session-1", limitedSessions.first().sessionId.value)
        assertEquals("session-5", limitedSessions.last().sessionId.value)
        
        // Due to batchSize=10 in Agent.setPaginatedRequestHandler, 
        // the sequence should generate approximately 10 items for the first batch
        // (might be 11 due to iterator checking for next)
        assertTrue(itemsGenerated <= 11, "Should have generated only first batch (~10 items), but generated $itemsGenerated")
        assertTrue(itemsGenerated < 15, "Should not have fetched second batch")
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions is truly lazy and cold`() = testWithProtocols { clientProtocol, agentProtocol ->
        var fetchStarted = false
        
        val client = Client(protocol = clientProtocol)
        val agent = Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
                    )
                )
            }

            override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
                fetchStarted = true
                return sequenceOf(
                    SessionInfo(sessionId = SessionId("session-1"), cwd = "/project")
                )
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not yet implemented")
            }

            override suspend fun loadSession(
                sessionId: SessionId,
                sessionParameters: SessionCreationParameters,
            ): AgentSession {
                TODO("Not yet implemented")
            }
        })

        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        // Create flow but don't collect yet
        val flow = client.listSessions()
        
        // Flow is cold - should not start fetching until collection begins
        assertFalse(fetchStarted, "Flow should not start fetching before collection")
        
        // Now start collecting
        val sessions = flow.toList()
        
        // Now fetching should have started
        assertTrue(fetchStarted, "Flow should start fetching when collection begins")
        assertEquals(1, sessions.size)
    }

    @OptIn(UnstableApi::class)
    private class PagedSessionsSupport : AgentSupport {
        val requestedCursors = mutableListOf<String?>()
        var sequenceRequested = false

        override suspend fun initialize(clientInfo: ClientInfo): AgentInfo = AgentInfo(
            clientInfo.protocolVersion,
            capabilities = AgentCapabilities(
                sessionCapabilities = SessionCapabilities(list = SessionListCapabilities())
            )
        )

        override suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
            sequenceRequested = true
            return emptySequence()
        }

        override suspend fun listSessions(
            cwd: String?,
            additionalDirectories: List<String>?,
            cursor: String?,
            _meta: JsonElement?,
        ): ListSessionsResponse {
            requestedCursors += cursor
            // Stands in for a database query that has to suspend for each page.
            yield()
            val page = when (cursor) {
                null -> 0
                "page-1" -> 1
                "page-2" -> 2
                else -> jsonRpcInvalidParams("No such cursor: $cursor")
            }
            return ListSessionsResponse(
                sessions = (1..2).map { SessionInfo(SessionId("session-$page-$it"), cwd = cwd ?: "/project") },
                nextCursor = if (page < 2) "page-${page + 1}" else null,
            )
        }

        override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
            TODO("Not yet implemented")
        }
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions serves pages from the per-page hook`() = testWithProtocols { clientProtocol, agentProtocol ->
        val support = PagedSessionsSupport()
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = support)
        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val sessions = client.listSessions(cwd = "/work").toList()

        assertEquals(
            listOf("session-0-1", "session-0-2", "session-1-1", "session-1-2", "session-2-1", "session-2-2"),
            sessions.map { it.sessionId.value }
        )
        assertTrue(sessions.all { it.cwd == "/work" })
        assertEquals(listOf(null, "page-1", "page-2"), support.requestedCursors)
        assertFalse(support.sequenceRequested, "the sequence hook is not used once the per-page hook is overridden")
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions fetches only the pages that are collected`() = testWithProtocols { clientProtocol, agentProtocol ->
        val support = PagedSessionsSupport()
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = support)
        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        val sessions = client.listSessions().take(3).toList()

        assertEquals(listOf("session-0-1", "session-0-2", "session-1-1"), sessions.map { it.sessionId.value })
        assertEquals(listOf(null, "page-1"), support.requestedCursors)
    }

    @OptIn(UnstableApi::class)
    @Test
    fun `list sessions rejects a cursor unknown to the per-page hook`() = testWithProtocols { clientProtocol, agentProtocol ->
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = PagedSessionsSupport())
        client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

        // An INVALID_PARAMS response reaches the caller as AcpExpectedError.
        val exception = assertFailsWith<AcpExpectedError> {
            AcpMethod.AgentMethods.V1.SessionList(clientProtocol, ListSessionsRequest(cursor = "bogus"))
        }
        assertEquals("No such cursor: bogus", exception.message)
    }


    @OptIn(UnstableApi::class)
    @Test
    fun `providers capability and methods are wired through client api`() = testWithProtocols { clientProtocol, agentProtocol ->
        var lastSetProvider: SetProvidersRequest? = null
        var lastDisabledProviderId: String? = null

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(providers = ProvidersCapabilities())
                )
            }

            override suspend fun listProviders(_meta: JsonElement?): ListProvidersResponse {
                return ListProvidersResponse(
                    providers = listOf(
                        ProviderInfo(
                            id = "main",
                            supported = listOf(LlmProtocol.OPENAI, LlmProtocol.ANTHROPIC),
                            required = false,
                            current = ProviderCurrentConfig(
                                apiType = LlmProtocol.OPENAI,
                                baseUrl = "https://api.openai.com/v1"
                            )
                        ),
                        ProviderInfo(
                            id = "backup",
                            supported = listOf(LlmProtocol.OPENAI),
                            required = false
                        )
                    )
                )
            }

            override suspend fun setProvider(
                id: String,
                apiType: LlmProtocol,
                baseUrl: String,
                headers: Map<String, String>?,
                _meta: JsonElement?
            ): SetProvidersResponse {
                lastSetProvider = SetProvidersRequest(id, apiType, baseUrl, headers, _meta)
                return SetProvidersResponse()
            }

            override suspend fun disableProvider(id: String, _meta: JsonElement?): DisableProvidersResponse {
                lastDisabledProviderId = id
                return DisableProvidersResponse()
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not needed for providers test")
            }
        })

        val agentInfo = client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
        assertNotNull(agentInfo.capabilities.providers)

        val providersResponse = client.listProviders()
        assertEquals(2, providersResponse.providers.size)
        assertEquals("main", providersResponse.providers[0].id)
        assertEquals(LlmProtocol.OPENAI, providersResponse.providers[0].current?.apiType)
        assertNull(providersResponse.providers[1].current)

        client.setProvider(
            id = "main",
            apiType = LlmProtocol.ANTHROPIC,
            baseUrl = "https://api.anthropic.com",
            headers = mapOf("x-api-key" to "test-key")
        )
        assertNotNull(lastSetProvider)
        assertEquals("main", lastSetProvider.id)
        assertEquals(LlmProtocol.ANTHROPIC, lastSetProvider.apiType)
        assertEquals("https://api.anthropic.com", lastSetProvider.baseUrl)
        assertEquals("test-key", lastSetProvider.headers?.get("x-api-key"))

        client.disableProvider("main")
        assertEquals("main", lastDisabledProviderId)
    }

    @Test
    fun `quota status and status updates are wired through client api`() = testWithProtocols { clientProtocol, agentProtocol ->
        val pools = listOf(QuotaPool(poolId = QuotaPoolId("credits"), state = QuotaPoolState.Available))
        val requestMeta = buildJsonObject { put("trace", "v1-req") }
        val responseMeta = buildJsonObject { put("trace", "v1-res") }
        val updateMeta = buildJsonObject { put("trace", "v1-upd") }
        var receivedMeta: JsonElement? = null
        val receivedUpdate = CompletableDeferred<QuotaStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V1.QuotaStatusUpdate) { receivedUpdate.complete(it) }

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion, capabilities = AgentCapabilities(quota = QuotaCapabilities()))
            }

            override suspend fun quotaStatus(_meta: JsonElement?): QuotaStatusResponse {
                receivedMeta = _meta
                return QuotaStatusResponse(pools = pools, _meta = responseMeta)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not needed for quota test")
            }
        })

        val agentInfo = client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
        assertNotNull(agentInfo.capabilities.quota)
        AcpMethod.ClientMethods.V1.QuotaStatusUpdate(agentProtocol, QuotaStatusUpdateNotification(pools, updateMeta))

        assertEquals(QuotaStatusResponse(pools = pools, _meta = responseMeta), client.quotaStatus(requestMeta))
        assertEquals(requestMeta, receivedMeta)
        assertEquals(QuotaStatusUpdateNotification(pools, updateMeta), receivedUpdate.await())
    }

    @Test
    fun `auth status query and update reach the client without a session`() = testWithProtocols { clientProtocol, agentProtocol ->
        val accounts = listOf(AuthAccount(label = "Claude Max", active = true, email = "ada@example.com"))
        val receivedUpdate = CompletableDeferred<AuthStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V1.AuthStatusUpdate) { receivedUpdate.complete(it) }

        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo =
                AgentInfo(clientInfo.protocolVersion, capabilities = AgentCapabilities(auth = AgentAuthCapabilities(status = AuthStatusCapabilities())))

            override suspend fun authStatus(_meta: JsonElement?): AuthStatusResponse =
                AuthStatusResponse(AuthState.Unauthenticated)

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                TODO("Not needed for auth status test")
            }
        })

        val agentInfo = client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
        assertEquals(AuthStatusCapabilities(), agentInfo.capabilities.auth.status)
        assertEquals(AuthStatusResponse(AuthState.Unauthenticated), client.authStatus())
        AcpMethod.ClientMethods.V1.AuthStatusUpdate(agentProtocol, AuthStatusUpdateNotification(AuthState.Authenticated, accounts))
        assertEquals(AuthStatusUpdateNotification(AuthState.Authenticated, accounts), receivedUpdate.await())
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `session ready notifies available commands`() = testWithProtocols { clientProtocol, agentProtocol ->
        val readyUpdate = CompletableDeferred<SessionUpdate>()
        val client = Client(protocol = clientProtocol)
        Agent(protocol = agentProtocol, agentSupport = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                return AgentInfo(clientInfo.protocolVersion)
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                return object : AgentSession {
                    override val sessionId: SessionId = SessionId("ready-session-id")

                    override suspend fun postInitialize() {
                        currentCoroutineContext().client.notify(
                            SessionUpdate.AvailableCommandsUpdate(
                                listOf(AvailableCommand("help", "Show available commands", AvailableCommandInput.Unstructured("topic")))
                            )
                        )
                    }

                    override suspend fun prompt(
                        content: List<ContentBlock>,
                        _meta: JsonElement?,
                    ): Flow<Event> = emptyFlow()
                }
            }
        })

        client.initialize(ClientInfo(protocolVersion = 10))
        client.newSession(SessionCreationParameters("/test/path", emptyList())) { _, _ ->
            object : ClientSessionOperations {
                override suspend fun requestPermissions(
                    toolCall: SessionUpdate.ToolCallUpdate,
                    permissions: List<PermissionOption>,
                    _meta: JsonElement?,
                ): RequestPermissionResponse {
                    return RequestPermissionResponse(RequestPermissionOutcome.Cancelled)
                }

                override suspend fun notify(event: SessionEvent) {
                    if (event !is SessionEvent.Update) return
                    val notification = event.update
                    readyUpdate.complete(notification)
                }
            }
        }

        val update = withTimeout(1000) { readyUpdate.await() }
        assertTrue(update is SessionUpdate.AvailableCommandsUpdate)
        val command = (update as SessionUpdate.AvailableCommandsUpdate).availableCommands.single()
        assertEquals("help", command.name)
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `v1 sessionOptions and setup configOptions round trip`() {
        val seenSetup = mutableListOf<Pair<String, List<InitialSessionConfigOption>>>()
        val seenSet = mutableListOf<Pair<SessionConfigId, SessionConfigOptionValue>>()
        val support = object : AgentSupport {
            private var supportsBooleanOptions = false

            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo {
                supportsBooleanOptions = clientInfo.capabilities.session?.configOptions?.boolean != null
                return AgentInfo(
                    clientInfo.protocolVersion,
                    capabilities = AgentCapabilities(
                        loadSession = true,
                        sessionCapabilities = SessionCapabilities(
                            fork = SessionForkCapabilities(),
                            resume = SessionResumeCapabilities(),
                            options = SessionOptionsCapabilities(),
                        ),
                    ),
                )
            }

            override suspend fun sessionOptions(request: SessionOptionsRequest): SessionOptionsResponse {
                return SessionOptionsResponse(
                    modes = SessionModeState(SessionModeId("ask"), listOf(SessionMode(SessionModeId("ask"), "Ask"))),
                    configOptions = buildList {
                        add(
                            SessionConfigOption.select(
                                id = "mode",
                                name = "Mode",
                                currentValue = "ask",
                                options = SessionConfigSelectOptions.Flat(
                                    listOf(
                                        SessionConfigSelectOption(SessionConfigValueId("ask"), "Ask"),
                                        SessionConfigSelectOption(SessionConfigValueId("code"), "Code"),
                                    ),
                                ),
                            ),
                        )
                        if (supportsBooleanOptions) add(SessionConfigOption.boolean("verbose", "Verbose", false))
                    },
                )
            }

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession {
                seenSetup += "new" to sessionParameters.configOptions
                return TestAgentSession()
            }

            override suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetup += "load" to sessionParameters.configOptions
                return sessionWithId(sessionId)
            }

            override suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetup += "fork" to sessionParameters.configOptions
                return sessionWithId(SessionId("forked"))
            }

            override suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
                seenSetup += "resume" to sessionParameters.configOptions
                return sessionWithId(sessionId)
            }

            private fun sessionWithId(id: SessionId): AgentSession = object : AgentSession by TestAgentSession() {
                override val sessionId: SessionId = id
                override val configOptions: List<SessionConfigOption> =
                    listOf(SessionConfigOption.boolean("verbose", "Verbose", false))

                override suspend fun setConfigOption(
                    configId: SessionConfigId,
                    value: SessionConfigOptionValue,
                    _meta: JsonElement?,
                ): SetSessionConfigOptionResponse {
                    seenSet += configId to value
                    return SetSessionConfigOptionResponse(configOptions)
                }
            }
        }

        val initial = listOf(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("code")),
            InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(true)),
        )
        val opsFactory = ClientOperationsFactory { _, _ -> TestClientSessionOperations() }

        testWithProtocols { clientProtocol, agentProtocol ->
            val client = Client(protocol = clientProtocol)
            Agent(protocol = agentProtocol, agentSupport = support)
            client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))
            val unoptedOptions = client.sessionOptions("/work", listOf("/lib"))
            assertEquals(SessionModeId("ask"), unoptedOptions.modes?.currentModeId)
            assertEquals(listOf("mode"), unoptedOptions.configOptions?.map { it.id.value })

            val gatedErr = assertFailsWith<AcpExpectedError> {
                client.newSession(SessionCreationParameters("/work", emptyList(), configOptions = initial), opsFactory)
            }
            assertTrue(gatedErr.message.contains("session.configOptions.boolean"))
            assertTrue(seenSetup.isEmpty())
        }

        testWithProtocols { clientProtocol, agentProtocol ->
            val client = Client(protocol = clientProtocol)
            Agent(protocol = agentProtocol, agentSupport = support)
            client.initialize(
                ClientInfo(
                    protocolVersion = LATEST_PROTOCOL_VERSION,
                    capabilities = ClientCapabilities(
                        session = ClientSessionCapabilities(
                            configOptions = SessionConfigOptionsCapabilities(boolean = BooleanConfigOptionCapabilities()),
                        ),
                    ),
                ),
            )
            val queried = client.sessionOptions("/work", listOf("/lib"))
            assertEquals(listOf("mode", "verbose"), queried.configOptions?.map { it.id.value })

            val params = SessionCreationParameters("/work", emptyList(), configOptions = initial)
            client.newSession(params, opsFactory)
            val loaded = client.loadSession(SessionId("s-load"), params, opsFactory)
            client.forkSession(SessionId("s-load"), params, opsFactory)
            client.resumeSession(SessionId("s-resume"), params, opsFactory)

            assertEquals(
                listOf("new" to initial, "load" to initial, "fork" to initial, "resume" to initial),
                seenSetup,
            )

            loaded.setConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(false))
            assertEquals<List<Pair<SessionConfigId, SessionConfigOptionValue>>>(
                listOf(SessionConfigId("verbose") to SessionConfigOptionValue.BoolValue(false)),
                seenSet,
            )
        }
    }

    @Test
    @OptIn(UnstableApi::class)
    fun `v1 sessionOptions propagates unknown session errors`() {
        val support = object : AgentSupport {
            override suspend fun initialize(clientInfo: ClientInfo): AgentInfo = AgentInfo(
                clientInfo.protocolVersion,
                capabilities = AgentCapabilities(
                    loadSession = true,
                    sessionCapabilities = SessionCapabilities(options = SessionOptionsCapabilities()),
                ),
            )

            override suspend fun sessionOptions(request: SessionOptionsRequest): SessionOptionsResponse =
                throw JsonRpcException(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, "Unknown session")

            override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession =
                error("session creation is not used by this test")
        }

        testWithProtocols { clientProtocol, agentProtocol ->
            val client = Client(protocol = clientProtocol)
            Agent(protocol = agentProtocol, agentSupport = support)
            client.initialize(ClientInfo(protocolVersion = LATEST_PROTOCOL_VERSION))

            val error = assertFailsWith<JsonRpcException> {
                client.sessionOptions("/work", sessionId = SessionId("missing"))
            }
            assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code)
        }
    }

}
