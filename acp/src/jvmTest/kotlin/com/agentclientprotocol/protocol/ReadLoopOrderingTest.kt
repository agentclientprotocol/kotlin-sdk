package com.agentclientprotocol.protocol

import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CancelNotification
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.SetSessionModeRequest
import com.agentclientprotocol.model.SetSessionModeResponse
import com.agentclientprotocol.rpc.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * What runs in the read loop's order: the internal response hook of [Protocol.sendRequestRaw] and its typed
 * [Protocol.sendRequest] overload, and the ordering guarantee of notification handlers.
 */
class ReadLoopOrderingTest {
    private val method = AcpMethod.AgentMethods.V1.Initialize
    private val typedMethod = AcpMethod.AgentMethods.V1.SessionSetMode
    private val rawNotification = AcpMethod.ClientMethods.V1.SessionUpdate
    private val typedNotification = AcpMethod.AgentMethods.V1.SessionCancel

    /**
     * Holds dispatched tasks until the test runs them, so a handler entered through it cannot start on its own.
     */
    private class HeldDispatcher : CoroutineDispatcher() {
        val tasks = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.trySend(block).getOrThrow()
        }

        /**
         * Runs the tasks queued so far and those they queue themselves.
         */
        fun runQueued() {
            while (true) (tasks.tryReceive().getOrNull() ?: return).run()
        }

