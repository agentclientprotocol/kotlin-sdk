package com.agentclientprotocol.agent.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.v2.ClientInfo
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AcpNotification
import com.agentclientprotocol.model.AcpRequest
import com.agentclientprotocol.model.AcpResponse
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.v2.CancelSessionNotification
import com.agentclientprotocol.model.v2.CloseSessionRequest
import com.agentclientprotocol.model.v2.ContentBlock
import com.agentclientprotocol.model.v2.DeleteSessionRequest
import com.agentclientprotocol.model.v2.DisableProviderRequest
import com.agentclientprotocol.model.v2.ForkSessionRequest
import com.agentclientprotocol.model.v2.ForkSessionResponse
import com.agentclientprotocol.model.v2.InitialSessionConfigOption
import com.agentclientprotocol.model.v2.InitializeResponse
import com.agentclientprotocol.model.v2.ListProvidersRequest
import com.agentclientprotocol.model.v2.ListSessionsRequest
import com.agentclientprotocol.model.v2.LoginAuthRequest
import com.agentclientprotocol.model.v2.LogoutAuthRequest
import com.agentclientprotocol.model.v2.NewSessionRequest
import com.agentclientprotocol.model.v2.NewSessionResponse
import com.agentclientprotocol.model.v2.PromptRequest
import com.agentclientprotocol.model.v2.PromptResponse
import com.agentclientprotocol.model.v2.ResumeSessionRequest
import com.agentclientprotocol.model.v2.ResumeSessionResponse
import com.agentclientprotocol.model.v2.SessionConfigOption
import com.agentclientprotocol.model.v2.SessionConfigOptionValue
import com.agentclientprotocol.model.v2.SessionOptionsRequest
import com.agentclientprotocol.model.v2.SessionUpdate
import com.agentclientprotocol.model.v2.StateUpdate
import com.agentclientprotocol.model.v2.StopReason
import com.agentclientprotocol.model.v2.SetProviderRequest
import com.agentclientprotocol.model.v2.SetSessionConfigOptionRequest
import com.agentclientprotocol.model.v2.SetSessionConfigOptionResponse
import com.agentclientprotocol.model.v2.StatusAuthRequest
import com.agentclientprotocol.model.v2.UpdateSessionNotification
import com.agentclientprotocol.protocol.AcpRequestCancelledException
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.RequestOutcome
import com.agentclientprotocol.protocol.acpFail
import com.agentclientprotocol.protocol.decodeParams
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.protocol.jsonRpcInvalidParams
import com.agentclientprotocol.protocol.readProtocolVersionOrNull
import com.agentclientprotocol.protocol.setNotificationHandler
import com.agentclientprotocol.protocol.setRequestHandler
import com.agentclientprotocol.protocol.setRequestOutcomeHandler
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private val logger = KotlinLogging.logger {}

/*
 * The schema's `ProtocolVersion` is a uint16. A value outside it is malformed, not merely unsupported.
 */
private val PROTOCOL_VERSION_RANGE = 0..65535

/**
 * **UNSTABLE**
 *
 * An agent that speaks protocol version 2.
 *
 * A connection speaks one version, and which one is decided by the class that was put on it: this one
 * serves the v2 method inventory and refuses an `initialize` for a version below 2. Nothing is shared with
 * [com.agentclientprotocol.agent.Agent] but the [protocol] underneath — the two never run on the same
 * connection, because both claim the same handler names.
 *
 * ```kotlin
 * val agent = Agent(protocol, myV2Support)
 * ```
 *
 * @property protocol the protocol instance whose handlers this agent installs.
 * @property agentSupport the implementation this agent serves requests from.
 */
