@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.AcpCreatedSessionResponse
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.CloseSessionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.rpc.JsonRpcRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Every operations object of a root session gets exactly one [com.agentclientprotocol.common.SessionEvent.Opened]
 * with the answer of the call that opened the session, at the place where the answer fell among the session's
 * updates on the wire. A failed opening delivers none. The tests play the agent on a scripted transport, so they
 * control the exact wire order of the updates and the answer.
 */
class ClientSessionOpenedTest {
    private val parameters = SessionCreationParameters(cwd = ".", mcpServers = emptyList())

    @Test
    fun `the marker falls between the updates sent before and after the answer`() = withScriptedClient { (client, agent) ->
        /*
         * The updates after the answer are put on the wire right behind it, so the switch to the session races with
         * them. Each round can take either side.
         */
        for (opening in allOpenings) {
            repeat(ROUNDS) { round ->
                val sessionId = SessionId("$opening-$round")
                val operations = RecordingOperations()
                val open = async { opening.open(client, sessionId, parameters, operations) }
                val request = agent.receiveRequest(opening.method)

                // Round 0 sends no history, so the marker comes first.
                val beforeAnswer = if (round == 0) emptyList() else listOf(text("$round-1"), text("$round-2"))
                val afterAnswer = listOf(text("$round-3"), text("$round-4"))
                beforeAnswer.forEach { agent.sendUpdate(sessionId, it) }
                val response = opening.answer(agent, request, sessionId, "$opening-$round")
                afterAnswer.forEach { agent.sendUpdate(sessionId, it) }

                assertEquals(sessionId, open.await().sessionId)
                operations.awaitEvents(beforeAnswer.size + 1 + afterAnswer.size)
                assertEquals(beforeAnswer + RecordingOperations.OPENED + afterAnswer, operations.events.value, "$opening, round $round")
                assertEquals(listOf<AcpCreatedSessionResponse?>(response), operations.openedResponses.value, "$opening, round $round")
            }
        }
    }

    @Test
    fun `an error answer or one that does not decode delivers no marker and fails the holder`() = withScriptedClient { (client, agent, unconnected) ->
        val answers = listOf<Pair<String, (JsonRpcRequest) -> Unit>>(
            "error" to { agent.fail(it) },
            "undecodable" to { agent.answerRaw(it, JsonPrimitive("not a response")) },
        )
        for (opening in allOpenings) {
            for ((answer, answerWith) in answers) {
                val sessionId = SessionId("$answer-$opening")
                val operations = RecordingOperations()
                val open = async { runCatching { opening.open(client, sessionId, parameters, operations) } }
                val request = agent.receiveRequest(opening.method)
                agent.sendUpdate(sessionId, text("before-answer-$sessionId"))
                answerWith(request)
                assertTrue(open.await().isFailure, "$opening, $answer: the opening must fail")

                assertNoMarkerAndHolderFailed(opening, client, agent, unconnected, sessionId, operations)
            }
        }
    }

    @Test
    fun `a call cancelled before the answer delivers no marker and fails the holder`() = withScriptedClient { (client, agent, unconnected) ->
        for (opening in allOpenings) {
            val sessionId = SessionId("cancelled-$opening")
            val operations = RecordingOperations()
            val open = async { opening.open(client, sessionId, parameters, operations) }
            val request = agent.receiveRequest(opening.method)
            agent.sendUpdate(sessionId, text("before-cancel-$opening"))
            agent.awaitHandled()

            open.cancel()
            // The cancelled call waits for this answer, so its response hook runs and the failure path must undo it.
            agent.receiveNotification(AcpMethod.MetaMethods.CancelRequest.methodName)
            opening.answer(agent, request, sessionId, "$opening")
            open.join()
            assertTrue(open.isCancelled, "$opening must end cancelled")

            assertNoMarkerAndHolderFailed(opening, client, agent, unconnected, sessionId, operations)
        }
    }

    @Test
    fun `a call cancelled after its response hook ran delivers no marker and fails the holder`() = OccupiableCaller().use { caller ->
        withScriptedClient { (client, agent, unconnected) ->
            for (opening in allOpenings) {
                val sessionId = SessionId("cancelled-after-hook-$opening")
                val operations = RecordingOperations()
                val open = async(caller.dispatcher) { opening.open(client, sessionId, parameters, operations) }
                val request = agent.receiveRequest(opening.method)
                agent.sendUpdate(sessionId, text("before-answer-$opening"))
                agent.awaitHandled()

                // The call can't resume when the answer completes it.
                caller.occupy()
                opening.answer(agent, request, sessionId, "$opening")
                // The read loop runs the hook before it reads on, so the barrier proves that the hook has run.
                agent.awaitHandled()
                open.cancel()
                caller.release()
                open.join()
                assertTrue(open.isCancelled, "$opening must end cancelled")

                assertNoMarkerAndHolderFailed(opening, client, agent, unconnected, sessionId, operations)
            }
        }
    }

