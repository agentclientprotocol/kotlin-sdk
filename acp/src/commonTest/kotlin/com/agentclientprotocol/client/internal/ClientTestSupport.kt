@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonElement

/**
 * A transport that keeps the frames it sends in [frames], or throws [sendFailure] once a test sets it.
 */
internal class FrameRecordingTransport : BaseTransport() {
    val frames = Channel<TransportFrame>(capacity = Channel.UNLIMITED)
    var sendFailure: Throwable? = null

    override fun start() {
        _state.value = Transport.State.STARTED
    }

    override fun close() {
        _state.value = Transport.State.CLOSED
    }

    override fun send(frame: TransportFrame) {
        sendFailure?.let { throw it }
        frames.trySend(frame)
    }
}

/**
 * Operations that record the updates they get, each once [beforeEach] has returned for it. They expect no permission
 * request.
 */
internal class Recorder(
    private val beforeEach: suspend (SessionUpdate) -> Unit = {},
) : ClientSessionOperations {
    val updates = mutableListOf<SessionUpdate>()

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse = error("not expected in this test")

    override suspend fun notify(event: SessionEvent) {
        if (event is SessionEvent.Update) {
            beforeEach(event.update)
            updates += event.update
        }
    }
}

/**
 * The root session of [holder], as its opening builds it once the agent has answered.
 */
internal fun rootSession(
    protocol: Protocol,
    holder: RootSessionHolder,
    parameters: SessionCreationParameters,
    operations: ClientSessionOperations = Recorder(),
): ClientSessionImpl = ClientSessionImpl(
    client = Client(protocol),
    sessionId = holder.sessionId,
    parameters = parameters,
    operations = operations,
    createdResponse = LoadSessionResponse(),
    protocol = protocol,
    holder = holder,
)
