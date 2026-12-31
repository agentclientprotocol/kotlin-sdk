package com.agentclientprotocol.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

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