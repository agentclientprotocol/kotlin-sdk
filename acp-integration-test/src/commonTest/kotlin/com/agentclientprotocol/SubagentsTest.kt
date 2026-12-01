@file:OptIn(UnstableApi::class)

package com.agentclientprotocol

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.agent.AgentSubagentFactory
import com.agentclientprotocol.agent.client
import com.agentclientprotocol.agent.subagents
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.client.ClientSession
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.framework.ProtocolDriver
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.IdleStopReason
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import com.agentclientprotocol.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An agent and a client of this SDK exchange subagents: the agent's app announces children, and the client's app
 * observes them through `notify` and [com.agentclientprotocol.client.ClientSubagentSession]. Each test runs on every
 * transport of the module.
 *
 * Each subagent message crosses a real transport here, in each direction. A rule that one runtime decides alone is
 * tested in that runtime's own tests.
 *
 * Most tests act as the agent's app from the test body, through the `subagents` and `client` that the root session's
 * context gives, because a root's updates reach `notify` only outside a prompt turn: during a turn they go to the
 * prompt's flow. Streams of different sessions are delivered concurrently, so a test checks the order within one
 * stream, and waits for the last event of a stream instead of sleeping.
 */
abstract class SubagentsTest(protocolDriver: ProtocolDriver) : ProtocolDriver by protocolDriver {
    private val rootId = SessionId("root-1")
    private val childId = SessionId("child-1")
    private val grandchildId = SessionId("grandchild-1")
    private val params = SessionCreationParameters("/work", emptyList())
    private val promptText = listOf(ContentBlock.Text("go"))
    private val toolCall = SessionUpdate.ToolCallUpdate(ToolCallId("edit-1"), title = "Edit Foo.kt")

    /**
     * A root opened with `session/new`, the operations the client built, and the root's context on the agent's side.
     */
    private data class OpenRoot(val world: SubagentWorld, val session: ClientSession, val context: CoroutineContext)

    private suspend fun connect(clientProtocol: Protocol, agentProtocol: Protocol, support: ScriptedAgentSupport): Client {
        Agent(agentProtocol, support)
        return Client(clientProtocol).also { it.initialize(ClientInfo(capabilities = subagentClientCapabilities)) }
    }

    private suspend fun openRoot(
        clientProtocol: Protocol,
        agentProtocol: Protocol,
        configureRoot: ScriptedRoot.() -> Unit = {},
        configureOperations: (TreeOps) -> Unit = {},
    ): OpenRoot {
        val support = ScriptedAgentSupport().apply { newRoot(rootId, configureRoot) }
        val client = connect(clientProtocol, agentProtocol, support)
        val world = SubagentWorld().apply { configure = configureOperations }
        val session = client.newSession(params) { id, _ -> world.create(id) }
        return OpenRoot(world, session, support.rootContext())
    }

    private suspend fun ClientSession.runTurn(): List<Event> = withTimeout(subagentTimeout) { prompt(promptText).toList() }

    private suspend fun <T> CompletableDeferred<T>.awaitTimed(): T = withTimeout(subagentTimeout) { await() }

    // 1. Announcement during a prompt

