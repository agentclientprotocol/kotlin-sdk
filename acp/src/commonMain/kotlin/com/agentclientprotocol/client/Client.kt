@file:Suppress("unused")

package com.agentclientprotocol.client

import com.agentclientprotocol.agent.AgentInfo
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.internal.ClientNesSessionImpl
import com.agentclientprotocol.client.internal.ClientSessionImpl
import com.agentclientprotocol.client.internal.ClientSessionRegistry
import com.agentclientprotocol.client.internal.ElicitationSessionStore
import com.agentclientprotocol.client.internal.RootSessionHolder
import com.agentclientprotocol.client.internal.callApp
import com.agentclientprotocol.client.internal.executeWithSession
import com.agentclientprotocol.common.*
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.*
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.util.PaginatedResponseToFlowAdapter
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

private val logger = KotlinLogging.logger {}

@Deprecated("Use Client instead", ReplaceWith("Client"))
public typealias ClientInstance = Client

/**
 * A client-side connection to an agent.
 *
 * This class provides the client's view of an ACP connection, allowing
 * clients (such as code editors) to communicate with agents. It implements
 * the {@link Agent} to provide methods for initializing sessions, sending
 * prompts, and managing the agent lifecycle.
 *
 * See protocol docs: [Client](https://agentclientprotocol.com/protocol/overview#client)
 */
