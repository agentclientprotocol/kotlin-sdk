package com.agentclientprotocol.model

import com.agentclientprotocol.rpc.ACPJson
import kotlin.test.Test
import kotlin.test.assertEquals

class AuthCapabilitiesStableApiTest {
    @Test
    fun `logout capability can be constructed copied and decoded without unstable opt in`() {
        val capabilities = AgentAuthCapabilities(
            logout = LogoutCapabilities(),
            status = AuthStatusCapabilities(),
        )

        assertEquals(capabilities, capabilities.copy())
        assertEquals(
            """{"logout":{},"status":{}}""",
            ACPJson.encodeToString(AgentAuthCapabilities.serializer(), capabilities),
        )
        assertEquals(
            capabilities,
            ACPJson.decodeFromString(AgentAuthCapabilities.serializer(), """{"logout":{},"status":{}}"""),
        )
    }

    @Test
    fun `malformed logout capability is absent without discarding status`() {
        assertEquals(
            AgentAuthCapabilities(status = AuthStatusCapabilities()),
            ACPJson.decodeFromString(AgentAuthCapabilities.serializer(), """{"logout":true,"status":{}}"""),
        )
    }
}
