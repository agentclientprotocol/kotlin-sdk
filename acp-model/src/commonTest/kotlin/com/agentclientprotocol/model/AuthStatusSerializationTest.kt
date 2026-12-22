@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.model

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import com.agentclientprotocol.model.v2.AgentAuthCapabilities as V2AgentAuthCapabilities
import com.agentclientprotocol.model.v2.AgentCapabilities as V2AgentCapabilities
import com.agentclientprotocol.model.v2.StatusAuthRequest as V2StatusAuthRequest
import com.agentclientprotocol.model.v2.StatusAuthResponse as V2StatusAuthResponse

class AuthStatusSerializationTest {
    private val meta = buildJsonObject { put("source", JsonPrimitive("test")) }

    private val fullJson =
        """{"state":"authenticated","accounts":[{"label":"Claude Max","description":"Subscription","active":true,"name":"Ada","email":"ada@example.com",""" +
            """"organization":"Example","_meta":{"source":"test"}},{"label":"API key"}],"_meta":{"source":"test"}}"""

    private val accounts = listOf(
        AuthAccount(
            label = "Claude Max",
            description = "Subscription",
            active = true,
            name = "Ada",
            email = "ada@example.com",
            organization = "Example",
            _meta = meta,
        ),
        AuthAccount(label = "API key"),
    )

    @Test
    fun `v1 auth status request and response have the expected wire shape`() {
        assertEquals("{}", ACPJson.encodeToString(AuthStatusRequest.serializer(), AuthStatusRequest()))
        assertEquals(
            AuthStatusRequest(_meta = meta),
            ACPJson.decodeFromString(AuthStatusRequest.serializer(), """{"_meta":{"source":"test"}}"""),
        )

        assertEquals(
            """{"state":"unauthenticated"}""",
            ACPJson.encodeToString(AuthStatusResponse.serializer(), AuthStatusResponse(AuthState.Unauthenticated)),
        )
        assertEquals(fullJson, ACPJson.encodeToString(AuthStatusResponse.serializer(), AuthStatusResponse(AuthState.Authenticated, accounts, meta)))
        assertEquals(AuthStatusResponse(AuthState.Authenticated, accounts, meta), ACPJson.decodeFromString(AuthStatusResponse.serializer(), fullJson))
        assertFailsWith<SerializationException> { ACPJson.decodeFromString(AuthStatusResponse.serializer(), "{}") }
        assertFailsWith<SerializationException> { ACPJson.decodeFromString(AuthStatusResponse.serializer(), """{"authenticated":true}""") }
        assertEquals("auth/status", AcpMethod.AgentMethods.V1.AuthStatus.methodName.name)
    }

    @Test
    fun `auth status update notification has the response shape in both versions`() {
        val notification = AuthStatusUpdateNotification(AuthState.Authenticated, accounts, meta)
        assertEquals(fullJson, ACPJson.encodeToString(AuthStatusUpdateNotification.serializer(), notification))
        assertEquals(notification, ACPJson.decodeFromString(AuthStatusUpdateNotification.serializer(), fullJson))
        assertEquals(
            AuthStatusUpdateNotification(AuthState.NotRequired),
            ACPJson.decodeFromString(AuthStatusUpdateNotification.serializer(), """{"state":"not_required"}"""),
        )
        assertFailsWith<SerializationException> { ACPJson.decodeFromString(AuthStatusUpdateNotification.serializer(), "{}") }
        assertEquals("auth/status_update", AcpMethod.ClientMethods.V1.AuthStatusUpdate.methodName.name)
        assertEquals("auth/status_update", AcpMethod.ClientMethods.V2.AuthStatusUpdate.methodName.name)
    }

    @Test
    fun `auth state is an open enum`() {
        val known = listOf(AuthState.Authenticated, AuthState.Unauthenticated, AuthState.NotRequired, AuthState.Unknown)
        assertEquals(listOf("authenticated", "unauthenticated", "not_required", "unknown"), known.map { it.value })
        for (state in known) {
            assertEquals(state, ACPJson.decodeFromString(AuthState.serializer(), "\"${state.value}\""))
            assertEquals("\"${state.value}\"", ACPJson.encodeToString(AuthState.serializer(), state))
        }
        assertEquals(AuthState.Other("_vendor"), ACPJson.decodeFromString(AuthState.serializer(), "\"_vendor\""))
        assertEquals("\"_vendor\"", ACPJson.encodeToString(AuthState.serializer(), AuthState.Other("_vendor")))
        assertFailsWith<SerializationException> { ACPJson.decodeFromString(AuthState.serializer(), "true") }
    }