@OptIn(UnstableApi::class)
public class Client(
    public val protocol: Protocol,
    @property:UnstableApi
    public val globalElicitationHandler: GlobalElicitationHandler? = null,
    @property:UnstableApi
    public val globalSessionUpdateHandler: GlobalSessionUpdateHandler? = null
) {
    private val sessions = ClientSessionRegistry(globalSessionUpdateHandler, protocol, protocol.newConnectionScope("Subagent sessions"))
    private val _nesSessions = atomic(persistentMapOf<SessionId, ClientNesSessionImpl>())
    @OptIn(UnstableApi::class)
    private val _elicitationToSession = ElicitationSessionStore()

    /**
     * Registers a handler of a session-scoped request that the session's operations answer through [Ops]. A close or
     * forget of the session ends it with `-32800`.
     */
    private inline fun <reified Ops : Any, P : AcpRequest, R : AcpResponse> handleSessionRequest(
        method: AcpMethod.AcpRequestResponseMethod<P, R>,
        crossinline sessionIdOf: (P) -> SessionId,
        crossinline call: suspend Ops.(P) -> R,
    ) {
        protocol.setRequestHandler(method) { params ->
            val sessionId = sessionIdOf(params)
            // An internal cancellation: https://agentclientprotocol.com/protocol/v1/cancellation
            val ended = { throw JsonRpcException(JsonRpcErrorCode.CANCELLED.code, "The client ended session $sessionId") }
            serveSessionRequest(sessionId, ended) { session ->
                val ops = session.operations as? Ops ?: sessionMethodNotFound<Ops>(method)
                ops.call(params)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun createSessionElicitation(params: CreateElicitationRequest, sessionId: SessionId): CreateElicitationResponse {
        // A dismissed elicitation, which agents must handle: https://agentclientprotocol.com/protocol/v1/elicitation
        val response = serveSessionRequest(sessionId, endedAnswer = { CreateElicitationResponse(ElicitationAction.Cancel) }) { session ->
            val ops = session.operations as? ElicitationOperations
                ?: sessionMethodNotFound<ElicitationOperations>(AcpMethod.ClientMethods.V1.ElicitationCreate)
            ops.createElicitation(params)
        }
        // elicitation/complete only follows an accepted URL elicitation, so track only those.
        trackUrlElicitationIfAccepted(params.mode, response, sessionId)
        return response
    }

    /**
     * Serves a request of the agent for [sessionId] with [answer] once the session has opened, unless the client
     * closes or forgets the session first: then [answer] is cancelled, and the request gets [endedAnswer].
     */
    private suspend fun <T> serveSessionRequest(
        sessionId: SessionId,
        endedAnswer: () -> T,
        answer: suspend (BaseClientSession) -> T,
    ): T {
        // Taken before the first suspension, so the request joins the race even while it waits for the session.
        val holder = sessions.holderForRequest(sessionId)
        return holder.answerUnlessEnded(endedAnswer) {
            val session = holder.session.await()
            session.executeWithSession { answer(session) }
        }
    }

    private fun createClientSession(
        sessionHolder: RootSessionHolder,
        sessionId: SessionId,
        sessionParameters: SessionCreationParameters,
        operations: ClientSessionOperations,
        sessionResponse: AcpCreatedSessionResponse,
    ): ClientSessionImpl = ClientSessionImpl(
        this, sessionId, sessionParameters, operations, sessionResponse, protocol,
        holder = sessionHolder,
    )

    /**
     * Closes the root of [sessionHolder] with [request], unless it was closed or failed to open, and removes its tree
     * after a successful answer. A success detaches the tree in the response hook, so no later message reaches it, and
     * the call then settles it, even if it ends with a cancellation after the hook ran.
     *
     * The caller must pass a [request] for the id of [sessionHolder].
     */
    internal suspend fun closeSession(sessionHolder: RootSessionHolder, request: CloseSessionRequest): CloseSessionResponse {
        when (sessions.endTarget(sessionHolder)) {
            ClientSessionRegistry.EndTarget.OPEN -> {}
            ClientSessionRegistry.EndTarget.FAILED -> error("Session ${request.sessionId} failed to open and can't be closed")
            ClientSessionRegistry.EndTarget.CLOSED -> return CloseSessionResponse()
            ClientSessionRegistry.EndTarget.FORGOTTEN -> error("Session ${request.sessionId} was forgotten and can't be closed")
        }

        /*
         * Answer before waiting for the response: an agent whose close waits for its work to end, a subagent's
         * included, would otherwise wait for the permission answer while the client waits for the close response.
         */
        sessions.markEnding(sessionHolder)

        var detached: ClientSessionRegistry.DetachedTree? = null
        try {
            /*
             * The hook also runs for an answer that arrives while a cancelled call waits for the agent's answer to its
             * cancel: the agent has closed the session then, so the failure path finishes the removal instead of
             * undoing it.
             */
            return protocol.sendRequest(
                AcpMethod.AgentMethods.V1.SessionClose, request,
                onResponse = { detached = detachEndedSession(sessionHolder) })
        } catch (e: JsonRpcException) {
            /*
             * ACP asks the client to treat `-32002` as a successful close:
             * https://agentclientprotocol.com/protocol/v1/session-setup#closing-active-sessions
             */
            if (e.code != JsonRpcErrorCode.RESOURCE_NOT_FOUND.code) throw e
            detached = detachEndedSession(sessionHolder)
            return CloseSessionResponse()
        } finally {
            detached?.let { sessions.settleSessionTree(it) }
        }
    }

    /**
     * Forgets the root of [sessionHolder] without telling the agent: ends its pending requests as a close does when it
     * starts, then removes its tree as a successful close does, and settles it. Does nothing if the tree is gone
     * already, failed to open or was forgotten.
     */
    internal suspend fun forgetSession(sessionHolder: RootSessionHolder) {
        when (sessions.endTarget(sessionHolder)) {
            ClientSessionRegistry.EndTarget.OPEN -> {}
            ClientSessionRegistry.EndTarget.FAILED,
            ClientSessionRegistry.EndTarget.CLOSED,
            ClientSessionRegistry.EndTarget.FORGOTTEN -> return
        }

        // Before the detach, so a close that sees the root gone sees the mark. Only the first forget goes on.
        if (!sessionHolder.markForgotten()) return
        sessions.markEnding(sessionHolder)
        val detached = detachEndedSession(sessionHolder) ?: return
        sessions.settleSessionTree(detached)
    }

    /**
     * Detaches the closed or forgotten root's tree and removes the elicitation entries of the ids removed with it, so
     * a later session of such an id keeps its own. It doesn't suspend, so the close's response hook can run it.
     *
     * @return `null` if the tree stayed, see [ClientSessionRegistry.detachSessionTree]
     */
    private fun detachEndedSession(sessionHolder: RootSessionHolder): ClientSessionRegistry.DetachedTree? {
        val detached = sessions.detachSessionTree(sessionHolder) ?: return null
        @OptIn(UnstableApi::class)
        _elicitationToSession.removeBySessions(detached.removedIds)
        return detached
    }

    @OptIn(UnstableApi::class)
    internal fun removeNesSession(sessionId: SessionId) {
        _nesSessions.update { it.remove(sessionId) }
    }

    private val _clientInfo = CompletableDeferred<ClientInfo>()
    private val _agentInfo = CompletableDeferred<AgentInfo>()

    init {
        // Set up request handlers for incoming agent requests
        protocol.setRequestHandler(AcpMethod.ClientMethods.V1.SessionRequestPermission) { params: RequestPermissionRequest ->
            /*
             * Taken before the first suspension, so the request joins its session's cancel race before any later
             * notification is handled, and a cancel or close answers it even while it waits for the session.
             */
            val holder = sessions.holderForRequest(params.sessionId)
            holder.permissions.answerUnlessCancelled(
                cancelledAnswer = { RequestPermissionResponse(RequestPermissionOutcome.Cancelled) },
            ) {
                val session = holder.session.await()
                session.executeWithSession {
                    session.operations.requestPermissions(params.toolCall, params.options, params._meta)
                }
            }
        }

        handleSessionRequest<FileSystemOperations, _, _>(AcpMethod.ClientMethods.V1.FsReadTextFile, { it.sessionId }) { params ->
            fsReadTextFile(params.path, params.line, params.limit, params._meta)
        }

        handleSessionRequest<FileSystemOperations, _, _>(AcpMethod.ClientMethods.V1.FsWriteTextFile, { it.sessionId }) { params ->
            fsWriteTextFile(params.path, params.content, params._meta)
        }

        handleSessionRequest<TerminalOperations, _, _>(AcpMethod.ClientMethods.V1.TerminalCreate, { it.sessionId }) { params ->
            terminalCreate(params.command, params.args, params.cwd, params.env, params.outputByteLimit, params._meta)
        }

        handleSessionRequest<TerminalOperations, _, _>(AcpMethod.ClientMethods.V1.TerminalKill, { it.sessionId }) { params ->
            terminalKill(params.terminalId, params._meta)
        }

        handleSessionRequest<TerminalOperations, _, _>(AcpMethod.ClientMethods.V1.TerminalOutput, { it.sessionId }) { params ->
            terminalOutput(params.terminalId, params._meta)
        }

        handleSessionRequest<TerminalOperations, _, _>(AcpMethod.ClientMethods.V1.TerminalRelease, { it.sessionId }) { params ->
            terminalRelease(params.terminalId, params._meta)
        }

        handleSessionRequest<TerminalOperations, _, _>(AcpMethod.ClientMethods.V1.TerminalWaitForExit, { it.sessionId }) { params ->
            terminalWaitForExit(params.terminalId, params._meta)
        }

        protocol.setNotificationHandler(AcpMethod.ClientMethods.V1.SessionUpdate) { params: SessionNotification ->
            sessions.deliverSessionUpdate(params.sessionId, params.update, params._meta)
        }

        @OptIn(UnstableApi::class)
        protocol.setRequestHandler(AcpMethod.ClientMethods.V1.ElicitationCreate) { params: CreateElicitationRequest ->
            when (val scope = params.scope) {
                is ElicitationScope.Session -> createSessionElicitation(params, scope.sessionId)
                is ElicitationScope.Request -> {
                    val sessionId = protocol.getOutgoingRequestSessionId(scope.requestId)
                    if (sessionId != null) {
                        createSessionElicitation(params, sessionId)
                    } else {
                        @OptIn(UnstableApi::class)
                        val handler = globalElicitationHandler
                            ?: acpFail("No handler for non-session elicitation")
                        handler.createElicitation(params)
                    }
                }
            }
        }

        @OptIn(UnstableApi::class)
        protocol.setNotificationHandler(AcpMethod.ClientMethods.V1.ElicitationComplete) { params: CompleteElicitationNotification ->
            // Unknown or already-completed elicitation IDs are silently ignored per the RFD.
            val sessionId = _elicitationToSession.remove(params.elicitationId)
            // The session may have been closed between the elicitation and the completion.
            val session = sessionId?.let { sessions.completedSessionOrNull(it) }
            val ops = session?.operations as? ElicitationOperations
            if (session != null && ops != null) {
                session.executeWithSession { ops.completeElicitation(params) }
            }
        }
    }

    public val clientInfo: ClientInfo
        get() {
            if (!_clientInfo.isCompleted) error("Client is not initialized yet")
            @OptIn(ExperimentalCoroutinesApi::class)
            return _clientInfo.getCompleted()
        }

    public val agentInfo: AgentInfo
        get() {
            if (!_agentInfo.isCompleted) error("Agent is not initialized yet")
            @OptIn(ExperimentalCoroutinesApi::class)
            return _agentInfo.getCompleted()
        }

    /**
     * Initializes the connection and negotiates the protocol version.
     *
     * @throws UnsupportedProtocolVersionException if the agent answers with a version outside
     *   [ClientInfo.supportedProtocolVersions]; the connection is closed before throwing
     */
    public suspend fun initialize(clientInfo: ClientInfo, _meta: JsonElement? = null): AgentInfo {
        val method = AcpMethod.AgentMethods.V1.Initialize
        val rawResponse = protocol.sendRequestRaw(
            method.methodName,
            ACPJson.encodeToJsonElement(
                method.requestSerializer,
                InitializeRequest(clientInfo.protocolVersion, clientInfo.capabilities, clientInfo.implementation, _meta),
            ),
        )
        return completeInitialize(clientInfo, rawResponse)
    }

    /** Completes initialization from an `initialize` response already received by [ClientNegotiator]. */
    internal fun completeInitialize(clientInfo: ClientInfo, rawResponse: JsonElement): AgentInfo {
        val offeredVersion = readProtocolVersionOrNull(rawResponse)
            ?: acpFail("The agent's initialize response is missing the required `protocolVersion` field")
        if (offeredVersion !in clientInfo.supportedProtocolVersions) {
            // see https://agentclientprotocol.com/protocol/v2/initialization#version-negotiation
            logger.error {
                "Agent answered protocol version $offeredVersion, which is not in " +
                    "${clientInfo.supportedProtocolVersions}; closing the connection"
            }
            protocol.close()
            throw UnsupportedProtocolVersionException(
                requestedVersion = clientInfo.protocolVersion,
                offeredVersion = offeredVersion,
                supportedVersions = clientInfo.supportedProtocolVersions,
            )
        }
        val method = AcpMethod.AgentMethods.V1.Initialize
        val initializeResponse = ACPJson.decodeFromJsonElement(method.responseSerializer, rawResponse)
        val negotiatedVersion = protocol.recordNegotiatedProtocolVersion(offeredVersion)
        if (negotiatedVersion != offeredVersion) {
            logger.warn {
                "Repeated initialize answered protocol version $offeredVersion, but this connection already " +
                "speaks $negotiatedVersion; keeping $negotiatedVersion"
            }
        }
        _clientInfo.complete(clientInfo)
        val agentInfo = AgentInfo(offeredVersion, initializeResponse.agentCapabilities, initializeResponse.authMethods, initializeResponse.agentInfo, initializeResponse._meta)
        _agentInfo.complete(agentInfo)
        return agentInfo
    }


    /**
     * Performs authentication of the agent with the specified [methodId].
     * The method may throw an exception if the authentication fails.
     */
    public suspend fun authenticate(methodId: AuthMethodId, _meta: JsonElement? = null): AuthenticateResponse {
        return AcpMethod.AgentMethods.V1.Authenticate(protocol, AuthenticateRequest(methodId, _meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Logs out of the current authenticated state.
     *
     * After a successful logout, all new sessions will require authentication.
     * There is no guarantee about the behavior of already running sessions.
     */
    @UnstableApi
    public suspend fun logout(_meta: JsonElement? = null): LogoutResponse {
        return AcpMethod.AgentMethods.V1.Logout(protocol, LogoutRequest(_meta))
    }

    /**
     * Queries the agent's authentication state and configured accounts. Credentials reported as configured are not
     * guaranteed to be valid.
     *
     * Requires a completed [initialize] call and an advertised `agentCapabilities.auth.status`.
     * Unadvertised calls fail locally without sending a request. No session is required.
     * Register a handler for [AcpMethod.ClientMethods.V1.AuthStatusUpdate] on [protocol] before [initialize] to
     * follow later changes. Agents may send updates as soon as initialization completes.
     */
    public suspend fun authStatus(_meta: JsonElement? = null): AuthStatusResponse {
        val method = AcpMethod.AgentMethods.V1.AuthStatus
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        if (_agentInfo.await().capabilities.auth.status == null) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise auth.status")
        }
        return method(protocol, AuthStatusRequest(_meta))
    }

    /**
     * **UNSTABLE**
     *
     * Queries the agent's current quota snapshot across all pools and meters.
     *
     * Requires a completed [initialize] call and `agentCapabilities.quota != null`.
     * Unadvertised calls fail locally without sending a request. No session is required.
     */
    @UnstableApi
    public suspend fun quotaStatus(_meta: JsonElement? = null): QuotaStatusResponse {
        val method = AcpMethod.AgentMethods.V1.QuotaStatus
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        if (_agentInfo.await().capabilities.quota == null) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise quota")
        }
        return method(protocol, QuotaStatusRequest(_meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Lists providers that can be configured by the client.
     */
    @UnstableApi
    public suspend fun listProviders(_meta: JsonElement? = null): ListProvidersResponse {
        return AcpMethod.AgentMethods.V1.ProvidersList(protocol, ListProvidersRequest(_meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Replaces the full configuration for one provider id.
     *
     * @param id provider id to configure
     * @param apiType protocol type for this provider
     * @param baseUrl base URL for requests sent through this provider
     * @param headers optional headers map for this provider
     * @param _meta optional metadata
     */
    @UnstableApi
    public suspend fun setProvider(
        id: String,
        apiType: LlmProtocol,
        baseUrl: String,
        headers: Map<String, String>? = null,
        _meta: JsonElement? = null
    ): SetProvidersResponse {
        return AcpMethod.AgentMethods.V1.ProvidersSet(protocol, SetProvidersRequest(id, apiType, baseUrl, headers, _meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Disables a provider by id.
     *
     * @param id provider id to disable
     * @param _meta optional metadata
     */
    @UnstableApi
    public suspend fun disableProvider(id: String, _meta: JsonElement? = null): DisableProvidersResponse {
        return AcpMethod.AgentMethods.V1.ProvidersDisable(protocol, DisableProvidersRequest(id, _meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Queries the modes and configuration options a session would start with, without creating
     * or resuming a session.
     *
     * Requires a completed [initialize] call and `agentCapabilities.sessionCapabilities.options`.
     * When [sessionId] is provided, the agent must also advertise `loadSession` or
     * `sessionCapabilities.resume`.
     */
    @UnstableApi
    public suspend fun sessionOptions(
        cwd: String,
        additionalDirectories: List<String> = emptyList(),
        sessionId: SessionId? = null,
        _meta: JsonElement? = null,
    ): SessionOptionsResponse {
        val method = AcpMethod.AgentMethods.V1.SessionOptions
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        val capabilities = _agentInfo.await().capabilities
        if (capabilities.sessionCapabilities.options == null) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise sessionCapabilities.options")
        }
        if (sessionId != null &&
            !capabilities.loadSession &&
            capabilities.sessionCapabilities.resume == null
        ) {
            acpFail(
                "Cannot pass sessionId to ${method.methodName.name}: the agent did not advertise " +
                    "loadSession or sessionCapabilities.resume"
            )
        }
        return method(protocol, SessionOptionsRequest(cwd, additionalDirectories, sessionId, _meta))
    }

    /**
     * Creates a new session with specified [sessionParameters].
     *
     * The operations get [SessionEvent.Setup] and the buffered updates as [ClientOperationsFactory] describes, which
     * also says when the call fails and what happens to the session's updates then.
     *
     * Nonempty [SessionCreationParameters.configOptions] require completed [initialize], the agent's
     * `sessionCapabilities.options` capability, and unique ids. Boolean values also require this client's
     * `session.configOptions.boolean` capability. Failed checks throw `AcpExpectedError` locally before sending.
     *
     * @param sessionParameters parameters for creating a new session
     * @param operationsFactory creates the operations of the new session after the answer, see
     * [ClientOperationsFactory.createClientOperations]; they must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the new session
     * @throws IllegalStateException if the agent answers with the id of a session that is open or being opened in
     *   this client. The client then sends nothing for that id, so it doesn't close the agent's new session: a
     *   `session/close` with that id could close the session the client already holds.
     */
    @Deprecated(
        message = "Use the newSession overload that takes ClientSessionOperations instead. Will be removed.",
        level = DeprecationLevel.WARNING,
    )
    public suspend fun newSession(sessionParameters: SessionCreationParameters, operationsFactory: ClientOperationsFactory): ClientSession {
        return openSession(sessionParameters, knownId = null, sessionIdOf = NewSessionResponse::sessionId, factory = operationsFactory) { onResponse ->
            protocol.sendRequest(
                AcpMethod.AgentMethods.V1.SessionNew,
                NewSessionRequest(
                    cwd = sessionParameters.cwd,
                    mcpServers = sessionParameters.mcpServers,
                    additionalDirectories = sessionParameters.additionalDirectories,
                    configOptions = sessionParameters.configOptions,
                    _meta = sessionParameters._meta,
                ),
                onResponse,
            )
        }
    }

    /**
     * Creates a new session with specified [sessionParameters], and delivers its updates to [operations].
     *
     * The updates that arrive before the answer are buffered and delivered to [operations] in order after it,
     * followed by [SessionEvent.Setup]. The setup marker carries the [NewSessionResponse]. Later updates arrive as
     * they come.
     *
     * The call fails when the agent answers with an error, the caller is cancelled, or `notify` throws before the
     * call returns. A failed call releases the session id, and the updates that [operations] did not receive yet,
     * and all later ones, then go to [globalSessionUpdateHandler].
     *
     * @param sessionParameters parameters for creating a new session
     * @param operations the operations of the new session, which must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the new session
     * @throws IllegalStateException if the agent answers with the id of a session that is open or being opened in
     *   this client. The client then sends nothing for that id, so it doesn't close the agent's new session: a
     *   `session/close` with that id could close the session the client already holds.
     */
    public suspend fun newSession(sessionParameters: SessionCreationParameters, operations: ClientSessionOperations): ClientSession {
        return openSession(sessionParameters, knownId = null, sessionIdOf = NewSessionResponse::sessionId, providedOperations = operations) { onResponse ->
            protocol.sendRequest(
                AcpMethod.AgentMethods.V1.SessionNew,
                NewSessionRequest(
                    cwd = sessionParameters.cwd,
                    mcpServers = sessionParameters.mcpServers,
                    additionalDirectories = sessionParameters.additionalDirectories,
                    configOptions = sessionParameters.configOptions,
                    _meta = sessionParameters._meta,
                ),
                onResponse,
            )
        }
    }

    /**
     * Load an existing session with specified [sessionId] and [sessionParameters].
     *
     * The operations get [SessionEvent.Setup] and the buffered updates as [ClientOperationsFactory] describes, which
     * also says when the call fails and what happens to the session's updates then.
     *
     * Nonempty `configOptions` have the same local preconditions as [newSession].
     *
     * @param sessionId the id of the existing session to load
     * @param sessionParameters parameters for loading the session
     * @param operationsFactory creates the operations of the new session after the answer, see
     * [ClientOperationsFactory.createClientOperations]; they must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the new session
     * @throws IllegalStateException before the request, if [sessionId] is open or being opened in this client. To
     *   load an open session again, close or forget it first, see [ClientSession.close] and [ClientSession.forget].
     */
    @Deprecated(
        message = "Use the loadSession overload that takes ClientSessionOperations instead. Will be removed.",
        level = DeprecationLevel.WARNING,
    )
    public suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operationsFactory: ClientOperationsFactory): ClientSession {
        val knownId = KnownSessionId(sessionId, replayRequested = true)
        return openSession(sessionParameters, knownId, sessionIdOf = { sessionId }, factory = operationsFactory) { onResponse ->
            protocol.sendRequest(AcpMethod.AgentMethods.V1.SessionLoad, loadSessionRequest(sessionId, sessionParameters), onResponse)
        }
    }

    /**
     * Loads an existing session with specified [sessionId] and [sessionParameters], and delivers its updates to
     * [operations] while the agent replays the history, instead of buffering them until the answer as the
     * [ClientOperationsFactory] overload does.
     *
     * Each update reaches [ClientSessionOperations.notify] exactly once and in arrival order, before and after the
     * answer, and [SessionEvent.Setup], the setup marker, marks where the answer fell among them. Before the
     * setup marker, [kotlin.coroutines.CoroutineContext.clientSession] is not available in `notify`, and `notify`
     * must not wait for this call to return. The mode and config options of the returned session are the same as with
     * the [ClientOperationsFactory] overload.
     *
     * The load fails when:
     * - the agent answers with an error;
     * - the caller is cancelled, or `notify` throws, before this call returns.
     *
     * A load that fails before the answer arrives delivers no setup marker to [operations]. Once the answer has
     * arrived, the setup marker may have been delivered even though the load then fails, so treat a failed call as a
     * failed load. The updates that [operations] did not receive yet, and all later updates for [sessionId], then go to
     * [globalSessionUpdateHandler], and [sessionId] can be loaded again. After this call has returned, a failure of
     * `notify` is logged, as for any live update.
     *
     * Nonempty `configOptions` have the same local preconditions as [newSession].
     *
     * @param sessionId the id of the existing session to load
     * @param sessionParameters parameters for loading the session
     * @param operations the operations of the session, which must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the loaded session
     * @throws IllegalStateException before the request, if [sessionId] is open or being opened in this client. To
     *   load an open session again, close or forget it first, see [ClientSession.close] and [ClientSession.forget].
     */
    public suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operations: ClientSessionOperations): ClientSession {
        val knownId = KnownSessionId(sessionId, replayRequested = true)
        return openSession(sessionParameters, knownId, sessionIdOf = { sessionId }, earlyOperations = operations) { onResponse ->
            protocol.sendRequest(AcpMethod.AgentMethods.V1.SessionLoad, loadSessionRequest(sessionId, sessionParameters), onResponse)
        }
    }

    /**
     * Deletes a session from the agent's history.
     *
     * This operation does not modify sessions loaded into this client runtime.
     *
     * @param sessionId the id of the session to delete
     * @param _meta optional metadata
     * @return the agent's [DeleteSessionResponse]
     */
    public suspend fun deleteSession(sessionId: SessionId, _meta: JsonElement? = null): DeleteSessionResponse {
        return AcpMethod.AgentMethods.V1.SessionDelete(protocol, DeleteSessionRequest(sessionId, _meta))
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Lists all existing sessions as a cold flow, automatically handling pagination. The necessary pages are fetched on demand.
     *
     * The flow is cold and finite, so any aggregation operators may be used like `toList`, `take`, etc.
     *
     * Unlike the agent's side, this method returns a cold flow instead of a sequence because remote suspend calls are being done under the hood to fetch pages.
     * Sequences don't support suspending operations between value yields.
     *
     * @param cwd optional current working directory filter
     * @param additionalDirectories optional additional directories filter
     * @param _meta optional metadata
     * @return a cold [Flow] of [SessionInfo] that lazily fetches pages as needed
     */
    @UnstableApi
    public fun listSessions(
        cwd: String? = null,
        additionalDirectories: List<String>? = null,
        _meta: JsonElement? = null
    ): Flow<SessionInfo> {
        return PaginatedResponseToFlowAdapter.asFlow { cursor ->
            AcpMethod.AgentMethods.V1.SessionList(protocol, ListSessionsRequest(cwd, additionalDirectories, cursor, _meta))
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Forks an existing session, creating a new session based on the existing session's context.
     *
     * The operations get [SessionEvent.Setup] and the buffered updates as [ClientOperationsFactory] describes, which
     * also says when the call fails and what happens to the session's updates then.
     *
     * Nonempty `configOptions` have the same local preconditions as [newSession].
     *
     * @param sessionId the id of the session to fork
     * @param sessionParameters parameters for the forked session
     * @param operationsFactory creates the operations of the new session after the answer, see
     * [ClientOperationsFactory.createClientOperations]; they must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the forked session
     * @throws IllegalStateException if the agent answers with the id of a session that is open or being opened in
     *   this client. The client then sends nothing for that id, so it doesn't close the agent's new session: a
     *   `session/close` with that id could close the session the client already holds.
     */
    @UnstableApi
    @Deprecated(
        message = "Use the forkSession overload that takes ClientSessionOperations instead. Will be removed.",
        level = DeprecationLevel.WARNING,
    )
    public suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operationsFactory: ClientOperationsFactory): ClientSession {
        return openSession(sessionParameters, knownId = null, sessionIdOf = ForkSessionResponse::sessionId, factory = operationsFactory) { onResponse ->
            protocol.sendRequest(
                AcpMethod.AgentMethods.V1.SessionFork,
                ForkSessionRequest(
                    sessionId = sessionId,
                    cwd = sessionParameters.cwd,
                    mcpServers = sessionParameters.mcpServers,
                    additionalDirectories = sessionParameters.additionalDirectories,
                    configOptions = sessionParameters.configOptions,
                    _meta = sessionParameters._meta,
                ),
                onResponse,
            )
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Forks an existing session, creating a new session based on the existing session's context, and delivers its
     * updates to [operations].
     *
     * The updates that arrive before the answer are buffered and delivered to [operations] in order after it,
     * followed by [SessionEvent.Setup]. The setup marker carries the [ForkSessionResponse]. Later updates arrive as
     * they come. The failure behavior is the same as for the [newSession] overload with a [ClientSessionOperations]
     * argument.
     *
     * @param sessionId the id of the session to fork
     * @param sessionParameters parameters for the forked session
     * @param operations the operations of the forked session, which must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the forked session
     * @throws IllegalStateException if the agent answers with the id of a session that is open or being opened in
     *   this client. The client then sends nothing for that id, so it doesn't close the agent's new session: a
     *   `session/close` with that id could close the session the client already holds.
     */
    @UnstableApi
    public suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operations: ClientSessionOperations): ClientSession {
        return openSession(sessionParameters, knownId = null, sessionIdOf = ForkSessionResponse::sessionId, providedOperations = operations) { onResponse ->
            protocol.sendRequest(
                AcpMethod.AgentMethods.V1.SessionFork,
                ForkSessionRequest(
                    sessionId = sessionId,
                    cwd = sessionParameters.cwd,
                    mcpServers = sessionParameters.mcpServers,
                    additionalDirectories = sessionParameters.additionalDirectories,
                    configOptions = sessionParameters.configOptions,
                    _meta = sessionParameters._meta,
                ),
                onResponse,
            )
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Resumes an existing session without replaying message history.
     *
     * The operations get [SessionEvent.Setup] and the buffered updates as [ClientOperationsFactory] describes, which
     * also says when the call fails and what happens to the session's updates then.
     *
     * This method is only available if the agent advertises the `session.resume` capability.
     *
     * Nonempty `configOptions` have the same local preconditions as [newSession].
     *
     * @param sessionId the id of the session to resume
     * @param sessionParameters parameters for resuming the session
     * @param operationsFactory creates the operations of the session after the answer, see
     * [ClientOperationsFactory.createClientOperations]; they must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the resumed session
     * @throws IllegalStateException before the request, if [sessionId] is open or being opened in this client. To
     *   resume an open session again, close or forget it first, see [ClientSession.close] and [ClientSession.forget].
     */
    @UnstableApi
    @Deprecated(
        message = "Use the resumeSession overload that takes ClientSessionOperations instead. Will be removed.",
        level = DeprecationLevel.WARNING,
    )
    public suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operationsFactory: ClientOperationsFactory): ClientSession {
        val knownId = KnownSessionId(sessionId, replayRequested = false)
        return openSession(sessionParameters, knownId, sessionIdOf = { sessionId }, factory = operationsFactory) { onResponse ->
            protocol.sendRequest(AcpMethod.AgentMethods.V1.SessionResume, resumeSessionRequest(sessionId, sessionParameters), onResponse)
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Resumes an existing session, and delivers the updates that arrive before the answer to [operations] at once.
     *
     * The delivery, the session state, and the failure behavior are the same as for the [loadSession] overload
     * with a [ClientSessionOperations] argument.
     *
     * This method is only available if the agent advertises the `session.resume` capability.
     *
     * Nonempty `configOptions` have the same local preconditions as [newSession].
     *
     * @param sessionId the id of the session to resume
     * @param sessionParameters parameters for resuming the session
     * @param operations the operations of the session, which must also implement the interfaces of the extra
     * capabilities the client declares, like file system or terminal support
     * @return a [ClientSession] instance for the resumed session
     * @throws IllegalStateException before the request, if [sessionId] is open or being opened in this client. To
     *   resume an open session again, close or forget it first, see [ClientSession.close] and [ClientSession.forget].
     */
    @UnstableApi
    public suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters, operations: ClientSessionOperations): ClientSession {
        val knownId = KnownSessionId(sessionId, replayRequested = false)
        return openSession(sessionParameters, knownId, sessionIdOf = { sessionId }, earlyOperations = operations) { onResponse ->
            protocol.sendRequest(AcpMethod.AgentMethods.V1.SessionResume, resumeSessionRequest(sessionId, sessionParameters), onResponse)
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Starts a new NES (Next Edit Suggestions) session.
     *
     * NES sessions are independent from chat sessions and have their own lifecycle.
     *
     * @param workspaceUri optional workspace URI
     * @param workspaceFolders optional list of workspace folders
     * @param repository optional repository information
     * @param _meta optional metadata
     * @return a [ClientNesSession] instance for the new NES session
     */
    @UnstableApi
    public suspend fun startNesSession(
        workspaceUri: String? = null,
        workspaceFolders: List<WorkspaceFolder>? = null,
        repository: NesRepository? = null,
        _meta: JsonElement? = null
    ): ClientNesSession {
        val response = AcpMethod.AgentMethods.V1.NesStart(protocol, StartNesRequest(workspaceUri, workspaceFolders, repository, _meta))
        val session = ClientNesSessionImpl(this, response.sessionId, protocol)
        _nesSessions.update { it.put(response.sessionId, session) }
        return session
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Returns an existing NES session by its session ID.
     *
     * @param sessionId the session ID of the NES session
     * @return a [ClientNesSession] instance
     * @throws IllegalStateException if the session is not found
     */
    @UnstableApi
    public fun getNesSession(sessionId: SessionId): ClientNesSession {
        return _nesSessions.value[sessionId] ?: error("NES session $sessionId not found")
    }

    /**
     * Opens a root session: claims its holder, sends [request], and delivers the queued updates and the setup marker
     * to the operations. [request] must pass `onResponse` to the call's response hook, which queues the marker.
     *
     * With [knownId], for `session/load` and `session/resume`, the holder is claimed before the request, so another
     * opening of the id fails before it sends its own. Otherwise the hook claims the id that [sessionIdOf] reads from
     * the answer. Exactly one of [earlyOperations], [providedOperations] and [factory] is set: [earlyOperations],
     * which need [knownId], get the updates as they arrive; [providedOperations] and [factory] get them after the
     * answer, and the updates wait for them. A [providedOperations] object is given by the caller; [factory] creates
     * it after the answer.
     *
     * A failure, cancellation included, fails the claimed holder when the opening call ends.
     */
    private suspend fun <R : AcpCreatedSessionResponse> openSession(
        sessionParameters: SessionCreationParameters,
        knownId: KnownSessionId?,
        sessionIdOf: (R) -> SessionId,
        earlyOperations: ClientSessionOperations? = null,
        providedOperations: ClientSessionOperations? = null,
        factory: ClientOperationsFactory? = null,
        request: suspend (onResponse: (R) -> Unit) -> R,
    ): ClientSession {
        // Before the opening call, so a call that sends nothing never buffers updates for unknown ids.
        requireInitialConfigOptionsSupport(sessionParameters.configOptions)

        return sessions.withOpeningCall { call ->
            val claimedBeforeRequest = knownId?.let { sessions.claimBeforeRequest(call, it.sessionId, it.replayRequested, sessionParameters) }
            coroutineScope {
                val earlyDelivery = earlyOperations?.let { operations ->
                    val sessionHolder = checkNotNull(claimedBeforeRequest)
                    // Without `callApp`, the app's cancellation would end this child without failing the scope.
                    async { callApp("ClientSessionOperations.notify") { sessionHolder.deliverEarly(operations) } }
                }

                val sessionResponse = request { response ->
                    val sessionHolder = claimedBeforeRequest ?: sessions.claimOnAnswer(call, sessionIdOf(response), sessionParameters)
                    sessionHolder?.let { sessions.markSetUp(it, response) }
                }
                val sessionId = sessionIdOf(sessionResponse)
                // A normal return means the hook has run.
                val sessionHolder = sessions.claimedRootOrNull(call, sessionId) ?: error("Session $sessionId is already open or being opened")

                val operations = earlyOperations ?: providedOperations ?: callApp("createClientOperations") {
                    checkNotNull(factory).createClientOperations(sessionId, sessionResponse)
                }
                val session = createClientSession(sessionHolder, sessionId, sessionParameters, operations, sessionResponse)
                val setup = if (earlyDelivery != null) {
                    val setup = checkNotNull(earlyDelivery.await()) { "The queue of session $sessionId closed before its answer" }
                    sessionHolder.applyEarlyState(session)
                    setup
                } else {
                    sessionHolder.drainHistory(session)
                }
                sessionHolder.completeOpening(session, setup)
                session
            }
        }
    }

    private suspend fun requireInitialConfigOptionsSupport(configOptions: List<InitialSessionConfigOption>) {
        if (configOptions.isEmpty()) return

        if (!_agentInfo.isCompleted) {
            acpFail("Cannot send configOptions before initialization completes")
        }
        if (_agentInfo.await().capabilities.sessionCapabilities.options == null) {
            acpFail("Cannot send configOptions: the agent did not advertise sessionCapabilities.options")
        }
        if (configOptions.any { it.value is SessionConfigOptionValue.BoolValue }) {
            requireBooleanConfigOptionSupport()
        }
        val seen = HashSet<String>(configOptions.size)
        for (option in configOptions) {
            if (!seen.add(option.configId.value)) acpFail("Duplicate configId '${option.configId.value}' in configOptions")
        }
    }

    internal fun requireBooleanConfigOptionSupport() {
        if (!_clientInfo.isCompleted || clientInfo.capabilities.session?.configOptions?.boolean == null) {
            acpFail("Cannot send boolean configOptions: client did not advertise session.configOptions.boolean")
        }
    }

    private fun loadSessionRequest(sessionId: SessionId, sessionParameters: SessionCreationParameters): LoadSessionRequest =
        LoadSessionRequest(
            sessionId = sessionId,
            cwd = sessionParameters.cwd,
            mcpServers = sessionParameters.mcpServers,
            additionalDirectories = sessionParameters.additionalDirectories,
            configOptions = sessionParameters.configOptions,
            _meta = sessionParameters._meta,
        )

    private fun resumeSessionRequest(sessionId: SessionId, sessionParameters: SessionCreationParameters): ResumeSessionRequest =
        ResumeSessionRequest(
            sessionId = sessionId,
            cwd = sessionParameters.cwd,
            mcpServers = sessionParameters.mcpServers,
            additionalDirectories = sessionParameters.additionalDirectories,
            configOptions = sessionParameters.configOptions,
            _meta = sessionParameters._meta,
        )

    /**
     * Returns the open root session [sessionId].
     *
     * @throws IllegalStateException if the id has no session, its opening hasn't finished or has failed, or it is a
     *   subagent session
     */
    public fun getSession(sessionId: SessionId): ClientSession {
        return sessions.getRootSession(sessionId)
    }

    @OptIn(UnstableApi::class)
    private fun trackUrlElicitationIfAccepted(mode: ElicitationMode, response: CreateElicitationResponse, sessionId: SessionId) {
        if (mode is ElicitationMode.Url && response.action is ElicitationAction.Accept) {
            _elicitationToSession.put(mode.elicitationId, sessionId)
        }
    }

}

/**
 * The id that `session/load` or `session/resume` opens, known before the request.
 *
 * @property replayRequested whether the call asks for a replay of the history, which only `session/load` does
 */
private class KnownSessionId(val sessionId: SessionId, val replayRequested: Boolean)

private inline fun <reified TInterface> sessionMethodNotFound(method: AcpMethod): Nothing {
    jsonRpcMethodNotFound("Session object does not implement ${TInterface::class.simpleName} to handle method $method")
}
