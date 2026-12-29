package com.agentclientprotocol

import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.ProtocolOptions
import com.agentclientprotocol.transport.acpProtocolOnServerWebSocket
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WebSocketServerLifecycleTest {
    @Test
    fun clientCloseCompletesServerHandler() = testHandler { handler ->
        assertTrue(handler.isActive)
        close(CloseReason(CloseReason.Codes.NORMAL, "done"))
        assertEquals(CloseReason.Codes.NORMAL.code, closeReason.await()?.code)
        handler.join()
    }

    @Test
    fun protocolCanCloseBeforeSetupReturns() {
        val releaseSetup = CompletableDeferred<Unit>()
        testHandler(setup = { protocol ->
            protocol.close()
            releaseSetup.await()
        }) { handler ->
            assertEquals(CloseReason.Codes.NORMAL.code, closeReason.await()?.code)
            releaseSetup.complete(Unit)
            handler.join()
        }
    }

    @Test
    fun handlerRemainsCancellable() = testHandler { handler ->
        handler.cancelAndJoin()
        assertTrue(handler.isCancelled)
    }

    private fun testHandler(
        setup: suspend (Protocol) -> Unit = {},
        check: suspend DefaultClientWebSocketSession.(Job) -> Unit,
    ) = testApplication {
        val started = CompletableDeferred<Job>()
        install(WebSockets)
        routing {
            acpProtocolOnServerWebSocket("/acp", ProtocolOptions()) { protocol ->
                protocol.start()
                started.complete(currentCoroutineContext().job)
                setup(protocol)
            }
        }

        val client = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        client.webSocket("/acp") {
            withTimeout(10.seconds) { check(this@webSocket, started.await()) }
        }
    }
}
