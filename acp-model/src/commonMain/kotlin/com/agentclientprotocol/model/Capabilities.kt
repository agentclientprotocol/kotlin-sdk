@file:Suppress("unused")
@file:OptIn(ExperimentalSerializationApi::class)

package com.agentclientprotocol.model

import com.agentclientprotocol.annotations.UnstableApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * File system capabilities that a client may support.
 *
 * See protocol docs: [FileSystem](https://agentclientprotocol.com/protocol/initialization#filesystem)
 */
@Serializable
public data class FileSystemCapability(
    @EncodeDefault val readTextFile: Boolean = false,
    @EncodeDefault val writeTextFile: Boolean = false,
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Prompt capabilities supported by the agent in `session/prompt` requests.
 *
 * Baseline agent functionality requires support for text and resource links in prompt requests.
 * Other variants must be explicitly opted in to.
 *
 * See protocol docs: [Prompt Capabilities](https://agentclientprotocol.com/protocol/initialization#prompt-capabilities)
 */
@Serializable
public data class PromptCapabilities(
    @EncodeDefault val audio: Boolean = false,
    @EncodeDefault val image: Boolean = false,
    @EncodeDefault val embeddedContext: Boolean = false,
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Authentication capabilities supported by the client.
 *
 * Advertised during initialization to inform the agent which authentication
 * method types the client can handle. This governs opt-in types that require
 * additional client-side support.
 */
@UnstableApi
@Serializable
public data class AuthCapabilities(
    override val _meta: JsonElement? = null
): AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Plan capabilities supported by the client.
 *
 * When present, signals that the client supports `plan_update` and `plan_removed`
 * session update types. When absent, the agent must fall back to the existing
 * `plan` session update type.
 */
@UnstableApi
@Serializable
public data class PlanCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Capabilities for boolean session configuration options.
 *
 * Supplying `{}` means the client supports boolean session configuration options.
 */
@Serializable(with = BooleanConfigOptionCapabilitiesSerializer::class)
public data class BooleanConfigOptionCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Session configuration option capabilities supported by the client.
 */
@Serializable(with = SessionConfigOptionsCapabilitiesSerializer::class)
public data class SessionConfigOptionsCapabilities(
    val boolean: BooleanConfigOptionCapabilities? = null,
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Session-related capabilities supported by the client.
 */
@Serializable(with = ClientSessionCapabilitiesSerializer::class)
public data class ClientSessionCapabilities(
    val configOptions: SessionConfigOptionsCapabilities? = null,
    override val _meta: JsonElement? = null
) : AcpWithMeta

internal object BooleanConfigOptionCapabilitiesSerializer : JsonObjectSerializer<BooleanConfigOptionCapabilities>(
    "com.agentclientprotocol.model.BooleanConfigOptionCapabilities",
) {
    override fun decode(json: Json, obj: JsonObject): BooleanConfigOptionCapabilities =
        BooleanConfigOptionCapabilities(_meta = obj.lenientMeta())

    override fun encode(json: Json, value: BooleanConfigOptionCapabilities): JsonObject = buildJsonObject {
        value._meta?.let { put("_meta", it) }
    }
}

internal object SessionConfigOptionsCapabilitiesSerializer : JsonObjectSerializer<SessionConfigOptionsCapabilities>(
    "com.agentclientprotocol.model.SessionConfigOptionsCapabilities",
) {
    override fun decode(json: Json, obj: JsonObject): SessionConfigOptionsCapabilities =
        SessionConfigOptionsCapabilities(
            boolean = obj.decodeOrNull(json, "boolean", BooleanConfigOptionCapabilities.serializer()),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: SessionConfigOptionsCapabilities): JsonObject = buildJsonObject {
        value.boolean?.let { put("boolean", json.encodeToJsonElement(BooleanConfigOptionCapabilities.serializer(), it)) }
        value._meta?.let { put("_meta", it) }
    }
}

internal object ClientSessionCapabilitiesSerializer : JsonObjectSerializer<ClientSessionCapabilities>(
    "com.agentclientprotocol.model.ClientSessionCapabilities",
) {
    override fun decode(json: Json, obj: JsonObject): ClientSessionCapabilities =
        ClientSessionCapabilities(
            configOptions = obj.decodeOrNull(json, "configOptions", SessionConfigOptionsCapabilities.serializer()),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: ClientSessionCapabilities): JsonObject = buildJsonObject {
        value.configOptions?.let {
            put("configOptions", json.encodeToJsonElement(SessionConfigOptionsCapabilities.serializer(), it))
        }
        value._meta?.let { put("_meta", it) }
    }
}

internal object LenientClientSessionCapabilitiesSerializer : LenientObjectSerializer<ClientSessionCapabilities>(
    ClientSessionCapabilities.serializer(),
)

/**
 * Capabilities supported by the client.
 *
 * Advertised during initialization to inform the agent about
 * available features and methods.
 *
 * See protocol docs: [Client Capabilities](https://agentclientprotocol.com/protocol/initialization#client-capabilities)
 */
@Serializable
@OptIn(UnstableApi::class)
public data class ClientCapabilities(
    @EncodeDefault val fs: FileSystemCapability? = null,
    @EncodeDefault val terminal: Boolean = false,
    @property:UnstableApi
    val planCapabilities: PlanCapabilities? = null,
    @property:UnstableApi
    @EncodeDefault val auth: AuthCapabilities? = null,
    @property:UnstableApi
    val nes: ClientNesCapabilities? = null,
    @property:UnstableApi
    val positionEncodings: List<PositionEncodingKind>? = null,
    @property:UnstableApi
    val elicitation: ElicitationCapabilities? = null,
    @Serializable(with = LenientClientSessionCapabilitiesSerializer::class)
    val session: ClientSessionCapabilities? = null,
    override val _meta: JsonElement? = null,
    @Serializable(with = LenientSubagentCapabilitiesSerializer::class)
    val subagents: SubagentCapabilities? = null,
) : AcpCapabilities, AcpWithMeta

/**
 * MCP capabilities supported by the agent
 */
@Serializable
public data class McpCapabilities(
    @EncodeDefault val http: Boolean = false,
    @EncodeDefault val sse: Boolean = false,
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Capabilities for forking sessions.
 */
@UnstableApi
@Serializable
public data class SessionForkCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Capabilities for listing sessions.
 */
@UnstableApi
@Serializable
public data class SessionListCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Capabilities for resuming sessions.
 */
@UnstableApi
@Serializable
public data class SessionResumeCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Capabilities for deleting sessions from history.
 *
 * By supplying `{}` it means that the agent supports the `session/delete` method.
 */
@Serializable
public data class SessionDeleteCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Capabilities for the `session/close` method.
 *
 * By supplying `{}` it means that the agent supports closing of sessions.
 */
@Serializable
public data class SessionCloseCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Capabilities for additional session directories support.
 *
 * By supplying `{}` it means that the agent supports the `additionalDirectories` field
 * on session lifecycle requests.
 */
@UnstableApi
@Serializable
public data class SessionAdditionalDirectoriesCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Capabilities for the `session/options` method and initial `configOptions` on session setup.
 *
 * Supplying `{}` means the agent supports `session/options` and accepts initial config option
 * values on session setup requests.
 */
@UnstableApi
@Serializable
public data class SessionOptionsCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Session capabilities supported by the agent.
 */
@OptIn(UnstableApi::class)
@Serializable
public data class SessionCapabilities(
    val fork: SessionForkCapabilities? = null,
    val list: SessionListCapabilities? = null,
    val resume: SessionResumeCapabilities? = null,
    val delete: SessionDeleteCapabilities? = null,
    val close: SessionCloseCapabilities? = null,
    @property:UnstableApi
    val additionalDirectories: SessionAdditionalDirectoriesCapabilities? = null,
    @property:UnstableApi
    val options: SessionOptionsCapabilities? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Logout capabilities supported by the agent.
 *
 * By supplying `{}` it means that the agent supports the logout method.
 */
@Serializable
public data class LogoutCapabilities(
    @Serializable(with = LenientMetaSerializer::class)
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Authentication status capabilities supported by the agent.
 *
 * By supplying `{}` the agent advertises that it supports the `auth/status` method and can send
 * `auth/status_update` notifications.
 *
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable
public data class AuthStatusCapabilities(
    @Serializable(with = LenientMetaSerializer::class)
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Authentication-related capabilities supported by the agent.
 *
 * Malformed [logout] and [status] values decode as `null`.
 *
 * @property logout support for the `logout` method
 * @property status support for the `auth/status` method and `auth/status_update` notifications
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable
public data class AgentAuthCapabilities(
    @Serializable(with = LenientLogoutCapabilitiesSerializer::class)
    val logout: LogoutCapabilities? = null,
    @Serializable(with = LenientAuthStatusCapabilitiesSerializer::class)
    val status: AuthStatusCapabilities? = null,
    @Serializable(with = LenientMetaSerializer::class)
    override val _meta: JsonElement? = null
) : AcpWithMeta

internal object LenientLogoutCapabilitiesSerializer :
    LenientObjectSerializer<LogoutCapabilities>(LogoutCapabilities.serializer())

internal object LenientAuthStatusCapabilitiesSerializer :
    LenientObjectSerializer<AuthStatusCapabilities>(AuthStatusCapabilities.serializer())

/**
 * **UNSTABLE**
 *
 * This capability is not part of the spec yet, and may be removed or changed at any point.
 *
 * Provider configuration capabilities supported by the agent.
 *
 * By supplying `{}` it means that the agent supports provider configuration methods.
 */
@UnstableApi
@Serializable
public data class ProvidersCapabilities(
    override val _meta: JsonElement? = null
) : AcpWithMeta

/**
 * Capabilities supported by the agent.
 *
 * Advertised during initialization to inform the client about
 * available features and content types.
 *
 * See protocol docs: [Agent Capabilities](https://agentclientprotocol.com/protocol/initialization#agent-capabilities)
 */
@OptIn(UnstableApi::class)
@Serializable
public data class AgentCapabilities(
    @EncodeDefault val loadSession: Boolean = false,
    @EncodeDefault val promptCapabilities: PromptCapabilities = PromptCapabilities(),
    @EncodeDefault val mcpCapabilities: McpCapabilities = McpCapabilities(),
    @EncodeDefault val sessionCapabilities: SessionCapabilities = SessionCapabilities(),
    @EncodeDefault val auth: AgentAuthCapabilities = AgentAuthCapabilities(),
    @property:UnstableApi
    val nes: NesCapabilities? = null,
    @property:UnstableApi
    val positionEncoding: PositionEncodingKind? = null,
    @property:UnstableApi
    val providers: ProvidersCapabilities? = null,
    @property:UnstableApi
    @Serializable(with = LenientQuotaCapabilitiesSerializer::class)
    val quota: QuotaCapabilities? = null,
    override val _meta: JsonElement? = null
) : AcpCapabilities, AcpWithMeta
