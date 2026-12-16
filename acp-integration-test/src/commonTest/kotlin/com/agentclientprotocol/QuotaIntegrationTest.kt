@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.agent.AgentInfo
import com.agentclientprotocol.agent.AgentSession
import com.agentclientprotocol.agent.AgentSupport
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.client.ClientNegotiator
import com.agentclientprotocol.client.NegotiatedClient
import com.agentclientprotocol.client.V1ClientConfig
import com.agentclientprotocol.client.V2ClientConfig
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.framework.ProtocolDriver
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AcpRequest
import com.agentclientprotocol.model.AcpResponse
import com.agentclientprotocol.model.AgentCapabilities
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.LATEST_PROTOCOL_VERSION
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.QuotaCapabilities
import com.agentclientprotocol.model.QuotaMeter
import com.agentclientprotocol.model.QuotaMeterId
import com.agentclientprotocol.model.QuotaMeterStatus
import com.agentclientprotocol.model.QuotaPool
import com.agentclientprotocol.model.QuotaPoolId
import com.agentclientprotocol.model.QuotaPoolState
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.model.QuotaStatusUpdateNotification
import com.agentclientprotocol.model.v2.AgentCapabilities as V2AgentCapabilities
import com.agentclientprotocol.model.v2.SessionCapabilities as V2SessionCapabilities
import com.agentclientprotocol.protocol.JsonRpcCall
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.protocol.setNotificationHandler
import com.agentclientprotocol.protocol.setRequestHandler
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import com.agentclientprotocol.agent.v2.Agent as V2Agent
import com.agentclientprotocol.agent.v2.AgentInfo as V2AgentInfo
import com.agentclientprotocol.agent.v2.AgentSession as V2AgentSession
import com.agentclientprotocol.agent.v2.AgentSupport as V2AgentSupport
import com.agentclientprotocol.agent.v2.ClientOperations as V2ClientOperations
import com.agentclientprotocol.agent.v2.SessionCreationParameters as V2SessionCreationParameters
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo

abstract class QuotaIntegrationTest(protocolDriver: ProtocolDriver) : ProtocolDriver by protocolDriver {

    @Serializable
    private data class WireProbeRequest(
        val kind: String,
        override val _meta: JsonElement? = null,
    ) : AcpRequest

    @Serializable
    private data class WireProbeResponse(
        val ok: Boolean,
        override val _meta: JsonElement? = null,
    ) : AcpResponse

    private object WireProbeMethod : AcpMethod.AcpRequestResponseMethod<WireProbeRequest, WireProbeResponse>(
        "test/quota_probe",
        WireProbeRequest.serializer(),
        WireProbeResponse.serializer(),
    )

    private val quotaPool = QuotaPool(
        poolId = QuotaPoolId("credits"),
        label = "Credits",
        state = QuotaPoolState.Available,
        meters = listOf(
            QuotaMeter(
                meterId = QuotaMeterId("balance"),
                used = 10.0,
                limit = 100.0,
                remaining = 90.0,
                status = QuotaMeterStatus.Ok,
            )
        ),
    )

    @Test
    fun `jsonRpcException data survives wire round-trip in single and batch requests`() = testWithProtocols { clientProtocol, agentProtocol ->
        val quotaData = buildJsonObject {
            put("poolId", "credits")
            put("meterId", "balance")
        }
        val licenseData = buildJsonObject {
            put("reason", "license_blocked")
        }

        agentProtocol.setRequestHandler(WireProbeMethod) { request ->
            when (request.kind) {
                "quota" -> throw JsonRpcException(JsonRpcErrorCode.QUOTA_EXCEEDED.code, "Quota exceeded", quotaData)
                "license" -> throw JsonRpcException(JsonRpcErrorCode.AUTH_REQUIRED.code, "License blocked", licenseData)
                else -> WireProbeResponse(true)
            }
        }

        val quotaFailure = assertFailsWith<JsonRpcException> {
            WireProbeMethod(clientProtocol, WireProbeRequest("quota"))
        }
        assertEquals(JsonRpcErrorCode.QUOTA_EXCEEDED.code, quotaFailure.code)
        assertEquals("Quota exceeded", quotaFailure.message)
        assertEquals(quotaData, quotaFailure.data)

        val licenseFailure = assertFailsWith<JsonRpcException> {
            WireProbeMethod(clientProtocol, WireProbeRequest("license"))
        }
        assertEquals(JsonRpcErrorCode.AUTH_REQUIRED.code, licenseFailure.code)
        assertEquals("License blocked", licenseFailure.message)
        assertEquals(licenseData, licenseFailure.data)

        val batch = clientProtocol.sendBatchRequestRaw(
            listOf(
                JsonRpcCall.Request(WireProbeMethod.methodName, ACPJson.encodeToJsonElement(WireProbeRequest.serializer(), WireProbeRequest("ok"))),
                JsonRpcCall.Request(WireProbeMethod.methodName, ACPJson.encodeToJsonElement(WireProbeRequest.serializer(), WireProbeRequest("quota"))),
                JsonRpcCall.Request(WireProbeMethod.methodName, ACPJson.encodeToJsonElement(WireProbeRequest.serializer(), WireProbeRequest("license"))),
            )
        )
        assertEquals(
            WireProbeResponse(true),
            ACPJson.decodeFromJsonElement(WireProbeResponse.serializer(), batch[0].getOrThrow()),
        )
        val batchQuota = assertIs<JsonRpcException>(batch[1].exceptionOrNull())
        assertEquals(JsonRpcErrorCode.QUOTA_EXCEEDED.code, batchQuota.code)
        assertEquals(quotaData, batchQuota.data)
        val batchLicense = assertIs<JsonRpcException>(batch[2].exceptionOrNull())
        assertEquals(JsonRpcErrorCode.AUTH_REQUIRED.code, batchLicense.code)
        assertEquals(licenseData, batchLicense.data)
    }

