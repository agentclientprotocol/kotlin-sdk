package com.agentclientprotocol.client.internal

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/**
 * Runs [answer] in the caller's context, unless one of [signals] completes first: then [answer] is cancelled, and the
 * result is [signalledAnswer] once it has finished. A completed signal answers at once, without running [answer].
 */
internal suspend fun <T> answerUnlessCompleted(
    signals: List<Deferred<Unit>>,
    signalledAnswer: () -> T,
    answer: suspend () -> T,
): T {
    if (signals.any { it.isCompleted }) return signalledAnswer()

    return coroutineScope {
        val pending = async { answer() }
        select {
            pending.onAwait { it }
            for (signal in signals) {
                signal.onAwait {
                    pending.cancel()
                    signalledAnswer()
                }
            }
        }
    }
}
