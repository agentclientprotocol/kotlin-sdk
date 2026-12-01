package com.agentclientprotocol.protocol

import com.agentclientprotocol.rpc.TransportFrame
import com.agentclientprotocol.transport.BaseTransport
import com.agentclientprotocol.transport.Transport
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * A transport that records every sent frame and lets a test inject received frames and send failures.
 */
internal class FrameTransport : BaseTransport() {
    val sent = Channel<TransportFrame>(Channel.UNLIMITED)
    var failSend = false
    var beforeSend: (() -> Unit)? = null
    var beforeClose: (() -> Unit)? = null
    val closeCalls = atomic(0)
    val closeEffects = atomic(0)
    var onSend: ((TransportFrame) -> Unit)? = null

    override fun start() {
        _state.value = Transport.State.STARTED
    }

    override fun send(frame: TransportFrame) {
        beforeSend?.invoke()
        check(!failSend) { "Writer queue failed" }
        sent.trySend(frame).getOrThrow()
        onSend?.invoke(frame)
    }

    fun receive(frame: TransportFrame) = fireFrame(frame)

    fun rejectSends(state: Transport.State) {
        _state.value = state
        throw ClosedSendChannelException("Transport is closing")
    }

    override fun close() {
        closeCalls.incrementAndGet()
        if (sent.close()) {
            closeEffects.incrementAndGet()
            _state.value = Transport.State.CLOSING
            beforeClose?.invoke()
            _state.value = Transport.State.CLOSED
            fireClose()
        }
    }
}

/**
 * Runs [block] against a started [Protocol] over a fresh [FrameTransport], and closes both afterwards.
 */
internal fun test(
    options: ProtocolOptions = ProtocolOptions(),
    block: suspend CoroutineScope.(Protocol, FrameTransport) -> Unit,
): Unit = runBlocking {
    withTimeout(5_000) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = FrameTransport()
        val protocol = Protocol(scope, transport, options)
        protocol.start()
        try {
            block(protocol, transport)
        } finally {
            protocol.close(); scope.cancel()
        }
    }
}
