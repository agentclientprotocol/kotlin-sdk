@file:Suppress("unused")
@file:OptIn(ExperimentalSerializationApi::class)

package com.agentclientprotocol.model

import com.agentclientprotocol.annotations.UnstableApi
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlin.jvm.JvmInline

/**
 * **UNSTABLE**
 *
 * Unique identifier for a quota pool.
 *
 * @property value wire-format string identifier for the pool
 */
@UnstableApi
@JvmInline
@Serializable
public value class QuotaPoolId(public val value: String) {
    override fun toString(): String = value
}

/**
 * **UNSTABLE**
 *
 * Unique identifier for a quota meter within a pool.
 *
 * @property value wire-format string identifier for the meter
 */
@UnstableApi
@JvmInline
@Serializable
public value class QuotaMeterId(public val value: String) {
    override fun toString(): String = value
}

/**
 * **UNSTABLE**
 *
 * High-level availability state of a quota pool.
 *
 * This is an open enum: unrecognized wire values deserialize to [Unknown] instead of
 * failing, so newer ACP variants and `_`-prefixed extensions degrade gracefully.
 */
@UnstableApi
@Serializable(with = QuotaPoolStateSerializer::class)
public sealed class QuotaPoolState {
    /**
     * Wire-format string for this state.
     */
    public abstract val value: String

    /**
     * The pool has remaining capacity for requests.
     */
    public data object Available : QuotaPoolState() {
        override val value: String = "available"
    }

    /**
     * One or more blocking meters in the pool have been exhausted.
     */
    public data object Exhausted : QuotaPoolState() {
        override val value: String = "exhausted"
    }

    /**
     * The pool cannot currently be used due to plan, account, or configuration state.
     */
    public data object Unavailable : QuotaPoolState() {
        override val value: String = "unavailable"
    }

    /**
     * Custom or future quota pool state.
     *
     * @property value wire-format string for this state
     */
    public data class Unknown(override val value: String) : QuotaPoolState()

    public companion object {
        /**
         * Creates an implementation-specific extension pool state.
         *
         * Extension values must begin with `_` — all other values are reserved for ACP,
         * including future ACP variants.
         *
         * @throws IllegalArgumentException if [value] does not begin with `_`
         */
        public fun extension(value: String): Unknown {
            require(value.startsWith('_')) {
                "Extension values must begin with '_'; values without the prefix are reserved for ACP (got '$value')"
            }
            return Unknown(value)
        }
    }
}

/**
 * **UNSTABLE**
 *
 * Threshold status of an individual quota meter.
 *
 * This is an open enum: unrecognized wire values deserialize to [Unknown] instead of
 * failing, so newer ACP variants and `_`-prefixed extensions degrade gracefully.
 */
@UnstableApi
@Serializable(with = QuotaMeterStatusSerializer::class)
public sealed class QuotaMeterStatus {
    /**
     * Wire-format string for this status.
     */
    public abstract val value: String

    /**
     * Usage is within normal bounds.
     */
    public data object Ok : QuotaMeterStatus() {
        override val value: String = "ok"
    }

    /**
     * Usage is approaching a limit.
     */
    public data object Warning : QuotaMeterStatus() {
        override val value: String = "warning"
    }

    /**
     * Usage has reached or exceeded the meter's limit.
     */
    public data object Exceeded : QuotaMeterStatus() {
        override val value: String = "exceeded"
    }

    /**
     * Custom or future quota meter status.
     *
     * @property value wire-format string for this status
     */
    public data class Unknown(override val value: String) : QuotaMeterStatus()

    public companion object {
        /**
         * Creates an implementation-specific extension meter status.
         *
         * Extension values must begin with `_` — all other values are reserved for ACP,
         * including future ACP variants.
         *
         * @throws IllegalArgumentException if [value] does not begin with `_`
         */
        public fun extension(value: String): Unknown {
            require(value.startsWith('_')) {
                "Extension values must begin with '_'; values without the prefix are reserved for ACP (got '$value')"
            }
            return Unknown(value)
        }
    }
}

