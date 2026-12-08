@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.agent.AgentInfo
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AgentCapabilities
import com.agentclientprotocol.model.InitialSessionConfigOption
import com.agentclientprotocol.model.InitializeResponse
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.NewSessionResponse
import com.agentclientprotocol.model.SessionCapabilities
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigOptionValue
import com.agentclientprotocol.model.SessionForkCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionOptionsCapabilities
import com.agentclientprotocol.model.SessionOptionsResponse
import com.agentclientprotocol.model.SessionResumeCapabilities
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SessionOptionsClientTest {
    @Test
    fun `session options fails before initialization`() = withScriptedClient { (client, agent) ->
        val failure = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }

        assertTrue(failure.message.contains("before initialization completes"))
        agent.assertNoRequest()
    }

    @Test
    fun `session options requires option support and load or resume context`() {
        withScriptedClient { (client, agent) ->
            initialize(client, agent, AgentInfo())
            val failure = assertFailsWith<AcpExpectedError> { client.sessionOptions("/work") }
            assertTrue(failure.message.contains("did not advertise sessionCapabilities.options"))
            agent.assertNoRequest()
        }

        withScriptedClient { (client, agent) ->
            initialize(client, agent, agentInfo(options = true, fork = true))
            val failure = assertFailsWith<AcpExpectedError> {
                client.sessionOptions("/work", sessionId = SessionId("s1"))
            }
            assertTrue(failure.message.contains("loadSession or sessionCapabilities.resume"))
            agent.assertNoRequest()
        }
    }

    @Test
    fun `session options sends request for a loadable session`() = withScriptedClient { (client, agent) ->
        initialize(client, agent, agentInfo(options = true, load = true))
        val result = async { client.sessionOptions("/work", listOf("/extra"), SessionId("s1")) }
        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionOptions.methodName)
        assertEquals(
            ACPJson.parseToJsonElement("""{"cwd":"/work","additionalDirectories":["/extra"],"sessionId":"s1"}"""),
            request.params,
        )
        agent.answer(request, AcpMethod.AgentMethods.V1.SessionOptions.responseSerializer, SessionOptionsResponse())
        result.await()
    }

    @Test
    fun `session options sends request for a resumable session`() = withScriptedClient { (client, agent) ->
        initialize(client, agent, agentInfo(options = true, resume = true))
        val result = async { client.sessionOptions("/work", sessionId = SessionId("s1")) }
        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionOptions.methodName)

        assertEquals(ACPJson.parseToJsonElement("""{"cwd":"/work","sessionId":"s1"}"""), request.params)
        agent.answer(request, AcpMethod.AgentMethods.V1.SessionOptions.responseSerializer, SessionOptionsResponse())
        result.await()
    }

    @Test
    fun `setup option preconditions fail locally and release session ids`() {
        val factory = ClientOperationsFactory { _, _ -> RecordingOperations() }
        val option = InitialSessionConfigOption(
            SessionConfigId("mode"),
            SessionConfigOptionValue.StringValue("code"),
        )
        val booleanOption = InitialSessionConfigOption(
            SessionConfigId("verbose"),
            SessionConfigOptionValue.BoolValue(true),
        )

        withScriptedClient { (client, agent) ->
            val parameters = SessionCreationParameters("/work", emptyList(), configOptions = listOf(option))
            val beforeInitialize = assertFailsWith<AcpExpectedError> { client.newSession(parameters, factory) }
            assertTrue(beforeInitialize.message.contains("before initialization completes"))
            agent.assertNoRequest()

            initialize(client, agent, AgentInfo())
            val unsupported = assertFailsWith<AcpExpectedError> { client.newSession(parameters, factory) }
            assertTrue(unsupported.message.contains("did not advertise sessionCapabilities.options"))
            agent.assertNoRequest()
        }

        withScriptedClient { (client, agent) ->
            initialize(client, agent, agentInfo(options = true, load = true))
            val duplicate = SessionCreationParameters(
                "/work",
                emptyList(),
                configOptions = listOf(option, option.copy(value = SessionConfigOptionValue.StringValue("ask"))),
            )
            val invalidInputs = listOf(
                duplicate to "Duplicate configId",
                SessionCreationParameters("/work", emptyList(), configOptions = listOf(booleanOption)) to "boolean configOptions",
            )
            for ((parameters, expectedMessage) in invalidInputs) {
                val failure = assertFailsWith<AcpExpectedError> {
                    client.loadSession(SessionId("same"), parameters, factory)
                }
                assertTrue(failure.message.contains(expectedMessage))
            }
            agent.assertNoRequest()

            val opening = async {
                client.loadSession(SessionId("same"), SessionCreationParameters("/work", emptyList()), factory)
            }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
            val session = opening.await()
            val setterFailure = assertFailsWith<AcpExpectedError> {
                session.setConfigOption(booleanOption.configId, booleanOption.value)
            }
            assertTrue(setterFailure.message.contains("did not advertise session.configOptions.boolean"))
            agent.assertNoRequest()
        }
    }
    private suspend fun CoroutineScope.initialize(client: Client, agent: ScriptedAgentTransport, info: AgentInfo) {
        val initializing = async { client.initialize(ClientInfo()) }
        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.Initialize.methodName)
        agent.answer(request, AcpMethod.AgentMethods.V1.Initialize.responseSerializer, info.asInitializeResponse())
        initializing.await()
    }

    private fun AgentInfo.asInitializeResponse() = InitializeResponse(
        protocolVersion = protocolVersion,
        agentCapabilities = capabilities,
        authMethods = authMethods,
        agentInfo = implementation,
        _meta = _meta,
    )

    private fun agentInfo(
        options: Boolean = false,
        load: Boolean = false,
        resume: Boolean = false,
        fork: Boolean = false,
    ) = AgentInfo(
        capabilities = AgentCapabilities(
            loadSession = load,
            sessionCapabilities = SessionCapabilities(
                options = if (options) SessionOptionsCapabilities() else null,
                resume = if (resume) SessionResumeCapabilities() else null,
                fork = if (fork) SessionForkCapabilities() else null,
            ),
        ),
    )
}