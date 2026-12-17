@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol

import com.agentclientprotocol.client.ClientNegotiator
import com.agentclientprotocol.client.NegotiatedClient
import com.agentclientprotocol.client.V1ClientConfig
import com.agentclientprotocol.client.V2ClientConfig
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo
import com.agentclientprotocol.framework.ProtocolDriver
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.AgentCapabilities
import com.agentclientprotocol.model.InitializeResponse as V1InitializeResponse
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
import com.agentclientprotocol.model.v2.InitializeResponse as V2InitializeResponse
import com.agentclientprotocol.model.v2.SessionCapabilities as V2SessionCapabilities
import com.agentclientprotocol.protocol.RequestOutcome
import com.agentclientprotocol.protocol.invoke
import com.agentclientprotocol.protocol.setNotificationHandler
import com.agentclientprotocol.protocol.setRequestHandler
import com.agentclientprotocol.protocol.setRequestOutcomeHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

abstract class QuotaIntegrationTest(protocolDriver: ProtocolDriver) : ProtocolDriver by protocolDriver {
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
    fun `v1 quotaStatus and immediate statusUpdate round-trip end-to-end`() = testWithProtocols { clientProtocol, agentProtocol ->
        val requestMeta = buildJsonObject { put("trace", "v1-req") }
        val responseMeta = buildJsonObject { put("trace", "v1-res") }
        val updateMeta = buildJsonObject { put("trace", "v1-upd") }
        val receivedUpdate = CompletableDeferred<QuotaStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V1.QuotaStatusUpdate) { receivedUpdate.complete(it) }

        agentProtocol.setRequestHandler(AcpMethod.AgentMethods.V1.QuotaStatus) { request ->
            assertEquals(requestMeta, request._meta)
            QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta)
        }
        agentProtocol.setRequestOutcomeHandler(AcpMethod.AgentMethods.V1.Initialize) {
            RequestOutcome(
                V1InitializeResponse(
                    protocolVersion = LATEST_PROTOCOL_VERSION,
                    agentCapabilities = AgentCapabilities(quota = QuotaCapabilities()),
                ),
                onResponseQueued = {
                    AcpMethod.ClientMethods.V1.QuotaStatusUpdate(
                        agentProtocol,
                        QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta),
                    )
                },
            )
        }

        val negotiated = ClientNegotiator(clientProtocol, v1 = V1ClientConfig()).negotiate()
        val client = assertIs<NegotiatedClient.V1>(negotiated).client

        val snapshot = client.quotaStatus(requestMeta)
        assertEquals(QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta), snapshot)

        assertEquals(QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta), receivedUpdate.await())
    }

    @Test
    fun `v2 quotaStatus and immediate statusUpdate round-trip end-to-end`() = testWithProtocols { clientProtocol, agentProtocol ->
        val requestMeta = buildJsonObject { put("trace", "v2-req") }
        val responseMeta = buildJsonObject { put("trace", "v2-res") }
        val updateMeta = buildJsonObject { put("trace", "v2-upd") }
        val receivedUpdate = CompletableDeferred<QuotaStatusUpdateNotification>()
        clientProtocol.setNotificationHandler(AcpMethod.ClientMethods.V2.QuotaStatusUpdate) { receivedUpdate.complete(it) }

        agentProtocol.setRequestHandler(AcpMethod.AgentMethods.V2.QuotaStatus) { request ->
            assertEquals(requestMeta, request._meta)
            QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta)
        }
        agentProtocol.setRequestOutcomeHandler(AcpMethod.AgentMethods.V2.Initialize) {
            RequestOutcome(
                V2InitializeResponse(
                    protocolVersion = PROTOCOL_VERSION_V2,
                    info = Implementation("agent", "1"),
                    capabilities = V2AgentCapabilities(
                        session = V2SessionCapabilities(),
                        quota = QuotaCapabilities(),
                    ),
                ),
                onResponseQueued = {
                    AcpMethod.ClientMethods.V2.QuotaStatusUpdate(
                        agentProtocol,
                        QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta),
                    )
                },
            )
        }

        val negotiated = ClientNegotiator(
            clientProtocol,
            v2 = V2ClientConfig(clientInfo = V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1"))),
        ).negotiate()
        val client = assertIs<NegotiatedClient.V2>(negotiated).client

        val snapshot = client.quotaStatus(requestMeta)
        assertEquals(QuotaStatusResponse(pools = listOf(quotaPool), _meta = responseMeta), snapshot)

        assertEquals(QuotaStatusUpdateNotification(listOf(quotaPool), updateMeta), receivedUpdate.await())
    }
}
