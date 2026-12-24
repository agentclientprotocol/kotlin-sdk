@file:Suppress("unused")

package com.agentclientprotocol.model.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AcpWithMeta
import com.agentclientprotocol.model.Cost
import com.agentclientprotocol.model.LenientListSerializer
import com.agentclientprotocol.model.LenientObjectSerializer
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.OpenStringEnumSerializer
import com.agentclientprotocol.model.Usage
import com.agentclientprotocol.model.decodeMaybeUndefined
import com.agentclientprotocol.model.decodeMaybeUndefinedList
import com.agentclientprotocol.model.decodeSkippingInvalid
import com.agentclientprotocol.model.putMaybeUndefined
import com.agentclientprotocol.rpc.JsonRpcError
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

// The SessionUpdate variants are named after their payloads. Inside
// the sealed class those names resolve to the variants themselves, so the payload types get
// file-local aliases. (An aliased `import` cannot be used here: these types live in this
// same package, and importing them would shadow their own declarations below.)
@OptIn(UnstableApi::class) private typealias UserMessagePayload = UserMessage
@OptIn(UnstableApi::class) private typealias AgentMessagePayload = AgentMessage
@OptIn(UnstableApi::class) private typealias AgentThoughtPayload = AgentThought
@OptIn(UnstableApi::class) private typealias StateUpdatePayload = StateUpdate
@OptIn(UnstableApi::class) private typealias ReplayCompletePayload = ReplayComplete
@OptIn(UnstableApi::class) private typealias ToolCallContentChunkPayload = ToolCallContentChunk
@OptIn(UnstableApi::class) private typealias ToolCallUpdatePayload = ToolCallUpdate
@OptIn(UnstableApi::class) private typealias TerminalUpdatePayload = TerminalUpdate
@OptIn(UnstableApi::class) private typealias TerminalOutputChunkPayload = TerminalOutputChunk
@OptIn(UnstableApi::class) private typealias PlanUpdatePayload = PlanUpdate
@OptIn(UnstableApi::class) private typealias PlanRemovedPayload = PlanRemoved
@OptIn(UnstableApi::class) private typealias AvailableCommandsUpdatePayload = AvailableCommandsUpdate
@OptIn(UnstableApi::class) private typealias ConfigOptionUpdatePayload = ConfigOptionUpdate
@OptIn(UnstableApi::class) private typealias SessionInfoUpdatePayload = SessionInfoUpdate
@OptIn(UnstableApi::class) private typealias UsageUpdatePayload = UsageUpdate
@OptIn(UnstableApi::class) private typealias NoticePayload = Notice
@OptIn(UnstableApi::class) private typealias CompactionUpdatePayload = CompactionUpdate
@OptIn(UnstableApi::class) private typealias CompactionSummaryChunkPayload = CompactionSummaryChunk

/**
 * The input specification for a command.
 *
 * This is an open tagged union: an unrecognized `type` discriminator deserializes to
 * [Unknown] with the full raw JSON preserved, so newer ACP variants and `_`-prefixed
 * extensions degrade gracefully.
 */
@UnstableApi
@Serializable(with = AvailableCommandInputSerializer::class)
public sealed class AvailableCommandInput {
    /**
     * All text that was typed after the command name is provided as input.
     *
     * The v2 wire discriminator is `text` (renamed from v1's `unstructured`).
     */
    @Serializable
    public data class Text(
        val hint: String,
        override val _meta: JsonElement? = null,
    ) : AvailableCommandInput(), AcpWithMeta {
        public companion object {
            internal const val DISCRIMINATOR: String = "text"
        }
    }

    /**
     * Custom or future command input specification.
     *
     * [rawJson] holds the complete payload as received (including the discriminator), so
     * re-serializing emits it byte-identically. Clients that do not understand this input
     * type SHOULD preserve it when storing, replaying, proxying, or forwarding command
     * metadata, and otherwise ignore the input specification or display the command
     * without structured input.
     */
    public data class Unknown(val type: String, val rawJson: JsonObject) : AvailableCommandInput()
}

@OptIn(UnstableApi::class)
internal object AvailableCommandInputSerializer : OpenTaggedUnionSerializer<AvailableCommandInput>(
    serialName = "com.agentclientprotocol.model.v2.AvailableCommandInput",
    discriminatorKey = "type",
    known = mapOf(
        AvailableCommandInput.Text.DISCRIMINATOR to AvailableCommandInput.Text.serializer(),
    ),
    discriminator = { value ->
        when (value) {
            is AvailableCommandInput.Text -> AvailableCommandInput.Text.DISCRIMINATOR
            is AvailableCommandInput.Unknown -> value.type
        }
    },
    unknown = AvailableCommandInput::Unknown,
    rawJson = { (it as? AvailableCommandInput.Unknown)?.rawJson },
)

