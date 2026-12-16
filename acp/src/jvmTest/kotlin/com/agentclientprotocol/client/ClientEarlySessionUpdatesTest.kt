@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.ForkSessionResponse
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.NewSessionResponse
import com.agentclientprotocol.model.ResumeSessionResponse
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionMode
import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.SessionModeState
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * `Client.loadSession` and `Client.resumeSession` with a [ClientSessionOperations] argument deliver each
 * `session/update` of the session before the agent answers. The tests play the agent on a scripted transport, so
 * they control the exact wire order of the updates and the answer.
 */
class ClientEarlySessionUpdatesTest {
    private val parameters = SessionCreationParameters(cwd = ".", mcpServers = emptyList())

    @Test
    fun `load delivers replayed updates before the agent answers`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("early-load")
        val operations = RecordingOperations()
        val load = async { client.loadSession(sessionId, parameters, operations) }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        val replay = (1..3).map { text("replay-$it") }
        replay.forEach { agent.sendUpdate(sessionId, it) }

        operations.awaitCount(replay.size)
        assertFalse(load.isCompleted, "the replay must reach the operations before the answer")

        agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        val session = load.await()
        assertSame(operations, session.operations)

        val later = text("after-answer")
        agent.sendUpdate(sessionId, later)
        operations.awaitUpdate(later)
        assertEquals(replay + later, operations.updates.value, "each update reaches the operations exactly once")
    }

    @Test
    fun `resume delivers updates before the agent answers`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("early-resume")
        val operations = RecordingOperations()
        val resume = async { client.resumeSession(sessionId, parameters, operations) }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionResume.methodName)
        val early = text("before-resume-answer")
        agent.sendUpdate(sessionId, early)

        operations.awaitUpdate(early)
        assertFalse(resume.isCompleted)

        agent.answer(request, AcpMethod.AgentMethods.V1.SessionResume.responseSerializer, ResumeSessionResponse())
        assertSame(operations, resume.await().operations)
        assertEquals(listOf<SessionUpdate>(early), operations.updates.value)
    }

    // TODO remove the currentMode assertion together with the deprecated ClientSession.currentMode.
    @Test
    @Suppress("DEPRECATION")
    fun `updates racing the answer keep their order and arrive once`() = withScriptedClient { (client, agent) ->
        /*
         * The answer and the updates after it are put on the wire back to back, so the client switches from
         * early delivery to the session while those updates are handled. Each round can take either side.
         */
        repeat(RACE_ROUNDS) { round ->
            val sessionId = SessionId("race-$round")
            val operations = RecordingOperations()
            val load = async { client.loadSession(sessionId, parameters, operations) }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)

            val beforeAnswer = listOf(text("$round-1"), SessionUpdate.CurrentModeUpdate(PLAN), text("$round-2"))
            val afterAnswer = listOf(text("$round-3"), SessionUpdate.CurrentModeUpdate(REVIEW), text("$round-4"))
            beforeAnswer.forEach { agent.sendUpdate(sessionId, it) }
            agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse(modes = modes()))
            afterAnswer.forEach { agent.sendUpdate(sessionId, it) }

            val session = load.await()
            operations.awaitCount(beforeAnswer.size + afterAnswer.size)
            assertEquals(beforeAnswer + afterAnswer, operations.updates.value, "round $round")
            assertEquals(REVIEW, session.currentMode.value, "round $round")
        }
    }

    /*
     * TODO remove the currentMode assertion together with the deprecated ClientSession.currentMode. It pins the
     *  replayed mode over the newer one from the response, which is the reason for the deprecation.
     */
    @Test
    @Suppress("DEPRECATION")
    fun `the answer waits for an early update that the operations still handle`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("slow-early-update")
        val releaseModeUpdate = CompletableDeferred<Unit>()
        val operations = RecordingOperations(beforeEach = { update ->
            if (update is SessionUpdate.CurrentModeUpdate) releaseModeUpdate.await()
        })
        val load = async { client.loadSession(sessionId, parameters, operations) }
        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)

        val modeUpdate = SessionUpdate.CurrentModeUpdate(PLAN)
        val afterAnswer = text("after-answer")
        agent.sendUpdate(sessionId, modeUpdate)
        agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse(modes = modes()))
        agent.sendUpdate(sessionId, afterAnswer)
        agent.awaitHandled()

        assertNull(
            withTimeoutOrNull(200.milliseconds) { load.await() },
            "the session must not take over while an early update is still in the operations",
        )

        releaseModeUpdate.complete(Unit)
        val session = load.await()
        operations.awaitUpdate(afterAnswer)
        assertEquals(listOf(modeUpdate, afterAnswer), operations.updates.value)
        assertEquals(PLAN, session.currentMode.value, "the session applies the mode of the early update")
    }

    /*
     * TODO remove the currentMode and configOptions assertions together with the deprecated ClientSession.currentMode
     *  and ClientSession.configOptions. They pin the replayed state over the newer state from the response, which is
     *  the reason for the deprecation.
     */
    @Test
    @Suppress("DEPRECATION")
    fun `mode and config options after an early load equal those after a buffered load`() = withScriptedClient { (client, agent) ->
        val replay = listOf(
            SessionUpdate.CurrentModeUpdate(PLAN),
            SessionUpdate.ConfigOptionUpdate(listOf(SessionConfigOption.boolean("thinking", "Thinking", currentValue = true))),
            text("history"),
        )
        val response = LoadSessionResponse(
            modes = modes(),
            configOptions = listOf(SessionConfigOption.boolean("thinking", "Thinking", currentValue = false)),
        )

        suspend fun load(sessionId: SessionId, open: suspend (ClientSessionOperations) -> ClientSession): ClientSession {
            val operations = RecordingOperations()
            val load = async { open(operations) }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            replay.forEach { agent.sendUpdate(sessionId, it) }
            agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, response)
            return load.await().also { operations.awaitCount(replay.size) }
        }

        val buffered = load(SessionId("buffered")) { operations ->
            client.loadSession(SessionId("buffered"), parameters) { _, _ -> operations }
        }
        val early = load(SessionId("early")) { operations ->
            client.loadSession(SessionId("early"), parameters, operations)
        }

        assertEquals(PLAN, buffered.currentMode.value)
        assertEquals(buffered.currentMode.value, early.currentMode.value)
        assertEquals(buffered.configOptions.value, early.configOptions.value)
        assertEquals(replay[1].let { (it as SessionUpdate.ConfigOptionUpdate).configOptions }, early.configOptions.value)
    }

    @Test
    fun `failed load releases the session id`() {
        withScriptedClient { (client, agent, unconnected) ->
            val sessionId = SessionId("failing-load")
            val failedOperations = RecordingOperations()
            val failedLoad = async { runCatching { client.loadSession(sessionId, parameters, failedOperations) } }

            val failedRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            val replay = text("replay-of-failed-load")
            agent.sendUpdate(sessionId, replay)
            failedOperations.awaitUpdate(replay)
            agent.fail(failedRequest)
            assertTrue(failedLoad.await().isFailure, "the load must fail")

            val afterFailure = text("after-failure")
            agent.sendUpdate(sessionId, afterFailure)
            unconnected.await(sessionId, afterFailure)
            assertEquals(listOf<SessionUpdate>(replay), failedOperations.updates.value)

            val operations = RecordingOperations()
            val retry = async { client.loadSession(sessionId, parameters, operations) }
            val retryRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            val retryReplay = text("replay-of-retry")
            agent.sendUpdate(sessionId, retryReplay)
            agent.answer(retryRequest, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
            retry.await()

            operations.awaitUpdate(retryReplay)
            assertEquals(listOf<SessionUpdate>(retryReplay), operations.updates.value)
            assertEquals(listOf<SessionUpdate>(replay), failedOperations.updates.value)
        }
    }

    @Test
    fun `early load takes over updates buffered for its session id`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("buffered-before-load")
        val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
        val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

        // While session/new runs, the client buffers an update for an unknown id in case the id is the new one.
        val buffered = text("buffered")
        agent.sendUpdate(sessionId, buffered)
        agent.awaitHandled()

        val operations = RecordingOperations()
        val load = async { client.loadSession(sessionId, parameters, operations) }
        val loadRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        operations.awaitUpdate(buffered)

        val replay = text("replay")
        agent.sendUpdate(sessionId, replay)
        operations.awaitUpdate(replay)
        agent.answer(loadRequest, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        load.await()
        assertEquals(listOf<SessionUpdate>(buffered, replay), operations.updates.value)

        agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new")))
        newSession.await()
    }

    @Test
    fun `factory load still buffers updates until the agent answers`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("factory-load")
        val operations = RecordingOperations()
        val factoryCalls = atomic(0)
        val load = async {
            client.loadSession(sessionId, parameters) { _, _ ->
                factoryCalls.incrementAndGet()
                operations
            }
        }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        val replay = text("replay")
        agent.sendUpdate(sessionId, replay)
        agent.awaitHandled()
        assertTrue(operations.updates.value.isEmpty(), "the factory overload must not deliver before the answer")
        assertEquals(0, factoryCalls.value)

        agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        load.await()
        operations.awaitUpdate(replay)
        assertEquals(listOf<SessionUpdate>(replay), operations.updates.value)
        assertEquals(1, factoryCalls.value)
    }

    @Test
    fun `a failing notify fails the load and sends the later updates to the unconnected handler`() {
        withScriptedClient { (client, agent, unconnected) ->
            val sessionId = SessionId("failing-notify")
            // A pending session/new makes the client buffer the update for the not yet loaded id.
            val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)
            val buffered = text("buffered")
            agent.sendUpdate(sessionId, buffered)
            agent.awaitHandled()

            val failure = IllegalStateException("notify failed")
            val operations = RecordingOperations(beforeEach = { throw failure })
            // The failure can cancel the request before it goes out, so the test does not wait for the request.
            val load = async { runCatching { client.loadSession(sessionId, parameters, operations) } }
            // The coroutines debug agent may rethrow a copy of the failure, so compare the message.
            assertEquals(failure.message, load.await().exceptionOrNull()?.message)

            // While session/new runs, a later update waits for a possible retry, then goes to the handler at the reap.
            val afterFailure = text("after-failure")
            agent.sendUpdate(sessionId, afterFailure)
            agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new")))
            newSession.await()
            unconnected.await(sessionId, afterFailure)
            assertTrue(operations.updates.value.isEmpty(), "the operations of the failed load get no update")
        }
    }

    @Test
    fun `a load cancelled during the early delivery sends the later updates to the unconnected handler`() {
        withScriptedClient { (client, agent, unconnected) ->
            val sessionId = SessionId("cancelled-load")
            val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

            val entered = CompletableDeferred<Unit>()
            val operations = RecordingOperations(beforeEach = {
                entered.complete(Unit)
                awaitCancellation()
            })
            val load = async { client.loadSession(sessionId, parameters, operations) }
            agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            agent.sendUpdate(sessionId, text("replay"))
            entered.await()
            val queued = text("queued")
            agent.sendUpdate(sessionId, queued)
            agent.awaitHandled()

            load.cancelAndJoin()
            unconnected.await(sessionId, queued)

            // While session/new runs, a later update waits for a possible retry, then goes to the handler at the reap.
            val afterCancel = text("after-cancel")
            agent.sendUpdate(sessionId, afterCancel)
            agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new")))
            newSession.await()
            unconnected.await(sessionId, afterCancel)
            assertTrue(operations.updates.value.isEmpty(), "the operations of the cancelled load get no update")
        }
    }

    @Test
    fun `a notify that times out fails the load and sends the later updates to the unconnected handler`() {
        withScriptedClient { (client, agent, unconnected) ->
            val sessionId = SessionId("timed-out-notify")
            val timedOut = CompletableDeferred<Unit>()
            // A cancellation that is not the caller's own, as from a timeout inside a UI callback.
            val operations = RecordingOperations(beforeEach = {
                try {
                    withTimeout(10.milliseconds) { awaitCancellation() }
                } finally {
                    timedOut.complete(Unit)
                }
            })
            val load = async { runCatching { client.loadSession(sessionId, parameters, operations) } }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            agent.sendUpdate(sessionId, text("replay"))
            timedOut.await()

            val afterTimeout = listOf(text("after-timeout-1"), text("after-timeout-2"))
            afterTimeout.forEach { agent.sendUpdate(sessionId, it) }
            agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())

            assertTrue(load.await().exceptionOrNull() is IllegalStateException, "the load must fail")
            unconnected.awaitCount(afterTimeout.size)
            assertEquals(afterTimeout, unconnected.updates)
            assertTrue(operations.updates.value.isEmpty(), "the operations of the failed load get no update")
        }
    }

    @Test
    fun `a throwing unconnected handler neither replaces the load failure nor stops the drain`() {
        val queued = listOf(text("queued-1"), text("queued-2"))
        withScriptedClient(onUnconnected = { _, update -> if (update == queued.first()) error("global boom") }) { (client, agent, unconnected) ->
            val sessionId = SessionId("throwing-global-handler")
            val entered = CompletableDeferred<Unit>()
            val operations = RecordingOperations(beforeEach = {
                entered.complete(Unit)
                awaitCancellation()
            })
            val load = async { runCatching { client.loadSession(sessionId, parameters, operations) } }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            agent.sendUpdate(sessionId, text("replay"))
            entered.await()
            queued.forEach { agent.sendUpdate(sessionId, it) }
            agent.awaitHandled()

            agent.fail(request)
            assertEquals("load failed", load.await().exceptionOrNull()?.message)
            unconnected.awaitCount(queued.size)
            assertEquals(queued, unconnected.updates)
        }
    }

    @Test
    fun `a failed factory hands the queued updates to the unconnected handler at once`() {
        withScriptedClient { (client, agent, unconnected) ->
            val sessionId = SessionId("failing-factory")
            // A pending session/new delays the reap, so only the failure itself can drain the queue.
            val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

            val load = async { runCatching { client.loadSession(sessionId, parameters) { _, _ -> error("factory failed") } } }
            val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            val replay = text("replay")
            agent.sendUpdate(sessionId, replay)
            agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
            assertTrue(load.await().isFailure)
            unconnected.await(sessionId, replay)

            agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new")))
            newSession.await()
        }
    }

    @Test
    fun `a second load of an open session fails before its request`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("open-twice")
        val first = RecordingOperations()
        val load = async { client.loadSession(sessionId, parameters, first) }
        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        agent.answer(request, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        val session = load.await()

        val second = runCatching { client.loadSession(sessionId, parameters, RecordingOperations()) }
        assertTrue(second.exceptionOrNull() is IllegalStateException)
        val factory = runCatching { client.loadSession(sessionId, parameters) { _, _ -> RecordingOperations() } }
        assertTrue(factory.exceptionOrNull() is IllegalStateException)
        agent.assertNoRequest()
        assertSame(session, client.getSession(sessionId))

        val update = text("update")
        agent.sendUpdate(sessionId, update)
        first.awaitUpdate(update)
    }

    @Test
    fun `a load with operations fails before its request while a factory load is in flight`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("factory-and-early")
        val factoryOperations = RecordingOperations()
        val factoryLoad = async { client.loadSession(sessionId, parameters) { _, _ -> factoryOperations } }
        val factoryRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)

        val operations = RecordingOperations()
        val earlyLoad = runCatching { client.loadSession(sessionId, parameters, operations) }
        assertTrue(earlyLoad.exceptionOrNull() is IllegalStateException)
        agent.assertNoRequest()

        val replay = text("replay")
        agent.sendUpdate(sessionId, replay)
        agent.answer(factoryRequest, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        assertSame(factoryLoad.await(), client.getSession(sessionId))
        factoryOperations.awaitUpdate(replay)
        assertTrue(operations.updates.value.isEmpty(), "the refused load gets no update")
    }

    @Test
    fun `a load with operations after a failed factory load gets only its own updates`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("early-after-failed-factory")
        // A pending session/new delays the reap of the failed holder.
        val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
        val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

        val failedLoad = async { runCatching { client.loadSession(sessionId, parameters) { _, _ -> RecordingOperations() } } }
        val failedRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        agent.sendUpdate(sessionId, text("replay-of-failed-load"))
        agent.fail(failedRequest)
        assertTrue(failedLoad.await().isFailure)

        val operations = RecordingOperations()
        val retry = async { client.loadSession(sessionId, parameters, operations) }
        val retryRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
        val replay = text("replay-of-retry")
        agent.sendUpdate(sessionId, replay)
        agent.answer(retryRequest, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
        assertSame(retry.await(), client.getSession(sessionId))
        operations.awaitUpdate(replay)
        assertEquals(listOf<SessionUpdate>(replay), operations.updates.value)

        agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new")))
        newSession.await()
    }

    @Test
    fun `a retry after a failed load gets the updates while another session initializes`() = withScriptedClient { (client, agent) ->
        suspend fun retryAfterFailure(sessionId: SessionId, load: suspend (ClientSessionOperations) -> ClientSession) {
            val newSession = async { client.newSession(parameters) { _, _ -> RecordingOperations() } }
            val newRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)

            val failedLoad = async { runCatching { load(RecordingOperations()) } }
            agent.fail(agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName))
            assertTrue(failedLoad.await().isFailure)

            val operations = RecordingOperations()
            val retry = async { load(operations) }
            val retryRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionLoad.methodName)
            val replay = text("replay-of-retry")
            agent.sendUpdate(sessionId, replay)
            agent.answer(retryRequest, AcpMethod.AgentMethods.V1.SessionLoad.responseSerializer, LoadSessionResponse())
            assertSame(retry.await(), client.getSession(sessionId))
            operations.awaitUpdate(replay)

            agent.answer(newRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(SessionId("new-${sessionId.value}")))
            newSession.await()
        }

        val early = SessionId("retry-early")
        retryAfterFailure(early) { client.loadSession(early, parameters, it) }
        val factory = SessionId("retry-factory")
        retryAfterFailure(factory) { operations -> client.loadSession(factory, parameters) { _, _ -> operations } }
    }

    @Test
    fun `new session with operations delivers buffered updates and setup after the answer`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("new-with-operations")
        val operations = RecordingOperations()
        val newSession = async { client.newSession(parameters, operations) }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)
        val before = listOf(text("before-1"), text("before-2"))
        before.forEach { agent.sendUpdate(sessionId, it) }
        agent.awaitHandled()
        assertTrue(operations.events.value.isEmpty(), "the operations wait for the answer")

        agent.answer(request, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(sessionId))
        val session = newSession.await()
        assertSame(operations, session.operations)
        operations.awaitEvents(before.size + 1)
        assertEquals(listOf<Any>(before[0], before[1], RecordingOperations.SETUP), operations.events.value)

        val later = text("after-answer")
        agent.sendUpdate(sessionId, later)
        operations.awaitUpdate(later)
        assertEquals(before + later, operations.updates.value)
    }

    @Test
    fun `fork session with operations delivers buffered updates after the answer`() = withScriptedClient { (client, agent) ->
        val sessionId = SessionId("fork-with-operations")
        val operations = RecordingOperations()
        val fork = async { client.forkSession(SessionId("parent"), parameters, operations) }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionFork.methodName)
        val before = text("before-fork")
        agent.sendUpdate(sessionId, before)
        agent.awaitHandled()
        assertTrue(operations.events.value.isEmpty(), "the operations wait for the answer")

        agent.answer(request, AcpMethod.AgentMethods.V1.SessionFork.responseSerializer, ForkSessionResponse(sessionId))
        val session = fork.await()
        assertSame(operations, session.operations)
        operations.awaitEvents(2)
        assertEquals(listOf<Any>(before, RecordingOperations.SETUP), operations.events.value)

        val later = text("after-fork")
        agent.sendUpdate(sessionId, later)
        operations.awaitUpdate(later)
        assertEquals(listOf(before, later), operations.updates.value)
    }

    @Test
    fun `a failing notify in the new session operations releases the id for a retry`() = withScriptedClient { (client, agent, unconnected) ->
        val sessionId = SessionId("failing-new-operations")
        val failure = IllegalStateException("notify failed")
        val failedOperations = RecordingOperations(beforeEach = { throw failure })
        val newSession = async { runCatching { client.newSession(parameters, failedOperations) } }

        val request = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)
        val buffered = text("buffered")
        agent.sendUpdate(sessionId, buffered)
        agent.awaitHandled()
        agent.answer(request, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(sessionId))
        assertEquals(failure.message, newSession.await().exceptionOrNull()?.message)

        val afterFailure = text("after-failure")
        agent.sendUpdate(sessionId, afterFailure)
        unconnected.await(sessionId, afterFailure)

        val operations = RecordingOperations()
        val retry = async { client.newSession(parameters, operations) }
        val retryRequest = agent.receiveRequest(AcpMethod.AgentMethods.V1.SessionNew.methodName)
        val retryBuffered = text("retry-buffered")
        agent.sendUpdate(sessionId, retryBuffered)
        agent.awaitHandled()
        agent.answer(retryRequest, AcpMethod.AgentMethods.V1.SessionNew.responseSerializer, NewSessionResponse(sessionId))
        retry.await()
        operations.awaitEvents(2)
        assertEquals(listOf<Any>(retryBuffered, RecordingOperations.SETUP), operations.events.value)
    }

    private fun modes() = SessionModeState(
        currentModeId = SessionModeId("default"),
        availableModes = listOf(SessionMode(SessionModeId("default"), "Default"), SessionMode(PLAN, "Plan"), SessionMode(REVIEW, "Review")),
    )

    private companion object {
        private const val RACE_ROUNDS = 500
        private val PLAN = SessionModeId("plan")
        private val REVIEW = SessionModeId("review")
    }
}
