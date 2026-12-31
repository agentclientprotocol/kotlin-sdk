package com.agentclientprotocol.agent

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonElement

public interface AgentSession {
    public val sessionId: SessionId

    /**
     * Executes after the session is created and send to the client. Can be used to send additional notifications like Commands.
     *
     * To access client operations use:
     * ```
     * currentCoroutineContext().client
     * ```
     *
     * This method shouldn't throw exceptions.
     */
    public suspend fun postInitialize() {}

    /**
     * Replays the conversation history to the client while serving `session/load`.
     *
     * Runs after the session is registered and before the `session/load` response is sent, so every update sent here
     * reaches the client ahead of the response, as the protocol requires. It is not called for other ways to open
     * a session. To access client operations use:
     * ```
     * currentCoroutineContext().client
     * ```
     *
     * If it throws, `session/load` fails with that error and the session is not registered. A session that was open
     * under the same id is not restored.
     *
     * See protocol docs: [Loading Sessions](https://agentclientprotocol.com/protocol/session-setup#loading-sessions)
     *
     * ### Subagents
     *
     * Recorded subagents are replayed through the unstable [AgentSubagents] API. The SDK doesn't record history and
     * doesn't tell a factory that it replays, so the app:
     * - sends each recorded update in its recorded order through the client of the session that sent it live: the
     *   root's own client, or the child's [AgentSubagentContext.client], which routes as it did live;
     * - turns each recorded announcement into an [AgentSubagents.announce] call whose factory sends it and returns;
     * - keeps the factory's context, the only way to reach the child afterwards, for example in the returned session.
     *
     * So no update needs special handling, a patch can't precede its announcement, and only the interleaving of
     * different streams may differ from the live one. See [AgentSubagents] for the replay window and the events.
     *
     * In this example, which assumes that the client advertised the `subagents` capability, `record` is the app's list
     * of updates in the order they went out, each with the id of the session whose client sent it and, for an
     * announcement, the id of its parent. `ReplayedSubagent` is the app's [AgentSubagentSession] that keeps the
     * factory's context and has empty events.
     *
     * ```
     * override suspend fun replayHistory() {
     *     val root = currentCoroutineContext()
     *     val children = mutableMapOf<SessionId, AgentSubagentContext>()
     *     for ((sender, parent, update) in record) {
     *         val client = if (sender == sessionId) root.client else children[sender]?.client
     *         if (client != null) {
     *             client.notify(update)
     *         } else {
     *             // A child's first recorded update is its announcement.
     *             val factory = AgentSubagentFactory { context ->
     *                 context.client.notify(update)
     *                 ReplayedSubagent(context)
     *             }
     *             children[sender] = root.subagents!!.announce(sender, factory, parent).context
     *         }
     *     }
     * }
     * ```
     */
    public suspend fun replayHistory() {}