    @Test
    fun `a child announced during a prompt is delivered to the prompt flow and listed after it`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val delegate = SessionUpdate.ToolCall(
                ToolCallId("delegate"), "Delegate", content = listOf(ToolCallContent.Session(childId)),
            )
            val (world, session) = openRoot(clientProtocol, agentProtocol, configureRoot = {
                promptScript = {
                    val context = currentCoroutineContext()
                    context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                        ctx.client.notify(announcement(childId, title = "Reviewer", description = "Reviews the diff"))
                        ScriptedChild()
                    })
                    context.client.notify(delegate)
                }
            })

            val events = session.runTurn()

            val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
            assertEquals(
                listOf(announcement(childId, title = "Reviewer", description = "Reviews the diff"), delegate),
                updates,
                "the announcement comes before the tool call that points at the child",
            )
            val child = session.subagents.single()
            assertEquals(childId, child.sessionId)
            assertEquals("Reviewer", child.title)
            assertEquals("Reviews the diff", child.description)
            assertEquals(listOf(rootId, childId), world.all.map { it.sessionId })
        }

    // 2. A live child and its own child

    @Test
    fun `a live child reports its work and updates on the right streams in order`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val toolCallSent = CompletableDeferred<Unit>()
            val childFinished = CompletableDeferred<Unit>()
            val task = SessionUpdate.SessionMessage(
                MessageId("task-1"),
                senderSessionId = MaybeUndefined.Value(rootId),
                recipientSessionId = MaybeUndefined.Value(childId),
                content = MaybeUndefined.Value(listOf(ContentBlock.Text("Review the diff"))),
            )
            val childToolCall = SessionUpdate.ToolCall(ToolCallId("read-1"), "Read Foo.kt", ToolKind.READ, ToolCallStatus.IN_PROGRESS)
            val delegateCall = SessionUpdate.ToolCall(
                ToolCallId("delegate"), "Delegate the review", ToolKind.OTHER, ToolCallStatus.IN_PROGRESS,
                content = listOf(ToolCallContent.Session(childId)),
            )
            val (world, session, context) = openRoot(clientProtocol, agentProtocol)

            context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                ctx.client.notify(announcement(childId, title = "Reviewer", description = "Reviews the diff"))
                ctx.subagents.announce(grandchildId, AgentSubagentFactory { grand ->
                    grand.client.notify(announcement(grandchildId, title = "Grandchild"))
                    ScriptedChild()
                })
                ScriptedChild(flow {
                    // The parent's stream order is fixed by waiting for the parent's own update.
                    toolCallSent.await()
                    emit(announcement(childId, state = running))
                    emit(task)
                    emit(agentTextChunk("Looking at it"))
                    emit(childToolCall)
                    emit(announcement(childId, state = idle(IdleStopReason.EndTurn)))
                    childFinished.complete(Unit)
                })
            })
            context.client.notify(delegateCall)
            toolCallSent.complete(Unit)
            childFinished.awaitTimed()
            val completed = SessionUpdate.ToolCallUpdate(ToolCallId("delegate"), status = ToolCallStatus.COMPLETED)
            context.client.notify(completed)

            val rootOps = world[rootId]
            rootOps.awaitUpdate { it == completed }
            val childOps = world[childId]
            childOps.awaitUpdate { it == childToolCall }
            val grandchildOps = world.await(grandchildId)
            grandchildOps.awaitOpened()

            assertEquals(
                listOf<SessionUpdate>(
                    announcement(childId, title = "Reviewer", description = "Reviews the diff"),
                    delegateCall,
                    announcement(childId, state = running),
                    announcement(childId, state = idle(IdleStopReason.EndTurn)),
                    completed,
                ),
                rootOps.updates,
                "the parent's stream carries the announcement, its own tool call and the child's states",
            )
            val states = rootOps.delivered.value.filter { it.update is SessionUpdate.SubagentUpdate }.map { it.children!!.single().state }
            assertEquals(listOf(null, StateUpdate.Running(), StateUpdate.Idle(IdleStopReason.EndTurn)), states)
            assertEquals(StateUpdate.Idle(IdleStopReason.EndTurn), session.subagents.single().state)

            assertEquals(
                listOf<SessionUpdate>(announcement(grandchildId, title = "Grandchild"), task, agentTextChunk("Looking at it"), childToolCall),
                childOps.updates,
                "the child's own stream carries its child's announcement, its message and its updates",
            )
            val opened = childOps.events.first()
            assertIs<SessionEvent.Opened>(opened)
            assertNull(opened.response)
            assertEquals(1, childOps.events.count { it is SessionEvent.Opened })

            val grandchild = session.subagents.single().subagents.single()
            assertEquals(grandchildId, grandchild.sessionId)
            assertEquals(childId, grandchild.parentSessionId)
            assertIs<SessionEvent.Opened>(grandchildOps.events.single(), "the grandchild gets exactly one Opened")
        }

    // 3. Child requests

    @Test
    fun `a child's permission and file requests reach its operations and the answers return to it`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val permission = CompletableDeferred<RequestPermissionResponse>()
            val fileContent = CompletableDeferred<String>()
            val (world, _, context) = openRoot(
                clientProtocol, agentProtocol,
                configureOperations = { ops -> if (ops.sessionId == childId) ops.fileContent = "child file" },
            )

            context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                ctx.client.notify(announcement(childId, title = "Editor"))
                ScriptedChild(flow {
                    permission.complete(ctx.client.requestPermissions(toolCall, listOf(allowOption)))
                    fileContent.complete(ctx.client.fsReadTextFile("/work/Foo.kt").content)
                })
            })

            assertEquals(RequestPermissionOutcome.Selected(allowOption.optionId), permission.awaitTimed().outcome)
            assertEquals("child file", fileContent.awaitTimed())
            val childOps = world[childId]
            val request = childOps.awaitPermissionRequest()
            assertEquals(childId, request.sessionInContext, "the call runs in the child's session context")
            assertEquals(toolCall, request.toolCall)
            assertEquals(listOf(childId to "/work/Foo.kt"), childOps.fileReads.value)
            assertTrue(world[rootId].permissionRequests.value.isEmpty(), "the root's operations got no request")
            assertTrue(world[rootId].fileReads.value.isEmpty())
        }

    // 4. Cancel

    @Test
    fun `cancel with a grant reaches the child and answers its pending permission request cancelled`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val cancelCalled = CompletableDeferred<Unit>()
            val outcome = CompletableDeferred<RequestPermissionOutcome>()
            val clientHandlerEnded = CompletableDeferred<Unit>()
            val (world, session, context) = openRoot(clientProtocol, agentProtocol, configureOperations = { ops ->
                if (ops.sessionId == childId) {
                    ops.permissionHandler = {
                        try {
                            awaitCancellation()
                        } finally {
                            clientHandlerEnded.complete(Unit)
                        }
                    }
                }
            })

            context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                ctx.client.notify(announcement(childId, title = "Worker", capabilities = cancelGrant, state = running))
                ScriptedChild(
                    events = flow {
                        outcome.complete(ctx.client.requestPermissions(toolCall, listOf(allowOption)).outcome)
                        cancelCalled.await()
                        emit(announcement(childId, state = idle(IdleStopReason.Cancelled)))
                    },
                    onCancel = { cancelCalled.complete(Unit) },
                )
            })

            val rootOps = world[rootId]
            rootOps.awaitUpdate { it is SessionUpdate.SubagentUpdate }
            val child = session.subagents.single()
            assertTrue(child.canCancel, "the grant applies once the parent is open")
            world[childId].awaitPermissionRequest()

            child.cancel()

            cancelCalled.awaitTimed()
            assertEquals(RequestPermissionOutcome.Cancelled, outcome.awaitTimed(), "the client answered the pending request")
            clientHandlerEnded.awaitTimed()
            val cancelled = rootOps.awaitUpdate { it is SessionUpdate.SubagentUpdate && it.state == idle(IdleStopReason.Cancelled) }
            assertEquals(StateUpdate.Idle(IdleStopReason.Cancelled), cancelled.children!!.single().state)
            assertEquals(StateUpdate.Idle(IdleStopReason.Cancelled), child.state)
        }

    // 5. session/load

    @Test
    fun `session load with early delivery replays children before the response and the live child continues`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val cancelCalled = CompletableDeferred<Unit>()
            val support = ScriptedAgentSupport().apply {
                loadRoot {
                    replayScript = {
                        val context = currentCoroutineContext()
                        context.client.notify(agentTextChunk("root history"))
                        context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                            // The recorded grant and state are history: the client doesn't act on them.
                            ctx.client.notify(
                                announcement(childId, title = "Recorded", description = "Was reviewing", capabilities = cancelGrant, state = idle(IdleStopReason.EndTurn))
                            )
                            ctx.client.notify(agentTextChunk("child history"))
                            ctx.subagents.announce(grandchildId, AgentSubagentFactory { grand ->
                                grand.client.notify(announcement(grandchildId, title = "Recorded grandchild", capabilities = cancelGrant, state = idle(IdleStopReason.EndTurn)))
                                grand.client.notify(agentTextChunk("grandchild history"))
                                ScriptedChild()
                            })
                            ScriptedChild(
                                events = flow {
                                    // Fresh snapshots after the response, then the child lives on.
                                    emit(announcement(childId, capabilities = cancelGrant, state = running))
                                    emit(agentTextChunk("child live"))
                                    awaitCancellation()
                                },
                                onCancel = { cancelCalled.complete(Unit) },
                            )
                        })
                        context.client.notify(agentTextChunk("root history end"))
                    }
                }
            }
            val client = connect(clientProtocol, agentProtocol, support)
            val world = SubagentWorld()

            val session = withTimeout(subagentTimeout) { client.loadSession(rootId, params, world.create(rootId)) }

            val rootOps = world[rootId]
            val childOps = world.await(childId)
            val grandchildOps = world.await(grandchildId)
            val fresh = announcement(childId, capabilities = cancelGrant, state = running)
            rootOps.awaitUpdate { it == fresh }
            childOps.awaitUpdate { it == agentTextChunk("child live") }
            // The grandchild's marker is the last thing it gets, after its replayed history.
            grandchildOps.awaitOpened()

            // The root's stream: history, the response, then the fresh snapshot.
            val rootEvents = rootOps.events
            val opened = rootEvents.indexOfFirst { it is SessionEvent.Opened }
            assertEquals(1, rootEvents.count { it is SessionEvent.Opened })
            assertNotNull((rootEvents[opened] as SessionEvent.Opened).response, "a root's marker carries the response")
            assertEquals(
                listOf<SessionUpdate>(
                    agentTextChunk("root history"),
                    announcement(childId, title = "Recorded", description = "Was reviewing", capabilities = cancelGrant, state = idle(IdleStopReason.EndTurn)),
                    agentTextChunk("root history end"),
                ),
                rootOps.delivered.value.take(opened).map { it.update!! },
                "everything replayed comes before the response",
            )
            assertEquals(listOf<SessionUpdate>(fresh), rootOps.delivered.value.drop(opened + 1).map { it.update!! })

            // Held-back grant and state are not in effect at Opened, and the fresh snapshot applies after it.
            val atOpened = rootOps.delivered.value[opened].children!!.single()
            assertFalse(atOpened.canCancel)
            assertNull(atOpened.state)
            assertEquals("Recorded", atOpened.title, "history titles are visible")
            val afterResponse = rootOps.delivered.value.last().children!!.single()
            assertTrue(afterResponse.canCancel)
            assertEquals(StateUpdate.Running(), afterResponse.state)

            // Each child gets its history, one Opened(null), then its live updates.
            val childEvents = childOps.events
            assertEquals(1, childEvents.count { it is SessionEvent.Opened })
            val childOpened = childEvents.indexOfFirst { it is SessionEvent.Opened }
            assertNull((childEvents[childOpened] as SessionEvent.Opened).response)
            assertEquals(
                setOf<SessionUpdate>(agentTextChunk("child history"), announcement(grandchildId, title = "Recorded grandchild", capabilities = cancelGrant, state = idle(IdleStopReason.EndTurn))),
                childOps.delivered.value.take(childOpened).map { it.update!! }.toSet(),
            )
            assertEquals(listOf<SessionUpdate>(agentTextChunk("child live")), childOps.delivered.value.drop(childOpened + 1).map { it.update!! })

            val grandchildEvents = grandchildOps.events
            assertEquals(1, grandchildEvents.count { it is SessionEvent.Opened })
            assertEquals(agentTextChunk("grandchild history"), (grandchildEvents[0] as SessionEvent.Update).update)
            assertIs<SessionEvent.Opened>(grandchildEvents[1])
            assertEquals("Recorded grandchild", grandchildOps.delivered.value[0].self!!.title)
            assertFalse(grandchildOps.delivered.value[0].self!!.canCancel)

            val child = session.subagents.single()
            assertTrue(child.canCancel)
            assertEquals(StateUpdate.Running(), child.state)
            val grandchild = child.subagents.single()
            assertFalse(grandchild.canCancel, "a grant that was only history never enables cancel")
            assertNull(grandchild.state, "a state that was only history is not shown")

            child.cancel()
            cancelCalled.awaitTimed()
        }

    // 6. Close

    @Test
    fun `closing the root answers a pending child permission request cancelled and ends the child`() =
        testWithProtocols { clientProtocol, agentProtocol ->
            val outcome = CompletableDeferred<RequestPermissionOutcome>()
            val collectionEnded = CompletableDeferred<Throwable?>()
            val (world, session, context) = openRoot(
                clientProtocol, agentProtocol,
                // The close waits for the child's request to be answered, as the SDK's client lets it.
                configureRoot = { closeScript = { outcome.await() } },
                configureOperations = { ops -> if (ops.sessionId == childId) ops.permissionHandler = { awaitCancellation() } },
            )

            context.subagents!!.announce(childId, AgentSubagentFactory { ctx ->
                ctx.client.notify(announcement(childId, title = "Worker", capabilities = cancelGrant, state = running))
                ScriptedChild(
                    flow<SessionUpdate> {
                        outcome.complete(ctx.client.requestPermissions(toolCall, listOf(allowOption)).outcome)
                        awaitCancellation()
                    }.onCompletion { collectionEnded.complete(it) }
                )
            })
            world[rootId].awaitUpdate { it is SessionUpdate.SubagentUpdate }
            val child = session.subagents.single()
            assertTrue(child.canCancel)
            world[childId].awaitPermissionRequest()

            withTimeout(subagentTimeout) { session.close() }

            assertEquals(RequestPermissionOutcome.Cancelled, outcome.awaitTimed())
            assertIs<CancellationException>(collectionEnded.awaitTimed(), "the child's collection was cancelled")
            assertFalse(child.canCancel)
            assertFailsWith<IllegalStateException> { child.cancel() }
        }
}
