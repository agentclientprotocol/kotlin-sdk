package com.agentclientprotocol.client

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.AcpCreatedSessionResponse
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.ForkSessionResponse
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.NewSessionResponse
import com.agentclientprotocol.model.ResumeSessionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.MethodName
import kotlinx.atomicfu.atomic
import kotlinx.serialization.json.JsonPrimitive

/**
 * One way to open a root session: the call, its method, and the answer the scripted agent gives.
 *
 * @property replayRequested whether the agent replays the session's history, as for `session/load`
 */
internal class RootOpening(
    private val name: String,
    val method: MethodName,
    val replayRequested: Boolean,
    private val withOperations: (suspend (Client, SessionId, SessionCreationParameters, ClientSessionOperations) -> ClientSession)? = null,
    private val withFactory: (suspend (Client, SessionId, SessionCreationParameters, ClientOperationsFactory) -> ClientSession)? = null,
    private val answerWith: (ScriptedAgentTransport, JsonRpcRequest, SessionId, JsonPrimitive) -> AcpCreatedSessionResponse,
) {
    /**
     * Whether the call takes a [ClientOperationsFactory].
     */
    val factory: Boolean get() = withFactory != null

    /**
     * Opens [id], or the session whose id the answer gives, with the operations that [operationsFor] creates for it.
     */
    suspend fun open(
        client: Client,
        id: SessionId,
        parameters: SessionCreationParameters,
        operationsFor: (SessionId) -> ClientSessionOperations,
    ): ClientSession =
        if (withOperations != null) {
            withOperations(client, id, parameters, operationsFor(id))
        } else {
            openWithFactory(client, id, parameters) { sessionId, _ -> operationsFor(sessionId) }
        }

    /**
     * Opens like [open], with the app's [factory]. Only for an opening that takes one.
     */
    suspend fun openWithFactory(client: Client, id: SessionId, parameters: SessionCreationParameters, factory: ClientOperationsFactory): ClientSession =
        checkNotNull(withFactory) { "$name takes no factory" }(client, id, parameters, factory)

    /**
     * Answers [request] for [id] with a response whose `_meta` is unique and starts with [tag], and returns it.
     */
    fun answer(agent: ScriptedAgentTransport, request: JsonRpcRequest, id: SessionId, tag: String = name): AcpCreatedSessionResponse =
        answerWith(agent, request, id, JsonPrimitive("$tag-${responseCount.incrementAndGet()}"))

    override fun toString() = name
}

/**
 * Opens a root with [operations], from the app's factory for an opening that takes one.
 */
internal suspend fun RootOpening.open(client: Client, id: SessionId, parameters: SessionCreationParameters, operations: ClientSessionOperations): ClientSession =
    open(client, id, parameters) { operations }

internal val loadWithOperations = RootOpening(
    "load with operations", AcpMethod.AgentMethods.V1.SessionLoad.methodName, replayRequested = true,
    withOperations = { client, id, parameters, operations -> client.loadSession(id, parameters, operations) },
    answerWith = { agent, request, _, meta -> answerLoad(agent, request, meta) },
)
internal val resumeWithOperations = RootOpening(
    "resume with operations", AcpMethod.AgentMethods.V1.SessionResume.methodName, replayRequested = false,
    withOperations = { client, id, parameters, operations -> client.resumeSession(id, parameters, operations) },
    answerWith = { agent, request, _, meta -> answerResume(agent, request, meta) },
)
internal val loadWithFactory = RootOpening(
    "load with a factory", AcpMethod.AgentMethods.V1.SessionLoad.methodName, replayRequested = true,
    withFactory = { client, id, parameters, factory -> client.loadSession(id, parameters, factory) },
    answerWith = { agent, request, _, meta -> answerLoad(agent, request, meta) },
)
internal val resumeWithFactory = RootOpening(
    "resume with a factory", AcpMethod.AgentMethods.V1.SessionResume.methodName, replayRequested = false,
    withFactory = { client, id, parameters, factory -> client.resumeSession(id, parameters, factory) },
    answerWith = { agent, request, _, meta -> answerResume(agent, request, meta) },
)
internal val newWithFactory = RootOpening(
    "new", AcpMethod.AgentMethods.V1.SessionNew.methodName, replayRequested = false,
    withFactory = { client, _, parameters, factory -> client.newSession(parameters, factory) },
    answerWith = { agent, request, id, meta ->
        NewSessionResponse(id, _meta = meta).also { agent.answer(request, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, it) }
    },
)
internal val forkWithFactory = RootOpening(
    "fork", AcpMethod.AgentMethods.V1.SessionFork.methodName, replayRequested = false,
    withFactory = { client, _, parameters, factory -> client.forkSession(SessionId("fork-source"), parameters, factory) },
    answerWith = { agent, request, id, meta ->
        ForkSessionResponse(id, _meta = meta).also { agent.answer(request, AcpMethod.AgentMethods.V1.SessionFork.responseSerializer, it) }
    },
)

internal val allOpenings = listOf(loadWithOperations, resumeWithOperations, loadWithFactory, resumeWithFactory, newWithFactory, forkWithFactory)

/**
 * The openings whose session id is known before the request, so the one-opening rule refuses them before it.
 */
internal val knownIdOpenings = listOf(loadWithOperations, resumeWithOperations, loadWithFactory, resumeWithFactory)

internal val factoryOpenings = allOpenings.filter { it.factory }

/**
 * Answers the `session/load` [request] with a response whose `_meta` is unique and starts with [tag], and returns it.
 */
internal fun loadResponse(agent: ScriptedAgentTransport, request: JsonRpcRequest, tag: String = "load"): LoadSessionResponse =
    answerLoad(agent, request, JsonPrimitive("$tag-${responseCount.incrementAndGet()}"))

private fun answerLoad(agent: ScriptedAgentTransport, request: JsonRpcRequest, meta: JsonPrimitive): LoadSessionResponse =
    LoadSessionResponse(_meta = meta).also { agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, it) }

private fun answerResume(agent: ScriptedAgentTransport, request: JsonRpcRequest, meta: JsonPrimitive): ResumeSessionResponse =
    ResumeSessionResponse(_meta = meta).also { agent.answer(request, AcpMethod.AgentMethods.V1.SessionResume.responseSerializer, it) }

private val responseCount = atomic(0)
