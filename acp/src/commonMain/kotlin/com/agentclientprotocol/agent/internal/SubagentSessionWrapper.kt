@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.agent.internal

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.agent.AgentSubagentContext
import com.agentclientprotocol.agent.AgentSubagentFactory
import com.agentclientprotocol.agent.AgentSubagentSession
import com.agentclientprotocol.agent.AgentSubagents
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.AcpMethod
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.MaybeUndefined.Value
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionNotification
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.SessionUpdate.SubagentUpdate
import com.agentclientprotocol.model.StateUpdate
import com.agentclientprotocol.model.StateUpdate.Unknown
import com.agentclientprotocol.model.update
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.protocol.invoke
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

private val logger = KotlinLogging.logger {}

/**
 * A subagent registered on the connection: its client operations, its own [AgentSubagents], and its announcement
 * phase, cancel grant and work state as the SDK tracks them.
 *
 * @property parent the session whose stream carries this child's [SessionUpdate.SubagentUpdate]s
 */
internal class SubagentSessionWrapper(
    agent: Agent,
    protocol: Protocol,
    override val sessionId: SessionId,
    val parent: SessionWrapper,
) : SessionWrapper(agent, protocol) {
    /**
     * [DROPPED] is a child that was never announced, [REMOVED] an announced one that subtree cleanup removed.
     */
    private enum class Phase { PENDING, ANNOUNCED, DROPPED, REMOVED }

    /**
     * What the SDK tracks of this child's own [SessionUpdate.SubagentUpdate]s.
     *
     * @property phase [Phase.ANNOUNCED] only once the announcement was sent, so an operation that sees it can't
     * overtake the announcement
     * @property cancelGranted whether cancel is granted, from the live updates sent for this child on any path
     * @property factoryState the last live `state` sent while the factory ran, for a factory that throws after the
     * announcement
     */
    private data class State(
        val phase: Phase = Phase.PENDING,
        val cancelGranted: Boolean = false,
        val factoryRunning: Boolean = true,
        val factoryState: StateUpdate? = null,
    )

    /**
     * Makes each own [SessionUpdate.SubagentUpdate] send atomic with its tracking in [state], and orders every send
     * against dropping or removing the child. Every write of [state] holds it, and it is held only around
     * non-suspending sends.
     */
    private val lock = SynchronizedObject()

    private val state = atomic(State())

    /**
     * The session the factory returned, or `null` if it threw or the child was removed first. Completed after the
     * write that ends the factory's run or removes the child.
     */
    private val factorySession = CompletableDeferred<AgentSubagentSession?>()

    override val root: RootSessionWrapper = parent.root

    override val clientOperations: SubagentClientOperations =
        SubagentClientOperations(protocol, sessionId, agent.getClientInfoOrThrow().capabilities, this)

    override val subagents: AgentSubagents = AgentSubagents(this)

    private val context = AgentSubagentContext(sessionId, clientOperations, subagents)

    val isAnnounced: Boolean get() = state.value.phase == Phase.ANNOUNCED

    /**
     * Whether `session/cancel` for this child is currently granted to the client.
     */
    val isCancelGranted: Boolean get() = state.value.cancelGranted

    /**
     * The session the factory returned, or `null` while the factory runs, after it threw, or if the child was removed
     * first.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val session: AgentSubagentSession?
        get() = if (factorySession.isCompleted) factorySession.getCompleted() else null

    /**
     * Throws [IllegalStateException] unless the announcement has been sent and the child is still registered.
     */
    fun checkAnnounced() {
        val phase = state.value.phase
        if (phase == Phase.PENDING) error("Subagent $sessionId is not announced yet: send its SubagentUpdate first")
        checkRegistered(phase)
    }

    private fun checkRegistered(phase: Phase) {
        when (phase) {
            Phase.PENDING, Phase.ANNOUNCED -> {}
            Phase.DROPPED -> error("Subagent $sessionId is not registered")
            Phase.REMOVED -> error("Subagent $sessionId is not registered: its root session ${root.sessionId} is closed")
        }
    }

    fun isDescendantOf(ancestor: SessionWrapper): Boolean {
        var current: SessionWrapper = parent
        while (current !== ancestor) {
            current = (current as? SubagentSessionWrapper)?.parent ?: return false
        }
        return true
    }

    /**
     * Runs the factory, which must send the announcement, then starts the collection. A replayed child's collection
     * waits until the transport has accepted the root's load response.
     */
    suspend fun <S : AgentSubagentSession> announce(factory: AgentSubagentFactory<S>): S {
        val session = try {
            executeWithSession { factory.createSubagent(context) }
        } catch (e: Throwable) {
            // Only the caller's own cancellation passes as is: the app's would tear down the caller's scope.
            val callerCancelled = e is CancellationException && !currentCoroutineContext().isActive
            // A held cancel has no session to reach.
            val announced = !endFactory(null)
            if (announced) reportFactoryFailure()
            throw when {
                callerCancelled -> e
                announced && e !is CancellationException -> e
                announced -> IllegalStateException("Subagent $sessionId is announced, but its factory failed", e)
                else -> IllegalStateException("Subagent $sessionId is not announced: its factory failed", e)
            }
        }

        if (endFactory(session)) {
            throw IllegalStateException(
                "Subagent $sessionId is not announced: its factory must send the announcement before returning"
            )
        }

        root.replayWindow.runAfterClose { startCollection(session) }
        return session
    }

    /**
     * Ends the factory's run with [session], or `null` if it threw, and unregisters this child unless it was announced,
     * so its operations fail. Returns whether it is dropped.
     */
    private fun endFactory(session: AgentSubagentSession?): Boolean {
        val ended = synchronized(lock) {
            val current = state.value
            val phase = if (current.phase == Phase.PENDING) Phase.DROPPED else current.phase
            current.copy(phase = phase, factoryRunning = false).also { state.value = it }
        }
        factorySession.complete(session)

        val dropped = ended.phase == Phase.DROPPED
        if (dropped) agent.unregisterSubagent(this)
        return dropped
    }

    /**
     * Makes every operation fail from now on, once the child has left the session table. A pending child can no longer
     * be announced, so its `announce` fails.
     */
    fun remove() {
        synchronized(lock) {
            val current = state.value
            when (current.phase) {
                Phase.PENDING -> state.value = current.copy(phase = Phase.DROPPED)
                Phase.ANNOUNCED -> state.value = current.copy(phase = Phase.REMOVED)
                Phase.DROPPED, Phase.REMOVED -> {}
            }
        }
        // Ends the cancels held for a factory that may never return.
        factorySession.complete(null)
    }

    /**
     * The factory threw after the announcement, so there is no session to cancel or collect: revokes the grant, since
     * the client couldn't learn otherwise that its cancel is ignored, and reports `unknown` if the factory left the
     * child active. It doesn't suspend, so it runs for a cancelled caller too.
     */
    private fun reportFactoryFailure() {
        // Grants and states sent in the replay window are history, so there is nothing to correct.
        if (root.replayWindow.isOpen) return
        runCatching { sendFactoryFailureCorrection() }
            .onFailure { logger.debug(it) { "Could not correct subagent $sessionId after its factory failed" } }
    }

    private fun startCollection(session: AgentSubagentSession) {
        root.subtreeScope.launch(asContextElement() + CoroutineName("Subagent $sessionId events")) {
            var eventsState: StateUpdate? = null
            val failure = try {
                session.events.collect { update ->
                    clientOperations.notify(update)
                    if (update is SessionUpdate.SubagentUpdate) eventsState = update.state.update(eventsState)
                }
                null
            } catch (e: CancellationException) {
                // A cancellation from the app's flow while this job is active is a feed failure.
                if (currentCoroutineContext().isActive) e else throw e
            } catch (e: Throwable) {
                e
            }
            onFeedEnd(failure, eventsState)
        }
    }

    /**
     * Reports `unknown` if the events, which completed or failed with [failure], ended while [eventsState], the last
     * state they sent, is active, since the client can no longer observe the child. State sent through the client
     * operations isn't seen there. The child stays registered.
     */
    private suspend fun onFeedEnd(failure: Throwable?, eventsState: StateUpdate?) {
        if (failure != null) {
            logger.warn(failure) { "Events of subagent $sessionId failed" }
        } else {
            logger.debug { "Events of subagent $sessionId completed" }
        }

        // A collection that the SDK cancelled owes nothing.
        if (!currentCoroutineContext().isActive || !eventsState.isActiveState()) return
        runCatching {
            val update = SubagentUpdate(sessionId, state = Value(Unknown()))
            // A collection starts only once the replay window has closed.
            synchronized(lock) { sendSubagentUpdateLocked(update, null, isLive = true) }
        }.onFailure { logger.debug(it) { "Could not report subagent $sessionId unknown after its events ended" } }
    }

    /**
     * Serves `session/cancel` for this child: calls [AgentSubagentSession.cancel] while the grant is in effect, waiting
     * for the factory's session if the factory still runs, and otherwise ignores it, because a notification can't get
     * an error.
     */
    suspend fun cancel() {
        // Checked on arrival, before anything suspends, so a cancel without a grant is never held.
        if (!isCancelGranted) return ignoreCancel("cancel is not granted")
        if (!factorySession.isCompleted) {
            logger.info { "Holding session/cancel for subagent $sessionId until its factory returns" }
        }

        val session = factorySession.await() ?: return ignoreCancel("it has no session")
        // A held cancel may find the grant revoked or the child gone.
        val current = state.value
        if (!current.cancelGranted || current.phase != Phase.ANNOUNCED) {
            return ignoreCancel("cancel is no longer granted or it is removed")
        }
        callCancel(session)
    }

    private fun ignoreCancel(reason: String) {
        logger.info { "Ignoring session/cancel for subagent $sessionId: $reason" }
    }

    private suspend fun callCancel(session: AgentSubagentSession) {
        try {
            executeWithSession { session.cancel() }
        } catch (e: Throwable) {
            // Only the caller's own cancellation passes: a notification has no response to fail.
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            logger.warn(e) { "Cancel of subagent $sessionId failed" }
        }
    }

    /**
     * Sends an update of this child's session, such as a message or a tool call, on the child's stream. Its own
     * [SessionUpdate.SubagentUpdate] goes through [sendSubagentUpdate] instead.
     */
    suspend fun sendSessionUpdate(notification: SessionUpdate, _meta: JsonElement?) {
        // The SDK tracks nothing of it, but the client tells history from live by the side of the load response.
        root.replayWindow.send {
            // Under the lock, so nothing is sent once the child was removed.
            synchronized(lock) {
                checkAnnounced()
                AcpMethod.ClientMethods.V1.SessionUpdate(protocol, SessionNotification(sessionId, notification, _meta))
            }
        }
    }

    /**
     * Sends this child's own [SessionUpdate.SubagentUpdate], on the parent's stream: it announces the child, or updates
     * its state and cancel grant.
     */
    suspend fun sendSubagentUpdate(update: SessionUpdate.SubagentUpdate, _meta: JsonElement?) {
        root.replayWindow.send { isLive -> synchronized(lock) { sendSubagentUpdateLocked(update, _meta, isLive) } }
    }

    private fun sendFactoryFailureCorrection() {
        synchronized(lock) {
            val current = state.value
            val revokeGrant = current.cancelGranted
            val reportUnknown = current.factoryState.isActiveState()
            if (!revokeGrant && !reportUnknown) return

            val correction = SessionUpdate.SubagentUpdate(
                sessionId = sessionId,
                capabilities = if (revokeGrant) MaybeUndefined.Null else MaybeUndefined.Undefined,
                state = if (reportUnknown) MaybeUndefined.Value(StateUpdate.Unknown()) else MaybeUndefined.Undefined,
            )
            // Only after the replay window closed, which reportFactoryFailure checked.
            sendSubagentUpdateLocked(correction, null, isLive = true)
        }
    }

    /**
     * Sends a [SessionUpdate.SubagentUpdate] for this child on the parent's stream, with [lock] held. Unless [isLive],
     * it is history: it neither grants cancel nor counts as the factory's last state.
     */
    private fun sendSubagentUpdateLocked(update: SessionUpdate.SubagentUpdate, _meta: JsonElement?, isLive: Boolean) {
        val current = state.value
        checkRegistered(current.phase)

        val capabilities = if (isLive) update.capabilities else MaybeUndefined.Undefined
        val granted = when (capabilities) {
            MaybeUndefined.Undefined -> current.cancelGranted
            MaybeUndefined.Null -> false
            is MaybeUndefined.Value -> capabilities.value.cancel != null
        }
        /*
         * The grant is published before the send, so a `session/cancel` right after it is routed, and restored if the
         * send fails. A reader may have seen the new grant meanwhile.
         */
        state.value = current.copy(cancelGranted = granted)
        try {
            AcpMethod.ClientMethods.V1.SessionUpdate(protocol, SessionNotification(parent.sessionId, update, _meta))
        } catch (e: Throwable) {
            state.value = current
            throw e
        }

        val factoryState =
            if (isLive && current.factoryRunning) update.state.update(current.factoryState) else current.factoryState
        state.value = current.copy(phase = Phase.ANNOUNCED, cancelGranted = granted, factoryState = factoryState)
    }
}

/**
 * Whether this last known state shows the child working. An unrecognized state counts as active.
 */
private fun StateUpdate?.isActiveState(): Boolean = when (this) {
    is StateUpdate.Running, is StateUpdate.RequiresAction, is StateUpdate.Other -> true
    is StateUpdate.Idle, is StateUpdate.Unknown, null -> false
}
