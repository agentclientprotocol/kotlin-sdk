package com.agentclientprotocol.agent

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.AuthMethodId
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AuthStatusResponse
import com.agentclientprotocol.model.AuthenticateResponse
import com.agentclientprotocol.model.DeleteSessionResponse
import com.agentclientprotocol.model.DisableProvidersResponse
import com.agentclientprotocol.model.ListProvidersResponse
import com.agentclientprotocol.model.ListSessionsResponse
import com.agentclientprotocol.model.LlmProtocol
import com.agentclientprotocol.model.LogoutResponse
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionInfo
import com.agentclientprotocol.model.SessionOptionsRequest
import com.agentclientprotocol.model.SessionOptionsResponse
import com.agentclientprotocol.model.SetProvidersResponse
import com.agentclientprotocol.model.StartNesRequest
import com.agentclientprotocol.protocol.jsonRpcMethodNotFound
import kotlinx.serialization.json.JsonElement

public interface AgentSupport {
    /**
     * Initializes the agent with the client information.
     *
     * Called when a client connects and sends an initialize request.
     *
     * Note that [AgentInfo.protocolVersion] is not what decides the version of the connection. This
     * interface is served by the v1 [Agent], and the SDK replaces whatever this method returns with
     * the version negotiated by that runtime. See [AgentInfo.protocolVersion].
     *
     * @param clientInfo information about the connecting client
     * @return an [AgentInfo] containing the agent's capabilities and information
     */
    public suspend fun initialize(clientInfo: ClientInfo): AgentInfo

    /**
     * Performs authentication using the specified authentication method.
     *
     * @param methodId the id of the authentication method to use
     * @param _meta optional metadata
     * @return an [AuthenticateResponse] indicating the authentication result
     */
    public suspend fun authenticate(methodId: AuthMethodId, _meta: JsonElement?): AuthenticateResponse = AuthenticateResponse()

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Logs out of the current authenticated state.
     *
     * After a successful logout, all new sessions will require authentication.
     * There is no guarantee about the behavior of already running sessions.
     *
     * @param _meta optional metadata
     * @return a [LogoutResponse] indicating the logout result
     */
    @UnstableApi
    public suspend fun logout(_meta: JsonElement?): LogoutResponse {
        throw NotImplementedError("logout is not implemented. The capability is declared in AgentCapabilities.auth.logout")
    }

