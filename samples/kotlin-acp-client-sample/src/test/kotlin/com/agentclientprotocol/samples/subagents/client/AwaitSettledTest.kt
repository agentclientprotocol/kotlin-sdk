@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.samples.subagents.client

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.client.SubagentOperations
import com.agentclientprotocol.client.baseClientSession
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.model.SubagentCapabilities
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.samples.subagents.Transcript
import com.agentclientprotocol.samples.subagents.agent.DelegatingAgentSupport
import com.agentclientprotocol.samples.subagents.agent.NATIVE_AGENT_REQUEST
import com.agentclientprotocol.samples.support.createInMemoryTransportPair
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The client's wait before the root's close, when a subagent's stream lags behind the root's: the announcement of a
 * nested subagent is still queued on that stream when the turn ends.
 */
class AwaitSettledTest {
    @Test
    fun `the wait covers the relayed worker announced on the planner's lagging stream`() =
        assertWaitCovers(lagging = SessionId("relay-planner"), nested = SessionId("relay-notes"))

    @Test
    fun `the wait covers the probe announced on the tester's lagging stream`() =
        assertWaitCovers(lagging = SessionId("tester"), nested = SessionId("tester-probe"))

    /**
     * Runs both prompts of the script while the stream of [lagging] is held in `createSubagentOperations` for
     * [nested], so the announcement of [nested] and the updates behind it wait. Every listed subagent has then opened
     * and gone idle, and the wait must still not return before [nested] is listed.
     *
     * The hold is on the announcement itself, not on an update before it: the agent sends a relayed worker's own
     * updates from its events and the announcement of its child from the relay, so either may come first.
     */
    private fun assertWaitCovers(lagging: SessionId, nested: SessionId) = runBlocking {
        withTimeout(30.seconds) {
            coroutineScope {
                val transports = createInMemoryTransportPair()
                val agentProtocol = Protocol(this, transports.agent)
                Agent(agentProtocol, DelegatingAgentSupport(Transcript {}))
                agentProtocol.start()
                val clientProtocol = Protocol(this, transports.client)
                val client = Client(clientProtocol)
                clientProtocol.start()

                val view = ClientTranscript(Transcript {})
                val user = ScriptedUser(view)
                val userJob = launch { user.run() }
                val held = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                try {
                    val capabilities = ClientCapabilities(subagents = SubagentCapabilities())
                    client.initialize(ClientInfo(capabilities = capabilities, implementation = Implementation("test", "1")))
                    val parameters = SessionCreationParameters("/work/project", emptyList())
                    val session = client.newSession(
                        parameters,
                        HoldingOperations(RootClientSessionOperations(view, user), lagging, nested, held, release),
                    )
                    val requests = listOf("Review, clean up and test the change", "Ask the $NATIVE_AGENT_REQUEST to plan")
                    for (request in requests) session.prompt(listOf(ContentBlock.Text(request))).collect {}

                    held.await()
                    view.awaitUntil {
                        val all = session.subagents.descendants()
                        all.all(view::isSetUp) && all.all { it.state is StateUpdate.Idle || it.state is StateUpdate.Unknown }
                    }
                    assertTrue(nested !in session.subagents.descendants().map { it.sessionId }, "$nested waits behind")

                    // Undispatched, so a wait that is already satisfied returns before the release.
                    var listedOnReturn: List<SessionId>? = null
                    val settled = launch(start = CoroutineStart.UNDISPATCHED) {
                        view.awaitSettled(session, scriptedSubagents)
                        listedOnReturn = session.subagents.descendants().map { it.sessionId }
                    }
                    release.complete(Unit)
                    settled.join()
                    val listed = assertNotNull(listedOnReturn)
                    assertTrue(nested in listed, "the wait returned before $nested was listed: $listed")
                } finally {
                    release.complete(Unit)
                    userJob.cancel()
                    clientProtocol.close()
                    agentProtocol.close()
                }
            }
        }
    }

    /**
     * Delegates to the sample's operations, and holds the setup of [nested] on the stream of [lagging] until
     * [release]. The stream's later updates wait behind it, as `createSubagentOperations` documents.
     */
    private class HoldingOperations(
        private val inner: ClientSessionOperations,
        private val lagging: SessionId,
        private val nested: SessionId,
        private val held: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : ClientSessionOperations by inner, SubagentOperations {
        override suspend fun createSubagentOperations(sessionId: SessionId): ClientSessionOperations {
            val parentSessionId = currentCoroutineContext().baseClientSession.sessionId
            if (parentSessionId == lagging && sessionId == nested && held.complete(Unit)) release.await()
            val operations = (inner as SubagentOperations).createSubagentOperations(sessionId)
            return HoldingOperations(operations, lagging, nested, held, release)
        }
    }
}
