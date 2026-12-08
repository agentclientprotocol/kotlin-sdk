@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.model.v2

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.SessionConfigId
import com.agentclientprotocol.model.SessionConfigValueId
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionOptionsCapabilities
import com.agentclientprotocol.model.v2.conversion.ProtocolConversionException
import com.agentclientprotocol.model.v2.conversion.toV1
import com.agentclientprotocol.model.v2.conversion.toV2
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import com.agentclientprotocol.model.InitialSessionConfigOption as V1InitialSessionConfigOption
import com.agentclientprotocol.model.SessionConfigOptionValue as V1SessionConfigOptionValue

class SessionOptionsV2SerializationTest {
    private val meta = buildJsonObject { put("trace", JsonPrimitive("v2")) }

    @Test
    fun `v2 session capabilities round trip options field`() {
        assertEquals(
            SessionCapabilities(options = SessionOptionsCapabilities(_meta = meta)),
            ACPJson.decodeFromString(
                SessionCapabilities.serializer(),
                """{"options":{"_meta":{"trace":"v2"}}}""",
            ),
        )
        assertNull(ACPJson.decodeFromString(SessionCapabilities.serializer(), "{}").options)
    }

    @Test
    fun `v2 initial config option flattens id boolean and unknown values`() {
        val idOption = InitialSessionConfigOption(
            configId = SessionConfigId("mode"),
            value = SessionConfigOptionValue.Id(SessionConfigValueId("code")),
            _meta = meta,
        )
        val idJson = """{"configId":"mode","type":"id","value":"code","_meta":{"trace":"v2"}}"""
        assertEquals(idJson, ACPJson.encodeToString(InitialSessionConfigOption.serializer(), idOption))
        assertEquals(idOption, ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), idJson))

        val boolOption = InitialSessionConfigOption(
            configId = SessionConfigId("verbose"),
            value = SessionConfigOptionValue.Boolean(true),
        )
        val boolJson = """{"configId":"verbose","type":"boolean","value":true}"""
        assertEquals(boolJson, ACPJson.encodeToString(InitialSessionConfigOption.serializer(), boolOption))
        assertEquals(boolOption, ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), boolJson))

        val unknownJson = """{"configId":"budget","type":"_budget","value":{"tokens":100},"unit":"tokens","_meta":{"trace":"v2"}}"""
        val decodedUnknown = ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), unknownJson)
        val unknownVal = assertIs<SessionConfigOptionValue.Unknown>(decodedUnknown.value)
        assertEquals("_budget", unknownVal.type)
        assertEquals(false, "configId" in unknownVal.rawJson)
        assertEquals(false, "_meta" in unknownVal.rawJson)
        assertEquals(
            ACPJson.parseToJsonElement(unknownJson),
            ACPJson.encodeToJsonElement(InitialSessionConfigOption.serializer(), decodedUnknown),
        )

        assertEquals(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.Id(SessionConfigValueId("ask"))),
            ACPJson.decodeFromString(
                InitialSessionConfigOption.serializer(),
                """{"configId":"mode","type":"id","value":"ask","_meta":"bad"}""",
            ),
        )
    }

    @Test
    fun `v2 initial config option rejects missing type or wrong value types`() {
        val invalid = listOf(
            "[]",
            """{"type":"id","value":"code"}""",
            """{"configId":123,"type":"id","value":"code"}""",
            """{"configId":"mode","value":"code"}""",
            """{"configId":"mode","type":123,"value":"code"}""",
            """{"configId":"mode","type":"id","value":true}""",
            """{"configId":"mode","type":"id"}""",
            """{"configId":"verbose","type":"boolean","value":"true"}""",
            """{"configId":"verbose","type":"boolean","value":1}""",
            """{"configId":"budget","type":"_budget"}""",
        )
        for (payload in invalid) {
            assertFailsWith<SerializationException>("payload: $payload") {
                ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), payload)
            }
        }
    }

    @Test
    fun `initial config option converts between v1 and v2 and rejects unknown variants`() {
        val v2Id = InitialSessionConfigOption(
            SessionConfigId("mode"),
            SessionConfigOptionValue.Id(SessionConfigValueId("code")),
            _meta = meta,
        )
        val v1Str = V1InitialSessionConfigOption(
            SessionConfigId("mode"),
            V1SessionConfigOptionValue.StringValue("code"),
            _meta = meta,
        )
        assertEquals(v1Str, v2Id.toV1())
        assertEquals(v2Id, v1Str.toV2())

        val v2Bool = InitialSessionConfigOption(
            SessionConfigId("verbose"),
            SessionConfigOptionValue.Boolean(true),
            _meta = meta,
        )
        val v1Bool = V1InitialSessionConfigOption(
            SessionConfigId("verbose"),
            V1SessionConfigOptionValue.BoolValue(true),
            _meta = meta,
        )
        assertEquals(v1Bool, v2Bool.toV1())
        assertEquals(v2Bool, v1Bool.toV2())

        val unknownV2 = InitialSessionConfigOption(
            SessionConfigId("budget"),
            SessionConfigOptionValue.Unknown("_budget", JsonPrimitive(1), JsonObject(emptyMap())),
        )
        assertFailsWith<ProtocolConversionException> { unknownV2.toV1() }

        val unknownV1 = V1InitialSessionConfigOption(
            SessionConfigId("budget"),
            V1SessionConfigOptionValue.UnknownValue(JsonPrimitive(1)),
        )
        assertFailsWith<ProtocolConversionException> { unknownV1.toV2() }
    }

    @Test
    fun `v2 setup requests handle configOptions default on null order and duplicates`() {
        assertEquals(
            """{"cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(NewSessionRequest.serializer(), NewSessionRequest("/work")),
        )
        assertEquals(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(ResumeSessionRequest.serializer(), ResumeSessionRequest(SessionId("s1"), "/work")),
        )
        assertEquals(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(ForkSessionRequest.serializer(), ForkSessionRequest(SessionId("s1"), "/work")),
        )

        val nullConfigJson = """{"sessionId":"s1","cwd":"/work","configOptions":null}"""
        assertEquals(emptyList(), ACPJson.decodeFromString(NewSessionRequest.serializer(), nullConfigJson).configOptions)
        assertEquals(emptyList(), ACPJson.decodeFromString(ResumeSessionRequest.serializer(), nullConfigJson).configOptions)
        assertEquals(emptyList(), ACPJson.decodeFromString(ForkSessionRequest.serializer(), nullConfigJson).configOptions)

        val ordered = listOf(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.Id(SessionConfigValueId("code"))),
            InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.Boolean(true)),
        )
        val encoded = ACPJson.encodeToString(NewSessionRequest.serializer(), NewSessionRequest("/work", configOptions = ordered))
        assertEquals(
            """{"cwd":"/work","mcpServers":[],"configOptions":[{"configId":"mode","type":"id","value":"code"},{"configId":"verbose","type":"boolean","value":true}]}""",
            encoded,
        )
        assertEquals(ordered, ACPJson.decodeFromString(NewSessionRequest.serializer(), encoded).configOptions)

        val invalid = listOf(
            """{"sessionId":"s1","cwd":"/work","configOptions":"bad"}""",
            """{"sessionId":"s1","cwd":"/work","configOptions":[{"configId":"mode","value":"code"}]}""",
            """{"sessionId":"s1","cwd":"/work","configOptions":[{"configId":"mode","type":"id","value":"a"},{"configId":"mode","type":"id","value":"b"}]}""",
        )
        for (payload in invalid) {
            assertFailsWith<SerializationException>(payload) { ACPJson.decodeFromString(NewSessionRequest.serializer(), payload) }
            assertFailsWith<SerializationException>(payload) { ACPJson.decodeFromString(ResumeSessionRequest.serializer(), payload) }
            assertFailsWith<SerializationException>(payload) { ACPJson.decodeFromString(ForkSessionRequest.serializer(), payload) }
        }
    }

    @Test
    fun `v2 session options request and response match schema wire shapes`() {
        assertEquals(
            """{"cwd":"/work"}""",
            ACPJson.encodeToString(SessionOptionsRequest.serializer(), SessionOptionsRequest("/work")),
        )
        val req = SessionOptionsRequest("/work", listOf("/lib"), SessionId("s1"), meta)
        val reqJson = """{"cwd":"/work","additionalDirectories":["/lib"],"sessionId":"s1","_meta":{"trace":"v2"}}"""
        assertEquals(reqJson, ACPJson.encodeToString(SessionOptionsRequest.serializer(), req))
        assertEquals(req, ACPJson.decodeFromString(SessionOptionsRequest.serializer(), reqJson))
        assertEquals(
            SessionOptionsRequest("/work"),
            ACPJson.decodeFromString(
                SessionOptionsRequest.serializer(),
                """{"cwd":"/work","additionalDirectories":null,"sessionId":null,"_meta":"bad"}""",
            ),
        )
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(SessionOptionsRequest.serializer(), """{"cwd":123}""")
        }

        assertEquals(
            "{}",
            ACPJson.encodeToString(SessionOptionsResponse.serializer(), SessionOptionsResponse()),
        )
        val option = SessionConfigOption(SessionConfigId("verbose"), "Verbose", kind = SessionConfigKind.Boolean(true))
        val command = AvailableCommand("review", "Review changes")
        val resp = SessionOptionsResponse(listOf(option), listOf(command), meta)
        val respJson = ACPJson.encodeToJsonElement(SessionOptionsResponse.serializer(), resp)
        assertEquals(setOf("configOptions", "availableCommands", "_meta"), respJson.jsonObject.keys)
        assertEquals(resp, ACPJson.decodeFromJsonElement(SessionOptionsResponse.serializer(), respJson))

        val corrupted = """
            {
              "configOptions": [
                {"configId": "bad"},
                {"type": "boolean", "configId": "verbose", "name": "Verbose", "currentValue": true}
              ],
              "availableCommands": [
                {"name": "broken"},
                {"name": "review", "description": "Review changes"}
              ],
              "_meta": [1, 2]
            }
        """.trimIndent()
        val decoded = ACPJson.decodeFromString(SessionOptionsResponse.serializer(), corrupted)
        assertEquals(listOf(option), decoded.configOptions)
        assertEquals(listOf(command), decoded.availableCommands)
        assertNull(decoded._meta)

        val nonArray = ACPJson.decodeFromString(
            SessionOptionsResponse.serializer(),
            """{"configOptions":"bad","availableCommands":{"name":"x"}}""",
        )
        assertEquals(emptyList(), nonArray.configOptions)
        assertEquals(emptyList(), nonArray.availableCommands)
        assertEquals("session/options", AcpMethod.AgentMethods.V2.SessionOptions.methodName.name)
    }
}