@UnstableApi
public class Agent(
    public val protocol: Protocol,
    private val agentSupport: AgentSupport,
) {
    /**
     * One v2 session and the turn currently running in it.
     *
     * A v2 turn is a stream of updates, and its prompt response is only a receipt for the inserted user
     * message. So this forwards updates, answers at the first user message, and stays cancellable —
     * there is no stop reason to carry back, unlike v1's session wrapper.
     */
    private class SessionWrapper(private val session: AgentSession) {
        private val _activePrompt = atomic(false)
        private val _turn = atomic<Job?>(null)

        suspend fun acceptPrompt(
            protocol: Protocol,
            content: List<ContentBlock>,
            _meta: JsonElement?,
        ): RequestOutcome<PromptResponse> {
            if (!_activePrompt.compareAndSet(expect = false, update = true)) {
                acpFail("There is already active prompt execution")
            }

            val insertedMessageId = CompletableDeferred<MessageId>()
            /*
             * The turn runs beside the handler rather than in afterResponse: the receipt needs the inserted
             * messageId, and a batched reply waits for its siblings, which must not stall the flow. Its
             * updates go straight to the protocol, sharing one ordered path with ClientOperations. A child
             * job would delay the reply until the turn ends, so RequestOutcome owns the turn instead.
             */
            val turnScope = CoroutineScope(currentCoroutineContext().minusKey(Job))
            /*
             * The slot is freed once per turn: as its terminal idle update goes out, since a client may send its
             * next prompt the moment it reads that update, or else when the turn's job ends. Freed only once, a
             * turn ending after its idle can never free the slot of the turn that followed it.
             */
            val freed = atomic(false)
            val freeSlot = { if (freed.compareAndSet(expect = false, update = true)) _activePrompt.value = false }
            val turn = turnScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runTurn(protocol, content, _meta, insertedMessageId, freeSlot)
            }
            _turn.value = turn
            turn.invokeOnCompletion { freeSlot() }

            try {
                return RequestOutcome(
                    response = PromptResponse(insertedMessageId.await()),
                    afterResponse = {
                        try {
                            turn.join()
                        } catch (e: CancellationException) {
                            turn.cancel(e)
                            throw e
                        }
                    },
                    // Stops a turn whose receipt never reached the transport.
                    onCompletion = { turn.cancel() },
                )
            } catch (t: Throwable) {
                turn.cancel()
                throw t
            }
        }

        private suspend fun runTurn(
            protocol: Protocol,
            content: List<ContentBlock>,
            _meta: JsonElement?,
            insertedMessageId: CompletableDeferred<MessageId>,
            freeSlot: () -> Unit,
        ) {
            /*
            A turn ends at its idle update, so track whether one has gone out: the branches below owe the
            client a terminal update only if the implementation did not already report one, and sending a
            second one after a turn has ended would be just as wrong as sending none.
             */
            var terminalIdleSent = false

            fun sendSessionUpdate(update: SessionUpdate, meta: JsonElement? = null) {
                // The turn is over at its idle update, so the next prompt is free to start once the client reads it.
                if (update is SessionUpdate.StateUpdate && update.state is StateUpdate.Idle) freeSlot()
                AcpMethod.ClientMethods.V2.SessionUpdate(
                    protocol,
                    UpdateSessionNotification(session.sessionId, update, meta)
                )
                if (update is SessionUpdate.StateUpdate && update.state is StateUpdate.Idle) {
                    terminalIdleSent = true
                }
            }

            /**
             * Closes a turn the implementation left open, unless it already reported one itself.
             *
             * `runCatching` because the turn is over either way: the failure that got us here is what
             * matters, so a send that fails must not replace it or skip releasing the turn. A dead protocol
             * fails here on [Protocol]'s own liveness check, which is what keeps a shutdown silent.
             */
            fun reportIdle(stopReason: StopReason?) {
                if (terminalIdleSent) return
                runCatching {
                    sendSessionUpdate(SessionUpdate.StateUpdate(StateUpdate.Idle(stopReason = stopReason)))
                }.onFailure { t ->
                    logger.debug(t) { "Could not report session ${session.sessionId} idle" }
                }
            }

            try {
                session.prompt(content, _meta).collect { event ->
                    val update = event.update
                    if (!insertedMessageId.isCompleted && update is SessionUpdate.StateUpdate &&
                        (update.state as? StateUpdate.Idle)?.stopReason == StopReason.Cancelled
                    ) {
                        throw CancellationException("Prompt cancelled before user message insertion")
                    }
                    sendSessionUpdate(update, event._meta)
                    update.insertedUserMessageId()?.let { insertedMessageId.complete(it) }
                }
                check(insertedMessageId.isCompleted) { "Prompt completed without inserting a user message" }
            } catch (t: Throwable) {
                // Only this turn completes the deferred, so failing it here means nothing was inserted yet:
                // the prompt request itself fails and no idle update is owed.
                if (insertedMessageId.completeExceptionally(t)) {
                    if (t is CancellationException) throw t
                    return
                }
                when (t) {
                    /*
                    The turn died because the client answered one of this turn's requests with `-32800`
                    rather than because the implementation finished reporting, so the idle update that
                    MUST end a turn is still owed to the client.
                     */
                    is AcpRequestCancelledException -> {
                        logger.debug(t) { "Reporting a cancelled turn for session ${session.sessionId}" }
                        reportIdle(StopReason.Cancelled)
                    }
                    /*
                    Local cancellation: `close()` or `cancelPendingIncomingRequest(s)` is deliberately
                    discarding the rest of this turn. On a live protocol the client keeps the inserted
                    message and loses everything after it, so the turn is still owed the idle update that
                    ends it — and `cancelled` is honest, because the turn really was cancelled, just locally
                    rather than on the client's asking.
                     */
                    /*
                    FIXME: this branch assumes every CancellationException is a local cancellation, but the
                     app's own flow can throw one too. Example: an uncaught `withTimeout` inside
                     `AgentSession.prompt()`, with no `session/cancel` from the client. The client then gets
                     `idle(cancelled)` for a turn nobody cancelled, and the real failure isn't reported. The
                     same happens before insertion: the `completeExceptionally` path above rethrows the CE, the
                     prompt handler's `insertedMessageId.await()` throws it, and `Protocol` answers `-32800
                     Cancelled` (`toJsonRpcError` in `protocol/Exceptions.kt`) to a prompt the client never
                     cancelled. #131 fixed only the SDK-made case: a peer's `-32800` response is now
                     `AcpRequestCancelledException`, handled above.

                     Suggested fix: classify a CE by two facts, whether the turn's job is still active and
                     whether a `session/cancel` arrived during this turn.
                     - Job cancelled (`close()`, `cancelPendingIncomingRequest(s)`, `turn.cancel()` from the
                       prompt handler's `afterResponse`/`onCompletion`): keep this branch as it is.
                     - Job active and a cancel was requested: still `idle(cancelled)`. The app aborted its
                       work in response to the client's cancel, and aborted calls often throw.
                     - Job active and no cancel was requested: treat it like the `else` branch below, an
                       error log and `idle(stopReason = null)`, and don't rethrow.
                     A job-state check alone is not enough, and it would regress the second case.
                     `cancel()` here only calls `session.cancel()` and never cancels the turn's job, so after
                     a real client cancel the job is still active. The turn needs a cancel-requested flag,
                     like the `requested` flag of v1's `PromptSession` in `agent/internal/RootSessionWrapper.kt`,
                     set by `cancel()` for the turn registered when the cancel arrives.

                     Apply the same split before insertion: answer `-32800` only after a cancel, otherwise
                     fail the receipt with a non-cancellation exception so it becomes `-32603`. Keep the SDK's
                     own `CancellationException("Prompt cancelled before user message insertion")` thrown in
                     `collect` above out of the "app CE" case: it runs in an active job too, so it needs its
                     own exception type or an explicit branch.

                     Cover it with lifecycle tests for each case above, using a client cancel as the control.
                     The v1 counterpart is the FIXME in `RootSessionWrapper.prompt` in `agent/internal/RootSessionWrapper.kt`.
                     */
                    is CancellationException -> {
                        logger.debug(t) { "Reporting a locally cancelled turn for session ${session.sessionId}" }
                        reportIdle(StopReason.Cancelled)
                        throw t
                    }
                    /*
                    The turn failed for a reason the SDK cannot characterise after insertion. Without a
                    terminal update the client waits forever on a turn that is already dead, so send one
                    here — with no stop reason, because none of the defined ones is honest about a failure.
                    Reporting the real reason stays the implementation's job.
                     */
                    else -> {
                        logger.error(t) {
                            "Turn for session ${session.sessionId} failed; reporting it idle with no stop reason"
                        }
                        reportIdle(stopReason = null)
                    }
                }
            }
        }

        /**
         * Tells the session to stop, and then gets out of the way.
         *
         * Deliberately *not* cancelling the running turn, unlike the v1 wrapper. v2 puts the report of a
         * cancelled turn in the implementation's hands: after aborting its work it MUST send an idle
         * `state_update` with the `cancelled` stop reason, and it MAY send further updates before that
         * one ([prompt lifecycle](https://agentclientprotocol.com/protocol/v2/prompt-lifecycle#cancellation)).
         * Killing the flow here would make both impossible.
         */
        suspend fun cancel() {
            session.cancel()
        }

        /**
         * Cancels the running turn as [cancel] does, and waits until it has ended.
         *
         * `session/close` must not answer before the cancelled turn's final updates and its idle update have
         * gone out ([session setup](https://agentclientprotocol.com/protocol/v2/session-setup#closing-active-sessions)).
         * Closing an idle session sends nothing.
         */
        suspend fun cancelAndJoinTurn() {
            val turn = _turn.value?.takeIf { it.isActive } ?: return
            cancel()
            turn.join()
        }

        suspend fun setConfigOption(
            configId: SessionConfigId,
            value: SessionConfigOptionValue,
            _meta: JsonElement?,
        ): List<SessionConfigOption> = session.setConfigOption(configId, value, _meta)
    }

    private val _clientInfo = CompletableDeferred<ClientInfo>()
    private val _initialized = atomic(false)
    private val _sessions = atomic(persistentMapOf<SessionId, SessionWrapper>())

    /**
     * What the connecting client reported in `initialize`.
     *
     * Completes when the client sends `initialize`.
     */
    public val clientInfo: Deferred<ClientInfo>
        get() = _clientInfo

    init {
        setHandlers()
    }

    /**
     * Serves `initialize`.
     *
     * [Version negotiation](https://agentclientprotocol.com/protocol/v2/initialization#version-negotiation)
     * selects the highest supported version at or below the requested one, so a request for version 2 or
     * higher is answered with version 2. A lower version is refused with `-32022` (Unsupported protocol
     * version), whose `data` names the requested and supported versions. A client that also speaks v1 can
     * retry on the same connection with a v1 agent installed on it. A missing, non-integer, or out-of-range
     * version is malformed and refused with `-32602` (Invalid params).
     *
     * Raw, because the version has to be read before the payload can be trusted: another version's request
     * shape, such as v1's without `info`, does not decode with v2 types.
     */
    private suspend fun initialize(rawParams: JsonElement?): JsonElement {
        val requested = readProtocolVersionOrNull(rawParams)
            ?.takeIf { it in PROTOCOL_VERSION_RANGE }
            ?: jsonRpcInvalidParams("initialize requires `protocolVersion` to be an integer in $PROTOCOL_VERSION_RANGE")
        if (requested < PROTOCOL_VERSION_V2) {
            throw JsonRpcException(
                code = JsonRpcErrorCode.UNSUPPORTED_PROTOCOL_VERSION.code,
                message = JsonRpcErrorCode.UNSUPPORTED_PROTOCOL_VERSION.message,
                data = buildJsonObject {
                    put("requested", requested)
                    putJsonArray("supported") { add(PROTOCOL_VERSION_V2) }
                },
            )
        }

        val method = AcpMethod.AgentMethods.V2.Initialize
        val params = decodeParams(method.requestSerializer, rawParams)
        val clientInfo = ClientInfo(params.protocolVersion, params.info, params.capabilities, params._meta)
        _clientInfo.complete(clientInfo)

        // A repeated initialize cannot move the connection: the version recorded first wins.
        val negotiated = protocol.recordNegotiatedProtocolVersion(PROTOCOL_VERSION_V2)
        if (negotiated != PROTOCOL_VERSION_V2) {
            acpFail("Connection is already initialized with protocol version $negotiated")
        }

        val agentInfo = agentSupport.initialize(clientInfo)
        val response = InitializeResponse(
            protocolVersion = negotiated,
            info = agentInfo.implementation,
            capabilities = agentInfo.capabilities,
            authMethods = agentInfo.authMethods,
            _meta = agentInfo._meta,
        )
        _initialized.value = true
        return ACPJson.encodeToJsonElement(method.responseSerializer, response)
    }

    /*
     * Every method but `initialize` waits for a successful handshake. A refused `initialize`, such as one
     * answered with -32022, leaves the connection uninitialized, and no session work may begin on it.
     */
    private fun requireInitialized(method: AcpMethod) {
        if (!_initialized.value) {
            throw JsonRpcException(
                JsonRpcErrorCode.INVALID_REQUEST.code,
                "Initialization must complete before ${method.methodName.name} can be used",
            )
        }
    }

    private fun <TRequest : AcpRequest, TResponse : AcpResponse> onRequest(
        method: AcpMethod.AcpRequestResponseMethod<TRequest, TResponse>,
        handler: suspend (TRequest) -> TResponse,
    ) {
        protocol.setRequestHandler(method) { params ->
            requireInitialized(method)
            handler(params)
        }
    }

    private fun <TRequest : AcpRequest, TResponse : AcpResponse> onOutcomeRequest(
        method: AcpMethod.AcpRequestResponseMethod<TRequest, TResponse>,
        handler: suspend (TRequest) -> RequestOutcome<TResponse>,
    ) {
        protocol.setRequestOutcomeHandler(method) { params ->
            requireInitialized(method)
            handler(params)
        }
    }

    private fun <TNotification : AcpNotification> onNotification(
        method: AcpMethod.AcpNotificationMethod<TNotification>,
        handler: suspend (TNotification) -> Unit,
    ) {
        protocol.setNotificationHandler(method) { params ->
            requireInitialized(method)
            handler(params)
        }
    }

    private fun setHandlers() {
        protocol.setRequestHandlerRaw(AcpMethod.AgentMethods.V2.Initialize) { request ->
            initialize(request.params)
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionNew) { params: NewSessionRequest ->
            // Bound to the session below, so an implementation cannot ask on behalf of another one.
            val clientOperations = RemoteClientOperations(protocol)
            val session = agentSupport.createSession(
                SessionCreationParameters(
                    cwd = params.cwd,
                    mcpServers = params.mcpServers,
                    additionalDirectories = params.additionalDirectories,
                    configOptions = params.configOptions,
                    _meta = params._meta,
                ),
                clientOperations,
            )
            clientOperations.bindTo(session.sessionId)
            register(session)
            return@onRequest NewSessionResponse(
                sessionId = session.sessionId,
                configOptions = session.configOptions,
                availableCommands = session.availableCommands,
            )
        }

        onOutcomeRequest(AcpMethod.AgentMethods.V2.SessionPrompt) { params: PromptRequest ->
            val wrapper = getSessionOrThrow(params.sessionId)
            wrapper.acceptPrompt(protocol, params.prompt, params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionResume) { params: ResumeSessionRequest ->
            // Bound up front, unlike `session/new`: replaying history is part of resuming, not something
            // that can wait until this call has answered.
            val clientOperations = RemoteClientOperations(protocol, params.sessionId)
            val session = agentSupport.resumeSession(
                params.sessionId,
                SessionCreationParameters(
                    cwd = params.cwd,
                    mcpServers = params.mcpServers,
                    additionalDirectories = params.additionalDirectories,
                    configOptions = params.configOptions,
                    _meta = params._meta,
                ),
                params.replayFrom,
                clientOperations,
            )
            clientOperations.bindTo(session.sessionId)
            register(session)
            return@onRequest ResumeSessionResponse(
                configOptions = session.configOptions,
                availableCommands = session.availableCommands,
            )
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionFork) { params: ForkSessionRequest ->
            val clientOperations = RemoteClientOperations(protocol)
            val session = agentSupport.forkSession(
                params.sessionId,
                SessionCreationParameters(
                    cwd = params.cwd,
                    mcpServers = params.mcpServers,
                    additionalDirectories = params.additionalDirectories,
                    configOptions = params.configOptions,
                    _meta = params._meta,
                ),
                clientOperations,
            )
            clientOperations.bindTo(session.sessionId)
            register(session)
            // The new session's id, not the one that was forked from.
            return@onRequest ForkSessionResponse(
                sessionId = session.sessionId,
                configOptions = session.configOptions,
                availableCommands = session.availableCommands,
            )
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionOptions) { params: SessionOptionsRequest ->
            return@onRequest agentSupport.sessionOptions(params)
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionSetConfigOption) { params: SetSessionConfigOptionRequest ->
            val wrapper = getSessionOrThrow(params.sessionId)
            return@onRequest SetSessionConfigOptionResponse(
                configOptions = wrapper.setConfigOption(params.configId, params.value, params._meta)
            )
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionClose) { params: CloseSessionRequest ->
            _sessions.value[params.sessionId]?.cancelAndJoinTurn()
            val response = agentSupport.closeSession(params.sessionId, params._meta)
            // A closed session cannot be prompted again, so stop tracking it here rather than leaving a
            // wrapper around that would accept a turn.
            _sessions.update { it.remove(params.sessionId) }
            return@onRequest response
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionDelete) { params: DeleteSessionRequest ->
            val response = agentSupport.deleteSession(params.sessionId, params._meta)
            _sessions.update { it.remove(params.sessionId) }
            return@onRequest response
        }

        onNotification(AcpMethod.AgentMethods.V2.SessionCancel) { params: CancelSessionNotification ->
            _sessions.value[params.sessionId]?.cancel()
                ?: logger.warn { "Received session/cancel for unknown session ${params.sessionId}" }
        }

        onRequest(AcpMethod.AgentMethods.V2.SessionList) { params: ListSessionsRequest ->
            return@onRequest agentSupport.listSessions(params.cwd, params.cursor, params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.AuthLogin) { params: LoginAuthRequest ->
            return@onRequest agentSupport.login(params.methodId, params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.AuthLogout) { params: LogoutAuthRequest ->
            return@onRequest agentSupport.logout(params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.AuthStatus) { params: StatusAuthRequest ->
            return@onRequest agentSupport.authStatus(params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.ProvidersList) { params: ListProvidersRequest ->
            return@onRequest agentSupport.listProviders(params._meta)
        }

        onRequest(AcpMethod.AgentMethods.V2.ProvidersSet) { params: SetProviderRequest ->
            return@onRequest agentSupport.setProvider(
                params.providerId,
                params.apiType,
                params.baseUrl,
                params.headers,
                params._meta,
            )
        }

        onRequest(AcpMethod.AgentMethods.V2.ProvidersDisable) { params: DisableProviderRequest ->
            return@onRequest agentSupport.disableProvider(params.providerId, params._meta)
        }
    }

    private fun register(session: AgentSession) {
        _sessions.update { it.put(session.sessionId, SessionWrapper(session)) }
    }

    private fun getSessionOrThrow(sessionId: SessionId): SessionWrapper =
        _sessions.value[sessionId] ?: acpFail("Session $sessionId not found")
}

@OptIn(UnstableApi::class)
private fun SessionUpdate.insertedUserMessageId(): MessageId? = when (this) {
    is SessionUpdate.UserMessage -> message.messageId
    is SessionUpdate.UserMessageChunk -> chunk.messageId
    else -> null
}
