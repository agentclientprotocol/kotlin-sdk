package com.agentclientprotocol.agent.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AuthMethodId
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.v2.CloseSessionResponse
import com.agentclientprotocol.model.v2.DeleteSessionResponse
import com.agentclientprotocol.model.v2.DisableProviderResponse
import com.agentclientprotocol.model.v2.ListProvidersResponse
import com.agentclientprotocol.model.v2.ListSessionsResponse
import com.agentclientprotocol.model.v2.LlmProtocol
import com.agentclientprotocol.model.v2.LoginAuthResponse
import com.agentclientprotocol.model.v2.LogoutAuthResponse
import com.agentclientprotocol.model.v2.ProviderId
import com.agentclientprotocol.model.v2.ReplayFrom
import com.agentclientprotocol.model.v2.SessionOptionsRequest
import com.agentclientprotocol.model.v2.SessionOptionsResponse
import com.agentclientprotocol.model.v2.SessionUpdate
import com.agentclientprotocol.model.v2.SetProviderResponse
import com.agentclientprotocol.model.v2.StatusAuthResponse
import com.agentclientprotocol.protocol.acpFail
import com.agentclientprotocol.protocol.jsonRpcMethodNotFound
import kotlinx.serialization.json.JsonElement
import com.agentclientprotocol.client.v2.ClientInfo

/**
 * **UNSTABLE**
 *
 * What a v2 [Agent] serves requests from:
 *
 * ```kotlin
 * Agent(protocol, myV2Support)
 * ```
 *
 * The v1 counterpart is [com.agentclientprotocol.agent.AgentSupport], and nothing is converted between
 * them: this interface speaks v2 types only, for a connection that speaks v2 only.
 *
 * A method left unimplemented refuses the request naming the capability it belongs to, rather than
 * answering it with a v1 payload.
 */
@UnstableApi
public interface AgentSupport {
    /**
     * Initializes the agent with the connecting client's v2 information.
     *
     * The negotiated protocol version is filled into the response by the SDK.
     */
    public suspend fun initialize(clientInfo: ClientInfo): AgentInfo

    /**
     * Creates a session for `session/new`.
     *
     * The returned session owns its [AgentSession.sessionId]; the SDK only registers it. [client] is how
     * the session talks back to the client mid-turn — asking for permission, and later eliciting input.
     * Initial values follow [SessionCreationParameters].
     */
    public suspend fun createSession(
        parameters: SessionCreationParameters,
        client: ClientOperations,
    ): AgentSession

    /**
     * Handles `auth/login`.
     *
     * v2 split v1's single `authenticate` in two. Implementing these is obligatory once the initialize
     * response lists any `authMethods`, and clients must not call them when it lists none — which is why the
     * default refuses rather than pretending to succeed.
     */
    public suspend fun login(methodId: AuthMethodId, _meta: JsonElement? = null): LoginAuthResponse =
        notAdvertised("auth/login", "authMethods in the initialize response")

    /** Handles `auth/logout`. See [login]. */
    public suspend fun logout(_meta: JsonElement? = null): LogoutAuthResponse =
        notAdvertised("auth/logout", "authMethods in the initialize response")

    /**
     * Reports the authentication state and configured accounts, without validating credentials, changing state or
     * creating a session. Must not fail as requiring authentication.
     *
     * @param _meta optional request metadata
     * @return the current authentication status
     */
    @UnstableApi
    public suspend fun authStatus(_meta: JsonElement? = null): StatusAuthResponse =
        jsonRpcMethodNotFound("auth/status is not implemented by this agent")

    /**
     * **UNSTABLE**
     *
     * Reports the agent's current quota snapshot across all pools and meters.
     *
     * @param _meta optional request metadata
     * @return the current quota snapshot
     */
    @UnstableApi
    public suspend fun quotaStatus(_meta: JsonElement? = null): QuotaStatusResponse =
        jsonRpcMethodNotFound("quota/status is not implemented by this agent")

    /**
     * Handles `session/list`, one page at a time.
     *
     * Cursors are the agent's to mint: [ListSessionsResponse.nextCursor] set means there is another page, and
     * the client passes it back as `cursor`. Each request reaches this method, so a page can be fetched lazily
     * from a suspending source such as a database. An unknown or expired cursor should be rejected with
     * [com.agentclientprotocol.protocol.jsonRpcInvalidParams].
     */
    public suspend fun listSessions(
        cwd: String? = null,
        cursor: String? = null,
        _meta: JsonElement? = null,
    ): ListSessionsResponse = notAdvertised("session/list", "AgentCapabilities.session")

