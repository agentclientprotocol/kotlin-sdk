@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.BaseClientSession
import com.agentclientprotocol.client.ClientSession
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.AcpCreatedSessionResponse
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The holder of a root session, which one opening call claims and answers. The claim and the answer live in the
 * registry's snapshot; the holder keeps the claiming call's [Opening], which outlives them.
 */
internal class RootSessionHolder(
    sessionId: SessionId,
    registry: ClientSessionRegistry,
) : ClientSessionHolder(sessionId, registry) {
    /**
     * The opening call that claimed a root's holder.
     *
     * @property replayRequested whether the call asked for a replay of the history, which only `session/load` does
     * @property parameters the call's parameters, which give the subagents their working directories before the root's
     * [ClientSession] exists
     */
    private class Opening(val replayRequested: Boolean, val parameters: SessionCreationParameters)

    // Written once, by the claim's winner right after its update.
    private val _opening = atomic<Opening?>(null)

    /*
     * The last session state that the early updates carried. Only [deliverEarly] writes them, and [applyEarlyState]
     * reads them after it returned, so they need no atomic.
     */
    // TODO remove together with the deprecated ClientSession.currentMode.
    private var earlyMode: SessionUpdate.CurrentModeUpdate? = null
    // TODO remove together with the deprecated ClientSession.configOptions.
    @OptIn(UnstableApi::class)
    private var earlyConfigOptions: SessionUpdate.ConfigOptionUpdate? = null

    /**
     * Whether the subagent values held back until the setup marker take effect at the marker. After a call that
     * replayed the history they are history too, and are dropped.
     */
    val appliesHeldState: Boolean get() = _opening.value?.replayRequested != true

    private val _forgotten = atomic(false)

    /**
     * Whether [ClientSession.forget] removed this root. Set before the removal and never cleared, so a reader that
     * sees the root gone from the session map also sees the mark.
     */
    val isForgotten: Boolean get() = _forgotten.value

    /**
     * Marks this root forgotten.
     *
     * @return `false` if an earlier forget marked it
     */
    fun markForgotten(): Boolean = _forgotten.compareAndSet(false, true)

    override val root: RootSessionHolder get() = this

    override val permissions: RootPendingPermissions = RootPendingPermissions(ended)

    override fun sessionCwd(): String = claimedParameters().cwd

    override fun sessionAdditionalDirectories(): List<String> = claimedParameters().additionalDirectories ?: emptyList()

    private fun claimedParameters(): SessionCreationParameters =
        checkNotNull(_opening.value) { "Session $sessionId is not claimed" }.parameters

    /**
     * Stores the opening of the call that has just claimed this holder.
     */
    fun recordOpening(replayRequested: Boolean, parameters: SessionCreationParameters) {
        check(_opening.compareAndSet(null, Opening(replayRequested, parameters))) { "Session $sessionId is already claimed" }
    }

    /**
     * Puts the setup marker with [response] after every update queued so far. It runs in the response hook, so it
     * doesn't suspend or block.
     *
     * @return `false` if the holder failed, so its queue is closed and the marker dropped
     */
    fun queueSetup(response: AcpCreatedSessionResponse): Boolean = queue.trySend(QueuedItem.Setup(response)).isSuccess

    /**
     * Hands the updates queued before the setup marker to [session] and returns the marker undelivered, for
     * [completeOpening]. It runs after the answer, which queued the marker.
     *
     * If the operations fail, the remaining items stay queued for [failAndDrainQueue].
     */
    suspend fun drainHistory(session: ClientSessionImpl): QueuedItem.Setup {
        while (true) {
            when (val item = queue.receive()) {
                is QueuedItem.Setup -> return item
                else -> deliverDuringOpening(session) { deliverItem(item, session, setupDelivered = false) }
            }
        }
    }

    /**
     * Hands the queued and arriving updates to [operations] until the setup marker, and returns the marker
     * undelivered, because only the opening call knows whether it succeeded.
     *
     * If [operations] throws, the remaining items stay queued for [failAndDrainQueue].
     *
     * @return `null` if the queue was closed before the setup marker
     */
    suspend fun deliverEarly(operations: ClientSessionOperations): QueuedItem.Setup? {
        while (true) {
            when (val item = queue.receiveCatching().getOrNull() ?: return null) {
                is QueuedItem.Setup -> return item
                else -> deliverItem(item, operations, setupDelivered = false) { update, meta ->
                    @OptIn(UnstableApi::class)
                    when (update) {
                        // TODO remove together with the deprecated ClientSession.currentMode.
                        is SessionUpdate.CurrentModeUpdate -> earlyMode = update
                        // TODO remove together with the deprecated ClientSession.configOptions.
                        is SessionUpdate.ConfigOptionUpdate -> earlyConfigOptions = update
                        else -> {}
                    }
                    operations.notify(update, meta)
                }
            }
        }
    }

    // TODO remove together with the deprecated ClientSession.currentMode and configOptions.
    /**
     * Applies the session state that the updates of [deliverEarly] carried to [session], after it returned.
     */
    fun applyEarlyState(session: ClientSessionImpl) {
        // TODO remove together with the deprecated ClientSession.currentMode.
        earlyMode?.let(session::trackState)
        // TODO remove together with the deprecated ClientSession.configOptions.
        earlyConfigOptions?.let(session::trackState)
    }

    /**
     * Delivers [setup] and the updates queued after it to [session], then makes [session] the receiver of later
     * updates. It runs after the opening call's request and the queue's consumer have returned.
     *
     * It runs app code in the caller's coroutine, so the caller's cancellation or a failure of the operations makes it
     * throw. The caller must then fail the holder, which hands the rest of the queue on.
     */
    suspend fun completeOpening(session: ClientSessionImpl, setup: QueuedItem.Setup) {
        val response = checkNotNull(setup.response) { "The setup marker of root session ${session.sessionId} has no answer" }
        deliverDuringOpening(session) {
            resolveHeldSubagentState()
            // No prompt can be active yet, so the setup marker goes to `notify`.
            session.operations.notify(SessionEvent.Setup(response))
        }
        queue.close()
        for (item in queue) {
            deliverDuringOpening(session) { deliverItem(item, session, setupDelivered = true) }
        }

        // A cancellation after the last delivery still fails the opening.
        currentCoroutineContext().ensureActive()
        check(_session.complete(session)) { "Session ${session.sessionId} is already complete" }
    }

    /**
     * Runs [block], a delivery to the app during the opening, with [session] in the context.
     */
    private suspend fun deliverDuringOpening(session: BaseClientSession, block: suspend () -> Unit) {
        callApp("ClientSessionOperations.notify") { session.executeWithSession(block) }
    }
}
