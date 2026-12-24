package com.agentclientprotocol.agent.internal

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.agent.AgentSession
import com.agentclientprotocol.agent.AgentSubagents
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.Protocol
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

private val logger = KotlinLogging.logger {}

/**
 * A root session: runs its turns one at a time (see [AgentSession.prompt]) and owns the replay window and the subtree
 * scope of its subagents.
 *
 * @param replaying whether the session is being opened by `session/load`, which opens its [replayWindow]
 */
internal class RootSessionWrapper(
    agent: Agent,
    val agentSession: AgentSession,
    override val clientOperations: ClientSessionOperations,
    protocol: Protocol,
    subagentsSupported: Boolean,
    replaying: Boolean = false,
) : SessionWrapper(agent, protocol) {
    override val sessionId: SessionId get() = agentSession.sessionId
    override val root: RootSessionWrapper get() = this

    @OptIn(UnstableApi::class)
    override val subagents: AgentSubagents? = if (subagentsSupported) AgentSubagents(this) else null

    /**
     * The scope where the events of this root's subagents are collected. Lazy, so a session without subagents keeps no
     * job on the connection.
     */
    val subtreeScope: CoroutineScope by lazy { protocol.newConnectionScope("Subagents of session $sessionId") }

    /**
     * The replay window of `session/load`, closed at once for a session opened otherwise.
     */
    val replayWindow: ReplayWindow = ReplayWindow(open = replaying)

    /**
     * Cancels the collections of this root's subtree. The caller removes the subagents themselves.
     */
    fun cancelSubtreeScope() {
        subtreeScope.cancel()
    }

    private val _activePrompt = atomic<PromptSession?>(null)

    @OptIn(UnstableApi::class)
    suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement? = null): PromptResponse {
        var response: PromptResponse? = null
        var failure: Throwable? = null
        return coroutineScope {
            val promptJob = launch(start = CoroutineStart.LAZY) {
                /*
                 * Keep a failure inside the turn's job, so a failed turn still waits for running cancels and a
                 * cancel can still decide its answer.
                 */
                try {
                    agentSession.prompt(content, _meta).collect { event ->
                        when (event) {
                            is Event.PromptResponseEvent -> {
                                if (response != null) {
                                    logger.error { "Received repeated prompt response: ${event.response} (previous: $response). The last is used" }
                                }
                                response = event.response
                            }

                            is Event.SessionUpdateEvent -> {
                                clientOperations.notify(event.update, event._meta)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    /*
                     * A CancellationException from the app's own flow (for example an uncaught `withTimeout`) is a
                     * failure, not a cancel: `promptJob` is still active. Wrap it in a non-cancellation exception,
                     * because Protocol maps a thrown CancellationException to `-32800 Cancelled`.
                     */
                    if (currentCoroutineContext().isActive) {
                        failure = IllegalStateException("Prompt flow threw CancellationException", e)
                    } else {
                        throw e
                    }
                } catch (e: Throwable) {
                    failure = e
                }
            }

            val promptSession = PromptSession(promptJob)
            if (!_activePrompt.compareAndSet(null, promptSession)) {
                error("There is already active prompt execution")
            }
            try {
                promptJob.join()
                /*
                 * A cancelled turn answers only after the session's cancel() returns: the response must follow
                 * every aborted operation and every update, including those sent from cancel().
                 *
                 * The session's cancel() may stop the turn cooperatively, so its flow ends normally before the
                 * SDK cancels the job. The client still cancelled the turn and must get the `cancelled` reason.
                 *
                 * The wait goes first, so it runs even for a cancelled job.
                 */
                val isCancelled = promptSession.awaitCancels() || promptJob.isCancelled
                failure?.let { e ->
                    if (!isCancelled) throw e
                    logger.debug(e) { "Prompt turn failed after a cancel; answering as cancelled" }
                }
                response ?: PromptResponse(
                    stopReason = if (isCancelled) StopReason.CANCELLED else StopReason.END_TURN
                )
            } finally {
                // Only the turn frees its slot, so the next prompt can start only after this one has answered.
                _activePrompt.value = null
            }
        }
    }

    suspend fun cancel() {
        /*
         * Take the turn to cancel before notifying the session: the session's cancel() may suspend, and a turn
         * that has already answered may be followed by the next one meanwhile, which this cancel must not touch.
         */
        val promptToCancel = _activePrompt.value?.takeIf { it.startCancel() }
        try {
            agentSession.cancel()

            if (promptToCancel != null) {
                logger.trace { "Cancelling prompt" }
                // This cancels the turn's requests in flight too, and each of them sends `$/cancel_request`.
                promptToCancel.promptJob.cancel()
            }
        } finally {
            promptToCancel?.finishCancel()
        }
    }
}

private class PromptSession(val promptJob: Job) {
    /**
     * The cancels of this turn: how many still run, whether any started, and whether the turn is answering.
     * Once it answers, nothing changes.
     */
    private data class Cancels(val running: Int = 0, val requested: Boolean = false, val answering: Boolean = false)

    private val cancels = MutableStateFlow(Cancels())

    /**
     * Registers a cancel for this turn. Returns `false` if the turn is already answering.
     */
    fun startCancel(): Boolean =
        !cancels.getAndUpdate { if (it.answering) it else it.copy(running = it.running + 1, requested = true) }.answering

    fun finishCancel() {
        cancels.update { it.copy(running = it.running - 1) }
    }

    /**
     * Suspends until no cancel is running for this turn, marks the turn as answering, and returns whether a
     * cancel targeted it.
     */
    suspend fun awaitCancels(): Boolean {
        while (true) {
            val current = cancels.first { it.running == 0 }
            // Compares by equality, which is enough: equal states are interchangeable.
            if (cancels.compareAndSet(current, current.copy(answering = true))) return current.requested
        }
    }
}