/**
 * **UNSTABLE**
 *
 * Quota reporting capabilities supported by the agent.
 *
 * By supplying `{}` the agent advertises support for `quota/status` and `quota/status_update`.
 *
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaCapabilitiesSerializer::class)
public data class QuotaCapabilities(
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * Request parameters for `quota/status`.
 *
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaStatusRequestSerializer::class)
public data class QuotaStatusRequest(
    override val _meta: JsonElement? = null,
) : AcpRequest

/**
 * **UNSTABLE**
 *
 * Response from `quota/status` containing the agent's current quota pools snapshot.
 *
 * Malformed pool entries are skipped during deserialization so one bad entry does not discard
 * the snapshot.
 *
 * @property pools quota pools currently known to the agent
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaStatusResponseSerializer::class)
public data class QuotaStatusResponse(
    val pools: List<QuotaPool> = emptyList(),
    override val _meta: JsonElement? = null,
) : AcpResponse

/**
 * **UNSTABLE**
 *
 * Notification `quota/status_update` sent by the agent with an updated quota pools snapshot.
 *
 * Malformed pool entries are skipped during deserialization so one bad entry does not discard
 * the snapshot.
 *
 * @property pools full snapshot of quota pools currently known to the agent
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaStatusUpdateNotificationSerializer::class)
public data class QuotaStatusUpdateNotification(
    val pools: List<QuotaPool> = emptyList(),
    override val _meta: JsonElement? = null,
) : AcpNotification

/**
 * **UNSTABLE**
 *
 * A logical quota pool grouping one or more quota meters.
 *
 * Malformed optional fields decode as `null`, and malformed meter items are skipped so one
 * invalid meter does not invalidate the whole pool.
 *
 * @property poolId unique identifier for the pool
 * @property label human-readable label for the pool
 * @property description optional description explaining the pool or its state
 * @property url optional page where the user can view the pool's usage or manage its limits
 * @property state current availability state of the pool
 * @property meters meters reported for this pool
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaPoolSerializer::class)
public data class QuotaPool(
    val poolId: QuotaPoolId,
    val label: String? = null,
    val description: String? = null,
    val url: String? = null,
    val state: QuotaPoolState? = null,
    val meters: List<QuotaMeter> = emptyList(),
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * A single quota meter within a [QuotaPool].
 *
 * Malformed optional fields decode as `null`.
 *
 * @property meterId unique identifier for the meter within its pool
 * @property label human-readable label for the meter
 * @property usedPercent percentage of quota consumed, typically in `0.0..100.0`
 * @property used consumed amount in [unit]
 * @property limit maximum allowed amount in [unit]
 * @property remaining remaining amount in [unit]
 * @property unit display or measurement unit for [used], [limit], and [remaining]
 * @property window reset or rolling window duration as an ISO-8601 duration string
 * @property resetsAt RFC 3339 timestamp when the meter resets
 * @property status threshold status of this meter
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaMeterSerializer::class)
public data class QuotaMeter(
    val meterId: QuotaMeterId,
    val label: String? = null,
    val usedPercent: Double? = null,
    val used: Double? = null,
    val limit: Double? = null,
    val remaining: Double? = null,
    val unit: String? = null,
    val window: String? = null,
    val resetsAt: String? = null,
    val status: QuotaMeterStatus? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

/**
 * **UNSTABLE**
 *
 * Typed payload for the `data` field of a `-32003` (`Quota exceeded`) JSON-RPC error.
 *
 * Every field is optional and malformed fields decode as `null`.
 *
 * @property poolId identifier of the exhausted pool
 * @property meterId identifier of the exhausted meter within [poolId]
 * @property resetsAt RFC 3339 timestamp when the exhausted quota resets
 * @property _meta extension metadata; a value that is not a JSON object decodes as `null`
 */
@UnstableApi
@Serializable(with = QuotaExceededErrorDataSerializer::class)
public data class QuotaExceededErrorData(
    val poolId: QuotaPoolId? = null,
    val meterId: QuotaMeterId? = null,
    val resetsAt: String? = null,
    override val _meta: JsonElement? = null,
) : AcpWithMeta

// === Serializers ===

@OptIn(UnstableApi::class)
internal object QuotaPoolStateSerializer : StrictOpenStringEnumSerializer<QuotaPoolState>(
    serialName = "com.agentclientprotocol.model.QuotaPoolState",
    knownValues = listOf(QuotaPoolState.Available, QuotaPoolState.Exhausted, QuotaPoolState.Unavailable),
    wireValue = QuotaPoolState::value,
    unknown = QuotaPoolState::Unknown,
)

@OptIn(UnstableApi::class)
internal object QuotaMeterStatusSerializer : StrictOpenStringEnumSerializer<QuotaMeterStatus>(
    serialName = "com.agentclientprotocol.model.QuotaMeterStatus",
    knownValues = listOf(QuotaMeterStatus.Ok, QuotaMeterStatus.Warning, QuotaMeterStatus.Exceeded),
    wireValue = QuotaMeterStatus::value,
    unknown = QuotaMeterStatus::Unknown,
)

