package com.agentclientprotocol.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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
