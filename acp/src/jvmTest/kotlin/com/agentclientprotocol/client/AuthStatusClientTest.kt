@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.client.v2.Client as V2Client
import com.agentclientprotocol.model.AuthAccount
import com.agentclientprotocol.model.AuthState
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuthStatusClientTest {
    @Test
    fun `v1 status refuses absent and draft boolean capabilities without wire dispatch`() {
        for (status in listOf(null, "true", "false")) {
            withV1Client(status) { client, transport ->
                val sentBefore = transport.sent.toList()
                val failure = assertFailsWith<AcpExpectedError> { client.authStatus() }
                assertTrue(failure.message.contains("auth/status"))
                assertTrue(failure.message.contains("auth.status"))
                assertEquals(sentBefore, transport.sent)
            }
        }
    }

    @Test
    fun `v2 status refuses absent and draft boolean capabilities without wire dispatch`() {
        for (status in listOf(null, "true", "false")) {
            withV2Client(status) { client, transport ->
                val sentBefore = transport.sent.toList()
                val failure = assertFailsWith<AcpExpectedError> { client.authStatus() }
                assertTrue(failure.message.contains("auth/status"))
                assertTrue(failure.message.contains("auth.status"))
                assertEquals(sentBefore, transport.sent)
            }
        }
    }

    @Test
    fun `status before initialization fails locally in both versions`() {
        withV1Client("{}", initialize = false) { client, transport ->
            val failure = assertFailsWith<AcpExpectedError> { client.authStatus() }
            assertTrue(failure.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
        withV2Client("{}", initialize = false) { client, transport ->
            val failure = assertFailsWith<AcpExpectedError> { client.authStatus() }
            assertTrue(failure.message.contains("initialization"))
            assertTrue(transport.sent.isEmpty())
        }
    }

    @Test
    fun `v1 advertised status can be queried repeatedly without a session`() = withV1Client("{}") { client, transport ->
        val meta = ACPJson.parseToJsonElement("""{"trace":"v1"}""")
        assertEquals(AuthState.Unauthenticated, client.authStatus(meta).state)
        val second = client.authStatus()
        assertEquals(AuthState.Authenticated, second.state)
        assertEquals(listOf(AuthAccount(label = "Claude Max", active = true)), second.accounts)
        assertEquals(ACPJson.parseToJsonElement("""{"source":"agent"}"""), second._meta)
        assertEquals(listOf("initialize", "auth/status", "auth/status"), transport.requests.map { it.method.name })
        assertEquals(ACPJson.parseToJsonElement("""{"_meta":{"trace":"v1"}}"""), transport.requests[1].params)
        assertEquals(ACPJson.parseToJsonElement("{}"), transport.requests[2].params)
    }

    @Test
    fun `v2 advertised status works without auth methods or a session`() = withV2Client("{}") { client, transport ->
        val meta = ACPJson.parseToJsonElement("""{"trace":"v2"}""")
        assertEquals(AuthState.Unauthenticated, client.authStatus(meta).state)
        val second = client.authStatus()
        assertEquals(AuthState.Authenticated, second.state)
        assertEquals(listOf(AuthAccount(label = "Claude Max", active = true)), second.accounts)
        assertEquals(ACPJson.parseToJsonElement("""{"source":"agent"}"""), second._meta)
        assertEquals(listOf("initialize", "auth/status", "auth/status"), transport.requests.map { it.method.name })
        assertEquals(ACPJson.parseToJsonElement("""{"_meta":{"trace":"v2"}}"""), transport.requests[1].params)
        assertEquals(ACPJson.parseToJsonElement("{}"), transport.requests[2].params)
    }

    @Test
    fun `advertised status reports remote method not found in both versions`() {
        withV1Client("{}", statusImplemented = false) { client, transport ->
            val failure = assertFailsWith<JsonRpcException> { client.authStatus() }
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, failure.code)
            assertEquals(capabilityQueryErrorData("auth/status"), failure.data)
            assertEquals(listOf("initialize", "auth/status"), transport.requests.map { it.method.name })
        }
        withV2Client("{}", statusImplemented = false) { client, transport ->
            val failure = assertFailsWith<JsonRpcException> { client.authStatus() }
            assertEquals(JsonRpcErrorCode.METHOD_NOT_FOUND.code, failure.code)
            assertEquals(capabilityQueryErrorData("auth/status"), failure.data)
            assertEquals(listOf("initialize", "auth/status"), transport.requests.map { it.method.name })
        }
    }

    private fun withV1Client(
        status: String?,
        initialize: Boolean = true,
        statusImplemented: Boolean = true,
        block: suspend (Client, CapabilityQueryTransport) -> Unit,
    ) = withV1CapabilityQueryClient(
        capabilities = capabilities(status),
        method = "auth/status",
        responseForQuery = { count -> authStatusResponse(count) },
        queryImplemented = statusImplemented,
        initialize = initialize,
        block = block,
    )

    private fun withV2Client(
        status: String?,
        initialize: Boolean = true,
        statusImplemented: Boolean = true,
        block: suspend (V2Client, CapabilityQueryTransport) -> Unit,
    ) = withV2CapabilityQueryClient(
        capabilities = capabilities(status),
        method = "auth/status",
        responseForQuery = { count -> authStatusResponse(count) },
        queryImplemented = statusImplemented,
        initialize = initialize,
        block = block,
    )

    private fun capabilities(status: String?) = ACPJson.parseToJsonElement(
        if (status == null) "{}" else """{"auth":{"status":$status}}"""
    ).jsonObject

    private fun authStatusResponse(count: Int) = ACPJson.parseToJsonElement(
        """{"state":"${if (count > 1) "authenticated" else "unauthenticated"}",""" +
            """"accounts":[{"label":"Claude Max","active":true}],"_meta":{"source":"agent"}}"""
    )
}