/**
 * Information about a command.
 *
 * Same shape as v1's command, but [input] references the v2 [AvailableCommandInput].
 */
@UnstableApi
@Serializable
public data class AvailableCommand(
    /**
     * Command name (e.g., `create_plan`, `research_codebase`).
     */
    val name: String,
    /**
     * Human-readable description of what the command does.
     */
    val description: String,
    /**
     * Input for the command if required.
     */
    val input: AvailableCommandInput? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * The command list of the session setup and `session/options` responses, decoded as leniently as
 * the schema asks.
 *
 * `null` or a value that is not an array decodes as an empty list, and an item that fails to
 * decode is skipped, so a bad command never fails `session/new`, `session/resume`, `session/fork`,
 * or `session/options`.
 */
@OptIn(UnstableApi::class)
internal object AvailableCommandListSerializer : LenientListSerializer<AvailableCommand>(
    AvailableCommand.serializer(),
)

/**
 * A streamed item of message content.
 *
 * Carries one [content] item of the message identified by [messageId]; all chunks of a
 * message share the same ID, and a change in [messageId] starts a new message.
 *
 * Unlike v1's message chunks, [messageId] is required.
 */
@UnstableApi
@Serializable
public data class ContentChunk(
    val messageId: MessageId,
    val content: ContentBlock,
    /**
     * Chunk-scoped metadata; it describes this chunk, not the message as a whole.
     */
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Available commands are ready or have changed.
 *
 * [availableCommands] is the full set of commands the agent can execute, replacing any
 * previously reported set.
 */
@UnstableApi
@Serializable
public data class AvailableCommandsUpdate(
    val availableCommands: List<AvailableCommand>,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Session configuration options have been updated.
 *
 * [configOptions] is the full set of options and their current values, replacing any
 * previously reported set.
 */
@UnstableApi
@Serializable
public data class ConfigOptionUpdate(
    val configOptions: List<SessionConfigOption>,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Context window and cost update for a session.
 *
 * Has no v1 counterpart: v1 reports token usage only in the prompt response.
 */
@UnstableApi
@Serializable
public data class UsageUpdate(
    /**
     * Tokens currently in context.
     */
    val used: Long,
    /**
     * Total context window size in tokens.
     */
    val size: Long,
    /**
     * Cumulative session cost.
     */
    val cost: Cost? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * The requested history replay for this session is complete, including an empty history.
 *
 * Sent exactly once after the session's last replayed update and before the successful resume
 * response when a non-null `replayFrom` was requested, even when the history is empty. The agent
 * sends none without a requested replay or when it cannot finish the replay. Updates before the
 * marker are replayed history; updates after it are not.
 *
 * This does not make the session active or confirm that resume will succeed. Each announced
 * subagent session ends its own replay with its own marker.
 */
@UnstableApi
@Serializable
public data class ReplayComplete(
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * The agent's session state has changed.
 *
 * This is v2's mechanism for reporting session activity transitions. A `session/prompt`
 * response only acknowledges that the prompt was inserted; agents report that processing
 * started, that the session went idle, or that progress is blocked on user action through
 * this update. v1 instead reported the outcome of a turn in the prompt response, so this
 * union has no v1 counterpart.
 *
 * This is an open tagged union discriminated by `state`: an unrecognized state
 * deserializes to [Unknown] with the full raw JSON preserved.
 */
@UnstableApi
@Serializable(with = StateUpdateSerializer::class)
public sealed class StateUpdate {
    /**
     * The agent is actively processing work in the session.
     */
    @Serializable
    public data class Running(
        override val _meta: JsonElement? = null,
    ) : StateUpdate(), AcpWithMeta {
        public companion object {
            internal const val DISCRIMINATOR: String = "running"
        }
    }

    /**
     * The agent is not currently processing work in the session.
     *
     * @property error JSON-RPC error details when [stopReason] is [StopReason.Error]; omitted and `null` are equivalent
     */
    @Serializable
    public data class Idle(
        /**
         * Why the agent stopped processing active session work.
         *
         * Omitted and `null` both mean no stop reason is being reported. Agents SHOULD
         * include this when the idle transition ends active work.
         */
        val stopReason: StopReason? = null,
        /**
         * **UNSTABLE**
         *
         * This capability is not part of the spec yet, and may be removed or changed at
         * any point.
         *
         * Token usage for completed session work. Omitted and `null` both mean no usage
         * is being reported.
         */
        @property:UnstableApi
        val usage: Usage? = null,
        @property:UnstableApi
        @Serializable(with = LenientJsonRpcErrorSerializer::class)
        val error: JsonRpcError? = null,
        override val _meta: JsonElement? = null,
    ) : StateUpdate(), AcpWithMeta {
        public companion object {
            internal const val DISCRIMINATOR: String = "idle"
        }
    }

    /**
     * The agent is waiting on user action before it can continue.
     */
    @Serializable
    public data class RequiresAction(
        override val _meta: JsonElement? = null,
    ) : StateUpdate(), AcpWithMeta {
        public companion object {
            internal const val DISCRIMINATOR: String = "requires_action"
        }
    }

    /**
     * Custom or future session state.
     *
     * [rawJson] holds the complete payload as received (including the `state`
     * discriminator), so re-serializing emits it byte-identically. Clients that do not
     * understand this state SHOULD preserve it when storing, replaying, proxying, or
     * forwarding session history.
     */
    public data class Unknown(val state: String, val rawJson: JsonObject) : StateUpdate()
}

internal object LenientJsonRpcErrorSerializer : LenientObjectSerializer<JsonRpcError>(JsonRpcError.serializer())

@OptIn(UnstableApi::class)
internal object StateUpdateSerializer : OpenTaggedUnionSerializer<StateUpdate>(
    serialName = "com.agentclientprotocol.model.v2.StateUpdate",
    discriminatorKey = "state",
    known = mapOf(
        StateUpdate.Running.DISCRIMINATOR to StateUpdate.Running.serializer(),
        StateUpdate.Idle.DISCRIMINATOR to StateUpdate.Idle.serializer(),
        StateUpdate.RequiresAction.DISCRIMINATOR to StateUpdate.RequiresAction.serializer(),
    ),
    discriminator = { value ->
        when (value) {
            is StateUpdate.Running -> StateUpdate.Running.DISCRIMINATOR
            is StateUpdate.Idle -> StateUpdate.Idle.DISCRIMINATOR
            is StateUpdate.RequiresAction -> StateUpdate.RequiresAction.DISCRIMINATOR
            is StateUpdate.Unknown -> value.state
        }
    },
    unknown = StateUpdate::Unknown,
    rawJson = { (it as? StateUpdate.Unknown)?.rawJson },
)

/**
 * An upsert for a message the user sent.
 *
 * Messages are keyed by [messageId]: repeated updates with the same ID patch the stored
 * message. A [content] value **replaces** everything accumulated for the message so far,
 * including content from earlier [ContentChunk]s; later chunks with the same [messageId]
 * append to it again.
 *
 * Has no v1 counterpart — v1 streams message content only through chunks.
 */
@UnstableApi
@Serializable(with = UserMessageSerializer::class)
public data class UserMessage(
    val messageId: MessageId,
    /**
     * Complete replacement content for this message.
     */
    val content: MaybeUndefined<List<ContentBlock>> = MaybeUndefined.Undefined,
    val _meta: MaybeUndefined<JsonElement> = MaybeUndefined.Undefined,
)

/**
 * An upsert for a message the agent sent.
 *
 * Same patch semantics as [UserMessage].
 */
@UnstableApi
@Serializable(with = AgentMessageSerializer::class)
public data class AgentMessage(
    val messageId: MessageId,
    /**
     * Complete replacement content for this message.
     */
    val content: MaybeUndefined<List<ContentBlock>> = MaybeUndefined.Undefined,
    val _meta: MaybeUndefined<JsonElement> = MaybeUndefined.Undefined,
)

/**
 * An upsert for the agent's internal reasoning.
 *
 * Same patch semantics as [UserMessage].
 */
@UnstableApi
@Serializable(with = AgentThoughtSerializer::class)
public data class AgentThought(
    val messageId: MessageId,
    /**
     * Complete replacement content for this message.
     */
    val content: MaybeUndefined<List<ContentBlock>> = MaybeUndefined.Undefined,
    val _meta: MaybeUndefined<JsonElement> = MaybeUndefined.Undefined,
)

/**
 * Shared serializer for the three message upserts, which have identical wire shapes.
 *
 * They need hand-written serializers because [MaybeUndefined] fields are decided by key
 * presence rather than by field value; see [MaybeUndefined] for why.
 */
@OptIn(UnstableApi::class)
internal abstract class MessageUpsertSerializer<T : Any>(
    serialName: String,
    private val construct: (
        messageId: MessageId,
        content: MaybeUndefined<List<ContentBlock>>,
        meta: MaybeUndefined<JsonElement>,
    ) -> T,
    private val messageId: (T) -> MessageId,
    private val content: (T) -> MaybeUndefined<List<ContentBlock>>,
    private val meta: (T) -> MaybeUndefined<JsonElement>,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor(serialName)

    override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as JsonEncoder
        val json = jsonEncoder.json
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("messageId", json.encodeToJsonElement(MessageId.serializer(), messageId(value)))
                putMaybeUndefined(json, "content", content(value), ListSerializer(ContentBlock.serializer()))
                putMaybeUndefined(json, "_meta", meta(value), JsonElement.serializer())
            }
        )
    }

    override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as JsonDecoder
        val json = jsonDecoder.json
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject
        val messageId = jsonObject["messageId"]
            ?: throw SerializationException("Missing 'messageId' in ${descriptor.serialName}")
        return construct(
            json.decodeFromJsonElement(MessageId.serializer(), messageId),
            jsonObject.decodeMaybeUndefinedList(json, "content", ContentBlock.serializer()),
            jsonObject.decodeMaybeUndefined(json, "_meta", JsonElement.serializer()),
        )
    }
}

@OptIn(UnstableApi::class)
internal object UserMessageSerializer : MessageUpsertSerializer<UserMessage>(
    serialName = "com.agentclientprotocol.model.v2.UserMessage",
    construct = ::UserMessage,
    messageId = UserMessage::messageId,
    content = UserMessage::content,
    meta = UserMessage::_meta,
)

@OptIn(UnstableApi::class)
internal object AgentMessageSerializer : MessageUpsertSerializer<AgentMessage>(
    serialName = "com.agentclientprotocol.model.v2.AgentMessage",
    construct = ::AgentMessage,
    messageId = AgentMessage::messageId,
    content = AgentMessage::content,
    meta = AgentMessage::_meta,
)

@OptIn(UnstableApi::class)
internal object AgentThoughtSerializer : MessageUpsertSerializer<AgentThought>(
    serialName = "com.agentclientprotocol.model.v2.AgentThought",
    construct = ::AgentThought,
    messageId = AgentThought::messageId,
    content = AgentThought::content,
    meta = AgentThought::_meta,
)

/**
 * Update to session metadata.
 *
 * All fields have patch semantics: an omitted field leaves the existing session info
 * unchanged, and `null` clears the corresponding value. Unlike v1's session info update,
 * clearing is therefore distinguishable from "no update".
 */
@UnstableApi
@Serializable(with = SessionInfoUpdateSerializer::class)
public data class SessionInfoUpdate(
    /**
     * Human-readable title for the session.
     */
    val title: MaybeUndefined<String> = MaybeUndefined.Undefined,
    /**
     * ISO 8601 timestamp of last activity.
     */
    val updatedAt: MaybeUndefined<String> = MaybeUndefined.Undefined,
    val _meta: MaybeUndefined<JsonElement> = MaybeUndefined.Undefined,
)

@OptIn(UnstableApi::class)
internal object SessionInfoUpdateSerializer : KSerializer<SessionInfoUpdate> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("com.agentclientprotocol.model.v2.SessionInfoUpdate")

    override fun serialize(encoder: Encoder, value: SessionInfoUpdate) {
        val jsonEncoder = encoder as JsonEncoder
        val json = jsonEncoder.json
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                putMaybeUndefined(json, "title", value.title, String.serializer())
                putMaybeUndefined(json, "updatedAt", value.updatedAt, String.serializer())
                putMaybeUndefined(json, "_meta", value._meta, JsonElement.serializer())
            }
        )
    }

    override fun deserialize(decoder: Decoder): SessionInfoUpdate {
        val jsonDecoder = decoder as JsonDecoder
        val json = jsonDecoder.json
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject
        return SessionInfoUpdate(
            title = jsonObject.decodeMaybeUndefined(json, "title", String.serializer()),
            updatedAt = jsonObject.decodeMaybeUndefined(json, "updatedAt", String.serializer()),
            _meta = jsonObject.decodeMaybeUndefined(json, "_meta", JsonElement.serializer()),
        )
    }
}