    /**
     * Reports the authentication state and configured accounts, without validating credentials, changing state or
     * creating a session. Must not fail as requiring authentication.
     *
     * Advertise `AgentCapabilities.auth.status` to enable it. Send later changes to the client as
     * [AcpMethod.ClientMethods.V1.AuthStatusUpdate] notifications.
     *
     * @param _meta optional request metadata
     * @return the current authentication status
     */
    public suspend fun authStatus(_meta: JsonElement? = null): AuthStatusResponse =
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
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Lists providers that can be configured by the client.
     *
     * @param _meta optional metadata
     * @return a [ListProvidersResponse] with configurable providers and current routing info
     */
    @UnstableApi
    public suspend fun listProviders(_meta: JsonElement?): ListProvidersResponse {
        throw NotImplementedError("listProviders is not implemented. The capability is declared in AgentCapabilities.providers")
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
     * @return a [SetProvidersResponse] indicating the update result
     */
    @UnstableApi
    public suspend fun setProvider(
        id: String,
        apiType: LlmProtocol,
        baseUrl: String,
        headers: Map<String, String>?,
        _meta: JsonElement?
    ): SetProvidersResponse {
        throw NotImplementedError("setProvider is not implemented. The capability is declared in AgentCapabilities.providers")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Disables a provider.
     *
     * @param id provider id to disable
     * @param _meta optional metadata
     * @return a [DisableProvidersResponse] indicating the disable result
     */
    @UnstableApi
    public suspend fun disableProvider(id: String, _meta: JsonElement?): DisableProvidersResponse {
        throw NotImplementedError("disableProvider is not implemented. The capability is declared in AgentCapabilities.providers")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Returns the modes and configuration options a session would start with, without creating
     * or resuming a session, sending `session/update` notifications, or adding to `session/list`.
     *
     * When [SessionOptionsRequest.sessionId] is non-null and unknown, throw
     * `JsonRpcException(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, ...)` (`-32002`).
     * Omit [SessionConfigOption.BooleanOption] unless `ClientInfo.capabilities.session?.configOptions?.boolean`
     * is non-null. Before [initialize], treat this capability as absent. The SDK forwards the response unchanged.
     *
     * @param request workspace and optional session context to resolve options for
     * @return initial modes and config options the session would start with
     */
    @UnstableApi
    public suspend fun sessionOptions(request: SessionOptionsRequest): SessionOptionsResponse {
        jsonRpcMethodNotFound("session/options is not implemented by this agent")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Lists existing sessions with optional filtering and pagination.
     * Pagination is automatically handled by [com.agentclientprotocol.util.SequenceToPaginatedResponseAdapter].
     *
     * The returned sequence is iterated synchronously, so a source that has to suspend to fetch more
     * sessions, such as a database, should override [listSessions] instead.
     *
     * @param cwd optional current working directory filter
     * @param additionalDirectories optional additional directories filter
     * @param _meta optional metadata
     * @return a sequence of [SessionInfo]
     */
    @UnstableApi
    public suspend fun listSessions(cwd: String?, additionalDirectories: List<String>?, _meta: JsonElement?): Sequence<SessionInfo> {
        throw NotImplementedError("listSessions is not implemented. The capability is declared in AgentCapabilities.sessionCapabilities.list")
    }

    /**
     * Handles `session/list` one page at a time, so each page can be fetched lazily from a suspending source.
     *
     * Cursors are the implementation's to mint: a non-null [ListSessionsResponse.nextCursor] means there is
     * another page, and the client passes it back as [cursor]. An unknown or expired cursor should be rejected
     * with [com.agentclientprotocol.protocol.jsonRpcInvalidParams].
     *
     * When this method is not overridden, the SDK serves pages from [listSessions] instead, and [listSessions]
     * is not called once this method is overridden.
     *
     * @param cwd optional current working directory filter
     * @param additionalDirectories optional additional directories filter
     * @param cursor the cursor from the previous page, or `null` for the first page
     * @param _meta optional metadata
     * @return one page of sessions and the cursor of the next page, if any
     */
    @UnstableApi
    public suspend fun listSessions(
        cwd: String?,
        additionalDirectories: List<String>?,
        cursor: String?,
        _meta: JsonElement?,
    ): ListSessionsResponse = throw SessionListPagesNotImplemented()

    /**
     * Deletes a session from history.
     *
     * Implementations advertising this capability must succeed when the session id is unknown
     * or has already been deleted.
     *
     * @param sessionId the id of the session to delete
     * @param _meta optional metadata
     * @return a [DeleteSessionResponse] indicating the deletion result
     */
    public suspend fun deleteSession(sessionId: SessionId, _meta: JsonElement?): DeleteSessionResponse {
        jsonRpcMethodNotFound("deleteSession is not implemented. The capability is declared in AgentCapabilities.sessionCapabilities.delete")
    }

    /**
     * Creates a new session with the specified parameters.
     *
     * Initial values follow [SessionCreationParameters].
     * Omit [SessionConfigOption.BooleanOption] from the session's options unless the client advertised
     * `session.configOptions.boolean` in the [ClientInfo] passed to [initialize].
     *
     * @param sessionParameters parameters for creating the session
     * @return an [AgentSession] instance for the new session
     */
    public suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession

    /**
     * Loads an existing session with the specified id and parameters.
     *
     * If a session with this id is still open, the returned session replaces it, see [AgentSubagents].
     *
     * Initial values follow [SessionCreationParameters].
     * The session's options follow the boolean capability rule in [createSession].
     *
     * @param sessionId the id of the session to load
     * @param sessionParameters parameters for loading the session
     * @return an [AgentSession] instance for the loaded session
     */
    public suspend fun loadSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
        throw NotImplementedError("loadSession is not implemented. The capability is declared in AgentCapabilities.loadSession")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Forks an existing session, creating a new session based on the existing session's context.
     *
     * The fork starts with no subagents, and the source session keeps its own. If the fork copies the history of
     * subagents, the app must give the copies new ids and remap them in the `senderSessionId` and
     * `recipientSessionId` of messages and in `session` tool call content, including references to the source
     * session, which become the fork's id: the SDK doesn't rewrite update contents. The copied subagents reach the
     * client only when the fork is loaded later, announced from the fork's [AgentSession.replayHistory] through
     * [AgentSubagents.announce].
     *
     * Initial values follow [SessionCreationParameters].
     * The session's options follow the boolean capability rule in [createSession].
     *
     * @param sessionId the id of the session to fork
     * @param sessionParameters parameters for the forked session
     * @return an [AgentSession] instance for the forked session
     */
    @UnstableApi
    public suspend fun forkSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
        throw NotImplementedError("forkSession is not implemented. The capability is declared in AgentCapabilities.sessionCapabilities.fork")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Resumes an existing session without replaying message history.
     *
     * If a session with this id is still open, the returned session replaces it, see [AgentSubagents].
     *
     * Initial values follow [SessionCreationParameters].
     * The session's options follow the boolean capability rule in [createSession].
     *
     * @param sessionId the id of the session to resume
     * @param sessionParameters parameters for resuming the session
     * @return an [AgentSession] instance for the resumed session
     */
    @UnstableApi
    public suspend fun resumeSession(sessionId: SessionId, sessionParameters: SessionCreationParameters): AgentSession {
        throw NotImplementedError("resumeSession is not implemented. The capability is declared in AgentCapabilities.sessionCapabilities.resume")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Creates a new NES (Next Edit Suggestions) session.
     *
     * NES sessions are independent from chat sessions and have their own lifecycle.
     *
     * @param request the request containing workspace information for the NES session
     * @return a [NesAgentSession] instance for the new NES session
     */
    @UnstableApi
    public suspend fun createNesSession(request: StartNesRequest): NesAgentSession {
        throw NotImplementedError("createNesSession is not implemented. The capability is declared in AgentCapabilities.nes")
    }
}

/**
 * Thrown by the default [AgentSupport.listSessions] so that [Agent] falls back to paging [AgentSupport.listSessions].
 */
internal class SessionListPagesNotImplemented : RuntimeException("listSessions with cursor is not overridden")
