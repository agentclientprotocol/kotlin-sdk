@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.IdleStopReason
import com.agentclientprotocol.model.StateUpdate
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Answers a session's pending permission requests with `cancelled` when the session's work is cancelled or the
 * session ends.
 *
 * Every request races the app's handler against [ended] and the current cancel signal, and the race is the only
 * answering path. A completed signal also answers the requests that arrive while it stays in place, so [ended] answers
 * every later one.
 *
 * @param ended the session's end signal, owned by its holder
 */
internal sealed class PendingPermissions(private val ended: Deferred<Unit>) {
    protected val signal = atomic(CompletableDeferred<Unit>())

    /**
     * Runs [answer], unless the requests are cancelled or the session ends first: then [answer] is cancelled, and the
     * result is [cancelledAnswer] once it has finished.
     *
     * [answer] runs in the caller's context, so session context elements stay visible to the app's handler.
     */
    suspend fun <T> answerUnlessCancelled(cancelledAnswer: () -> T, answer: suspend () -> T): T =
        answerUnlessCompleted(listOf(ended, signal.value), cancelledAnswer, answer)
}

/**
 * The pending permission requests of a root session: the session cancels them when the client cancels its turn, and
 * clears the cancellation when a new prompt starts.
 */
internal class RootPendingPermissions(ended: Deferred<Unit>) : PendingPermissions(ended) {
    /**
     * Answers every pending request, and every later one until [clearCancellation], with `cancelled`.
     */
    fun cancelPending() {
        signal.value.complete(Unit)
    }

    /**
     * Lets later requests reach the app again after a cancel. A signal that no cancel has completed is kept, so
     * requests already waiting on it are still answered by the next cancel.
     */
    fun clearCancellation() {
        signal.update { current -> if (current.isCompleted) CompletableDeferred() else current }
    }
}

/**
 * Answers a subagent's pending permission requests with `cancelled` when its work is cancelled, by the client or by
 * the agent, or when it ends. Requests that arrive after a cancel reach the app.
 *
 * A subagent has no prompt, so its work is known only from the `state` its parent's stream reports, and ACP asks the
 * client to answer its requests once it reports `idle` with `cancelled`. States are followed at arrival, because the
 * parent's stream can lag behind the requests, and a state that arrives before the root's answer is held back until
 * [onSetup].
 */
internal class SubagentPendingPermissions(ended: Deferred<Unit>) : PendingPermissions(ended) {
    /*
     * Plain fields: only [onState] and [onSetup] use them, called from the read loop or from the first, non-suspending
     * part of a `session/update` handler, and the read loop runs those one at a time. Before the root's answer,
     * [setAside] holds the requests set aside by a held `idle(cancelled)`.
     */
    private var afterSetup = false
    private var setAside: CompletableDeferred<Unit>? = null

    /**
     * Follows the `state` of a patch of this subagent when it arrives. A patch without `state` doesn't call it.
     *
     * A live `idle` with `cancelled` answers the pending requests. A state that isn't live only holds its effect back
     * for [onSetup].
     *
     * @param state the patch's `state`, `null` for an unconfirmed state
     * @param live whether the root's answer had arrived before this patch
     */
    fun onState(state: StateUpdate?, live: Boolean) {
        val cancelsWork = state is StateUpdate.Idle && state.stopReason == IdleStopReason.Cancelled
        if (live) {
            if (cancelsWork) answerPending()
            return
        }

        // The root's answer never goes back, so a state that isn't live arrives before [onSetup].
        if (afterSetup) return
        // Completing the signal set aside here also completes any set aside before it, so only the latest is kept.
        if (cancelsWork) setAside = setPendingAside() ?: setAside
    }

    /**
     * Resolves what [onState] held back, when the root's answer arrives, and makes later states live. Requests may
     * already be pending, because a request joins the race when it arrives.
     *
     * @param applyHeld `true` after a call that replayed no history, so the held states were current and take effect;
     * `false` after a load, so they were history and nothing applies
     */
    fun onSetup(applyHeld: Boolean) {
        if (afterSetup) return
        afterSetup = true
        if (applyHeld) setAside?.complete(Unit)
        setAside = null
    }

    /**
     * Answers the pending requests after the client sent `session/cancel` for this subagent.
     */
    fun onClientCancel() {
        answerPending()
    }

    /*
     * Answers the requests pending now, and gives later ones a fresh signal.
     */
    private fun answerPending() {
        signal.getAndSet(CompletableDeferred()).complete(Unit)
    }

    /**
     * Sets the requests pending now aside: completing the returned signal answers them, and not the later ones. The
     * next cancel or the session's end still answers them too.
     *
     * @return the signal of the requests set aside, or `null` if the signal is completed, so no request waits on it
     */
    private fun setPendingAside(): CompletableDeferred<Unit>? {
        while (true) {
            val pending = signal.value
            if (pending.isCompleted) return null
            val next = CompletableDeferred<Unit>()
            if (signal.compareAndSet(pending, next)) {
                next.invokeOnCompletion { pending.complete(Unit) }
                return pending
            }
        }
    }
}