/**
 * A live advisory notice from the agent.
 *
 * Notices are informational only: they MUST NOT carry information required for protocol
 * correctness, authorization, user action, task completion, or fatal-error reporting.
 * Clients may ignore them.
 *
 * See protocol docs: [Session Notices](https://agentclientprotocol.com/rfds/session-notices)
 */
@UnstableApi
@Serializable
public data class Notice(
    val severity: NoticeSeverity,
    val title: String,
    val description: String? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Severity of a session notice.
 *
 * This is an open enum: unrecognized string values deserialize to [Unknown] instead of
 * failing, so newer ACP variants and `_`-prefixed extensions degrade gracefully.
 */
@UnstableApi
@Serializable(with = NoticeSeveritySerializer::class)
public sealed class NoticeSeverity {
    public abstract val value: String

    public data object Info : NoticeSeverity() { override val value: String = "info" }
    public data object Warning : NoticeSeverity() { override val value: String = "warning" }
    public data object Error : NoticeSeverity() { override val value: String = "error" }
    public data class Unknown(override val value: String) : NoticeSeverity()

    public companion object {
        public fun extension(value: String): Unknown {
            require(value.startsWith('_')) {
                "Extension values must begin with '_'; values without the prefix are reserved for ACP (got '$value')"
            }
            return Unknown(value)
        }
    }
}

@OptIn(UnstableApi::class)
internal object NoticeSeveritySerializer : OpenStringEnumSerializer<NoticeSeverity>(
    serialName = "com.agentclientprotocol.model.v2.NoticeSeverity",
    knownValues = listOf(NoticeSeverity.Info, NoticeSeverity.Warning, NoticeSeverity.Error),
    wireValue = NoticeSeverity::value,
    unknown = NoticeSeverity::Unknown,
)

/**
 * A context compaction event.
 *
 * The first update for a [compactionId] fixes its timeline position. [summary], [error], and
 * [_meta] have patch semantics: omission leaves the existing value unchanged, `null` clears
 * it, and a concrete value replaces it.
 *
 * See protocol docs: [Session Compaction](https://agentclientprotocol.com/rfds/session-compaction)
 */
@UnstableApi
@Serializable(with = CompactionUpdateSerializer::class)
public data class CompactionUpdate(
    val compactionId: String,
    val status: CompactionStatus,
    val summary: MaybeUndefined<List<ContentBlock>> = MaybeUndefined.Undefined,
    val error: MaybeUndefined<String> = MaybeUndefined.Undefined,
    val _meta: MaybeUndefined<JsonElement> = MaybeUndefined.Undefined,
)

@OptIn(UnstableApi::class)
internal object CompactionUpdateSerializer : KSerializer<CompactionUpdate> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("com.agentclientprotocol.model.v2.CompactionUpdate")

    override fun serialize(encoder: Encoder, value: CompactionUpdate) {
        val jsonEncoder = encoder as JsonEncoder
        val json = jsonEncoder.json
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("compactionId", json.encodeToJsonElement(String.serializer(), value.compactionId))
                put("status", json.encodeToJsonElement(CompactionStatus.serializer(), value.status))
                putMaybeUndefined(json, "summary", value.summary, ListSerializer(ContentBlock.serializer()))
                putMaybeUndefined(json, "error", value.error, String.serializer())
                putMaybeUndefined(json, "_meta", value._meta, JsonElement.serializer())
            }
        )
    }

    override fun deserialize(decoder: Decoder): CompactionUpdate {
        val jsonDecoder = decoder as JsonDecoder
        val json = jsonDecoder.json
        val jsonObject = jsonDecoder.decodeJsonElement().jsonObject
        val compactionId = jsonObject["compactionId"]
            ?: throw SerializationException("Missing 'compactionId' in CompactionUpdate")
        val status = jsonObject["status"]
            ?: throw SerializationException("Missing 'status' in CompactionUpdate")
        return CompactionUpdate(
            compactionId = json.decodeFromJsonElement(String.serializer(), compactionId),
            status = json.decodeFromJsonElement(CompactionStatus.serializer(), status),
            summary = jsonObject.decodeMaybeUndefinedList(json, "summary", ContentBlock.serializer()),
            error = jsonObject.decodeMaybeUndefined(json, "error", String.serializer()),
            _meta = jsonObject.decodeMaybeUndefined(json, "_meta", JsonElement.serializer()),
        )
    }
}

