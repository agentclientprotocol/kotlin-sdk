@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.QuotaMeter
import com.agentclientprotocol.model.QuotaMeterId
import com.agentclientprotocol.model.QuotaMeterStatus
import com.agentclientprotocol.model.QuotaPool
import com.agentclientprotocol.model.QuotaPoolId
import com.agentclientprotocol.model.QuotaPoolState
import com.agentclientprotocol.model.QuotaStatusResponse
import com.agentclientprotocol.model.QuotaStatusUpdateNotification
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcError
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import com.agentclientprotocol.rpc.JsonRpcErrorResponse
import com.agentclientprotocol.rpc.JsonRpcMessage
import com.agentclientprotocol.rpc.JsonRpcRequest
import com.agentclientprotocol.rpc.JsonRpcSuccessResponse
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import com.agentclientprotocol.client.v2.Client as V2Client
import com.agentclientprotocol.client.v2.ClientInfo as V2ClientInfo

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
        }
        withV2Client("{}", quotaImplemented = false) { client, _ ->
            val failure = assertFailsWith<JsonRpcException> { client.quotaStatus() }
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, failure.code)
        }
    }

    @Test
    fun `quotaStatusUpdateHandler receives quota status update notifications in v1 and v2`() {
        val deliveredV1 = CompletableDeferred<QuotaStatusUpdateNotification>()
        withV1Client("{}", handler = QuotaStatusUpdateHandler { deliveredV1.complete(it) }) { _, transport ->
            transport.deliverQuotaUpdate()
            assertEquals(1, deliveredV1.await().pools.size)
        }

        val deliveredV2 = CompletableDeferred<QuotaStatusUpdateNotification>()
        withV2Client("{}", handler = QuotaStatusUpdateHandler { deliveredV2.complete(it) }) { _, transport ->
            transport.deliverQuotaUpdate()
            assertEquals(1, deliveredV2.await().pools.size)
        }
    }

    @Test
    fun `quota snapshots reach handlers in wire order for v1 and v2`() {
        val startedV1 = CompletableDeferred<Unit>()
        val releaseV1 = CompletableDeferred<Unit>()
        val deliveredV1 = CompletableDeferred<List<String>>()
        val appliedV1 = mutableListOf<String>()
        val handlerV1 = QuotaStatusUpdateHandler { notification ->
            val poolId = notification.pools.single().poolId.value
            if (poolId == "older") {
                startedV1.complete(Unit)
                releaseV1.await()
            }
            appliedV1 += poolId
            if (appliedV1.size == 2) deliveredV1.complete(appliedV1.toList())
        }
        withV1Client("{}", handler = handlerV1) { client, transport ->
            transport.deliverQuotaUpdate("older")
            startedV1.await()
            transport.deliverQuotaUpdate("newer")
            client.quotaStatus()
            releaseV1.complete(Unit)
            assertEquals(listOf("older", "newer"), deliveredV1.await())
        }

        val startedV2 = CompletableDeferred<Unit>()
        val releaseV2 = CompletableDeferred<Unit>()
        val deliveredV2 = CompletableDeferred<List<String>>()
        val appliedV2 = mutableListOf<String>()
        val handlerV2 = QuotaStatusUpdateHandler { notification ->
            val poolId = notification.pools.single().poolId.value
            if (poolId == "older") {
                startedV2.complete(Unit)
                releaseV2.await()
            }
            appliedV2 += poolId
            if (appliedV2.size == 2) deliveredV2.complete(appliedV2.toList())
        }
        withV2Client("{}", handler = handlerV2) { client, transport ->
            transport.deliverQuotaUpdate("older")
            startedV2.await()
            transport.deliverQuotaUpdate("newer")
            client.quotaStatus()
            releaseV2.complete(Unit)
            assertEquals(listOf("older", "newer"), deliveredV2.await())
        }
    }

    @Test
    fun `legacy client and negotiator constructors without quota handler remain compatible`() {
        withClient(
            quotaImplemented = false,
            initialization = ACPJson.parseToJsonElement("""{"protocolVersion":1,"agentCapabilities":{}}"""),
        ) { protocol, _ ->
            val v1Client = Client(protocol)
            val v1Config = V1ClientConfig()
            val v2Client = V2Client(protocol)
            val v2Config = V2ClientConfig(V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1")))
            assertNull(v1Client.quotaStatusUpdateHandler)
            assertNull(v1Config.quotaStatusUpdateHandler)
            assertNull(v2Config.quotaStatusUpdateHandler)
            assertEquals(protocol, v2Client.protocol)
        }
    }

    private fun withV1Client(
        quotaJson: String?,
        initialize: Boolean = true,
        quotaImplemented: Boolean = true,
        handler: QuotaStatusUpdateHandler? = null,
        block: suspend (Client, QuotaTransport) -> Unit,
    ) = withClient(
        quotaImplemented = quotaImplemented,
        initialization = ACPJson.parseToJsonElement(
            """{"protocolVersion":1,"agentCapabilities":${capabilities(quotaJson)}}"""
        ),
    ) { protocol, transport ->
        val client = Client(protocol, quotaStatusUpdateHandler = handler)
        if (initialize) client.initialize(ClientInfo())
        block(client, transport)
    }

    private fun withV2Client(
        quotaJson: String?,
        initialize: Boolean = true,
        quotaImplemented: Boolean = true,
        handler: QuotaStatusUpdateHandler? = null,
        block: suspend (V2Client, QuotaTransport) -> Unit,
    ) = withClient(
        quotaImplemented = quotaImplemented,
        initialization = ACPJson.parseToJsonElement(
            """{"protocolVersion":2,"info":{"name":"agent","version":"1"},"capabilities":${capabilities(quotaJson)}}"""
        ),
    ) { protocol, transport ->
        val client = V2Client(protocol, quotaStatusUpdateHandler = handler)
        if (initialize) client.initialize(V2ClientInfo(PROTOCOL_VERSION_V2, Implementation("client", "1")))
        block(client, transport)
    }

    private fun capabilities(quotaJson: String?): String =
        if (quotaJson == null) "{}" else """{"quota":$quotaJson}"""

    private fun withClient(
        initialization: JsonElement,
        quotaImplemented: Boolean,
        block: suspend (Protocol, QuotaTransport) -> Unit,
    ) = runBlocking {
        val transport = QuotaTransport(initialization, quotaImplemented)
        val protocol = Protocol(this, transport)
        protocol.start()
        try {
            withTimeout(10.seconds) {
                block(protocol, transport)
            }
        } finally {
            protocol.close()
        }
    }

    private class QuotaTransport(
        private val initialization: JsonElement,
        private val quotaImplemented: Boolean,
    ) : BaseTransport() {
        val sent = mutableListOf<JsonRpcMessage>()
        val requests: List<JsonRpcRequest> get() = sent.filterIsInstance<JsonRpcRequest>()

        override fun start() {
            _state.value = Transport.State.STARTED
        }

        override fun close() {
            _state.value = Transport.State.CLOSED
            fireClose()
        }

        fun deliverQuotaUpdate(poolId: String = "plan") {
            fireFrame(
                TransportFrame.Single(
                    com.agentclientprotocol.rpc.JsonRpcNotification(
                        method = com.agentclientprotocol.rpc.MethodName("quota/status_update"),
                        params = ACPJson.parseToJsonElement("""{"pools":[{"poolId":"$poolId","meters":[]}]}"""),
                    )
                )
            )
        }

        override fun send(frame: TransportFrame) {
            val request = (frame as TransportFrame.Single).message as JsonRpcRequest
            sent += request
            val response = when (request.method.name) {
                "initialize" -> JsonRpcSuccessResponse(request.id, initialization)
                "quota/status" -> if (quotaImplemented) {
                    JsonRpcSuccessResponse(
                        request.id,
                        ACPJson.parseToJsonElement(
                            """{"pools":[{"poolId":"plan","state":"available","meters":[{"meterId":"five_hour","status":"ok"}]}]}"""
                        ),
                    )
                } else {
                    JsonRpcErrorResponse(
                        request.id,
                        JsonRpcError(JsonRpcErrorCode.METHOD_NOT_FOUND.code, "quota/status is not implemented"),
                    )
                }
                else -> error("Unexpected method ${request.method.name}")
            }
            fireFrame(TransportFrame.Single(response))
        }
    }
}
