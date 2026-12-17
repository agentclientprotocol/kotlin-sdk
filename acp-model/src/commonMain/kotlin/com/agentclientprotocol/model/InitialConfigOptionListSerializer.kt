package com.agentclientprotocol.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull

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