/**
 * Status of a context compaction operation.
 *
 * This is an open enum: unrecognized string values deserialize to [Unknown] instead of
 * failing, so newer ACP variants and `_`-prefixed extensions degrade gracefully.
 */
@UnstableApi
@Serializable(with = CompactionStatusSerializer::class)
public sealed class CompactionStatus {
    public abstract val value: String

    /** The compaction is currently running. */
    public data object InProgress : CompactionStatus() { override val value: String = "in_progress" }

    /** The compaction finished successfully. */
    public data object Completed : CompactionStatus() { override val value: String = "completed" }

    /** The compaction failed. */
    public data object Failed : CompactionStatus() { override val value: String = "failed" }

    /** The compaction was cancelled. */
    public data object Cancelled : CompactionStatus() { override val value: String = "cancelled" }

    public data class Unknown(override val value: String) : CompactionStatus()
}

@OptIn(UnstableApi::class)
internal object CompactionStatusSerializer : OpenStringEnumSerializer<CompactionStatus>(
    serialName = "com.agentclientprotocol.model.v2.CompactionStatus",
    knownValues = listOf(
        CompactionStatus.InProgress,
        CompactionStatus.Completed,
        CompactionStatus.Failed,
        CompactionStatus.Cancelled,
    ),
    wireValue = CompactionStatus::value,
    unknown = CompactionStatus::Unknown,
)

