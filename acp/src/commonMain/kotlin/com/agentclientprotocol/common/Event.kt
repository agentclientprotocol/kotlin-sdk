package com.agentclientprotocol.common

import com.agentclientprotocol.model.PromptResponse
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.serialization.json.JsonElement

public sealed class Event {
    /**
     * One `session/update` notification of a v1 prompt turn.
     *
     * The agent sends [_meta] with this notification. The one-argument constructor sends an untagged
     * update even when the prompt request carries metadata. To forward that metadata, pass it as
     * [_meta]. On the client, [_meta] contains the metadata received with this notification.
     *
     * @property _meta notification metadata, with `null` equivalent to omission
     */
    public class SessionUpdateEvent(public val update: SessionUpdate, public val _meta: JsonElement?) : Event() {
        public constructor(update: SessionUpdate) : this(update, null)
    }

    public class PromptResponseEvent(public val response: PromptResponse) : Event()
}
