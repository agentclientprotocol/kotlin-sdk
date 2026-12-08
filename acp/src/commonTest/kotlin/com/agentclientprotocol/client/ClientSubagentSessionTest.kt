package com.agentclientprotocol.client

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.internal.ClientSessionHolder
import com.agentclientprotocol.client.internal.ClientSessionRegistry
import com.agentclientprotocol.client.internal.FrameRecordingTransport
import com.agentclientprotocol.client.internal.RootSessionHolder
import com.agentclientprotocol.client.internal.SubagentSessionHolder
import com.agentclientprotocol.client.internal.executeWithSession
import com.agentclientprotocol.client.internal.rootSession
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.NewSessionResponse
import com.agentclientprotocol.model.PermissionOption
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.RequestPermissionOutcome
import com.agentclientprotocol.model.RequestPermissionResponse
import com.agentclientprotocol.model.SessionCancelCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.model.SubagentSessionCapabilities
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.ACPJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object NoOperations : ClientSessionOperations {
    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse = error("not expected in this test")

    override suspend fun notify(event: SessionEvent) {}
}

private val ALLOWED = RequestPermissionResponse(RequestPermissionOutcome.Selected(PermissionOptionId("allow")))

private fun toolCall(id: String) = SessionUpdate.ToolCallUpdate(ToolCallId(id))

/*
 * Answers a permission request as the client's `session/request_permission` handler does with the holder it takes at
 * arrival.
 */
private suspend fun ClientSessionHolder.answerPermissionRequest(
    toolCall: SessionUpdate.ToolCallUpdate,
    options: List<PermissionOption>,
    meta: JsonElement?,
): RequestPermissionResponse = permissions.answerUnlessCancelled(
    cancelledAnswer = { RequestPermissionResponse(RequestPermissionOutcome.Cancelled) },
) {
    val session = session.await()
    session.executeWithSession { session.operations.requestPermissions(toolCall, options, meta) }
}

/**
 * Operations whose permission handler reports each request on [started] and waits for the user's answer on
 * [answers].
 */
private class WaitingChildOperations : ClientSessionOperations {
    val started = Channel<Unit>(Channel.UNLIMITED)
    val answers = Channel<RequestPermissionResponse>(Channel.UNLIMITED)

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        started.send(Unit)
        return answers.receive()
    }

    override suspend fun notify(event: SessionEvent) {}
}

/**
 * The state of a [ClientSubagentSession], built through its internal constructor: the patches, the grant, the
 * held-back values before the parent's answer, the inherited directories and `cancel()`.
 */
