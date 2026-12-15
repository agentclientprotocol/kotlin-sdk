@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.client.v2.Client as V2Client
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.JsonRpcError
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcMessage
import com.agentclientprotocol.rpc.JsonRpcNotification
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.rpc.MethodName
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

internal fun withV1CapabilityQueryClient(
    capabilities: JsonObject,
    method: String,
    responseForQuery: (Int) -> JsonElement,
    queryImplemented: Boolean = true,
    initialize: Boolean = true,
    quotaStatusUpdateHandler: QuotaStatusUpdateHandler? = null,
    block: suspend (Client, CapabilityQueryTransport) -> Unit,
) = withCapabilityQueryProtocol(
    initialization = buildJsonObject {
        put("protocolVersion", 1)
        put("agentCapabilities", capabilities)
    },
    method = method,
    responseForQuery = responseForQuery,
    queryImplemented = queryImplemented,
) { protocol, transport ->
    val client = Client(protocol, quotaStatusUpdateHandler = quotaStatusUpdateHandler)
    if (initialize) client.initialize(ClientInfo())
    block(client, transport)
}

internal fun withV2CapabilityQueryClient(
    capabilities: JsonObject,
    method: String,
    responseForQuery: (Int) -> JsonElement,
    queryImplemented: Boolean = true,
    initialize: Boolean = true,
    quotaStatusUpdateHandler: QuotaStatusUpdateHandler? = null,
    block: suspend (V2Client, CapabilityQueryTransport) -> Unit,
) = withCapabilityQueryProtocol(
    initialization = buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION_V2)
        put("info", buildJsonObject {
            put("name", "agent")
            put("version", "1")
        })
        put("capabilities", capabilities)
    },
    method = method,
    responseForQuery = responseForQuery,
    queryImplemented = queryImplemented,
) { protocol, transport ->
    val client = V2Client(protocol, quotaStatusUpdateHandler = quotaStatusUpdateHandler)
    if (initialize) client.initialize(V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1")))
    block(client, transport)
}

private fun withCapabilityQueryProtocol(
    initialization: JsonElement,
    method: String,
    responseForQuery: (Int) -> JsonElement,
    queryImplemented: Boolean,
    block: suspend (Protocol, CapabilityQueryTransport) -> Unit,
) = runBlocking {
    val transport = CapabilityQueryTransport(initialization, method, responseForQuery, queryImplemented)
    val protocol = Protocol(this, transport)
    protocol.start()
    try {
        withTimeout(10.seconds) { block(protocol, transport) }
    } finally {
        protocol.close()
    }
}

internal class CapabilityQueryTransport(
    private val initialization: JsonElement,
    private val method: String,
    private val responseForQuery: (Int) -> JsonElement,
    private val queryImplemented: Boolean,
) : BaseTransport() {
    val sent = mutableListOf<JsonRpcMessage>()
    val requests: List<JsonRpcRequest> get() = sent.filterIsInstance<JsonRpcRequest>()
    private var queryCount: Int = 0

    override fun start() {
        _state.value = Transport.State.STARTED
    }

    override fun close() {
        _state.value = Transport.State.CLOSED
        fireClose()
    }

    fun deliverNotification(method: String, params: JsonElement) {
        fireFrame(TransportFrame.Single(JsonRpcNotification(MethodName(method), params)))
    }

    fun deliverQuotaUpdate(poolId: String = "plan") {
        deliverNotification(
            "quota/status_update",
            buildJsonObject {
                put(
                    "pools",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("poolId", poolId)
                                put("meters", JsonArray(emptyList()))
                            }
                        )
                    ),
                )
            },
        )
    }

    override fun send(frame: TransportFrame) {
        val request = (frame as TransportFrame.Single).message as JsonRpcRequest
        sent += request
        val response = when (request.method.name) {
            "initialize" -> JsonRpcSuccessResponse(request.id, initialization)
            method -> if (queryImplemented) {
                JsonRpcSuccessResponse(request.id, responseForQuery(++queryCount))
            } else {
                JsonRpcErrorResponse(
                    request.id,
                    JsonRpcError(
                        JsonRpcErrorCode.METHOD_NOT_FOUND.code,
                        "$method is not implemented",
                        buildJsonObject { put("method", method) },
                    ),
                )
            }
            else -> error("Unexpected method ${request.method.name}")
        }
        fireFrame(TransportFrame.Single(response))
    }
}

internal fun capabilityQueryErrorData(method: String): JsonElement =
    buildJsonObject { put("method", method) }