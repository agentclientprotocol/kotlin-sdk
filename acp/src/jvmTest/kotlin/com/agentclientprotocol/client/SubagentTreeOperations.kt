@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.internal.ClientSessionContextElement
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.ElicitationOperations
import com.agentclientprotocol.common.FileSystemOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.common.TerminalOperations
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CompleteElicitationNotification
import com.agentclientprotocol.model.CreateElicitationRequest
import com.agentclientprotocol.model.CreateElicitationResponse
import com.agentclientprotocol.model.CreateTerminalResponse
import com.agentclientprotocol.model.ElicitationAction
import com.agentclientprotocol.model.ElicitationId
import com.agentclientprotocol.model.EnvVariable
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.ReadTextFileResponse
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionCancelCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.model.SubagentSessionCapabilities
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The operations of every session in one test, root or subagent, by session id, and the log of the calls that
 * created them.
 */
internal class SubagentWorld {
    /**
     * Every creation of operations, in call order: `root <id>` for a root, `<parent> -> <child>` for a subagent.
     */
    val log = MutableStateFlow<List<String>>(emptyList())

    private val operations = MutableStateFlow<Map<SessionId, TreeOperations>>(emptyMap())

    /**
     * Customizes each new [TreeOperations] before it is used.
     */
    var configure: (TreeOperations) -> Unit = {}

    /**
     * Creates the operations of a root session [id].
     */
    fun root(id: SessionId): TreeOperations {
        log.update { it + "root $id" }
        return create(id)
    }

    fun create(id: SessionId): TreeOperations =
        TreeOperations(id, this).also { configure(it) }.also { created -> operations.update { it + (id to created) } }

    fun operationsOrNull(id: SessionId): TreeOperations? = operations.value[id]

    suspend fun awaitOperations(id: SessionId): TreeOperations =
        withTimeout(TIMEOUT) { operations.first { id in it }.getValue(id) }

    companion object {
        val TIMEOUT = 5.seconds
    }
}

/**
 * Operations that record the events of their session, create the operations of its subagents through [world], and
 * answer every request with their own session id and the session id of the call's context.
 */
internal class TreeOperations(
    val id: SessionId,
    private val world: SubagentWorld,
) : ClientSessionOperations, SubagentOperations, FileSystemOperations, TerminalOperations, ElicitationOperations {
    /**
     * Every event in delivery order: the update, or [SETUP] for the marker.
     */
    val events = MutableStateFlow<List<Any>>(emptyList())

    val permissionRequests = MutableStateFlow<List<SessionUpdate.ToolCallUpdate>>(emptyList())

    /**
     * Runs inside `notify` before the event is recorded, with the session of the call's context, if any.
     */
    var onNotify: suspend (SessionEvent, BaseClientSession?) -> Unit = { _, _ -> }

    /**
     * Creates the operations of the subagent; runs inside [createSubagentOperations] after the call is logged.
     */
    var createChild: suspend (SessionId) -> ClientSessionOperations = { world.create(it) }

    var answerPermission: suspend (SessionUpdate.ToolCallUpdate) -> RequestPermissionResponse = { ALLOWED }

    /**
     * Runs inside the handlers of `fs/read_text_file`, `terminal/create` and `elicitation/create` before they answer,
     * with the request's method name; it may suspend or throw.
     */
    var beforeAnswer: suspend (String) -> Unit = {}

    /**
     * The action of every elicitation this session answers.
     */
    var elicitationAction: ElicitationAction = ElicitationAction.Decline

    /**
     * The ids of the elicitations whose completion reached this session, in arrival order.
     */
    val completedElicitations = MutableStateFlow<List<ElicitationId>>(emptyList())

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        permissionRequests.update { it + toolCall }
        return answerPermission(toolCall)
    }

    override suspend fun notify(event: SessionEvent) {
        onNotify(event, contextSession())
        events.update {
            it + when (event) {
                is SessionEvent.Update -> event.update
                is SessionEvent.Setup -> SETUP
            }
        }
    }

    override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations {
        world.log.update { it + "$id -> $sessionId" }
        return createChild(sessionId)
    }

    override suspend fun fsReadTextFile(path: String, line: UInt?, limit: UInt?, _meta: JsonElement?): ReadTextFileResponse {
        beforeAnswer(AcpMethod.ClientMethods.V1.FsReadTextFile.methodName.name)
        return ReadTextFileResponse(answer())
    }

    override suspend fun terminalCreate(
        command: String,
        args: List<String>,
        cwd: String?,
        env: List<EnvVariable>,
        outputByteLimit: ULong?,
        _meta: JsonElement?,
    ): CreateTerminalResponse {
        beforeAnswer(AcpMethod.ClientMethods.V1.TerminalCreate.methodName.name)
        return CreateTerminalResponse(answer())
    }

    override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse {
        beforeAnswer(AcpMethod.ClientMethods.V1.ElicitationCreate.methodName.name)
        return CreateElicitationResponse(elicitationAction, _meta = JsonPrimitive(answer()))
    }

    override suspend fun completeElicitation(notification: CompleteElicitationNotification) {
        completedElicitations.update { it + notification.elicitationId }
    }

    private suspend fun answer() = "$id in ${contextSession()?.sessionId}"

    suspend fun awaitEvents(count: Int): List<Any> = withTimeout(SubagentWorld.TIMEOUT) { events.first { it.size >= count } }

    suspend fun awaitEvent(event: Any) {
        withTimeout(SubagentWorld.TIMEOUT) { events.first { event in it } }
    }

    suspend fun awaitPermissionRequests(count: Int) {
        withTimeout(SubagentWorld.TIMEOUT) { permissionRequests.first { it.size >= count } }
    }

    companion object {
        const val SETUP = "Setup"
        val ALLOWED = RequestPermissionResponse(RequestPermissionOutcome.Selected(PermissionOptionId("allow")))

        private suspend fun contextSession(): BaseClientSession? =
            currentCoroutineContext()[ClientSessionContextElement.Key]?.session
    }
}