    @Test
    fun `a new session cancelled after its hook claimed the holder releases the session id`() = OccupiableCaller().use { caller ->
        withScriptedClient { (client, agent) ->
            // A pending opening keeps the holders from being reaped, so only the failure itself can release the id.
            val pending = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val pendingRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

            val sessionId = SessionId("answered-then-cancelled")
            val open = async(caller.dispatcher) { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)
            caller.occupy()
            newWithFactory.answer(agent, request, sessionId, "cancelled")
            agent.awaitHandled()
            open.cancel()
            caller.release()
            open.join()

            val operations = RecordingOperations()
            val load = async { client.loadSession(sessionId, parameters, operations) }
            loadResponse(agent, agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName), "load")
            assertSame(load.await(), client.getSession(sessionId))

            newWithFactory.answer(agent, pendingRequest, SessionId("pending"), "pending")
            pending.await()
        }
    }

    @Test
    fun `an opening of an open session fails before its request`() = withScriptedClient { (client, agent) ->
        for (first in knownIdOpenings) {
            for (second in knownIdOpenings) {
                val sessionId = SessionId("open-$first-then-$second")
                val operations = RecordingOperations()
                val open = async { first.open(client, sessionId, parameters, operations) }
                first.answer(agent, agent.receiveRequest(first.method), sessionId, "first")
                val session = open.await()

                val refused = RecordingOperations()
                val failure = assertFailsWith<IllegalStateException>("$first then $second") {
                    second.open(client, sessionId, parameters, refused)
                }
                assertEquals("Session $sessionId is already open or being opened", failure.message)
                agent.assertNoRequest()
                assertSame(session, client.getSession(sessionId))

                val live = text("live")
                agent.sendUpdate(sessionId, live)
                operations.awaitUpdate(live)
                assertEquals(listOf(RecordingOperations.OPENED, live), operations.events.value, "$first then $second")
                assertTrue(refused.events.value.isEmpty(), "the refused opening gets no event")
            }
        }
    }

    @Test
    fun `an opening of a session being opened fails before its request`() = withScriptedClient { (client, agent) ->
        for (first in knownIdOpenings) {
            for (second in knownIdOpenings) {
                val sessionId = SessionId("opening-$first-then-$second")
                val operations = RecordingOperations()
                val open = async { first.open(client, sessionId, parameters, operations) }
                val request = agent.receiveRequest(first.method)

                val refused = RecordingOperations()
                val failure = assertFailsWith<IllegalStateException>("$first then $second") {
                    second.open(client, sessionId, parameters, refused)
                }
                assertEquals("Session $sessionId is already open or being opened", failure.message)
                agent.assertNoRequest()

                val history = text("history")
                agent.sendUpdate(sessionId, history)
                first.answer(agent, request, sessionId, "first")
                assertSame(open.await(), client.getSession(sessionId))
                operations.awaitEvents(2)
                assertEquals(listOf(history, RecordingOperations.OPENED), operations.events.value, "$first then $second")
                assertTrue(refused.events.value.isEmpty(), "the refused opening gets no event")
            }
        }
    }

    @Test
    fun `a session can be loaded again after it is closed`() = withScriptedClient { (client, agent) ->
        for (first in knownIdOpenings) {
            for (second in knownIdOpenings) {
                val sessionId = SessionId("reopen-$first-then-$second")
                val open = async { first.open(client, sessionId, parameters, RecordingOperations()) }
                first.answer(agent, agent.receiveRequest(first.method), sessionId, "first")
                val session = open.await()

                val close = async { session.close() }
                val closeRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionClose.methodName)
                agent.answer(closeRequest, AcpMethod.AgentMethods.V1.SessionClose.responseSerializer, CloseSessionResponse())
                close.await()

                val operations = RecordingOperations()
                val reopen = async { second.open(client, sessionId, parameters, operations) }
                val request = agent.receiveRequest(second.method)
                val history = text("history")
                agent.sendUpdate(sessionId, history)
                val response = second.answer(agent, request, sessionId, "second")
                assertSame(reopen.await(), client.getSession(sessionId))
                operations.awaitEvents(2)
                assertEquals(listOf(history, RecordingOperations.OPENED), operations.events.value, "$first then $second")
                assertEquals(listOf<AcpCreatedSessionResponse?>(response), operations.openedResponses.value)
            }
        }
    }

    @Test
    fun `a session that answers with the id of an open session fails`() = withScriptedClient { (client, agent) ->
        for (opening in listOf(newWithFactory, forkWithFactory)) {
            val sessionId = SessionId("taken-by-$opening")
            val operations = RecordingOperations()
            val load = async { client.loadSession(sessionId, parameters, operations) }
            loadResponse(agent, agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName), "load")
            val session = load.await()

            val refused = RecordingOperations()
            val open = async { runCatching { opening.open(client, sessionId, parameters, refused) } }
            opening.answer(agent, agent.receiveRequest(opening.method), sessionId, "$opening")
            val failure = open.await().exceptionOrNull()
            assertTrue(failure is IllegalStateException, "$opening must fail, got $failure")
            assertEquals("Session $sessionId is already open or being opened", failure.message)
            assertSame(session, client.getSession(sessionId))

            val live = text("live")
            agent.sendUpdate(sessionId, live)
            operations.awaitUpdate(live)
            assertEquals(listOf(RecordingOperations.OPENED, live), operations.events.value, "$opening")
            assertTrue(refused.events.value.isEmpty(), "the refused opening gets no event")
        }
    }

    @Test
    fun `updates that miss the closed queue wait for the updates queued after the marker`() = withScriptedClient { (client, agent) ->
        for (opening in allOpenings) {
            val sessionId = SessionId("late-$opening")
            val queuedAfterAnswer = text("queued-after-answer")
            val held = HeldQueue(queuedAfterAnswer)
            val operations = held.operations

            val open = async { opening.open(client, sessionId, parameters, operations) }
            val request = agent.receiveRequest(opening.method)
            opening.answer(agent, request, sessionId, "$opening")
            // The queue stays open while the marker is delivered, so this update goes into it behind the marker.
            agent.sendUpdate(sessionId, queuedAfterAnswer)
            agent.awaitHandled()
            held.releaseOpened.complete(Unit)
            held.entered.await()

            // The queue is closed now, so these take the late path and wait for the update in the operations.
            val late = listOf(text("late-1"), text("late-2"))
            late.forEach { agent.sendUpdate(sessionId, it) }
            agent.awaitHandled()
            assertEquals(listOf(RecordingOperations.OPENED), operations.events.value, "$opening")

            held.release.complete(Unit)
            open.await()
            operations.awaitEvents(4)
            assertEquals(listOf(RecordingOperations.OPENED, queuedAfterAnswer) + late, operations.events.value, "$opening")
        }
    }

    @Test
    fun `a caller cancelled while the marker is delivered fails the opening, even if notify never returns`() =
        withScriptedClient { (client, agent, unconnected) ->
            for (opening in allOpenings) {
                val sessionId = SessionId("cancel-at-marker-$opening")
                val entered = CompletableDeferred<Unit>()
                // Like a send to a UI channel whose consumer died together with the caller's scope.
                val operations = RecordingOperations(beforeOpened = {
                    entered.complete(Unit)
                    awaitCancellation()
                })
                val open = async { opening.open(client, sessionId, parameters, operations) }
                opening.answer(agent, agent.receiveRequest(opening.method), sessionId, "$opening")
                // The queue stays open while the marker is delivered, so this update goes into it behind the marker.
                val queued = text("queued-$opening")
                agent.sendUpdate(sessionId, queued)
                agent.awaitHandled()
                entered.await()

                open.cancel()
                // The bound only keeps a regression from hanging the test.
                assertNotNull(withTimeoutOrNull(5.seconds) { open.join() }, "$opening: cancelling the caller must end the opening")
                assertTrue(open.isCancelled, "$opening must end cancelled")
                unconnected.await(sessionId, queued)
                assertTrue(operations.updates.value.isEmpty(), "$opening: the operations of the failed opening get no update")

                assertHolderFailed(opening, client, agent, unconnected, sessionId)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a caller that times out while the marker is delivered fails the opening`() = withScriptedClient { (client, agent, unconnected) ->
        for (opening in allOpenings) {
            val sessionId = SessionId("timeout-at-marker-$opening")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val operations = RecordingOperations(beforeOpened = {
                entered.complete(Unit)
                release.await()
            })
            /*
             * The caller's timeout runs on virtual time, so it fires only when the test advances that time, once the
             * marker is being delivered. The opening itself runs on real threads.
             */
            val callerTime = UnconfinedTestDispatcher()
            val open = async(callerTime) {
                runCatching {
                    withTimeout(OPENING_TIMEOUT) {
                        withContext(Dispatchers.Default) { opening.open(client, sessionId, parameters, operations) }
                    }
                }
            }
            opening.answer(agent, agent.receiveRequest(opening.method), sessionId, "$opening")
            select {
                entered.onAwait {}
                open.onAwait {}
            }
            assertTrue(entered.isCompleted, "$opening: the opening must reach the marker before the timeout fires")
            callerTime.scheduler.advanceUntilIdle()

            // Only the timeout ends the delivery. The bound and the release keep a regression from hanging the test.
            withTimeoutOrNull(5.seconds) { open.join() }
            release.complete(Unit)
            val failure = open.await().exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException, "$opening must time out, got $failure")

            assertHolderFailed(opening, client, agent, unconnected, sessionId)
        }
    }

    @Test
    fun `a caller cancelled while an update queued after the marker is delivered fails the opening`() =
        withScriptedClient { (client, agent, unconnected) ->
            for (opening in allOpenings) {
                val sessionId = SessionId("cancel-after-marker-$opening")
                val queued = text("queued-$opening")
                val behind = text("behind-$opening")
                val held = HeldQueue(queued)
                val operations = held.operations
                val open = async { opening.open(client, sessionId, parameters, operations) }
                opening.answer(agent, agent.receiveRequest(opening.method), sessionId, "$opening")
                agent.sendUpdate(sessionId, queued)
                agent.sendUpdate(sessionId, behind)
                agent.awaitHandled()
                held.releaseOpened.complete(Unit)
                held.entered.await()

                // The queue is closed now, so this update takes the late path and waits for the opening's outcome.
                val late = text("late-$opening")
                agent.sendUpdate(sessionId, late)
                agent.awaitHandled()

                open.cancel()
                held.release.complete(Unit)
                open.join()
                assertTrue(open.isCancelled, "$opening must end cancelled")
                unconnected.await(sessionId, late)
                assertEquals(listOf<SessionUpdate>(behind, late), unconnected.updates.takeLast(2), "$opening")
                assertEquals(listOf<Any>(RecordingOperations.OPENED), operations.events.value, "$opening")

                assertHolderFailed(opening, client, agent, unconnected, sessionId)
            }
        }

    @Test
    fun `a notify that throws for a history update, the marker or an update queued after it fails the opening`() =
        withScriptedClient { (client, agent, unconnected) ->
            /*
             * A cancellation that the operations throw while the caller is active, as from a timeout inside a UI
             * callback, fails the opening like any other failure, instead of looking like a cancellation of the caller.
             */
            val kinds = listOf(
                Triple("failure", { throw IllegalStateException("notify failed") }, "notify failed"),
                Triple("cancellation", { throw CancellationException("notify cancelled itself") }, "ClientSessionOperations.notify was cancelled"),
            )
            for (opening in allOpenings) {
                for (stage in listOf("history", "marker", "after marker")) {
                    for ((kind, fail, message) in kinds) {
                        val case = "$opening, $stage, $kind"
                        val sessionId = SessionId("failing-$stage-$kind-$opening")
                        val history = text("history-$sessionId")
                        val queued = text("queued-$sessionId")
                        val behind = text("behind-$sessionId")
                        val releaseOpened = CompletableDeferred<Unit>()
                        val operations = RecordingOperations(
                            beforeOpened = { if (stage == "marker") fail() else releaseOpened.await() },
                            beforeEach = { update -> if (update == history || (stage == "after marker" && update == queued)) fail() },
                        )
                        val open = async { runCatching { opening.open(client, sessionId, parameters, operations) } }
                        val request = agent.receiveRequest(opening.method)
                        if (stage == "history") agent.sendUpdate(sessionId, history)
                        opening.answer(agent, request, sessionId, "$opening")
                        agent.sendUpdate(sessionId, queued)
                        agent.sendUpdate(sessionId, behind)
                        agent.awaitHandled()
                        releaseOpened.complete(Unit)

                        // On the JVM a CancellationException is an IllegalStateException too, so the type check excludes it.
                        val failure = open.await().exceptionOrNull()
                        assertTrue(failure is IllegalStateException && failure !is CancellationException, "$case: the opening must fail, got $failure")
                        // The coroutines debug agent may rethrow a copy of the failure, so compare the message.
                        assertEquals(message, failure.message, case)
                        unconnected.await(sessionId, behind)
                        val events = if (stage == "after marker") listOf<Any>(RecordingOperations.OPENED) else emptyList()
                        assertEquals(events, operations.events.value, case)

                        assertHolderFailed(opening, client, agent, unconnected, sessionId)
                    }
                }
            }
        }

    @Test
    fun `a factory that throws a cancellation fails the opening`() = withScriptedClient { (client, agent, unconnected) ->
        val factory = ClientOperationsFactory { _, _ -> throw CancellationException("createClientOperations cancelled itself") }
        for (opening in factoryOpenings) {
            val sessionId = SessionId("cancelling-factory-$opening")
            val open = async { runCatching { opening.openWithFactory(client, sessionId, parameters, factory) } }
            opening.answer(agent, agent.receiveRequest(opening.method), sessionId, "$opening")

            // On the JVM a CancellationException is an IllegalStateException too, so the type check excludes it.
            val failure = open.await().exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure !is CancellationException, "$opening: the opening must fail, got $failure")
            assertEquals("createClientOperations was cancelled", failure.message, "$opening")

            assertHolderFailed(opening, client, agent, unconnected, sessionId)
        }
    }

    /**
     * Asserts that the failed opening of [sessionId] delivered no marker, and that its holder failed, see
     * [assertHolderFailed].
     */
    private suspend fun CoroutineScope.assertNoMarkerAndHolderFailed(
        opening: RootOpening,
        client: Client,
        agent: ScriptedAgentTransport,
        unconnected: UnconnectedUpdates,
        sessionId: SessionId,
        operations: RecordingOperations,
    ) {
        assertTrue(operations.openedResponses.value.isEmpty(), "$opening: a failed opening delivers no marker")
        if (opening.factory) {
            assertTrue(operations.events.value.isEmpty(), "$opening: the factory of a failed opening is not called")
        }
        assertHolderFailed(opening, client, agent, unconnected, sessionId)
    }

    /**
     * Asserts that the failed opening of [sessionId] registered no session and failed its holder: a later update for
     * the id goes to the unconnected handler, so does an update for an unknown id, because no opening is in progress
     * any more, and a new load of the id works.
     */
    private suspend fun CoroutineScope.assertHolderFailed(
        opening: RootOpening,
        client: Client,
        agent: ScriptedAgentTransport,
        unconnected: UnconnectedUpdates,
        sessionId: SessionId,
    ) {
        assertFailsWith<IllegalStateException>("$opening: a failed opening registers no session") { client.getSession(sessionId) }

        val afterFailure = text("after-failure-$sessionId")
        agent.sendUpdate(sessionId, afterFailure)
        unconnected.await(sessionId, afterFailure)
        val unknownSession = SessionId("unknown-after-$sessionId")
        val forUnknownSession = text("unknown-after-failure-$sessionId")
        agent.sendUpdate(unknownSession, forUnknownSession)
        unconnected.await(unknownSession, forUnknownSession)

        val retried = RecordingOperations()
        val retry = async { client.loadSession(sessionId, parameters, retried) }
        val response = loadResponse(agent, agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName), "retry")
        assertSame(retry.await(), client.getSession(sessionId))
        retried.awaitEvents(1)
        assertEquals(listOf<AcpCreatedSessionResponse?>(response), retried.openedResponses.value)
    }

    /**
     * Operations whose marker waits for [releaseOpened], and whose delivery of [queued] completes [entered] and waits
     * for [release].
     */
    private class HeldQueue(queued: SessionUpdate) {
        val releaseOpened = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val operations = RecordingOperations(
            beforeOpened = { releaseOpened.await() },
            beforeEach = { update ->
                if (update == queued) {
                    entered.complete(Unit)
                    release.await()
                }
            },
        )
    }

    /**
     * A caller dispatcher with one thread, which [occupy] holds until [release], so a call on it can't resume.
     */
    private class OccupiableCaller : AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor()
        private var released = CountDownLatch(0)
        val dispatcher = executor.asCoroutineDispatcher()

        fun occupy() {
            val occupied = CountDownLatch(1)
            val release = CountDownLatch(1).also { released = it }
            executor.execute {
                occupied.countDown()
                release.await()
            }
            occupied.await()
        }

        fun release() {
            released.countDown()
        }

        override fun close() {
            // Released on failure too, so the thread can end.
            release()
            dispatcher.close()
        }
    }

    private companion object {
        private const val ROUNDS = 100
        private val OPENING_TIMEOUT = 500.milliseconds
    }
}
