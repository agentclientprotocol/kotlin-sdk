@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.model

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.rpc.ACPJson
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import com.agentclientprotocol.model.v2.AgentCapabilities as V2AgentCapabilities
import com.agentclientprotocol.model.v2.StateUpdate as V2StateUpdate
import com.agentclientprotocol.model.v2.StopReason as V2StopReason

class QuotaSerializationTest {
    private val meta = buildJsonObject { put("k", JsonPrimitive("v")) }

    @Test
    fun `quota status response round trips with pools and meters`() {
        val response = QuotaStatusResponse(
            pools = listOf(
                QuotaPool(
                    poolId = QuotaPoolId("plan"),
                    label = "Plan usage",
                    state = QuotaPoolState.Exhausted,
                    meters = listOf(
                        QuotaMeter(
                            meterId = QuotaMeterId("five_hour"),
                            label = "5-hour limit",
                            usedPercent = 100.0,
                            window = "PT5H",
                            resetsAt = "2026-10-06T18:00:00Z",
                            status = QuotaMeterStatus.Exceeded,
                        )
                    ),
                ),
                QuotaPool(
                    poolId = QuotaPoolId("extra_usage"),
                    state = QuotaPoolState.Available,
                    meters = listOf(
                        QuotaMeter(
                            meterId = QuotaMeterId("monthly_cap"),
                            used = 12.4,
                            limit = 50.0,
                            remaining = 37.6,
                            unit = "USD",
                            status = QuotaMeterStatus.Ok,
                        )
                    ),
                ),
            ),
            _meta = meta,
        )

        val encoded = ACPJson.encodeToJsonElement(QuotaStatusResponse.serializer(), response)
        val expectedJson = buildJsonObject {
            put(
                "pools",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("poolId", "plan")
                            put("label", "Plan usage")
                            put("state", "exhausted")
                            put(
                                "meters",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("meterId", "five_hour")
                                            put("label", "5-hour limit")
                                            put("usedPercent", 100.0)
                                            put("window", "PT5H")
                                            put("resetsAt", "2026-10-06T18:00:00Z")
                                            put("status", "exceeded")
                                        }
                                    )
                                ),
                            )
                        },
                        buildJsonObject {
                            put("poolId", "extra_usage")
                            put("state", "available")
                            put(
                                "meters",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("meterId", "monthly_cap")
                                            put("used", 12.4)
                                            put("limit", 50.0)
                                            put("remaining", 37.6)
                                            put("unit", "USD")
                                            put("status", "ok")
                                        }
                                    )
                                ),
                            )
                        },
                    )
                ),
            )
            put("_meta", meta)
        }
        val wireText = """
            {
              "pools": [
                {
                  "poolId": "plan",
                  "label": "Plan usage",
                  "state": "exhausted",
                  "meters": [
                    {
                      "meterId": "five_hour",
                      "label": "5-hour limit",
                      "usedPercent": 100.0,
                      "window": "PT5H",
                      "resetsAt": "2026-10-06T18:00:00Z",
                      "status": "exceeded"
                    }
                  ]
                },
                {
                  "poolId": "extra_usage",
                  "state": "available",
                  "meters": [
                    {
                      "meterId": "monthly_cap",
                      "used": 12.4,
                      "limit": 50.0,
                      "remaining": 37.6,
                      "unit": "USD",
                      "status": "ok"
                    }
                  ]
                }
              ],
              "_meta": {"k": "v"}
            }
        """.trimIndent()
        assertEquals(expectedJson, encoded)
        assertEquals(response, ACPJson.decodeFromJsonElement(QuotaStatusResponse.serializer(), encoded))
        assertEquals(response, ACPJson.decodeFromString(QuotaStatusResponse.serializer(), wireText))
        assertEquals(
            """{"pools":[]}""",
            ACPJson.encodeToString(QuotaStatusResponse.serializer(), QuotaStatusResponse()),
        )
    }

    @Test
    fun `quota status request and update notification wire shapes and methods match`() {
        assertEquals("{}", ACPJson.encodeToString(QuotaStatusRequest.serializer(), QuotaStatusRequest()))
        assertEquals(QuotaStatusRequest(), ACPJson.decodeFromString(QuotaStatusRequest.serializer(), "{}"))
        assertEquals(QuotaStatusRequest(), ACPJson.decodeFromString(QuotaStatusRequest.serializer(), "null"))
        assertEquals(
            QuotaStatusRequest(_meta = meta),
            ACPJson.decodeFromString(QuotaStatusRequest.serializer(), """{"_meta":{"k":"v"}}"""),
        )
        assertEquals(
            QuotaStatusRequest(),
            ACPJson.decodeFromString(QuotaStatusRequest.serializer(), """{"_meta":false}"""),
        )

        val notification = QuotaStatusUpdateNotification(
            pools = listOf(QuotaPool(poolId = QuotaPoolId("plan"))),
            _meta = meta,
        )
        val encoded = ACPJson.encodeToString(QuotaStatusUpdateNotification.serializer(), notification)
        assertEquals(
            """{"pools":[{"poolId":"plan","meters":[]}],"_meta":{"k":"v"}}""",
            encoded,
        )
        assertEquals(notification, ACPJson.decodeFromString(QuotaStatusUpdateNotification.serializer(), encoded))

        assertEquals("quota/status", AcpMethod.AgentMethods.V1.QuotaStatus.methodName.name)
        assertEquals("quota/status", AcpMethod.AgentMethods.V2.QuotaStatus.methodName.name)
        assertEquals("quota/status_update", AcpMethod.ClientMethods.V1.QuotaStatusUpdate.methodName.name)
        assertEquals("quota/status_update", AcpMethod.ClientMethods.V2.QuotaStatusUpdate.methodName.name)
        assertEquals(-32003, JsonRpcErrorCode.QUOTA_EXCEEDED.code)
        assertEquals("Quota exceeded", JsonRpcErrorCode.QUOTA_EXCEEDED.message)
    }

    @Test
    fun `required fields fail standalone decode and optional nulls match omitted`() {
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaStatusResponse.serializer(), "{}")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaStatusUpdateNotification.serializer(), "{}")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaPool.serializer(), """{"poolId":"plan"}""")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaPool.serializer(), """{"meters":[]}""")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaMeter.serializer(), """{"usedPercent":42}""")
        }

        val omittedMeter = ACPJson.decodeFromString(QuotaMeter.serializer(), """{"meterId":"balance"}""")
        val nulledMeter = ACPJson.decodeFromString(
            QuotaMeter.serializer(),
            """{"meterId":"balance","label":null,"usedPercent":null,"used":null,"limit":null,""" +
                """"remaining":null,"unit":null,"window":null,"resetsAt":null,"status":null,"_meta":null}""",
        )
        assertEquals(QuotaMeter(QuotaMeterId("balance")), omittedMeter)
        assertEquals(omittedMeter, nulledMeter)

        val omittedPool = ACPJson.decodeFromString(QuotaPool.serializer(), """{"poolId":"credits","meters":[]}""")
        val nulledPool = ACPJson.decodeFromString(
            QuotaPool.serializer(),
            """{"poolId":"credits","label":null,"description":null,"url":null,"state":null,"meters":[],"_meta":null}""",
        )
        assertEquals(QuotaPool(QuotaPoolId("credits")), omittedPool)
        assertEquals(omittedPool, nulledPool)
    }

    @Test
    fun `quota pool url round trips`() {
        val wire =
            """{"poolId":"credits","description":"Credit balance","url":"https://example.com/usage","state":"available","meters":[]}"""
        val pool = ACPJson.decodeFromString(QuotaPool.serializer(), wire)
        assertEquals("https://example.com/usage", pool.url)
        assertEquals(wire, ACPJson.encodeToString(QuotaPool.serializer(), pool))
    }

    @Test
    fun `malformed pool meter or optional field does not fail the snapshot`() {
        val payload = """
            {
              "pools": [
                {"meters": []},
                {"poolId": 123, "meters": []},
                "not-an-object",
                {
                  "poolId": "plan",
                  "label": 7,
                  "description": false,
                  "url": 42,
                  "state": 1,
                  "_meta": "bad",
                  "meters": [
                    {"usedPercent": 10},
                    {"meterId": 42},
                    42,
                    {
                      "meterId": "weekly",
                      "label": 12,
                      "usedPercent": "64",
                      "used": true,
                      "limit": "100",
                      "remaining": {},
                      "unit": 99,
                      "window": false,
                      "resetsAt": 5,
                      "status": 1,
                      "_meta": [1]
                    }
                  ]
                }
              ],
              "_meta": 42
            }
        """.trimIndent()

        val response = ACPJson.decodeFromString(QuotaStatusResponse.serializer(), payload)
        assertEquals(
            QuotaStatusResponse(
                pools = listOf(
                    QuotaPool(
                        poolId = QuotaPoolId("plan"),
                        meters = listOf(QuotaMeter(QuotaMeterId("weekly"))),
                    )
                ),
            ),
            response,
        )

        val nonArray = ACPJson.decodeFromString(
            QuotaStatusResponse.serializer(),
            """{"pools":[{"poolId":"plan","meters":"bad"}]}""",
        )
        assertEquals(QuotaStatusResponse(pools = listOf(QuotaPool(QuotaPoolId("plan")))), nonArray)
    }

    @Test
    fun `open enum states and statuses keep unknown values and enforce underscore on extension`() {
        val pool = ACPJson.decodeFromString(
            QuotaPool.serializer(),
            """{"poolId":"extra_usage","description":"Disabled","state":"_vendor_state","meters":[{"meterId":"overage","status":"future_status"}]}""",
        )
        assertEquals(
            QuotaPool(
                poolId = QuotaPoolId("extra_usage"),
                description = "Disabled",
                state = QuotaPoolState.Unknown("_vendor_state"),
                meters = listOf(
                    QuotaMeter(
                        meterId = QuotaMeterId("overage"),
                        status = QuotaMeterStatus.Unknown("future_status"),
                    )
                ),
            ),
            pool,
        )

        assertEquals(QuotaPoolState.extension("_custom"), QuotaPoolState.Unknown("_custom"))
        assertEquals(QuotaMeterStatus.extension("_custom"), QuotaMeterStatus.Unknown("_custom"))
        assertFailsWith<IllegalArgumentException> { QuotaPoolState.extension("custom") }
        assertFailsWith<IllegalArgumentException> { QuotaMeterStatus.extension("custom") }

        assertEquals("\"unavailable\"", ACPJson.encodeToString(QuotaPoolState.serializer(), QuotaPoolState.Unavailable))
        assertEquals("\"warning\"", ACPJson.encodeToString(QuotaMeterStatus.serializer(), QuotaMeterStatus.Warning))
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaPoolState.serializer(), "42")
        }
        assertFailsWith<SerializationException> {
            ACPJson.decodeFromString(QuotaMeterStatus.serializer(), "true")
        }
    }

    @Test
    fun `quota exceeded error data round trips and tolerates malformed fields`() {
        val data = QuotaExceededErrorData(
            poolId = QuotaPoolId("credits"),
            meterId = QuotaMeterId("balance"),
            resetsAt = "2026-10-06T18:00:00Z",
            _meta = meta,
        )
        val encoded = ACPJson.encodeToString(QuotaExceededErrorData.serializer(), data)
        assertEquals(
            """{"poolId":"credits","meterId":"balance","resetsAt":"2026-10-06T18:00:00Z","_meta":{"k":"v"}}""",
            encoded,
        )
        assertEquals(data, ACPJson.decodeFromString(QuotaExceededErrorData.serializer(), encoded))
        assertEquals(
            QuotaExceededErrorData(),
            ACPJson.decodeFromString(
                QuotaExceededErrorData.serializer(),
                """{"poolId":1,"meterId":true,"resetsAt":{},"_meta":"bad"}""",
            ),
        )
    }

    @Test
    fun `quota capabilities decode leniently in both v1 and v2`() {
        val v1 = ACPJson.decodeFromString(AgentCapabilities.serializer(), """{"quota":{"_meta":{"k":"v"}}}""")
        assertEquals(QuotaCapabilities(_meta = meta), v1.quota)
        assertEquals(
            buildJsonObject { put("_meta", meta) },
            (ACPJson.encodeToJsonElement(AgentCapabilities.serializer(), v1) as JsonObject)["quota"],
        )

        val v2 = ACPJson.decodeFromString(V2AgentCapabilities.serializer(), """{"quota":{}}""")
        assertEquals(QuotaCapabilities(), v2.quota)
        assertEquals(
            JsonObject(emptyMap()),
            (ACPJson.encodeToJsonElement(V2AgentCapabilities.serializer(), v2) as JsonObject)["quota"],
        )

        for (malformed in listOf("true", "42", "\"yes\"", "[]", "null")) {
            assertNull(ACPJson.decodeFromString(AgentCapabilities.serializer(), """{"quota":$malformed}""").quota, malformed)
            assertNull(ACPJson.decodeFromString(V2AgentCapabilities.serializer(), """{"quota":$malformed}""").quota, malformed)
        }
        assertIs<QuotaCapabilities>(
            ACPJson.decodeFromString(AgentCapabilities.serializer(), """{"quota":{"_meta":42}}""").quota,
        )
    }

    @Test
    fun `positional construction copy and meta destructuring remain source compatible`() {
        val v1Caps = AgentCapabilities(
            true,
            PromptCapabilities(),
            McpCapabilities(),
            SessionCapabilities(),
            AgentAuthCapabilities(),
            null,
            null,
            null,
            meta,
        )
        val (_, _, _, _, _, _, _, _, v1Meta) = v1Caps
        assertEquals(meta, v1Meta)
        assertNull(v1Caps.quota)
        val updatedMeta = buildJsonObject { put("k2", JsonPrimitive("v2")) }
        val v1Copied = v1Caps.copy(
            false,
            PromptCapabilities(),
            McpCapabilities(),
            SessionCapabilities(),
            AgentAuthCapabilities(),
            null,
            null,
            null,
            updatedMeta,
        )
        assertEquals(updatedMeta, v1Copied._meta)

        val v2Caps = V2AgentCapabilities(null, null, null, null, null, meta)
        val (_, _, _, _, _, v2Meta) = v2Caps
        assertEquals(meta, v2Meta)
        assertEquals(updatedMeta, v2Caps.copy(null, null, null, null, null, updatedMeta)._meta)

        val idle = V2StateUpdate.Idle(V2StopReason.EndTurn, null, meta)
        val (_, _, idleMeta) = idle
        assertEquals(meta, idleMeta)
        assertEquals(updatedMeta, idle.copy(V2StopReason.EndTurn, null, updatedMeta)._meta)
    }
}