/*
 * Explicit JSON-string check so ACPJson (`isLenient = true`) cannot coerce numbers or booleans into strings,
 * allowing `decodeOrNull` to fall back to `null` as `DefaultOnError` requires.
 */
internal abstract class StrictOpenStringEnumSerializer<T : Any>(
    serialName: String,
    knownValues: List<T>,
    private val wireValue: (T) -> String,
    private val unknown: (String) -> T,
) : KSerializer<T> {
    private val known: Map<String, T> = knownValues.associateBy(wireValue)

    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: T) {
        encoder.encodeString(wireValue(value))
    }

    override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val raw = jsonDecoder.decodeJsonElement().stringOrNull()
            ?: throw SerializationException("${descriptor.serialName} must be a JSON string")
        return known[raw] ?: unknown(raw)
    }
}

@OptIn(UnstableApi::class)
internal object QuotaCapabilitiesSerializer : JsonObjectSerializer<QuotaCapabilities>(
    "com.agentclientprotocol.model.QuotaCapabilities",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaCapabilities =
        QuotaCapabilities(_meta = obj.lenientMeta())

    override fun encode(json: Json, value: QuotaCapabilities): JsonObject = buildJsonObject {
        value._meta?.let { put("_meta", it) }
    }
}

@OptIn(UnstableApi::class)
internal object LenientQuotaCapabilitiesSerializer : KSerializer<QuotaCapabilities?> {
    private val delegate: KSerializer<QuotaCapabilities> = QuotaCapabilities.serializer()

    override val descriptor: SerialDescriptor = delegate.nullable.descriptor

    override fun serialize(encoder: Encoder, value: QuotaCapabilities?) {
        if (value == null) encoder.encodeNull() else encoder.encodeSerializableValue(delegate, value)
    }

    override fun deserialize(decoder: Decoder): QuotaCapabilities? {
        val jsonDecoder = decoder as JsonDecoder
        val element = jsonDecoder.decodeJsonElement()
        if (element is JsonNull) return null
        return jsonDecoder.json.decodeLenientlyOrNull(delegate, element)
    }
}

@OptIn(UnstableApi::class)
internal object QuotaStatusRequestSerializer : KSerializer<QuotaStatusRequest> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("com.agentclientprotocol.model.QuotaStatusRequest")

    override fun serialize(encoder: Encoder, value: QuotaStatusRequest) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON encoding")
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                value._meta?.let { put("_meta", it) }
            }
        )
    }

    override fun deserialize(decoder: Decoder): QuotaStatusRequest {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonNull -> QuotaStatusRequest()
            is JsonObject -> QuotaStatusRequest(_meta = element.lenientMeta())
            else -> throw SerializationException("${descriptor.serialName} must be a JSON object or null")
        }
    }
}

@OptIn(UnstableApi::class)
internal object QuotaStatusResponseSerializer : JsonObjectSerializer<QuotaStatusResponse>(
    "com.agentclientprotocol.model.QuotaStatusResponse",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaStatusResponse =
        QuotaStatusResponse(
            pools = obj.decodeRequiredSkippingArray(json, "pools", descriptor.serialName, QuotaPool.serializer()),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: QuotaStatusResponse): JsonObject =
        encodeQuotaSnapshot(json, value.pools, value._meta)
}

@OptIn(UnstableApi::class)
internal object QuotaStatusUpdateNotificationSerializer : JsonObjectSerializer<QuotaStatusUpdateNotification>(
    "com.agentclientprotocol.model.QuotaStatusUpdateNotification",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaStatusUpdateNotification =
        QuotaStatusUpdateNotification(
            pools = obj.decodeRequiredSkippingArray(json, "pools", descriptor.serialName, QuotaPool.serializer()),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: QuotaStatusUpdateNotification): JsonObject =
        encodeQuotaSnapshot(json, value.pools, value._meta)
}

@OptIn(UnstableApi::class)
internal object QuotaPoolSerializer : JsonObjectSerializer<QuotaPool>(
    "com.agentclientprotocol.model.QuotaPool",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaPool {
        val poolId = obj["poolId"].stringOrNull()?.let(::QuotaPoolId)
            ?: throw SerializationException("Missing or invalid 'poolId' in QuotaPool")
        val meters = obj.decodeRequiredSkippingArray(json, "meters", descriptor.serialName, QuotaMeter.serializer())
        return QuotaPool(
            poolId = poolId,
            label = obj["label"].stringOrNull(),
            description = obj["description"].stringOrNull(),
            url = obj["url"].stringOrNull(),
            state = obj.decodeOrNull(json, "state", QuotaPoolState.serializer()),
            meters = meters,
            _meta = obj.lenientMeta(),
        )
    }

    override fun encode(json: Json, value: QuotaPool): JsonObject = buildJsonObject {
        put("poolId", JsonPrimitive(value.poolId.value))
        value.label?.let { put("label", JsonPrimitive(it)) }
        value.description?.let { put("description", JsonPrimitive(it)) }
        value.url?.let { put("url", JsonPrimitive(it)) }
        value.state?.let { put("state", json.encodeToJsonElement(QuotaPoolState.serializer(), it)) }
        put("meters", JsonArray(value.meters.map { json.encodeToJsonElement(QuotaMeter.serializer(), it) }))
        value._meta?.let { put("_meta", it) }
    }
}

