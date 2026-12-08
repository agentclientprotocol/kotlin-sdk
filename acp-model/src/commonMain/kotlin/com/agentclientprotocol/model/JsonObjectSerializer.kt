@file:OptIn(ExperimentalSerializationApi::class)

package com.agentclientprotocol.model

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject

/**
 * Base for hand-written serializers that read and write a model as one JSON object.
 *
 * A value that is not a JSON object fails with [SerializationException]. Subclasses decide which
 * of their fields tolerate malformed input.
 */
internal abstract class JsonObjectSerializer<T : Any>(serialName: String) : KSerializer<T> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor(serialName)

    abstract fun decode(json: Json, obj: JsonObject): T

    abstract fun encode(json: Json, value: T): JsonObject

    final override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON encoding")
        jsonEncoder.encodeJsonElement(encode(jsonEncoder.json, value))
    }

    final override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val element = jsonDecoder.decodeJsonElement()
        val obj = element as? JsonObject
            ?: throw SerializationException("${descriptor.serialName} must be a JSON object")
        return decode(jsonDecoder.json, obj)
    }
}

/**
 * The `_meta` of this object, or `null` when it is absent, `null` or not a JSON object, as Rust's `DefaultOnError`
 * on `Meta` decodes it.
 */
internal fun JsonObject.lenientMeta(): JsonObject? = this["_meta"] as? JsonObject

/**
 * Decodes [key] with [deserializer], or returns `null` when it is absent, `null` or fails to decode, as Rust's
 * `DefaultOnError` on an `Option` field does.
 */
internal fun <T : Any> JsonObject.decodeOrNull(
    json: Json,
    key: String,
    deserializer: DeserializationStrategy<T>,
): T? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    return json.decodeLenientlyOrNull(deserializer, element)
}

/**
 * Decodes [element] with [deserializer], or returns `null` when it fails to decode, for the lenient decoders.
 */
internal fun <T : Any> Json.decodeLenientlyOrNull(deserializer: DeserializationStrategy<T>, element: JsonElement): T? =
    try {
        decodeFromJsonElement(deserializer, element)
    } catch (_: Exception) {
        // Broad: tree decoding reports malformed shapes through several exception types.
        null
    }

/**
 * The string value of this element, or `null` when it is not a JSON string.
 */
internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The boolean value of this element, or `null` when it is not a JSON boolean.
 *
 * `booleanOrNull` reads primitive content, so require a non-string primitive to reject quoted values like `"true"`.
 */
internal fun JsonElement?.booleanOrNullStrict(): Boolean? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

internal object StrictStringSerializer : KSerializer<String> {
    private val delegate = String.serializer()

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: String) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): String {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        return jsonDecoder.decodeJsonElement().stringOrNull()
            ?: throw SerializationException("${descriptor.serialName} must be a JSON string")
    }
}

internal object NullableSessionIdSerializer : KSerializer<SessionId?> {
    private val delegate = SessionId.serializer()

    override val descriptor: SerialDescriptor = delegate.nullable.descriptor

    override fun serialize(encoder: Encoder, value: SessionId?) {
        if (value == null) encoder.encodeNull() else delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): SessionId? {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val element = jsonDecoder.decodeJsonElement()
        return if (element is JsonNull) null else SessionId(
            element.stringOrNull() ?: throw SerializationException("${descriptor.serialName} must be a JSON string or null")
        )
    }
}

internal object NullToEmptyStringListSerializer : KSerializer<List<String>> {
    private val delegate = ListSerializer(String.serializer())

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<String>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<String> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            JsonNull -> emptyList()
            is JsonArray -> element.map { item ->
                item.stringOrNull() ?: throw SerializationException("additionalDirectories must contain only strings")
            }
            else -> throw SerializationException("additionalDirectories must be a JSON array or null")
        }
    }
}

/**
 * List serializer that treats `null` or non-array values as empty and skips invalid items on decode.
 */
internal open class LenientListSerializer<T : Any>(
    private val itemSerializer: KSerializer<T>,
) : KSerializer<List<T>> {
    private val delegate = ListSerializer(itemSerializer)

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<T> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val items = jsonDecoder.decodeJsonElement() as? JsonArray ?: return emptyList()
        return items.decodeSkippingInvalid(jsonDecoder.json, itemSerializer)
    }
}

/**
 * List serializer for initial session setup `configOptions` entries.
 *
 * Decodes `null` as an empty list while rejecting non-arrays, malformed entries, or duplicate `configId` values.
 */
internal open class InitialConfigOptionListSerializer<T : Any>(
    private val itemSerializer: KSerializer<T>,
    private val configIdOf: (T) -> SessionConfigId,
) : KSerializer<List<T>> {
    private val delegate = ListSerializer(itemSerializer)

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) {
        delegate.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<T> {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("configOptions supports only JSON decoding")
        return when (val element = jsonDecoder.decodeJsonElement()) {
            JsonNull -> emptyList()
            is JsonArray -> {
                val seen = HashSet<SessionConfigId>(element.size)
                element.map { item ->
                    val decoded = jsonDecoder.json.decodeFromJsonElement(itemSerializer, item)
                    val configId = configIdOf(decoded)
                    if (!seen.add(configId)) {
                        throw SerializationException("Duplicate configId '${configId.value}' in configOptions")
                    }
                    decoded
                }
            }
            else -> throw SerializationException("'configOptions' must be a JSON array or null")
        }
    }
}

/**
 * Serializer for an optional `_meta` property that decodes a value that is not a JSON object as `null`.
 *
 * Mirrors Rust's `DefaultOnError` on `Meta` for models whose other fields use generated serializers.
 */
internal object LenientMetaSerializer : KSerializer<JsonElement?> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().nullable.descriptor

    override fun serialize(encoder: Encoder, value: JsonElement?) {
        if (value == null) {
            encoder.encodeNull()
            return
        }
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("_meta supports only JSON encoding")
        jsonEncoder.encodeJsonElement(value)
    }

    override fun deserialize(decoder: Decoder): JsonElement? {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("_meta supports only JSON decoding")
        return jsonDecoder.decodeJsonElement() as? JsonObject
    }
}

/**
 * Serializer for nullable object fields whose malformed JSON values decode as `null` (`DefaultOnError`).
 */
internal open class LenientObjectSerializer<T : Any>(
    private val delegate: KSerializer<T>,
) : KSerializer<T?> {
    override val descriptor: SerialDescriptor = delegate.nullable.descriptor

    override fun serialize(encoder: Encoder, value: T?) {
        if (value == null) encoder.encodeNull() else encoder.encodeSerializableValue(delegate, value)
    }

    override fun deserialize(decoder: Decoder): T? {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("${descriptor.serialName} supports only JSON decoding")
        val element = jsonDecoder.decodeJsonElement()
        if (element is JsonNull) return null
        return jsonDecoder.json.decodeLenientlyOrNull(delegate, element)
    }
}
