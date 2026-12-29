package com.agentclientprotocol.transport

import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.ProtocolOptions
import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.utils.io.*
import kotlinx.coroutines.flow.first

/**
 * Binds an ACP [Protocol] to a WebSocket route at [path].
 *
 * Use [block] to configure and start the protocol. After [block] returns, the handler
 * waits for the transport to finish closing, whether the peer or the protocol closes it.
 */
@KtorDsl
public fun Route.acpProtocolOnServerWebSocket(path: String = ACP_PATH, protocolOptions: ProtocolOptions, block: suspend (Protocol) -> Unit) {
    webSocket(path) {
        val webSocketTransport = WebSocketTransport(parentScope = this, wss = this)
        val protocol = Protocol(parentScope = this, transport = webSocketTransport, options = protocolOptions)
        block(protocol)
        webSocketTransport.state.first { it == Transport.State.CLOSED }
    }
}

/**
 * Binds an ACP [Protocol] to a WebSocket route at [path], optionally wrapped by [withAuth].
 *
 * Use [block] to configure and start the protocol. After [block] returns, the handler
 * waits for the transport to finish closing, whether the peer or the protocol closes it.
 */
@KtorDsl
public fun Application.acpProtocolOnServerWebSocket(path: String = ACP_PATH, protocolOptions: ProtocolOptions, withAuth: (Route.(Route.() -> Unit) -> Unit)?, block: suspend (Protocol) -> Unit) {
    routing {
        if (withAuth != null) {
            withAuth {
                acpProtocolOnServerWebSocket(path, protocolOptions) { protocol ->
                    block(protocol)
                }
            }
        } else {
            log.warn("No authentication provided for ACP WebSocket server")
            acpProtocolOnServerWebSocket(path, protocolOptions) { protocol ->
                block(protocol)
            }
        }
    }
}