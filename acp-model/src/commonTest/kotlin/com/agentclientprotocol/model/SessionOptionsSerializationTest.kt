@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.model

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.v2.SessionConfigOptionValue as V2SessionConfigOptionValue
import com.agentclientprotocol.model.v2.conversion.toV2
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SessionOptionsSerializationTest {
    private val meta = buildJsonObject { put("trace", JsonPrimitive("v1")) }

    @Test
    fun `client boolean config option capabilities decode encode and handle malformed shapes leniently`() {
        val full = ClientCapabilities(
            session = ClientSessionCapabilities(
                configOptions = SessionConfigOptionsCapabilities(
                    boolean = BooleanConfigOptionCapabilities(_meta = meta),
                    _meta = meta,
                ),
                _meta = meta,
            ),
        )
        val encoded = ACPJson.encodeToString(ClientCapabilities.serializer(), full)
        assertEquals(full, ACPJson.decodeFromString(ClientCapabilities.serializer(), encoded))
        assertEquals(
            BooleanConfigOptionCapabilities(),
            ACPJson.decodeFromString(
                ClientCapabilities.serializer(),
                """{"session":{"configOptions":{"boolean":{}}}}""",
            ).session?.configOptions?.boolean,
        )
        assertNull(ACPJson.decodeFromString(ClientCapabilities.serializer(), "{}").session)
        assertNull(ACPJson.decodeFromString(ClientCapabilities.serializer(), """{"session":true}""").session)
        assertNull(
            ACPJson.decodeFromString(
                ClientCapabilities.serializer(),
                """{"session":{"configOptions":"bad","_meta":123}}""",
            ).session?.configOptions,
        )
        assertNull(
            ACPJson.decodeFromString(
                ClientCapabilities.serializer(),
                """{"session":{"configOptions":{"boolean":true,"_meta":"bad"}}}""",
            ).session?.configOptions?.boolean,
        )
    }

    @Test
    fun `v1 initial config option flattens string and boolean values with lenient meta`() {
        val stringOption = InitialSessionConfigOption(
            configId = SessionConfigId("mode"),
            value = SessionConfigOptionValue.StringValue("code"),
            _meta = meta,
        )
        val stringJson = """{"configId":"mode","value":"code","_meta":{"trace":"v1"}}"""
        assertEquals(stringJson, ACPJson.encodeToString(InitialSessionConfigOption.serializer(), stringOption))
        assertEquals(stringOption, ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), stringJson))

        val boolOption = InitialSessionConfigOption(
            configId = SessionConfigId("verbose"),
            value = SessionConfigOptionValue.BoolValue(true),
        )
        val boolJson = """{"configId":"verbose","type":"boolean","value":true}"""
        assertEquals(boolJson, ACPJson.encodeToString(InitialSessionConfigOption.serializer(), boolOption))
        assertEquals(boolOption, ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), boolJson))

        assertEquals(
            InitialSessionConfigOption(SessionConfigId("model"), SessionConfigOptionValue.StringValue("model-2")),
            ACPJson.decodeFromString(
                InitialSessionConfigOption.serializer(),
                """{"configId":"model","type":"id","value":"model-2"}""",
            ),
        )
        assertEquals(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("ask")),
            ACPJson.decodeFromString(
                InitialSessionConfigOption.serializer(),
                """{"configId":"mode","value":"ask","_meta":"not-an-object"}""",
            ),
        )
    }

    @Test
    fun `v1 setup and setter decode the same flattened value`() {
        val cases = listOf(
            """"type":"id","value":"code"""" to SessionConfigOptionValue.StringValue("code"),
            """"type":null,"value":"code"""" to SessionConfigOptionValue.StringValue("code"),
            """"type":123,"value":"code"""" to SessionConfigOptionValue.StringValue("code"),
            """"value":true""" to SessionConfigOptionValue.UnknownValue(
                buildJsonObject { put("value", JsonPrimitive(true)) },
            ),
            """"value":123""" to SessionConfigOptionValue.UnknownValue(
                buildJsonObject { put("value", JsonPrimitive(123)) },
            ),
            """"type":null,"value":123""" to SessionConfigOptionValue.UnknownValue(
                buildJsonObject { put("value", JsonPrimitive(123)) },
            ),
            """"value":{"a":1}""" to SessionConfigOptionValue.UnknownValue(
                buildJsonObject { put("value", buildJsonObject { put("a", JsonPrimitive(1)) }) },
            ),
            """"type":"custom","value":"x"""" to SessionConfigOptionValue.StringValue("x"),
        )
        for ((fields, expected) in cases) {
            val initial = ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), """{"configId":"mode",$fields}""")
            val set = ACPJson.decodeFromString(SetSessionConfigOptionRequest.serializer(), """{"sessionId":"s","configId":"mode",$fields}""")
            assertEquals(expected, initial.value, fields)
            assertEquals(expected, set.value, fields)
            assertEquals(
                expected,
                ACPJson.decodeFromString(
                    InitialSessionConfigOption.serializer(),
                    ACPJson.encodeToString(InitialSessionConfigOption.serializer(), initial),
                ).value,
                fields,
            )
            assertEquals(
                expected,
                ACPJson.decodeFromString(
                    SetSessionConfigOptionRequest.serializer(),
                    ACPJson.encodeToString(SetSessionConfigOptionRequest.serializer(), set),
                ).value,
                fields,
            )
            if (fields.contains("custom")) {
                assertEquals(V2SessionConfigOptionValue.Id(SessionConfigValueId("x")), initial.toV2().value)
            }
        }
    }

    @Test
    fun `v1 initial unknown config value flattens raw fields without replacing request metadata`() {
        val option = InitialSessionConfigOption(
            configId = SessionConfigId("mode"),
            value = SessionConfigOptionValue.UnknownValue(
                buildJsonObject {
                    put("type", "custom")
                    put("value", "x")
                    put("configId", "wrong")
                    put("_meta", "wrong")
                },
            ),
            _meta = meta,
        )

        assertEquals(
            """{"configId":"mode","type":"custom","value":"x","_meta":{"trace":"v1"}}""",
            ACPJson.encodeToString(InitialSessionConfigOption.serializer(), option),
        )
    }

    @Test
    fun `v1 initial config option rejects malformed shapes strictly`() {
        val invalidPayloads = listOf(
            "[]",
            """"text"""",
            """{"value":"code"}""",
            """{"configId":123,"value":"code"}""",
            """{"configId":true,"value":"code"}""",
            """{"configId":"mode"}""",
            """{"configId":"verbose","type":"boolean","value":"true"}""",
            """{"configId":"verbose","type":"boolean","value":1}""",
            """{"configId":"verbose","type":"boolean","value":null}""",
            """{"configId":"mode","type":"id","value":123}""",
            """{"configId":"mode","type":"id","value":true}""",
        )
        for (payload in invalidPayloads) {
            assertFailsWith<SerializationException>("payload: $payload") {
                ACPJson.decodeFromString(InitialSessionConfigOption.serializer(), payload)
            }
        }
    }

    @Test
    fun `v1 setup requests omit empty configOptions treat null as empty and reject duplicates`() {
        assertEquals(
            """{"cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(NewSessionRequest.serializer(), NewSessionRequest("/work", emptyList())),
        )
        assertEquals(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(LoadSessionRequest.serializer(), LoadSessionRequest(SessionId("s1"), "/work", emptyList())),
        )
        assertEquals(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(ForkSessionRequest.serializer(), ForkSessionRequest(SessionId("s1"), "/work", emptyList())),
        )
        assertEquals(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[]}""",
            ACPJson.encodeToString(ResumeSessionRequest.serializer(), ResumeSessionRequest(SessionId("s1"), "/work")),
        )

        val nullConfigJson = """{"sessionId":"s1","cwd":"/work","mcpServers":[],"configOptions":null}"""
        assertEquals(emptyList(), ACPJson.decodeFromString(NewSessionRequest.serializer(), nullConfigJson).configOptions)
        assertEquals(emptyList(), ACPJson.decodeFromString(LoadSessionRequest.serializer(), nullConfigJson).configOptions)
        assertEquals(emptyList(), ACPJson.decodeFromString(ForkSessionRequest.serializer(), nullConfigJson).configOptions)
        assertEquals(emptyList(), ACPJson.decodeFromString(ResumeSessionRequest.serializer(), nullConfigJson).configOptions)

        val ordered = listOf(
            InitialSessionConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.StringValue("code")),
            InitialSessionConfigOption(SessionConfigId("verbose"), SessionConfigOptionValue.BoolValue(false)),
        )
        val encodedNew = ACPJson.encodeToString(
            NewSessionRequest.serializer(),
            NewSessionRequest("/work", emptyList(), configOptions = ordered),
        )
        assertEquals(
            """{"cwd":"/work","mcpServers":[],"configOptions":[{"configId":"mode","value":"code"},{"configId":"verbose","type":"boolean","value":false}]}""",
            encodedNew,
        )
        assertEquals(ordered, ACPJson.decodeFromString(NewSessionRequest.serializer(), encodedNew).configOptions)

        val badInputs = listOf(
            """{"sessionId":"s1","cwd":"/work","mcpServers":[],"configOptions":"bad"}""",
            """{"sessionId":"s1","cwd":"/work","mcpServers":[],"configOptions":[{"configId":"mode"}]}""",
            """{"sessionId":"s1","cwd":"/work","mcpServers":[],"configOptions":[{"configId":"mode","value":"a"},{"configId":"mode","value":"b"}]}""",
        )
        for (bad in badInputs) {
            assertFailsWith<SerializationException>(bad) { ACPJson.decodeFromString(NewSessionRequest.serializer(), bad) }
            assertFailsWith<SerializationException>(bad) { ACPJson.decodeFromString(LoadSessionRequest.serializer(), bad) }
            assertFailsWith<SerializationException>(bad) { ACPJson.decodeFromString(ForkSessionRequest.serializer(), bad) }
            assertFailsWith<SerializationException>(bad) { ACPJson.decodeFromString(ResumeSessionRequest.serializer(), bad) }
        }
    }

    @Test
    fun `v1 session options request enforces cwd sessionId additionalDirectories and lenient meta`() {
        assertEquals(
            """{"cwd":"/work"}""",
            ACPJson.encodeToString(SessionOptionsRequest.serializer(), SessionOptionsRequest("/work")),
        )
        val full = SessionOptionsRequest("/work", listOf("/lib"), SessionId("s1"), meta)
        val fullJson = """{"cwd":"/work","additionalDirectories":["/lib"],"sessionId":"s1","_meta":{"trace":"v1"}}"""
        assertEquals(fullJson, ACPJson.encodeToString(SessionOptionsRequest.serializer(), full))
        assertEquals(full, ACPJson.decodeFromString(SessionOptionsRequest.serializer(), fullJson))

        assertEquals(
            SessionOptionsRequest("/work"),
            ACPJson.decodeFromString(
                SessionOptionsRequest.serializer(),
                """{"cwd":"/work","additionalDirectories":null,"sessionId":null,"_meta":42}""",
            ),
        )

        val invalid = listOf(
            "{}",
            """{"cwd":null}""",
            """{"cwd":123}""",
            """{"cwd":true}""",
            """{"cwd":"/work","additionalDirectories":"bad"}""",
            """{"cwd":"/work","additionalDirectories":[123]}""",
            """{"cwd":"/work","sessionId":123}""",
        )
        for (payload in invalid) {
            assertFailsWith<SerializationException>(payload) {
                ACPJson.decodeFromString(SessionOptionsRequest.serializer(), payload)
            }
        }
    }

    @Test
    fun `v1 session options response round trips and decodes meta leniently`() {
        assertEquals(
            "{}",
            ACPJson.encodeToString(SessionOptionsResponse.serializer(), SessionOptionsResponse()),
        )
        val validOption = SessionConfigOption.boolean("verbose", "Verbose", true)
        val modes = SessionModeState(SessionModeId("ask"), listOf(SessionMode(SessionModeId("ask"), "Ask")))
        val response = SessionOptionsResponse(modes = modes, configOptions = listOf(validOption), _meta = meta)
        val encoded = ACPJson.encodeToString(SessionOptionsResponse.serializer(), response)
        assertEquals(response, ACPJson.decodeFromString(SessionOptionsResponse.serializer(), encoded))

        val corrupted = """
            {
              "_meta": 99
            }
        """.trimIndent()
        val decoded = ACPJson.decodeFromString(SessionOptionsResponse.serializer(), corrupted)
        assertNull(decoded.configOptions)
        assertNull(decoded._meta)

        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(SessionOptionsResponse.serializer(), """{"modes":"invalid"}""")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(SessionOptionsResponse.serializer(), """{"configOptions":{"id":"verbose"}}""")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(SessionOptionsResponse.serializer(), """{"configOptions":[{"id":"broken"}]}""")
        }
        assertEquals("session/options", AcpMethod.AgentMethods.V1.SessionOptions.methodName.name)
    }
}