    @Test
    fun `malformed account fields decode as null and invalid accounts are skipped`() {
        val decoded = ACPJson.decodeFromString(
            AuthStatusResponse.serializer(),
            """{"state":"authenticated","accounts":[{"label":"kept","description":false,"active":"yes","name":1,"email":null,""" +
                """"organization":[],"_meta":"bad"},{"active":true},{"label":2},"junk"],"_meta":[]}""",
        )
        assertEquals(AuthStatusResponse(AuthState.Authenticated, listOf(AuthAccount(label = "kept"))), decoded)
        assertEquals(
            AuthStatusResponse(AuthState.Unauthenticated),
            ACPJson.decodeFromString(AuthStatusResponse.serializer(), """{"state":"unauthenticated","accounts":{"label":"x"}}"""),
        )
    }

    @Test
    fun `v2 auth status request and response have the v1 shape`() {
        assertEquals("{}", ACPJson.encodeToString(V2StatusAuthRequest.serializer(), V2StatusAuthRequest()))
        assertEquals(
            V2StatusAuthRequest(_meta = meta),
            ACPJson.decodeFromString(V2StatusAuthRequest.serializer(), """{"_meta":{"source":"test"}}"""),
        )
        assertEquals(fullJson, ACPJson.encodeToString(V2StatusAuthResponse.serializer(), V2StatusAuthResponse(AuthState.Authenticated, accounts, meta)))
        assertEquals(V2StatusAuthResponse(AuthState.Authenticated, accounts, meta), ACPJson.decodeFromString(V2StatusAuthResponse.serializer(), fullJson))
        assertEquals(
            V2StatusAuthResponse(AuthState.Other("_vendor")),
            ACPJson.decodeFromString(V2StatusAuthResponse.serializer(), """{"state":"_vendor","accounts":null}"""),
        )
        assertFailsWith<SerializationException> { ACPJson.decodeFromString(V2StatusAuthResponse.serializer(), "{}") }
        assertEquals("auth/status", AcpMethod.AgentMethods.V2.AuthStatus.methodName.name)
    }

    @Test
    fun `status capability is an object marker in both versioned agent paths`() {
        assertEquals("{}", ACPJson.encodeToString(AgentAuthCapabilities.serializer(), AgentAuthCapabilities()))
        assertEquals("{}", ACPJson.encodeToString(V2AgentAuthCapabilities.serializer(), V2AgentAuthCapabilities()))

        val authJson = """{"status":{"_meta":{"source":"test"}}}"""
        val status = AuthStatusCapabilities(_meta = meta)
        assertEquals(authJson, ACPJson.encodeToString(AgentAuthCapabilities.serializer(), AgentAuthCapabilities(status = status)))
        assertEquals(authJson, ACPJson.encodeToString(V2AgentAuthCapabilities.serializer(), V2AgentAuthCapabilities(status = status)))
        assertEquals(AgentAuthCapabilities(status = status), ACPJson.decodeFromString(AgentAuthCapabilities.serializer(), authJson))
        assertEquals(V2AgentAuthCapabilities(status = status), ACPJson.decodeFromString(V2AgentAuthCapabilities.serializer(), authJson))
        assertEquals(
            AuthStatusCapabilities(),
            ACPJson.decodeFromString(AgentCapabilities.serializer(), """{"auth":{"status":{}}}""").auth.status,
        )
        assertEquals(
            V2AgentCapabilities(auth = V2AgentAuthCapabilities(status = AuthStatusCapabilities())),
            ACPJson.decodeFromString(V2AgentCapabilities.serializer(), """{"auth":{"status":{}}}"""),
        )
    }

    @Test
    fun `malformed metadata on requests and capabilities decodes as null`() {
        assertEquals(AuthStatusRequest(), ACPJson.decodeFromString(AuthStatusRequest.serializer(), """{"_meta":true}"""))
        assertEquals(V2StatusAuthRequest(), ACPJson.decodeFromString(V2StatusAuthRequest.serializer(), """{"_meta":[1]}"""))
        assertEquals(
            AgentAuthCapabilities(status = AuthStatusCapabilities()),
            ACPJson.decodeFromString(AgentAuthCapabilities.serializer(), """{"status":{"_meta":true},"_meta":"bad"}"""),
        )
        assertEquals(
            V2AgentAuthCapabilities(status = AuthStatusCapabilities()),
            ACPJson.decodeFromString(V2AgentAuthCapabilities.serializer(), """{"status":{"_meta":true},"_meta":1}"""),
        )
        assertEquals("{}", ACPJson.encodeToString(AuthStatusCapabilities.serializer(), AuthStatusCapabilities()))
    }

    @Test
    fun `a status capability from the earlier boolean draft decodes as absent`() {
        for (draft in listOf("true", "false", "\"yes\"")) {
            assertNull(ACPJson.decodeFromString(AgentAuthCapabilities.serializer(), """{"status":$draft}""").status)
            assertNull(ACPJson.decodeFromString(V2AgentAuthCapabilities.serializer(), """{"status":$draft}""").status)
            assertNull(ACPJson.decodeFromString(AgentCapabilities.serializer(), """{"auth":{"status":$draft}}""").auth.status)
        }
    }
}
