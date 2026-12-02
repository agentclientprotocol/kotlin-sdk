package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.ElicitationId
import com.agentclientprotocol.model.SessionId
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentMapOf

/**
 * A mutable, bounded map from [ElicitationId] to [SessionId] with bulk eviction.
 *
 * When [maxCapacity] is reached, the oldest half of entries is evicted.
 * Entries can also be removed individually or bulk-removed by session
 * when a session is torn down.
 */
@UnstableApi
internal class ElicitationSessionStore(
    private val maxCapacity: Int = MAX_ELICITATION_ENTRIES,
) {
    // Insertion-ordered, so the oldest entries come first.
    private val entries = atomic(persistentMapOf<ElicitationId, SessionId>())

    operator fun get(elicitationId: ElicitationId): SessionId? = entries.value[elicitationId]

    fun put(elicitationId: ElicitationId, sessionId: SessionId) {
        entries.update { map ->
            // Removed first, so an overwritten entry counts as the newest.
            val next = map.remove(elicitationId).put(elicitationId, sessionId)
            if (next.size <= maxCapacity) next
            else next.mutate { evicted -> next.keys.take(next.size / 2).forEach(evicted::remove) }
        }
    }

    fun remove(elicitationId: ElicitationId): SessionId? = entries.getAndUpdate { it.remove(elicitationId) }[elicitationId]

    fun removeBySessions(sessionIds: Set<SessionId>) {
        if (sessionIds.isEmpty()) return
        entries.update { map -> map.mutate { it.values.removeAll { value -> value in sessionIds } } }
    }

    companion object {
        /**
         * Maximum number of tracked URL-mode elicitation→session mappings.
         * Entries are removed on elicitation/complete and on session teardown;
         * this cap is a safety net for cases where completions never arrive.
         */
        const val MAX_ELICITATION_ENTRIES = 10_000
    }
}