@OptIn(UnstableApi::class)
internal object QuotaMeterSerializer : JsonObjectSerializer<QuotaMeter>(
    "com.agentclientprotocol.model.QuotaMeter",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaMeter {
        val meterId = obj["meterId"].stringOrNull()?.let(::QuotaMeterId)
            ?: throw SerializationException("Missing or invalid 'meterId' in QuotaMeter")
        return QuotaMeter(
            meterId = meterId,
            label = obj["label"].stringOrNull(),
            usedPercent = obj["usedPercent"].finiteDoubleOrNull(),
            used = obj["used"].finiteDoubleOrNull(),
            limit = obj["limit"].finiteDoubleOrNull(),
            remaining = obj["remaining"].finiteDoubleOrNull(),
            unit = obj["unit"].stringOrNull(),
            window = obj["window"].stringOrNull(),
            resetsAt = obj["resetsAt"].stringOrNull(),
            status = obj.decodeOrNull(json, "status", QuotaMeterStatus.serializer()),
            _meta = obj.lenientMeta(),
        )
    }

    override fun encode(json: Json, value: QuotaMeter): JsonObject = buildJsonObject {
        put("meterId", JsonPrimitive(value.meterId.value))
        value.label?.let { put("label", JsonPrimitive(it)) }
        value.usedPercent?.let { put("usedPercent", JsonPrimitive(it)) }
        value.used?.let { put("used", JsonPrimitive(it)) }
        value.limit?.let { put("limit", JsonPrimitive(it)) }
        value.remaining?.let { put("remaining", JsonPrimitive(it)) }
        value.unit?.let { put("unit", JsonPrimitive(it)) }
        value.window?.let { put("window", JsonPrimitive(it)) }
        value.resetsAt?.let { put("resetsAt", JsonPrimitive(it)) }
        value.status?.let { put("status", json.encodeToJsonElement(QuotaMeterStatus.serializer(), it)) }
        value._meta?.let { put("_meta", it) }
    }
}

@OptIn(UnstableApi::class)
internal object QuotaExceededErrorDataSerializer : JsonObjectSerializer<QuotaExceededErrorData>(
    "com.agentclientprotocol.model.QuotaExceededErrorData",
) {
    override fun decode(json: Json, obj: JsonObject): QuotaExceededErrorData =
        QuotaExceededErrorData(
            poolId = obj["poolId"].stringOrNull()?.let(::QuotaPoolId),
            meterId = obj["meterId"].stringOrNull()?.let(::QuotaMeterId),
            resetsAt = obj["resetsAt"].stringOrNull(),
            _meta = obj.lenientMeta(),
        )

    override fun encode(json: Json, value: QuotaExceededErrorData): JsonObject = buildJsonObject {
        value.poolId?.let { put("poolId", JsonPrimitive(it.value)) }
        value.meterId?.let { put("meterId", JsonPrimitive(it.value)) }
        value.resetsAt?.let { put("resetsAt", JsonPrimitive(it)) }
        value._meta?.let { put("_meta", it) }
    }
}

private fun <T : Any> JsonObject.decodeRequiredSkippingArray(
    json: Json,
    key: String,
    owner: String,
    itemSerializer: KSerializer<T>,
): List<T> {
    val element = this[key] ?: throw SerializationException("Missing '$key' in $owner")
    val array = element as? JsonArray ?: return emptyList()
    return array.decodeSkippingInvalid(json, itemSerializer)
}

@OptIn(UnstableApi::class)
private fun encodeQuotaSnapshot(json: Json, pools: List<QuotaPool>, meta: JsonElement?): JsonObject =
    buildJsonObject {
        put("pools", JsonArray(pools.map { json.encodeToJsonElement(QuotaPool.serializer(), it) }))
        meta?.let { put("_meta", it) }
    }

private fun JsonElement?.finiteDoubleOrNull(): Double? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
