@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.agentclientprotocol.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder

/**
 * Decodes known string values and preserves unknown strings for forward compatibility. A non-string value fails with
 * `SerializationException`.
 *
 * See the v2 [Enum Variant Extension](https://agentclientprotocol.com/rfds/v2/enum-variant-extension) RFD.
 */
internal abstract class OpenStringEnumSerializer<T : Any>(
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