@OptIn(UnstableApi::class)
class ClientSubagentSessionTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val transport = FrameRecordingTransport()
    private val protocol = Protocol(scope, transport).also { it.start() }
    private val registry = ClientSessionRegistry(null, protocol, scope)

    private val rootCwd = "/root"
    private val rootDirectories = listOf("/root/extra")

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private val rootParameters = SessionCreationParameters(cwd = rootCwd, mcpServers = emptyList(), additionalDirectories = rootDirectories)

    private fun claimedRoot(): RootSessionHolder {
        val root = rootHolder()
        root.recordOpening(replayRequested = false, rootParameters)
        return root
    }

    /**
     * A subagent holder under [parent] that stores its session, as the setup leaves it, and that session. Its opening
     * waits for the setup marker, which only [openChild] puts into its queue.
     */
    private fun setUpChild(
        id: String = "child",
        parent: ClientSessionHolder = claimedRoot(),
        operations: ClientSessionOperations = NoOperations,
    ): Child {
        val holder = SubagentSessionHolder(SessionId(id), parent)
        val session = ClientSubagentSession(holder, operations, protocol)
        holder.startOpening(session)
        return Child(holder, session)
    }

    private fun child(
        id: String = "child",
        parent: ClientSessionHolder = claimedRoot(),
        operations: ClientSessionOperations = NoOperations,
    ): ClientSubagentSession = setUpChild(id, parent, operations).session

    private fun patch(
        title: MaybeUndefined<String> = MaybeUndefined.Undefined,
        description: MaybeUndefined<String> = MaybeUndefined.Undefined,
        capabilities: MaybeUndefined<SubagentSessionCapabilities> = MaybeUndefined.Undefined,
        state: MaybeUndefined<StateUpdate> = MaybeUndefined.Undefined,
        cwd: MaybeUndefined<String> = MaybeUndefined.Undefined,
        additionalDirectories: MaybeUndefined<List<String>> = MaybeUndefined.Undefined,
    ) = SessionUpdate.SubagentUpdate(
        sessionId = SessionId("child"),
        title = title,
        description = description,
        capabilities = capabilities,
        state = state,
        cwd = cwd,
        additionalDirectories = additionalDirectories,
    )

    private val cancelGrant = MaybeUndefined.Value(SubagentSessionCapabilities(cancel = SessionCancelCapabilities()))

    private fun capabilities(json: String) =
        MaybeUndefined.Value(ACPJson.decodeFromString(SubagentSessionCapabilities.serializer(), json))

    @Test
    fun `a new subagent has no reported values and inherits the directories`() {
        val child = child()

        assertEquals(SessionId("child"), child.sessionId)
        assertEquals(SessionId("root"), child.parentSessionId)
        assertSame(NoOperations, child.operations)
        assertNull(child.title)
        assertNull(child.description)
        assertNull(child.state)
        assertFalse(child.canCancel)
        assertTrue(child.subagents.isEmpty())
        assertEquals(rootCwd, child.cwd)
        assertEquals(rootDirectories, child.additionalDirectories)
    }

    @Test
    fun `title and description keep omitted clear on null and replace on a value`() {
        val child = child()

        child.applyPatch(patch(title = MaybeUndefined.Value("title"), description = MaybeUndefined.Value("description")), setupDelivered = true)
        assertEquals("title", child.title)
        assertEquals("description", child.description)

        child.applyPatch(patch(), setupDelivered = true)
        assertEquals("title", child.title, "an omitted title is unchanged")
        assertEquals("description", child.description, "an omitted description is unchanged")

        child.applyPatch(patch(title = MaybeUndefined.Null), setupDelivered = true)
        assertNull(child.title, "a null title is cleared")
        assertEquals("description", child.description, "the description is patched on its own")

        child.applyPatch(patch(title = MaybeUndefined.Value("other"), description = MaybeUndefined.Null), setupDelivered = true)
        assertEquals("other", child.title)
        assertNull(child.description)
    }

    @Test
    fun `own directories replace the inherited ones and clear back to them each on its own`() {
        val child = child()

        child.applyPatch(patch(cwd = MaybeUndefined.Value("/child")), setupDelivered = true)
        assertEquals("/child", child.cwd)
        assertEquals(rootDirectories, child.additionalDirectories, "a cwd patch leaves the directories inherited")

        child.applyPatch(patch(additionalDirectories = MaybeUndefined.Value(listOf("/child/extra"))), setupDelivered = true)
        assertEquals("/child", child.cwd, "an omitted cwd is unchanged")
        assertEquals(listOf("/child/extra"), child.additionalDirectories)

        child.applyPatch(patch(additionalDirectories = MaybeUndefined.Value(emptyList())), setupDelivered = true)
        assertEquals(emptyList(), child.additionalDirectories, "an empty list is a value, not a clear")

        child.applyPatch(patch(cwd = MaybeUndefined.Null), setupDelivered = true)
        assertEquals(rootCwd, child.cwd, "a null cwd inherits again")
        assertEquals(emptyList(), child.additionalDirectories, "the directories stay as they were")

        child.applyPatch(patch(additionalDirectories = MaybeUndefined.Null), setupDelivered = true)
        assertEquals(rootDirectories, child.additionalDirectories, "null directories inherit again")
    }

    @Test
    fun `effective directories follow the parent over two levels`() {
        val (middleHolder, middle) = setUpChild(id = "middle")
        val leaf = child(id = "leaf", parent = middleHolder)

        assertEquals(rootCwd, leaf.cwd)
        assertEquals(rootDirectories, leaf.additionalDirectories)

        middle.applyPatch(patch(cwd = MaybeUndefined.Value("/middle")), setupDelivered = true)
        assertEquals("/middle", leaf.cwd, "a grandchild follows a later patch of its parent")
        assertEquals(rootDirectories, leaf.additionalDirectories, "the directories are inherited independently")

        leaf.applyPatch(patch(additionalDirectories = MaybeUndefined.Value(listOf("/leaf/extra"))), setupDelivered = true)
        assertEquals("/middle", leaf.cwd)
        assertEquals(listOf("/leaf/extra"), leaf.additionalDirectories)
        assertEquals(rootDirectories, middle.additionalDirectories, "a child's value does not reach its parent")

        middle.applyPatch(patch(cwd = MaybeUndefined.Null), setupDelivered = true)
        assertEquals(rootCwd, leaf.cwd, "clearing the parent's cwd changes what the grandchild inherits")

        leaf.applyPatch(patch(cwd = MaybeUndefined.Value("/leaf")), setupDelivered = true)
        middle.applyPatch(patch(cwd = MaybeUndefined.Value("/middle again")), setupDelivered = true)
        assertEquals("/leaf", leaf.cwd, "an own value wins over the parent's")
    }

    @Test
    fun `a patch before the parent's answer applies its other fields and holds back the capabilities and the state`() {
        val child = child()

        child.applyPatch(
            patch(
                title = MaybeUndefined.Value("title"),
                description = MaybeUndefined.Value("description"),
                capabilities = cancelGrant,
                state = MaybeUndefined.Value(StateUpdate.Running()),
                cwd = MaybeUndefined.Value("/child"),
                additionalDirectories = MaybeUndefined.Value(listOf("/d")),
            ),
            setupDelivered = false,
        )

        assertEquals("title", child.title)
        assertEquals("description", child.description)
        assertEquals("/child", child.cwd)
        assertEquals(listOf("/d"), child.additionalDirectories)
        assertFalse(child.canCancel, "a grant before the answer is not in effect")
        assertNull(child.state, "a state before the answer is not shown")
    }

    @Test
    fun `the latest held back patch of each field wins at the parent's answer and a held null state is unconfirmed`() {
        val child = child()
        child.applyPatch(patch(state = MaybeUndefined.Value(StateUpdate.Running())), setupDelivered = true)

        child.applyPatch(patch(capabilities = cancelGrant, state = MaybeUndefined.Value(StateUpdate.Running())), setupDelivered = false)
        child.applyPatch(patch(state = MaybeUndefined.Value(StateUpdate.RequiresAction())), setupDelivered = false)
        child.applyPatch(patch(state = MaybeUndefined.Null), setupDelivered = false)
        assertFalse(child.canCancel, "nothing is applied before the answer")
        assertEquals(StateUpdate.Running(), child.state, "nothing is applied before the answer")

        child.onParentSetup(applyHeld = true)

        assertTrue(child.canCancel, "the later patches omitted the capabilities")
        assertNull(child.state, "the latest held state wins, and null means unconfirmed")
    }

    @Test
    fun `a live state keeps omitted clears on null and replaces on a value`() {
        val child = child()

        child.applyPatch(patch(state = MaybeUndefined.Value(StateUpdate.Running())), setupDelivered = true)
        assertEquals(StateUpdate.Running(), child.state)

        child.applyPatch(patch(title = MaybeUndefined.Value("title")), setupDelivered = true)
        assertEquals(StateUpdate.Running(), child.state, "an omitted state is unchanged")

        child.applyPatch(patch(state = MaybeUndefined.Null), setupDelivered = true)
        assertNull(child.state, "null means unconfirmed")

        child.applyPatch(patch(state = MaybeUndefined.Value(StateUpdate.Unknown())), setupDelivered = true)
        assertEquals(StateUpdate.Unknown(), child.state, "unknown is a confirmed state")
    }

    @Test
    fun `canCancel follows the cancel control of the latest capabilities and an omitted patch keeps it`() {
        val child = child()
        child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = true)
        assertTrue(child.canCancel)

        child.applyPatch(patch(title = MaybeUndefined.Value("title")), setupDelivered = true)
        assertTrue(child.canCancel, "omitted capabilities are unchanged")

        child.applyPatch(patch(capabilities = capabilities("{}")), setupDelivered = true)
        assertFalse(child.canCancel, "capabilities without cancel replace the ones with it")

        child.applyPatch(patch(capabilities = capabilities("""{"cancel":{}}""")), setupDelivered = true)
        assertTrue(child.canCancel)

        child.applyPatch(patch(capabilities = capabilities("""{"cancel":null}""")), setupDelivered = true)
        assertFalse(child.canCancel, "a null cancel control is no grant")

        child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = true)
        child.applyPatch(patch(capabilities = MaybeUndefined.Null), setupDelivered = true)
        assertFalse(child.canCancel, "null capabilities clear the grant")
    }

    @Test
    fun `an unknown state does not revoke the grant`() {
        val child = child()
        child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = true)

        child.applyPatch(patch(state = MaybeUndefined.Value(StateUpdate.Unknown())), setupDelivered = true)

        assertTrue(child.canCancel)
        assertEquals(StateUpdate.Unknown(), child.state)
    }

    @Test
    fun `cancel with a held back grant throws before the parent's answer`() = runTest {
        val child = child()
        child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = false)

        assertFailsWith<IllegalStateException> { child.cancel() }

        assertNull(transport.frames.tryReceive().getOrNull(), "nothing was sent")
    }

    @Test
    fun `cancel answers the pending permission requests even if sending session cancel fails`() = runTest {
        val operations = WaitingChildOperations()
        val (holder, child) = openChild(operations)
        child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = true)
        val pending = backgroundScope.async { holder.answerPermissionRequest(toolCall("pending"), emptyList(), null) }
        operations.started.receive()
        transport.sendFailure = IllegalStateException("writer closed")

        val failure = assertFailsWith<IllegalStateException> { child.cancel() }

        assertEquals("writer closed", failure.message)
        assertEquals(RequestPermissionResponse(RequestPermissionOutcome.Cancelled), pending.await())
    }

    @Test
    fun `cancel that throws for a missing grant or a closed session sends nothing and leaves the permission requests alone`() = runTest {
        for (case in listOf("no capabilities", "capabilities without cancel", "closed with a grant")) {
            val operations = WaitingChildOperations()
            val (holder, child) = openChild(operations)
            holder.permissions.onState(StateUpdate.Running(), live = true)
            when (case) {
                "capabilities without cancel" -> child.applyPatch(patch(capabilities = capabilities("{}")), setupDelivered = true)
                "closed with a grant" -> {
                    child.applyPatch(patch(capabilities = cancelGrant), setupDelivered = true)
                    child.markClosed()
                }
            }
            val pending = backgroundScope.async { holder.answerPermissionRequest(toolCall("pending"), emptyList(), null) }
            operations.started.receive()

            assertFailsWith<IllegalStateException>(case) { child.cancel() }

            assertFalse(pending.isCompleted, "$case: the pending request still waits for the user")
            val later = backgroundScope.async { holder.answerPermissionRequest(toolCall("later"), emptyList(), null) }
            operations.started.receive()
            operations.answers.send(ALLOWED)
            operations.answers.send(ALLOWED)
            assertEquals(ALLOWED, pending.await(), case)
            assertEquals(ALLOWED, later.await(), "$case: a later request reached the app")
        }
        assertNull(transport.frames.tryReceive().getOrNull(), "nothing was sent")
    }

    @Test
    fun `a root session has no subagents and its directories come from its parameters`() {
        for (directories in listOf(listOf("/lib"), null)) {
            val holder = rootHolder()
            val parameters = SessionCreationParameters(cwd = "/project", mcpServers = emptyList(), additionalDirectories = directories)
            holder.recordOpening(replayRequested = false, parameters)
            assertEquals("/project", holder.sessionCwd(), "a child can read the parameters before the root session exists")
            val root = rootSession(protocol, holder, parameters)

            assertTrue(root.subagents.isEmpty())
            assertEquals("/project", root.cwd)
            assertEquals(directories.orEmpty(), root.additionalDirectories, "with $directories")
        }
    }

    @Test
    fun `a subagent's calls run with the subagent in the context and clientSession refuses it`() = runTest {
        val child = child()

        child.executeWithSession {
            assertSame(child, currentCoroutineContext().baseClientSession)
            assertSame(child, currentCoroutineContext().clientSubagentSession)
            assertFailsWith<IllegalStateException> { currentCoroutineContext().clientSession }
        }
    }

    @Test
    fun `a root's calls run with the root in the context and clientSubagentSession refuses it and a context without a session`() = runTest {
        val root = rootSession(protocol, rootHolder(), rootParameters)

        root.executeWithSession {
            assertSame(root, currentCoroutineContext().baseClientSession)
            assertSame(root, currentCoroutineContext().clientSession)
            assertFailsWith<IllegalStateException> { currentCoroutineContext().clientSubagentSession }
        }
        assertFailsWith<IllegalStateException> { currentCoroutineContext().baseClientSession }
        assertFailsWith<IllegalStateException> { currentCoroutineContext().clientSubagentSession }
    }

    /**
     * A subagent's holder that has completed with a session over [operations], as after the root's opening: the
     * holder's permissions are the session's.
     */
    private suspend fun openChild(operations: ClientSessionOperations): Child {
        val root = claimedRoot()
        val child = setUpChild(parent = root, operations = operations)

        val rootSession = rootSession(protocol, root, rootParameters)
        assertTrue(root.queueSetup(NewSessionResponse(SessionId("root"))))
        root.completeOpening(rootSession, root.drainHistory(rootSession))
        child.holder.markSetUp(applyHeld = true)
        child.holder.session.await()
        return child
    }

    private data class Child(val holder: SubagentSessionHolder, val session: ClientSubagentSession)

    private fun rootHolder() = RootSessionHolder(SessionId("root"), registry)
}
