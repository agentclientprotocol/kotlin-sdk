package com.agentclientprotocol.agent.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.v2.AvailableCommand
import com.agentclientprotocol.model.v2.ContentBlock
import com.agentclientprotocol.model.v2.SessionConfigOption
import com.agentclientprotocol.model.v2.SessionConfigOptionValue
import com.agentclientprotocol.model.v2.SessionUpdate
import com.agentclientprotocol.model.v2.StateUpdate
import com.agentclientprotocol.model.v2.StopReason
import com.agentclientprotocol.protocol.acpFail
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.serialization.json.JsonElement

/**
 * **UNSTABLE**
 *
 * One v2 session.
 *
 */
@UnstableApi
public interface AgentSession {
    public val sessionId: SessionId

    /** Complete current configuration to report from `session/new`, `session/resume`, and `session/fork`. */
    public val configOptions: List<SessionConfigOption> get() = emptyList()

    /**
     * Commands the session starts with, reported from `session/new`, `session/resume`, and `session/fork`.
     *
     * Report later changes with [ClientOperations.notify] as [SessionUpdate.AvailableCommandsUpdate].
     */
    public val availableCommands: List<AvailableCommand> get() = emptyList()

    /**
     * One `session/update` notification: the update and the metadata it came with.
     */
    @UnstableApi
    public class UpdateWithMeta(public val update: SessionUpdate, public val _meta: JsonElement? = null)

    /**
     * Runs one turn as a flow of `session/update` notifications. The turn ends when the flow completes.
     *
     * What the [prompt lifecycle](https://agentclientprotocol.com/protocol/v2/prompt-lifecycle) requires
     * of these updates, none of which the SDK can invent on an implementation's behalf:
     * - a `user_message` or `user_message_chunk` update reporting where the user message landed in
     *   history — it is the source of truth for the agent-owned `messageId`;
     * - [StateUpdate.Running] when work starts or resumes;
     * - a final [StateUpdate.Idle] carrying the `stopReason` when the turn's work ends.
     *
     * The first [SessionUpdate.UserMessage] or [SessionUpdate.UserMessageChunk] is the insertion point.
     * Its `messageId` supplies the `session/prompt` receipt. Each update is sent as it is emitted, on the same
     * ordered path as [ClientOperations] calls, so the client sees them in the order this turn made them.
     * The receipt is not part of that order: updates, permission requests, and elicitations may reach the
     * client before or after its `prompt()` call returns, which ACP requires clients to tolerate.
     *
     * [_meta] belongs to the prompt request. Use `emit(update, metadata)` to attach metadata to an
     * individual notification. An SDK-generated idle update has no notification metadata.
     *
     * Before insertion, flow failure, cancellation, or completion rejects the request. A [StateUpdate.Idle]
     * with the `cancelled` stop reason also rejects the request with cancellation. That `emit` does not
     * return: it throws [kotlinx.coroutines.CancellationException], so code after it does not run. In each
     * case, the SDK sends no idle update. Updates emitted before the rejection have already been sent, so
     * to reject a prompt, throw before reporting anything.
     *
     * If the flow fails after insertion without reporting an idle update, the SDK closes the turn with a
     * terminal [StateUpdate.Idle]:
     * - [com.agentclientprotocol.protocol.AcpRequestCancelledException] or
     *   [kotlinx.coroutines.CancellationException] reports [StopReason.Cancelled];
     * - after `session/cancel` or `session/close` requests the active turn to stop, or after the turn's job is
     *   cancelled locally, such as by `Protocol.cancelPendingIncomingRequests`, another failure also reports
     *   [StopReason.Cancelled];
     * - otherwise, the stop reason is [StopReason.Error], and `error` contains the failure mapped to a JSON-RPC error:
     *   - [com.agentclientprotocol.protocol.JsonRpcException] keeps its code, message, and data;
     *   - [com.agentclientprotocol.protocol.AcpExpectedError] maps to `-32602`;
     *   - [kotlinx.serialization.SerializationException] maps to `-32700`;
     *   - another exception maps to `-32603` with its message, or `Internal error` if it has no message.
     *
     * A [kotlinx.coroutines.CancellationException] after insertion reports [StopReason.Cancelled] and rethrows
     * cancellation. Before insertion, cancellation rejects the request without an idle update.
     */
    public fun prompt(content: List<ContentBlock>, _meta: JsonElement? = null): Flow<UpdateWithMeta>

    /**
     * Handles `session/set_config_option` for this session, returning the options as they now stand.
     *
     * v2 replaced v1's `session/set_mode` with this; a mode is just one option among others.
     * Return the complete option list, including changes to other options and their available values,
     * and keep [configOptions] consistent with it. An additional notification is not required for the
     * requesting client: the response contains the full state. Agent-initiated changes can be sent with
     * [ClientOperations.notify] as [SessionUpdate.ConfigOptionUpdate].
     */
    public suspend fun setConfigOption(
        configId: SessionConfigId,
        value: SessionConfigOptionValue,
        _meta: JsonElement? = null,
    ): List<SessionConfigOption> = acpFail(
        "session/set_config_option is not implemented for session $sessionId"
    )

    /**
     * Called on `session/cancel`: stop language model requests and tool calls as soon as possible.
     *
     * The turn is **not** cancelled underneath — the flow from [prompt] keeps running, because v2 requires
     * the agent itself to finish reporting: further updates MAY follow, and an idle
     * [StateUpdate.Idle] with the `cancelled` stop reason MUST be the last one. An implementation whose
     * work throws on abort has to catch that and report `cancelled` rather than let it surface as an error.
     */
    public suspend fun cancel() {}
}

/**
 * Emits [update] from an [AgentSession.prompt] flow, with [_meta] as the notification's metadata.
 */
@UnstableApi
public suspend fun FlowCollector<AgentSession.UpdateWithMeta>.emit(update: SessionUpdate, _meta: JsonElement? = null) {
    emit(AgentSession.UpdateWithMeta(update, _meta))
}