    /**
     * Sends a message to the agent for execution and waits for the whole turn to be completed.
     * During execution, the agent can send notifications or requests to the client.
     *
     * The SDK runs at most one turn per session: this method is not called again until the previous turn's
     * `session/prompt` has been answered, including a cancelled turn that is still winding down. A `session/prompt`
     * that arrives earlier is rejected with an internal error (`-32603`). The protocol does not define overlapping
     * prompts; this is an SDK guarantee.
     *
     * Corresponds to the [AcpMethod.AgentMethods.V1.SessionPrompt]
     */
    public suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement? = null): Flow<Event>

    /**
     * Cancels the current agent turn and returns after the agent canceled all activities of the current turn.
     *
     * The cancelled turn's `session/prompt` is answered only after this method returns, even if the [prompt] flow
     * ends or throws earlier, so updates sent from here through `currentCoroutineContext().client` reach the client
     * before the response. This method must therefore not wait for that response. A turn that starts after this call
     * began is not cancelled by it.
     *
     * The cancelled turn is answered with [StopReason.CANCELLED] unless its [prompt] flow emitted a
     * [Event.PromptResponseEvent], even if this method stops the flow cooperatively and it completes normally. An
     * exception the flow throws after the cancel, such as an aborted call's error, does not fail the turn: it is
     * logged at debug level and the turn is answered the same way. A turn that fails without a cancel is answered
     * with the error.
     *
     * Each `session/cancel` calls this method, so a call may start while a previous one is still running.
     *
     * Corresponds to the [AcpMethod.AgentMethods.V1.SessionCancel]
     */
    public suspend fun cancel() {}

    /**
     * Closes the session and frees up any resources associated with it.
     * The agent must cancel any ongoing work (as if `cancel` was called)
     * and then free up any resources associated with the session.
     *
     * Stop the work of the session's subagents here too: once this returns, the SDK removes them without calling app
     * code. If it throws, the session and its subagents stay registered. See [AgentSubagents].
     *
     * Only called if the agent advertises the `session.close` capability. A `session/close` for a session id that
     * is unknown or already closed doesn't call it: the agent answers it with an empty [CloseSessionResponse].
     *
     * Corresponds to the [AcpMethod.AgentMethods.V1.SessionClose]
     */
    public suspend fun close(_meta: JsonElement?): CloseSessionResponse {
        throw NotImplementedError("close is not implemented. The capability is declared in AgentCapabilities.sessionCapabilities.close")
    }

    /**
     * Return a set of available modes for the session. If the session doesn't support modes, return an empty list.
     */
    public val availableModes: List<SessionMode>
        get() = emptyList()

    /**
     * Return the default mode for the session. The method is called only if [availableModes] returns a non-empty list.
     */
    public val defaultMode: SessionModeId
        get() = throw NotImplementedError("Must be implemented when providing non-empty ${::availableModes.name}")

    /**
     * Called when a client asks to change mode. If the mode is changed [SessionUpdate.CurrentModeUpdate] must be sent to the client.
     */
    public suspend fun setMode(modeId: SessionModeId, _meta: JsonElement?): SetSessionModeResponse {
        throw NotImplementedError("Must be implemented when providing non-empty ${::availableModes.name}")
    }

    /**
     * Return a set of available models for the session. If the session doesn't support models, return an empty list.
     */
    @UnstableApi
    public val availableModels: List<ModelInfo>
        get() = emptyList()

    /**
     * Return the default model for the session. The method is called only if [availableModels] returns a non-empty list.
     */
    @UnstableApi
    public val defaultModel: ModelId
        get() = throw NotImplementedError("Must be implemented when providing non-empty ${::availableModels.name}")

    /**
     * Called when a client asks to change model. If the model is changed [SessionUpdate.CurrentModelUpdate] must be sent to the client.
     */
    @UnstableApi
    public suspend fun setModel(modelId: ModelId, _meta: JsonElement?): SetSessionModelResponse {
        throw NotImplementedError("Must be implemented when providing non-empty ${::availableModels.name}")
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Return a list of available configuration options for the session. If the session doesn't support config options, return an empty list.
     */
    @UnstableApi
    public val configOptions: List<SessionConfigOption>
        get() = emptyList()

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * Called when a client asks to change a configuration option. If the option is changed [SessionUpdate.ConfigOptionUpdate] must be sent to the client.
     * Omit [SessionConfigOption.BooleanOption] from the response and update unless the client opted in
     * through `session.configOptions.boolean`.
     */
    @UnstableApi
    public suspend fun setConfigOption(configId: SessionConfigId, value: SessionConfigOptionValue, _meta: JsonElement?): SetSessionConfigOptionResponse {
        throw NotImplementedError("Must be implemented when providing non-empty ${::configOptions.name}")
    }
}

@UnstableApi
internal fun AgentSession.asModelState(): SessionModelState? {
    val models = availableModels
    if (models.isEmpty()) return null
    return SessionModelState(defaultModel, models)
}

internal fun AgentSession.asModeState(): SessionModeState? {
    val modes = availableModes
    if (modes.isEmpty()) return null
    return SessionModeState(defaultMode, modes)
}

/**
 * Sets a configuration option using a [SessionConfigValueId] (string value).
 *
 * @deprecated Use [AgentSession.setConfigOption] with [SessionConfigOptionValue] instead.
 */
@UnstableApi
@Deprecated(
    "Use setConfigOption with SessionConfigOptionValue instead",
    ReplaceWith("setConfigOption(configId, SessionConfigOptionValue.StringValue(value.value), _meta)")
)
public suspend fun AgentSession.setConfigOption(configId: SessionConfigId, value: SessionConfigValueId, _meta: JsonElement? = null): SetSessionConfigOptionResponse =
    setConfigOption(configId, SessionConfigOptionValue.StringValue(value.value), _meta)

@UnstableApi
internal fun AgentSession.asConfigOptionsState(): List<SessionConfigOption>? =
    configOptions.takeIf { it.isNotEmpty() }