/**
 * One [ContentBlock] appended to the compaction's retained summary.
 *
 * Summary chunks are only valid between the initial `in_progress` update and the terminal
 * update for the same [compactionId]. A later [CompactionUpdate] with a concrete [CompactionUpdate.summary]
 * replaces all accumulated chunk content.
 *
 * See protocol docs: [Session Compaction](https://agentclientprotocol.com/rfds/session-compaction)
 */
@UnstableApi
@Serializable
public data class CompactionSummaryChunk(
    val compactionId: String,
    val content: ContentBlock,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Different types of updates that can be sent during session processing.
 *
 * These updates provide real-time feedback about the agent's progress. Each variant wraps
 * its payload, whose fields are flattened alongside the `sessionUpdate` discriminator on
 * the wire.
 *
 * This is an open tagged union: an unrecognized `sessionUpdate` deserializes to [Unknown]
 * with the full raw JSON preserved, so newer ACP variants and `_`-prefixed extensions
 * degrade gracefully.
 *
 * Restructured from v1 in several ways:
 * - v1's separate `tool_call` and `tool_call_update` collapse into [ToolCallUpdate].
 * - Message content can now be sent as a whole ([UserMessage], [AgentMessage],
 *   [AgentThought]) rather than only as chunks.
 * - [StateUpdate] replaces reporting a turn's outcome through the prompt response.
 * - Plans are identified by ID and can be removed.
 * - [TerminalUpdate] and [TerminalOutputChunk] report agent-owned terminal output for
 *   display, replacing v1's client-executed terminal methods.
 *
 * See protocol docs: [Agent Reports Output](https://agentclientprotocol.com/protocol/v2/prompt-turn#3-agent-reports-output)
 */
@UnstableApi
@Serializable(with = SessionUpdateSerializer::class)
public sealed class SessionUpdate {
    /**
     * A chunk of the user's message being streamed.
     */
    public data class UserMessageChunk(val chunk: ContentChunk) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "user_message_chunk"
        }
    }

    /**
     * A complete or partial upsert of the user's message.
     */
    public data class UserMessage(val message: UserMessagePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "user_message"
        }
    }

    /**
     * A chunk of the agent's response being streamed.
     */
    public data class AgentMessageChunk(val chunk: ContentChunk) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "agent_message_chunk"
        }
    }

    /**
     * A complete or partial upsert of the agent's message.
     */
    public data class AgentMessage(val message: AgentMessagePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "agent_message"
        }
    }

    /**
     * A chunk of the agent's internal reasoning being streamed.
     */
    public data class AgentThoughtChunk(val chunk: ContentChunk) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "agent_thought_chunk"
        }
    }

    /**
     * A complete or partial upsert of the agent's internal reasoning.
     */
    public data class AgentThought(val thought: AgentThoughtPayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "agent_thought"
        }
    }

    /**
     * The session's requested history replay has ended.
     */
    public data class ReplayComplete(val complete: ReplayCompletePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "replay_complete"
        }
    }

    /**
     * The agent's session state has changed.
     */
    public data class StateUpdate(val state: StateUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "state_update"
        }
    }

    /**
     * A chunk of tool call content, appended to the tool call's current content.
     */
    public data class ToolCallContentChunk(val chunk: ToolCallContentChunkPayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "tool_call_content_chunk"
        }
    }

    /**
     * A tool call was created or changed.
     */
    public data class ToolCallUpdate(val update: ToolCallUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "tool_call_update"
        }
    }

    /**
     * An agent-owned terminal was created or its stored state changed.
     *
     * The payload has patch semantics, and a concrete
     * [TerminalUpdatePayload.output] replaces the terminal's stored bytes outright.
     */
    public data class TerminalUpdate(val update: TerminalUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "terminal_update"
        }
    }

    /**
     * Bytes appended to an agent-owned terminal's output.
     */
    public data class TerminalOutputChunk(val chunk: TerminalOutputChunkPayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "terminal_output_chunk"
        }
    }

    /**
     * A plan's content changed.
     */
    public data class PlanUpdate(val update: PlanUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "plan_update"
        }
    }

    /**
     * **UNSTABLE**
     *
     * This capability is not part of the spec yet, and may be removed or changed at any point.
     *
     * A plan was removed.
     */
    public data class PlanRemoved(val removed: PlanRemovedPayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "plan_removed"
        }
    }

    /**
     * Available commands are ready or have changed.
     */
    public data class AvailableCommandsUpdate(val update: AvailableCommandsUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "available_commands_update"
        }
    }

    /**
     * Session configuration options have been updated.
     */
    public data class ConfigOptionUpdate(val update: ConfigOptionUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "config_option_update"
        }
    }

    /**
     * Session metadata has been updated.
     */
    public data class SessionInfoUpdate(val update: SessionInfoUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "session_info_update"
        }
    }

    /**
     * Context window and cost usage has been updated.
     */
    public data class UsageUpdate(val update: UsageUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "usage_update"
        }
    }

    /**
     * A live advisory notice from the agent.
     *
     * Clients may ignore this update. It MUST NOT carry information required for protocol
     * correctness or user action.
     *
     * See protocol docs: [Session Notices](https://agentclientprotocol.com/rfds/session-notices)
     */
    public data class Notice(val notice: NoticePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "notice"
        }
    }

    /**
     * A context compaction event.
     *
     * See protocol docs: [Session Compaction](https://agentclientprotocol.com/rfds/session-compaction)
     */
    public data class CompactionUpdate(val update: CompactionUpdatePayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "compaction_update"
        }
    }

    /**
     * One content block appended to a compaction's retained summary.
     *
     * See protocol docs: [Session Compaction](https://agentclientprotocol.com/rfds/session-compaction)
     */
    public data class CompactionSummaryChunk(val chunk: CompactionSummaryChunkPayload) : SessionUpdate() {
        internal companion object {
            internal const val DISCRIMINATOR: String = "compaction_summary_chunk"
        }
    }

    /**
     * Custom or future session update.
     *
     * [rawJson] holds the complete payload as received (including the discriminator), so
     * re-serializing emits it byte-identically. Clients that do not understand this update
     * SHOULD preserve it when storing, replaying, proxying, or forwarding session history,
     * and otherwise ignore it.
     */
    public data class Unknown(val sessionUpdate: String, val rawJson: JsonObject) : SessionUpdate()
}

