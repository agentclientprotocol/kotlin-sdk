@file:Suppress("unused")

package com.agentclientprotocol.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The agent's authentication state: whether the user needs to sign in before the agent can start a session.
 *
 * This is an open enum: an unrecognized string decodes to [Other]. Clients must treat a value they do not recognize
 * as [Unknown].
 *
 * See protocol docs: [States](https://agentclientprotocol.com/protocol/v1/authentication#states)
 */
@Serializable(with = AuthStateSerializer::class)
public sealed class AuthState {
    /**
     * Wire-format string for this state.
     */
    public abstract val value: String

    /**
     * Credentials are configured. This does not guarantee that they are valid.
     */
    public data object Authenticated : AuthState() {
        override val value: String = "authenticated"
    }

    /**
     * The user needs to sign in, for example because credentials are missing, expired or known to be invalid.
     */
    public data object Unauthenticated : AuthState() {
        override val value: String = "unauthenticated"
    }

    /**
     * No authentication is needed, for example because the agent uses a local model.
     */
    public data object NotRequired : AuthState() {
        override val value: String = "not_required"
    }

    /**
     * The agent cannot tell whether the user needs to sign in.
     */
    public data object Unknown : AuthState() {
        override val value: String = "unknown"
    }

    /**
     * A state this SDK does not model, including `_`-prefixed extensions. Clients must treat a value they do not
     * recognize as [Unknown].
     *
     * @property value wire-format string for this state
     */
    public data class Other(override val value: String) : AuthState()

    public companion object {
        /**
         * Creates an implementation-specific extension state.
         *
         * Extension values must begin with `_`; all other values are reserved for ACP, including future states.
         *
         * @throws IllegalArgumentException if [value] does not begin with `_`
         */
        public fun extension(value: String): Other {
            require(value.startsWith('_')) {
                "Extension values must begin with '_'; values without the prefix are reserved for ACP (got '$value')"
            }
            return Other(value)
        }
    }
}

/**
 * An account or credential the agent has configured, such as a signed-in user account or an API key.
 *
 * All fields are for display only. Agents must not put secrets in any field, clients must not use the fields as
 * stable account identifiers, and clients should not log or forward [name], [email] or [organization].
 *
 * Malformed optional fields decode as `null`.
 *
 * See protocol docs: [Accounts](https://agentclientprotocol.com/protocol/v1/authentication#accounts)
 *
 * @property label short display label for the account or credential
 * @property description short description shown with the label, such as the credential source; agents must not put
 *   credentials in it
 * @property active whether the agent currently uses this account
 * @property name display name of the user
 * @property email email address of the user
 * @property organization organization the account belongs to
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable(with = AuthAccountSerializer::class)
public data class AuthAccount(
    val label: String,
    val description: String? = null,
    val active: Boolean? = null,
    val name: String? = null,
    val email: String? = null,
    val organization: String? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * Request parameters for the `auth/status` method in V1 and V2.
 *
 * Clients must not call `auth/status` unless the agent advertises it:
 * - V1: [agentCapabilities.auth.status][AgentAuthCapabilities.status]
 * - V2: [capabilities.auth.status][com.agentclientprotocol.model.v2.AgentAuthCapabilities.status]
 *
 * Agents must not change any state when they handle it and must not reject it as requiring authentication.
 *
 * See protocol docs: [Querying the status](https://agentclientprotocol.com/protocol/v1/authentication#querying-the-status)
 *
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable
public data class AuthStatusRequest(
    @Serializable(with = LenientMetaSerializer::class)
    override val _meta: JsonElement? = null
) : AcpRequest

/**
 * Response to the `auth/status` method in V1 and V2.
 *
 * Invalid entries in [accounts] are skipped during deserialization.
 *
 * @property state whether the agent can start a session without the user signing in first
 * @property accounts accounts or credentials the agent has configured
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable(with = AuthStatusResponseSerializer::class)
public data class AuthStatusResponse(
    val state: AuthState,
    val accounts: List<AuthAccount> = emptyList(),
    override val _meta: JsonElement? = null,
) : AcpResponse

/**
 * Notification sent by the agent when its authentication status changes, in V1 and V2.
 *
 * Each notification is a complete snapshot that replaces the status the client holds for the whole connection.
 * Agents send it only after advertising V1 [agentCapabilities.auth.status][AgentAuthCapabilities.status] or
 * V2 [capabilities.auth.status][com.agentclientprotocol.model.v2.AgentAuthCapabilities.status].
 * Store the snapshot before suspending in the handler to preserve wire order.
 *
 * Invalid entries in [accounts] are skipped during deserialization.
 *
 * @property state whether the agent can start a session without the user signing in first
 * @property accounts accounts or credentials the agent has configured
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@Serializable(with = AuthStatusUpdateNotificationSerializer::class)
public data class AuthStatusUpdateNotification(
    val state: AuthState,
    val accounts: List<AuthAccount> = emptyList(),
    override val _meta: JsonElement? = null,
) : AcpNotification

// === Serializers ===

internal object AuthStateSerializer : OpenStringEnumSerializer<AuthState>(
    serialName = "com.agentclientprotocol.model.AuthState",
    knownValues = listOf(AuthState.Authenticated, AuthState.Unauthenticated, AuthState.NotRequired, AuthState.Unknown),
    wireValue = AuthState::value,
    unknown = AuthState::Other,
)

internal object AuthAccountSerializer : JsonObjectSerializer<AuthAccount>(
    "com.agentclientprotocol.model.AuthAccount",
) {
    override fun decode(json: Json, obj: JsonObject): AuthAccount =
        AuthAccount(
            label = obj["label"].stringOrNull()
                ?: throw SerializationException("Missing or invalid 'label' in AuthAccount"),
            description = obj["description"].stringOrNull(),
            active = obj["active"].booleanOrNullStrict(),
            name = obj["name"].stringOrNull(),
            email = obj["email"].stringOrNull(),
            organization = obj["organization"].stringOrNull(),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: AuthAccount): JsonObject = buildJsonObject {
        put("label", JsonPrimitive(value.label))
        value.description?.let { put("description", JsonPrimitive(it)) }
        value.active?.let { put("active", JsonPrimitive(it)) }
        value.name?.let { put("name", JsonPrimitive(it)) }
        value.email?.let { put("email", JsonPrimitive(it)) }
        value.organization?.let { put("organization", JsonPrimitive(it)) }
        value._meta?.let { put("_meta", it) }
    }
}

internal object AuthStatusResponseSerializer : JsonObjectSerializer<AuthStatusResponse>(
    "com.agentclientprotocol.model.AuthStatusResponse",
) {
    override fun decode(json: Json, obj: JsonObject): AuthStatusResponse =
        AuthStatusResponse(
            state = obj.decodeAuthState(json, descriptor.serialName),
            accounts = obj.decodeAuthAccounts(json),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: AuthStatusResponse): JsonObject =
        encodeAuthStatus(json, value.state, value.accounts, value._meta)
}

internal object AuthStatusUpdateNotificationSerializer : JsonObjectSerializer<AuthStatusUpdateNotification>(
    "com.agentclientprotocol.model.AuthStatusUpdateNotification",
) {
    override fun decode(json: Json, obj: JsonObject): AuthStatusUpdateNotification =
        AuthStatusUpdateNotification(
            state = obj.decodeAuthState(json, descriptor.serialName),
            accounts = obj.decodeAuthAccounts(json),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: AuthStatusUpdateNotification): JsonObject =
        encodeAuthStatus(json, value.state, value.accounts, value._meta)
}

private fun JsonObject.decodeAuthState(json: Json, serialName: String): AuthState {
    val element = this["state"] ?: throw SerializationException("Missing 'state' in $serialName")
    return json.decodeFromJsonElement(AuthState.serializer(), element)
}

private fun JsonObject.decodeAuthAccounts(json: Json): List<AuthAccount> =
    (this["accounts"] as? JsonArray)?.decodeSkippingInvalid(json, AuthAccount.serializer()) ?: emptyList()

private fun encodeAuthStatus(json: Json, state: AuthState, accounts: List<AuthAccount>, meta: JsonElement?): JsonObject =
    buildJsonObject {
        put("state", json.encodeToJsonElement(AuthState.serializer(), state))
        if (accounts.isNotEmpty()) {
            put("accounts", JsonArray(accounts.map { json.encodeToJsonElement(AuthAccount.serializer(), it) }))
        }
        meta?.let { put("_meta", it) }
    }
