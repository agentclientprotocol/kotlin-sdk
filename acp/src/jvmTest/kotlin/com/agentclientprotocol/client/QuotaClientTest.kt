@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.client.v2.Client as V2Client
import com.agentclientprotocol.model.QuotaMeter
import com.agentclientprotocol.model.QuotaMeterId
import com.agentclientprotocol.model.QuotaMeterStatus
import com.agentclientprotocol.model.QuotaPool
import com.agentclientprotocol.model.QuotaPoolId
import com.agentclientprotocol.model.QuotaPoolState
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QuotaClientTest {
    @Test
    fun `v1 quotaStatus refuses absent and malformed capabilities without wire dispatch`() {
        for (quotaJson in listOf<String?>(null, "null", "true", "42")) {
            withV1Client(quotaJson) { client, transport ->
                val sentBefore = transport.sent.toList()
                val failure = assertFailsWith<AcpExpectedError> { client.quotaStatus() }
                assertTrue(failure.message.contains("quota/status"))
                assertTrue(failure.message.contains("quota"))
                assertEquals(sentBefore, transport.sent)
            }
        }
    }

    @Test
    fun `v2 quotaStatus refuses absent and malformed capabilities without wire dispatch`() {
        for (quotaJson in listOf<String?>(null, "null", "true", "42")) {
            withV2Client(quotaJson) { client, transport ->
                val sentBefore = transport.sent.toList()
                val failure = assertFailsWith<AcpExpectedError> { client.quotaStatus() }
                assertTrue(failure.message.contains("quota/status"))
                assertTrue(failure.message.contains("quota"))
                assertEquals(sentBefore, transport.sent)
            }
        }
    }

    @Test
    fun `quotaStatus before initialization fails locally in both versions`() {
        withV1Client("{}", initialize = false) { client, transport ->
            val failure = assertFailsWith<AcpExpectedError> { client.quotaStatus() }
            assertTrue(failure.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
        withV2Client("{}", initialize = false) { client, transport ->
            val failure = assertFailsWith<AcpExpectedError> { client.quotaStatus() }
            assertTrue(failure.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun `v1 and v2 advertised quotaStatus query repeatedly without a session`() {
        val expected = QuotaStatusResponse(
            pools = listOf(
                QuotaPool(
                    poolId = QuotaPoolId("plan"),
                    state = QuotaPoolState.Available,
                    meters = listOf(QuotaMeter(meterId = QuotaMeterId("five_hour"), status = QuotaMeterStatus.Ok)),
                )
            )
        )
        withV1Client("{}") { client, transport ->
            val meta = ACPJson.parseToJsonElement("""{"trace":"v1"}""")
            assertEquals(expected, client.quotaStatus(meta))
            assertEquals(expected, client.quotaStatus())
            assertEquals(listOf("initialize", "quota/status", "quota/status"), transport.requests.map { it.method.name })
            assertEquals(ACPJson.parseToJsonElement("""{"_meta":{"trace":"v1"}}"""), transport.requests[1].params)
            assertEquals(ACPJson.parseToJsonElement("{}"), transport.requests[2].params)
        }
        withV2Client("{}") { client, transport ->
            val meta = ACPJson.parseToJsonElement("""{"trace":"v2"}""")
            assertEquals(expected, client.quotaStatus(meta))
            assertEquals(expected, client.quotaStatus())
            assertEquals(listOf("initialize", "quota/status", "quota/status"), transport.requests.map { it.method.name })
            assertEquals(ACPJson.parseToJsonElement("""{"_meta":{"trace":"v2"}}"""), transport.requests[1].params)
            assertEquals(ACPJson.parseToJsonElement("{}"), transport.requests[2].params)
        }
    }

    @Test
    fun `advertised quotaStatus reports remote method not found and preserves data in both versions`() {
        withV1Client("{}", quotaImplemented = false) { client, _ ->
            val failure = assertFailsWith<JsonRpcException> { client.quotaStatus() }
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, failure.code)
            assertEquals(capabilityQueryErrorData("quota/status"), failure.data)
        }
        withV2Client("{}", quotaImplemented = false) { client, _ ->
            val failure = assertFailsWith<JsonRpcException> { client.quotaStatus() }
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, failure.code)
            assertEquals(capabilityQueryErrorData("quota/status"), failure.data)
        }
    }

    private fun withV1Client(
        quotaJson: String?,
        initialize: Boolean = true,
        quotaImplemented: Boolean = true,
        block: suspend (Client, CapabilityQueryTransport) -> Unit,
    ) = withV1CapabilityQueryClient(
        capabilities = capabilities(quotaJson),
        method = "quota/status",
        responseForQuery = { quotaStatusResponse() },
        queryImplemented = quotaImplemented,
        initialize = initialize,
        block = block,
    )

    private fun withV2Client(
        quotaJson: String?,
        initialize: Boolean = true,
        quotaImplemented: Boolean = true,
        block: suspend (V2Client, CapabilityQueryTransport) -> Unit,
    ) = withV2CapabilityQueryClient(
        capabilities = capabilities(quotaJson),
        method = "quota/status",
        responseForQuery = { quotaStatusResponse() },
        queryImplemented = quotaImplemented,
        initialize = initialize,
        block = block,
    )

    private fun capabilities(quotaJson: String?) = ACPJson.parseToJsonElement(
        if (quotaJson == null) "{}" else """{"quota":$quotaJson}"""
    ).jsonObject

    private fun quotaStatusResponse() = ACPJson.parseToJsonElement(
        """{"pools":[{"poolId":"plan","state":"available","meters":[{"meterId":"five_hour","status":"ok"}]}]}"""
    )
}
