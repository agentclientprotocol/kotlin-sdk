@file:OptIn(UnstableApi::class)

package com.agentclientprotocol.client.internal

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.BaseClientSession
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientSession
import com.agentclientprotocol.client.GlobalSessionUpdateHandler
import com.agentclientprotocol.client.internal.SubagentSessionHolder.OpeningState
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.AcpCreatedSessionResponse
import com.agentclientprotocol.model.MaybeUndefined
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.atomicfu.updateAndGet
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

private val logger = KotlinLogging.logger {}

/**
 * The session map of a [Client]: decides which [ClientSessionHolder] owns each session id and routes
 * `session/update` notifications to the holders. Subagents' holders form a tree under their root's, which only this
 * map records.
 *
 * @param globalSessionUpdateHandler receives the updates for sessions that this client is not connected to
 * @property protocol the connection, for the subagents' `session/cancel`
 * @property subagentOpeningScope the connection's scope for the subagents' openings, so they don't run on the handler
 * thread
 */
internal class ClientSessionRegistry(
    private val globalSessionUpdateHandler: GlobalSessionUpdateHandler?,
    val protocol: Protocol,
    val subagentOpeningScope: CoroutineScope,
) {
    /**
     * One run of [withOpeningCall]. Its identity is all it has: the registry records the root it claimed, and a claim
     * needs it running.
     */
    class OpeningCall internal constructor()

    /**
     * Where a root's holder is between its creation and its tree's removal.
     */
    private sealed interface RootState {
        /**
         * Created by an early update and claimed by no call; the end of the last call removes it.
         */
        data object Speculative : RootState

        /**
         * Claimed by a running opening call, which hasn't answered yet.
         */
        data object Claimed : RootState

        /**
         * Answered while its call still runs, so its setup marker is queued.
         *
         * @property ending whether [markEnding] has run
         */
        data class Answered(val ending: Boolean) : RootState

        /**
         * Opened by a call that succeeded.
         *
         * @property ending whether [markEnding] has run
         */
        data class Open(val ending: Boolean) : RootState

        /**
         * Failed with its call; its tree leaves the map when the cascade ends. It takes no children and serves no
         * request.
         */
        data object Failed : RootState
    }

    /**
     * The holder that owns a session id, with what the registry knows about it.
     */
    private sealed interface Entry {
        val holder: ClientSessionHolder

        data class Root(override val holder: RootSessionHolder, val state: RootState) : Entry

        /**
         * A subagent's entry.
         *
         * @property failed whether the holder is failing or failed, and so takes no children
         */
        data class Subagent(override val holder: SubagentSessionHolder, val failed: Boolean = false) : Entry
    }

    /**
     * The registry's state in one value, so each rule that spans the tree, the map, the openings and a close is one
     * update.
     *
     * @property openingCalls the running opening calls, each with the root it claimed, if any. The link outlives a
     * detach of the root, so the call's failure still fails it. While there is a call, unknown ids get speculative root
     * holders.
     * @property sessions the entry of each id. It iterates in insertion order, so parents come before their children.
     */
    private data class SessionsStorage(
        val openingCalls: PersistentMap<OpeningCall, RootSessionHolder?> = persistentMapOf(),
        val sessions: PersistentMap<SessionId, Entry> = persistentMapOf(),
    ) {
        fun owns(holder: ClientSessionHolder): Boolean = sessions[holder.sessionId]?.holder === holder

        fun stateOf(root: RootSessionHolder): RootState? = (sessions[root.sessionId] as? Entry.Root)?.takeIf { it.holder === root }?.state

        fun isAnswered(root: RootSessionHolder): Boolean = stateOf(root).let { it is RootState.Answered || it is RootState.Open }

        fun isEnding(root: RootSessionHolder): Boolean = when (val state = stateOf(root)) {
            is RootState.Answered -> state.ending
            is RootState.Open -> state.ending
            else -> false
        }

        /**
         * Whether [holder] owns its id and may take children.
         */
        fun isLive(holder: ClientSessionHolder): Boolean = when (val entry = sessions[holder.sessionId]) {
            is Entry.Root -> entry.holder === holder && entry.state !is RootState.Failed
            is Entry.Subagent -> entry.holder === holder && !entry.failed
            null -> false
        }

        fun subagents(): Sequence<SubagentSessionHolder> =
            sessions.values.asSequence().filterIsInstance<Entry.Subagent>().map { it.holder }

        fun childOrNull(parent: ClientSessionHolder, id: SessionId): SubagentSessionHolder? =
            (sessions[id] as? Entry.Subagent)?.holder?.takeIf { it.parent === parent }

        fun childrenOf(parent: ClientSessionHolder): List<SubagentSessionHolder> = subagents().filter { it.parent === parent }.toList()

        /**
         * The subagents below [root], failed ones included, parents first. It still finds them after the reap has
         * removed the root's own entry.
         */
        fun descendantsOf(root: RootSessionHolder): List<SubagentSessionHolder> = subagents().filter { it.root === root }.toList()

        fun withRoot(root: RootSessionHolder, state: RootState): SessionsStorage =
            copy(sessions = sessions.put(root.sessionId, Entry.Root(root, state)))

        /**
         * With [holder] marked failed if it owns its id.
         */
        fun withFailed(holder: ClientSessionHolder): SessionsStorage = when (val entry = sessions[holder.sessionId]) {
            is Entry.Root -> if (entry.holder === holder) withRoot(entry.holder, RootState.Failed) else this
            is Entry.Subagent ->
                if (entry.holder === holder) copy(sessions = sessions.put(holder.sessionId, entry.copy(failed = true))) else this
            null -> this
        }

        /**
         * Without [root] and its descendants. The root's entry goes only if it is still [root]'s.
         */
        fun withoutTree(root: RootSessionHolder): SessionsStorage {
            val descendants = descendantsOf(root)
            return copy(
                sessions = sessions.mutate { map ->
                    if (map[root.sessionId]?.holder === root) map.remove(root.sessionId)
                    for (holder in descendants) map.remove(holder.sessionId)
                },
            )
        }

        /**
         * Runs when the opening [call] ends ([endOpeningCall]): removes [call], marks the root that it claimed
         * [RootState.Open] on success or [RootState.Failed] on failure, unless a close or a forget detached that root,
         * and, when the last call ends, removes the speculative roots that no call claimed.
         */
        fun withoutCall(call: OpeningCall, succeeded: Boolean): SessionsStorage {
            val claimed = openingCalls[call]?.takeIf { owns(it) }
            val withoutCall = copy(
                openingCalls = openingCalls.remove(call)
            )
            val ended = if (claimed == null) {
                withoutCall
            } else {
                withoutCall.withRoot(
                    root = claimed,
                    state = if (succeeded) RootState.Open(ending = isEnding(claimed)) else RootState.Failed
                )
            }

            if (ended.openingCalls.isNotEmpty()) return ended

            val speculative = ended.speculativeRoots()
            return ended.copy(
                sessions = ended.sessions.mutate { map -> speculative.forEach { map.remove(it.sessionId) } }
            )
        }

        fun speculativeRoots(): List<RootSessionHolder> =
            sessions.values.filterIsInstance<Entry.Root>().filter { it.state == RootState.Speculative }.map { it.holder }
    }

    private val _sessions = atomic(SessionsStorage())

    /**
     * Returns the holder that owns [sessionId]. While an opening call runs, an unknown id gets a speculative root
     * holder that buffers its early updates. Returns `null` otherwise.
     */
    private fun getOrCreateSessionHolderOrNull(sessionId: SessionId): ClientSessionHolder? {
        val current = _sessions.value
        // Fast path for the common case of an already registered session.
        current.sessions[sessionId]?.let { return it.holder }
        if (current.openingCalls.isEmpty()) return null

        val speculative = speculativeHolder(sessionId)
        return _sessions.updateAndGet { storage ->
            if (sessionId in storage.sessions || storage.openingCalls.isEmpty()) storage
            else storage.withRoot(speculative.value, RootState.Speculative)
        }.sessions[sessionId]?.holder
    }

    /**
     * A root holder for [sessionId], built at most once however often an update that adds it reruns.
     */
    private fun speculativeHolder(sessionId: SessionId): Lazy<RootSessionHolder> =
        lazy(LazyThreadSafetyMode.NONE) { RootSessionHolder(sessionId, this) }

    /**
     * Returns the subagent [id] registered under [parent], failed or not, or `null`.
     */
    fun childOrNull(parent: ClientSessionHolder, id: SessionId): SubagentSessionHolder? = _sessions.value.childOrNull(parent, id)

    /**
     * What a `session/close` or a forget of [root] may do. The close request carries only the id, so only a holder
     * that owns it may send it.
     */
    enum class EndTarget {
        /**
         * The root owns its id and hasn't failed, so the close is sent, or the forget goes ahead.
         */
        OPEN,

        /**
         * The root's opening failed, so there is nothing to end.
         */
        FAILED,

        /**
         * The root's tree was removed by a successful close.
         */
        CLOSED,

        /**
         * The root was forgotten, so the agent may still have the session, and its id may belong to another one.
         */
        FORGOTTEN,
    }

    /**
     * Where [root] stands for a `session/close` or a forget.
     *
     * A root that is gone from the map was closed unless it failed or was forgotten: a failed root's holder fails
     * before its cascade removes it, and a forget marks the holder before its detach. A root whose opening failed
     * only after a close or a forget detached it counts as closed or forgotten.
     */
    fun endTarget(root: RootSessionHolder): EndTarget = when (_sessions.value.stateOf(root)) {
        null -> when {
            root.failure.let { it != null && it !is FailedAfterEnd } -> EndTarget.FAILED
            root.isForgotten -> EndTarget.FORGOTTEN
            else -> EndTarget.CLOSED
        }
        RootState.Failed -> EndTarget.FAILED
        else -> EndTarget.OPEN
    }

    /**
     * Runs at the start of both a `session/close` and a forget of [root]: marks the root ending, then ends the current
     * and later pending requests of the root and of every subagent below it. Permission requests are answered
     * `cancelled`, and the other handlers end. A subagent registered after the mark ends its own. The root stays
     * ending if the close fails, and a second call changes nothing.
     *
     * The two differ only in when the tree leaves the map: a forget detaches it at once, a close on a success or a
     * `-32002`, never on a failure. A forgotten object's sending methods also throw, and the agent sees nothing of a
     * forget.
     *
     * @throws IllegalStateException if the root still owns its id but isn't answered yet and hasn't failed
     */
    fun markEnding(root: RootSessionHolder) {
        val before = _sessions.getAndUpdate { storage ->
            val ending = when (val state = storage.stateOf(root)) {
                // A failed root takes no children, so nothing reads the mark.
                null, RootState.Failed -> return@getAndUpdate storage
                RootState.Speculative, RootState.Claimed -> error("Root session ${root.sessionId} is ended before its answer")
                is RootState.Answered -> state.copy(ending = true)
                is RootState.Open -> state.copy(ending = true)
            }
            storage.withRoot(root, ending)
        }

        // A subagent registered after the update sees the mark and ends its own requests.
        root.end()
        for (holder in before.descendantsOf(root)) holder.end()
    }

    /**
     * A closed or forgotten root's tree that [detachSessionTree] took out of the session map, for [settleSessionTree]
     * to close.
     *
     * @property removedIds the ids that left the session map
     */
    class DetachedTree(
        val removedIds: Set<SessionId>,
        val subagentsBottomUp: List<StoppedSubagent>,
    )

    /**
     * A subagent of a [DetachedTree], and the opening state that the detach's stop replaced.
     */
    class StoppedSubagent(val holder: SubagentSessionHolder, val replaced: OpeningState)

    /**
     * Removes [root] and every subagent below it from the session map after the agent answered its `session/close`, or
     * for a forget, seals their lists and marks the subagents' openings stopped. It doesn't suspend, so the close's
     * response hook can run it. The caller must have run [markEnding] and must pass the result to [settleSessionTree].
     *
     * A root whose opening is still running is failed alone if the opening then fails, when its call ends.
     *
     * @return `null` if nothing was removed: the root is gone already, or it failed, and its cascade removes its tree
     * after the drains
     */
    fun detachSessionTree(root: RootSessionHolder): DetachedTree? {
        fun SessionsStorage.detaches() = stateOf(root).let { it != null && it != RootState.Failed }

        // A registration after this update sees the root gone.
        val before = _sessions.getAndUpdate { if (it.detaches()) it.withoutTree(root) else it }
        if (!before.detaches()) return null

        val subagents = before.descendantsOf(root)
        root.sealSubagents()

        for (holder in subagents) holder.sealSubagents()
        val stopped = subagents.map { StoppedSubagent(it, it.markOpeningStopped()) }

        val removedIds = buildSet {
            add(root.sessionId)
            subagents.mapTo(this) { it.sessionId }
        }
        return DetachedTree(removedIds, stopped.asReversed())
    }

    /**
     * Cancels the openings that the detach of [tree] stopped, then closes its subagents, bottom-up, and fails those
     * whose stop settled them.
     */
    suspend fun settleSessionTree(tree: DetachedTree) {
        /*
         * Cancelled here, not in the response hook: a close called from such an opening would otherwise lose its
         * response to the cancellation. They are cancelled, not joined, so a subagent's `notify` may still run after
         * the close returns.
         */
        for (subagent in tree.subagentsBottomUp) (subagent.replaced as? OpeningState.Running)?.job?.cancel()

        // The agent has already dropped the sessions, so finish even if the caller is cancelled.
        withContext(NonCancellable) {
            for (subagent in tree.subagentsBottomUp) {
                // Fail it only if this stop settled it; otherwise its opening or an earlier stop settles it.
                if (stopSettles(subagent.replaced)) {
                    failHolder(subagent.holder, AcpExpectedError("Session ${subagent.holder.sessionId} closed"))
                } else {
                    subagent.holder.markClosed()
                }
            }
        }
    }

    /**
     * Returns the opened root session [sessionId], or throws [IllegalStateException].
     */
    fun getRootSession(sessionId: SessionId): ClientSession {
        val sessionHolder = _sessions.value.sessions[sessionId]?.holder ?: error("Session $sessionId not found")
        if (!sessionHolder.session.isCompleted) error("Session $sessionId not initialized yet")
        @OptIn(ExperimentalCoroutinesApi::class)
        return sessionHolder.session.getCompleted() as? ClientSession ?: error("Session $sessionId is a subagent session")
    }

    /**
     * Returns the holder that serves a request of the agent for [sessionId]: a subagent's holder or a root holder that
     * an opening call claimed and that hasn't failed. It doesn't suspend, so a request handler can take the holder
     * before its first suspension.
     *
     * @throws JsonRpcException with `-32002` if no such holder owns the id
     */
    fun holderForRequest(sessionId: SessionId): ClientSessionHolder {
        return when (val entry = _sessions.value.sessions[sessionId]) {
            /*
             * Don't create a holder or serve an unclaimed one: a wait for it would last until the last opening
             * ends, and a holder made here would block a later subagent with this id. The Rust SDK fails such a
             * request at once too.
             */
            is Entry.Root -> entry.holder.takeUnless { entry.state == RootState.Speculative || entry.state == RootState.Failed }
            is Entry.Subagent -> entry.holder
            null -> null
        } ?: throw JsonRpcException(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, "Session $sessionId not found")
    }

    /**
     * Returns the session [sessionId] for a request of the agent, waiting until its opening finishes.
     */
    suspend fun awaitSession(sessionId: SessionId): BaseClientSession = holderForRequest(sessionId).session.await()

    /**
     * Returns the session [sessionId] if its opening has succeeded, or `null`. Never suspends.
     */
    fun completedSessionOrNull(sessionId: SessionId): BaseClientSession? {
        val session = _sessions.value.sessions[sessionId]?.holder?.session ?: return null
        @OptIn(ExperimentalCoroutinesApi::class)
        return if (session.isCompleted && session.getCompletionExceptionOrNull() == null) session.getCompleted() else null
    }

    /**
     * Delivers a `session/update` to the holder of [sessionId], or to [globalSessionUpdateHandler] if this client is
     * not connected to the session.
     */
    suspend fun deliverSessionUpdate(sessionId: SessionId, update: SessionUpdate, _meta: JsonElement?) {
        /*
         * An update for a session this client isn't connected to, such as a `session/list` status change, is legal, so
         * it must not fail.
         *
         * The lookup and the sorting must not suspend: `Protocol` handles the agent's next message once this handler
         * first suspends, and a subagent announced here must be registered by then.
         */
        val holder = getOrCreateSessionHolderOrNull(sessionId) ?: return handleUnconnectedSessionUpdate(sessionId, update, _meta)
        val item = queuedItemFor(holder, update, _meta)
        // The holder may have failed or been reaped since the lookup.
        if (!holder.handleOrQueue(item)) {
            handleUnconnectedSessionUpdate(sessionId, update, _meta)
        }
    }

    /**
     * Sorts [update] for the queue of [parent] when it arrives, and registers the subagent that a `subagent_update`
     * announces.
     */
    private fun queuedItemFor(parent: ClientSessionHolder, update: SessionUpdate, meta: JsonElement?): QueuedItem {
        if (update !is SessionUpdate.SubagentUpdate) return QueuedItem.Update(update, meta)

        val registered = childOrNull(parent, update.sessionId)
        if (registered != null) {
            feedSubagentPermissions(registered, update)
            return QueuedItem.Patch(update, meta, registered)
        }

        val child = registerChild(parent, update.sessionId) ?: return QueuedItem.Update(update, meta)
        feedSubagentPermissions(child, update)
        return QueuedItem.Announcement(update, meta, child)
    }

    /**
     * Feeds a subagent's `state` to its permission requests in wire order, which the parent's consumer can lag behind.
     */
    private fun feedSubagentPermissions(child: SubagentSessionHolder, update: SessionUpdate.SubagentUpdate) {
        if (update.state != MaybeUndefined.Undefined) {
            child.permissions.onState(update.state.valueOrNull(), live = _sessions.value.isAnswered(child.root))
        }
    }

    /**
     * Registers the holder of the subagent [childId] that the agent announced in the stream of [parent].
     *
     * @return the child's holder, or `null` if it didn't enter the session map, so the announcement is a plain update
     */
    private fun registerChild(parent: ClientSessionHolder, childId: SessionId): SubagentSessionHolder? {
        val child = SubagentSessionHolder(childId, parent)
        val root = parent.root
        fun SessionsStorage.parentLive() = isLive(root) && isLive(parent)
        fun SessionsStorage.accepts() = parentLive() && childId !in sessions

        val before = _sessions.getAndUpdate { storage ->
            if (storage.accepts()) storage.copy(sessions = storage.sessions.put(childId, Entry.Subagent(child))) else storage
        }
        if (!before.accepts()) {
            // Only a taken id is the agent's mistake; a child of an ended parent is just dropped.
            if (before.parentLive()) {
                logger.warn {
                    "Rejected the announcement of subagent session $childId in session ${parent.sessionId}: " +
                        "the id belongs to another session"
                }
            }
            return null
        }

        /*
         * This runs on the read loop before the next message, so the marker comes before any update of the child, and
         * no permission request of the child reaches the app first. The answer's walk queues the marker of a child
         * registered before it, so each child gets one.
         */
        if (before.isAnswered(root)) child.markSetUp(applyHeld = root.appliesHeldState)
        if (before.isEnding(root)) child.end()
        return child
    }

    /**
     * Claims the holder of [sessionId] for `session/load` or `session/resume` by [call], before the request goes out.
     *
     * @throws IllegalStateException if the id is open, being opened or a subagent's
     */
    fun claimBeforeRequest(
        call: OpeningCall,
        sessionId: SessionId,
        replayRequested: Boolean,
        parameters: SessionCreationParameters,
    ): RootSessionHolder =
        claim(call, sessionId, replayRequested, parameters) ?: error("Session $sessionId is already open or being opened")

    /**
     * Claims the holder of [sessionId] for `session/new` or `session/fork` by [call], whose answer first names the id.
     * Returns `null` if the id is taken or [call] has ended.
     *
     * It runs in the call's response hook, so it must not block.
     */
    fun claimOnAnswer(call: OpeningCall, sessionId: SessionId, parameters: SessionCreationParameters): RootSessionHolder? =
        claim(call, sessionId, replayRequested = false, parameters)

    /**
     * Records the claim of [sessionId] by the running [call]: of an unclaimed root holder, or of a new one if the id is
     * free. The winner then stores the call's parameters, which outlive the claim.
     */
    private fun claim(
        call: OpeningCall,
        sessionId: SessionId,
        replayRequested: Boolean,
        parameters: SessionCreationParameters,
    ): RootSessionHolder? {
        val speculative = speculativeHolder(sessionId)
        fun SessionsStorage.claimable(): RootSessionHolder? = when (val entry = sessions[sessionId]) {
            null -> speculative.value
            is Entry.Root -> entry.holder.takeIf { entry.state == RootState.Speculative }
            is Entry.Subagent -> null
        }?.takeIf { call in openingCalls }

        val before = _sessions.getAndUpdate { storage ->
            val holder = storage.claimable() ?: return@getAndUpdate storage
            storage.withRoot(holder, RootState.Claimed).copy(openingCalls = storage.openingCalls.put(call, holder))
        }
        val claimed = before.claimable() ?: return null
        claimed.recordOpening(replayRequested, parameters)
        return claimed
    }

    /**
     * Returns the root holder of [sessionId] if [call] claimed it.
     */
    fun claimedRootOrNull(call: OpeningCall, sessionId: SessionId): RootSessionHolder? {
        return _sessions.value.openingCalls[call]?.takeIf { it.sessionId == sessionId }
    }

    /**
     * Marks the claimed [root] answered, puts its setup marker with [response] after every update queued so far, and
     * puts a marker into the queue of every subagent below it.
     *
     * It runs in the opening call's response hook, so it must not suspend, block or throw.
     *
     * @return `false` if no marker was queued: the root has no claim, was already answered, or its holder failed
     */
    fun markSetUp(root: RootSessionHolder, response: AcpCreatedSessionResponse): Boolean {
        fun SessionsStorage.isClaimed() = stateOf(root) == RootState.Claimed

        val before = _sessions.getAndUpdate { storage ->
            if (storage.isClaimed()) storage.withRoot(root, RootState.Answered(ending = false)) else storage
        }
        if (!before.isClaimed()) return false
        // A failed holder's queue is closed, and its tree is on its way out of the map.
        if (!root.queueSetup(response)) return false

        // A subagent's opening closes its queue only after this marker; a failed one's is closed and skipped.
        val applyHeld = root.appliesHeldState
        for (child in before.descendantsOf(root)) child.markSetUp(applyHeld)
        return true
    }

    private suspend fun handleUnconnectedSessionUpdate(sessionId: SessionId, update: SessionUpdate, _meta: JsonElement?) {
        val handler = globalSessionUpdateHandler
        if (handler != null) {
            handler.onUnconnectedSessionUpdate(sessionId, update, _meta)
        } else {
            logger.debug { "Ignoring session/update for session $sessionId: client is not connected to it" }
        }
    }

    /**
     * Fails [root] and every subagent below it, then removes them from the session map, so a failed root owns no id
     * once this returns.
     */
    suspend fun failRootTree(root: RootSessionHolder, cause: Throwable): Unit = withContext(NonCancellable) {
        failTree(root, cause)
        // Removed after the drains, so an update that arrives during them still follows the queued ones.
        _sessions.update { it.withoutTree(root) }
    }

    /**
     * Fails the subagent [child] and every subagent below it. They keep their ids until their root's tree is removed,
     * so the parent's later `subagent_update`s for them don't announce a second holder and no opening claims the ids.
     *
     * @return `false` if the opening of [child] was already completing or stopped, so this failed nothing
     */
    suspend fun failSubagentTree(child: SubagentSessionHolder, cause: Throwable): Boolean =
        withContext(NonCancellable) { failTree(child, cause) }

    /**
     * Fails [failing] and every subagent below it, parent first, and hands their queues to [globalSessionUpdateHandler].
     * The caller must run this under [NonCancellable].
     *
     * @return `false` if [failing] is a subagent whose opening was already completing or stopped, so this failed
     * nothing, with its subtree
     */
    private suspend fun failTree(failing: ClientSessionHolder, reason: Throwable): Boolean {
        if (failing is SubagentSessionHolder) {
            val replaced = failing.markOpeningStopped()
            // Not joined: the caller must not wait for the app's `notify`.
            if (replaced is OpeningState.Running) replaced.job.cancel()
            // Only the stop that settles the opening may fail the holder, so two failures never drain one queue.
            if (!stopSettles(replaced)) return false
        }

        // A holder outside the map needs no mark: its root's entry is gone, so nothing registers under it.
        val before = _sessions.getAndUpdate { it.withFailed(failing) }
        failing.sealSubagents()
        failHolder(failing, reason)
        for (child in before.childrenOf(failing)) {
            failTree(child, IllegalStateException("Session ${failing.sessionId}, the parent of subagent session ${child.sessionId}, failed", reason))
        }
        return true
    }

    /**
     * Whether the stop that replaced the opening state [replaced] must fail the holder.
     */
    private fun stopSettles(replaced: OpeningState): Boolean = when (replaced) {
        is OpeningState.Running, OpeningState.NotStarted -> true
        is OpeningState.Completing, is OpeningState.Stopped -> false
    }

    /**
     * Fails [holder] alone and hands its queue to [globalSessionUpdateHandler]. The caller must have stopped a
     * subagent's opening first, and must run this under [NonCancellable].
     */
    private suspend fun failHolder(holder: ClientSessionHolder, reason: Throwable) {
        if (holder is SubagentSessionHolder) holder.markClosed()
        // A failing handler must not stop the drain or replace the caller's failure.
        holder.failAndDrainQueue(reason) { update, meta ->
            runCatching { handleUnconnectedSessionUpdate(holder.sessionId, update, meta) }
                .onFailure { logger.error(it) { "Unconnected session update handler failed for ${holder.sessionId}" } }
        }
    }

    /**
     * Runs the opening call [block] with its token. While it runs, early updates for unknown ids get speculative
     * holders, and only then can it claim a root.
     *
     * When [block] throws, the root it claimed is failed with its failure, wrapped, so an agent request already waiting
     * for that session gets an internal error (-32603) rather than cancelled (-32800) for a bare `CancellationException`.
     * A later request fails at once with `-32002`. The caller gets the original failure. A root that a close or a
     * forget has already detached is failed the same way, but alone: the close or the forget settles its subagents.
     * When the last call ends, the root holders that no opening claimed are removed and failed.
     */
    suspend fun <T> withOpeningCall(block: suspend (OpeningCall) -> T): T {
        val call = OpeningCall()
        _sessions.update { it.copy(openingCalls = it.openingCalls.put(call, null)) }
        val result = try {
            block(call)
        } catch (throwable: Throwable) {
            endOpeningCall(call, throwable)
            throw throwable
        }
        endOpeningCall(call, failure = null)
        return result
    }

    /**
     * Ends [call] in one update, after which a late response hook of the call claims nothing, then fails what that
     * update left without an owner.
     */
    private suspend fun endOpeningCall(call: OpeningCall, failure: Throwable?): Unit = withContext(NonCancellable) {
        val before = _sessions.getAndUpdate { it.withoutCall(call, succeeded = failure == null) }
        val claimed = before.openingCalls[call]
        if (failure != null && claimed != null) {
            val message = "Failed to create session ${claimed.sessionId}"
            // Decided from the snapshot that the update replaced, as [SessionsStorage.withoutCall] did.
            if (before.owns(claimed)) failRootTree(claimed, IllegalStateException(message, failure))
            else failHolder(claimed, FailedAfterEnd(message, failure))
        }

        if (before.openingCalls.size > 1) return@withContext
        // The same roots that the update removed: a root out of the map can't be claimed any more.
        for (holder in before.speculativeRoots()) {
            logger.trace { "Removing hanging session ${holder.sessionId}" }
            // No opening claimed it, so its buffered updates are unconnected after all.
            failRootTree(holder, AcpExpectedError("Session ${holder.sessionId} not found"))
        }
    }
}

/**
 * The failure of an opening whose root a close or a forget had already detached, so the client no longer tracks the
 * session.
 */
private class FailedAfterEnd(message: String, cause: Throwable) : IllegalStateException(message, cause)