    @Test
    fun `v1 quotaStatus and statusUpdate round-trip end-to-end`() = testWithProtocols { clientProtocol, agentProtocol ->
        val requestMeta = buildJsonObject { put("trace", "v1-req") }
        val responseMeta = buildJsonObject { put("trace", "v1-res") }
        val updateMeta = buildJsonObject { put("trace", "v1-upd") }
        val receivedUpdate = CompletableDeferred<QuotaStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V1.QuotaStatusUpdate) { receivedUpdate.complete(it) }

        Agent(
            agentProtocol,
            object : AgentSupport {
                override suspend fun initialize(clientInfo: ClientInfo): AgentInfo = AgentInfo(
                    protocolVersion = LATEST_PROTOCOL_VERSION,
                    capabilities = AgentCapabilities(quota = QuotaCapabilities()),
                )

                override suspend fun quotaStatus(_meta: JsonElement?): QuotaStatusResponse {
                    assertEquals(requestMeta, _meta)
                    return QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta)
                }

                override suspend fun createSession(sessionParameters: SessionCreationParameters): AgentSession =
                    error("Unused")
            },
        )

        val negotiated = ClientNegotiator(clientProtocol, v1 = V1ClientConfig()).negotiate()
        val client = assertIs<NegotiatedClient.V1>(negotiated).client

        val snapshot = client.quotaStatus(requestMeta)
        assertEquals(QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta), snapshot)

        AcpMethod.ClientMethods.V1.QuotaStatusUpdate(
            agentProtocol,
            QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta),
        )
        assertEquals(QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta), receivedUpdate.await())
    }

    @Test
    fun `v2 quotaStatus and statusUpdate round-trip end-to-end`() = testWithProtocols { clientProtocol, agentProtocol ->
        val requestMeta = buildJsonObject { put("trace", "v2-req") }
        val responseMeta = buildJsonObject { put("trace", "v2-res") }
        val updateMeta = buildJsonObject { put("trace", "v2-upd") }
        val receivedUpdate = CompletableDeferred<QuotaStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V2.QuotaStatusUpdate) { receivedUpdate.complete(it) }

        V2Agent(
            agentProtocol,
            object : V2AgentSupport {
                override suspend fun initialize(clientInfo: V2ClientInfo): V2AgentInfo = V2AgentInfo(
                    implementation = Implementation("agent", "1"),
                    capabilities = V2AgentCapabilities(
                        session = V2SessionCapabilities(),
                        quota = QuotaCapabilities(),
                    ),
                )

                override suspend fun quotaStatus(_meta: JsonElement?): QuotaStatusResponse {
                    assertEquals(requestMeta, _meta)
                    return QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta)
                }

                override suspend fun createSession(
                    parameters: V2SessionCreationParameters,
                    client: V2ClientOperations,
                ): V2AgentSession = error("Unused")
            },
        )

        val negotiated = ClientNegotiator(
            clientProtocol,
            v2 = V2ClientConfig(clientInfo = V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1"))),
        ).negotiate()
        val client = assertIs<NegotiatedClient.V2>(negotiated).client

        val snapshot = client.quotaStatus(requestMeta)
        assertEquals(QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta), snapshot)

        AcpMethod.ClientMethods.V2.QuotaStatusUpdate(
            agentProtocol,
            QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta),
        )
        assertEquals(QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta), receivedUpdate.await())
    }
}
