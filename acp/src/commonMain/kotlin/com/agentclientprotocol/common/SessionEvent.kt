package com.agentclientprotocol.common

import com.agentclientprotocol.model.AcpCreatedSessionResponse
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.serialization.json.JsonElement

/**
 * An event of a session's stream, delivered to [ClientSessionOperations.notify].
 *
 * The stream carries the session's updates and, once, the [Setup] marker: the boundary between the updates that came
 * before the setup response, the answer of the opening call, and the live ones.
 */
public sealed class SessionEvent {
    /**
     * A `session/update` of the session.
     *
     * @property _meta the notification's metadata
     */
    public class Update(public val update: SessionUpdate, public val _meta: JsonElement? = null) : SessionEvent()

    /**
     * Marks the completed setup of the session, the point from which this stream is live: updates before it came
     * before the setup response, the answer of the call that opened the root session, and updates after it are
     * current.
     *
     * ### Delivery
     *
     * - A successful opening delivers exactly one [Setup] to its operations, before any live update.
     * - An opening call that fails before the agent's answer arrives delivers none.
     * - Once the answer has arrived, the call can still fail: if its caller is cancelled, or `notify` throws, while the
     *   call delivers [Setup] and the updates that arrived before the session took over. [Setup] may already have
     *   been delivered then, so treat a failed opening call as a failed opening, whatever events the operations got.
     *
     * At this point the session's [com.agentclientprotocol.client.BaseClientSession.subagents] lists every subagent
     * announced before it whose setup succeeded. The subagents' own lists complete at their own `Setup`, see there.
     *
     * Only the client runtime delivers it; agent code can't create one.
     *
     * @property response the answer of the call that opened this session, with its state at this point; `null` for a
     * subagent, which no call opens: its state starts unconfirmed and comes from later updates
     */
    public class Setup internal constructor(public val response: AcpCreatedSessionResponse?) : SessionEvent()
}
