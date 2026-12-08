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
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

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
        null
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