        /**
         * Runs held tasks until [transport] has sent a frame, and returns it.
         */
        suspend fun runUntilSent(transport: FrameTransport): TransportFrame {
            while (true) {
                transport.sent.tryReceive().getOrNull()?.let { return it }
                tasks.receive().run()
            }
        }
    }

    private fun TransportFrame.request(): JsonRpcRequest = assertIs<JsonRpcRequest>(assertIs<TransportFrame.Single>(this).message)

    private fun success(id: RequestId, result: JsonElement = JsonPrimitive("ok")) =
        TransportFrame.Single(JsonRpcSuccessResponse(id, result))

    private fun rawNotification(name: String) =
        TransportFrame.Single(JsonRpcNotification(rawNotification.methodName, JsonPrimitive(name)))

    private fun typedNotification() = TransportFrame.Single(
        JsonRpcNotification(
            typedNotification.methodName,
            ACPJson.encodeToJsonElement(typedNotification.serializer, CancelNotification(SessionId("s"))),
        )
    )

    @Test
    fun hookRunsBeforeTheCallerResumesAndBeforeAFollowingNotification() = test { protocol, transport ->
        val events = ConcurrentLinkedQueue<String>()
        val notified = CompletableDeferred<Unit>()
        protocol.setNotificationHandlerRaw(rawNotification) {
            events += "notification"
            notified.complete(Unit)
        }
        // Answering from inside send proves the hook is registered before the request reaches the transport.
        transport.onSend = { frame ->
            transport.receive(success(frame.request().id, JsonPrimitive("answer")))
            transport.receive(rawNotification("after"))
        }

        val result = protocol.sendRequestRaw(method.methodName, null, null) { events += "hook:$it" }
        events += "caller"
        notified.await()

        assertEquals(JsonPrimitive("answer"), result)
        assertEquals("hook:\"answer\"", events.first())
        assertEquals(setOf("hook:\"answer\"", "caller", "notification"), events.toSet())
        assertEquals(3, events.size)
    }

    @Test
    fun hookDoesNotRunWithoutASuccessToHandOver() = test { protocol, transport ->
        val hookCalls = atomic(0)
        val failed = async { runCatching { protocol.sendRequestRaw(method.methodName, null, null) { hookCalls.incrementAndGet() } } }
        val failedRequest = transport.sent.receive().request()

        transport.receive(TransportFrame.Single(JsonRpcErrorResponse(failedRequest.id, JsonRpcError(-32603, "failed"))))

        val error = assertIs<JsonRpcException>(failed.await().exceptionOrNull())
        assertEquals("failed", error.message)

        // A success that arrives after the protocol closed has no caller to hand it over to.
        val closed = async { runCatching { protocol.sendRequestRaw(method.methodName, null, null) { hookCalls.incrementAndGet() } } }
        val closedRequest = transport.sent.receive().request()

        protocol.close()
        transport.receive(success(closedRequest.id))

        assertIs<CancellationException>(closed.await().exceptionOrNull())
        assertEquals(0, hookCalls.value)
    }

    @Test
    fun hookRunsForACancelledCallWhoseResponseArrivesDuringTheGracefulWait() = test(
        // Long enough that only the response can end the graceful wait before the test's own timeout.
        ProtocolOptions(gracefulRequestCancellationTimeout = 1.minutes)
    ) { protocol, transport ->
        val observed = ConcurrentLinkedQueue<JsonElement>()
        val call = async { protocol.sendRequestRaw(method.methodName, null, null) { observed += it } }
        val request = transport.sent.receive().request()

        call.cancel()
        // The cancelled call has sent `$/cancel_request` and is still waiting for a response to its request.
        val cancel = assertIs<JsonRpcNotification>(assertIs<TransportFrame.Single>(transport.sent.receive()).message)
        assertEquals(AcpMethod.MetaMethods.CancelRequest.methodName, cancel.method)
        transport.receive(success(request.id, JsonPrimitive("late")))
        call.join()

        // The call still ends cancelled, so its caller must undo or complete what the hook did.
        assertTrue(call.isCancelled)
        assertEquals(listOf<JsonElement>(JsonPrimitive("late")), observed.toList())
    }

    @Test
    fun aCancelledCallWhoseGracefulWaitEndsWhileTheReadLoopRunsItsHookEndsOnlyAfterTheHook() = test(
        // Short, so the graceful wait times out while the read loop holds the response in the hook.
        ProtocolOptions(gracefulRequestCancellationTimeout = 1.milliseconds)
    ) { protocol, transport ->
        val caller = HeldDispatcher()
        val hookEntered = CompletableDeferred<Unit>()
        val releaseHook = CountDownLatch(1)
        val hookFinished = atomic(false)
        val call = async(caller) {
            protocol.sendRequestRaw(method.methodName, null, null) {
                hookEntered.complete(Unit)
                releaseHook.await()
                hookFinished.value = true
            }
        }
        val request = caller.runUntilSent(transport).request()
        call.cancel()
        val cancel = assertIs<JsonRpcNotification>(assertIs<TransportFrame.Single>(caller.runUntilSent(transport)).message)
        assertEquals(AcpMethod.MetaMethods.CancelRequest.methodName, cancel.method)

        transport.receive(success(request.id))
        hookEntered.await()
        try {
            // The caller resumes from the timeout of its graceful wait while the read loop is still in the hook.
            caller.tasks.receive().run()
            caller.runQueued()
            assertFalse(call.isCompleted, "the call waits for the hook of the response it lost to the read loop")
        } finally {
            releaseHook.countDown()
        }

        while (!call.isCompleted) caller.tasks.receive().run()
        assertTrue(call.isCancelled)
        assertTrue(hookFinished.value)
    }

    @Test
    fun throwingHookIsIsolatedFromTheCallerAndTheReadLoop() = test { protocol, transport ->
        val failing = async { protocol.sendRequestRaw(method.methodName, null, null) { error("hook failure") } }
        transport.receive(success(transport.sent.receive().request().id, JsonPrimitive("first")))
        assertEquals(JsonPrimitive("first"), failing.await())

        // The read loop keeps going: a later call still gets its response and its hook.
        val observed = CompletableDeferred<JsonElement>()
        val next = async { protocol.sendRequestRaw(method.methodName, null, null) { observed.complete(it) } }
        transport.receive(success(transport.sent.receive().request().id, JsonPrimitive("second")))
        assertEquals(JsonPrimitive("second"), next.await())
        assertEquals(JsonPrimitive("second"), observed.await())
    }

    @Test
    fun bothTypedOverloadsDecodeTheResultAlikeAndTheHookGetsTheReturnedValue() = test { protocol, transport ->
        val request = SetSessionModeRequest(SessionId("s"), SessionModeId("plan"))
        val meta = buildJsonObject { put("k", "v") }
        val cases = mapOf<JsonElement, SetSessionModeResponse?>(
            buildJsonObject { put("_meta", meta) } to SetSessionModeResponse(_meta = meta),
            JsonNull to SetSessionModeResponse(),
            JsonPrimitive("not an object") to null,
        )

        for ((result, expected) in cases) {
            val observed = atomic<SetSessionModeResponse?>(null)
            val hooked = async { runCatching { protocol.sendRequest(typedMethod, request) { observed.value = it } } }
            val sent = transport.sent.receive().request()
            assertEquals(typedMethod.methodName, sent.method)
            assertEquals(ACPJson.encodeToJsonElement(typedMethod.requestSerializer, request), sent.params)
            assertEquals(SessionId("s"), protocol.getOutgoingRequestSessionId(sent.id))

            transport.receive(success(sent.id, result))
            val plain = async { runCatching { protocol.sendRequest(typedMethod, request) } }
            transport.receive(success(transport.sent.receive().request().id, result))

            val hookedResult = hooked.await()
            val plainResult = plain.await()
            if (expected != null) {
                assertEquals(expected, plainResult.getOrThrow(), "$result")
                assertEquals(expected, hookedResult.getOrThrow(), "$result")
                assertSame(hookedResult.getOrThrow(), observed.value, "$result")
            } else {
                // An undecodable result fails both overloads alike and skips the hook.
                val plainError = assertIs<IllegalArgumentException>(plainResult.exceptionOrNull(), "$result")
                val hookedError = assertNotNull(hookedResult.exceptionOrNull(), "$result")
                assertEquals(plainError::class, hookedError::class)
                assertEquals(plainError.message, hookedError.message)
                assertNull(observed.value)
            }
        }
    }

    @Test
    fun batchCallsAreUnaffectedByAHookedSingleCall() = test { protocol, transport ->
        val observed = ConcurrentLinkedQueue<JsonElement>()
        val single = async { protocol.sendRequestRaw(method.methodName, null, null) { observed += it } }
        val singleRequest = transport.sent.receive().request()
        val batch = async { protocol.sendBatchRequestRaw(List(2) { JsonRpcCall.Request(method.methodName) }) }
        val batchRequests = assertIs<TransportFrame.Batch>(transport.sent.receive()).entries.map { it.request() }

        transport.receive(
            TransportFrame.Batch(
                listOf(
                    success(batchRequests[1].id, JsonPrimitive("b1")),
                    success(singleRequest.id, JsonPrimitive("single")),
                    success(batchRequests[0].id, JsonPrimitive("b0")),
                )
            )
        )

        assertEquals(listOf(JsonPrimitive("b0"), JsonPrimitive("b1")), batch.await().map { it.getOrThrow() })
        assertEquals(JsonPrimitive("single"), single.await())
        assertEquals(listOf<JsonElement>(JsonPrimitive("single")), observed.toList())
    }

    @Test
    fun notificationHandlersRunTheirSynchronousPartsInArrivalOrderWithoutWaitingForEachOther() = test { protocol, transport ->
        val started = Channel<String>(Channel.UNLIMITED)
        val finished = Channel<String>(Channel.UNLIMITED)
        val gate = CompletableDeferred<Unit>()
        val firstSuspended = atomic(false)
        val secondSawFirstSuspended = CompletableDeferred<Boolean>()
        protocol.setNotificationHandlerRaw(rawNotification) { notification ->
            val name = notification.params!!.jsonPrimitive.content
            if (name == "second") secondSawFirstSuspended.complete(firstSuspended.value)
            started.trySend(name)
            if (name == "first") firstSuspended.value = true
            gate.await()
            finished.trySend(name)
        }

        transport.receive(rawNotification("first"))
        transport.receive(rawNotification("second"))

        assertEquals("first", started.receive())
        assertEquals("second", started.receive())
        assertTrue(secondSawFirstSuspended.await())
        // Neither handler has finished: the second started while the first was suspended.
        assertTrue(finished.tryReceive().isFailure)
        gate.complete(Unit)
        assertEquals(setOf("first", "second"), setOf(finished.receive(), finished.receive()))
    }

    @Test
    fun aNotificationHandlerBlockedBeforeItSuspendsKeepsTheNextNotificationHandlerFromStarting() = test { protocol, transport ->
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CompletableDeferred<Unit>()
        protocol.setNotificationHandlerRaw(rawNotification) { notification ->
            when (notification.params!!.jsonPrimitive.content) {
                "first" -> {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
                "second" -> secondEntered.complete(Unit)
            }
        }

        transport.receive(rawNotification("first"))
        transport.receive(rawNotification("second"))
        firstEntered.await()

        try {
            assertSecondHandlerDoesNotStart(secondEntered)
        } finally {
            releaseFirst.countDown()
        }
        secondEntered.await()
    }

    @Test
    fun aRequestHandlerBlockedBeforeItSuspendsKeepsAFollowingNotificationHandlerFromStarting() = test { protocol, transport ->
        val requestEntered = CompletableDeferred<Unit>()
        val releaseRequest = CountDownLatch(1)
        val notificationEntered = CompletableDeferred<Unit>()
        protocol.setRequestHandlerRaw(method) {
            requestEntered.complete(Unit)
            releaseRequest.await()
            JsonNull
        }
        protocol.setNotificationHandlerRaw(rawNotification) { notificationEntered.complete(Unit) }

        transport.receive(TransportFrame.Single(JsonRpcRequest(RequestId.create(1), method.methodName)))
        transport.receive(rawNotification("after"))
        requestEntered.await()

        /*
         * The read loop doesn't wait for a request handler, so only the single handler thread keeps the notification
         * handler from starting.
         */
        try {
            assertSecondHandlerDoesNotStart(notificationEntered)
        } finally {
            releaseRequest.countDown()
        }
        notificationEntered.await()
        transport.sent.receive()
    }

    /**
     * Asserts that [secondEntered] stays incomplete while the first handler blocks its thread without suspending.
     */
    private suspend fun assertSecondHandlerDoesNotStart(secondEntered: CompletableDeferred<Unit>) {
        /*
         * This proves that something did not happen, so no event can end the wait and it needs a bound. A handler that
         * could overlap starts within microseconds, so a bound that is too short can only let a broken build pass,
         * never fail a correct one.
         */
        assertNull(withTimeoutOrNull(200.milliseconds) { secondEntered.await() })
    }

    @Test
    fun notificationHandlerRunsUntilItSuspendsBeforeAFollowingResponseIsHandled() = test { protocol, transport ->
        val events = ConcurrentLinkedQueue<String>()
        val gate = CompletableDeferred<Unit>()
        protocol.setNotificationHandler(typedNotification) {
            events += "notification"
            gate.await()
            events += "notification resumed"
        }
        val call = async { protocol.sendRequestRaw(method.methodName, null, null) { events += "hook" } }
        val request = transport.sent.receive().request()

        transport.receive(typedNotification())
        transport.receive(success(request.id))
        call.await()

        assertEquals(listOf("notification", "hook"), events.toList())
        gate.complete(Unit)
    }

    @Test
    fun requestHandlerRunsUntilItSuspendsBeforeAFollowingNotificationIsHandled() = test { protocol, transport ->
        val events = ConcurrentLinkedQueue<String>()
        val gate = CompletableDeferred<Unit>()
        val notified = CompletableDeferred<Unit>()
        protocol.setRequestHandlerRaw(method) {
            events += "request"
            gate.await()
            events += "request resumed"
            JsonNull
        }
        protocol.setNotificationHandlerRaw(rawNotification) {
            events += "notification"
            notified.complete(Unit)
        }

        transport.receive(TransportFrame.Single(JsonRpcRequest(RequestId.create(1), method.methodName)))
        transport.receive(rawNotification("after"))
        notified.await()

        assertEquals(listOf("request", "notification"), events.toList())
        gate.complete(Unit)
        transport.sent.receive()
        assertEquals(listOf("request", "notification", "request resumed"), events.toList())
    }

    @Test
    fun aDispatcherInTheAdditionalContextLetsAFollowingResponseOvertakeTheHandler() = test { protocol, transport ->
        val events = ConcurrentLinkedQueue<String>()
        val held = HeldDispatcher()
        val notified = CompletableDeferred<Unit>()
        protocol.setNotificationHandler(typedNotification, additionalContext = held) {
            events += "notification"
            notified.complete(Unit)
        }
        val call = async { protocol.sendRequestRaw(method.methodName, null, null) { events += "hook" } }
        val request = transport.sent.receive().request()

        transport.receive(typedNotification())
        transport.receive(success(request.id))
        call.await()

        // The handler is still waiting for its dispatcher, so the response was handled first.
        assertEquals(listOf("hook"), events.toList())
        held.tasks.receive().run()
        notified.await()
        assertEquals(listOf("hook", "notification"), events.toList())
    }
}