internal val CANCEL_GRANT = MaybeUndefined.Value(SubagentSessionCapabilities(cancel = SessionCancelCapabilities()))

private val SUBAGENT_ROOT_PARAMETERS = SessionCreationParameters(cwd = "/root", mcpServers = emptyList())

/**
 * A `subagent_update` for [id] that sets only the given fields.
 */
internal fun announce(
    id: SessionId,
    title: String? = null,
    cwd: String? = null,
    capabilities: MaybeUndefined<SubagentSessionCapabilities> = MaybeUndefined.Undefined,
    state: StateUpdate? = null,
) = SessionUpdate.SubagentUpdate(
    sessionId = id,
    title = title?.let { MaybeUndefined.Value(it) } ?: MaybeUndefined.Undefined,
    cwd = cwd?.let { MaybeUndefined.Value(it) } ?: MaybeUndefined.Undefined,
    capabilities = capabilities,
    state = state?.let { MaybeUndefined.Value(it) } ?: MaybeUndefined.Undefined,
)

/**
 * Opens a root with the operations that [world] creates for it.
 */
internal suspend fun RootOpening.open(client: Client, id: SessionId, parameters: SessionCreationParameters, world: SubagentWorld): ClientSession =
    open(client, id, parameters, world::root)

/**
 * Opens [root] with a load, and returns once the opening has completed.
 */
internal suspend fun CoroutineScope.openLive(client: Client, agent: ScriptedAgentTransport, root: SessionId, world: SubagentWorld): ClientSession {
    val open = async { loadWithOperations.open(client, root, SUBAGENT_ROOT_PARAMETERS, world) }
    loadWithOperations.answer(agent, agent.receiveRequest(loadWithOperations.method), root)
    return open.await()
}

/**
 * Asserts that a load of [root] whose history announces every subagent of [edges], given as parent to subagent,
 * sets each one up again and delivers its marker.
 */
internal suspend fun CoroutineScope.assertReloadRegisters(
    client: Client,
    agent: ScriptedAgentTransport,
    root: SessionId,
    vararg edges: Pair<SessionId, SessionId>,
) {
    val world = SubagentWorld()
    val retry = async { loadWithOperations.open(client, root, SUBAGENT_ROOT_PARAMETERS, world) }
    val load = agent.receiveRequest(loadWithOperations.method)
    for ((parent, subagent) in edges) agent.sendUpdate(parent, announce(subagent))
    loadWithOperations.answer(agent, load, root)
    val session = retry.await()

    for ((parent, subagent) in edges) {
        world.awaitOperations(subagent).awaitEvent(TreeOperations.SETUP)
        assertTrue("$parent -> $subagent" in world.log.value, "$subagent is set up again: ${world.log.value}")
    }
    assertEquals(edges.filter { it.first == root }.map { it.second }, session.subagents.map { it.sessionId })
}

/**
 * Waits for the next `session/cancel` and returns its session id.
 */
internal suspend fun cancelledSessionId(agent: ScriptedAgentTransport): SessionId {
    val notification = agent.receiveNotification(AcpMethod.AgentMethods.V1.SessionCancel.methodName)
    return ACPJson.decodeFromJsonElement(AcpMethod.AgentMethods.V1.SessionCancel.serializer, notification.params!!).sessionId
}
