package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.LoadSessionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * When the last session initialization ends, `Client` reaps speculative [ClientSessionHolder] holders that no initialization claimed.
 * The `session/update` handler may have looked such a holder up just before the reap and only queue into it afterwards.
 * Both steps are non-suspending, so this interleaving needs real parallelism through `Client`;
 * these tests put the holder into the same states directly.
 *
 * The early delivery tests cover the order and the failure of the delivery to a holder that `Client.loadSession` with a
 * [ClientSessionOperations] argument opens.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class ClientSessionHolderTest {
    private val queuedUpdate = SessionUpdate.AgentMessageChunk(ContentBlock.Text("queued"))
    private val lateUpdate = SessionUpdate.AgentMessageChunk(ContentBlock.Text("late"))
    private val response = LoadSessionResponse()
    private val parameters = SessionCreationParameters(cwd = "/root", mcpServers = emptyList())
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val protocol = Protocol(scope, FrameRecordingTransport())

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `update and marker for a reaped holder are reported as undelivered instead of failing`() = runTest {
        val holder = holder()
        holder.recordOpening(replayRequested = true, parameters)
        holder.failAndDrainQueue(AcpExpectedError("Session session-9 not found")) { _, _ -> }

        assertFalse(holder.handleOrQueue(QueuedItem.Update(lateUpdate, null)))
        assertFalse(holder.queueOpened(response), "the marker goes only into an open queue")
    }

    @Test
    fun `update arriving during the reap is reported after the queued updates are drained`() = runTest {
        val holder = holder()
        assertTrue(holder.handleOrQueue(QueuedItem.Update(queuedUpdate, null)))

        val events = mutableListOf<String>()
        val releaseDrain = CompletableDeferred<Unit>()
        launch {
            holder.failAndDrainQueue(AcpExpectedError("Session session-9 not found")) { update, _ ->
                releaseDrain.await()
                events += "drained $update"
            }
        }
        // The reap has closed the channel and is suspended while handing the queued update over.
        runCurrent()

        val late = async {
            holder.handleOrQueue(QueuedItem.Update(lateUpdate, null)).also { events += "late update delivered: $it" }
        }
        runCurrent()
        assertFalse(late.isCompleted, "the late update must wait until the queued updates are drained")

        releaseDrain.complete(Unit)
        assertFalse(late.await())
        assertEquals(listOf("drained $queuedUpdate", "late update delivered: false"), events)
    }

    @Test
    fun `early delivery hands the queued updates and the arriving updates to the operations in arrival order`() = runTest {
        val holder = holder()
        assertTrue(holder.handleOrQueue(QueuedItem.Update(queuedUpdate, null)))
        holder.recordOpening(replayRequested = true, parameters)

        val operations = Recorder()
        val delivery = async { holder.deliverEarly(operations) }
        runCurrent()
        assertEquals(listOf<SessionUpdate>(queuedUpdate), operations.updates)

        assertTrue(holder.handleOrQueue(QueuedItem.Update(lateUpdate, null)))
        assertTrue(holder.queueOpened(response))
        assertSame(response, delivery.await()?.response)
        assertEquals(listOf<SessionUpdate>(queuedUpdate, lateUpdate), operations.updates)
    }

    @Test
    fun `early delivery hands one update at a time to the operations`() = runTest {
        val holder = holder()
        val releaseFirst = CompletableDeferred<Unit>()
        val operations = Recorder(beforeEach = { update -> if (update == queuedUpdate) releaseFirst.await() })
        holder.recordOpening(replayRequested = true, parameters)
        val delivery = launch { holder.deliverEarly(operations) }

        assertTrue(holder.handleOrQueue(QueuedItem.Update(queuedUpdate, null)))
        assertTrue(holder.handleOrQueue(QueuedItem.Update(lateUpdate, null)))
        holder.queueOpened(response)
        runCurrent()
        assertTrue(operations.updates.isEmpty(), "the second update must wait until the operations return from the first")

        releaseFirst.complete(Unit)
        delivery.join()
        assertEquals(listOf<SessionUpdate>(queuedUpdate, lateUpdate), operations.updates)
    }

    @Test
    fun `updates left by a failed early delivery go to the unconnected handler and later updates are undelivered`() = runTest {
        val holder = holder()
        val failure = IllegalStateException("notify failed")
        val delivery = async { runCatching { holder.deliverEarly(Recorder(beforeEach = { throw failure })) } }
        assertTrue(holder.handleOrQueue(QueuedItem.Update(queuedUpdate, null)))
        assertTrue(holder.handleOrQueue(QueuedItem.Update(lateUpdate, null)))
        assertEquals(failure, delivery.await().exceptionOrNull())

        val unconnected = mutableListOf<SessionUpdate>()
        holder.failAndDrainQueue(IllegalStateException("load failed")) { update, _ -> unconnected += update }
        assertEquals(listOf<SessionUpdate>(lateUpdate), unconnected)
        assertFalse(holder.handleOrQueue(QueuedItem.Update(SessionUpdate.AgentMessageChunk(ContentBlock.Text("after")), null)))
    }

    private fun holder() = RootSessionHolder(SessionId("session"), ClientSessionRegistry(null, protocol, scope))
}
