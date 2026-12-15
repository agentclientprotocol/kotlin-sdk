package com.agentclientprotocol.client.v2

import com.agentclientprotocol.agent.v2.AgentInfo
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.QuotaStatusUpdateHandler
import com.agentclientprotocol.client.UnsupportedProtocolVersionException
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AuthMethodId
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.QuotaStatusRequest
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.model.QuotaStatusUpdateNotification
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.v2.AuthMethod
import com.agentclientprotocol.model.v2.CompleteElicitationNotification
import com.agentclientprotocol.model.v2.CreateElicitationRequest
import com.agentclientprotocol.model.v2.DeleteSessionRequest
import com.agentclientprotocol.model.v2.DeleteSessionResponse
import com.agentclientprotocol.model.v2.DisableProviderRequest
import com.agentclientprotocol.model.v2.DisableProviderResponse
import com.agentclientprotocol.model.v2.ForkSessionRequest
import com.agentclientprotocol.model.v2.InitialSessionConfigOption
import com.agentclientprotocol.model.v2.InitializeRequest
import com.agentclientprotocol.model.v2.ListProvidersRequest
import com.agentclientprotocol.model.v2.ListProvidersResponse
import com.agentclientprotocol.model.v2.ListSessionsRequest
import com.agentclientprotocol.model.v2.ListSessionsResponse
import com.agentclientprotocol.model.v2.LlmProtocol
import com.agentclientprotocol.model.v2.LoginAuthRequest
import com.agentclientprotocol.model.v2.LoginAuthResponse
import com.agentclientprotocol.model.v2.LogoutAuthRequest
import com.agentclientprotocol.model.v2.LogoutAuthResponse
import com.agentclientprotocol.model.v2.McpServer
import com.agentclientprotocol.model.v2.NewSessionRequest
import com.agentclientprotocol.model.v2.ProviderId
import com.agentclientprotocol.model.v2.ReplayFrom
import com.agentclientprotocol.model.v2.RequestPermissionRequest
import com.agentclientprotocol.model.v2.ResumeSessionRequest
import com.agentclientprotocol.model.v2.SessionConfigOption
import com.agentclientprotocol.model.v2.SessionOptionsRequest
import com.agentclientprotocol.model.v2.SessionOptionsResponse
import com.agentclientprotocol.model.v2.SetProviderRequest
import com.agentclientprotocol.model.v2.SetProviderResponse
import com.agentclientprotocol.model.v2.StatusAuthRequest
import com.agentclientprotocol.model.v2.StatusAuthResponse
import com.agentclientprotocol.model.v2.UpdateSessionNotification
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.acpFail
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.protocol.readProtocolVersionOrNull
import com.agentclientprotocol.protocol.setNotificationHandler
import com.agentclientprotocol.protocol.setRequestHandler
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

private val logger = KotlinLogging.logger {}

/**
 * **UNSTABLE**
 *
 * A client-side connection to an agent that speaks protocol version 2.
 *
 * Which version a client asks for is its own decision, so it is expressed by the class it puts on the
 * connection: this one sends the v2 handshake and serves the v2 client methods. Nothing is shared with
 * [com.agentclientprotocol.client.Client] but the [protocol] underneath — the two claim the same handler
 * names, so a client that wants to fall back to v1 constructs the v1 class after this one has failed.
 *
 * ```kotlin
 * val client = Client(protocol, elicitation = myElicitationHandler)
 * val agentInfo = client.initialize(clientInfo)
 * ```
 *
 * @property protocol the protocol instance whose handlers this client installs.
 * @property elicitation answers `elicitation/create`. Registered for the whole connection rather than per
 *   session, because a v2 elicitation carries its own scope, which may be a request outside any session.
 */