/**
 * Adapts a payload serializer to the [SessionUpdate] variant that wraps it.
 *
 * Variants carry their payload rather than duplicating its fields, but the wire form
 * flattens the payload next to the `sessionUpdate` discriminator, so the wrapper must
 * serialize as the payload itself.
 */
@OptIn(UnstableApi::class)
private class SessionUpdateVariantSerializer<P, V : SessionUpdate>(
    variantName: String,
    private val payload: KSerializer<P>,
    private val wrap: (P) -> V,
    private val unwrap: (V) -> P,
) : KSerializer<V> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("com.agentclientprotocol.model.v2.SessionUpdate.$variantName")

    override fun serialize(encoder: Encoder, value: V) {
        val jsonEncoder = encoder as JsonEncoder
        jsonEncoder.encodeJsonElement(jsonEncoder.json.encodeToJsonElement(payload, unwrap(value)))
    }

    override fun deserialize(decoder: Decoder): V {
        val jsonDecoder = decoder as JsonDecoder
        return wrap(jsonDecoder.json.decodeFromJsonElement(payload, jsonDecoder.decodeJsonElement()))
    }
}

@OptIn(UnstableApi::class)
internal object SessionUpdateSerializer : OpenTaggedUnionSerializer<SessionUpdate>(
    serialName = "com.agentclientprotocol.model.v2.SessionUpdate",
    discriminatorKey = "sessionUpdate",
    known = mapOf(
        SessionUpdate.UserMessageChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "UserMessageChunk", ContentChunk.serializer(),
            SessionUpdate::UserMessageChunk, SessionUpdate.UserMessageChunk::chunk,
        ),
        SessionUpdate.UserMessage.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "UserMessage", UserMessagePayload.serializer(),
            SessionUpdate::UserMessage, SessionUpdate.UserMessage::message,
        ),
        SessionUpdate.AgentMessageChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "AgentMessageChunk", ContentChunk.serializer(),
            SessionUpdate::AgentMessageChunk, SessionUpdate.AgentMessageChunk::chunk,
        ),
        SessionUpdate.AgentMessage.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "AgentMessage", AgentMessagePayload.serializer(),
            SessionUpdate::AgentMessage, SessionUpdate.AgentMessage::message,
        ),
        SessionUpdate.AgentThoughtChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "AgentThoughtChunk", ContentChunk.serializer(),
            SessionUpdate::AgentThoughtChunk, SessionUpdate.AgentThoughtChunk::chunk,
        ),
        SessionUpdate.AgentThought.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "AgentThought", AgentThoughtPayload.serializer(),
            SessionUpdate::AgentThought, SessionUpdate.AgentThought::thought,
        ),
        SessionUpdate.ReplayComplete.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "ReplayComplete", ReplayCompletePayload.serializer(),
            SessionUpdate::ReplayComplete, SessionUpdate.ReplayComplete::complete,
        ),
        SessionUpdate.StateUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "StateUpdate", StateUpdatePayload.serializer(),
            SessionUpdate::StateUpdate, SessionUpdate.StateUpdate::state,
        ),
        SessionUpdate.ToolCallContentChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "ToolCallContentChunk", ToolCallContentChunkPayload.serializer(),
            SessionUpdate::ToolCallContentChunk, SessionUpdate.ToolCallContentChunk::chunk,
        ),
        SessionUpdate.ToolCallUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "ToolCallUpdate", ToolCallUpdatePayload.serializer(),
            SessionUpdate::ToolCallUpdate, SessionUpdate.ToolCallUpdate::update,
        ),
        SessionUpdate.TerminalUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "TerminalUpdate", TerminalUpdatePayload.serializer(),
            SessionUpdate::TerminalUpdate, SessionUpdate.TerminalUpdate::update,
        ),
        SessionUpdate.TerminalOutputChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "TerminalOutputChunk", TerminalOutputChunkPayload.serializer(),
            SessionUpdate::TerminalOutputChunk, SessionUpdate.TerminalOutputChunk::chunk,
        ),
        SessionUpdate.PlanUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "PlanUpdate", PlanUpdatePayload.serializer(),
            SessionUpdate::PlanUpdate, SessionUpdate.PlanUpdate::update,
        ),
        SessionUpdate.PlanRemoved.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "PlanRemoved", PlanRemovedPayload.serializer(),
            SessionUpdate::PlanRemoved, SessionUpdate.PlanRemoved::removed,
        ),
        SessionUpdate.AvailableCommandsUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "AvailableCommandsUpdate", AvailableCommandsUpdatePayload.serializer(),
            SessionUpdate::AvailableCommandsUpdate, SessionUpdate.AvailableCommandsUpdate::update,
        ),
        SessionUpdate.ConfigOptionUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "ConfigOptionUpdate", ConfigOptionUpdatePayload.serializer(),
            SessionUpdate::ConfigOptionUpdate, SessionUpdate.ConfigOptionUpdate::update,
        ),
        SessionUpdate.SessionInfoUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "SessionInfoUpdate", SessionInfoUpdatePayload.serializer(),
            SessionUpdate::SessionInfoUpdate, SessionUpdate.SessionInfoUpdate::update,
        ),
        SessionUpdate.UsageUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "UsageUpdate", UsageUpdatePayload.serializer(),
            SessionUpdate::UsageUpdate, SessionUpdate.UsageUpdate::update,
        ),
        SessionUpdate.Notice.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "Notice", NoticePayload.serializer(),
            SessionUpdate::Notice, SessionUpdate.Notice::notice,
        ),
        SessionUpdate.CompactionUpdate.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "CompactionUpdate", CompactionUpdatePayload.serializer(),
            SessionUpdate::CompactionUpdate, SessionUpdate.CompactionUpdate::update,
        ),
        SessionUpdate.CompactionSummaryChunk.DISCRIMINATOR to SessionUpdateVariantSerializer(
            "CompactionSummaryChunk", CompactionSummaryChunkPayload.serializer(),
            SessionUpdate::CompactionSummaryChunk, SessionUpdate.CompactionSummaryChunk::chunk,
        ),
    ),
    discriminator = { value ->
        when (value) {
            is SessionUpdate.UserMessageChunk -> SessionUpdate.UserMessageChunk.DISCRIMINATOR
            is SessionUpdate.UserMessage -> SessionUpdate.UserMessage.DISCRIMINATOR
            is SessionUpdate.AgentMessageChunk -> SessionUpdate.AgentMessageChunk.DISCRIMINATOR
            is SessionUpdate.AgentMessage -> SessionUpdate.AgentMessage.DISCRIMINATOR
            is SessionUpdate.AgentThoughtChunk -> SessionUpdate.AgentThoughtChunk.DISCRIMINATOR
            is SessionUpdate.AgentThought -> SessionUpdate.AgentThought.DISCRIMINATOR
            is SessionUpdate.ReplayComplete -> SessionUpdate.ReplayComplete.DISCRIMINATOR
            is SessionUpdate.StateUpdate -> SessionUpdate.StateUpdate.DISCRIMINATOR
            is SessionUpdate.ToolCallContentChunk -> SessionUpdate.ToolCallContentChunk.DISCRIMINATOR
            is SessionUpdate.ToolCallUpdate -> SessionUpdate.ToolCallUpdate.DISCRIMINATOR
            is SessionUpdate.TerminalUpdate -> SessionUpdate.TerminalUpdate.DISCRIMINATOR
            is SessionUpdate.TerminalOutputChunk -> SessionUpdate.TerminalOutputChunk.DISCRIMINATOR
            is SessionUpdate.PlanUpdate -> SessionUpdate.PlanUpdate.DISCRIMINATOR
            is SessionUpdate.PlanRemoved -> SessionUpdate.PlanRemoved.DISCRIMINATOR
            is SessionUpdate.AvailableCommandsUpdate -> SessionUpdate.AvailableCommandsUpdate.DISCRIMINATOR
            is SessionUpdate.ConfigOptionUpdate -> SessionUpdate.ConfigOptionUpdate.DISCRIMINATOR
            is SessionUpdate.SessionInfoUpdate -> SessionUpdate.SessionInfoUpdate.DISCRIMINATOR
            is SessionUpdate.UsageUpdate -> SessionUpdate.UsageUpdate.DISCRIMINATOR
            is SessionUpdate.Notice -> SessionUpdate.Notice.DISCRIMINATOR
            is SessionUpdate.CompactionUpdate -> SessionUpdate.CompactionUpdate.DISCRIMINATOR
            is SessionUpdate.CompactionSummaryChunk -> SessionUpdate.CompactionSummaryChunk.DISCRIMINATOR
            is SessionUpdate.Unknown -> value.sessionUpdate
        }
    },
    unknown = SessionUpdate::Unknown,
    rawJson = { (it as? SessionUpdate.Unknown)?.rawJson },
)
