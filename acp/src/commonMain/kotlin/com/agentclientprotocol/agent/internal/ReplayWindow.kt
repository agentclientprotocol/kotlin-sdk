package com.agentclientprotocol.agent.internal

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * The replay window of a root opened by `session/load`: what the root's subtree sends while it is open precedes the
 * load response, so it is history. While the load is being answered, a new send waits for the window to close and is
 * then live. The window closes once the transport has accepted the response, or when the load fails.
 */
internal class ReplayWindow(open: Boolean) {
    /**
     * The state of an open window.
     *
     * @property historySends the sends that count as history and may not have reached the transport yet
     * @property closing whether the load is about to be answered, so a new send can no longer count as history
     * @property deferredStarts what [runAfterClose] deferred; [close] runs each once
     */
    private data class Open(
        val historySends: Int = 0,
        val closing: Boolean = false,
        val deferredStarts: PersistentList<() -> Unit> = persistentListOf(),
    )

    /**
     * The open window, or `null` once it is closed.
     */
    private val state = MutableStateFlow(if (open) Open() else null)

    /**
     * Whether the window is open, or closing.
     */
    val isOpen: Boolean get() = state.value != null

    /**
     * Runs [start] now, or when the window closes if it is still open, so what [start] sends follows the load response.
     */
    fun runAfterClose(start: () -> Unit) {
        // A closed window stays null, so `start` runs now; an open one keeps it for close().
        val window = state.updateAndGet { open -> open?.copy(deferredStarts = open.deferredStarts.add(start)) }
        if (window == null) start()
    }

    /**
     * Runs [send], which sends an update of the root's subtree, so that the update reaches the transport on the side of
     * the load response it counts for. [send] gets whether the update is live: `false` while the window is open, when
     * the response waits for it.
     */
    suspend fun <T> send(send: (isLive: Boolean) -> T): T {
        val isHistory = startSend()
        try {
            return send(!isHistory)
        } finally {
            if (isHistory) state.update { it?.copy(historySends = it.historySends - 1) }
        }
    }

    /**
     * Counts a send in the window, waiting first while it is closing.
     *
     * @return `true` if the send is history, because the window is open and the send is counted in it; `false` if the
     * window is closed, so the send is live
     */
    private suspend fun startSend(): Boolean {
        while (true) {
            val window = state.value ?: return false
            if (window.closing) {
                state.first { it == null }
            } else if (state.compareAndSet(window, window.copy(historySends = window.historySends + 1))) {
                return true
            }
        }
    }

    /**
     * Marks the load as about to be answered and waits until every history send has reached the transport, so all of
     * them precede the response.
     */
    suspend fun awaitHistorySends() {
        state.update { it?.copy(closing = true) }
        state.first { it == null || it.historySends == 0 }
    }

    /**
     * Closes the window and runs the starts deferred until then.
     */
    fun close() {
        state.getAndUpdate { null }?.deferredStarts?.forEach { it() }
    }
}