@UnstableApi
public class Client(
    public val protocol: Protocol,
    private val elicitation: ElicitationHandler? = null,
    private val quotaStatusUpdateHandler: QuotaStatusUpdateHandler?,
) {
    public constructor(
        protocol: Protocol,
        elicitation: ElicitationHandler? = null,
    ) : this(
        protocol = protocol,
        elicitation = elicitation,
        quotaStatusUpdateHandler = null,
    )
    private val quotaDeliveryLock = Mutex()
    /**
     * The client-side inbox for one session.
     *
     * [Client] writes incoming `session/update` notifications to [updates]. The same channel is later passed
     * to [ClientSession], which exposes its read side as [ClientSession.updates]. The inbox can therefore
     * start buffering updates before the corresponding [ClientSession] has been created.
     */
    private class Inbox {
        /**
         * The update channel owned and written to by [Client].
         *
         * It is unlimited so the protocol read loop never blocks while an opening call is waiting for its
         * response. This is particularly important for `session/resume`, whose replayed updates arrive before
         * the response by design.
         */
        val updates = Channel<ClientSession.UpdateWithMeta>(capacity = Channel.UNLIMITED)
    }

    /**
     * @property opening how many `session/new`, `session/resume` or `session/fork` calls are in flight, which
     *   is what tells an update for an unknown id apart from one for a session that is about to exist.
     * @property inboxes a buffer per session id, kept from the first update until the session is closed.
     * @property resuming a buffer per id with a `session/resume` in flight. It takes precedence over the open
     *   session's inbox, so the replay reaches the session the resume returns rather than the one it replaces.
     * @property sessions the sessions of this connection, once their opening call has answered.
     */
    private class Sessions(
        val opening: Int = 0,
        val inboxes: PersistentMap<SessionId, Inbox> = persistentMapOf(),
        val resuming: PersistentMap<SessionId, Inbox> = persistentMapOf(),
        val sessions: PersistentMap<SessionId, ClientSession> = persistentMapOf(),
    ) {
        fun copy(
            opening: Int = this.opening,
            inboxes: PersistentMap<SessionId, Inbox> = this.inboxes,
            resuming: PersistentMap<SessionId, Inbox> = this.resuming,
            sessions: PersistentMap<SessionId, ClientSession> = this.sessions,
        ) = Sessions(opening, inboxes, resuming, sessions)
    }

    private val _sessions = atomic(Sessions())
    private val _clientInfo = CompletableDeferred<ClientInfo>()
    private val _agentInfo = CompletableDeferred<AgentInfo>()

    /**
     * What this client reported in `initialize`.
     *
     * Completes when initialization succeeds.
     */
    public val clientInfo: Deferred<ClientInfo>
        get() = _clientInfo

    /**
     * What the agent answered with in `initialize`.
     *
     * Completes when initialization succeeds.
     */
    public val agentInfo: Deferred<AgentInfo>
        get() = _agentInfo

    init {
        setHandlers()
    }

    /**
     * Sends the v2 handshake.
     *
     * @throws UnsupportedProtocolVersionException if the agent answers with a different version. The
     *   connection is **not** closed; [com.agentclientprotocol.client.ClientNegotiator] can select the
     *   matching client directly from the raw response without repeating the handshake.
     */
    public suspend fun initialize(clientInfo: ClientInfo, _meta: JsonElement? = null): AgentInfo {
        protocol.negotiatedProtocolVersion?.let { version ->
            acpFail("Connection is already initialized with protocol version $version")
        }
        val method = AcpMethod.AgentMethods.V2.Initialize
        val rawResponse = protocol.sendRequestRaw(
            method.methodName,
            ACPJson.encodeToJsonElement(
                method.requestSerializer,
                InitializeRequest(clientInfo.protocolVersion, clientInfo.implementation, clientInfo.capabilities, _meta)
            ),
        )
        return completeInitialize(clientInfo, rawResponse)
    }

    /** Completes initialization from an `initialize` response already received by `ClientNegotiator`. */
    internal fun completeInitialize(clientInfo: ClientInfo, rawResponse: JsonElement): AgentInfo {
        val method = AcpMethod.AgentMethods.V2.Initialize
        // The version is read before the payload is decoded, because an agent that speaks another version
        // answers in that version's shape: v1's response carries `agentInfo` where v2 requires `info`, so
        // decoding first would report a missing field instead of the version mismatch it really is.
        val offeredVersion = readProtocolVersionOrNull(rawResponse)
            ?: acpFail("The agent's initialize response is missing the required `protocolVersion` field")
        if (offeredVersion != PROTOCOL_VERSION_V2) {
            throw UnsupportedProtocolVersionException(
                requestedVersion = clientInfo.protocolVersion,
                offeredVersion = offeredVersion,
                supportedVersions = setOf(PROTOCOL_VERSION_V2),
            )
        }
        val response = ACPJson.decodeFromJsonElement(method.responseSerializer, rawResponse)
        val negotiated = protocol.recordNegotiatedProtocolVersion(response.protocolVersion)
        if (negotiated != response.protocolVersion) {
            acpFail("Connection is already initialized with protocol version $negotiated")
        }
        _clientInfo.complete(clientInfo)
        val agentInfo = AgentInfo(response.info, response.capabilities, response.authMethods, response._meta)
        _agentInfo.complete(agentInfo)
        return agentInfo
    }

    private fun setHandlers() {
        protocol.setNotificationHandler(AcpMethod.ClientMethods.V2.SessionUpdate) { params: UpdateSessionNotification ->
            val inbox = inboxFor(params.sessionId)
            if (inbox == null) {
                logger.warn { "Received a v2 session/update for unknown session ${params.sessionId}" }
                return@setNotificationHandler
            }
            inbox.updates.send(ClientSession.UpdateWithMeta(params.update, params._meta))
        }

        protocol.setRequestHandler(AcpMethod.ClientMethods.V2.SessionRequestPermission) { params: RequestPermissionRequest ->
            // Not buffered the way updates are, and deliberately: answering takes the session's operations,
            // and a turn cannot have started before the client knew the id, so this is the agent's mistake.
            val session = _sessions.value.sessions[params.sessionId]
                ?: acpFail("Received session/request_permission for unknown session ${params.sessionId}")
            return@setRequestHandler session.handlePermissionRequest(params)
        }

        protocol.setRequestHandler(AcpMethod.ClientMethods.V2.ElicitationCreate) { params: CreateElicitationRequest ->
            val handler = elicitation
                ?: acpFail(
                    "This client has no elicitation handler, so it cannot answer elicitation/create. " +
                        "Pass one to the Client constructor to handle elicitations"
                )
            return@setRequestHandler handler.createElicitation(params)
        }

        protocol.setNotificationHandler(AcpMethod.ClientMethods.V2.ElicitationComplete) { params: CompleteElicitationNotification ->
            val handler = elicitation
            if (handler == null) {
                logger.debug { "Ignoring elicitation/complete for ${params.elicitationId}: no handler" }
                return@setNotificationHandler
            }
            handler.elicitationCompleted(params.elicitationId, params._meta)
        }

        protocol.setNotificationHandler(AcpMethod.ClientMethods.V2.QuotaStatusUpdate) { params: QuotaStatusUpdateNotification ->
            val handler = quotaStatusUpdateHandler ?: return@setNotificationHandler
            quotaDeliveryLock.withLock { handler.onQuotaStatusUpdate(params) }
        }
    }

    /**
     * Queries the config options and advisory commands a session would start with, without creating
     * or resuming a session.
     *
     * Requires a completed [initialize] call and `capabilities.session.options`.
     */
    @UnstableApi
    public suspend fun sessionOptions(
        cwd: String,
        additionalDirectories: List<String> = emptyList(),
        sessionId: SessionId? = null,
        _meta: JsonElement? = null,
    ): SessionOptionsResponse {
        val method = AcpMethod.AgentMethods.V2.SessionOptions
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        if (_agentInfo.await().capabilities.session?.options == null) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise session.options")
        }
        return method(protocol, SessionOptionsRequest(cwd, additionalDirectories, sessionId, _meta))
    }

    /**
     * Creates a session.
     *
     * Updates the agent sends before this call returns are kept and delivered through the returned session's
     * [ClientSession.updates], so the beginning of a session is not lost to the round trip.
     *
     * Nonempty [additionalDirectories] require the agent's `session.additionalDirectories` capability.
     * Nonempty [configOptions] require completed initialization, the agent's `session.options` capability,
     * and unique `configId`s. Violations throw `AcpExpectedError` locally before sending.
     */
    public suspend fun newSession(
        cwd: String,
        mcpServers: List<McpServer> = emptyList(),
        additionalDirectories: List<String> = emptyList(),
        operations: ClientSessionOperations? = null,
        configOptions: List<InitialSessionConfigOption> = emptyList(),
        _meta: JsonElement? = null,
    ): ClientSession {
        requireAdditionalDirectoriesSupport(additionalDirectories)
        requireInitialConfigOptionsSupport(configOptions)
        return whileOpeningSession {
            val response = AcpMethod.AgentMethods.V2.SessionNew(
                protocol,
                NewSessionRequest(
                    cwd = cwd,
                    mcpServers = mcpServers,
                    additionalDirectories = additionalDirectories,
                    configOptions = configOptions,
                    _meta = _meta,
                ),
            )
            register(response.sessionId, response.configOptions, operations)
        }
    }

    /** The session with [sessionId], or `null` if this connection has no such session. */
    public fun getSession(sessionId: SessionId): ClientSession? = _sessions.value.sessions[sessionId]

    /**
     * Resumes an existing session with `session/resume`, v2's replacement for `session/load`.
     *
     * History replayed for [replayFrom] arrives as `session/update` while this call is still in flight, and
     * is kept for the returned session's [ClientSession.updates] rather than dropped — also when [sessionId]
     * is already open here, in which case the returned session replaces the open one. If the resume fails, the
     * open session keeps receiving its updates, including any that arrived while the call was in flight.
     *
     * Nonempty [additionalDirectories] require the agent's `session.additionalDirectories` capability.
     * Nonempty [configOptions] require completed initialization, the agent's `session.options` capability,
     * and unique `configId`s. Violations throw `AcpExpectedError` locally before sending.
     */
    public suspend fun resumeSession(
        sessionId: SessionId,
        cwd: String,
        mcpServers: List<McpServer> = emptyList(),
        additionalDirectories: List<String> = emptyList(),
        replayFrom: ReplayFrom? = null,
        operations: ClientSessionOperations? = null,
        configOptions: List<InitialSessionConfigOption> = emptyList(),
        _meta: JsonElement? = null,
    ): ClientSession {
        requireAdditionalDirectoriesSupport(additionalDirectories)
        requireInitialConfigOptionsSupport(configOptions)
        return whileOpeningSession {
            val reserved = reserveInbox(sessionId)
            try {
                val response = AcpMethod.AgentMethods.V2.SessionResume(
                    protocol,
                    ResumeSessionRequest(
                        sessionId = sessionId,
                        cwd = cwd,
                        additionalDirectories = additionalDirectories,
                        mcpServers = mcpServers,
                        replayFrom = replayFrom,
                        configOptions = configOptions,
                        _meta = _meta,
                    ),
                )
                register(sessionId, response.configOptions, operations)
            } finally {
                releaseInbox(sessionId, reserved)
            }
        }
    }

    /**
     * Forks a session with `session/fork`, starting a new one from an existing session's history.
     *
     * The returned session has the **new** id the agent minted, not [sessionId].
     *
     * Nonempty [additionalDirectories] require the agent's `session.additionalDirectories` capability.
     * Nonempty [configOptions] require completed initialization, the agent's `session.options` capability,
     * and unique `configId`s. Violations throw `AcpExpectedError` locally before sending.
     */
    public suspend fun forkSession(
        sessionId: SessionId,
        cwd: String,
        mcpServers: List<McpServer> = emptyList(),
        additionalDirectories: List<String> = emptyList(),
        operations: ClientSessionOperations? = null,
        configOptions: List<InitialSessionConfigOption> = emptyList(),
        _meta: JsonElement? = null,
    ): ClientSession {
        requireAdditionalDirectoriesSupport(additionalDirectories)
        requireInitialConfigOptionsSupport(configOptions)
        return whileOpeningSession {
            val response = AcpMethod.AgentMethods.V2.SessionFork(
                protocol,
                ForkSessionRequest(
                    sessionId = sessionId,
                    cwd = cwd,
                    additionalDirectories = additionalDirectories,
                    mcpServers = mcpServers,
                    configOptions = configOptions,
                    _meta = _meta,
                ),
            )
            register(response.sessionId, response.configOptions, operations)
        }
    }

    /**
     * Fails locally, before any request is sent, when [directories] is nonempty and the agent did not
     * advertise `session.additionalDirectories`; the schema forbids sending the field otherwise.
     */
    private suspend fun requireAdditionalDirectoriesSupport(directories: List<String>) {
        if (directories.isEmpty()) return

        // _agentInfo only completes on successful initialization, so awaiting it earlier could hang forever.
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot send additionalDirectories before initialization completes")
        }
        if (_agentInfo.await().capabilities.session?.additionalDirectories == null) {
            acpFail("Cannot send additionalDirectories: the agent did not advertise session.additionalDirectories")
        }
    }

    private suspend fun requireInitialConfigOptionsSupport(configOptions: List<InitialSessionConfigOption>) {
        if (configOptions.isEmpty()) return

        if (!_agentInfo.isCompleted) {
            acpFail("Cannot send configOptions before initialization completes")
        }
        if (_agentInfo.await().capabilities.session?.options == null) {
            acpFail("Cannot send configOptions: the agent did not advertise session.options")
        }
        val seen = HashSet<String>(configOptions.size)
        for (option in configOptions) {
            if (!seen.add(option.configId.value)) acpFail("Duplicate configId '${option.configId.value}' in configOptions")
        }
    }

    /** Lists configurable providers with `providers/list`. */
    public suspend fun listProviders(_meta: JsonElement? = null): ListProvidersResponse =
        AcpMethod.AgentMethods.V2.ProvidersList(protocol, ListProvidersRequest(_meta))

    /**
     * Replaces one provider's configuration with `providers/set`.
     *
     * [headers] is the full map for that provider, not a patch.
     */
    public suspend fun setProvider(
        providerId: ProviderId,
        apiType: LlmProtocol,
        baseUrl: String,
        headers: Map<String, String> = emptyMap(),
        _meta: JsonElement? = null,
    ): SetProviderResponse = AcpMethod.AgentMethods.V2.ProvidersSet(
        protocol,
        SetProviderRequest(providerId, apiType, baseUrl, headers, _meta)
    )

    /**
     * Disables a provider with `providers/disable`.
     *
     * Not to be called for a provider that `providers/list` reported as `required`.
     */
    public suspend fun disableProvider(
        providerId: ProviderId,
        _meta: JsonElement? = null,
    ): DisableProviderResponse =
        AcpMethod.AgentMethods.V2.ProvidersDisable(protocol, DisableProviderRequest(providerId, _meta))

    /**
     * Authenticates with `auth/login`.
     *
     * Call this only after [initialize] succeeds. Calls made before or during initialization fail locally
     * without waiting or sending a request.
     *
     * [methodId] must be one the agent advertised in [AgentInfo.authMethods]; anything else fails locally
     * without sending a request. That covers every call when the list is empty, since an agent that
     * advertised nothing is not obliged to implement authentication at all.
     */
    public suspend fun login(methodId: AuthMethodId, _meta: JsonElement? = null): LoginAuthResponse {
        val method = AcpMethod.AgentMethods.V2.AuthLogin
        val authMethods = requireAuthenticationSupport(method)
        if (authMethods.none { it.methodId == methodId }) {
            acpFail(
                "Cannot call ${method.methodName.name} with methodId '${methodId.value}': the agent " +
                        "advertised only ${authMethods.joinToString { "'${it.methodId.value}'" }}"
            )
        }
        return method(protocol, LoginAuthRequest(methodId, _meta))
    }

    /**
     * Logs out with `auth/logout`.
     *
     * The same initialization and [AgentInfo.authMethods] requirements as [login] apply.
     */
    public suspend fun logout(_meta: JsonElement? = null): LogoutAuthResponse {
        val method = AcpMethod.AgentMethods.V2.AuthLogout
        requireAuthenticationSupport(method)
        return method(protocol, LogoutAuthRequest(_meta))
    }

    /**
     * Queries whether credentials are configured, not whether they are valid.
     *
     * Requires a completed [initialize] call and `capabilities.auth.status == true`.
     * This query is independent of [AgentInfo.authMethods] and needs no session.
     * Unadvertised calls fail locally without sending a request.
     */
    @UnstableApi
    public suspend fun authStatus(_meta: JsonElement? = null): StatusAuthResponse {
        val method = AcpMethod.AgentMethods.V2.AuthStatus
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        if (_agentInfo.await().capabilities.auth?.status != true) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise auth.status")
        }
        return method(protocol, StatusAuthRequest(_meta))
    }

    /**
     * **UNSTABLE**
     *
     * Queries the agent's current quota snapshot across all pools and meters.
     *
     * Requires a completed [initialize] call and `capabilities.quota != null`.
     * Unadvertised calls fail locally without sending a request. No session is required.
     */
    @UnstableApi
    public suspend fun quotaStatus(_meta: JsonElement? = null): QuotaStatusResponse {
        val method = AcpMethod.AgentMethods.V2.QuotaStatus
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        if (_agentInfo.await().capabilities.quota == null) {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise quota")
        }
        return method(protocol, QuotaStatusRequest(_meta))
    }

    /** Fails unless [initialize] finished and the agent advertised authentication; returns what it advertised. */
    private suspend fun requireAuthenticationSupport(method: AcpMethod): List<AuthMethod> {
        // _agentInfo only completes on successful initialization. Awaiting it before completion could
        // hang forever if initialization was never started or failed.
        if (!_agentInfo.isCompleted) {
            acpFail("Cannot call ${method.methodName.name} before initialization completes")
        }
        return _agentInfo.await().authMethods.ifEmpty {
            acpFail("Cannot call ${method.methodName.name}: the agent did not advertise any authMethods")
        }
    }

    /**
     * Lists sessions with `session/list`, one page at a time.
     *
     * Pass [ListSessionsResponse.nextCursor] back as [cursor] for the next page; a `null` cursor in the
     * response means this was the last one.
     */
    public suspend fun listSessions(
        cwd: String? = null,
        cursor: String? = null,
        _meta: JsonElement? = null,
    ): ListSessionsResponse =
        AcpMethod.AgentMethods.V2.SessionList(protocol, ListSessionsRequest(cwd, cursor, _meta))

    /**
     * Deletes a session with `session/delete`, dropping it from what [listSessions] reports.
     *
     * Takes an id rather than a session object because a session can be deleted without ever being open on
     * this connection. If it is open here, it is forgotten locally and a later [ClientSession.close] of it
     * returns an empty response without sending anything.
     *
     * An agent that answers `-32002` (resource not found) has no such session, which ACP asks the client to treat
     * as a successful delete
     * ([session/delete](https://agentclientprotocol.com/protocol/v2/session-delete#semantics)): the local
     * session is forgotten and this function returns an empty [DeleteSessionResponse]. Any other error is thrown
     * and nothing is forgotten.
     */
    public suspend fun deleteSession(sessionId: SessionId, _meta: JsonElement? = null): DeleteSessionResponse {
        val response = try {
            AcpMethod.AgentMethods.V2.SessionDelete(protocol, DeleteSessionRequest(sessionId, _meta))
        } catch (e: JsonRpcException) {
            if (e.code != JsonRpcErrorCode.RESOURCE_NOT_FOUND.code) throw e
            DeleteSessionResponse()
        }
        removeSession(sessionId)
        return response
    }

    /**
     * Builds the session for [sessionId] over the updates already buffered for it, and registers it.
     *
     * Two steps rather than one: the inbox is claimed first so that whatever arrives between the two is
     * still written to the buffer this session reads.
     */
    private fun register(
        sessionId: SessionId,
        configOptions: List<SessionConfigOption>,
        operations: ClientSessionOperations?,
    ): ClientSession {
        val inbox = claimInbox(sessionId)
        val session = ClientSession(
            sessionId = sessionId,
            configOptions = configOptions,
            protocol = protocol,
            operations = operations,
            updatesFlow = inbox.updates.consumeAsFlow(),
            onClosed = { removeSession(sessionId) },
        )
        _sessions.update { it.copy(sessions = it.sessions.put(sessionId, session)) }
        return session
    }

    /**
     * The buffer to put an update in: an open session's, or a new one while a session is being opened and
     * this may be the id it is about to get. `null` for anything else, and the update is dropped.
     */
    private fun inboxFor(sessionId: SessionId): Inbox? {
        // Fast path for the common case of a session that has been open for a while.
        _sessions.value.let { it.resuming[sessionId] ?: it.inboxes[sessionId] }?.let { return it }
        var inbox: Inbox? = null

        // Every branch looks the inbox up in `current` rather than trusting the read above: a concurrent
        // newSession can register one, or stop the opening window, in between.
        _sessions.update { current ->
            val existing = current.resuming[sessionId] ?: current.inboxes[sessionId]
            when {
                existing != null -> {
                    inbox = existing
                    current
                }
                current.opening > 0 -> {
                    val opened = Inbox()
                    inbox = opened
                    current.copy(inboxes = current.inboxes.put(sessionId, opened))
                }
                else -> {
                    inbox = null
                    current
                }
            }
        }
        return inbox
    }

    /**
     * The inbox for a session about to be registered: the one its resume reserved, the one already filled for
     * it during the opening window, or a fresh one if nothing arrived that early.
     *
     * A session registered a second time — two `session/resume` calls for one id, or an agent answering with
     * an id it has already handed out — never reads the previous session's buffer, which is closed. Otherwise
     * the two would compete over one channel, each swallowing some of the updates.
     */
    private fun claimInbox(sessionId: SessionId): Inbox {
        var claimed: Inbox? = null
        var replaced: Inbox? = null
        _sessions.update { current ->
            val buffered = current.inboxes[sessionId]
            val reserved = current.resuming[sessionId]
            replaced = if (sessionId in current.sessions || reserved != null) buffered else null
            when {
                reserved != null -> {
                    claimed = reserved
                    current.copy(
                        inboxes = current.inboxes.put(sessionId, reserved),
                        resuming = current.resuming.remove(sessionId),
                    )
                }
                buffered != null && replaced == null -> {
                    claimed = buffered
                    current
                }
                else -> {
                    val fresh = Inbox()
                    claimed = fresh
                    current.copy(inboxes = current.inboxes.put(sessionId, fresh))
                }
            }
        }
        replaced?.updates?.close()
        return claimed!!
    }

    /**
     * Sets aside a buffer for the updates of a `session/resume` for [sessionId] before the request goes out.
     *
     * Needed because the id may already be open on this connection: without it the replay would go to the
     * session being replaced, and be closed along with its buffer when the resumed one registers.
     * Concurrent resumes of one id share the reservation; the first to register claims it.
     */
    private fun reserveInbox(sessionId: SessionId): Inbox {
        var reserved: Inbox? = null
        _sessions.update { current ->
            val existing = current.resuming[sessionId]
            reserved = existing ?: Inbox()
            if (existing != null) current else current.copy(resuming = current.resuming.put(sessionId, reserved!!))
        }
        return reserved!!
    }

    /**
     * Drops a reservation that [register] did not claim because the resume failed, handing whatever it
     * buffered to the session that stays open under [sessionId], if there is one.
     */
    private fun releaseInbox(sessionId: SessionId, reserved: Inbox) {
        var released = false
        var stillOpen: Inbox? = null
        _sessions.update { current ->
            released = current.resuming[sessionId] === reserved
            if (!released) return@update current
            stillOpen = current.inboxes[sessionId]?.takeIf { sessionId in current.sessions }
            current.copy(resuming = current.resuming.remove(sessionId))
        }
        if (!released) return

        reserved.updates.close()
        val target = stillOpen
        for (update in generateSequence { reserved.updates.tryReceive().getOrNull() }) {
            if (target == null || target.updates.trySend(update).isFailure) {
                logger.warn { "Dropping v2 session/update notifications buffered by a failed resume of $sessionId" }
                return
            }
        }
    }

    /**
     * Runs a call that opens a session, and marks it as in flight for as long as it lasts.
     *
     * That mark is what lets [inboxFor] keep an update for an id this client has never seen: it can only be
     * the session this call is about to return. When the last such call is done, buffers that no session
     * claimed are dropped — a failed `session/new` would leak one otherwise, and a peer sending updates for
     * ids that never materialise would grow the map without bound.
     */
    private suspend fun whileOpeningSession(open: suspend () -> ClientSession): ClientSession {
        _sessions.update { it.copy(opening = it.opening + 1) }
        try {
            return open()
        } finally {
            var unclaimed: List<SessionId> = emptyList()
            _sessions.update { current ->
                unclaimed = emptyList()
                if (current.opening == 0) {
                    logger.error { "Assertion failed: no session is being opened, so the count cannot be decremented" }
                    return@update current
                }
                val opening = current.opening - 1
                if (opening > 0) return@update current.copy(opening = opening)
                unclaimed = current.inboxes.keys.filter { it !in current.sessions }
                current.copy(
                    opening = opening,
                    inboxes = unclaimed.fold(current.inboxes) { inboxes, id -> inboxes.remove(id) },
                )
            }
            for (id in unclaimed) {
                logger.warn { "Dropping buffered v2 session/update notifications for unknown session $id" }
            }
        }
    }

    /**
     * Forgets a session locally; the wire call is [ClientSession.close] or [deleteSession].
     *
     * Closing the inbox ends the session's [ClientSession.updates] flow, so a collector finishes instead of
     * waiting for updates that can no longer come. The removed session object is marked ended, so its own
     * `close` sends nothing afterwards.
     */
    private fun removeSession(sessionId: SessionId) {
        var inbox: Inbox? = null
        var removed: ClientSession? = null
        _sessions.update { current ->
            inbox = current.inboxes[sessionId]
            removed = current.sessions[sessionId]
            current.copy(inboxes = current.inboxes.remove(sessionId), sessions = current.sessions.remove(sessionId))
        }
        removed?.markEnded()
        inbox?.updates?.close()
    }
}
