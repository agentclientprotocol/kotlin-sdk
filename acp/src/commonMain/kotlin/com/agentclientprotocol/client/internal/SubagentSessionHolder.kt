@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientSubagentSession
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

/**
 * The holder of a subagent session.
 *
 * @property parent the holder of the session this subagent was announced in
 */
internal class SubagentSessionHolder(
    sessionId: SessionId,
    val parent: ClientSessionHolder,
) : ClientSessionHolder(sessionId, parent.registry) {
    /**
     * The state of this subagent's opening, which consumes its queue, with the session that the setup built. The state
     * that the first stop replaces decides who settles the holder.
     */
    sealed interface OpeningState {
        /**
         * The set-up session, `null` before the setup. Patches, nested subagents' working directories and the close
         * reach it here, before the holder completes.
         */
        val subagent: ClientSubagentSession?

        /**
         * The setup hasn't finished, so no opening was started. A stop that finds it leaves the holder for the stop's
         * caller to fail.
         */
        object NotStarted : OpeningState {
            override val subagent: ClientSubagentSession? get() = null
        }

        /**
         * The opening runs in [job]. A stop that finds it means the opening never completes the holder, so the stop's
         * caller cancels [job] and fails the holder.
         */
        class Running(val job: Job, override val subagent: ClientSubagentSession) : OpeningState

        /**
         * The opening has delivered its queue and completes the holder next. A stop that finds it leaves the holder to
         * the opening.
         */
        class Completing(override val subagent: ClientSubagentSession) : OpeningState

        /**
         * A stop has run, so no opening starts any more. A later stop that finds it settles nothing. A setup that
         * finishes after the stop stores its session here, closed.
         */
        class Stopped(override val subagent: ClientSubagentSession?) : OpeningState
    }

    private val opening = atomic<OpeningState>(OpeningState.NotStarted)

    override val permissions: SubagentPendingPermissions = SubagentPendingPermissions(ended)

    override val root: RootSessionHolder get() = parent.root

    override fun sessionCwd(): String = requireSubagent().cwd

    override fun sessionAdditionalDirectories(): List<String> = requireSubagent().additionalDirectories

    private fun requireSubagent(): ClientSubagentSession =
        checkNotNull(opening.value.subagent) { "Subagent session $sessionId is not set up" }

    /**
     * Puts the setup marker into the queue, and resolves the held-back permission state.
     *
     * @param applyHeld whether the root's opening call replayed no history, so held-back values take effect
     */
    fun markSetUp(applyHeld: Boolean) {
        if (queue.trySend(QueuedItem.Setup(null)).isSuccess) permissions.onSetup(applyHeld)
    }

    /**
     * Applies a later `subagent_update` to the subagent's session, if it is set up.
     */
    fun applyPatch(update: SessionUpdate.SubagentUpdate, setupDelivered: Boolean) {
        opening.value.subagent?.applyPatch(update, setupDelivered)
    }

    /**
     * Closes the subagent's session, if it is set up.
     */
    fun markClosed() {
        opening.value.subagent?.markClosed()
    }

    /**
     * Stores the set-up [session] and starts the opening in [ClientSessionRegistry.subagentOpeningScope], unless the
     * opening was stopped: then it closes [session] instead.
     *
     * @throws IllegalStateException if a session was already set up
     */
    fun startOpening(session: ClientSubagentSession) {
        val job = registry.subagentOpeningScope.launch(start = CoroutineStart.LAZY) { runOpening() }
        val before = try {
            opening.getAndUpdate {
                when (it) {
                    OpeningState.NotStarted -> OpeningState.Running(job, session)
                    // A stop raced the setup: keep the session, closed, for its subagents' directories.
                    is OpeningState.Stopped if it.subagent == null -> OpeningState.Stopped(session)
                    else -> error("Subagent session $sessionId is already set up")
                }
            }
        } catch (t: Throwable) {
            // An unstarted lazy job would keep the opening scope from completing.
            job.cancel()
            throw t
        }

        if (before == OpeningState.NotStarted) {
            job.start()
        } else {
            job.cancel()
            // The stop came before the session was stored, so it couldn't close it. It stays listed, closed.
            session.markClosed()
        }
    }

    /**
     * Marks the opening stopped, without cancelling a running one, and returns the state it replaced.
     */
    fun markOpeningStopped(): OpeningState =
        opening.getAndUpdate { it as? OpeningState.Stopped ?: OpeningState.Stopped(it.subagent) }

    /**
     * Runs the subagent's whole opening: delivers the queue up to the setup marker and the marker, waits for the
     * parent's holder, then delivers the rest and completes this holder.
     *
     * A failure before the marker fails this holder, and a failure after it is logged. A failure after the opening was
     * stopped or cancelled fails nothing, because whoever stopped it fails the holder.
     */
    private suspend fun runOpening() {
        try {
            val session = requireSubagent()
            val setupDelivered = session.executeWithSession {
                while (true) {
                    /*
                     * `receiveCatching` and `notify` can return without suspending, and the cascade and the close
                     * cancel this opening without joining it. Without this check a cancelled opening would keep taking
                     * the drain's items.
                     */
                    currentCoroutineContext().ensureActive()
                    when (val item = queue.receiveCatching().getOrNull() ?: return@executeWithSession false) {
                        is QueuedItem.Setup -> break
                        else -> deliverItem(item, session, setupDelivered = false)
                    }
                }
                resolveHeldSubagentState()
                session.operations.notify(SessionEvent.Setup(null))
                true
            }
            // The queue was closed because this holder failed.
            if (!setupDelivered) return

            // The root's opening can still fail after its answer, failing every holder below, so wait for the parent.
            parent.session.join()
            if (parent.failure != null) return

            queue.close()
            /*
             * Check as above: `tryReceive` never suspends, and [deliverLive] swallows failures. The loop runs in one
             * context, because a context switch between taking an item and delivering it could drop the item.
             */
            session.executeWithSession {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val item = queue.tryReceive().getOrNull() ?: break
                    deliverLive(item, session)
                }
            }
            if (claimCompletion()) _session.complete(session)
        } catch (ce: CancellationException) {
            // Rethrow the opening's own cancellation: its stopper fails the holder, or the connection has ended.
            currentCoroutineContext().ensureActive()
            failOpeningUnlessStopped(
                ce,
                IllegalStateException("ClientSessionOperations.notify was cancelled", ce),
                "ClientSessionOperations.notify of subagent session $sessionId was cancelled",
            )
        } catch (t: Throwable) {
            failOpeningUnlessStopped(
                t,
                IllegalStateException("Failed to deliver the history of subagent session $sessionId", t),
                "ClientSessionOperations.notify of subagent session $sessionId failed",
            )
        }
    }

    /**
     * Moves the running opening to [OpeningState.Completing], unless a stop came first.
     *
     * @return `false` if a stop came first, so the stopper settles the holder
     */
    private fun claimCompletion(): Boolean {
        val before = opening.getAndUpdate {
            if (it is OpeningState.Running) OpeningState.Completing(it.subagent) else it
        }
        return before is OpeningState.Running
    }

    /**
     * Fails this holder with [failure] for what the opening [caught], unless the opening was stopped or cancelled: then
     * [caught] comes from that, even if wrapped, and is only logged.
     */
    private suspend fun failOpeningUnlessStopped(caught: Throwable, failure: Throwable, message: String) {
        if (currentCoroutineContext().isActive && registry.failSubagentTree(this, failure)) {
            logger.error(caught) { message }
        } else {
            logger.debug(caught) { "$message after its opening was stopped" }
        }
    }

    /**
     * Delivers a live [item] of a subagent's queue, logging a failure as for any live update.
     */
    private suspend fun deliverLive(item: QueuedItem, session: ClientSubagentSession) {
        try {
            deliverItem(item, session, setupDelivered = true)
        } catch (ce: CancellationException) {
            // Rethrow only the opening's own cancellation, not one from the app's `notify`, such as its `withTimeout`.
            currentCoroutineContext().ensureActive()
            logger.error(ce) { "ClientSessionOperations.notify of session $sessionId was cancelled" }
        } catch (t: Throwable) {
            logger.error(t) { "ClientSessionOperations.notify of session $sessionId failed" }
        }
    }
}
