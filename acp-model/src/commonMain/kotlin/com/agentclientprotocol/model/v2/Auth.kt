@file:Suppress("unused")

package com.agentclientprotocol.model.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AcpRequest
import com.agentclientprotocol.model.AcpResponse
import com.agentclientprotocol.model.AuthAccount
import com.agentclientprotocol.model.AuthMethodId
import com.agentclientprotocol.model.AuthState
import com.agentclientprotocol.model.JsonObjectSerializer
import com.agentclientprotocol.model.LenientMetaSerializer
import com.agentclientprotocol.model.decodeAuthAccounts
import com.agentclientprotocol.model.decodeAuthState
import com.agentclientprotocol.model.encodeAuthStatus
import com.agentclientprotocol.model.lenientMeta
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Request parameters for the v2 `auth/login` method.
 *
 * v2 splits v1's single `authenticate` into `auth/login` and `auth/logout`. Populating `authMethods` in the
 * initialize response obliges an agent to implement both; when it is empty, clients MUST NOT call either.
 */
@UnstableApi
@Serializable
public data class LoginAuthRequest(
    val methodId: AuthMethodId,
    override val _meta: JsonElement? = null
) : AcpRequest

/** Response to the v2 `auth/login` method. */
@UnstableApi
@Serializable
public data class LoginAuthResponse(
    override val _meta: JsonElement? = null
) : AcpResponse

/** Request parameters for the v2 `auth/logout` method. */
@UnstableApi
@Serializable
public data class LogoutAuthRequest(
    override val _meta: JsonElement? = null
) : AcpRequest

/** Response to the v2 `auth/logout` method. */
@UnstableApi
@Serializable
public data class LogoutAuthResponse(
    override val _meta: JsonElement? = null
) : AcpResponse

/**
 * Request parameters for the v2 `auth/status` method.
 *
 * Clients must not call it unless the agent advertises [AgentAuthCapabilities.status].
 *
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable
public data class StatusAuthRequest(
    @Serializable(with = LenientMetaSerializer::class)
    override val _meta: JsonElement? = null
) : AcpRequest

/**
 * Response to the v2 `auth/status` method. It has the same shape as v1's
 * [AuthStatusResponse][com.agentclientprotocol.model.AuthStatusResponse].
 *
 * Invalid entries in [accounts] are skipped during deserialization.
 *
 * @property state whether the agent can start a session without the user signing in first
 * @property accounts accounts or credentials the agent has configured
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = StatusAuthResponseSerializer::class)
public data class StatusAuthResponse(
    val state: AuthState,
    val accounts: List<AuthAccount> = emptyList(),
    override val _meta: JsonElement? = null
) : AcpResponse

@OptIn(UnstableApi::class)
internal object StatusAuthResponseSerializer : JsonObjectSerializer<StatusAuthResponse>(
    "com.agentclientprotocol.model.v2.StatusAuthResponse",
) {
    override fun decode(json: Json, obj: JsonObject): StatusAuthResponse =
        StatusAuthResponse(
            state = obj.decodeAuthState(json, descriptor.serialName),
            accounts = obj.decodeAuthAccounts(json),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: StatusAuthResponse): JsonObject =
        encodeAuthStatus(json, value.state, value.accounts, value._meta)
}