    /**
     * Handles `session/resume`: brings back an existing session so it can be prompted again.
     *
     * Initial values follow [SessionCreationParameters].
     *
     * v2 has no `session/load`. [replayFrom] says how much history the client wants replayed; `null` means
     * none. Replay by sending each update with [ClientOperations.notify] before returning: the response goes
     * out only after this returns, which keeps the replay ahead of it. A cursor this implementation does not
     * understand must be rejected with [com.agentclientprotocol.protocol.jsonRpcInvalidParams] rather than
     * guessed at.
     *
     * After any replay, send the session's current foreground state as a [SessionUpdate.StateUpdate], also when
     * [replayFrom] is `null`
     * ([current-state synchronization](https://agentclientprotocol.com/protocol/v2/session-setup#current-state-synchronization)).
     * Only the implementation knows whether the session is idle, running, or waiting for the user, so the SDK
     * does not send it.
     *
     * For [ReplayFrom.Start], replay all retained history. What
     * [session setup](https://agentclientprotocol.com/protocol/v2/session-setup#resuming-sessions) requires
     * of it:
     * - every replayed message carries an opaque, unique `messageId`, and a user message inserted by
     *   `session/prompt` keeps the id it was given then, even after the agent restarts;
     * - a message rebuilt from chunks starts with its message update carrying empty `content`, so the client
     *   drops what it already holds before the chunks append;
     * - replaying a command reports its message; it does not run the command again.
     */
    public suspend fun resumeSession(
        sessionId: SessionId,
        parameters: SessionCreationParameters,
        replayFrom: ReplayFrom?,
        client: ClientOperations,
    ): AgentSession = notAdvertised("session/resume", "AgentCapabilities.session")

    /**
     * Handles `session/fork`: start a new session from an existing one's history.
     *
     * The returned session owns the **new** id; the one in the request is what is being forked from.
     * Initial values follow [SessionCreationParameters].
     */
    public suspend fun forkSession(
        sessionId: SessionId,
        parameters: SessionCreationParameters,
        client: ClientOperations,
    ): AgentSession = notAdvertised("session/fork", "SessionCapabilities.fork")

    /** Handles `providers/list`, reporting the providers a client may configure. */
    public suspend fun listProviders(_meta: JsonElement? = null): ListProvidersResponse =
        notAdvertised("providers/list", "AgentCapabilities.providers")

    /**
     * Handles `providers/set`, replacing one provider's whole configuration.
     *
     * [headers] is the complete map, not a patch — anything omitted is gone.
     */
    public suspend fun setProvider(
        providerId: ProviderId,
        apiType: LlmProtocol,
        baseUrl: String,
        headers: Map<String, String>,
        _meta: JsonElement? = null,
    ): SetProviderResponse = notAdvertised("providers/set", "AgentCapabilities.providers")

    /**
     * Handles `providers/disable`.
     *
     * Clients must not call it for a provider reported as `required`, so a request for one is worth refusing
     * rather than honouring.
     */
    public suspend fun disableProvider(
        providerId: ProviderId,
        _meta: JsonElement? = null,
    ): DisableProviderResponse = notAdvertised("providers/disable", "AgentCapabilities.providers")

    /**
     * Handles `session/close`: release the session.
     *
     * If a turn is running, the SDK first cancels it through [AgentSession.cancel], as `session/cancel` would,
     * and calls this only after the turn has ended. The turn's final updates and its idle update with the
     * `cancelled` stop reason therefore reach the client before the response, as ACP requires.
     */
    public suspend fun closeSession(sessionId: SessionId, _meta: JsonElement? = null): CloseSessionResponse =
        notAdvertised("session/close", "AgentCapabilities.session")

    /**
     * Handles `session/options`: reports the config options and advisory commands a session would
     * start with, without creating, resuming, or modifying a session, sending `session/update`
     * notifications, or adding an entry to `session/list`.
     *
     * When [SessionOptionsRequest.sessionId] is non-null and unknown, throw
     * `JsonRpcException(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, ...)` (`-32002`).
     */
    @UnstableApi
    public suspend fun sessionOptions(request: SessionOptionsRequest): SessionOptionsResponse =
        notAdvertised("session/options", "SessionCapabilities.options")

    /**
     * Handles `session/delete`: drop the session from what [listSessions] reports.
     *
     * Gated by `SessionCapabilities.delete`, so the default refuses unless an implementation takes it over.
     */
    public suspend fun deleteSession(sessionId: SessionId, _meta: JsonElement? = null): DeleteSessionResponse =
        notAdvertised("session/delete", "SessionCapabilities.delete")
}

/**
 * Refuses a method the agent never advertised.
 *
 * [acpFail] rather than `NotImplementedError`, because an `Error` thrown from a handler is not caught by the
 * dispatcher and would leave the caller waiting for a response that never arrives.
 */
private fun notAdvertised(method: String, capability: String): Nothing = acpFail(
    "$method is not implemented by this agent. Implement it on the v2 AgentSupport if you advertise $capability"
)
