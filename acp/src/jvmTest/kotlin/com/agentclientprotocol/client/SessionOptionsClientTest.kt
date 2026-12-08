@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.BooleanConfigOptionCapabilities
import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.ClientSessionCapabilities
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.InitialSessionConfigOption
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigOptionValue
import com.agentclientprotocol.model.SessionConfigOptionsCapabilities
import com.agentclientprotocol.model.SessionConfigValueId
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcMessage
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import com.agentclientprotocol.client.v2.Client as V2Client
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo
import com.agentclientprotocol.model.v2.InitialSessionConfigOption as V2InitialSessionConfigOption
import com.agentclientprotocol.model.v2.SessionConfigOptionValue as V2SessionConfigOptionValue

class SessionOptionsClientTest {
    private val v1BooleanOptIn = ClientInfo(
        capabilities = ClientCapabilities(
            session = ClientSessionCapabilities(
                configOptions = SessionConfigOptionsCapabilities(boolean = BooleanConfigOptionCapabilities()),
            ),
        ),
    )
    private val v1Config = listOf(
        InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("code")),
    )
    private val v1BooleanConfig = listOf(
        InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(true)),
    )
    private val v2Config = listOf(
        V2InitialSessionConfigOption(SessionConfigId("mode"), V2SessionConfigOptionValue.Id(SessionConfigValueId("code"))),
    )
    private val v1Duplicate = listOf(
        InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("ask")),
        InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("code")),
    )
    private val v2Duplicate = listOf(
        V2InitialSessionConfigOption(SessionConfigId("mode"), V2SessionConfigOptionValue.Id(SessionConfigValueId("ask"))),
        V2InitialSessionConfigOption(SessionConfigId("mode"), V2SessionConfigOptionValue.Id(SessionConfigValueId("code"))),
    )

    @Test
    fun `sessionOptions fails before initialization in both versions without wire dispatch`() {
        withV1Client(v1Init(options = true), initialize = false) { client, transport ->
            val err = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }
            assertTrue(err.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
        withV2Client(v2Init(options = true), initialize = false) { client, transport ->
            val err = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }
            assertTrue(err.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun `sessionOptions refuses unadvertised capability locally without wire dispatch`() {
        withV1Client(v1Init(options = false)) { client, transport ->
            val sentBefore = transport.sent.toList()
            val err = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }
            assertTrue(err.message.contains("sessionCapabilities.options"))
            assertEquals(sentBefore, transport.sent)
        }
        withV2Client(v2Init(options = false)) { client, transport ->
            val sentBefore = transport.sent.toList()
            val err = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }
            assertTrue(err.message.contains("session.options"))
            assertEquals(sentBefore, transport.sent)
        }
    }

    @Test
    fun `v1 sessionOptions with sessionId requires load resume or fork capability`() {
        withV1Client(v1Init(options = true)) { client, transport ->
            val sentBefore = transport.sent.toList()
            val err = assertFailsWith<AcpExpectedError> {
                client.sessionOptions("/work", sessionId = SessionId("s1"))
            }
            assertTrue(err.message.contains("sessionId"))
            assertEquals(sentBefore, transport.sent)
        }

        for (initJson in listOf(
            v1Init(options = true, loadSession = true),
            v1Init(options = true, resume = true),
            v1Init(options = true, fork = true),
        )) {
            withV1Client(initJson) { client, transport ->
                val resp = client.sessionOptions("/work", listOf("/extra"), SessionId("s1"))
                assertEquals(1, resp.configOptions?.size)
                assertEquals(
                    ACPJson.parseToJsonElement("""{"cwd":"/work","additionalDirectories":["/extra"],"sessionId":"s1"}"""),
                    transport.requests.last().params,
                )
            }
        }
    }

    @Test
    fun `v2 sessionOptions allows additionalDirectories without additionalDirectories capability`() =
        withV2Client(v2Init(options = true, additionalDirectories = false)) { client, transport ->
            val meta = ACPJson.parseToJsonElement("""{"trace":"opts"}""")
            val resp = client.sessionOptions("/work", listOf("/lib"), SessionId("s1"), meta)
            assertEquals(1, resp.configOptions.size)
            assertEquals(1, resp.availableCommands.size)
            assertEquals(
                ACPJson.parseToJsonElement(
                    """{"cwd":"/work","additionalDirectories":["/lib"],"sessionId":"s1","_meta":{"trace":"opts"}}""",
                ),
                transport.requests.last().params,
            )
        }

    @Test
    fun `v1 setup rejects non-empty configOptions before initialization`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        val nonEmpty = SessionCreationParameters("/work", emptyList(), configOptions = v1Config)

        withV1Client(v1Init(options = true), initialize = false) { client, transport ->
            val calls = listOf<suspend () -> Any>(
                { client.newSession(nonEmpty, factory) },
                { client.loadSession(SessionId("s1"), nonEmpty, factory) },
                { client.loadSession(SessionId("s1"), nonEmpty, ops) },
                { client.forkSession(SessionId("s1"), nonEmpty, factory) },
                { client.resumeSession(SessionId("s1"), nonEmpty, factory) },
                { client.resumeSession(SessionId("s1"), nonEmpty, ops) },
            )
            for (call in calls) assertFailsWith<AcpExpectedError> { call() }
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun `v1 setup rejects configOptions when the agent does not advertise support`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        val nonEmpty = SessionCreationParameters("/work", emptyList(), configOptions = v1Config)
        withV1Client(v1Init(options = false, loadSession = true, resume = true, fork = true)) { client, transport ->
            val sentBefore = transport.sent.toList()
            for (call in listOf<suspend () -> Any>(
                { client.newSession(nonEmpty, factory) },
                { client.loadSession(SessionId("s1"), nonEmpty, factory) },
                { client.loadSession(SessionId("s1"), nonEmpty, ops) },
                { client.forkSession(SessionId("s1"), nonEmpty, factory) },
                { client.resumeSession(SessionId("s1"), nonEmpty, factory) },
                { client.resumeSession(SessionId("s1"), nonEmpty, ops) },
            )) assertFailsWith<AcpExpectedError> { call() }
            assertEquals(sentBefore, transport.sent)

            // Early session holder must not remain claimed after local validation failure.
            client.loadSession(SessionId("s1"), SessionCreationParameters("/work", emptyList()), ops)
        }
    }

    @Test
    fun `v1 setup rejects duplicate configIds locally`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        val duplicate = SessionCreationParameters("/work", emptyList(), configOptions = v1Duplicate)
        withV1Client(v1Init(options = true, loadSession = true, resume = true, fork = true)) { client, transport ->
            val sentBefore = transport.sent.toList()
            for (call in listOf<suspend () -> Any>(
                { client.newSession(duplicate, factory) },
                { client.loadSession(SessionId("s1"), duplicate, factory) },
                { client.loadSession(SessionId("s1"), duplicate, ops) },
                { client.forkSession(SessionId("s1"), duplicate, factory) },
                { client.resumeSession(SessionId("s1"), duplicate, factory) },
                { client.resumeSession(SessionId("s1"), duplicate, ops) },
            )) assertFailsWith<AcpExpectedError> { call() }
            assertEquals(sentBefore, transport.sent)
        }
    }

    @Test
    fun `v2 setup rejects configOptions before initialization`() {
        withV2Client(v2Init(options = true), initialize = false) { client, transport ->
            val err = assertFailsWith<AcpExpectedError> { client.newSession("/work", configOptions = v2Config) }
            assertTrue(err.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun `v2 setup rejects configOptions when the agent does not advertise support`() {
        withV2Client(v2Init(options = false)) { client, transport ->
            val sentBefore = transport.sent.toList()
            for (call in listOf<suspend () -> Any>(
                { client.newSession("/work", configOptions = v2Config) },
                { client.resumeSession(SessionId("s1"), "/work", configOptions = v2Config) },
                { client.forkSession(SessionId("s1"), "/work", configOptions = v2Config) },
            )) {
                val err = assertFailsWith<AcpExpectedError> { call() }
                assertTrue(err.message.contains("session.options"))
            }
            assertEquals(sentBefore, transport.sent)
        }
    }

    @Test
    fun `v2 setup rejects duplicate configIds locally`() {
        withV2Client(v2Init(options = true)) { client, transport ->
            val sentBefore = transport.sent.toList()
            for (call in listOf<suspend () -> Any>(
                { client.newSession("/work", configOptions = v2Duplicate) },
                { client.resumeSession(SessionId("s1"), "/work", configOptions = v2Duplicate) },
                { client.forkSession(SessionId("s1"), "/work", configOptions = v2Duplicate) },
            )) {
                val err = assertFailsWith<AcpExpectedError> { call() }
                assertTrue(err.message.contains("Duplicate configId"))
            }
            assertEquals(sentBefore, transport.sent)
        }
    }

    @Test
    fun `legacy setup with empty configOptions works without options capability and omits field`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        withV1Client(v1Init(options = false, loadSession = true, resume = true, fork = true)) { client, transport ->
            val empty = SessionCreationParameters("/work", emptyList())
            client.newSession(empty, factory)
            client.loadSession(SessionId("s-load"), empty, ops)
            client.forkSession(SessionId("s-load"), empty, factory)
            client.resumeSession(SessionId("s-resume"), empty, ops)
            for (req in transport.requests.drop(1)) {
                assertNull(req.params!!.jsonObject["configOptions"])
            }
        }
        withV2Client(v2Init(options = false)) { client, transport ->
            client.newSession("/work")
            client.resumeSession(SessionId("s1"), "/work")
            client.forkSession(SessionId("s1"), "/work")
            for (req in transport.requests.drop(1)) {
                assertNull(req.params!!.jsonObject["configOptions"])
            }
        }
    }

    @Test
    fun `v1 setup gates boolean configOptions on client opt-in without wire dispatch`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        withV1Client(v1Init(options = true, loadSession = true, resume = true, fork = true)) { client, transport ->
            val sentBefore = transport.sent.toList()
            val boolParams = SessionCreationParameters("/work", emptyList(), configOptions = v1BooleanConfig)
            for (call in listOf<suspend () -> Any>(
                { client.newSession(boolParams, factory) },
                { client.loadSession(SessionId("s1"), boolParams, factory) },
                { client.loadSession(SessionId("s1"), boolParams, ops) },
                { client.forkSession(SessionId("s1"), boolParams, factory) },
                { client.resumeSession(SessionId("s1"), boolParams, factory) },
                { client.resumeSession(SessionId("s1"), boolParams, ops) },
            )) {
                val err = assertFailsWith<AcpExpectedError> { call() }
                assertTrue(err.message.contains("session.configOptions.boolean"))
            }
            assertEquals(sentBefore, transport.sent)

            client.newSession(SessionCreationParameters("/work", emptyList(), configOptions = v1Config), factory)
            assertEquals(sentBefore.size + 1, transport.sent.size)
        }
    }

    @Test
    fun `v1 session gates boolean config changes on client opt-in before sending`() {
        val (option) = v1BooleanConfig
        val parameters = SessionCreationParameters("/work", emptyList())
        val factory = ClientOperationsFactory { _, _ -> NoopV1Ops() }
        withV1Client(v1Init(options = true)) { client, transport ->
            val session = client.newSession(parameters, factory)
            val sentBefore = transport.sent.toList()
            val error = assertFailsWith<AcpExpectedError> { session.setConfigOption(option.configId, option.value) }
            assertTrue(error.message.contains("session.configOptions.boolean"))
            assertEquals(sentBefore, transport.sent)
        }
        withV1Client(v1Init(options = true), clientInfo = v1BooleanOptIn) { client, transport ->
            val session = client.newSession(parameters, factory)
            session.setConfigOption(option.configId, option.value)
            val request = transport.requests.last()
            assertEquals("session/set_config_option", request.method.name)
            assertEquals("true", request.params?.jsonObject?.get("value").toString())
        }
    }

    @Test
    fun `v1 setup forwards configOptions on the wire in order`() {
        val ops = NoopV1Ops()
        val factory = ClientOperationsFactory { _, _ -> ops }
        val v1Ordered = listOf(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("code")),
            InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(true)),
        )
        withV1Client(
            v1Init(options = true, loadSession = true, resume = true, fork = true),
            clientInfo = v1BooleanOptIn,
        ) { client, transport ->
            val params = SessionCreationParameters("/work", emptyList(), configOptions = v1Ordered)
            client.newSession(params, factory)
            client.loadSession(SessionId("s-load"), params, factory)
            client.loadSession(SessionId("s-load-early"), params, ops)
            client.forkSession(SessionId("s-load"), params, factory)
            client.resumeSession(SessionId("s-resume"), params, factory)
            client.resumeSession(SessionId("s-resume-early"), params, ops)
            val expected = ACPJson.parseToJsonElement(
                """[{"configId":"mode","value":"code"},{"configId":"verbose","type":"boolean","value":true}]""",
            ).jsonArray
            for (req in transport.requests.drop(1)) {
                assertEquals(expected, req.params!!.jsonObject["configOptions"])
            }
        }

    }

    @Test
    fun `v2 setup forwards configOptions on the wire in order`() {
        val ordered = listOf(
            V2InitialSessionConfigOption(SessionConfigId("mode"), V2SessionConfigOptionValue.Id(SessionConfigValueId("code"))),
            V2InitialSessionConfigOption(SessionConfigId("verbose"), V2SessionConfigOptionValue.Boolean(true)),
        )
        withV2Client(v2Init(options = true)) { client, transport ->
            client.newSession("/work", configOptions = ordered)
            client.resumeSession(SessionId("s1"), "/work", configOptions = ordered)
            client.forkSession(SessionId("s1"), "/work", configOptions = ordered)
            val expected = ACPJson.parseToJsonElement(
                """[{"configId":"mode","type":"id","value":"code"},{"configId":"verbose","type":"boolean","value":true}]""",
            ).jsonArray
            for (req in transport.requests.drop(1)) {
                assertEquals(expected, req.params!!.jsonObject["configOptions"])
            }
        }
    }


    private fun v1Init(
        options: Boolean,
        loadSession: Boolean = false,
        resume: Boolean = false,
        fork: Boolean = false,
    ): String {
        val parts = buildList {
            if (options) add(""""options":{}""")
            if (resume) add(""""resume":{}""")
            if (fork) add(""""fork":{}""")
        }.joinToString(",")
        return """{"protocolVersion":1,"agentCapabilities":{"loadSession":$loadSession,"sessionCapabilities":{$parts}}}"""
    }

    private fun v2Init(options: Boolean, additionalDirectories: Boolean = false): String {
        val parts = buildList {
            if (options) add(""""options":{}""")
            if (additionalDirectories) add(""""additionalDirectories":{}""")
        }.joinToString(",")
        return """{"protocolVersion":2,"info":{"name":"agent","version":"1"},"capabilities":{"session":{$parts}}}"""
    }

    private fun withV1Client(
        initJson: String,
        initialize: Boolean = true,
        clientInfo: ClientInfo = ClientInfo(),
        block: suspend (Client, ScriptedTransport) -> Unit,
    ) = withClient(ACPJson.parseToJsonElement(initJson)) { protocol, transport ->
        val client = Client(protocol)
        if (initialize) client.initialize(clientInfo)
        block(client, transport)
    }

    private fun withV2Client(
        initJson: String,
        initialize: Boolean = true,
        block: suspend (V2Client, ScriptedTransport) -> Unit,
    ) = withClient(ACPJson.parseToJsonElement(initJson)) { protocol, transport ->
        val client = V2Client(protocol)
        if (initialize) client.initialize(V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1")))
        block(client, transport)
    }

    private fun withClient(
        initialization: JsonElement,
        block: suspend (Protocol, ScriptedTransport) -> Unit,
    ) = runBlocking {
        val transport = ScriptedTransport(initialization)
        val protocol = Protocol(this, transport)
        protocol.start()
        try {
            withTimeout(10.seconds) { block(protocol, transport) }
        } finally {
            protocol.close()
        }
    }

    private class NoopV1Ops : ClientSessionOperations {
        override suspend fun requestPermissions(
            toolCall: SessionUpdate.ToolCallUpdate,
            permissions: List<PermissionOption>,
            _meta: JsonElement?,
        ): RequestPermissionResponse = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

        override suspend fun notify(event: SessionEvent) {}
    }

    private class ScriptedTransport(
        private val initialization: JsonElement,
    ) : BaseTransport() {
        val sent = mutableListOf<JsonRpcMessage>()
        val requests: List<JsonRpcRequest> get() = sent.filterIsInstance<JsonRpcRequest>()

        override fun start() {
            _state.value = Transport.State.STARTED
        }

        override fun close() {
            _state.value = Transport.State.CLOSED
            fireClose()
        }

        override fun send(frame: TransportFrame) {
            val request = (frame as TransportFrame.Single).message as JsonRpcRequest
            sent += request
            val isV2 = initialization.jsonObject["protocolVersion"]?.toString() == "2"
            val response = when (request.method.name) {
                "initialize" -> JsonRpcSuccessResponse(request.id, initialization)
                "session/options" -> if (isV2) {
                    JsonRpcSuccessResponse(
                        request.id,
                        ACPJson.parseToJsonElement(
                            """{"configOptions":[{"type":"boolean","configId":"verbose","name":"Verbose","currentValue":false}],"availableCommands":[{"name":"help","description":"Help"}]}""",
                        ),
                    )
                } else {
                    JsonRpcSuccessResponse(
                        request.id,
                        ACPJson.parseToJsonElement(
                            """{"configOptions":[{"id":"verbose","name":"Verbose","type":"boolean","currentValue":false}]}""",
                        ),
                    )
                }
                "session/new", "session/fork" -> {
                    val sessionId = if (request.method.name == "session/new") "created-1" else "forked-1"
                    JsonRpcSuccessResponse(
                        request.id,
                        ACPJson.parseToJsonElement(
                            if (isV2) """{"sessionId":"$sessionId"}""" else """{"sessionId":"$sessionId","configOptions":[]}""",
                        ),
                    )
                }
                "session/set_config_option" -> JsonRpcSuccessResponse(request.id, ACPJson.parseToJsonElement("""{"configOptions":[]}"""))
                "session/load", "session/resume" -> JsonRpcSuccessResponse(
                    request.id,
                    ACPJson.parseToJsonElement("{}"),
                )
                else -> error("Unexpected method ${request.method.name}")
            }
            fireFrame(TransportFrame.Single(response))
        }
    }
}
